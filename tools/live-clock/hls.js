'use strict';

/*
 * A minimal HLS re-serving proxy used only by the clock measurement.
 *
 * The shipped Java StreamProxy is what the phone actually runs, but Windows VLC 3.0.24
 * keeps retrying it ("http demux: connection failed") for reasons that belong to VLC's
 * HTTP client, not to the playlists. Since the question here is about VLC's clock, the
 * stream is re-served with Node so the measurement is not blocked by that.
 *
 * Every URI is replaced by /x/<base64url><ext>. Playlists are fetched and rewritten;
 * media is copied through. Each segment logs the content offset taken from the fMP4
 * `tfdt` box, which is the media timeline VLC itself uses: if segment N's tfdt equals
 * N * 4 s, the stream's timeline starts at content zero and the proxy is not shifting it.
 */

const http = require('http');
const fs = require('fs');
const path = require('path');

const PORT = parseInt(process.env.PORT || '18088', 10);
const REFERER = 'https://bingeapi.st/';
const MASTER_FILE = path.join(__dirname, '..', 'stream-probe', 'stream_master_url.txt');
const MASTER = fs.readFileSync(MASTER_FILE, 'utf8').trim();

const UA = 'Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) ' +
    'Chrome/124.0.0.0 Mobile Safari/537.36';

const b64 = s => Buffer.from(s, 'utf8').toString('base64')
    .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const unb64 = s => Buffer.from(s.replace(/-/g, '+').replace(/_/g, '/'), 'base64').toString('utf8');

function upstream(url) {
    const headers = { 'User-Agent': UA, Referer: REFERER, 'Accept-Encoding': 'identity' };
    try { headers.Origin = new URL(REFERER).origin; } catch (e) { /* keep going */ }
    return fetch(url, { headers, redirect: 'follow' });
}

function rewrite(text, base) {
    const ext = u => /\.m3u8(\?|$)/.test(u) ? '.m3u8' : '.m4s';
    return text.replace(/https?:\/\/[^\s"'#]+/g, u => '/x/' + b64(u) + ext(u));
}

/** Returns [(box type, payload)] for the top level of a buffer. */
function boxes(buf, start, end) {
    const out = [];
    let p = start;
    while (p + 8 <= end) {
        let size = buf.readUInt32BE(p);
        const type = buf.toString('latin1', p + 4, p + 8);
        if (size === 1) size = Number(buf.readBigUInt64BE(p + 8));
        if (size < 8) break;
        out.push({ type, start: p + 8, end: Math.min(p + size, end) });
        p += size;
    }
    return out;
}

function tfdt(buf) {
    for (const moof of boxes(buf, 0, buf.length)) {
        if (moof.type !== 'moof') continue;
        for (const traf of boxes(buf, moof.start, moof.end)) {
            if (traf.type !== 'traf') continue;
            for (const box of boxes(buf, traf.start, traf.end)) {
                if (box.type !== 'tfdt') continue;
                const version = buf[box.start];
                const base = version === 1
                    ? Number(buf.readBigUInt64BE(box.start + 4))
                    : buf.readUInt32BE(box.start + 4);
                return base;
            }
        }
    }
    return null;
}

let segmentNo = 0;

const server = http.createServer(async (req, res) => {
    const url = req.url.split('?')[0];
    let target = null;
    if (url.startsWith('/master.m3u8')) target = MASTER;
    else if (url.startsWith('/x/')) {
        target = unb64(url.slice(3).replace(/\.(m3u8|m4s)$/, ''));
    }
    if (!target) {
        res.writeHead(404, { 'Content-Type': 'text/plain' });
        res.end('not found\n');
        return;
    }

    let r;
    try {
        r = await upstream(target);
    } catch (e) {
        console.log('ERR   upstream ' + e.message);
        res.writeHead(502, { 'Content-Type': 'text/plain' });
        res.end('upstream failed: ' + e.message);
        return;
    }
    if (!r.ok) {
        console.log('ERR   upstream HTTP ' + r.status + ' ' + target.slice(0, 70));
        res.writeHead(502, { 'Content-Type': 'text/plain' });
        res.end('upstream HTTP ' + r.status);
        return;
    }

    const body = Buffer.from(await r.arrayBuffer());
    const text = body.toString('latin1');
    if (text.startsWith('#EXTM3U') || /\.m3u8(\?|$)/.test(target)) {
        const out = rewrite(body.toString('utf8'), target);
        console.log('PL    ' + (target === MASTER ? 'master' : 'playlist') +
            ' ' + out.length + ' bytes');
        res.writeHead(200, {
            'Content-Type': 'application/vnd.apple.mpegurl',
            'Content-Length': Buffer.byteLength(out)
        });
        res.end(out);
        return;
    }

    segmentNo++;
    const base = tfdt(body);
    const offset = base === null ? 'no-tfdt' : (base / 90000).toFixed(3) + 's';
    console.log('SEG   #' + String(segmentNo).padStart(3) + ' ' +
        String(body.length).padStart(7) + ' B  tfdt=' + offset);
    res.writeHead(200, {
        'Content-Type': 'video/mp4',
        'Content-Length': body.length,
        'Accept-Ranges': 'bytes'
    });
    res.end(body);
});

// unref: the listening socket must not keep the process alive on its own, otherwise a
// finished measurement never exits and looks like a hang.
server.unref();
server.listen(PORT, '127.0.0.1', () => {
    console.log('serving ' + MASTER.slice(0, 60) + '...');
    console.log('at http://127.0.0.1:' + PORT + '/master.m3u8');
});
