'use strict';

/*
 * Plays a URL in the real VLC and records, every 200 ms: VLC's own <time>, its
 * <displayedpictures>, and wall time.
 *
 * Why <displayedpictures>: <time> is libvlc's input clock, which is the value VLC Android
 * publishes through MediaSession and therefore the value ProxyService uses as the playback
 * position. The claim under test is that this clock already leads the picture when playback
 * starts (HLS read-ahead), which would make the intro window fire early. The first
 * increment of <displayedpictures> is the moment the first frame is on screen, so
 * "<time> at first picture" is exactly that lead (assuming 1x pacing from then on).
 */

const fs = require('fs');
const path = require('path');
const { spawn, spawnSync } = require('child_process');

// SERVE=1 runs the HLS re-server in this same process (see hls.js).
if (process.env.SERVE) require('./hls.js');

const VLC = 'D:\\VLC\\vlc.exe';
const PORT = parseInt(process.env.PORT || '18088', 10);
const HTTP_PORT = parseInt(process.env.VLC_HTTP_PORT || '18093', 10);
const RUN_MS = parseInt(process.env.CLOCK_MS || '90000', 10);
const URL_ = process.env.TARGET || ('http://127.0.0.1:' + PORT + '/master.m3u8');
const AUTH = 'Basic ' + Buffer.from(':movir').toString('base64');

const sleep = ms => new Promise(r => setTimeout(r, ms));

async function status() {
    const r = await fetch('http://127.0.0.1:' + HTTP_PORT + '/requests/status.xml', {
        headers: { Authorization: AUTH }, signal: AbortSignal.timeout(1500)
    });
    if (!r.ok) throw new Error('status ' + r.status);
    return r.text();
}

const tag = (xml, n) => {
    const m = xml.match(new RegExp('<' + n + '>([^<]*)</' + n + '>'));
    return m ? m[1] : '';
};

(async () => {
    const vlc = spawn(VLC, [
        '--intf', 'dummy',
        '--extraintf', 'http',
        '--http-host', '127.0.0.1',
        '--http-port', String(HTTP_PORT),
        '--http-password', 'movir',
        '--no-one-instance',
        '--no-video-title-show',
        '--vout', process.env.VOUT || 'direct3d11',
        '--aout', process.env.AOUT || 'waveout',
        '--volume', '0',
        '--verbose', '1',
        ...(process.env.EXTRA || '').split(' ').filter(Boolean),
        URL_
    ], {
        stdio: ['ignore',
            fs.openSync(path.join(__dirname, 'vlc2.log'), 'w'),
            fs.openSync(path.join(__dirname, 'vlc2.log'), 'a')]
    });

    const rows = [];
    try {
        let up = false;
        for (let i = 0; i < 60 && !up; i++) {
            try { await status(); up = true; } catch (e) { await sleep(250); }
        }
        if (!up) throw new Error('VLC http interface never answered');

        const t0 = Date.now();
        console.log('sampling for ' + (RUN_MS / 1000) + 's of wall time');
        while (Date.now() - t0 < RUN_MS) {
            const at = Date.now() - t0;
            let xml;
            try { xml = await status(); } catch (e) { await sleep(200); continue; }
            const time = parseFloat(tag(xml, 'time'));
            const pics = parseInt(tag(xml, 'displayedpictures') || '0', 10);
            const state = tag(xml, 'state');
            rows.push({ at, time, pics, state });
            if (rows.length % 10 === 0) {
                console.log('  wall ' + (at / 1000).toFixed(1).padStart(6) +
                    's  vlc ' + (Number.isFinite(time) ? time.toFixed(1) : '?').padStart(8) +
                    's  pics ' + String(pics).padStart(5) + '  ' + state);
            }
            if (pics > 0 && time > (parseFloat(process.env.STOP_AT || '150'))) break;
            await sleep(200);
        }

        fs.writeFileSync(path.join(__dirname, 'clock2.csv'),
            ['wall_ms,time_s,pics,state']
                .concat(rows.map(r => [r.at, r.time, r.pics, r.state].join(',')))
                .join('\n'));

        const first = rows.find(r => r.pics > 0);
        if (!first) {
            console.log('\nno frame was displayed — nothing to anchor on');
        } else {
            console.log('\nfirst frame at wall ' + (first.at / 1000).toFixed(1) +
                's, vlc time ' + first.time.toFixed(3) + 's');
            console.log('=> clock lead at first frame: ' + first.time.toFixed(1) + 's');
            console.log('\nvlc time   wall since first frame   lead');
            for (const mark of [5, 10, 20, 30, 45, 60, 75, 90, 105, 120]) {
                const r = rows.find(x => x.time >= mark && x.at >= first.at);
                if (!r) continue;
                const wall = (r.at - first.at) / 1000;
                console.log(String(mark).padStart(8) +
                    String(wall.toFixed(1)).padStart(26) +
                    String((r.time - first.time - wall).toFixed(1)).padStart(8));
            }
        }
        console.log('\nwrote clock2.csv');
    } finally {
        spawnSync('taskkill', ['/PID', String(vlc.pid), '/T', '/F'], { stdio: 'ignore' });
        await sleep(300);
    }
})().catch(e => { console.error(e); process.exit(1); });
