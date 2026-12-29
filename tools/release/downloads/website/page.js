// What every band of splice.torad.ai shares. The head's inline script has already set the theme and the pg-js class
// before the first paint; this runs after the page is parsed.
(function () {
  "use strict";
  var root = document.documentElement;
  var KEY = "splice-site-theme";
  var still = window.matchMedia ? window.matchMedia("(prefers-reduced-motion: reduce)") : { matches: false };
  var calm = function () { return still.matches || root.getAttribute("data-motion") === "still"; };

  // Theme: Auto follows the system, Daylight and Candlelight hold until changed. Every group of [data-theme-choice] buttons on
  // the page shows the same choice; the bar's one button ("toggle") moves to the other theme, as Torad's does.
  var dark = window.matchMedia ? window.matchMedia("(prefers-color-scheme: dark)") : null;
  function stored() {
    try { return localStorage.getItem(KEY) || "auto"; } catch (e) { return "auto"; }
  }
  function apply(choice) {
    var theme = choice === "day" ? "day" : choice === "night" ? "night" : dark && !dark.matches ? "day" : "night";
    root.setAttribute("data-theme", theme);
    document.querySelectorAll("[data-theme-choice]").forEach(function (b) {
      var of = b.getAttribute("data-theme-choice");
      if (of !== "toggle") b.setAttribute("aria-pressed", String(of === choice));
    });
  }
  document.addEventListener("click", function (e) {
    var b = e.target instanceof Element ? e.target.closest("[data-theme-choice]") : null;
    if (!b) return;
    var choice = b.getAttribute("data-theme-choice") || "auto";
    if (choice === "toggle") choice = root.getAttribute("data-theme") === "day" ? "night" : "day";
    try { if (choice === "auto") localStorage.removeItem(KEY); else localStorage.setItem(KEY, choice); } catch (err) { /* private mode */ }
    apply(choice);
  });
  if (dark && dark.addEventListener) dark.addEventListener("change", function () { if (stored() === "auto") apply("auto"); });
  apply(stored());

  // Reveal: an element with data-reveal gets is-seen once, the first time it scrolls into view, and keeps it. The children of a
  // [data-stagger] parent arrive in order: they are marked data-rise with their place in --i, and the page's css times them.
  document.querySelectorAll("[data-stagger]").forEach(function (parent) {
    Array.prototype.forEach.call(parent.children, function (child, i) {
      if (!child.hasAttribute("data-rise")) child.setAttribute("data-rise", "");
      child.style.setProperty("--i", String(i + 1));
    });
  });
  var reveal = document.querySelectorAll("[data-reveal]");
  if (!("IntersectionObserver" in window)) {
    reveal.forEach(function (el) { el.classList.add("is-seen"); });
  } else {
    var io = new IntersectionObserver(function (entries) {
      entries.forEach(function (en) {
        if (!en.isIntersecting) return;
        en.target.classList.add("is-seen");
        io.unobserve(en.target);
      });
    }, { rootMargin: "0px 0px -12% 0px" });
    reveal.forEach(function (el) { io.observe(el); });
  }

  // Copy: a [data-copy] button copies its text and reads Copied for a moment. Without a clipboard (a page not served
  // over https) the buttons stay hidden, and the text stays selectable. When the browser refuses the
  // clipboard, the command beside the button is selected, ready to copy by hand, and the button reads Selected. A button that holds both
  // words, Copy in [data-copy-label] and Copied in [data-copied-label], keeps its markup and swaps them with is-copied (the page's css
  // slides one out and the other in); any other button has its text replaced.
  var copies = document.querySelectorAll("[data-copy]");
  function selectBeside(b, text) {
    for (var box = b.parentElement; box; box = box.parentElement) {
      var shown = Array.prototype.filter.call(box.querySelectorAll("code"), function (c) { return c.textContent === text; })[0];
      if (shown) return window.getSelection().selectAllChildren(shown);
    }
  }
  if (navigator.clipboard && window.isSecureContext) {
    copies.forEach(function (b) {
      b.hidden = false;
      var label = b.textContent;
      var was = b.querySelector("[data-copy-label]");
      var now = b.querySelector("[data-copied-label]");
      var timer = 0;
      function say(word) {
        if (was && now) {
          now.lastElementChild.textContent = word;
          was.setAttribute("aria-hidden", "true");
          now.removeAttribute("aria-hidden");
        } else b.textContent = word;
        b.classList.add("is-copied");
        clearTimeout(timer);
        timer = setTimeout(function () {
          if (was && now) {
            now.setAttribute("aria-hidden", "true");
            was.removeAttribute("aria-hidden");
          } else b.textContent = label;
          b.classList.remove("is-copied");
        }, 1600);
      }
      b.addEventListener("click", function () {
        var text = b.getAttribute("data-copy");
        navigator.clipboard.writeText(text).then(function () { say("Copied"); }, function () { selectBeside(b, text); say("Selected"); });
      });
    });
  }

  // Menu: the bar's chapters are a native popover under 64rem (as on torad.ai). The button says whether it is open, and the
  // popover closes when the window grows to where the chapters stand in the bar.
  var menuBtn = document.querySelector("[data-menu]");
  var chapters = menuBtn ? document.getElementById(menuBtn.getAttribute("aria-controls") || "") : null;
  if (menuBtn && chapters && typeof chapters.hidePopover === "function") {
    chapters.addEventListener("click", function (e) {
      if (e.target.closest('a[href^="#"]') && chapters.matches(":popover-open")) chapters.hidePopover();
    });
    chapters.addEventListener("toggle", function (e) { menuBtn.setAttribute("aria-expanded", String(e.newState === "open")); });
    if (window.matchMedia) window.matchMedia("(min-width: 64rem)").addEventListener("change", function (m) { if (m.matches && chapters.matches(":popover-open")) chapters.hidePopover(); });
  } else if (menuBtn) {
    // no popovers: the chapters stand in the page's flow, so the button has nothing to open
    menuBtn.hidden = true;
  }

  // Film: Play the film opens the film window (a modal dialog) and starts the film; Close, Escape or a click on the dim
  // layer closes it and stops the film. Without scripts the link goes to the film itself.
  var film = document.getElementById("fr-film");
  if (film && typeof film.showModal === "function") {
    var video = film.querySelector("video");
    document.querySelectorAll("[data-film]").forEach(function (a) {
      a.addEventListener("click", function (e) {
        e.preventDefault();
        film.showModal();
        if (video) { var p = video.play(); if (p && p.catch) p.catch(function () { /* the viewer presses play */ }); }
      });
    });
    var closeBtn = film.querySelector("[data-film-close]");
    if (closeBtn) closeBtn.addEventListener("click", function () { film.close(); });
    film.addEventListener("click", function (e) {
      if (e.target !== film) return;
      var r = film.getBoundingClientRect();
      if (e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom) film.close();
    });
    film.addEventListener("close", function () { if (video) video.pause(); });

    // Captions: the film draws its own words all over the picture, so the cue is shown on the strip under it, never on the
    // picture (the css hides the picture's own cue). The strip follows the track the viewer's captions control picks: it
    // shows the active cue while the track is on and nothing when the viewer turns captions off.
    var cue = film.querySelector(".fr-cue");
    var track = video && video.textTracks && video.textTracks.length ? video.textTracks[0] : null;
    if (cue && track) {
      var showCue = function () {
        var on = track.mode !== "disabled" && track.activeCues && track.activeCues.length;
        cue.textContent = on ? Array.prototype.map.call(track.activeCues, function (c) { return c.text; }).join(" ") : "";
      };
      track.addEventListener("cuechange", showCue);
      video.textTracks.addEventListener("change", showCue);
      video.addEventListener("seeked", showCue);
      // closing cleared the strip, and a film that goes on inside a cue changes no cue
      video.addEventListener("play", showCue);
      film.addEventListener("close", function () { cue.textContent = ""; });
    }
  }

  // Life: a band, the first screen and each drawing get pg-on while they are on screen, and the page's css runs their motion
  // only then (a dot on a drawing's cable, a lamp, a fan). pg-away on <html> pauses all of it
  // while the tab is hidden. Nothing here runs under reduced motion: the css stops the motion there.
  if ("IntersectionObserver" in window) {
    // pg-life tells the css the on-screen marks are kept, so what loops off screen (a drawing, a working lamp's beat) is paused
    root.classList.add("pg-life");
    var lifeIO = new IntersectionObserver(function (entries) {
      entries.forEach(function (en) { en.target.classList.toggle("pg-on", en.isIntersecting); });
    }, { rootMargin: "80px 0px 80px 0px" });
    document.querySelectorAll("main > .fr-first, main > .pg-band, .pg-fig").forEach(function (el) { lifeIO.observe(el); });
  }
  document.addEventListener("visibilitychange", function () { root.classList.toggle("pg-away", document.hidden); });

  // The product bar: once the first screen has gone by, the slim bar under Torad's comes down, and the link of the band being
  // read is marked. A band with no link of its own belongs to the last link before it.
  var stage = document.querySelector(".fr-stage");
  var subLinks = Array.prototype.slice.call(document.querySelectorAll("[data-sub] .fr-sub-links a"));
  if (stage && "IntersectionObserver" in window) {
    new IntersectionObserver(function (entries) {
      var en = entries[entries.length - 1];
      root.classList.toggle("pg-sub", !en.isIntersecting && en.boundingClientRect.top < 0);
    }).observe(stage);
  }
  if (subLinks.length && "IntersectionObserver" in window) {
    var linkOf = {};
    var held = null;
    document.querySelectorAll("main > .pg-band[id]").forEach(function (band) {
      var own = subLinks.filter(function (a) { return a.getAttribute("href") === "#" + band.id; })[0];
      if (own) held = own;
      linkOf[band.id] = held;
    });
    var spy = new IntersectionObserver(function (entries) {
      entries.forEach(function (en) {
        if (!en.isIntersecting) return;
        var link = linkOf[en.target.id];
        subLinks.forEach(function (a) { if (a === link) a.setAttribute("aria-current", "location"); else a.removeAttribute("aria-current"); });
      });
    }, { rootMargin: "-45% 0px -50% 0px" });
    document.querySelectorAll("main > .pg-band[id]").forEach(function (band) { spy.observe(band); });
  }

  // The film's preview rests on its title card, like a video's thumbnail. While a mouse is over it, it plays its own frames muted; when
  // the mouse leaves, or the film opens, it stops and goes back to the title card. Under reduced motion it never moves.
  var pv = document.querySelector(".fr-pv");
  var pvFilm = pv && pv.closest("[data-film]");
  if (pvFilm) {
    var rest = function () { if (!pv.paused || pv.currentTime > 0) { pv.pause(); pv.load(); } };
    if (still.addEventListener) still.addEventListener("change", function () { if (calm()) rest(); });
    pvFilm.addEventListener("pointerenter", function (e) { if (e.pointerType !== "mouse" || calm()) return; var p = pv.play(); if (p && p.catch) p.catch(rest); });
    pv.addEventListener("ended", rest);
    pvFilm.addEventListener("pointerleave", rest);
    pvFilm.addEventListener("click", rest);
  }
})();
