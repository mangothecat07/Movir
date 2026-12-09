'use strict';

/*
 * Plays the proxy's output in the real VLC and records VLC's own clock against wall time.
 *
 * Why this measures the skip bug: ProxyService does not derive a position. It reads VLC's
 * MediaSession PlaybackState, whose position is libvlc's input "time", and expands it by
 * (now - lastPositionUpdateTime) * speed. VLC Android publishes that state on the PLAYING
 * event and almost never again during normal playback, so the published anchor is
 * getTime() at the moment playback starts. If getTime() already leads the first displayed
 * frame there, the whole skip clock is shifted by that lead, and the seek fires early.
 *
 * status.xml <time> is the same libvlc time, so it can be compared with wall time directly:
 * a correctly anchored stream reports 10 s after 10 s of playback; a prebuffered one reports
 * more than 10 s at the same wall moment.
 */

const fs = require('fs');
const path = require('path');
const { spawn, spawnSync } = require('child_process');

const DIR = __dirname;
const JAVA = 'D:\\Java\\bin\\java.exe';
const VLC = 'D:\\VLC\\vlc.exe';
const HTTP_PORT = 18099;
const RUN_LIMIT_MS = parseInt(process.env.CLOCK_MS || '170000', 10);
const AUTH = 'Basic ' + Buffer.from(':movir').toString('base64');

const masterFile = path.join(DIR, '..', 'stream-probe', 'stream_master_url.txt');
const master = fs.readFileSync(masterFile, 'utf8').trim();
if (!master.startsWith('http')) throw new Error('no master URL in ' + masterFile);
const DIRECT = process.env.DIRECT_URL || '';

const sleep = ms => new Promise(r => setTimeout(r, ms));

function taskkill(pid) {
    spawnSync('taskkill', ['/PID', String(pid), '/T', '/F'], { stdio: 'ignore' });
}

async function fetchStatus() {
    const r = await fetch('http://127.0.0.1:' + HTTP_PORT + '/requests/status.xml', {
        headers: { Authorization: AUTH },
        signal: AbortSignal.timeout(1200)
    });
    if (!r.ok) throw new Error('status HTTP ' + r.status + ': ' +
        (await r.text()).slice(0, 200));
    return await r.text();
}

function tag(xml, name) {
    const m = xml.match(new RegExp('<' + name + '>([^<]*)</' + name + '>'));
    return m ? m[1] : '';
}

(async () => {
    for (const p of [JAVA, VLC]) {
        if (!fs.existsSync(p)) throw new Error('missing ' + p);
    }
    const classes = path.join(DIR, 'classes');
    if (!fs.existsSync(path.join(classes, 'com', 'example', 'movir', 'ClockTest.class'))) {
        throw new Error('compile first: run.bat');
    }

    const java = DIRECT ? null : spawn(JAVA, [
        '-cp', classes,
        'com.example.movir.ClockTest', master, 'https://bingeapi.st/'
    ], { stdio: ['ignore', 'pipe', 'pipe'] });

    let local = DIRECT || null;
    if (java) java.stdout.on('data', d => {
        for (const line of String(d).split(/\r?\n/)) {
            if (line.startsWith('LOCAL ')) local = line.slice(6).trim();
            if (line.startsWith('FIRST_REQUEST ')) console.log('proxy first request at ' + line.slice(14));
        }
    });
    if (java) java.stderr.on('data', d => process.stderr.write('[proxy] ' + d));

    for (let i = 0; i < 100 && !local; i++) await sleep(100);
    if (!local) throw new Error('no target URL');
    console.log('playing ' + local);

    const vlc = spawn(VLC, [
        '--intf', 'dummy',
        '--extraintf', 'http',
        '--http-host', '127.0.0.1',
        '--http-port', String(HTTP_PORT),
        '--http-password', 'movir',
        '--no-one-instance',
        '--no-video-title-show',
        '--no-osd',
        '--vout', process.env.VOUT || 'dummy',
        '--aout', process.env.AOUT || 'dummy',
        '--volume', '0',
        '--http-referrer', 'https://bingeapi.st/',
        '--http-user-agent', 'Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36',
        '--verbose=2',
        DIRECT || local
    ], { stdio: ['ignore',
        fs.openSync(path.join(DIR, 'vlc.log'), 'w'),
        fs.openSync(path.join(DIR, 'vlc.log'), 'a')] });

    try {
        // Wait for the HTTP interface to answer.
        let up = false;
        for (let i = 0; i < 100 && !up; i++) {
            try {
                await fetchStatus();
                up = true;
            } catch (e) {
                await sleep(200);
            }
        }
        if (!up) throw new Error('VLC HTTP interface did not answer');

        const first = await fetchStatus();
        console.log('status.xml sample: ' + first.replace(/\s+/g, ' ').slice(0, 1600));

        const started = Date.now();
        const rows = [];
        console.log('sampling VLC status ...');
        while (Date.now() - started < RUN_LIMIT_MS) {
            const at = Date.now() - started;
            let xml;
            try {
                xml = await fetchStatus();
            } catch (e) {
                await sleep(200);
                continue;
            }
            const time = parseFloat(tag(xml, 'time'));
            const state = tag(xml, 'state');
            const length = parseFloat(tag(xml, 'length'));
            const position = parseFloat(tag(xml, 'position'));
            if (Number.isFinite(time)) {
                rows.push({ at, time, state, length, position });
                if (rows.length % 5 === 0) {
                    console.log('  wall ' + (at / 1000).toFixed(1) + 's  vlc ' + time.toFixed(3) +
                        's  state ' + state + '  len ' + length);
                }
                if (time >= 150) break;
            }
            await sleep(200);
        }

        const csv = ['wall_ms,time_s,state,length_s,position']
            .concat(rows.map(r => [r.at, r.time.toFixed(3), r.state, r.length, r.position].join(',')))
            .join('\n');
        fs.writeFileSync(path.join(DIR, 'clock.csv'), csv);

        // Anchor = first sample whose clock is moving (time > 0.2 s).
        let anchor = null;
        for (const r of rows) {
            if (r.time > 0.2) { anchor = r; break; }
        }
        console.log('\nfirst nonzero clock: ' + (anchor
            ? 'wall ' + (anchor.at / 1000).toFixed(1) + 's, vlc ' + anchor.time.toFixed(3) + 's'
            : 'never'));

        if (anchor) {
            console.log('\nvlc clock   wall elapsed since anchor   lead');
            for (const mark of [10, 20, 30, 45, 60, 75, 90, 105, 120, 129, 140]) {
                const r = rows.find(x => x.time >= mark && x.at >= anchor.at);
                if (!r) continue;
                const wall = (r.at - anchor.at) / 1000;
                const lead = r.time - anchor.time - wall;
                console.log(
                    String(mark).padStart(8) +
                    String(wall.toFixed(1)).padStart(26) +
                    String(lead.toFixed(1)).padStart(8));
            }
        }
        console.log('\nwrote ' + path.join(DIR, 'clock.csv'));
    } finally {
        taskkill(vlc.pid);
        if (java) java.kill();
        await sleep(300);
    }
})().catch(err => {
    console.error(err);
    process.exit(1);
});
