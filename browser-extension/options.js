const input = document.querySelector("#endpoint");
const status = document.querySelector("#status");
const DEFAULT_ENDPOINT = "http://127.0.0.1:18767/v1/capture";

chrome.storage.local.get({endpoint: DEFAULT_ENDPOINT}, ({endpoint}) => { input.value = endpoint; });
document.querySelector("#save").addEventListener("click", async () => {
  try {
    const parsed = new URL(input.value);
    // Keep the receiver loopback-only. The extension has broad source-page
    // host access for ambient capture, so a second loopback permission would
    // not meaningfully narrow its network permissions.
    const loopback = parsed.hostname === "127.0.0.1";
    const port = Number(parsed.port);
    if (!loopback || parsed.protocol !== "http:" || !Number.isInteger(port) || port < 1024 || port > 65535 ||
        parsed.pathname !== "/v1/capture" || parsed.search || parsed.hash) {
      throw new Error("Use a loopback URL such as http://127.0.0.1:18767/v1/capture with a port from 1024 to 65535.");
    }
    await chrome.storage.local.set({endpoint: parsed.origin + parsed.pathname});
    status.textContent = "Saved. Start the local bridge with your language and this extension’s ID.";
  } catch (error) {
    status.textContent = error.message || "Invalid endpoint.";
  }
});
