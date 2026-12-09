'use strict';

/*
 * Measures what actually happens to a player's segment downloads when the page is
 * "stopped" in four different ways.
 *
 * The player is modelled on the one that matters: JavaScript fetch() calls for media
 * segments, fired by the player's own buffer loop, independent of the <video> element.
 * That is why pause() alone cannot stop it, and this test proves the difference instead
 * of asserting it.
 *
 * Modes:
 *   pause  - what the app used to do: pause the media element.
 *   back   - cross-document history.back(), like the app's web.goBack().
 *   remove - remove the player iframe (what an SPA router does on unmount).
 *   abort  - the shipped ABORT_JS kill switch, applied to a frame that stays alive.
 *   spa    - a same-document history.back() whose popstate handler removes the iframe.
 *
 * ABORT_JS is read out of MainActivity.java at run time, so the test runs the code that
 * ships rather than a copy.
 */

const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn, spawnSync } = require('child_process');

const CHROME = 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const JAVA = path.join(__dirname, '..', '..', 'app', 'src', 'main', 'java',
    'com', 'example', 'movir', 'MainActivity.java');

const CHUNK = 4096;
const CHUNKS = 48;
const INTERVAL = 40;
const GRACE = 600;          // ms after the mark before bytes/requests count as "after"
const MODES = ['pause', 'back', 'remove', 'abort', 'spa'];

// ------------------------------------------------------------------ shipped JS

function unescapeJava(s) {
    return s.replace(/\\(u[0-9a-fA-F]{4}|.)/g, (all, e) => {
        if (e[0] === 'u') return String.fromCharCode(parseInt(e.slice(1), 16));
        switch (e) {
            case 'n': return '\n';
            case 't': return '\t';
            case 'r': return '\r';
            case '"': return '"';
            case "'": return "'";
            case '\\': return '\\';
            default: return e;
        }
    });
}

function extractAbortJs() {
    const src = fs.readFileSync(JAVA, 'utf8');
    const m = src.match(/private static final String ABORT_JS\s*=\s*([\s\S]*?);\r?\n/);
    if (!m) throw new Error('ABORT_JS not found in ' + JAVA);
    const lits = [...m[1].matchAll(/"((?:[^"\\]|\\.)*)"/g)].map(x => x[1]);
    return lits.map(unescapeJava).join('');
}

const ABORT_JS = extractAbortJs();
if (ABORT_JS.length < 500 || !ABORT_JS.includes('__mv_abort')) {
    throw new Error('extracted ABORT_JS looks wrong (' + ABORT_JS.length + ' bytes)');
}

// ------------------------------------------------------------------ state

let port = 0;
let markAt = 0;
let mode = '';
let segs = [];

const sleep = ms => new Promise(r => setTimeout(r, ms));

function page(body) {
    return '<!doctype html><meta charset="utf-8">' + body;
}

// ------------------------------------------------------------------ server

const server = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://x');
    const pathname = url.pathname;

    if (pathname === '/abort.js') {
        res.writeHead(200, {
            'Content-Type': 'application/javascript; charset=utf-8',
            'Cache-Control': 'no-store'
        });
        res.end(ABORT_JS);
        return;
    }

    if (pathname === '/mark') {
        markAt = Date.now();
        res.writeHead(204, { 'Cache-Control': 'no-store' });
        res.end();
        return;
    }

    if (pathname === '/start') {
        res.writeHead(200, {
            'Content-Type': 'text/html; charset=utf-8',
            'Cache-Control': 'no-store'
        });
        res.end(page('<body style="font:16px sans-serif">loading' +
            '<script>' +
            'if(!sessionStorage.getItem("started")){' +
            'sessionStorage.setItem("started","1");' +
            'setTimeout(function(){location.href="/watch?mode=' +
            encodeURIComponent(url.searchParams.get('mode') || '') + '";},250);' +
            '}else{document.body.textContent="previous page";}' +
            '</script>'));
        return;
    }

    if (pathname === '/watch') {
        const m = url.searchParams.get('mode') || '';
        res.writeHead(200, {
            'Content-Type': 'text/html; charset=utf-8',
            'Cache-Control': 'no-store'
        });
        res.end(page(
            '<body style="font:16px sans-serif">watch' +
            '<iframe id="p" src="http://127.0.0.1:' + port +
            '/player" style="width:320px;height:180px"></iframe>' +
            '<script>' +
            'var mode=' + JSON.stringify(m) + ';' +
            'var f=document.getElementById("p");' +
            'var scheduled=false;' +
            'function start(){' +
            'if(mode==="spa"){history.pushState({},"","/series");' +
            'window.onpopstate=function(){try{f.remove();}catch(e){}};}' +
            'fetch("/mark?mode="+encodeURIComponent(mode),{cache:"no-store"})' +
            '.catch(function(){});' +
            'setTimeout(function(){' +
            'try{' +
            'if(mode==="pause"){f.contentWindow.postMessage("__mv_pause","*");}' +
            'else if(mode==="back"||mode==="spa"){history.back();}' +
            'else if(mode==="remove"){f.remove();}' +
            'else if(mode==="abort"){f.contentWindow.postMessage("__mv_abort","*");}' +
            '}catch(e){}' +
            '},80);' +
            '}' +
            'window.addEventListener("message",function(e){' +
            'if(e&&e.data==="ready"&&!scheduled){scheduled=true;' +
            'try{f.contentWindow.postMessage("go","*");}catch(x){}' +
            'setTimeout(start,1500);}});' +
            '</script>'));
        return;
    }

    if (pathname === '/player') {
        res.writeHead(200, {
            'Content-Type': 'text/html; charset=utf-8',
            'Cache-Control': 'no-store'
        });
        res.end(page(
            '<body><video id="v" muted playsinline style="width:160px"></video>' +
            '<script src="/abort.js"></script>' +
            '<script>' +
            'var go=false;' +
            'window.addEventListener("message",function(e){' +
            'if(e&&e.data==="go"){go=true;}' +
            'if(e&&e.data==="__mv_pause"){try{document.getElementById("v").pause();}' +
            'catch(x){}}});' +
            'function announce(){if(!go)parent.postMessage("ready","*");}' +
            'announce();setInterval(announce,100);' +
            'var n=0;' +
            'function loop(){n++;fetch("/seg/"+n,{cache:"no-store"})' +
            '.then(function(r){return r.arrayBuffer();})' +
            '.then(function(){loop();},function(){setTimeout(loop,100);});}' +
            'loop();' +
            '</script>'));
        return;
    }

    if (pathname.startsWith('/seg/')) {
        const rec = {
            id: pathname.slice(5),
            start: Date.now(),
            afterBytes: 0,
            done: false,
            aborted: false,
            endAt: 0,
            closeAt: 0
        };
        segs.push(rec);
        res.writeHead(200, {
            'Content-Type': 'application/octet-stream',
            'Cache-Control': 'no-store',
            'Access-Control-Allow-Origin': '*'
        });
        const buf = Buffer.alloc(CHUNK, 0x41);
        let sent = 0;
        const timer = setInterval(() => {
            if (res.writableEnded || res.destroyed) {
                clearInterval(timer);
                return;
            }
            try {
                res.write(buf);
                if (markAt && Date.now() > markAt + GRACE) rec.afterBytes += CHUNK;
            } catch (e) {
                clearInterval(timer);
                return;
            }
            if (++sent >= CHUNKS) {
                clearInterval(timer);
                try { res.end(); } catch (e) { /* client gone */ }
            }
        }, INTERVAL);
        res.on('finish', () => { rec.done = true; rec.endAt = Date.now(); });
        res.on('close', () => {
            rec.closeAt = Date.now();
            if (!res.writableEnded) rec.aborted = true;
        });
        res.on('error', () => { /* client gone */ });
        return;
    }

    res.writeHead(404, { 'Content-Type': 'text/plain' });
    res.end('not found');
});

