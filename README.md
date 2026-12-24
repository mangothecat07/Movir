# Movir

A single-WebView Android shell around `https://movir.lol/`.

Not a port of the site — a browser window with no chrome. The site stays a site; the app
is an icon, a window, and a set of navigation rules.

## Build

The toolchain is already on this machine; nothing needs downloading.

```
SDK        D:\developer            platforms android-30..36.1, build-tools 34-36.1
JDK        D:\Java                 21.0.1   (JAVA_HOME in the shell points at JDK 8 — don't use it)
Gradle     9.2.1                  cached in C:\Users\Kunal\.gradle\wrapper\dists
AGP        9.0.1                  in gradle/libs.versions.toml
```

From `cmd.exe`:

```
cd /d D:\codes\apps\Movir
set "JAVA_HOME=D:\Java"
gradlew.bat assembleDebug
```

Output: `app\build\outputs\apk\debug\app-debug.apk` — **1.34 MB**, and about 1.22 MB of that is
the dex (androidx.webkit plus the androidx.core and Kotlin runtime it pulls in; our own code is
4 classes). A debug build is never shrunk, so that is the worst case. If an incremental build
produces a larger file (~2.1 MB), it is Gradle reusing the old archive and leaving zero padding
behind — `clean` fixes it, the content is identical.

Install with `adb install -r app\build\outputs\apk\debug\app-debug.apk`, or copy the APK
to the phone and tap it.

`JAVA_HOME` **must** be JDK 17+ for AGP 9; the machine-wide value is JDK 8 and fails with a
confusing "Unsupported class file major version".

## App settings

| | |
|---|---|
| applicationId | `com.example.movir` |
| minSdk | 26 |
| compileSdk | 36.1 (wizard default; installed) |
| targetSdk | 34 — deliberately below 35 |

`targetSdk 35+` switches on Android 15's forced edge-to-edge: the WebView draws under the
status and navigation bars and the fullscreen video surface sizes itself badly. Everything
here works at 34. Bumping it means adding window-inset handling to `MainActivity` first.

## What is blocked, and why

Measured on the live homepage rather than assumed:

- **7 `window.open(...)` calls**, all to ad landing pages, fired on poster click, hero play,
  player control and search. Capped at 14 per session with a 2.5–14 s cooldown.
  Landing hosts: `directyp.org` and `asiafilm.org` (adsterra), `geniusdexchange.com`
  (monetag).
- **11 `target="_blank"` anchors**: 8 share buttons (twitter, reddit, whatsapp, telegram,
  discord), 2 `clazimtype.com` promo banners, 1 internal.
- **0 meta refresh**, **0 scripted top-frame redirect** to an outside domain. The only
  external top-level navigation is `movir.pro` → `movir.lol`.
- The player is always an **iframe** — `vidlink.pro`, `vidy.st`, `cinemaos.tech`,
  `cinesrc.st`, `bingeapi.st`, `embedmaster.link`, `freemoviesstreaming.site`. The top frame
  never leaves movir.lol to play a video.

So the ads escape through new windows, and that is what gets refused:

| rule | where | effect |
|---|---|---|
| no new windows | `onCreateWindow` → `false`, plus `setSupportMultipleWindows(true)` | `window.open` from the page or any player iframe does nothing. **Primary defence.** |
| ad landing hosts | `shouldOverrideUrlLoading` + `shouldInterceptRequest` | the four hosts above, matched by suffix, get an empty response |
| non-web schemes | `shouldOverrideUrlLoading` | `intent://`, `market://`, `tel:`, `mailto:` dropped — the usual route to a Play Store or APK prompt |
| downloads | `setDownloadListener` | refused |
| in-app navigation | `shouldOverrideUrlLoading` | **allowed**, so the site keeps working |

Optional hard mode: `RESTRICT_TO_SITE = true` in `MainActivity.java` allows top-level
navigation only to `movir.lol`, `movir.stream`, `movir.pro` (the three domains the site
declares as main/mirror/redirector). Off by default — it breaks a legitimate provider
without stopping a single ad that the new-window rule doesn't already stop.

Known casualty: the share buttons do nothing, since they are `target=_blank`. That is the
price of refusing every new window; a per-host exception for share links is possible if it
ever matters.

## Open in VLC

A button is injected into the server picker on the watch page (`#player-servers-grid`), full
width under the server cards, orange, labelled **Open in VLC**. Tap it and the sniffed stream
opens in the VLC app. Long-press it to see the captured URL, its Referer, and whether the
proxy will be used.

**How the URL is obtained.** The player is a cross-origin iframe (`vidlink.pro`, `vidy.st`,
`bingeapi.st`, …), so its DOM and its JavaScript are unreachable from the app — fetching the
iframe's `src` returns a 20–70 KB HTML page with no media URL in it, because the URL only
exists inside the page at runtime.

What works is hooking the three ways a URL gets loaded *from inside every frame*:

```js
XMLHttpRequest.prototype.open   // hls.js and most players
window.fetch
HTMLMediaElement.prototype.src  // native <video src="...">
```

Injected with `WebViewCompat.addDocumentStartJavaScript(web, HOOK_JS, setOf("*"))` — the
wildcard origin rule is what reaches cross-origin iframes — and reported back through
`WebViewCompat.addWebMessageListener`. `shouldInterceptRequest` stays as a second net.

**Scoring**, because a URL's shape is not reliable:

| shape | score |
|---|---|
| `.m3u8` | 100 |
| contains `.m3u8` | 95 |
| `.mpd` (DASH) | 90 |
| `.mp4`, `.m4v`, `.mkv`, `.webm` | 80 |
| `.txt` | 40 |

Highest wins, earliest wins ties, so the master playlist still beats its variants. The `.txt`
case is not hypothetical: **`bingeapi.st` rewrites `master.m3u8` to `master.txt`** before
requesting it, and XOR-decrypts the response with a 32-byte key baked into its bundle. Under
the old suffix check that file could never be recognised — which is why the button reported
"no stream" on every server.

The record is cleared when the route changes and when `APP.switchEmbedServer` is called (the
injected script wraps it), so after switching servers the button points at the new one.

**Long-press** the button to see the captured URL in a dialog, with the Referer that was seen
and whether the proxy will be used. That is also the diagnostic.

**Flow:** tap a server → press play in the web player (that is what makes the manifest get
requested) → back to the server picker → **Open in VLC**.

### The proxy (why the raw URL is not enough)

Handing the captured URL to VLC directly does not work, and this was measured on server
`bang` rather than assumed. The URL the phone captured was a `.txt` on a `workers.dev` host;
here is what the provider does with it:

| request | without Referer | with `Referer: https://bingeapi.st/` |
|---|---|---|
| master playlist | **404** | 200, `text/plain`, 4,575 bytes of ciphertext |
| master, XOR'd with the 32-byte key | — | `#EXTM3U`, 4,575 bytes of real HLS |
| variant playlist (`.m3u8`) | **404** | 200, 674 KB, plain — **not** encrypted |
| fMP4 init segment (`EXT-X-MAP`) | **403** | 200, 895 B, `ftyp iso5` |
| media segment (`.html`!) | **403** | 200, 347,998 B, `styp msdh` — real fMP4 |

Three separate walls: a header an `ACTION_VIEW` intent cannot carry, a cipher, and segments
that are real media disguised as `.html` with a `text/html` content type. So the app runs a
**loopback HTTP proxy** (`StreamProxy`) and hands VLC `http://127.0.0.1:<port>/master.m3u8`:

- fetches with `Referer` + `Origin` + the browser user agent,
- `Accept-Encoding: identity` — required, the XOR is applied to stored bytes, so a gzip
  stream would decode to nothing,
- XOR-decrypts the playlist when it does not start with `#EXTM3U`, and retries `.txt`↔`.m3u8`
  if the first form 404s,
- rewrites **every** URI — segment lines, and the `URI="…"` inside `#EXT-X-MEDIA`,
  `#EXT-X-MAP`, `#EXT-X-KEY` — to its own `/s/<base64>.<ext>` form, so child requests keep the
  Referer too,
- labels media `application/octet-stream` rather than the lying `text/html`,
- forwards `Range` (measured: upstream answers `206` with `Content-Range`), so seeking does
  not re-download the segment,
- streams segments through in 32 KB chunks; only playlists are held in memory.

The URL a playlist carries grows about a third because of the base64. Harmless — 917 KB for
841 segments — and stateless, so VLC can re-request any child without the proxy keeping a map.

Because the proxy lives in this app's process and launching VLC parks that process in the
cached state, `ProxyService` keeps it in the foreground with a low-importance notification.
Without it Android could kill the process mid-episode and the stream would stop. The
notification has a **Stop** action.

Progressive files (`.mp4`, `.mkv`, `.webm`, `.m4v`) skip the proxy entirely — they need none
of this, and going direct keeps seeking native.

#### What the proxy costs at startup, measured

`tools/latency` runs the shipped `StreamProxy` against a local origin with an adjustable
first-byte delay, and times the same four-request HLS chain (master → variant → init →
segment) both with and without the proxy. The delay stands in for the provider's network
time; it hits both paths equally and cancels in the difference.

| upstream delay | direct to first byte | via proxy | added |
|---|---|---|---|
| 0 ms (loopback only) | 4.5 ms | 8.3 ms | **+3.7 ms** |
| 100 ms | 433.7 ms | 433.4 ms | −0.3 ms |
| 300 ms | 1243.0 ms | 1244.3 ms | +1.3 ms |

Even with the origin on loopback, the proxy adds about **1 ms per request** — one extra TCP
hop plus the rewrite. Once the provider's own latency is in the picture (any real network
adds tens of milliseconds per request), the proxy's share of startup is under a millisecond,
i.e. inside the measurement noise.

