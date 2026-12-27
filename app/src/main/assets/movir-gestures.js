/*
 * Player gestures and lock, injected at document start into every frame.
 *
 * The video is the provider's cross-origin iframe, so nothing can reach its DOM from the
 * app. This script is the exception: the WebView's document-start injection runs inside
 * that frame, next to the player's own code. It does five things and nothing else:
 *
 *   - a vertical swipe on the right half of the video changes the media volume,
 *   - a vertical swipe on the left half changes the window brightness,
 *   - a lock button in the top-right corner locks the player,
 *   - an orientation button next to it freezes rotation only,
 *   - in fullscreen, previous/next episode buttons join the provider's bottom-right row,
 *   - while fully locked, every touch except the lock itself is swallowed.
 *
 * Only frames that actually contain a video large enough to be the player install anything.
 * That keeps the buttons out of ad frames and out of the top page, which has no video.
 *
 * Volume and brightness go through window.MovirPlayer, the native bridge. The native side is
 * used rather than <video>.volume + a CSS dim layer because that is what the other players
 * do: the volume is the phone's media volume (the one the volume keys change), and the
 * brightness is the window's real backlight override, not a black rectangle. Orientation is
 * native for the same reason: only the activity can ask the system to rotate against the
 * user's rotation lock (and WebView cannot).
 *
 * Fullscreen matters here. When a player goes fullscreen, the browser renders only the
 * fullscreen element and its descendants; everything else in the body disappears, which is
 * why a fixed overlay appended to <body> vanished in fullscreen while its listeners kept
 * firing. The HUD is therefore re-parented into document.fullscreenElement whenever that
 * changes. The buttons do not need it: they live inside the player's own chrome, which is
 * part of whatever the player puts fullscreen.
 *
 * If the bridge is unavailable (an old WebView), volume falls back to the element and
 * brightness falls back to dimming the video with an overlay.
 */