// ------------------------------------------------------------------ one run

function runChrome(modeName) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'movir-abort-'));
    const args = [
        '--headless=new',
        '--disable-gpu',
        '--no-first-run',
        '--no-default-browser-check',
        '--disable-sync',
        '--disable-component-update',
        '--disable-background-networking',
        '--metrics-recording-only',
        '--mute-audio',
        '--window-size=800,600',
        '--user-data-dir=' + dir,
        'http://localhost:' + port + '/start?mode=' + modeName
    ];
    return {
        child: spawn(CHROME, args, { stdio: 'ignore' }),
        dir: dir
    };
}

function evaluate(modeName) {
    const ref = markAt;
    const afterBytes = segs.reduce((n, r) => n + r.afterBytes, 0);
    const requestsAfter = segs.filter(r => r.start > ref + GRACE).length;
    const inFlight = segs.filter(r => r.start <= ref && !(r.endAt && r.endAt <= ref));
    const aborted = inFlight.filter(r => r.aborted && r.closeAt && r.closeAt - ref < 1500).length;
    const lastBytes = segs.length ? Math.max(...segs.map(r => r.afterBytes)) : 0;

    let ok;
    let claim;
    if (modeName === 'pause') {
        // The negative control: this is what the old code did, and it must fail to stop.
        ok = afterBytes > 0 && requestsAfter > 0;
        claim = 'pausing media does NOT stop segment loading';
    } else {
        ok = afterBytes <= CHUNK && requestsAfter === 0 && inFlight.length > 0 &&
            aborted === inFlight.length;
        claim = 'loading stops';
    }

    return {
        mode: modeName,
        ok,
        claim,
        requestsAfter,
        afterBytes,
        inFlight: inFlight.length,
        aborted,
        lastBytes,
        ref
    };
}

// ------------------------------------------------------------------ main

(async () => {
    if (!fs.existsSync(CHROME)) throw new Error('Chrome not found at ' + CHROME);
    if (!fs.existsSync(JAVA)) throw new Error('MainActivity.java not found at ' + JAVA);

    await new Promise(resolve => server.listen(0, resolve));
    port = server.address().port;
    console.log('server on port ' + port + ', ABORT_JS ' + ABORT_JS.length + ' bytes\n');

    const results = [];
    for (const m of MODES) {
        mode = m;
        markAt = 0;
        segs = [];
        process.stdout.write('running ' + m + ' ... ');
        const run = runChrome(m);
        const child = run.child;
        await sleep(7000);
        spawnSync('taskkill', ['/PID', String(child.pid), '/T', '/F'],
            { stdio: 'ignore' });
        await sleep(400);
        try { fs.rmSync(run.dir, { recursive: true, force: true }); }
        catch (e) { /* profile stays in temp */ }
        const r = evaluate(m);
        results.push(r);
        console.log(r.ok ? 'PASS' : 'FAIL');
    }

    console.log('\nmode     requests after   bytes after   in-flight/aborted   verdict');
    for (const r of results) {
        console.log(
            r.mode.padEnd(8) +
            String(r.requestsAfter).padStart(14) +
            String(r.afterBytes).padStart(14) +
            String(r.inFlight + ' / ' + r.aborted).padStart(19) + '   ' +
            (r.ok ? 'PASS  ' : 'FAIL  ') + r.claim);
    }

    const failed = results.filter(r => !r.ok);
    console.log('\n' + (results.length - failed.length) + ' passed, ' + failed.length + ' failed');
    server.close();
    process.exit(failed.length ? 1 : 0);
})().catch(err => {
    console.error(err);
    process.exit(1);
});