It also does not buffer segments. An 8 MB segment reaches the first byte at 3.3 ms through
the proxy versus 1.6 ms direct, and moves at 117 MB/s versus 211 MB/s — both roughly a
gigabit, far above the ~7 Mbps the 1080p rung needs. The proxy is only ever a bottleneck on
a segment if the phone's own CPU cannot copy a few hundred KB per second, which is not a
case worth designing for.

The real startup delay is not the proxy at all: `openInVlc` waits for the subtitle before it
launches VLC, up to 4.5 s for the player frame plus a 3 s OpenSubtitles fallback, with an
8 s hard ceiling. That trade is deliberate — VLC cannot be handed a subtitle after playback
has begun, so the file has to exist before the intent fires.

### Quality and audio

The proxy rewrites the master playlist down to a single video rung, because an
`ACTION_VIEW` intent cannot carry a quality preference and the top rung is the wrong default
here. Measured ladder on server `bang`:

| rung | bitrate | codec |
|---|---|---|
| 640×360 | 0.85 Mbps | `avc1.4D001E` |
| 1280×720 | 3.0 Mbps | `avc1.64001F` |
| **1920×1080** | 7.2 Mbps | `avc1.640028` |
| 3840×2160 | **23.3 Mbps** | `hvc1` HEVC, **HDR (PQ)** |

`PREFERRED_HEIGHT = 1080` picks the exact rung if present, otherwise the largest one that
does not exceed it, otherwise the smallest one above. So the 4K HEVC/HDR rung — the one most
likely to stutter, and the one that drags in an HDR-to-SDR conversion on phones that cannot
do it well — is not offered to VLC at all. Verified: the served master has exactly one
`#EXT-X-STREAM-INF`, `RESOLUTION=1920x1080`, `CODECS="avc1.640028,mp4a.40.2"`, and ffmpeg
decodes 5 s of it through the proxy without a decoding error.

Dropping a rung also means dropping its URI: an early version of this left the URI lines of
the discarded variants behind, which is invalid HLS.

Audio and subtitle renditions referenced by the kept rung are kept; the English one is forced
to `DEFAULT=YES` and the rest to `DEFAULT=NO`. On `bang` this is a no-op — it ships exactly
one audio track, `ENGLISH 2.0`, already default.

### Subtitles: they are external, and the app now fetches them itself

This section used to say subtitles were impossible, based on the master playlist and on
greping `movir.lol`'s bundle. That conclusion was wrong, and it is worth recording why,
because the mistake is instructive: **absence from the HLS manifest proves nothing.** The
player attaches subtitles outside the stream.

Measured from the player bundle and confirmed against the live service:

```
GET https://rest.opensubtitles.org/search/episode-<e>/imdbid-<tt>/season-<s>/sublanguageid-eng
POST /api/player/subtitle?id=<IDSubtitleFile>&enc=<enc>&lang=<lang>&fps=<fps>
     X-BB-Player: 1
     X-BB-Ticket: <window.__BB_PLAYER__.ticket>
```

The POST is gated on a per-page-load ticket, so it is useless to an external player — but the
app itself has a player frame open, and that frame holds the ticket. So the subtitle route
runs there:

1. The injected hook reads `window.__BB_PLAYER__` in the player frame and reports
   `META|<imdb>|<season>|<episode>` — the IMDb id exists nowhere in movir's URL, which is
   keyed by TMDB id.
2. On **Open in VLC**, the app asks the player frame for the subtitle it is using. The hook
   patches `fetch`/`XMLHttpRequest` and keeps any response body that is WebVTT, so the exact
   file the site's own player fetched is already in hand. If nothing was captured yet, the
   hook repeats the player's own call — OpenSubtitles search, then
   `POST /api/player/subtitle?id=…&enc=…&lang=…&fps=…` with `X-BB-Player: 1` and the page's
   `X-BB-Ticket`.
3. That VTT is written to `Download/Movir/movir-<imdb>-s<season>e<episode>.vtt` through
   `MediaStore`, so the app itself needs no storage permission. If the frame does not answer
   within 4.5 s, the app falls back to `Subtitles.fetchEnglishSrt()` and writes an `.srt`
   (the toast says which one it used).
4. VLC is launched with `type="video/*"` and the extra `subtitles_location` set to the
   **absolute path** of that file.

The distinction matters. A direct OpenSubtitles download is the most-downloaded English SRT
for that episode — not necessarily the track the provider selected, converted or synced. The
provider's own endpoint is the only source of *its* subtitles, and it only answers code
running inside the player frame.

Step 4 is where the obvious approaches fail. `VideoLAN`'s 2016 intent page documents
`subtitles_location`, and VLC does read it — but only inside `VideoPlayerActivity` (reached
only when the intent type starts with `video`), and it hands the value to
`MediaPlayer.addSlave(int, String, boolean)`, which is:

