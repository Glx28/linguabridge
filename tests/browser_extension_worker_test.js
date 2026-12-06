/* Unit-level MV3 queue test. No browser profile or captured content is used. */
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const path = require("node:path");

async function main() {
  const values = new Map();
  let onMessage;
  const chrome = {
    storage: {local: {
      async get(defaults) {
        const result = {...defaults};
        for (const [key, value] of values) result[key] = value;
        return result;
      },
      async set(items) { for (const [key, value] of Object.entries(items)) values.set(key, value); },
    }},
    runtime: {
      onMessage: {addListener(listener) { onMessage = listener; }},
      onStartup: {addListener() {}},
      onInstalled: {addListener() {}},
    },
    alarms: {create() {}, onAlarm: {addListener() {}}},
  };
  const context = {
    chrome,
    fetch: async () => { throw new Error("fixture receiver offline"); },
    console: {warn() {}},
    JSON,
    Error,
  };
  const source = fs.readFileSync(path.join(__dirname, "../browser-extension/service-worker.js"), "utf8");
  vm.runInNewContext(source, context, {filename: "service-worker.js"});
  assert.equal(typeof onMessage, "function");

  const send = (number) => new Promise((resolve) => {
    const event = {event_id: `event-${number}`, raw_text: `sentence ${number}`};
    const keepChannelOpen = onMessage({type: "capture-event", event},
      {tab: {id: 1}, url: "https://fixture.invalid/"}, resolve);
    assert.equal(keepChannelOpen, true);
  });
  for (let i = 0; i < 100; i++) assert.equal((await send(i)).queued, true);
  assert.equal((await send(100)).queued, false);
  const queue = values.get("captureQueueV1");
  assert.equal(queue.length, 100);
  assert.equal(queue[0].event_id, "event-0");
  assert.equal(queue.at(-1).event_id, "event-99");
  console.log("MV3 queue test passed: saturated queue rejects new events and preserves older entries");
}

main().catch((error) => { console.error(error); process.exitCode = 1; });