(function () {
  "use strict";
  if (window.__mvPlayer) return;
  window.__mvPlayer = 1;

  // A swipe is recognised only after this much vertical travel, so taps and horizontal
  // seeks still reach the player untouched.
  var EDGE = 14;
  // Share of the player's width that starts a swipe: the screen's outer fifth on each side.
  var SIDE_BAND = 0.2;
  var TAP_SLOP = 12;
  var MIN_W = 160;
  var MIN_H = 90;
  var MIN_SHARE = 0.20; // of the frame's viewport

  // 24px glyphs in 56px boxes: the same easy-to-hit footprint as the player's own controls.
  var LOCK_PATH = "M12 3a5 5 0 0 0-5 5v2H6a2 2 0 0 0-2 2v7a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-7"
      + "a2 2 0 0 0-2-2h-1V8a5 5 0 0 0-5-5zm0 2a3 3 0 0 1 3 3v2H9V8a3 3 0 0 1 3-3z";
  // Material "screen_rotation", 960-unit grid: a phone between two curved arrows. The
  // locked form keeps the arrows and swaps the phone for a padlock.
  var ROTATE_PATH = "M496-182 182-496q-23-23-23-54t23-54l174-174q23-23 54-23t54 23l314 314q23 23 "
      + "23 54t-23 54L604-182q-23 23-54 23t-54-23Zm54-58 170-170-310-310-170 170 310 310ZM480 0q-99 0"
      + "-186.5-37.5t-153-103Q75-206 37.5-293.5T0-480h80q0 71 24 136t66.5 117Q213-175 272-138.5T401-87"
      + "L296-192l56-56L588-12q-26 6-53.5 9T480 0Zm400-480q0-71-24-136t-66.5-117Q747-785 688-821.5"
      + "T559-873l105 105-56 56-236-236q26-6 53.5-9t54.5-3q99 0 186.5 37.5t153 103q65.5 65.5 103 153"
      + "T960-480h-80Zm-400 0Z";
  // Just the two arrows, with the phone sub-path removed.
  var ROTATE_ARCS = "M480 0q-99 0-186.5-37.5t-153-103Q75-206 37.5-293.5T0-480h80q0 71 24 136t66.5 117"
      + "Q213-175 272-138.5T401-87L296-192l56-56L588-12q-26 6-53.5 9T480 0Zm400-480q0-71-24-136"
      + "t-66.5-117Q747-785 688-821.5T559-873l105 105-56 56-236-236q26-6 53.5-9t54.5-3q99 0 186.5 37.5"
      + "t153 103q65.5 65.5 103 153T960-480h-80Z";
  // The provider's own skip glyph (ic-play-next): an outlined triangle against a bar on a
  // 24-unit grid. Mirrored it becomes previous; stroke 1.35 matches the two buttons above.
  var EP_NEXT_PATH = "M5.5241 19.0621C4.85783 19.4721 4 18.9928 4 18.2104V5.78956C4 5.00724 "
      + "4.85783 4.52789 5.5241 4.93791L15.6161 11.1483C16.2506 11.5388 16.2506 12.4612 "
      + "15.6161 12.8517L5.5241 19.0621Z";
  var EP_NEXT_BAR = "M20 4.5L20 19.5";

  /*
   * The player is always a provider iframe; the site's own pages are not players, and they do
   * have videos of their own (previews, trailers). Installing there would put the lock button
   * on the browse pages and — worse — tell the app that a stream is up when there is none, so
   * back and the home key would treat every page as a player. The list is the same one the
   * native side documents as the embedding providers.
   */
  var PROVIDER_HOSTS = [
    "vidlink.pro", "vidy.st", "cinemaos.tech", "cinesrc.st",
    "bingeapi.st", "embedmaster.link", "freemoviesstreaming.site"
  ];

  function isProviderHost(host) {
    host = String(host || "").toLowerCase();
    for (var i = 0; i < PROVIDER_HOSTS.length; i++) {
      var provider = PROVIDER_HOSTS[i];
      if (host === provider || host.slice(-(provider.length + 1)) === "." + provider) return true;
    }
    return false;
  }

  var state = {
    installed: false,
    gesture: null,
    locked: false,
    orientationLocked: false,
    controls: null,
    lockBtn: null,
    rotateBtn: null,
    prevBtn: null,
    nextBtn: null,
    episode: { present: false, prev: false, next: false },
    observer: null,
    styled: false,
    chromeTimer: null,
    volHud: null,
    brightHud: null,
    hudTimer: 0,
    iconTimer: 0,
    dim: null,
    dimPct: 100,
    lastLock: 0,
    lastOrient: 0,
    diagnosed: false,
    pip: false,
    misses: 0,
    reportedUrl: ""
  };

  function bridge() {
    return window.MovirPlayer || null;
  }

  function clampPct(value) {
    value = Math.round(value);
    return value < 0 ? 0 : (value > 100 ? 100 : value);
  }

  // The largest <video> in this document. Players sometimes keep detached or hidden
  // decorative videos around, so the area decides.
  function video() {
    var list = document.getElementsByTagName("video");
    var best = null;
    var area = 0;
    for (var i = 0; i < list.length; i++) {
      var r = list[i].getBoundingClientRect();
      var a = r.width * r.height;
      if (a > area) {
        area = a;
        best = list[i];
      }
    }
    return best;
  }

  function usable(v) {
    if (!v) return false;
    var r = v.getBoundingClientRect();
    return r.width >= MIN_W && r.height >= MIN_H &&
      r.width * r.height >= (window.innerWidth * window.innerHeight) * MIN_SHARE;
  }

  /*
   * Where the overlays live. In fullscreen the body is not rendered, but the fullscreen
   * element is, so the nodes move into it. A <video> cannot host children; in that case the
   * overlays stay in the body and the player's own fullscreen UI is all the user sees.
   */
  function isFullscreen() {
    return !!(document.fullscreenElement || document.webkitFullscreenElement);
  }

  function host() {
    var fs = document.fullscreenElement || document.webkitFullscreenElement;
    if (fs && fs.tagName !== "VIDEO") return fs;
    return document.body;
  }

  function mount(node) {
    var h = host();
    if (h && node.parentNode !== h) h.appendChild(node);
  }

  function mountAll() {
    if (state.volHud) mount(state.volHud);
    if (state.brightHud) mount(state.brightHud);
    if (state.dim) mount(state.dim);
  }

  function make(tag, css) {
    var e = document.createElement(tag);
    e.style.cssText = css;
    return e;
  }

  function svg(markup) {
    return '<svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true" '
      + 'style="pointer-events:none;display:block">' + markup + "</svg>";
  }

  /* ---------------------------------------------------------------- gesture HUD */

  /*
   * VLC-style readout: a vertical bar with the source icon above it and the percentage on
   * the side that faces the middle of the screen. Volume lives on the left (percentage to
   * its right), brightness on the right (percentage to its left).
   */
  function gestureHud(kind) {
    var onRight = kind === "b";
    var wrap = make("div",
      "position:fixed;top:50%;transform:translateY(-50%);display:flex;" +
      "align-items:center;gap:14px;" + (onRight ? "right:12%;flex-direction:row-reverse;" : "left:12%;") +
      "z-index:2147483646;pointer-events:none;opacity:0;transition:opacity .15s;" +
      "filter:drop-shadow(0 1px 3px rgba(0,0,0,.85));");

    var barWrap = make("div", "position:relative;display:flex;align-items:center;");
    var icon = make("div",
      "position:absolute;bottom:calc(100% + 9px);left:50%;transform:translateX(-50%);" +
      "line-height:0;");
    icon.innerHTML = onRight
      ? svg('<circle cx="12" cy="12" r="4" fill="#fff"/>'
          + '<g fill="none" stroke="#fff" stroke-width="1.7" stroke-linecap="round">'
          + '<path d="M12 2.2v2.4M12 19.4v2.4M2.2 12h2.4M19.4 12h2.4'
          + 'M5.2 5.2l1.7 1.7M17.1 17.1l1.7 1.7M18.8 5.2l-1.7 1.7M6.9 17.1l-1.7 1.7"/></g>')
      : svg('<path d="M4 9.2h3.2L12 5v14l-4.8-4.2H4z" fill="#fff"/>'
          + '<g fill="none" stroke="#fff" stroke-width="1.7" stroke-linecap="round">'
          + '<path d="M15.3 8.9a4.5 4.5 0 0 1 0 6.2"/>'
          + '<path d="M17.9 6.3a8.2 8.2 0 0 1 0 11.4"/></g>');

    var bar = make("div",
      "position:relative;width:5px;height:132px;border-radius:3px;" +
      "background:rgba(255,255,255,.30);overflow:hidden;");
    var fill = make("div",
      "position:absolute;left:0;right:0;bottom:0;height:50%;border-radius:3px;" +
      "background:#fff;transition:height .06s linear;");
    bar.appendChild(fill);
    barWrap.appendChild(icon);
    barWrap.appendChild(bar);

    var pct = make("div",
      "font:600 20px/1 Outfit,Roboto,sans-serif;color:#fff;letter-spacing:.3px;" +
      "font-variant-numeric:tabular-nums;");
    pct.textContent = "50%";

    wrap.appendChild(barWrap);
    wrap.appendChild(pct);
    mount(wrap);
    var hud = { root: wrap, fill: fill, pct: pct, bar: bar, icon: icon };
    layoutHud(hud);
    return hud;
  }

  /*
   * Sized for a fullscreen frame, so the same readout is a fraction of that when the player is
   * inline. 392px is the height the fullscreen frame reports: at that size the numbers are the
   * originals, and a 210px inline player gets a little over half of them. Floored so the
   * percentage never drops below legibility.
   */
  function hudScale() {
    var s = (window.innerHeight || 392) / 392;
    if (s > 1) s = 1;
    if (s < 0.55) s = 0.55;
    return s;
  }

  function layoutHud(hud) {
    var s = hudScale();
    hud.bar.style.height = Math.round(132 * s) + "px";
    hud.bar.style.width = (s < 0.8 ? 4 : 5) + "px";
    hud.pct.style.font = "600 " + Math.round(20 * s) + "px/1 Outfit,Roboto,sans-serif";
    hud.root.style.gap = Math.round(14 * s) + "px";
    var glyph = hud.icon.firstChild;
    if (glyph) {
      glyph.setAttribute("width", Math.round(24 * s));
      glyph.setAttribute("height", Math.round(24 * s));
    }
    hud.icon.style.bottom = "calc(100% + " + Math.round(9 * s) + "px)";
  }

  function showGesture(kind, value) {
    var hud = kind === "v" ? volumeHud() : brightnessHud();
    var other = kind === "v" ? brightnessHud() : volumeHud();
    // The frame can have changed size since the last swipe (inline <-> fullscreen).
    layoutHud(hud);
    other.root.style.opacity = "0";
    hud.fill.style.height = value + "%";
    hud.pct.textContent = value + "%";
    hud.root.style.opacity = "1";
    clearTimeout(state.hudTimer);
    state.hudTimer = setTimeout(function () {
      hud.root.style.opacity = "0";
    }, 1200);
  }

  function volumeHud() {
    if (!state.volHud) state.volHud = gestureHud("v");
    return state.volHud;
  }

  function brightnessHud() {
    if (!state.brightHud) state.brightHud = gestureHud("b");
    return state.brightHud;
  }

  function hideGestureHuds() {
    if (state.volHud) state.volHud.root.style.opacity = "0";
    if (state.brightHud) state.brightHud.root.style.opacity = "0";
  }

  function dimLayer() {
    if (!state.dim) {
      state.dim = make("div",
        "position:fixed;inset:0;background:transparent;pointer-events:none;" +
        "z-index:2147483644;transition:background .1s;");
    }
    mount(state.dim);
    return state.dim;
  }

  /* ---------------------------------------------------------------- buttons */

  /*
   * One tap = one action. The element is the player's own button: it already has the 34px
   * circular hit area, the hover/press state and the icon size. A tap is anything that stays
   * within TAP_SLOP — a finger tap always jitters a few pixels, which is why an exact "no
   * touchmove at all" test made only the glyph work.
   */
  function bindButton(b, action) {
    var startedAt = 0;
    var startX = 0;
    var startY = 0;
    var moved = false;
    var lastTouch = 0;

    function press(x, y) {
      startedAt = Date.now();
      startX = x;
      startY = y;
      moved = false;
      if (b.MovirRipple) b.MovirRipple.style.background = "rgba(255,255,255,.20)";
    }

    function drag(x, y) {
      if (Math.abs(x - startX) > TAP_SLOP || Math.abs(y - startY) > TAP_SLOP) moved = true;
    }

    function release() {
      if (b.MovirRipple) b.MovirRipple.style.background = "rgba(0,0,0,0)";
      lastTouch = Date.now();
      if (!moved && !b.disabled && lastTouch - startedAt < 900) action();
    }

    b.addEventListener("touchstart", function (e) {
      e.stopPropagation();
      var t = e.touches[0];
      if (t) press(t.clientX, t.clientY);
    }, { capture: true, passive: true });
    b.addEventListener("touchmove", function (e) {
      e.stopPropagation();
      if (e.cancelable) e.preventDefault();
      var t = e.touches[0];
      if (t) drag(t.clientX, t.clientY);
    }, { capture: true, passive: false });
    b.addEventListener("touchend", function (e) {
      e.stopPropagation();
      e.preventDefault();
      release();
    }, { capture: true, passive: false });
    b.addEventListener("touchcancel", function (e) {
      e.stopPropagation();
      if (b.MovirRipple) b.MovirRipple.style.background = "rgba(0,0,0,0)";
      moved = true;
    }, { capture: true });
    // Mouse only (desktop emulation); a real tap already went through touchend.
    b.addEventListener("click", function (e) {
      e.stopPropagation();
      e.preventDefault();
      if (Date.now() - lastTouch > 500 && !b.disabled) action();
    });
  }

  /*
   * The two buttons are inserted into the player's own chrome, not drawn over it: same
   * `pl-icon-btn` class its picture-in-picture and quality buttons use, same 34px circular
   * hit area, same icon size, and inside the container that fades as one piece. Placement,
   * hit area and the fade are therefore the player's own — the layer has no timer and no
   * fixed coordinates left to get out of sync.
   *
   * The container is looked up rather than assumed: this embed ships `.pl-top-actions` (top
   * right, next to its own PiP button), with the right-hand control group as the fallback.
   */
  function playerRoot() {
    var root = document.querySelector("main.player");
    if (root) return root;
    var v = video();
    for (var el = v; el && el !== document.body; el = el.parentElement) root = el;
    return root || document.body;
  }

  function actionsHost() {
    var root = playerRoot();
    return root.querySelector(".pl-top-actions")
      || root.querySelector(".pl-top")
      || root.querySelector(".pl-controls-right")
      || null;
  }

  /*
   * The provider's bottom-right control row (quality, subtitles, server, settings,
   * fullscreen). The episode buttons are only ever put at the start of it while the player
   * is fullscreen: that is where the site's own episode bar is no longer visible, and where
   * the inline row has no room for two more buttons. The row's own `* + *` rule spaces them
   * and `pl-icon-btn` gives them the same circular hit area as their neighbours.
   */
  function episodeHost() {
    var root = playerRoot();
    return root.querySelector(".pl-controls-right")
      || root.querySelector("[data-controls-right]")
      || null;
  }

  function barButton(kind) {
    var b = document.createElement("button");
    b.className = "pl-icon-btn";
    b.type = "button";
    b.setAttribute("data-mv", kind);
    b.setAttribute("aria-label",
      kind === "lock" ? "Lock player"
        : kind === "rotate" ? "Lock rotation"
          : kind === "next" ? "Next episode" : "Previous episode");
    return b;
  }

  /*
   * While locked the player's own chrome is raised and pinned visible, and everything in it
   * except the padlock is made inert. That is the lock: no separate overlay, so there is no
   * stacking fight with the chrome and nothing to re-mount after the player re-renders.
   */
  function playerStyle() {
    if (state.styled || !document.head) return;
    var st = document.createElement("style");
    st.id = "mv-style";
    st.textContent =
      // The chrome is not pinned: it fades on the player's own idle timer, padlock included.
      // Only its touches are taken away, and only while it is on screen — mv-chrome-on is
      // synced from the computed opacity, so a faded bar leaves no invisible padlock to hit.
      ".player.mv-locked .pl-stage,.player.mv-locked .pl-chrome>*," +
      ".player.mv-locked .pl-err,.player.mv-locked .pl-next,.player.mv-locked .pl-toast," +
      ".player.mv-locked .pl-nextcd{pointer-events:none!important}"
      + ".player.mv-locked.mv-chrome-on [data-mv=\"lock\"]{pointer-events:auto!important}"
      + "[data-mv]{padding:0!important}"
      + "[data-mv]:disabled{opacity:.3;cursor:not-allowed}"
      + "[data-mv]:disabled:active{transform:none}"
      + "[data-mv] svg{width:57%!important;height:57%!important;display:block}"
      // Match the provider's own bottom-row icons, which are 2.5rem in a 5rem button.
      + "[data-mv=\"prev\"] svg,[data-mv=\"next\"] svg{width:50%!important;height:50%!important}";
    document.head.appendChild(st);
    state.styled = true;
  }

  function injectControls() {
    var hostEl = actionsHost();
    var epHost = episodeHost();
    if (!hostEl && !epHost) return false;
    playerStyle();
    if (!state.rotateBtn) {
      state.rotateBtn = barButton("rotate");
      state.lockBtn = barButton("lock");
      bindButton(state.rotateBtn, function () { setOrientationLocked(!state.orientationLocked); });
      bindButton(state.lockBtn, function () { setLocked(!state.locked); });
    }
    // The player re-renders its chrome on seek, track change and resize; the buttons are
    // moved back if that happened, and only then.
    if (hostEl) {
      if (state.rotateBtn.parentNode !== hostEl) hostEl.appendChild(state.rotateBtn);
      if (state.lockBtn.parentNode !== hostEl) hostEl.appendChild(state.lockBtn);
    }
    if (isFullscreen() && epHost) {
      if (!state.prevBtn) {
        state.prevBtn = barButton("prev");
        state.nextBtn = barButton("next");
        state.prevBtn.innerHTML = episodeSvg("prev");
        state.nextBtn.innerHTML = episodeSvg("next");
        bindButton(state.prevBtn, function () { stepEpisode("prev"); });
        bindButton(state.nextBtn, function () { stepEpisode("next"); });
      }
      var placed = state.prevBtn.parentNode === epHost
        && state.nextBtn.parentNode === epHost
        && epHost.firstElementChild === state.prevBtn
        && state.prevBtn.nextElementSibling === state.nextBtn;
      if (!placed) {
        epHost.insertBefore(state.nextBtn, epHost.firstChild);
        epHost.insertBefore(state.prevBtn, state.nextBtn);
      }
    } else {
      if (state.prevBtn && state.prevBtn.parentNode) {
        state.prevBtn.parentNode.removeChild(state.prevBtn);
      }
      if (state.nextBtn && state.nextBtn.parentNode) {
        state.nextBtn.parentNode.removeChild(state.nextBtn);
      }
    }
    paintButtons();
    return true;
  }

  /*
   * The player owns the chrome, so it may rebuild it at any time. Watching its subtree is
   * cheaper and more reliable than polling whether the buttons are still attached.
   */
  function watchChrome() {
    if (state.observer || !window.MutationObserver) return;
    var root = playerRoot();
    if (!root || root === document.body) return;
    state.observer = new MutationObserver(function () {
      if (state.pip) return;
      injectControls();
    });
    state.observer.observe(root, { childList: true, subtree: true });
  }

  function rotateSvg(locked) {
    var body = locked
      // Locked: the same two arrows, with the phone replaced by a padlock.
      ? '<path d="' + ROTATE_ARCS + '" fill="none" stroke="currentColor" stroke-width="54"/>'
        + '<path d="' + LOCK_PATH + '" transform="translate(168 194) scale(26)" fill="currentColor"/>'
      : '<path d="' + ROTATE_PATH + '" fill="none" stroke="currentColor" stroke-width="54"/>';
    return '<svg viewBox="0 -960 960 960" aria-hidden="true" fill="currentColor" '
      + 'style="pointer-events:none;display:block">' + body + "</svg>";
  }

  function lockSvg(filled) {
    var body = filled
      ? '<path d="' + LOCK_PATH + '" fill="currentColor"/>'
      : '<path d="' + LOCK_PATH + '" fill="none" stroke="currentColor" stroke-width="1.35" '
        + 'stroke-linejoin="round"/>';
    return '<svg viewBox="0 0 24 24" aria-hidden="true" '
      + 'style="pointer-events:none;display:block">' + body + "</svg>";
  }

  /*
   * The provider's skip glyph, mirrored for previous. Same 24-unit grid and round caps as the
   * player's own icons, with the same 1.35 stroke as the lock and rotation glyphs.
   */
  function episodeSvg(dir) {
    var glyph = '<path d="' + EP_NEXT_PATH + '"/><path d="' + EP_NEXT_BAR + '"/>';
    if (dir === "prev") glyph = '<g transform="translate(24 0) scale(-1 1)">' + glyph + "</g>";
    return '<svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" '
      + 'stroke-width="1.35" stroke-linecap="round" stroke-linejoin="round" '
      + 'style="pointer-events:none;display:block">' + glyph + "</svg>";
  }

  var painted = { lock: null, rotate: null };

  function paintButtons() {
    if (!state.lockBtn || !state.rotateBtn) return;
    if (painted.lock !== state.locked) {
      painted.lock = state.locked;
      state.lockBtn.innerHTML = lockSvg(state.locked);
    }
    if (painted.rotate !== state.orientationLocked) {
      painted.rotate = state.orientationLocked;
      state.rotateBtn.innerHTML = rotateSvg(state.orientationLocked);
    }
    // Full lock leaves the padlock as the only operable control; the small window gets
    // neither, because there every tap opens the system menu.
    state.rotateBtn.style.display = (state.locked || state.pip) ? "none" : "";
    state.lockBtn.style.display = state.pip ? "none" : "";
    if (state.prevBtn && state.nextBtn) {
      var ep = state.episode;
      var showEp = ep.present && !state.pip;
      state.prevBtn.style.display = showEp ? "" : "none";
      state.nextBtn.style.display = showEp ? "" : "none";
      state.prevBtn.disabled = !ep.prev;
      state.nextBtn.disabled = !ep.next;
    }
  }

  /*
   * The watch page owns the episode logic. The frame cannot touch it, so it posts to the
   * parent; the top-document half of this script clicks the site's own previous/next button.
   */
  function stepEpisode(dir) {
    if (window.parent === window) return;
    if (dir === "prev" ? !state.episode.prev : !state.episode.next) return;
    try {
      window.parent.postMessage(dir === "next" ? "__mv_ep_next" : "__mv_ep_prev", "*");
    } catch (e) { /* ignore */ }
  }

  /*
   * The player already fades its chrome after a few idle seconds and keeps it up while
   * paused; the buttons are part of that chrome now, so this only has to keep them attached
   * and painted.
   */
  function showControls() {
    if (state.pip) return;
    injectControls();
  }

  function watchPlayback() {
    var v = video();
    if (!v || v.__mvWatched) return;
    v.__mvWatched = 1;
    ["play", "playing", "pause", "ended", "waiting"].forEach(function (event) {
      v.addEventListener(event, function () { showControls(); });
    });
  }

  /* Reports the button geometry once per layout so hit-area problems are visible in logcat. */
  function pipButtonState() {
    // The player's own picture-in-picture button only unhides itself when its
    // supportsPip() check passes, so this reports the same answer the icon did.
    try {
      var b = document.querySelector("[data-pip]");
      if (!b) return "none";
      var r = b.getBoundingClientRect();
      return (b.hasAttribute("hidden") ? "hidden" : "shown")
        + (b.getAttribute("hidden") === "" ? "" : "")
        + (r.width ? "@" + Math.round(r.width) : "@0");
    } catch (e) {
      return "err";
    }
  }

  function diag() {
    var b = bridge();
    if (!b || !b.diag || !state.lockBtn || !state.rotateBtn) return;
    try {
      var r = state.rotateBtn.getBoundingClientRect();
      var l = state.lockBtn.getBoundingClientRect();
      var bar = actionsHost();
      b.diag("viewport=" + window.innerWidth + "x" + window.innerHeight
        + " dpr=" + window.devicePixelRatio
        + " inBar=" + (bar ? (state.lockBtn.parentNode === bar) : false)
        + " rotate=" + Math.round(r.left) + "," + Math.round(r.top) + "," +
        Math.round(r.width) + "x" + Math.round(r.height)
        + " lock=" + Math.round(l.left) + "," + Math.round(l.top) + "," +
        Math.round(l.width) + "x" + Math.round(l.height)
        + " siblings=" + (state.lockBtn.parentNode ? state.lockBtn.parentNode.children.length : 0)
        + " fullscreen=" + (document.fullscreenElement
          ? document.fullscreenElement.tagName : "none")
        + " pipApi=" + (typeof document.pictureInPictureEnabled === "undefined"
          ? "absent" : document.pictureInPictureEnabled)
        + " webskitPipMode=" + (function () {
          var v = video();
          try {
            return v && typeof v.webkitSupportsPresentationMode === "function"
              ? String(v.webkitSupportsPresentationMode("picture-in-picture")) : "n/a";
          } catch (e) { return "err"; }
        })()
        + " pipBtn=" + pipButtonState());
    } catch (e) { /* never break the player for a log line */ }
  }

  /*
   * The lock itself, as a class on the player: its chrome goes above everything, stays
   * visible, and all of it except the padlock stops taking touches (see playerStyle()).
   */
  function applyLock() {
    var root = playerRoot();
    if (root && root.classList) root.classList.toggle("mv-locked", !!state.locked);
    syncChrome();
    // Poll only while locked: the fade is a CSS transition, so the opacity changes without an
    // attribute to observe. 250 ms is well under the eye, and the timer stops with the lock.
    if (state.locked) {
      if (!state.chromeTimer) {
        state.chromeTimer = setInterval(syncChrome, 250);
      }
    } else if (state.chromeTimer) {
      clearInterval(state.chromeTimer);
      state.chromeTimer = null;
    }
  }

  /*
   * Whether the player's chrome is actually on screen. The padlock is only operable while it
   * is: the player fades its bar to opacity 0 and keeps it in the layout, and an invisible
   * button that still takes taps would be a trap in the corner of a locked video.
   */
  function syncChrome() {
    var root = playerRoot();
    if (!root || !root.classList) return;
    var chrome = root.querySelector(".pl-chrome");
    var on = true;
    if (chrome && window.getComputedStyle) {
      var cs = getComputedStyle(chrome);
      on = cs.display !== "none" && cs.visibility !== "hidden"
        && parseFloat(cs.opacity || "1") > 0.05;
    }
    root.classList.toggle("mv-chrome-on", on);
  }

  function setLocked(locked) {
    var now = Date.now();
    if (now - state.lastLock < 400) return;
    state.lastLock = now;
    state.locked = !!locked;
    applyLock();
    if (state.locked) hideGestureHuds();
    showControls();
    var b = bridge();
    if (b && b.setLocked) {
      try { b.setLocked(state.locked); } catch (e) { /* old WebView */ }
    }
  }

  function setOrientationLocked(locked) {
    var now = Date.now();
    if (now - state.lastOrient < 400) return;
    state.lastOrient = now;
    state.orientationLocked = !!locked;
    showControls();
    var b = bridge();
    if (b && b.setOrientationLocked) {
      try { b.setOrientationLocked(state.orientationLocked); } catch (e) { /* old WebView */ }
    }
  }

  /* ---------------------------------------------------------------- gestures */

  function volumeNow() {
    var b = bridge();
    if (b && b.volume) {
      try { return clampPct(b.volume()); } catch (e) { /* fall through */ }
    }
    var v = video();
    return v ? clampPct(v.volume * 100) : 50;
  }

  function brightnessNow() {
    var b = bridge();
    if (b && b.brightness) {
      try { return clampPct(b.brightness()); } catch (e) { /* fall through */ }
    }
    return state.dimPct;
  }

  var lastLoggedVolume = -1;
  var lastLoggedBrightness = -1;

  function log(kind, value) {
    if (!window.console || !console.log) return;
    if (kind === "v") {
      if (Math.abs(value - lastLoggedVolume) < 5) return;
      lastLoggedVolume = value;
    } else {
      if (Math.abs(value - lastLoggedBrightness) < 5) return;
      lastLoggedBrightness = value;
    }
    console.log("movir-gesture " + (kind === "v" ? "volume " : "brightness ") + value);
  }

  function setVolume(value) {
    value = clampPct(value);
    var b = bridge();
    if (b && b.setVolume) {
      try { b.setVolume(value); } catch (e) { /* fall through */ }
    } else {
      var v = video();
      if (v) {
        try { v.muted = false; v.volume = value / 100; } catch (e) { /* ignore */ }
      }
    }
    log("v", value);
  }

  function setBrightness(value) {
    value = clampPct(value);
    state.dimPct = value;
    var b = bridge();
    if (b && b.setBrightness) {
      try { b.setBrightness(value); } catch (e) { /* fall through */ }
    } else {
      dimLayer().style.background = "rgba(0,0,0," + ((100 - value) * 0.008) + ")";
    }
    log("b", value);
  }

  function onDown(e) {
    showControls();
    if (state.pip) return;
    state.gesture = null;
    if (!state.installed || state.locked || e.touches.length !== 1) return;
    var v = video();
    if (!usable(v)) return;
    var r = v.getBoundingClientRect();
    var t = e.touches[0];
    if (t.clientY < r.top || t.clientY > r.bottom) return;
    // The bands are the outer fifth on each side, not the two halves. The middle 60% is the
    // video's own territory — captions, menus, the player's seek gesture — and a brightness
    // change there would fight a scroll.
    var band = r.width * SIDE_BAND;
    var side = null;
    if (t.clientX >= r.left && t.clientX <= r.left + band) side = "b";
    else if (t.clientX >= r.right - band && t.clientX <= r.right) side = "v";
    if (!side) return;
    state.gesture = {
      x: t.clientX,
      y: t.clientY,
      // Left band is brightness, right band is volume.
      side: side,
      span: Math.max(240, r.height),
      v0: volumeNow(),
      b0: brightnessNow(),
      live: false
    };
  }

  function onMove(e) {
    var g = state.gesture;
    if (!g || state.locked || e.touches.length !== 1) return;
    var t = e.touches[0];
    var dy = g.y - t.clientY;
    var dx = t.clientX - g.x;
    if (!g.live) {
      if (Math.abs(dy) < EDGE) return;
      // Mostly horizontal: that is the player's own seek gesture, not ours.
      if (Math.abs(dy) < Math.abs(dx) * 1.2) {
        state.gesture = null;
        return;
      }
      g.live = true;
    }
    if (e.cancelable) e.preventDefault();
    e.stopPropagation();
    var target = (g.side === "v" ? g.v0 : g.b0) + (dy / g.span) * 100;
    if (g.side === "v") setVolume(target); else setBrightness(target);
    showGesture(g.side, clampPct(target));
    showControls();
  }

  function onUp() {
    state.gesture = null;
  }

  /* -------------------------------------------------------- where the player is */

  /*
   * The mini player is the live WebView cropped to the player frame, so the app needs the
   * frame's box in CSS pixels — and only the page that holds it can measure it. Reported by
   * the top document of every provider page, never by the frame itself: a frame cannot see
   * where it sits in its parent.
   *
   * The crop is what keeps the stream alive. Moving or reloading the iframe would restart
   * playback, so nothing in the DOM is touched: the app shows the part of the already-playing
   * WebView that the player occupies.
   */
  var rectMisses = 0;

  function reportPlayerRect() {
    if (window.top !== window || !document.body) return;
    var b = bridge();
    if (!b || !b.setPlayerRect) return;
    var found = null;
    var foundFrame = null;
    var frames = document.getElementsByTagName("iframe");
    for (var i = 0; i < frames.length; i++) {
      var src = frames[i].src || "";
      var match = /^https?:\/\/([^\/?#]+)/i.exec(src);
      if (!match || !isProviderHost(match[1])) continue;
      var r = frames[i].getBoundingClientRect();
      // Ignore thumbnails and stubs: a real player fills a band of the viewport.
      if (r.width < 80 || r.height < 45) continue;
      found = { x: r.left, y: r.top, w: r.width, h: r.height };
      foundFrame = frames[i];
      break;
    }
    if (found) {
      rectMisses = 0;
      try {
        b.setPlayerRect(found.x, found.y, found.w, found.h,
          window.innerWidth, window.innerHeight);
      } catch (e) { /* old WebView */ }
      if (foundFrame && foundFrame.contentWindow) {
        try {
          foundFrame.contentWindow.postMessage(episodeStateMessage(), "*");
        } catch (e) { /* old WebView */ }
      }
      return;
    }
    // Two misses before withdrawing: a route change takes the frame away for a moment.
    if (++rectMisses < 2) return;
    try { b.clearPlayerRect(); } catch (e) { /* old WebView */ }
  }

  /*
   * The site's own previous/next episode buttons live outside the player. Tapping them runs
   * APP.prevEpisode / APP.nextEpisode, which already handle season boundaries, the route
   * and the announced disabled state. Clicking that button is the whole implementation; the
   * player frame only asks for it over postMessage.
   */
  function siteEpisodeButton(dir) {
    return document.getElementById(dir === "next" ? "player-next-ep-btn" : "player-prev-ep-btn");
  }

  function clickSiteEpisodeButton(dir) {
    var btn = siteEpisodeButton(dir);
    if (!btn || btn.disabled) return;
    try { btn.click(); } catch (e) { /* ignore */ }
  }

  // "present, prev enabled, next enabled" — present is 0 on movie pages, where the site
  // renders no episode bar at all.
  function episodeStateMessage() {
    var p = siteEpisodeButton("prev");
    var n = siteEpisodeButton("next");
    if (!p && !n) return "__mv_ep_state:000";
    return "__mv_ep_state:1" + ((p && !p.disabled) ? "1" : "0") + ((n && !n.disabled) ? "1" : "0");
  }

  /*
   * The site saves watch progress in localStorage ("movir_history") and shows it on its
   * Resume buttons, but the default bang (bingeapi.st) embed ignores resumeSec in its URL
   * and the page only sends its postMessage seek when the saved server differs from the
   * current one. Watching and resuming on bang therefore starts at 0:00 unless the provider's
   * own bb:resume cache happens to hold the position. Seed the page's existing
   * pendingResumeSeek from getPlaybackProgress right after each renderEmbedPlayer(), so its
   * own maybeCrossServerSeek() seek command fires for same-server resumes too.
   *
   * pendingResumeSeek belongs to _embedSyncSession, which survives an internal embed episode
   * change (syncEpisodeFromEmbed). Tag it with the episode it was read for, require the iframe
   * URL to match that episode, and drop it as soon as the active episode changes — otherwise a
   * pending seek from one episode would fire on an unwatched next one.
   */
  function resumeEpisodeKey(app) {
    if (!app || !app.state) return "";
    var movie = app.state.selectedMovie || {};
    var player = app.state.player || {};
    if (String(movie.type || "").toUpperCase() === "TV") {
      return "tv:" + movie.id + ":" + (Number(player.selectedSeason) || 1)
        + ":" + (Number(player.selectedEpisode) || 1);
    }
    return "movie:" + movie.id;
  }

  function iframeMatchesResumeKey(app, key) {
    var iframe = document.getElementById("embed-iframe");
    if (!iframe) return false;
    var src = iframe.getAttribute("src") || iframe.src || "";
    if (key.indexOf("tv:") === 0) {
      var parts = key.split(":");
      return src.indexOf("/tv/" + parts[1] + "/" + parts[2] + "/" + parts[3]) >= 0;
    }
    return src.indexOf("/movie/" + key.slice(6)) >= 0;
  }

  function clearStaleResume(app) {
    var sess = app && app._embedSyncSession;
    if (sess && sess.__mvResumeKey && resumeEpisodeKey(app) !== sess.__mvResumeKey) {
      sess.pendingResumeSeek = 0;
      sess.__mvResumeKey = "";
    }
  }

  function applySavedResume() {
    if (window.top !== window) return;
    var app = window.APP;
    if (!app || app.__isEarlyBootProxy) return;
    if (app.watchParty && app.watchParty.active) return;
    var sess = app._embedSyncSession;
    if (!sess || (sess.serverId !== "bang" && sess.serverId !== "prime")) return;
    var key = resumeEpisodeKey(app);
    if (!key || !iframeMatchesResumeKey(app, key)) return;
    clearStaleResume(app);
    if (sess.pendingResumeSeek >= 10) {
      sess.__mvResumeKey = key;
      return;
    }
    var movie = app.state && app.state.selectedMovie;
    if (!movie || !app.storage || !app.storage.getPlaybackProgress) return;
    var player = app.state.player || {};
    try {
      var saved = app.storage.getPlaybackProgress(movie,
        player.selectedSeason, player.selectedEpisode);
      if (saved && saved.time >= 10 && saved.time <= 86400) {
        sess.pendingResumeSeek = saved.time;
        sess.__mvResumeKey = key;
      }
    } catch (e) { /* never break the page for a resume hint */ }
  }

  function patchResume() {
    if (window.top !== window) return;
    var app = window.APP;
    if (!app || app.__isEarlyBootProxy || app.__mvResumePatched) return;
    if (typeof app.renderEmbedPlayer !== "function") return;
    app.__mvResumePatched = true;
    var original = app.renderEmbedPlayer;
    app.renderEmbedPlayer = function () {
      // A new player session starts with no claim on the previous episode's seek.
      if (app._embedSyncSession) {
        app._embedSyncSession.pendingResumeSeek = 0;
        app._embedSyncSession.__mvResumeKey = "";
      }
      var result = original.apply(this, arguments);
      applySavedResume();
      return result;
    };
    if (typeof app.syncEpisodeFromEmbed === "function") {
      var originalSync = app.syncEpisodeFromEmbed;
      app.syncEpisodeFromEmbed = function () {
        var result = originalSync.apply(this, arguments);
        clearStaleResume(app);
        return result;
      };
    }
    if (typeof app.handleEmbedPostMessage === "function") {
      var originalMessage = app.handleEmbedPostMessage;
      app.handleEmbedPostMessage = function () {
        clearStaleResume(app);
        return originalMessage.apply(this, arguments);
      };
    }
    applySavedResume();
  }

  setInterval(patchResume, 150);
  if (document.readyState !== "loading") patchResume();

  setInterval(reportPlayerRect, 400);
  if (document.readyState !== "loading") reportPlayerRect();

  /*
   * Tells the app that a player is mounted, where it has got to, and which URL this frame is.
   * Back needs all three: it leaves the page, so the stream can only survive by being reopened
   * in the app's own mini player, from the position it was at.
   *
   * A miss is only reported after two polls: switching to fullscreen briefly detaches the
   * element, and a spurious "gone" there would cost the user the mini player.
   */
  var reported = { loaded: null, w: 0, h: 0, t: -1 };

  function reportPlayer() {
    var b = bridge();
    if (!b || !b.setPlayerLoaded) return;
    var v = video();
    if (usable(v)) {
      state.misses = 0;
      var w = v.videoWidth | 0;
      var h = v.videoHeight | 0;
      if (reported.loaded !== true || w !== reported.w || h !== reported.h) {
        reported.loaded = true;
        reported.w = w;
        reported.h = h;
        try { b.setPlayerLoaded(true, w, h); } catch (e) { /* old WebView */ }
      }
      return;
    }
    if (reported.loaded !== true) return;
    if (++state.misses < 2) return;
    reported.loaded = false;
    reported.w = 0;
    reported.h = 0;
    try { b.setPlayerLoaded(false, 0, 0); } catch (e) { /* old WebView */ }
  }

  /*
   * The app shrank into the system's picture-in-picture window, or came back. The tap targets
   * are useless there — every tap opens the system menu — so they are left hidden and the
   * gesture layer is switched off until the player is full size again.
   */
  function setPipMode(on) {
    state.pip = !!on;
    if (state.pip) {
      hideGestureHuds();
      paintButtons();
      state.gesture = null;
      return;
    }
    paintButtons();
    applyLock();
    showControls();
  }

  function install() {
    if (!isProviderHost(location.hostname)) return;
    if (!state.installed) {
      if (!document.body || !usable(video())) return;
      state.installed = true;
      injectControls();
      watchChrome();
      window.addEventListener("touchstart", onDown, { capture: true, passive: true });
      window.addEventListener("touchmove", onMove, { capture: true, passive: false });
      window.addEventListener("touchend", onUp, { capture: true, passive: true });
      window.addEventListener("touchcancel", onUp, { capture: true, passive: true });
    }
    watchPlayback();
    reportPlayer();
    if (!state.pip) injectControls();
    // The lock lives on the page, so a reload has to be told about it again.
    applyLock();
    mountAll();
    if (!state.diagnosed) {
      state.diagnosed = true;
      diag();
    }
  }

  /*
   * A frame that navigates away or unloads has to withdraw its report. Nothing else will:
   * the bridge belongs to the WebView, so no callback runs on the way out.
   */
  ["pagehide", "unload"].forEach(function (name) {
    window.addEventListener(name, function () {
      var b = bridge();
      if (b && b.setPlayerLoaded && reported.loaded === true) {
        reported.loaded = false;
        try { b.setPlayerLoaded(false, 0, 0); } catch (e) { /* old WebView */ }
      }
    });
  });

  // Both spellings: Chrome fires standard events, older WebViews the prefixed ones.
  ["fullscreenchange", "webkitfullscreenchange"].forEach(function (name) {
    document.addEventListener(name, function () {
      // The new host swallows children, so re-attach after the browser has switched.
      setTimeout(mountAll, 0);
      setTimeout(mountAll, 200);
      setTimeout(diag, 250);
      // Episode buttons are part of the fullscreen player only.
      setTimeout(injectControls, 0);
      setTimeout(injectControls, 200);
      // The provider re-runs its own overflow hiding on resize. Nudge it once after the row
      // gains or loses our two buttons, so its quality/subtitle buttons come back inline.
      setTimeout(function () {
        try { window.dispatchEvent(new Event("resize")); } catch (e) { /* old WebView */ }
      }, 60);
    });
  });

  window.addEventListener("message", function (e) {
    if (!e || typeof e.data !== "string") return;
    var message = e.data;

    if (message === "__mv_pip" || message === "__mv_unpip") {
      setPipMode(message === "__mv_pip");
      return;
    }

    if (message.indexOf("__mv_ep_state:") === 0) {
      var bits = message.substring("__mv_ep_state:".length);
      state.episode.present = bits.charAt(0) === "1";
      state.episode.prev = bits.charAt(1) === "1";
      state.episode.next = bits.charAt(2) === "1";
      paintButtons();
      return;
    }

    if (window.top === window && (message === "__mv_ep_prev" || message === "__mv_ep_next")) {
      clickSiteEpisodeButton(message === "__mv_ep_next" ? "next" : "prev");
      return;
    }

    if (message !== "__mv_unlocked") return;
    // Native unlocked (back key); do not echo back.
    state.locked = false;
    applyLock();
    showControls();
  });

  setInterval(install, 800);
  if (document.readyState !== "loading") install();
})();