```
addSlave(type, Uri.fromFile(new File(path)), select)
```

An `http://` URL therefore becomes `file:///…/http:/…`, a path that does not exist, and the
track silently never loads. The URL-capable overload (`addSlave(int, Uri, boolean)`) is only
reached from VLC's own subtitle-picker result, not from any intent. So a remote subtitle URL
cannot work on VLC Android, full stop; a local file can. VLC must be able to read the file,
which is why it goes in shared Downloads rather than the app's private directory — and why
VLC needs storage access, which VLC asks for itself on first use.

Two plausible alternatives were checked and are dead:

- **`#EXT-X-MEDIA:TYPE=SUBTITLES` in the HLS master** — VLC's HLS parser says
  `/* Subtitles unsupported for now */`.
- **A proxy-served M3U carrying `#EXTVLCOPT:input-slave=<url>`** — VLC Android expands the
  playlist itself and rebuilds each entry with `mediaFactory.getFromUri(uri)`, dropping
  per-item options. Only slaves survive that rebuild, and no playlist text format adds one.

Measured on the fallback path for His Dark Materials S01E02 (`tt5607976`):

| check | result |
|---|---|
| English tracks available | 18 |
| chosen track | 113,248 downloads, SRT, UTF-8 |
| download size | 19,298 B gzip (no key, no session) |
| SRT written to disk | 41,147 chars, 659 cues |
| SRT parsed as subtitles (harness) | `codec_name=webvtt`, `codec_type=subtitle` |

Playback is never held hostage to that service: the provider's frame gets 4.5 s, the
OpenSubtitles fallback 3 s, and an 8 s hard ceiling launches VLC without subtitles. A failure
costs nothing but a missing track.

**Limits.** Only English is requested, which is what was asked for. The search endpoint
returns SRT only, so a provider that served image subtitles would need a different route —
none of the tested ones do. Sync depends on the chosen track matching the release's framerate;
`MovieFPS` is in the search results if that ever needs to be filtered on.

### Skipping the intro (and why it is not chapters)

The provider's player grows a **Skip Intro** button. That is not chapter navigation: the
player bundle fetches the timings itself, from a public endpoint keyed by TMDB id, season and
episode:

```
GET https://api.theintrodb.org/v3/media?tmdb_id=68507&season=1&episode=2
200 {"tmdb_id":68507,"type":"tv","season":1,"episode":2,
     "intro":[{"start_ms":128226,"end_ms":217548}],
     "credits":[{"start_ms":3283000,"end_ms":null}]}
```

No key, no ticket, 146 bytes. The app makes the same call (`Segments.intro`) once it knows the
title, and knows the title because the hook reads the TMDB id out of the embed URL
(`/embed/tv/68507/1/2`) and reports it with the rest of the identity in `META|…`.

**Chapters were the first idea and they cannot work.** Handing VLC a chapter list would be the
natural way to make "next chapter" mean "past the intro", and HLS cannot carry one. Worse,
VLC could not show it anyway: the HLS path is the adaptive demuxer, and
`modules/demux/adaptive/Streams.cpp`, `adaptive.cpp` and `PlaylistManager.cpp` contain **no**
`seekpoint`, `title_info` or chapter code at all. VLC Android fills its chapter buttons from
`svc.getChapters()`, which only returns what a demuxer reported, so even rewriting the fMP4
init segment to carry a `chpl` chapter box would be ignored. That avenue is closed.

Starting playback at the intro's end is not the answer either, and the measured data says why:
the intro starts at **2:08**, so launching at 3:37 would silently drop the first two minutes
of the episode.

What does work is the control surface VLC already exposes for Android Auto. `PlaybackService`
is an exported `MediaBrowserService`, its `MediaSession` publishes position and playback state,
and `MediaSessionCallback.onSeekTo` is implemented as `seek(pos)`. So the app binds to it with
`MediaBrowserCompat`, takes the session token, and evaluates the same rule the provider's
button uses:

- the button is visible for `start <= t < start + 0.75 × (end − start)`, and tapping it seeks
  to `end` — that is in the provider's own bundle, not a guess;
- this app skips one second after that window opens and stops one second before it closes,
  i.e. `t ∈ [start + 1 s, start + 0.75 × (end − start) − 1 s)`;
- it skips once per playback. There is no usable position to tell a first pass from a rewind,
  so revisiting the intro is left alone (see below), and a user seek disarms the skip.

Position does *not* come from VLC. The session is used only to deliver the seek; its reported
position is not usable on this build. Measured on the phone, with the same episode that
showed the bug:

- `PlaybackService` published `position=0` on every update it sent — at 21:53:15, again at
  21:53:52, and again at 21:56:01. Nothing in between. So "published position + elapsed ×
  speed" was a stopwatch restarted by each publish, not a playback position.
- It had been `PLAYING` for two minutes before the first frame appeared, which the stopwatch
  could not know.
