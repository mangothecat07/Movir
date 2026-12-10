package com.example.movir;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PictureInPictureParams;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.RectF;
import android.util.Log;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.util.Rational;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebHistoryItem;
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
    private volatile WebView web;
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;
    private long lastToastAt;

    /**
     * The player's lock state. The lock UI itself lives inside the player frame (see
     * assets/movir-gestures.js), because that is the only place that can cover the video in
     * both page and fullscreen; native only needs to know, so the back key can release a
     * locked player instead of navigating away underneath it.
     */
    private volatile boolean screenLocked;
    /**
     * The player's own rotation lock. The app always runs as FULL_SENSOR, which is the one
     * mode that follows the accelerometer even when the system rotation lock is on — that is
     * how VLC rotates with the phone while the rest of the system stays locked. This flag
     * freezes the current rotation without touching anything else, and the full lock freezes
     * it too.
     */
    private volatile boolean orientationLocked;
    /**
     * Whether one of the pages currently has a player mounted, and how big its video is,
     * reported by the injected script every 800 ms. Back pops that player into a small
     * floating window instead of leaving the page while this is true.
     *
     * The provider's own pop-out button cannot be used for this: it asks the video element
     * for picture-in-picture, and inside a WebView document.pictureInPictureEnabled is false
     * (measured in logcat: "pipApi=false", and the player hides its own button as a result),
     * so the window has to be the platform's picture-in-picture around this activity.
     */
    private volatile boolean playerLoaded;
    /**
     * The WebView whose frame reported that player. Both the page that holds the provider
     * iframe and the frame inside it belong to the same WebView, so this is the surface the
     * stream lives in — and the only one whose navigation may say the stream is gone. Popping
     * the player out gives the site a second WebView, and its page loads must not be mistaken
     * for the player's own page unloading.
     */
    private volatile WebView playerLoadedHost;
    private volatile int playerAspectW;
    private volatile int playerAspectH;
    /**
     * The floating window back leaves on screen, or null. Its WebView is the one the stream is
     * already playing in — the window only shows part of it, so nothing is reloaded.
     */
    private MiniWindow mini;
    /**
     * The WebView whose page holds a player, where that player sits inside it (CSS pixels,
     * relative to the viewport), and the viewport width it was measured against. Reported by
     * the page that holds the iframe, because a cross-origin frame cannot measure itself.
     */
    private volatile WebView playerHost;
    private volatile RectF playerRect;
    private volatile float playerInnerW;
    private volatile float playerInnerH;
    /**
     * Pages the site is done with, oldest first. A WebView can only go back within its own
     * history, and popping the player out replaces the WebView, so the pages behind it are kept
     * here and reloaded instead. Reloading is safe: the stream is in the other surface.
     */
    private final java.util.ArrayDeque<String> olderPages = new java.util.ArrayDeque<>();
    /** Set just before asking the system for the small window, so onPause leaves the WebView running. */
    private boolean pipRequested;
    /** Set while the app is handings off to an external player, so that is not taken for a home press. */
    private volatile long externalLaunchAt;
    /** Tracks web.onPause()/onResume() so the two stay balanced across the PiP transition. */
    private boolean webPaused;
    /**
     * Brightness chosen by the left-edge swipe, 0..100. -1 means untouched: the window keeps
     * following the system slider. Window brightness is a per-window override and disappears
     * with the activity, so the system value is never modified.
     */
    private volatile int gestureBrightness = -1;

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

        // The site is a portrait page: only the fullscreen player follows the accelerometer.
        // See applyOrientation().
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);

        getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        prepareWeb(web);

        if (savedInstanceState != null) {
            web.restoreState(savedInstanceState);
        } else {
            web.loadUrl(HOME_URL);
        }
    }

    /**
     * Everything a browsing WebView needs. Called for the page the user is reading and, once
     * back pops a player out, for the fresh WebView that takes its place: the live player keeps
     * the WebView it was playing in, and the site gets a new one. Sharing this setup is what
     * makes the two interchangeable.
     */
    private void prepareWeb(WebView view) {
        final WebView host = view;

        WebSettings settings = view.getSettings();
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
        cookies.setAcceptThirdPartyCookies(view, true);

        // The only two things the page can reach natively. Deliberately narrow: the object is
        // also visible to the player iframes, so it exposes no data, only the action.
        view.addJavascriptInterface(new VlcBridge(), "MovirVlc");
        // Gestures and the lock live in the player iframe too, for the same reason: it is
        // cross-origin, so the only code that can see its touches is code injected into it.
        view.addJavascriptInterface(new PlayerBridge(view), "MovirPlayer");
        installStreamSniffer(view);

        view.setWebViewClient(new WebViewClient() {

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
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                super.onPageStarted(view, url, icon);
                // A new document means the frames that reported a player are gone. Without this
                // the app would keep believing a stream is up after it has been navigated away
                // from, and treat every page as a player. onPageStarted is main-frame only.
                // Only the surface the player was reported in: while it floats, the other
                // WebView navigates constantly and must not clear it.
                if (view == playerLoadedHost) {
                    playerLoaded = false;
                    playerLoadedHost = null;
                }
                if (view == playerHost) {
                    playerHost = null;
                    playerRect = null;
                    playerInnerW = 0f;
                    playerInnerH = 0f;
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                // A new player page takes over from the floating one: two players would play
                // over each other, and the page's own player is the one on screen.
                if (mini != null && view == web && url != null && url.contains("/watch")) {
                    closeMini();
                }
                // Top frame only: this is where the server grid lives. Survives client-side
                // routing by itself, because the injected interval keeps running.
                view.evaluateJavascript(INJECT_JS, null);
            }
        });

        view.setWebChromeClient(new WebChromeClient() {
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
                host.setVisibility(View.GONE);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                hideSystemBars();
                // Fullscreen is the one place the app follows the accelerometer.
                applyOrientation();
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
        view.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                toast("Download blocked"));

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
    private void installStreamSniffer(WebView surface) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(surface, "MovirSniff",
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
                WebViewCompat.addDocumentStartJavaScript(surface, HOOK_JS,
                        Collections.singleton("*"));
                // The kill switch needs the same reach, for the same reason: the player is
                // in a cross-origin frame, so nothing else can stop its fetches.
                WebViewCompat.addDocumentStartJavaScript(surface, ABORT_JS,
                        Collections.singleton("*"));
                // Gestures and the lock. Same reach, same reason: they have to run inside
                // the provider frame, next to the <video>, because nothing outside can see
                // its touches. Kept in an asset so it stays readable and testable.
                String gestures = loadAsset("movir-gestures.js");
                if (gestures != null) {
                    WebViewCompat.addDocumentStartJavaScript(surface, gestures,
                            Collections.singleton("*"));
                }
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
        // Leaving for a handoff is not a home press; without this the player would also pop
        // out as a window behind VLC.
        externalLaunchAt = SystemClock.uptimeMillis();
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

    /**
     * The player's side of the gesture layer. Volume is the phone's media stream (the one
     * the hardware keys drive); brightness is a per-window override, never the system
     * setting. The methods are called from a WebView JS thread, so anything touching a View
     * is posted to the main thread.
     *
     * The object is visible to every frame, like MovirVlc. The worst a third-party frame can
     * do is move the volume, dim the window, or show the lock screen, and back unlocks it;
     * no data or navigation is exposed.
     */
    private final class PlayerBridge {

        /** Which WebView this surface belongs to: the page and the floating player differ. */
        private final WebView owner;

        PlayerBridge(WebView owner) {
            this.owner = owner;
        }

        @JavascriptInterface
        public int volume() {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (audio == null) return 100;
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return 100;
            int current = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            return Math.round(current * 100f / max);
        }

        @JavascriptInterface
        public void setVolume(int pct) {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (audio == null) return;
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return;
            int value = Math.round(clampPct(pct) * max / 100f);
            try {
                // No FLAG_SHOW_UI: the gesture layer draws its own percentage HUD.
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0);
            } catch (Throwable ignored) {
                // A hardware policy (DND, fixed volume) refused it; nothing else to do.
            }
        }

        @JavascriptInterface
        public int brightness() {
            int override = gestureBrightness;
            if (override >= 0) return override;
            try {
                int raw = Settings.System.getInt(getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS);
                return clampPct(Math.round(raw * 100f / 255f));
            } catch (Throwable ignored) {
                return 100;
            }
        }

        @JavascriptInterface
        public void setBrightness(int pct) {
            final int value = clampPct(pct);
            runOnUiThread(() -> {
                gestureBrightness = value;
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                // Never fully black: 0 would leave the screen unreadable with no gesture
                // target left to raise it again.
                lp.screenBrightness = Math.max(0.03f, Math.min(1f, value / 100f));
                getWindow().setAttributes(lp);
            });
        }

        @JavascriptInterface
        public void setLocked(boolean locked) {
            runOnUiThread(() -> setScreenLocked(locked));
        }

        /** The player's rotation button. Freezes orientation; every other control stays live. */
        @JavascriptInterface
        public void setOrientationLocked(boolean locked) {
            runOnUiThread(() -> {
                orientationLocked = locked;
                applyOrientation();
            });
        }

        /**
         * Where the player sits in this page, in CSS pixels, with the viewport it was measured
         * in. Back crops the live WebView to exactly this box; nothing else can know it, since
         * the player is a cross-origin iframe.
         */
        @JavascriptInterface
        public void setPlayerRect(float x, float y, float width, float height,
                                  float innerWidth, float innerHeight) {
            if (width <= 0f || height <= 0f || innerWidth <= 0f) return;
            if (playerHost != owner || playerRect == null
                    || Math.abs(playerRect.left - x) > 1f || Math.abs(playerRect.top - y) > 1f
                    || Math.abs(playerRect.width() - width) > 1f) {
                Log.i(TAG, "player box " + x + "," + y + " " + width + "x" + height
                        + " of " + innerWidth + "x" + innerHeight);
            }
            playerHost = owner;
            playerRect = new RectF(x, y, x + width, y + height);
            playerInnerW = innerWidth;
            playerInnerH = innerHeight;
            MiniWindow window = mini;
            if (window != null && owner == window.player()) {
                // The floating window's own page re-measured: its crop has to follow.
                RectF box = new RectF(playerRect);
                float innerW = innerWidth;
                float innerH = innerHeight;
                runOnUiThread(() -> {
                    if (mini == window) window.update(box, innerW, innerH);
                });
            }
        }

        /** The page no longer holds a player: a route change, or a navigation away. */
        @JavascriptInterface
        public void clearPlayerRect() {
            if (playerHost != owner) return;
            playerRect = null;
            playerInnerW = 0f;
            playerInnerH = 0f;
        }

        /**
         * Called by the injected script while a player is mounted, and again with false when
         * it unmounts. The size is the video's intrinsic size, used to shape the small window.
         * No UI work: these fields are read on the next back press.
         */
        @JavascriptInterface
        public void setPlayerLoaded(boolean loaded, int width, int height) {
            Log.i(TAG, "player loaded=" + loaded + " " + width + "x" + height);
            playerLoaded = loaded;
            playerLoadedHost = owner;
            // A player came up on the page the user is looking at. The floating window is then
            // a second player for the same site, so it is closed: one stream at a time, and the
            // page's own player is the one on screen. This has to be the frame's report rather
            // than the route, because the site changes pages client-side and no navigation
            // callback fires for it.
            if (loaded && owner == web && mini != null) {
                runOnUiThread(MainActivity.this::closeMini);
            }
            if (loaded && width > 0 && height > 0) {
                playerAspectW = width;
                playerAspectH = height;
            }
        }

        /**
         * One line per layout describing where the injected buttons actually are. Kept as a
         * log rather than removed debug code: the overlays live in a third-party page, so a
         * geometry change there is the first thing to check when a control misbehaves.
         */
        @JavascriptInterface
        public void diag(String message) {
            Log.i(TAG, "player overlay " + message);
        }
    }

    private static int clampPct(int value) {
        return value < 0 ? 0 : (value > 100 ? 100 : value);
    }

    /**
     * Tracks the lock for the back key. Everything visible is drawn by the injected player
     * script inside the frame, which also blocks the player's own controls while locked;
     * unlocking from here (back) is broadcast so that script can drop its blocker.
     */
    private void setScreenLocked(boolean locked) {
        if (locked == screenLocked) return;
        screenLocked = locked;
        // The full lock freezes rotation as well; releasing it returns to whatever the
        // rotation button says (its own lock, or free rotation).
        applyOrientation();
        if (!locked) broadcastToFrames("__mv_unlocked");
    }

    /**
     * Applies the orientation policy. Free rotation belongs to the fullscreen player only:
     * there the app runs as FULL_SENSOR, which keeps following the accelerometer and ignores
     * the system rotation lock (verified against the manifest docs: "The sensor is used even
     * if the user locked sensor-based rotation"). Everywhere else — the site, the floating
     * window — the app stays portrait, so turning the phone while browsing does not turn the
     * page. SCREEN_ORIENTATION_LOCKED freezes at the rotation the display has at that moment,
     * so the buttons lock whatever the user is currently looking at rather than forcing
     * landscape.
     */
    private void applyOrientation() {
        int wanted;
        if (screenLocked || orientationLocked) {
            wanted = ActivityInfo.SCREEN_ORIENTATION_LOCKED;
        } else if (fullscreenView != null) {
            wanted = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR;
        } else {
            wanted = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        }
        if (getRequestedOrientation() != wanted) {
            setRequestedOrientation(wanted);
        }
    }

    /** Delivers a control message to every direct child frame, which is where the player is. */
    private void broadcastToFrames(String message) {
        // While the player is popped out it lives in its own WebView, so both surfaces are fed:
        // whichever one holds the player has a frame to receive it.
        broadcastTo(web, message);
        if (mini != null) broadcastTo(mini.player(), message);
    }

    private void broadcastTo(WebView target, String message) {
        if (target == null) return;
        // The top page is usually the direct parent of the player iframe, and it is not one of
        // its own frames, so it gets the message directly as well.
        String js = "(function(){try{"
                + "try{window.postMessage('" + message + "','*');}catch(e){}"
                + "for(var i=0;i<window.frames.length;i++){"
                + "try{window.frames[i].postMessage('" + message + "','*');}catch(e){}}"
                + "}catch(e){}})()";
        try {
            target.evaluateJavascript(js, null);
        } catch (Exception ignored) {
            // Frame gone mid-lock; the next page load starts unlocked anyway.
        }
    }

    private String loadAsset(String name) {
        try (java.io.InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            return out.toString("UTF-8");
        } catch (Throwable t) {
            Log.w(TAG, "gesture asset missing: " + name, t);
            return null;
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
        // Back to the portrait site.
        applyOrientation();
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
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        // The crop is measured against the viewport the player was reported in, so a rotation
        // invalidates it. Expanding is the honest answer: the stream goes back to full size,
        // where it was always going to be watched.
        if (mini != null) expandMini();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        web.saveState(outState);
        super.onSaveInstanceState(outState);
    }

    @Override
    public void onBackPressed() {
        // Inside the small window back belongs to the system: it expands or closes it.
        if (isInPictureInPictureMode()) {
            super.onBackPressed();
            return;
        }
        // The lock screen owns back: leaving the page while it is up would be an escape from
        // the lock without the padlock, and the page would keep playing unseen.
        if (screenLocked) {
            setScreenLocked(false);
            return;
        }
        if (fullscreenView != null) {
            exitFullscreen();
            return;
        }
        // Back leaves the page but not the stream: the player is cropped into the floating
        // window, untouched, and the site continues underneath in a WebView of its own.
        // playerHost must be the surface on screen: while the player is floating, the live
        // player belongs to the other WebView and its box says nothing about this page.
        if (mini == null && playerHost == web && playerLoaded && playerRect != null
                && (web.canGoBack() || !olderPages.isEmpty()) && popOut()) {
            return;
        }
        if (web.canGoBack()) {
            web.goBack();
            return;
        }
        String previous = olderPages.pollLast();
        if (previous != null) {
            web.loadUrl(previous);
            return;
        }
        if (mini != null) {
            // Nothing left to navigate to, but the stream is still up: closing the window is
            // what the user means by back here.
            closeMini();
            return;
        }
        super.onBackPressed();
    }

    private final MiniWindow.Host miniHost = new MiniWindow.Host() {
        @Override
        public void onMiniClose(MiniWindow window) {
            closeMini();
        }

        @Override
        public void onMiniExpand(MiniWindow window) {
            expandMini();
        }
    };

    /**
     * Back with a stream up. The page on screen is left, but its WebView is not: it keeps the
     * player, and the site is handed a second WebView that loads the page back is going to.
     * That is the only way to keep the stream running — the player is an iframe of the page, so
     * navigating that page (or copying it anywhere) destroys the frame and restarts playback.
     */
    private boolean popOut() {
        if (mini != null || playerRect == null) return false;
        WebView playing = web;
        String previous = previousPage(playing);
        Log.i(TAG, "popOut prev=" + previous + " rect=" + playerRect
                + " host=" + (playerHost == web) + " loaded=" + playerLoaded);
        if (previous == null) return false;

        WebView site = new WebView(this);
        prepareWeb(site);
        root.addView(site, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web = site;
        openMini(playing);
        site.loadUrl(previous);
        return true;
    }

    /** Wraps the playing WebView in the corner window and points the window at the player box. */
    private boolean openMini(WebView playing) {
        RectF rect = playerRect;
        float innerWidth = playerInnerW;
        float innerHeight = playerInnerH;
        if (mini != null || rect == null || innerWidth <= 0f || innerHeight <= 0f) return false;

        root.removeView(playing);
        MiniWindow window = new MiniWindow(this, playing, rect, innerWidth, innerHeight);
        window.setHost(miniHost);
        int width = MiniWindow.initialWidth(this);
        int height = window.naturalHeight(width);
        root.addView(window, new FrameLayout.LayoutParams(width, height));
        window.place(width, height);

        int margin = dp(12);
        window.setX(Math.max(0, root.getWidth() - width - margin));
        window.setY(Math.max(0, root.getHeight() - height - margin));
        mini = window;
        // Lock, rotation and the swipe HUD belong to a full-size player; in a 180px window they
        // would cover the video. The player's own controls stay, and work: a tap goes through.
        broadcastTo(playing, "__mv_pip");
        return true;
    }

    /** Closes the floating window and stops the stream it was showing. */
    private void closeMini() {
        MiniWindow window = mini;
        mini = null;
        if (window == null) return;
        WebView playing = window.detachPlayer();
        root.removeView(window);
        window.release();
        if (playerHost == playing) {
            playerHost = null;
            playerRect = null;
            playerInnerW = 0f;
            playerInnerH = 0f;
        }
        if (playerLoadedHost == playing) {
            playerLoaded = false;
            playerLoadedHost = null;
        }
        stopWebView(playing);
    }

    /** Puts the floating player back in the page, full size, and drops the site's WebView. */
    private void expandMini() {
        MiniWindow window = mini;
        mini = null;
        if (window == null) return;
        WebView playing = window.detachPlayer();
        root.removeView(window);
        window.release();

        WebView site = web;
        web = playing;
        if (site != null) {
            root.removeView(site);
            stopWebView(site);
        }
        root.addView(playing, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        playerHost = playing;
        broadcastTo(playing, "__mv_unpip");
    }

    private void stopWebView(WebView view) {
        if (view == null) return;
        try {
            view.stopLoading();
            view.setWebChromeClient(null);
            view.setWebViewClient(null);
            view.loadUrl("about:blank");
            view.destroy();
        } catch (Throwable ignored) {
            // Already torn down.
        }
    }

    /**
     * The page one step back, taking it out of the list it lives in. The site is a single-page
     * app, so its history is the only record of where the user has been; when the player is
     * popped out, that WebView stops being the one on screen, and everything behind the current
     * entry is copied here so the new WebView can still walk back through the site.
     */
    private String previousPage(WebView from) {
        WebBackForwardList list = from.copyBackForwardList();
        int index = list.getCurrentIndex();
        if (index > 0) {
            for (int i = 0; i < index - 1; i++) {
                WebHistoryItem item = list.getItemAtIndex(i);
                String url = item == null ? null : item.getUrl();
                if (url != null && !url.startsWith("about:") && !olderPages.contains(url)) {
                    olderPages.addLast(url);
                }
            }
            WebHistoryItem previous = list.getItemAtIndex(index - 1);
            String url = previous == null ? null : previous.getUrl();
            if (url != null && !url.startsWith("about:")) {
                while (olderPages.size() > 64) olderPages.pollFirst();
                return url;
            }
        }
        return olderPages.pollLast();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * The home key. This is the one gesture that turns the player into a window of its own,
     * outside the app: pressing home with a stream mounted leaves the player floating on the
     * launcher, exactly as YouTube does, and the activity is never finished by it.
     */
    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (SystemClock.uptimeMillis() - externalLaunchAt < 1500) return;
        // A stream, not merely a page: playerRect is withdrawn when the document holding the
        // player goes away, so a browse page never opens the system window.
        if (mini == null && (playerRect == null || !playerLoaded || playerHost != web)) return;
        if (isInPictureInPictureMode()) return;
        enterPlayerWindow();
    }

    /**
     * Shrinks the activity into the system's picture-in-picture window, which keeps rendering
     * and playing: a mini player of the exact stream the user was watching, paused or not.
     *
     * Back fires before any player code could run, so this cannot go through the player's own
     * button — and that button could not work here anyway, since requestPictureInPicture()
     * needs a user gesture inside the frame and a WebView does not expose the API at all.
     */
    private boolean enterPlayerWindow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
        PictureInPictureParams params;
        try {
            PictureInPictureParams.Builder builder = new PictureInPictureParams.Builder();
            int w = playerAspectW;
            int h = playerAspectH;
            if ((w <= 0 || h <= 0) && playerRect != null) {
                // The frame reports its own video size; the page's box is the fallback, and for
                // the floating window it is the only one there is.
                w = Math.round(playerRect.width());
                h = Math.round(playerRect.height());
            }
            if (w > 0 && h > 0) {
                // The platform throws for ratios outside 0.418..2.39, so near-square videos
                // simply keep the window's default shape.
                double ratio = (double) w / (double) h;
                if (ratio >= 0.42 && ratio <= 2.39) {
                    builder.setAspectRatio(new Rational(w, h));
                }
            }
            params = builder.build();
            setPictureInPictureParams(params);
        } catch (Exception e) {
            Log.w(TAG, "picture-in-picture params rejected: " + e);
            return false;
        }
        pipRequested = true;
        boolean entered;
        try {
            entered = enterPictureInPictureMode(params);
        } catch (Exception e) {
            Log.w(TAG, "picture-in-picture refused: " + e);
            entered = false;
        }
        if (!entered) pipRequested = false;
        return entered;
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, Configuration config) {
        super.onPictureInPictureModeChanged(inPip, config);
        pipRequested = false;
        // In the small window the gesture layer has nothing to do: taps there open the system
        // menu, so the lock and rotation buttons would only be in the way.
        if (inPip) {
            applyWindowMode(true);
        } else {
            // Reported while the activity is still settling: MIUI calls this with false
            // moments after entering the window. Re-reading the real state is the only thing
            // that can tell the two apart, so the exit is applied shortly afterwards.
            root.postDelayed(() -> {
                if (!isInPictureInPictureMode()) applyWindowMode(false);
            }, 600);
        }
    }

    /**
     * Everything that changes when the activity is (or stops being) the system's small window:
     * the injected buttons are pointless there, and the floating player takes the whole surface
     * so the window shows the video rather than a scaled screenshot of the site.
     */
    private void applyWindowMode(boolean inPip) {
        broadcastToFrames(inPip ? "__mv_pip" : "__mv_unpip");
        if (mini != null) {
            web.setVisibility(inPip ? View.GONE : View.VISIBLE);
            mini.setImmersive(inPip);
        }
        if (!inPip) {
            applyOrientation();
            resumeWeb();
        }
    }

    /** web.onPause(), once, and only when the WebView is not being shown in the small window. */
    private void pauseWeb() {
        if (webPaused || web == null) return;
        webPaused = true;
        web.onPause();
    }

    private void resumeWeb() {
        if (!webPaused || web == null) return;
        webPaused = false;
        web.onResume();
    }

    @Override
    protected void onPause() {
        // Pausing the WebView is what stops the page; the small window is still showing it,
        // so that has to be skipped while it is up or the mini player would freeze on the
        // last frame it painted.
        if (!isInPictureInPictureMode() && !pipRequested) {
            pauseWeb();
            // The floating window is a second WebView, so it needs the same treatment: without
            // this its audio would keep playing from a backgrounded app.
            if (mini != null) mini.player().onPause();
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumeWeb();
        if (mini != null) mini.player().onResume();
    }

    @Override
    protected void onStop() {
        // Dismissed from the small window without ever coming back to the foreground.
        if (!isInPictureInPictureMode()) pauseWeb();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        closeMini();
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
