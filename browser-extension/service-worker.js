const DEFAULT_ENDPOINT = "http://127.0.0.1:18767/v1/capture";
const QUEUE_KEY = "captureQueueV1";
const MAX_QUEUE = 100;
let sending = false;
let queueOperations = Promise.resolve();

function withQueueLock(operation) {
  const result = queueOperations.then(operation, operation);
  queueOperations = result.then(() => undefined, () => undefined);
  return result;
}

async function readQueue() {
  const stored = await chrome.storage.local.get({[QUEUE_KEY]: []});
  return Array.isArray(stored[QUEUE_KEY]) ? stored[QUEUE_KEY] : [];
}

async function enqueue(event) {
  return withQueueLock(async () => {
    const queue = await readQueue();
    if (queue.some(item => item?.event_id === event.event_id)) return true;
    // Preserve older captured text. A full queue rejects the new event instead
    // of silently evicting content that the user was already waiting to send.
    if (queue.length >= MAX_QUEUE) return false;
    queue.push(event);
    await chrome.storage.local.set({[QUEUE_KEY]: queue});
    return true;
  });
}

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (message?.type !== "capture-event" || !sender.tab || !sender.url) return;
  const event = message.event;
  if (!event || typeof event.raw_text !== "string") return;
  void enqueue(event).then(queued => {
    sendResponse({queued});
    if (queued) void drain();
  }, () => sendResponse({queued: false}));
  return true;
});

async function drain() {
  if (sending) return;
  sending = true;
  try {
    while (true) {
      const event = await withQueueLock(async () => (await readQueue())[0] || null);
      if (!event) break;
      const {endpoint = DEFAULT_ENDPOINT} = await chrome.storage.local.get({endpoint: DEFAULT_ENDPOINT});
      try {
        const response = await fetch(endpoint, {
          method: "POST",
          headers: {"Content-Type": "application/json", "X-Migaku-Bridge": "v1"},
          body: JSON.stringify(event),
          cache: "no-store",
          credentials: "omit",
          redirect: "error"
        });
        if (!response.ok) {
          const detail = (await response.text()).replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").slice(0, 120);
          throw new Error(`bridge HTTP ${response.status}: ${detail}`);
        }
        await withQueueLock(async () => {
          const queue = await readQueue();
          if (queue[0]?.event_id === event.event_id) {
            queue.shift();
            await chrome.storage.local.set({[QUEUE_KEY]: queue});
          }
        });
      } catch (error) {
        // Only diagnostic status is logged; captured text is never logged.
        console.warn("Migaku Bridge local delivery failed", error?.message || "unknown error");
        break;
      }
    }
  } finally {
    sending = false;
  }
}

chrome.runtime.onStartup.addListener(() => void drain());
chrome.runtime.onInstalled.addListener(() => {
  chrome.alarms.create("migaku-bridge-retry", {periodInMinutes: 1});
  void drain();
});
chrome.alarms.onAlarm.addListener(alarm => {
  if (alarm.name === "migaku-bridge-retry") void drain();
});