- Ground truth came from the subtitles, which VLC renders on its real clock: at 21:55:51 the
  stopwatch read 119 s while the screen showed cue `00:39.268` ("Go on."). At the skip it read
  129 s; the picture was at about 49 s. The seek then jumped to 3:37, which is why the jump
  looked so violent: it cut the intro *and* everything before it.

So the app now measures the media instead of the player. Every segment VLC plays is fetched
from the loopback proxy, and VLC's adaptive demuxer caps its cache at 30 s
(`DefaultBufferingLogic::DEFAULT_MAX_BUFFERING` for VOD). It asks for the segment at the end of
that cache, so a request for the segment starting at `S` means the picture is at `S − 30 s` at
the earliest — and, when the cache is full, exactly that. `Segments.bufferBound` is that
subtraction; the proxy records each segment's media start while rewriting the playlist, so a
request maps to a timeline position with no guessing.

This is the clock that stops when the picture stops. It moves only when a segment arrives, so
a stalled VLC reads the same value for as long as it is stalled. The skip fires when that bound
enters the window: on a link that keeps the cache full that is about one second after the intro
starts, and on a slow link later — but never before the intro, and always inside it, because
the bound is a lower bound on the picture rather than an estimate of it.

It fires once. With no usable playback position, a rewind into the intro cannot be told from a
first pass, and being yanked to 3:37 every time the intro is revisited would be worse than not
skipping; so a second pass is left alone. A jump in the requested timeline — audio and video
renditions of one stream never differ by more than a segment — is treated as the user picking a
position, and disarms the skip entirely.

Measured on the phone after the change, same episode: handoff at 22:08:34, skip at 22:12:34
with `served 160000 ms, bound 130000` — the picture had actually reached 2:10, it just took
four minutes of wall clock to get there on that link — and the seek landed on the last frame
of the title sequence. The old build on the same link fired at 2:09 of *stopwatch* while the
picture was at ~0:49.

The seek target stays `end`. The `tfdt` check below shows the demuxer timeline starts at content
zero, so the picture lands at the intro's end.

The service that does this is `ProxyService`, already foreground for the proxy, so the app
survives behind VLC and the poll keeps running. It gives up after three hours or 30 failed binds
(VLC not installed, session refused), so an abandoned episode leaves nothing polling.

**Limits.** This skips the intro only. Recap/preview segments are in the same API response and
would be the same three lines if wanted. Coverage is whatever TheIntroDB has for that title; a
miss simply means no skip. The skip needs VLC's `PlaybackService` to stay exported — it is, in
every 3.x build checked — and it fires without asking, because VLC offers nowhere to draw a
button over its own playback and an automatic skip is what was requested.

### What happens to the web player meanwhile

Tapping **Open in VLC** does this, in order:

1. The proxy starts and claims a loopback port; `ProxyService` goes foreground.
2. The web player is **paused** — top frame directly, the cross-origin player iframe by
   `postMessage('__mv_pause')`. This silences it immediately, while the subtitle lookup
   (which needs the frame alive) runs.
3. `ACTION_VIEW` is fired at VLC.
4. The handoff is **confirmed**: VLC requested the playlist from the loopback proxy, or a
   4 s fallback passed after the intent was delivered. The proxy request is the stronger
   signal — it means the player received the URL and started opening it, not just that an
   intent left the app.
5. The player frames are **killed**, then the WebView goes **back one history entry**.

Pausing alone was not enough, and that is measured rather than assumed. The player's
segment loader is JavaScript driving `fetch`/XHR; it keeps filling its buffer whether the
`<video>` element is playing or not. A local Chromium harness
(`tools/abort-test/server.js`) loads a cross-origin iframe whose player runs the same shape
of loop — one slow segment fetch at a time — and acts at a fixed point 1.5 s into a 1.92 s
segment. Traffic is measured server-side, 600 ms after the action:

| action | segment requests after | bytes after | in-flight segment aborted |
|---|---|---|---|
| pause the media element (the old behaviour) | 2 | 348,160 | no |
| `history.back()` (cross-document) | 0 | 0 | yes |
| remove the player iframe | 0 | 0 | yes |
| `__mv_abort` kill switch, iframe kept alive | 0 | 0 | yes |
| SPA `history.back()`, popstate removes the iframe | 0 | 0 | yes |

So going back is not merely a UI nicety: the new document destroys the old one, its frames,
and every request they own. The kill switch covers the other case — an SPA router that keeps
the player mounted across a same-document back — by aborting every tracked fetch, XHR and
WebSocket, clearing media, and setting a dead flag so a retrying player cannot restart the
download. The shipped `ABORT_JS` is what that test executes; it is read out of
`MainActivity.java` at run time, not copied.

Two consequences worth knowing. The app returns to the page *before* the watch page, so
coming back from VLC lands on the title/series page rather than a paused player. If there is
no history entry, the player is still killed but the page stays. And the fallback chooser
path (VLC not installed) is left alone: it cannot confirm that a player was chosen, so it
does not navigate away on its own.

