# Chromium visible-page capture prototype

This unpacked Manifest V3 extension captures visible semantic text blocks from the active browser tab and POSTs them to the local Python bridge. The bridge requires the extension's exact Chromium ID, applies the shared language filter, stabilizer, duplicate policy, SQLite queue and batching, then sends accepted text to the configured Migaku reader receiver. The extension never sends text directly to Migaku.

## Install for a local experiment

1. Run a Migaku-compatible local reader, for example:

   ```sh
   python3 -m bridge.live_reader --host 127.0.0.1 --port 18765
   ```

2. In Chromium or Brave, open `chrome://extensions`, enable **Developer mode**, choose **Load unpacked**, and select this `browser-extension/` directory. Grant the requested site access only if you want this adapter to inspect browser pages. The extension uses `<all_urls>` so it can follow arbitrary sites; it excludes browser-internal and Migaku-owned pages, ignores the bridge's local reader routes, and best-effort skips DOM blocks containing observed Migaku annotation classes.

3. Copy the extension ID displayed on `chrome://extensions`.

4. Start the capture ingress with the intended learning language and the copied ID. The extension has broad site access to support ambient capture on arbitrary pages; its receiver URL is restricted to IPv4 loopback. Custom ports are supported on `127.0.0.1`.

   ```sh
   python3 -m bridge.browser_capture \
     --language zh \
     --extension-id aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
     --reader-endpoint http://127.0.0.1:18765 \
     --db "$HOME/.local/state/migaku-ocr/browser-capture.sqlite3"
   ```

   Replace `zh` with `ja` or `fr`. The local reader route and Migaku's selected learning language must use the same language. The bridge refuses non-loopback bind addresses. For the Clipboard adapter, start a dedicated Migaku-enabled Chromium profile and explicitly select `--receiver clipboard`; never use an everyday profile for its CDP endpoint.

5. Open a page containing target-language text. The content script watches semantic blocks (`p`, list items, headings, etc.), only submits visible blocks, and sends a second unchanged observation after 800 ms so the shared stabilizer can accept a settled block. Scroll-away and tab-hide events mark visible blocks absent. English and other non-target material is rejected by the shared core before the Migaku receiver.

After changing extension files, use **Reload** on `chrome://extensions` and refresh the test tab so its content script is replaced. The server's `--extension-id` must match the currently loaded unpacked extension ID.

## Local synthetic fixture

Open `fixtures/mixed-page.html` in the same browser profile to exercise all three target language examples plus English navigation and explanation text. For Chinese, start the ingress with `--language zh`; change to `ja` or `fr` for those examples. The fixture does not contact any external host.

An optional headless browser smoke test launches Brave/Chromium with an isolated temporary profile and a recording receiver:

```sh
python3 tests/browser_extension_smoke.py
```

It verifies that visible Chinese DOM text reaches the shared pipeline while English, Japanese, French, Migaku-annotated and editable fixture content is filtered for a Chinese target. It does not contact Migaku. The test does not use or alter an everyday browser profile.

The MV3 queue-full path can be checked without a browser with `node tests/browser_extension_worker_test.js`; it verifies that the 100-event cap rejects the new event and preserves previously queued items while the receiver is unavailable.

## Limits and privacy

- This is browser-only capture, not system-wide Windows/Linux capture. It does not capture native apps, canvas-only text, inaccessible cross-origin frames, games or screenshots.
- `<all_urls>` is required by this prototype's arbitrary-site coverage and is a broad browser permission. The code keeps processing local, excludes editable/password inputs and browser-internal URLs, and does not log captured text. Migaku annotation-marker suppression is based on observed UI classes rather than a supported API and may change across versions. The Python SQLite history contains accepted captures; choose a private location and retention policy.
- The extension stores at most 100 pending events in `chrome.storage.local` and retries on startup and approximately once per minute while the bridge is unavailable. When full, it rejects new events and preserves older queued content; the content script logs only that local queue delivery failed. This queue is private to the browser profile and is separate from the Python SQLite history.
- The ingress port is configurable; when changing the endpoint, use `127.0.0.1` and an explicit port 1024–65535 in extension options. Chromium's optional host permission is loopback-host scoped and can cover any local port, so keep the ingress bound to loopback.
- Text blocks must be represented by supported semantic DOM elements. Pages made entirely of generic `div`s may require an explicit future profile/selector.
- CSS visibility plus viewport intersection is a practical approximation; occlusion by overlapping elements is not determined.
- The content script's 800 ms stable observation is an initial setting, not a benchmarked optimum. Dynamic, hidden or extremely short-lived content may be missed.
- HTTP `202` confirms only that the shared processor accepted the event request; the response does not mean the text passed filtering or Migaku parsed it. Check the runner output and reader separately.
- The extension has only been loaded by the isolated temporary-profile smoke test above; it has not been installed in the user's regular browser or tested against Migaku from this adapter.
