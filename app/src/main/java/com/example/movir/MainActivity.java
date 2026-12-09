package com.example.movir;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.util.Log;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A single-WebView shell around movir.lol with a deliberately narrow navigation policy.
 *
 * What the site actually does (measured from its own homepage, not guessed):
 *  - it pushes ads by calling window.open(url, '_blank') after clicks on the poster, the
 *    hero play button, a player control, or a search result — up to 14 times per session,
 *    with a 2.5-14 s cooldown between them. The landing hosts are adsterra ("/4/..." paths
 *    on directyp.org, asiafilm.org) and monetag (geniusdexchange.com/jump/next.php).
 *  - the "share" buttons are ordinary target=_blank anchors to twitter/x, reddit,
 *    whatsapp, telegram and discord.
 *  - the video player is always an iframe (vidlink.pro, vidy.st, cinemaos.tech,
 *    cinesrc.st, bingeapi.st, embedmaster.link, freemoviesstreaming.site). The top frame
 *    never leaves movir.lol for playback.
 *  - there is no meta refresh and no scripted top-frame redirect to an outside domain;
 *    the only external top-level navigation is movir.pro -> movir.lol.
 *
 * That tells us where the ads actually escape: every one of them is a NEW WINDOW. There is
 * no meta refresh, and there is no scripted top-frame redirect to an outside domain. So the
 * primary defence is not a URL blacklist, it is refusing to ever create a second window or
 * tab — a WebView has no tab strip, so a refused window.open is a dead end for the ad.
 *
 * The policy, in order of importance:
 *  1. window.open / target=_blank: never creates a window. Primary defence, covers the
 *     page, every player iframe, and any ad host that appears later.
 *  2. in-app navigation: allowed, so the site keeps working. Only known ad landing hosts
 *     are vetoed, because those same hosts are what the ad code would have opened.
 *  3. non-web schemes (intent://, market://, tel:, ...): dropped. That is how malvertising
 *     forces a Play Store or APK-install prompt out of a WebView.
 *  4. optional: set RESTRICT_TO_SITE to true to allow top-level navigation only to
 *     movir.lol and the two domains the site declares as its own mirror and redirector.
 *     Off by default — strict enough to break a legitimate provider, and unnecessary
 *     while rule 1 holds.
 */
public class MainActivity extends Activity {

    private static final String HOME_URL = "https://movir.lol/";
    /** Same tag as ProxyService, so `adb logcat -s movir` shows the whole handoff. */
    private static final String TAG = "movir";
    /**
     * Off by default. When false, the app navigates anywhere except the ad hosts below and
     * lets the site behave normally; refusing new windows is what stops the ads.
     * Flip to true for a hard top-level whitelist.
     */
    private static final boolean RESTRICT_TO_SITE = false;

    /**
     * Only consulted when RESTRICT_TO_SITE is true. The site declares its own mirror and
     * redirector in its structured data, so they belong here too.
     */
    private static final Set<String> ALLOWED_TOP_LEVEL_HOSTS = new HashSet<>(Arrays.asList(
            "movir.lol",
            "movir.stream",
            "movir.pro"
    ));

    /**
     * Hosts answered with an empty body. Suffix match, so subdomains are covered.
     * The first four are the exact ad landing hosts the site's own code calls window.open
     * with; the rest are the networks usually found behind them.
     */
    private static final Set<String> BLOCKED_HOSTS = new HashSet<>(Arrays.asList(
            "directyp.org",
            "asiafilm.org",
            "geniusdexchange.com",
            "clazimtype.com",
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "adnxs.com",
            "popads.net",
            "popcash.net",
            "propellerads.com",
            "adsterra.com",
            "onclckds.com",
            "onclck.pro",
            "juicyads.com",
            "exoclick.com",
            "exosrv.com",
            "trafficjunky.net",
            "clickadu.com",
            "hilltopads.net",
            "mgid.com",
            "revcontent.com",
            "zedo.com",
            "criteo.com",
            "taboola.com",
            "outbrain.com"
    ));

    /** Several streaming front-ends refuse a user agent that advertises "wv". */
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0.0.0 Mobile Safari/537.36";

    private static final long TOAST_INTERVAL_MS = 2500L;

    /**
     * Injected into the top frame. The watch page is client-side routed (the server answers
     * /tv/.../watch with the same shell page and a 404), so nothing reloads on navigation:
     * this interval is what notices the server grid appearing, and what notices a route
     * change so the sniffed stream can be forgotten.
     */
    private static final String INJECT_JS =
            "(function(){"
                    + "if(window.__movirVlc){return;}window.__movirVlc=1;"
                    + "var ID='movir-vlc-btn',lastRoute=location.pathname+location.search;"
                    + "function resetIfNeeded(){var r=location.pathname+location.search;"
                    + "if(r!==lastRoute){lastRoute=r;if(window.MovirVlc)window.MovirVlc.reset();}}"
                    + "function wrapServers(){var a=window.APP;if(!a||!a.switchEmbedServer)return;"
                    + "var f=a.switchEmbedServer;if(f.__vlcWrapped)return;"
                    + "var w=function(){if(window.MovirVlc)window.MovirVlc.reset();"
                    + "return f.apply(this,arguments);};w.__vlcWrapped=1;a.switchEmbedServer=w;}"
                    + "function make(){var b=document.createElement('button');"
                    + "b.id=ID;b.type='button';b.title='Play the sniffed stream in VLC';"
                    + "b.style.cssText='grid-column:1/-1;height:44px;display:flex;align-items:center;"
                    + "justify-content:center;gap:8px;border:0;border-radius:12px;background:#FF8800;"
                    + "color:#141414;font:700 13px/1 Outfit,sans-serif;letter-spacing:.2px;"
                    + "cursor:pointer;box-shadow:inset 0 0 0 1px rgba(255,255,255,.15)';"
                    + "b.innerHTML='<span style=\"font-size:11px\">&#9654;</span>"
                    + "<span>Open in VLC</span>';"
                    + "b.addEventListener('click',function(e){e.preventDefault();e.stopPropagation();"
                    + "if(window.MovirVlc)window.MovirVlc.open();},true);"
                    + "b.addEventListener('contextmenu',function(e){e.preventDefault();e.stopPropagation();"
                    + "if(window.MovirVlc)window.MovirVlc.details();},true);"
                    + "return b;}"
                    + "function tick(){resetIfNeeded();wrapServers();"
                    + "var g=document.getElementById('player-servers-grid');"
                    + "if(!g||document.getElementById(ID))return;g.appendChild(make());}"
                    + "setInterval(tick,600);tick();"
                    + "})();";

    /**
     * Runs at document start in every frame, cross-origin iframes included. The player is one
     * of those, and its stream URL is only ever visible from inside it — its DOM is
     * unreachable from the app. Hooking the three ways a URL gets loaded is enough:
     * fetch, XMLHttpRequest, and assigning <video>.src.
     *
     * This also catches the obfuscated players: bingeapi.st rewrites master.m3u8 to
     * master.txt before requesting it, and the .txt path never matches a URL suffix check.
     */
    private static final String HOOK_JS =
            "(function(){"
                    + "try{if(window.__mvHook)return;window.__mvHook=1;"
                    + "function send(u){try{if(u&&window.MovirSniff)"
                    + "window.MovirSniff.postMessage(String(u).slice(0,1800));}catch(e){}}"
                    // Subtitle payloads are tens of kilobytes; send() truncates, so they get
                    // their own channel.
                    + "function sendBig(s){try{if(window.MovirSniff)"
                    + "window.MovirSniff.postMessage(String(s));}catch(e){}}"
                    + "function b64(t){try{return btoa(unescape(encodeURIComponent(t)));}"
                    + "catch(e){return '';}}"
                    + "function store(t){try{if(!t||t.indexOf('WEBVTT')<0)return;"
                    + "window.__mv_vtt=t;}catch(e){}}"
                    + "function take(t){try{if(!t)return;var s=String(t);"
                    + "if(s.charAt(0)==='{'){try{var j=JSON.parse(s);"
                    + "if(j&&j.vtt)store(j.vtt);}catch(e){}return;}"
                    + "store(s);}catch(e){}}"
                    // Answer with the captured VTT, or with a <track> the player exposes, or
                    // by asking the provider's endpoint as the player itself would.
                    + "function reply(){try{"
                    + "if(window.__mv_vtt){sendBig('SUB|'+b64(window.__mv_vtt));return;}"
                    + "var ts=null;try{ts=document.querySelectorAll('track');}catch(e){}"
                    + "var n=0;"
                    + "function done(){try{if(window.__mv_vtt)"
                    + "sendBig('SUB|'+b64(window.__mv_vtt));else ask();}catch(e){}}"
                    + "if(ts){for(var i=0;i<ts.length;i++){try{var u=ts[i].src;"
                    + "if(!u)continue;n++;"
                    + "fetch(u).then(function(r){return r.text();}).then(take)"
                    + ".catch(function(){}).then(function(){if(--n===0)done();});"
                    + "}catch(e){}}}"
                    + "if(n===0)done();"
                    + "}catch(e){}}"
                    // The provider's own subtitle track. Its /api/player/subtitle endpoint
                    // only answers requests made from inside the player frame (it checks the
                    // X-BB-Ticket the page itself was issued), which is exactly where this
                    // code runs. Parameters mirror what the player sends: the highest-download
                    // OpenSubtitles entry, then the provider's conversion of it.
                    + "function ask(){try{var p=window.__BB_PLAYER__;"
                    + "if(!p||!p.ticket||!p.imdb)return;"
                    + "var q=parseInt(p.season,10)>0"
                    + "?('episode-'+p.episode+'/imdbid-'+p.imdb+'/season-'+p.season)"
                    + ":('imdbid-'+p.imdb);"
                    + "fetch('https://rest.opensubtitles.org/search/'+q+'/sublanguageid-eng')"
                    + ".then(function(r){return r.json();})"
                    + ".then(function(a){var b=null,n=-1;"
                    + "for(var i=0;i<a.length;i++){var e=a[i];"
                    + "if(e.SubFormat&&String(e.SubFormat).toLowerCase()!=='srt')continue;"
                    + "var d=parseInt(e.SubDownloadsCnt,10)||0;if(d>n){n=d;b=e;}}"
                    + "if(!b)return null;"
                    + "var u='/api/player/subtitle?id='+encodeURIComponent(b.IDSubtitleFile)"
                    + "+'&enc='+encodeURIComponent(b.SubEncoding||'')"
                    + "+'&lang='+encodeURIComponent(b.SubLanguageID||'en')"
                    + "+'&fps='+encodeURIComponent(b.MovieFPS||'');"
                    + "return fetch(u,{method:'POST',headers:{'X-BB-Player':'1',"
                    + "'X-BB-Ticket':p.ticket}}).then(function(r){return r.json();});"
                    + "}).then(function(j){if(j&&j.ok&&j.vtt)sendBig('SUB|'+b64(j.vtt));})"
                    + ".catch(function(){});}catch(e){}}"
                    // The player publishes its own config on window.__BB_PLAYER__, including
                    // the IMDb id and season/episode it will search subtitles with. It is
                    // not there at document start, so poll briefly and report once. The TMDB
                    // id rides along because the intro segments are keyed by it, and it is
                    // in the embed URL's path (/embed/tv/68507/1/2); the player also mirrors
                    // it in config.segmentsTmdb.
                    + "if(!window.__mvMeta){window.__mvMeta=1;var mn=0;"
                    + "var mt=setInterval(function(){mn++;"
                    + "try{var p=window.__BB_PLAYER__;"
                    + "if(p&&p.imdb&&window.MovirSniff){"
                    + "var tm='';"
                    + "try{var m=(location.pathname||'')"
                    + ".match(/\\/embed\\/(?:tv|movie)\\/(\\d+)/);if(m)tm=m[1];}catch(e){}"
                    + "if(!tm&&p.segmentsTmdb)tm=String(p.segmentsTmdb);"
                    + "window.MovirSniff.postMessage('META|'+p.imdb+'|'"
                    + "+(parseInt(p.season,10)||0)+'|'+(parseInt(p.episode,10)||0)"
                    + "+'|'+tm);"
                    + "clearInterval(mt);}}catch(e){}"
                    + "if(mn>180)clearInterval(mt);},1000);}"
                    // Capture the subtitle the player itself requests, so the app can hand
                    // VLC exactly that file instead of re-searching for a substitute.
                    + "var X=window.XMLHttpRequest&&XMLHttpRequest.prototype;"
                    + "if(X&&!X.__mv){var o=X.open;X.open=function(m,u){send(u);"
                    + "this.addEventListener('load',function(){try{"
                    + "var ct=this.getResponseHeader('content-type')||'';"
                    + "if(/subtitle|\\.vtt|\\.srt|vtt|subrip/i.test(String(u)+' '+ct)){"
                    + "var t='';try{t=(this.responseType===''||this.responseType==='text')"
                    + "?this.responseText"
                    + ":(this.response&&window.TextDecoder"
                    + "?new TextDecoder().decode(new Uint8Array(this.response)):'');}catch(e){}"
                    + "take(t);}}catch(e){}});"
                    + "return o.apply(this,arguments);};X.__mv=1;}"
                    + "var F=window.fetch;if(F&&!F.__mv){var w=function(i){"
                    + "try{send(typeof i==='string'?i:(i&&i.url));}catch(e){}"
                    + "var pr=F.apply(this,arguments);"
                    + "try{pr.then(function(r){try{"
                    + "var u=(r&&r.url)||'';"
                    + "var ct=(r.headers&&r.headers.get&&r.headers.get('content-type'))||'';"
                    + "if(/subtitle|\\.vtt|\\.srt|vtt|subrip/i.test(u+' '+ct))"
                    + "r.clone().text().then(take).catch(function(){});"
                    + "}catch(e){}}).catch(function(){});}catch(e){}"
                    + "return pr;};w.__mv=1;window.fetch=w;}"
                    + "var P=window.HTMLMediaElement&&HTMLMediaElement.prototype;"
                    + "if(P&&!P.__mvSrc){try{var d=Object.getOwnPropertyDescriptor(P,'src');"
                    + "if(d&&d.set){Object.defineProperty(P,'src',{get:d.get,"
                    + "set:function(v){send(v);return d.set.call(this,v);},configurable:true});}}"
                    + "catch(e){}P.__mvSrc=1;}"
                    // The player is a cross-origin iframe, so the app cannot touch its
                    // <video> directly. postMessage is the one channel that crosses that
                    // boundary: each frame pauses its own media, and the player frame answers
                    // a subtitle request with its own WebVTT.
                    + "if(!window.__mvMsg){window.__mvMsg=1;"
                    + "window.addEventListener('message',function(e){"
                    + "if(!e||!e.data)return;"
                    + "if(e.data==='__mv_pause'){"
                    + "var m=document.querySelectorAll('video,audio');"
                    + "for(var i=0;i<m.length;i++){try{m[i].pause();}catch(x){}}"
                    + "}else if(e.data==='__mv_sub'){"
                    + "try{reply();}catch(x){}"
                    + "}});}"
                    + "}catch(e){}})();";

    /**
     * The kill switch, installed at document start in every frame.
     *
     * Pausing a &lt;video&gt; stops sound and pictures but not the traffic: the player's segment
     * loader is JavaScript driving fetch/XHR, and it keeps filling its buffer whether the
     * element is playing or not. Measured on Chromium: with the media element paused, the
     * segment requests continued for as long as the page lived. So stopping playback means
     * stopping the fetches themselves.
     *
     * Every outbound call made after this script runs is tracked: fetch gets an
     * AbortController (the page's own signal, if any, is chained to it), XHR objects are
     * kept in a set, and WebSockets are tracked. On '__mv_abort' the frame aborts all of
     * them, clears its media elements, and stops its document from loading more. It then
     * forwards the message to its own children, because the app can only address direct
     * frames. The dead flag makes later attempts fail locally, so a retrying player cannot
     * quietly restart the download.
     *
     * The top frame is not put in the dead state: its router still has to work for the
     * back navigation, and the player never lives there. It only pauses and clears media.
     */
    private static final String ABORT_JS =
            "(function(){"
                    + "try{if(window.__mvAbortJs)return;window.__mvAbortJs=1;"
                    + "var ctls=[],xs=[],wss=[];"
                    + "function drop(a,c){for(var i=a.length-1;i>=0;i--){"
                    + "if(a[i]===c){a.splice(i,1);return;}}}"
                    + "var F=window.fetch;"
                    + "if(F&&!F.__mvTrack){var W=function(input,init){"
                    + "if(window.__mvDead)return Promise.reject("
                    + "new DOMException('aborted','AbortError'));"
                    + "var ctl=null;"
                    + "try{ctl=new AbortController();"
                    + "if(typeof Request!=='undefined'&&input instanceof Request){"
                    + "input=new Request(input,{signal:ctl.signal});init=undefined;}"
                    + "else{init=init?Object.assign({},init):{};"
                    + "var s=init.signal;"
                    + "if(s&&s.addEventListener)s.addEventListener('abort',function(){"
                    + "try{ctl.abort();}catch(e){}});"
                    + "init.signal=ctl.signal;}"
                    + "ctls.push(ctl);}catch(e){ctl=null;}"
                    + "var p=F.call(this,input,init);"
                    + "if(ctl){var done=function(){drop(ctls,ctl);};"
                    + "try{p.then(done,done);}catch(e){}}"
                    + "return p;};W.__mvTrack=1;window.fetch=W;}"
                    + "var X=window.XMLHttpRequest;"
                    + "if(X&&X.prototype&&!X.prototype.__mvTrack){"
                    + "var xo=X.prototype.open,xsnd=X.prototype.send;"
                    + "X.prototype.open=function(){"
                    + "try{xs.push(this);}catch(e){}return xo.apply(this,arguments);};"
                    + "X.prototype.send=function(){"
                    + "if(window.__mvDead){try{this.abort();}catch(e){}return;}"
                    + "var self=this;"
                    + "try{this.addEventListener('loadend',function(){drop(xs,self);});}"
                    + "catch(e){}return xsnd.apply(this,arguments);};"
                    + "X.prototype.__mvTrack=1;}"
                    + "var WS=window.WebSocket;"
                    + "if(WS&&!WS.__mvTrack){"
                    + "var C=function(u,p){var s=new WS(u,p);"
                    + "try{wss.push(s);}catch(e){}return s;};"
                    + "C.prototype=WS.prototype;C.CONNECTING=WS.CONNECTING;"
                    + "C.OPEN=WS.OPEN;C.CLOSING=WS.CLOSING;C.CLOSED=WS.CLOSED;"
                    + "C.__mvTrack=1;window.WebSocket=C;}"
                    + "window.__mvMediaStop=function(){"
                    + "try{var m=document.querySelectorAll('video,audio');"
                    + "for(var i=0;i<m.length;i++){try{m[i].pause();}catch(e){}"
                    + "try{m[i].removeAttribute('src');}catch(e){}"
                    + "try{if('srcObject' in m[i])m[i].srcObject=null;}catch(e){}"
                    + "try{m[i].load();}catch(e){}}"
                    + "var s=document.querySelectorAll('source');"
                    + "for(var j=0;j<s.length;j++){"
                    + "try{s[j].removeAttribute('src');}catch(e){}}}catch(e){}};"
                    + "function abortAll(){window.__mvDead=true;"
                    + "var a=ctls.slice();ctls.length=0;"
                    + "for(var i=0;i<a.length;i++){try{a[i].abort();}catch(e){}}"
                    + "var b=xs.slice();xs.length=0;"
                    + "for(var j=0;j<b.length;j++){try{b[j].abort();}catch(e){}}"
                    + "var c=wss.slice();wss.length=0;"
                    + "for(var k=0;k<c.length;k++){try{c[k].close();}catch(e){}}"
                    + "window.__mvMediaStop();"
                    + "try{window.stop();}catch(e){}}"
                    + "window.__mvAbort=abortAll;"
                    + "window.addEventListener('message',function(e){"
                    + "if(!e||!e.data)return;"
                    + "if(e.data==='__mv_abort'){"
                    + "try{abortAll();}catch(x){}"
                    + "try{for(var i=0;i<window.frames.length;i++){"
                    + "try{window.frames[i].postMessage('__mv_abort','*');}"
                    + "catch(x){}}}catch(x){}}});"
                    + "}catch(e){}})();";

    private FrameLayout root;
    private WebView web;
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;
    private long lastToastAt;

    /**
     * The first media URL seen since the last reset is the one worth handing to VLC: HLS
     * players fetch the master playlist first, then its variants. Keeping the first means
     * VLC gets the whole stream rather than one quality ladder step. It is reset whenever
     * the route changes or a different server is picked, so "first" always means "first of
     * the thing currently playing".
     */
    private final Object streamLock = new Object();
    private String streamUrl;
    private String latestStreamUrl;
    private int streamScore;
    /** The page the winning request came from. It is the Referer the provider insists on. */
    private String streamReferer;

    /**
     * Identity of the title, reported by the player's own config once it loads. Needed
     * because the subtitle search is keyed by an IMDb id, which appears nowhere in the page
     * URL — movir routes by TMDB id. The player frame has it in window.__BB_PLAYER__.
     */
    private String streamImdb;
    private int streamSeason;
    private int streamEpisode;
    /**
     * TMDB id of the title, taken from the player frame's embed URL. The intro segments are
     * keyed by TMDB id (not IMDb), so it is captured alongside the rest of the identity.
     */
    private String streamTmdb;

    /**
     * The player's own WebVTT, captured or fetched inside the provider frame. This is the
     * track the site itself shows, not an OpenSubtitles guess: the provider converts the
     * chosen subtitle server-side and its endpoint is ticket-gated to the frame, so only
     * code running there can obtain it. The latch is the handshake between the click and
     * the frame's reply.
     */
    private volatile String providerVtt;
    private volatile CountDownLatch providerLatch;

    /**
     * Safety ceiling for the handoff confirmation when no proxy request can arrive: the
     * intent was delivered and VLC has had time to open it.
     */
    private static final long HANDOFF_FALLBACK_MS = 4000;

    /**
     * Handoff state for "Open in VLC". Once VLC has demonstrably taken the stream, the web
     * player is killed and the page goes back one entry. The id invalidates callbacks left
     * over from an earlier tap if the button is pressed again.
     */
    private final Handler ui = new Handler(Looper.getMainLooper());
    private int handoffId;
    private boolean handoffDone;
    private boolean backDone;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setUserAgentString(USER_AGENT);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        // Honoured even though onCreateWindow already refuses: this makes the refusal
        // explicit on every WebView version instead of relying on the default of "ignore".
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true);

        // The only two things the page can reach natively. Deliberately narrow: the object is
        // also visible to the player iframes, so it exposes no data, only the action.
        web.addJavascriptInterface(new VlcBridge(), "MovirVlc");
        installStreamSniffer();

        web.setWebViewClient(new WebViewClient() {

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // Sub-frames are never vetoed here; the player lives in one.
                if (!request.isForMainFrame()) {
                    return false;
                }

                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                String host = uri.getHost();

                if ("http".equals(scheme) || "https".equals(scheme)) {
                    // Known ad landing host: refuse, whichever way it arrived.
                    if (isBlockedHost(host)) {
                        toast("Blocked ad redirect: " + host);
                        return true;
                    }
                    if (RESTRICT_TO_SITE && !isAllowedTopLevel(host)) {
                        toast("Blocked: " + host);
                        return true;
                    }
                    return false;
                }

                // intent://, market://, tel:, mailto:, whatsapp://, anything else.
                toast("Blocked external app link");
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String host = request.getUrl().getHost();
                if (host != null && isBlockedHost(host)) {
                    return new WebResourceResponse("text/plain", "utf-8",
                            new ByteArrayInputStream(new byte[0]));
                }

                // Runs on a background thread, and it does see the player iframe's requests,
                // which is the only way to learn the stream URL: the iframe is cross-origin,
                // so its DOM and its JS are unreachable. Record, return untouched. The
                // Referer of that very request is kept: the providers 404 without it, and
                // this is the one place where it can be observed rather than guessed.
                String url = request.getUrl().toString();
                if (looksLikeMedia(url)) {
                    recordStream(url, refererOf(request));
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                // Top frame only: this is where the server grid lives. Survives client-side
                // routing by itself, because the injected interval keeps running.
                view.evaluateJavascript(INJECT_JS, null);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fullscreenView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                fullscreenView = view;
                fullscreenCallback = callback;
                root.addView(fullscreenView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                web.setVisibility(View.GONE);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                hideSystemBars();
            }

            @Override
            public void onHideCustomView() {
                exitFullscreen();
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                                          boolean isUserGesture, android.os.Message resultMsg) {
                // window.open from the page or from any player iframe ends here.
                if (isUserGesture) {
                    toast("Pop-up blocked");
                }
                return false;
            }
        });

        // Downloads are refused: on a site like this they are almost always drive-by APKs.
        web.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                toast("Download blocked"));

        if (savedInstanceState != null) {
            web.restoreState(savedInstanceState);
        } else {
            web.loadUrl(HOME_URL);
        }
    }

    private static boolean isAllowedTopLevel(String host) {
        if (host == null) {
            return false;
        }
        for (String allowed : ALLOWED_TOP_LEVEL_HOSTS) {
            if (host.equals(allowed) || host.endsWith("." + allowed)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlockedHost(String host) {
        for (String blocked : BLOCKED_HOSTS) {
            if (host.equals(blocked) || host.endsWith("." + blocked)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Injects the hook into every frame and listens for what it reports. Both features are
     * version-gated, so an old WebView simply falls back to the native interception in
     * shouldInterceptRequest rather than crashing.
     */
    private void installStreamSniffer() {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(web, "MovirSniff",
                        Collections.singleton("*"),
                        (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                            if (message.getType() == WebMessageCompat.TYPE_STRING) {
                                // sourceOrigin is the frame that made the request: for the
                                // player that is the embed host, which is what the provider
                                // wants as Referer.
                                String data = message.getData();
                                if (data != null && data.startsWith("META|")) {
                                    recordMeta(data);
                                } else if (data != null && data.startsWith("SUB|")) {
                                    recordProviderSubtitle(data.substring(4));
                                } else {
                                    recordStream(data, originToReferer(sourceOrigin));
                                }
                            }
                        });
            }
        } catch (Throwable ignored) {
            // Provider without the feature; native interception is still active.
        }

        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(web, HOOK_JS, Collections.singleton("*"));
                // The kill switch needs the same reach, for the same reason: the player is
                // in a cross-origin frame, so nothing else can stop its fetches.
                WebViewCompat.addDocumentStartJavaScript(web, ABORT_JS, Collections.singleton("*"));
            }
        } catch (Throwable ignored) {
            // Same.
        }
    }

    /**
     * A stream, as opposed to a poster, a segment or an advert. Manifests and progressive
     * files only: individual .ts/.m4s segments would flood the record and are useless to VLC
     * on their own.
     */
    private static boolean looksLikeMedia(String url) {
        return scoreMedia(url) > 0;
    }

    /**
     * Higher wins. A .m3u8 always beats a .txt, because bingeapi.st serves its playlists as
     * .txt; anything served from the site's own domain is never a stream.
     */
    private static int scoreMedia(String url) {
        if (url == null || url.isEmpty()) return 0;
        String lower = url.toLowerCase();
        if (lower.startsWith("blob:") || lower.startsWith("data:") || lower.startsWith("javascript:")) {
            return 0;
        }
        String host;
        try {
            host = Uri.parse(url).getHost();
        } catch (Exception e) {
            return 0;
        }
        if (host == null || isBlockedHost(host)) return 0;
        if (host.endsWith("movir.lol") || host.endsWith("movir.stream") || host.endsWith("movir.pro")) {
            return 0;
        }

        String path = lower;
        int cut = path.indexOf('#');
        if (cut >= 0) path = path.substring(0, cut);
        cut = path.indexOf('?');
        if (cut >= 0) path = path.substring(0, cut);

        if (path.endsWith(".m3u8")) return 100;
        if (path.contains(".m3u8")) return 95;
        if (path.endsWith(".mpd")) return 90;
        if (path.endsWith(".mp4") || path.endsWith(".m4v")
                || path.endsWith(".mkv") || path.endsWith(".webm")) return 80;
        // The obfuscated providers serve a .m3u8 body under a .txt name.
        if (path.endsWith(".txt")) return 40;
        return 0;
    }

    /**
     * Extracts the Referer a WebView request carried. The map's key casing is not
     * documented, so it is matched case-insensitively — the same header arrives as
     * "Referer" and "referer" depending on the WebView build.
     */
    private static String refererOf(WebResourceRequest request) {
        try {
            for (java.util.Map.Entry<String, String> e : request.getRequestHeaders().entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("referer")) {
                    return e.getValue();
                }
            }
        } catch (Exception ignored) {
            // Some WebView builds throw on getRequestHeaders for redirects.
        }
        return null;
    }

    /** sourceOrigin is scheme://host[:port], so a trailing slash makes it a valid Referer. */
    private static String originToReferer(Uri origin) {
        if (origin == null || origin.toString().isEmpty()) return null;
        String value = origin.toString();
        if (value.equals("null")) return null;
        return value.endsWith("/") ? value : value + "/";
    }

    private void recordStream(String url, String referer) {
        int score = scoreMedia(url);
        if (score == 0) return;
        synchronized (streamLock) {
            latestStreamUrl = url;
            if (referer != null && !referer.isEmpty()) {
                streamReferer = referer;
            }
            if (streamUrl == null || score > streamScore) {
                streamUrl = url;
                streamScore = score;
            }
        }
    }

    /**
     * "META|tt5607976|1|2" from the player frame. Kept separate from the stream record
     * because it is not a URL: it identifies what is being watched, which is what the
     * subtitle search needs.
     */
    private void recordMeta(String data) {
        String[] parts = data.split("\\|");
        if (parts.length < 4) return;
        int season = 0;
        int episode = 0;
        try {
            season = Integer.parseInt(parts[2].trim());
        } catch (NumberFormatException ignored) {
        }
        try {
            episode = Integer.parseInt(parts[3].trim());
        } catch (NumberFormatException ignored) {
        }
        String imdb = parts[1].trim();
        if (imdb.isEmpty()) return;
        String tmdb = parts.length > 4 ? parts[4].trim().replaceAll("[^0-9]", "") : "";
        synchronized (streamLock) {
            streamImdb = imdb;
            streamSeason = season;
            streamEpisode = episode;
            if (!tmdb.isEmpty()) streamTmdb = tmdb;
        }
    }

    private String currentStream() {
        synchronized (streamLock) {
            return streamUrl != null ? streamUrl : latestStreamUrl;
        }
    }

    private String currentReferer() {
        synchronized (streamLock) {
            return streamReferer;
        }
    }

    /**
     * Hands the stream to VLC.
     *
     * Playlists go through the loopback proxy rather than straight to VLC, because the
     * captured URL is not playable on its own — measured on server "bang": without the
     * Referer the master is 404 and the segments are 403, and the master is XOR'd. Raw
     * progressive files (.mp4/.mkv/...) need none of that, so they are handed over
     * untouched.
     */
    private void openInVlc() {
        String url = currentStream();
        if (url == null) {
            toast("No stream yet — start a video, then tap again");
            return;
        }

        // A new attempt invalidates any callback still pending from the previous one.
        handoffId++;
        final int handoff = handoffId;
        handoffDone = false;
        backDone = false;

        String referer = currentReferer();
        String target = url;
        StreamProxy proxy = null;
        if (needsProxy(url) && referer != null) {
            try {
                proxy = StreamProxy.start(url, referer);
                ProxyService.keepAlive(this);
                target = proxy.localUrl();
                // VLC asking the proxy for the playlist is the proof the stream really was
                // passed on: the intent was not merely queued, the player opened it.
                proxy.setOnFirstRequest(() ->
                        runOnUiThread(() -> { if (handoff == handoffId) confirmHandoff(); }));
            } catch (Exception e) {
                // Port unavailable or a socket refused: the raw URL is still worth a try.
                target = url;
                proxy = null;
            }
        }
        Log.i(TAG, "handoff -> " + target + " (" + (proxy == null ? "direct" : "proxy")
                + ", referer " + referer + ")");

        // Stop the web player before handing over. Otherwise the site's own player keeps
        // decoding (and, once its JS timers are throttled, stalls anyway) while VLC pulls
        // the same episode through the proxy — two pipelines for one audience, and audio
        // from a screen the user cannot see. The top frame is reached directly; the
        // cross-origin player iframe only through postMessage, which HOOK_JS listens for.
        pauseWebPlayers();

        String imdb;
        int season;
        int episode;
        String tmdb;
        synchronized (streamLock) {
            imdb = streamImdb;
            season = streamSeason;
            episode = streamEpisode;
            tmdb = streamTmdb;
        }

        final StreamProxy active = proxy;
        final String finalTarget = target;

        // The intro skip needs the foreground service: it holds the handle on VLC's media
        // session, and it has to outlive this activity once VLC is in front. Start it here,
        // while the app is still in the foreground, rather than from the lookup thread.
        ProxyService.keepAlive(this);
        ProxyService.clearIntro();
        if (tmdb != null && !tmdb.isEmpty()) {
            final int introSeason = season;
            final int introEpisode = episode;
            new Thread(() -> {
                long[] intro = Segments.intro(tmdb, introSeason, introEpisode,
                        System.currentTimeMillis() + 4000);
                if (intro != null) ProxyService.setIntro(intro[0], intro[1]);
            }, "intro").start();
        }

        // Progressive files get no proxy, and without an id there is nothing to search.
        // Both cases go straight to VLC as before.
        if (active == null || imdb == null) {
            launchVlc(finalTarget, null, handoff);
            return;
        }

        final AtomicBoolean launched = new AtomicBoolean(false);

        // Ask the player frame for its own track first. It has the ticket and the exact
        // selection the site makes; the OpenSubtitles search below is only a fallback for
        // when the frame cannot answer in time.
        final CountDownLatch latch = new CountDownLatch(1);
        providerVtt = null;
        providerLatch = latch;
        requestProviderSubs();

        new Thread(() -> {
            String body = null;
            String ext = null;
            boolean fromProvider = false;
            try {
                latch.await(4500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
            }
            String own = providerVtt;
            if (own != null && !own.isEmpty()) {
                body = own;
                ext = "vtt";
                fromProvider = true;
            } else {
                try {
                    body = Subtitles.fetchEnglishSrt(imdb, season, episode,
                            System.currentTimeMillis() + 3000);
                    ext = "srt";
                } catch (Throwable ignored) {
                    // Never let a subtitle failure stop playback.
                }
            }
            final String sub = body == null ? null : writeSubtitleFile(body, ext, imdb, season, episode);
            if (sub != null) {
                toastOnUi(fromProvider
                        ? "Provider subtitles attached"
                        : "OpenSubtitles fallback attached");
            }
            if (launched.compareAndSet(false, true)) {
                runOnUiThread(() -> launchVlc(finalTarget, sub, handoff));
            }
        }, "subtitles").start();

        // Hard ceiling: a slow subtitle service must not delay playback. Whichever of the
        // thread and this fires first wins; the other becomes a no-op.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (launched.compareAndSet(false, true)) {
                launchVlc(finalTarget, null, handoff);
            }
        }, 8000);
    }

    /**
     * The player frame's answer to a subtitle request. Base64 because the channel carries
     * UTF-8 text; the decoded payload is exactly the VTT the site's own player uses.
     */
    private void recordProviderSubtitle(String encoded) {
        try {
            byte[] raw = Base64.decode(encoded, Base64.DEFAULT);
            providerVtt = new String(raw, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return;
        }
        CountDownLatch latch = providerLatch;
        if (latch != null) latch.countDown();
    }

    /** Asks every frame for the subtitle track it is playing; only the player frame answers. */
    private void requestProviderSubs() {
        if (web == null) return;
        String js = "(function(){try{"
                + "for(var i=0;i<window.frames.length;i++){"
                + "try{window.frames[i].postMessage('__mv_sub','*');}catch(e){}}"
                + "}catch(e){}})()";
        try {
            web.evaluateJavascript(js, null);
        } catch (Exception ignored) {
            // Page gone; the waiter's timeout handles it.
        }
    }

    /**
     * Puts the subtitle where VLC can open it and returns the absolute path.
     *
     * VLC's "subtitles_location" extra is consumed as a local path: VideoPlayerActivity
     * passes the String to MediaPlayer.addSlave(String), which wraps it in
     * Uri.fromFile(new File(path)). An http:// URL therefore becomes a nonexistent file and
     * the track silently never loads — the reason remote subtitle URLs cannot work on
     * Android. A real file can, but it has to be in shared storage: VLC opens it from its
     * own process, so our private directory is unreadable to it. MediaStore writes
     * Download/Movir without us holding any storage permission.
     *
     * @param body the subtitle text (VTT from the provider, SRT only as a fallback)
     * @param ext  file extension matching that text, so VLC picks the right parser
     * @return the absolute path, or null when the write fails; playback still goes ahead
     */
    private String writeSubtitleFile(String body, String ext, String imdb, int season,
                                     int episode) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String tag = (imdb == null || imdb.isEmpty() ? "episode" : imdb)
                .replaceAll("[^A-Za-z0-9]", "");
        String name = "movir-" + tag
                + (season > 0 ? "-s" + season + "e" + episode : "") + "." + ext;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = getContentResolver();
            Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            try {
                // Replace our previous copy. Leaving it would let the provider rename the
                // new one to "name (1).ext"; the old path we still pass would then be stale.
                resolver.delete(collection,
                        MediaStore.Downloads.DISPLAY_NAME + "=?", new String[]{name});

                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                values.put(MediaStore.Downloads.MIME_TYPE,
                        "vtt".equals(ext) ? "text/vtt" : "application/x-subrip");
                values.put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/Movir");
                values.put(MediaStore.Downloads.IS_PENDING, 1);

                Uri item = resolver.insert(collection, values);
                if (item == null) return null;
                try (java.io.OutputStream out = resolver.openOutputStream(item)) {
                    if (out == null) return null;
                    out.write(bytes);
                }
                values.clear();
                values.put(MediaStore.Downloads.IS_PENDING, 0);
                resolver.update(item, values, null, null);

                return Environment.getExternalStorageDirectory().getAbsolutePath()
                        + "/" + Environment.DIRECTORY_DOWNLOADS + "/Movir/" + name;
            } catch (Exception e) {
                return null;
            }
        }

        // API 26-28: public Downloads is an ordinary directory; same path VLC will open.
        try {
            java.io.File dir = new java.io.File(
                    Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS), "Movir");
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            java.io.File file = new java.io.File(dir, name);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
                out.write(bytes);
            }
            return file.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    private void toastOnUi(String message) {
        runOnUiThread(() -> toast(message));
    }

    private void pauseWebPlayers() {
        if (web == null) return;
        String js = "(function(){"
                + "var m=document.querySelectorAll('video,audio');"
                + "for(var i=0;i<m.length;i++){try{m[i].pause();}catch(e){}}"
                + "for(var j=0;j<window.frames.length;j++){"
                + "try{window.frames[j].postMessage('__mv_pause','*');}catch(e){}}"
                + "})()";
        try {
            web.evaluateJavascript(js, null);
        } catch (Exception ignored) {
            // Page gone; nothing to pause.
        }
    }

    /**
     * Runs once the stream is demonstrably in VLC: either the proxy saw its first request or
     * the fallback timer fired. It stops the web player for real and leaves the watch page.
     *
     * Pausing was not enough. The player's segment loader is JavaScript on fetch/XHR and
     * keeps filling its buffer while the media element is paused, so pausing only silenced
     * it. The page has to be torn down, and going back one entry does that as a side effect:
     * a new document destroys the old one, its frames, and every request they own.
     */
    private void confirmHandoff() {
        if (handoffDone || web == null) return;
        handoffDone = true;
        Log.i(TAG, "handoff confirmed: the player fetched through the proxy, leaving the page");
        stopWebPlayer();
        // A WebView that never answers the script must still leave the page; teardown
        // aborts the frames on its own.
        ui.postDelayed(this::afterWebPlayerStopped, 800);
    }

    /**
     * Kills every player in the page. The top frame only pauses and clears its own media,
     * because its router still has to run the back navigation; each child frame gets
     * '__mv_abort', which ABORT_JS turns into aborted fetches, XHRs, sockets, cleared media
     * and a dead flag that prevents retries.
     */
    private void stopWebPlayer() {
        String js = "(function(){"
                + "try{for(var i=0;i<window.frames.length;i++){"
                + "try{window.frames[i].postMessage('__mv_abort','*');}catch(e){}}}catch(e){}"
                + "try{if(window.__mvMediaStop)window.__mvMediaStop();}catch(e){}"
                + "})()";
        try {
            web.evaluateJavascript(js, value -> afterWebPlayerStopped());
        } catch (Throwable ignored) {
            afterWebPlayerStopped();
        }
    }

    /** One back entry, once, after the players have been killed. */
    private void afterWebPlayerStopped() {
        if (backDone || web == null) return;
        backDone = true;
        try {
            web.stopLoading();
        } catch (Throwable ignored) {
            // Already idle.
        }
        try {
            if (web.canGoBack()) web.goBack();
        } catch (Throwable ignored) {
            // No history to go back to; the page is still harmless now.
        }
    }

    /** A manifest needs the proxy; a plain file does not. */
    private static boolean needsProxy(String url) {
        String lower = url.toLowerCase();
        int cut = lower.indexOf('?');
        if (cut >= 0) lower = lower.substring(0, cut);
        return lower.endsWith(".m3u8") || lower.endsWith(".m3u") || lower.endsWith(".txt");
    }

    /**
     * If VLC is installed it is addressed by package so no chooser appears; otherwise the
     * system offers whatever can take an http URL.
     */
    private void launchVlc(String url, String subtitle, int handoff) {
        Intent vlc = vlcIntent(url, subtitle);
        vlc.setPackage("org.videolan.vlc");
        try {
            startActivity(vlc);
            toast(subtitle != null ? "Opening in VLC with subtitles" : "Opening in VLC");
            // The proxy request is the real confirmation; this is the ceiling for the
            // cases where there is no proxy to hear from (a progressive file, or VLC
            // failing before it fetches anything). Aborting the page is safe either way:
            // VLC already holds the URL.
            ui.postDelayed(() -> { if (handoff == handoffId) confirmHandoff(); },
                    HANDOFF_FALLBACK_MS);
            return;
        } catch (Exception ignored) {
            // Not installed, or not visible to us; fall through to a chooser.
        }

        try {
            startActivity(Intent.createChooser(vlcIntent(url, subtitle), "Open stream with"));
        } catch (Exception e) {
            toast("No app can open this stream");
        }
    }

    /**
     * "video/*" is not cosmetic. VLC only reads the "subtitles_location" extra inside
     * VideoPlayerActivity, and its StartActivity routes the intent there when the type
     * starts with "video". With no type — which is what this app used before — the extra is
     * silently dropped. Verified against VLC's current source, not the 2016 wiki:
     * VideoPlayerActivity.loadMedia() reads PLAY_EXTRA_SUBTITLES_LOCATION and calls
     * service.addSubtitleTrack(path, true), retrying on MediaPlayer.Event.Opening.
     */
    private static Intent vlcIntent(String url, String subtitle) {
        Intent intent;
        if (subtitle != null) {
            intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(Uri.parse(url), "video/*");
            intent.putExtra("subtitles_location", subtitle);
        } else {
            intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    private void copyStream() {
        String url = currentStream();
        if (url == null) {
            toast("No stream yet");
            return;
        }
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("stream", url));
            toast("Stream URL copied");
        }
    }

    /**
     * Long-press target: shows the URL that was actually captured. Worth having, because the
     * providers do not all hand out a playable URL and this is how we find out which shape
     * we got.
     */
    private void showStreamDetails() {
        String url = currentStream();
        if (url == null) {
            toast("Nothing captured yet — start a video, then long-press again");
            return;
        }
        String referer = currentReferer();
        String body = url
                + "\n\nReferer: " + (referer == null ? "(none captured)" : referer)
                + "\nProxy: " + (needsProxy(url) && referer != null
                        ? "playlist will be served to VLC from 127.0.0.1 (decrypted, Referer added)"
                        : "not used — handed to VLC as is");
        new AlertDialog.Builder(this)
                .setTitle("Captured stream")
                .setMessage(body)
                .setPositiveButton("Open in VLC", (d, w) -> openInVlc())
                .setNeutralButton("Copy", (d, w) -> copyStream())
                .setNegativeButton("Close", null)
                .show();
    }

    /**
     * Reached from the injected button. Everything here runs on a WebView JS thread, so the
     * UI work is posted to the main thread.
     */
    private final class VlcBridge {

        @JavascriptInterface
        public void open() {
            runOnUiThread(MainActivity.this::openInVlc);
        }

        @JavascriptInterface
        public void copy() {
            runOnUiThread(MainActivity.this::copyStream);
        }

        @JavascriptInterface
        public void details() {
            runOnUiThread(MainActivity.this::showStreamDetails);
        }

        /** Called on route change and on server switch: the old URL is no longer meaningful. */
        @JavascriptInterface
        public void reset() {
            synchronized (streamLock) {
                streamUrl = null;
                latestStreamUrl = null;
                streamScore = 0;
                streamReferer = null;
            }
            // Not stopActive(): the route change that follows a handoff would close the proxy
            // VLC is playing from. Only a proxy nobody has taken is released here.
            StreamProxy.releaseIfIdle();
        }
    }

    private void toast(String message) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastToastAt < TOAST_INTERVAL_MS) {
            return;
        }
        lastToastAt = now;
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private void exitFullscreen() {
        if (fullscreenView == null) {
            return;
        }
        root.removeView(fullscreenView);
        fullscreenView = null;
        web.setVisibility(View.VISIBLE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        showSystemBars();
        if (fullscreenCallback != null) {
            fullscreenCallback.onCustomViewHidden();
            fullscreenCallback = null;
        }
    }

    private void hideSystemBars() {
        View decor = getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController controller = decor.getWindowInsetsController();
            if (controller != null) {
                controller.hide(android.view.WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    private void showSystemBars() {
        View decor = getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(true);
            android.view.WindowInsetsController controller = decor.getWindowInsetsController();
            if (controller != null) {
                controller.show(android.view.WindowInsets.Type.systemBars());
            }
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        web.saveState(outState);
        super.onSaveInstanceState(outState);
    }

    @Override
    public void onBackPressed() {
        if (fullscreenView != null) {
            exitFullscreen();
            return;
        }
        if (web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            root.removeView(web);
            web.stopLoading();
            web.setWebChromeClient(null);
            web.setWebViewClient(null);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