Step 5 has a trap that shipped and had to be fixed. The bridge injected into the page calls
`MovirVlc.reset()` on every route change, and the back navigation in step 5 *is* one. `reset()`
used to call `StreamProxy.stopActive()`, so the app closed the loopback server it had just
handed to VLC. On the phone the result was unambiguous: VLC opened
`http://127.0.0.1:…/master.m3u8`, created its audio output, and reported
`PlaybackState {state=STOPPED(1), position=0, speed=1.0}` **3 ms later**, then closed its
player and dropped back to the app — the stream had ended, not failed.

The proxy now belongs to whoever fetched from it. `StreamProxy.handedOff` is set on the first
request, and `reset()` calls `releaseIfIdle()` instead of `stopActive()`: an unclaimed proxy
is still closed on a route change, but one a player is reading from survives navigation and is
only replaced by the next handoff (`start()` closes it) or by `ProxyService` ending. Measured
after the change, same device, same title: handoff confirmed at 2.9 s, `h264` and `aac`
decoders started, and VLC stayed on the stream instead of dying. Both sides are harness
checks — a served proxy survives `releaseIfIdle()`, an unclaimed one is closed by it.

`WebView.onPause()` still matters for the rest of the page: it is a best-effort pause of
layout and timers, but it does not stop media or network by itself — hence the explicit
teardown above.

### What was verified, and how

The proxy has no Android dependencies, so the shipped class was compiled on a desktop JVM and
driven against the live server, then read by a real player:

| check | result |
|---|---|
| master through proxy | 200, `#EXTM3U`, decrypted from the `.txt` ciphertext |
| upstream URLs left in the playlist | none |
| video rungs offered | 1 — `1920x1080`, h264 (4K HEVC dropped) |
| variant playlist | 200, 841 segments, all rewritten to the proxy |
| `EXT-X-MAP` init segment | 200, 895 B, `ftyp iso5` |
| media segment (disguised `.html`) | 200, 347,998 B, `styp msdh` |
| `Range: bytes=0-1023` | 206 + `Content-Range: bytes 0-1023/347998` |
| ffmpeg `-t 5 -f null -` on the proxied master | decodes, no decoding errors |
| unknown path | 404 |

That testing is what caught two real bugs before they reached the phone: proxied URIs
initially had no file extension, which made ffmpeg reject every segment (`not in
allowed_segment_extensions`), and the quality filter initially failed silently because
`RESOLUTION=1920x1080` is unquoted while the parser only accepted quoted values.

### Simulating the app on a desktop JVM

The WebView shell cannot be run off-device, but the three classes that do the actual network
work — `StreamProxy`, `Subtitles` and `Segments` — import **no** Android APIs. That is
deliberate: it makes them runnable, and therefore testable, outside the phone — no emulator,
no device:

```
# compile the shipped sources with a normal JDK, no Android SDK involved
javac -encoding UTF-8 -d classes Subtitles.java Segments.java StreamProxy.java Harness.java
java -cp classes com.example.movir.Harness
```

Or just run `tools\run-sim.bat`, which does the same thing from the project root.

`Harness` is not part of the APK; it is a driver that calls the same methods the app calls.
It checks the SRT-to-VTT conversion (comma/dot, cue numbers, `mm:ss` expansion, ASS and
`<font>` markup), the intro-segment parser (millisecond payloads, `null` ends, credits not
mistaken for intros), performs **live** calls to OpenSubtitles and TheIntroDB, then starts the
real `StreamProxy`, attaches the result and reads it back over HTTP the way VLC does. Latest
run:

```
52 passed, 0 failed
```

The skip is replayed as well, not just unit-checked. The window and the buffering bound are
pure functions (`Segments.skipWindow`, `inSkipWindow`, `bufferBound`), and the proxy's
playlist indexing is exercised too. The harness replays the decision loop a tick at a time
against two players: one whose cache is always full (VLC requesting the segment at
`picture + 30 s`) and one that can barely buffer (6 s). The first fires just after the intro
starts (129.2 s of picture, within one segment); the second fires later, and a check asserts
it is still inside the intro and never before it. A third check pins the measured stall: with
30 s of media requested and nothing played, the bound is 0. All in `Harness.segmentTests`.

### Measuring VLC's clock

`tools/live-clock` exists because the intro skip depends on a number produced by another
program, and that number turned out not to mean what it looked like. `ClockTest.java` starts
the shipped `StreamProxy` against a captured master URL and prints the loopback URL;
`hls.js` re-serves the same stream from Node (VLC 3.0.24 keeps retrying the Java proxy's
`HTTP/1.0` replies, which is a quirk of its HTTP client, not of the playlists);
`measure.js` plays the result in the real VLC and samples `status.xml` every 200 ms, recording
`<time>`, `<displayedpictures>` and wall clock. The runner also prints each segment's `tfdt`,
which is how the media timeline was checked against content time.

