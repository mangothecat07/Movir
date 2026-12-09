'use strict';

/*
 * Loads the provider's embed in real Chrome and asks the page itself to resolve a stream.
 * The page's own BBSecureFetch does the headers, the session, and the payload decryption,
 * so nothing about that protocol has to be reimplemented here.
 *
 * Prints the master URL and saves it to stream_master_url.txt next to this script.
 */

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn, spawnSync } = require('child_process');

const CHROME = 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const PORT = 9333;
const UA = 'Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 ' +
    '(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36';
const EMBED = 'https://bingeapi.st/embed/tv/68507/1/2' +
    '?right_click=0&episodes=0&next=0&autonext=0&title=0&pause_overlay=0&theme=dark&color=3B82F6';

const sleep = ms => new Promise(r => setTimeout(r, ms));

class CDP {
    constructor(url) {
        this.ws = new WebSocket(url);
        this.nextId = 0;
        this.pending = new Map();
        this.ready = new Promise((resolve, reject) => {
            this.ws.addEventListener('open', resolve);
            this.ws.addEventListener('error', () => reject(new Error('websocket error')));
        });
        this.ws.addEventListener('message', ev => {
            const msg = JSON.parse(ev.data);
            if (msg.id && this.pending.has(msg.id)) {
                const p = this.pending.get(msg.id);
                this.pending.delete(msg.id);
                if (msg.error) p.reject(new Error(JSON.stringify(msg.error)));
                else p.resolve(msg.result);
            }
        });
    }

    async send(method, params) {
        await this.ready;
        const id = ++this.nextId;
        return new Promise((resolve, reject) => {
            this.pending.set(id, { resolve, reject });
            this.ws.send(JSON.stringify({ id, method, params: params || {} }));
        });
    }

    async evaluate(expression) {
        const r = await this.send('Runtime.evaluate', {
            expression: expression,
            awaitPromise: true,
            returnByValue: true,
            userGesture: true
        });
        if (r.exceptionDetails) {
            throw new Error('evaluate failed: ' +
                JSON.stringify(r.exceptionDetails.exception || r.exceptionDetails));
        }
        return r.result.value;
    }
}

async function waitForJson(url, timeoutMs) {
    const deadline = Date.now() + timeoutMs;
    let last;
    while (Date.now() < deadline) {
        try {
            const r = await fetch(url);
            if (r.ok) return await r.json();
        } catch (e) {
            last = e;
        }
        await sleep(250);
    }
    throw new Error('devtools endpoint did not answer: ' + (last && last.message));
}

(async () => {
    if (!fs.existsSync(CHROME)) throw new Error('Chrome not found at ' + CHROME);

    const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'movir-probe-'));
    const child = spawn(CHROME, [
        '--headless=new',
        '--disable-gpu',
        '--no-first-run',
        '--no-default-browser-check',
        '--mute-audio',
        '--autoplay-policy=no-user-gesture-required',
        '--remote-debugging-port=' + PORT,
        '--user-data-dir=' + profile,
        'about:blank'
    ], { stdio: 'ignore' });

    try {
        const version = await waitForJson('http://127.0.0.1:' + PORT + '/json/version', 15000);
        console.log('Chrome', version['Browser']);

        const list = await (await fetch('http://127.0.0.1:' + PORT + '/json/list')).json();
        const page = list.find(t => t.type === 'page');
        if (!page) throw new Error('no page target');

        const cdp = new CDP(page.webSocketDebuggerUrl);
        await cdp.send('Page.enable');
        await cdp.send('Runtime.enable');
        await cdp.send('Network.enable');
        await cdp.send('Page.addScriptToEvaluateOnNewDocument', {
            source: "Object.defineProperty(navigator,'webdriver',{get:function(){return false;}});"
        });
        await cdp.send('Network.setUserAgentOverride', {
            userAgent: UA,
            acceptLanguage: 'en-US,en;q=0.9',
            platform: 'Linux arm64'
        });

        console.log('navigating to the embed');
        await cdp.send('Page.navigate', { url: EMBED });
        await sleep(9000);

        console.log('BBSecureFetch:', await cdp.evaluate('typeof window.BBSecureFetch'));
        console.log('config:', await cdp.evaluate(
            'window.__BB_PLAYER__ ? window.__BB_PLAYER__.mediaId + ":" + ' +
            'window.__BB_PLAYER__.imdb : "missing"'));

        const sourcesRaw = await cdp.evaluate(
            "(async()=>{const r=await window.BBSecureFetch('/api/player/sources');" +
            "return JSON.stringify(r);})()");
        const sources = JSON.parse(sourcesRaw);
        fs.writeFileSync(path.join(__dirname, 'sources.json'),
            JSON.stringify(sources, null, 2));
        const servers = sources.servers || [];
        console.log('servers:', servers.map(s => s.label + '[' + s.id + ']').join(', '));
        const server = servers.find(s => (s.label || '').toLowerCase() === 'bang') || servers[0];
        if (!server) throw new Error('no servers in ' + sourcesRaw.slice(0, 300));
        console.log('using server:', server.label, 'src token', String(server.source_url).length);

        const resolveRaw = await cdp.evaluate(
            "(async()=>{const r=await window.BBSecureFetch('/api/player/resolve?src=' + " +
            "encodeURIComponent(" + JSON.stringify(server.source_url) + "));" +
            "return JSON.stringify(r);})()");
        const resolved = JSON.parse(resolveRaw);
        fs.writeFileSync(path.join(__dirname, 'resolve.json'),
            JSON.stringify(resolved, null, 2));
        console.log('resolve keys:', Object.keys(resolved).join(','));
        console.log('type:', resolved.type, '| qualities:', resolved.qualities &&
            resolved.qualities.length);
        if (!resolved.url) throw new Error('no url: ' + resolveRaw.slice(0, 300));

        fs.writeFileSync(path.join(__dirname, 'stream_master_url.txt'), resolved.url);
        console.log('MASTER', resolved.url);
    } finally {
        spawnSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore' });
        await sleep(300);
    }
})().catch(err => {
    console.error(err);
    process.exit(1);
});
