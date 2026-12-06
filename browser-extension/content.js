(() => {
  "use strict";

  const BLOCK_SELECTOR = "p,li,blockquote,article,figcaption,h1,h2,h3,h4,td,th,[role='article'],[role='listitem'],[role='heading']";
  const MIGAKU_MARKER_SELECTOR = ".migaku-token,[class*='-mgk-parsed-sentence'],[class*='-mgk-parsed-group']";
  const SKIP_SELECTOR = "script,style,noscript,template,svg,canvas,textarea,input,select,option,[role='textbox'],[aria-hidden='true']";
  const MAX_BLOCK_CHARS = 5000;
  const elementIds = new WeakMap();
  const lastSent = new WeakMap();
  const timers = new WeakMap();
  const visible = new Map();
  const observed = new WeakSet();
  let nextElementId = 0;
  const tabSurface = `${location.origin}:${crypto.randomUUID()}`;

  if (isExcludedPage()) return;

  function isExcludedPage() {
    if (location.protocol === "chrome-extension:" || location.protocol === "chrome:" ||
        location.protocol === "edge:" || location.protocol === "about:" || location.protocol === "devtools:") return true;
    if (location.hostname === "migaku.com" || location.hostname.endsWith(".migaku.com")) return true;
    if (location.hostname === "127.0.0.1" || location.hostname === "[::1]" || location.hostname === "::1" || location.hostname === "localhost") {
      return location.port === "18765" || location.port === "18766" || location.port === "18767";
    }
    return false;
  }

  function isVisible(element) {
    if (document.visibilityState !== "visible" || !element.isConnected) return false;
    if (element.closest(SKIP_SELECTOR)) return false;
    if (element.isContentEditable || element.closest("[contenteditable]:not([contenteditable='false'])")) return false;
    const style = getComputedStyle(element);
    if (style.display === "none" || style.visibility === "hidden" || Number(style.opacity) === 0) return false;
    const rect = element.getBoundingClientRect();
    return rect.width > 0 && rect.height > 0 && rect.bottom > 0 && rect.right > 0 &&
      rect.top < innerHeight && rect.left < innerWidth;
  }

  function cleanText(element) {
    if (!isVisible(element)) return "";
    // Avoid submitting pages Migaku has already annotated. These are observed
    // UI classes, not a supported API, so this is best-effort suppression.
    if (element.matches(MIGAKU_MARKER_SELECTOR) || element.querySelector(MIGAKU_MARKER_SELECTOR)) return "";
    if (element.matches("article,[role='article']") && element.querySelector("p,li,blockquote,figcaption,h1,h2,h3,h4")) return "";
    const text = (element.innerText || "").replace(/[\u200b\ufeff]/g, "").replace(/\s+/g, " ").trim();
    if (!text || text.length > MAX_BLOCK_CHARS) return "";
    return text;
  }

  function idFor(element) {
    let id = elementIds.get(element);
    if (!id) {
      id = `block-${++nextElementId}`;
      elementIds.set(element, id);
    }
    return id;
  }

  function emit(element, text, isSnapshot = true) {
    const absenceEvent = isSnapshot && text === "";
    if (document.visibilityState !== "visible" && !absenceEvent) return;
    const blockId = idFor(element);
    const previous = lastSent.get(element);
    const signature = `${isSnapshot ? "visible" : "text"}\u0000${text}`;
    if (previous === signature) return;
    // Keep the same contentId for all revisions of a DOM block so the shared
    // Processor resets its stabilization window on incremental text changes.
    const baseEvent = {
      timestamp: Date.now() / 1000,
      source: "browser-dom",
      application_id: location.origin,
      raw_text: text,
      confidence: 1,
      content_id: blockId,
      language_hint: document.documentElement.lang || null,
      is_snapshot: isSnapshot,
      visibility_id: `${tabSurface}:${blockId}`
    };

    // Two stable observations are required by the shared stabilization core.
    // The second is sent only if the text and visible state still match.
    chrome.runtime.sendMessage({type: "capture-event", event: {...baseEvent, event_id: crypto.randomUUID()}}, response => {
      if (chrome.runtime.lastError || !response?.queued) {
        console.warn("Migaku Bridge local queue unavailable or full");
      }
    });
    if (absenceEvent) {
      lastSent.set(element, signature);
      return;
    }
    setTimeout(() => {
      if (document.visibilityState !== "visible" || !element.isConnected) return;
      if (text && cleanText(element) !== text) return;
      const again = {...baseEvent, timestamp: Date.now() / 1000, event_id: crypto.randomUUID()};
      chrome.runtime.sendMessage({type: "capture-event", event: again}, response => {
        if (chrome.runtime.lastError || !response?.queued) {
          console.warn("Migaku Bridge local queue unavailable or full");
        }
      });
      lastSent.set(element, signature);
    }, 800);
  }

  function schedule(element, delay = 350) {
    if (!(element instanceof Element) || !element.matches(BLOCK_SELECTOR)) return;
    const oldTimer = timers.get(element);
    if (oldTimer) clearTimeout(oldTimer);
    const timer = setTimeout(() => {
      timers.delete(element);
      if (!isVisible(element)) {
        if (visible.has(element)) {
          visible.delete(element);
          emit(element, "", true);
        }
        return;
      }
      const text = cleanText(element);
      const oldText = visible.get(element);
      if (text) visible.set(element, text);
      else visible.delete(element);
      if (text !== oldText) emit(element, text || "", true);
    }, delay);
    timers.set(element, timer);
  }

  const intersections = new IntersectionObserver(entries => {
    for (const entry of entries) {
      if (entry.isIntersecting && document.visibilityState === "visible") {
        schedule(entry.target, 120);
      } else if (visible.has(entry.target)) {
        schedule(entry.target, 0);
      }
    }
  }, {threshold: 0.01});

  function register(element) {
    if (!(element instanceof Element) || !element.matches(BLOCK_SELECTOR) || observed.has(element)) return;
    observed.add(element);
    intersections.observe(element);
  }

  function nearestBlock(node) {
    const element = node instanceof Element ? node : node?.parentElement;
    return element?.closest(BLOCK_SELECTOR) || null;
  }

  function inspectAdded(node) {
    if (!(node instanceof Element)) return;
    if (node.matches(BLOCK_SELECTOR)) {
      register(node);
      if (isVisible(node)) schedule(node);
    }
    for (const child of node.querySelectorAll(BLOCK_SELECTOR)) {
      register(child);
      if (isVisible(child)) schedule(child);
    }
  }

  const observer = new MutationObserver(records => {
    const affected = new Set();
    for (const record of records) {
      const owner = nearestBlock(record.target);
      if (owner) affected.add(owner);
      for (const node of record.addedNodes) inspectAdded(node);
    }
    for (const element of affected) schedule(element);
  });

  function scanInitial() {
    for (const element of document.querySelectorAll(BLOCK_SELECTOR)) {
      register(element);
      if (isVisible(element)) schedule(element, 0);
    }
  }

  observer.observe(document.documentElement, {subtree: true, childList: true, characterData: true});
  scanInitial();
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible") scanInitial();
    else {
      // Mark each tracked block absent, allowing the shared duplicate policy
      // to distinguish a later encounter from a persistently visible block.
      for (const element of visible.keys()) {
        emit(element, "", true);
        visible.delete(element);
      }
    }
  });
  window.addEventListener("scroll", () => {
    // Only recheck known blocks on scroll; no full DOM walk per scroll event.
    for (const element of visible.keys()) {
      if (!isVisible(element)) schedule(element, 120);
    }
  }, {passive: true});
})();