On the desktop the number looked honest — `<time>` moved 0 → 23.0 s over 23.3 s of wall clock —
but `<displayedpictures>` never advanced: this shell's Windows session cannot create a video
output (`direct3d11`, `wingdi` and the raw-YUV dumper all fail), so there was never a frame to
compare a clock against. The phone settled it instead, and the answer was sharper than a fixed
offset: on the phone VLC does not report a position at all (`position=0` on every publish), so
nothing derived from the session can track the picture. What measured the error was the
subtitle file, whose cue times are the content times: the cue on screen at a known wall time
gave the picture position, and the stopwatch the app was using was 80 s ahead of it.

The browser side was simulated separately with real Chromium over the DevTools protocol, which
is how the subtitle mechanism was found at all: load movir's watch page, click a server, and
watch what the iframe actually requests. Two things had to be reproduced to get that far — an
Android Chrome user agent and no `navigator.webdriver` — because the embed page sends
headless Chrome to `google.com`. That is also why the app's WebView must not be treated as a
generic HTTP client: the site's player behaves differently depending on how it was loaded.

**Remaining limits, honestly:**

- **DASH is not proxied.** `.mpd` is passed through untouched, because rewriting
  `SegmentTemplate`/`SegmentList` is a different job. No provider tested here needed it.
- If no Referer was ever captured (possible when only the native sniffer saw the URL, and
  rarely for redirects), the proxy is skipped and VLC gets the raw URL, which will 404.
- Some providers put a short-lived token in the manifest URL. Playback started from VLC hours
  later may fail; tap the button again to re-sniff and restart the proxy.
- VLC must be installed (`org.videolan.vlc`). Without it a chooser appears instead.

## The player layer

The site's player is a cross-origin iframe, so nothing in the app can see or touch it directly.
`app/src/main/assets/movir-gestures.js` is injected as a document-start script into every frame
(`addDocumentStartJavaScript`, `*`), which puts it next to the `<video>` inside the provider
frame — the only place the video's own touches are visible. It installs only on a provider host,
so the site's browse pages never get player controls and never report a stream.

**Lock and orientation.** Two buttons, top right: a padlock (outline → filled) and a rotation
icon (a phone between two arrows; locked, the arrows stay and a padlock replaces the phone).
They are not an overlay. The layer inserts them into the player's own `.pl-top-actions` as
`<button class="pl-icon-btn">`, the exact class its picture-in-picture and quality buttons use:
the player's hit area, its icon size, its hover state, and its fade come with the class, so the
two cannot drift out of place or outlive the chrome. A `MutationObserver` puts them back if the
player rebuilds its bar, and if a run finds them already attached it does nothing.

Locking puts one class on the player root: `.mv-locked` makes the stage and the chrome inert
and re-enables only the padlock. The chrome is *not* pinned: the player keeps fading it on its
own idle timer, padlock included, and a tap brings it back. The padlock is only operable while
the chrome is actually on screen — a class synced from the chrome's computed opacity — so a
faded bar leaves no invisible button taking taps in the corner. There is no transparent sheet
to stack against, so the video stays visible underneath while its controls stop taking touches. Back releases it: the frame reports the lock to `PlayerBridge`, native
remembers it, and back broadcasts `__mv_unlocked` instead of navigating — a lock that back could
not open would be a trap. The rotation button locks orientation only: both locks resolve to
`SCREEN_ORIENTATION_LOCKED`, which freezes the current rotation rather than forcing landscape.

Free rotation belongs to the fullscreen player and nowhere else. A fullscreen player runs the
activity as `FULL_SENSOR`, the one mode that keeps following the accelerometer even when the
phone's own rotation lock is on; every other surface — the site, the floating window — is
`SCREEN_ORIENTATION_PORTRAIT`, so turning the phone while browsing does not turn the page.
`onShowCustomView`/`exitFullscreen` re-apply the policy, because that is where the transition
between the two happens.

**Episode buttons.** In fullscreen only, the same layer adds previous/next episode buttons at
the start of the player's bottom-right row (`.pl-controls-right`, before Quality), in the same
`pl-icon-btn` style. The provider iframe is cross-origin, so a tap posts `__mv_ep_prev` /
`__mv_ep_next` to the watch page; the top-frame half clicks the site's own
`#player-prev-ep-btn` / `#player-next-ep-btn`, which already run `APP.prevEpisode` /
`APP.nextEpisode` (including season boundaries). The buttons are removed again as soon as the
player leaves fullscreen, because the page already shows its own episode controls there and the
inline row has no room for two more.

**Swipes.** The outer fifth of the video on the right is volume (`STREAM_MUSIC`, the stream the
hardware keys drive), the outer fifth on the left is brightness (a per-window `screenBrightness`
override, floored at 0.03 so the screen cannot be made unreadable; the system value is never
modified). The middle 60% is the video's own: captions, menus and the player's seek gesture, so
scrolling a caption list never changes the volume. The bands are fractions of the player's own
width, not of the window, so they stay at the edges in fullscreen and inline alike. The HUD is a vertical bar with the icon
above and the percentage on the side facing the centre, scaled to the viewport so it is the same
size relative to the video in fullscreen. Vertical swipes are only taken once they are clearly
vertical — a mostly horizontal drag is the player's own seek gesture and is left alone, and
neither gesture runs while the player is locked. The HUD is re-parented into
`document.fullscreenElement` on `fullscreenchange`, because that element is a different host
than the body; the buttons need no re-parenting, since they are inside the player's chrome and
the player takes its own chrome fullscreen.

**The mini player.** Back with a stream up leaves the page but not the stream, as in YouTube:
the page back is going to is loaded in a second WebView underneath, and the playing WebView goes
into a small window in the corner.

It is deliberately **not** a new player. Reopening the player URL in a second WebView restarts
the stream from zero — no buffer, no position, a visible reload. Moving the iframe into a
floating box is no better: re-parenting an iframe destroys and recreates its browsing context,
which the device confirmed (`player loaded=false` followed by a fresh document at the window's
size, and playback back at 0:00). So nothing is moved or reloaded at all: the live WebView is
kept at its original size inside a small clipped `FrameLayout`, and scaled and shifted so that
only the player's rectangle is visible. `MiniWindow` is a viewport onto a WebView that never
stopped — playback is continuous by construction.

The rectangle comes from the page, not the frame: a cross-origin frame cannot measure its own
position, so the top document finds the provider iframe, takes `getBoundingClientRect()`, and
posts it with `window.innerWidth` (`MovirPlayer.setPlayerRect`, polled every 400 ms, withdrawn
after two misses). Native converts CSS pixels to device pixels (`WebView.width / innerWidth`)
and applies

```
scale       = windowWidth / (rectWidth * cssToPx)
translation = -rectOrigin * cssToPx * scale
```

to the WebView, so the crop stays exact at every window size. Drag anywhere to move it; the
bottom-*left* corner resizes it, keeping the video's aspect ratio — that is the edge with room
to travel, since the window hangs on the right margin; the right edge stays put and the window
grows and shrinks leftwards. Expand and close are the two corner buttons, kept at opposite
ends: expand at the top left, close at the top right, because one of them destroys the stream and
at this size they were a thumb-width apart. Expanding restores the page (the site's WebView is
dropped, the player's is brought back full size); closing tears the WebView down, so the audio
stops. A tap that is not a drag still reaches the video.

**One stream at a time.** A player mounting on the page the user is looking at closes the
floating window, so opening another title replaces the old stream instead of playing both. The
site routes client-side, so this is driven by the frame's `setPlayerLoaded(true)` report — no
navigation callback fires for a `pushState` route change.

**History.** Popping the player out hands the site a fresh WebView, which starts with no history.
The playing WebView's `copyBackForwardList()` is read first: the entry before the current one is
what the new WebView loads, and the rest are kept in `olderPages` and reloaded as back goes
further. Reloading is safe here — the stream is in the other surface.

**Leaving the app.** The home key turns the stream into the system's picture-in-picture window
(`onUserLeaveHint`, only while a real player is up: an error page or a browse page has no player
and gets nothing). While the floating window is up it goes full screen and hides the page behind
it, so the system window is the video and not a scaled screenshot of the site. The frame's own
pop-out button cannot do this: `document.pictureInPictureEnabled` is `false` in this WebView
(measured: `pipApi=false`, and the player hides its own button as a result), so the window has to
be the platform's around the activity.

**The duplication that motivated the injection.** With the old floating layer, coming back from
the floating window or from the system picture-in-picture window could show the lock and
rotation buttons twice. Two separate copies of the layer were possible, each an independent
fixed overlay that nothing owned. Buttons that live in the player's bar cannot do that: one
player bar has one set, a re-render moves the same set back, and a hidden source document (the
one cropped into the floating window) keeps its own set out of sight inside the crop.

**What was verified on the device**, API 35, 1080x2400: player box `375.3x210.5` CSS of `392`
viewport; back from a watch page landed on the previous page with the stream still playing at
4:18 and running to 4:37 across a drag and a resize — no reload, no restart; the corner grip
kept 16:9; the X stopped the audio and left the page working; expand restored the full player;
home produced the system window with the video in it; navigating to another title closed the
window by itself.

## Limits

- No ad blocker. In-page banners served from `movir.lol` itself are invisible to a host
  list. This blocks the *pop-up* class of ad, not the *banner* class.
- DRM/Widevine playback does not work in a WebView. These providers are not DRM'd, so it
  should not bite — but a black player would be that.
- The app is a shell. If the domain moves, change `HOME_URL` and rebuild.
- Debug-signed: `adb install -r` replaces it fine, but it cannot be published anywhere.
