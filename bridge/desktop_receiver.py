"""Scoped CDP receiver for an already-open Migaku Clipboard extension page.

This adapter never uses the operating-system clipboard and never launches a
browser. Use it only with a dedicated Chromium profile whose DevTools listener
is bound to loopback. Migaku's extension UI is not a documented public API, so
selectors are isolated here and parse confirmation is reported conservatively.
"""
from __future__ import annotations

import ipaddress
import json
import math
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from typing import Any

from .core import TARGET_LANGUAGES


class DesktopReceiverError(RuntimeError):
    """The receiver could not safely submit text to Migaku Clipboard."""


@dataclass(frozen=True)
class DesktopDeliveryResult:
    delivery_status: str
    parse_status: str
    language: str
    appended_characters: int
    detail: str


def _validate_endpoint(endpoint: str) -> str:
    parsed = urllib.parse.urlsplit(endpoint)
    if parsed.scheme != "http" or not parsed.hostname or parsed.username or parsed.password:
        raise ValueError("CDP endpoint must be an http URL on a loopback IPv4 address")
    try:
        address = ipaddress.ip_address(parsed.hostname)
    except ValueError as exc:
        raise ValueError("CDP endpoint host must be a loopback IPv4 literal") from exc
    if address.version != 4 or not address.is_loopback:
        raise ValueError("CDP endpoint must use a loopback IPv4 address")
    if parsed.path not in {"", "/"} or parsed.query or parsed.fragment:
        raise ValueError("CDP endpoint must be an origin only, for example http://127.0.0.1:9224")
    if parsed.port is None:
        raise ValueError("CDP endpoint must include its port")
    return f"{parsed.scheme}://{parsed.netloc}"


def _normalize_space(text: str) -> str:
    return re.sub(r"\s+", " ", text).strip()


INSPECT_EXPRESSION = r"""/*mgk:inspect*/ (() => {
  const input = document.querySelector('.ClipboardMain__editable__input[contenteditable="true"]');
  const toggle = document.querySelector('.ClipboardBottom__toggle');
  const visible = node => {
    if (!node) return false;
    const style = getComputedStyle(node);
    return style.display !== 'none' && style.visibility !== 'hidden' && node.getClientRects().length > 0;
  };
  const modal = [...document.querySelectorAll('[role="dialog"],[role="alertdialog"],.UiModal')]
    .some(visible);
  const reader = document.querySelector('.ClipboardMain__readContainer');
  return {
    language: input?.getAttribute('lang') || null,
    inputText: input?.innerText || '',
    inputVisible: visible(input),
    mode: (toggle?.innerText || '').trim().toUpperCase(),
    toggleDisabled: !toggle || toggle.disabled,
    modal,
    tokenCount: document.querySelectorAll('.migaku-token').length,
    renderedText: reader?.innerText || '',
    theme: document.documentElement.getAttribute('data-mgk-theme') || null
  };
})()"""

TOGGLE_EXPRESSION = r"""/*mgk:toggle*/ (() => {
  const button = document.querySelector('.ClipboardBottom__toggle');
  if (!button || button.disabled) return false;
  button.click();
  return true;
})()"""

WRITE_EXPRESSION_PREFIX = r"""/*mgk:write*/ ((text) => {
  const input = document.querySelector('.ClipboardMain__editable__input[contenteditable="true"]');
  if (!input) return {ok:false, reason:'input-missing'};
  input.innerText = text;
  input.dispatchEvent(new InputEvent('input', {
    bubbles:true, inputType:'insertText', data:text
  }));
  return {ok:true, text:input.innerText};
})("""


class DesktopMigakuReceiver:
    """Submit filtered text to one open Migaku Clipboard page over loopback CDP.

    The caller remains responsible for capture, filtering, batching and duplicate
    policy. A successful button press is delivery only; parsing is confirmed
    separately when the optional annotation wait observes Migaku token markup.
    """

    def __init__(self, endpoint: str = "http://127.0.0.1:9224", timeout: float = 3.0):
        self.endpoint = _validate_endpoint(endpoint)
        if not math.isfinite(timeout) or timeout <= 0:
            raise ValueError("timeout must be positive")
        self.timeout = timeout

    def _targets(self) -> list[dict[str, Any]]:
        url = self.endpoint + "/json/list"
        try:
            with urllib.request.urlopen(url, timeout=self.timeout) as response:
                final = urllib.parse.urlsplit(response.geturl())
                request = urllib.parse.urlsplit(self.endpoint)
                if (final.scheme != "http" or final.hostname != "127.0.0.1"
                        or final.port != request.port):
                    raise DesktopReceiverError("CDP endpoint redirected away from loopback")
                value = json.loads(response.read())
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
            raise DesktopReceiverError(f"cannot query CDP target list: {exc}") from exc
        if not isinstance(value, list):
            raise DesktopReceiverError("CDP target list has an unexpected format")
        return value

    def _clipboard_target(self) -> dict[str, Any]:
        candidates = []
        for target in self._targets():
            if target.get("type") != "page":
                continue
            url = urllib.parse.urlsplit(str(target.get("url", "")))
            if url.scheme == "chrome-extension" and url.path.rstrip("/").endswith("/pages/clipboard/index.html"):
                candidates.append(target)
        if not candidates:
            raise DesktopReceiverError("no open Migaku Clipboard extension page found in this CDP profile")
        if len(candidates) != 1:
            raise DesktopReceiverError("multiple Migaku Clipboard pages are open; refusing an ambiguous destination")
        ws_url = urllib.parse.urlsplit(str(candidates[0].get("webSocketDebuggerUrl", "")))
        endpoint_port = urllib.parse.urlsplit(self.endpoint).port
        if (ws_url.scheme != "ws" or ws_url.hostname != "127.0.0.1"
                or ws_url.port != endpoint_port or not ws_url.path.startswith("/devtools/page/")):
            raise DesktopReceiverError("Clipboard target does not expose a loopback page-debugging socket")
        return candidates[0]

    def submit_text(self, text: str, expected_language: str, *, parse_timeout: float = 0.0) -> DesktopDeliveryResult:
        if expected_language not in TARGET_LANGUAGES:
            raise ValueError(f"expected_language must be one of {sorted(TARGET_LANGUAGES)}")
        if not isinstance(text, str) or not text.strip():
            raise ValueError("text must contain non-whitespace characters")
        if len(text) > 10_000:
            raise ValueError("text exceeds the 10,000 character receiver limit")
        if not math.isfinite(parse_timeout) or parse_timeout < 0:
            raise ValueError("parse_timeout must be finite and non-negative")

        try:
            import websocket
        except ImportError as exc:
            raise DesktopReceiverError("install requirements-desktop.txt to enable CDP delivery") from exc

        target = self._clipboard_target()
        try:
            connection = websocket.create_connection(
                target["webSocketDebuggerUrl"], timeout=self.timeout, suppress_origin=True
            )
        except Exception as exc:
            raise DesktopReceiverError(f"cannot connect to the Migaku Clipboard page: {exc}") from exc
        try:
            cdp = _CDP(connection, self.timeout)
            cdp.call("Runtime.enable")
            state = self._inspect(cdp)
            if state["modal"]:
                raise DesktopReceiverError("a Migaku dialog or modal is open; no text was changed")
            if state["language"] != expected_language:
                raise DesktopReceiverError(
                    f"Migaku language mismatch: expected {expected_language}, found {state['language']!r}"
                )
            if state["mode"] not in {"READ", "EDIT"}:
                raise DesktopReceiverError("Migaku Clipboard mode is ambiguous; no text was changed")
            if state["toggleDisabled"]:
                raise DesktopReceiverError("Migaku Clipboard is not ready to receive text")

            # The extension labels the action it will perform. READ means its
            # contenteditable input is in edit mode; EDIT means it is in reader mode.
            if state["mode"] == "EDIT":
                clicked = cdp.evaluate(TOGGLE_EXPRESSION)
                if not clicked:
                    raise DesktopReceiverError("could not enter Migaku Clipboard edit mode")
                state = self._wait_for_state(cdp, lambda item: item["mode"] == "READ", self.timeout)
            if state["modal"] or state["language"] != expected_language or not state["inputVisible"]:
                raise DesktopReceiverError("Migaku Clipboard edit state changed unexpectedly; no text was written")

            old_tokens = state["tokenCount"]
            old_text = state["inputText"]
            separator = "" if not old_text or old_text.endswith("\n") else "\n"
            combined = old_text + separator + text
            result = cdp.evaluate(WRITE_EXPRESSION_PREFIX + json.dumps(combined, ensure_ascii=False) + ")")
            if not isinstance(result, dict) or not result.get("ok"):
                raise DesktopReceiverError("Migaku Clipboard rejected the text input")
            if _normalize_space(str(result.get("text", ""))) != _normalize_space(combined):
                # Roll back the input buffer if the browser did not preserve it.
                cdp.evaluate(WRITE_EXPRESSION_PREFIX + json.dumps(old_text, ensure_ascii=False) + ")")
                raise DesktopReceiverError("Migaku Clipboard did not preserve the submitted Unicode text")

            state = self._inspect(cdp)
            if state["modal"] or state["language"] != expected_language or state["mode"] != "READ":
                raise DesktopReceiverError("Migaku Clipboard changed state before Read; refusing further interaction")
            if state["toggleDisabled"]:
                raise DesktopReceiverError("Migaku Clipboard Read action is disabled")
            clicked = cdp.evaluate(TOGGLE_EXPRESSION)
            if not clicked:
                raise DesktopReceiverError("could not activate Migaku Clipboard Read")

            delivery = "delivered"
            parse_status = "unverified"
            if parse_timeout > 0:
                deadline = time.monotonic() + parse_timeout
                while time.monotonic() < deadline:
                    state = self._inspect(cdp)
                    input_has_text = _normalize_space(text) in _normalize_space(state["inputText"])
                    if (input_has_text and state["tokenCount"] > old_tokens
                            and bool(_normalize_space(state["renderedText"]))
                            and state["mode"] == "EDIT"):
                        parse_status = "confirmed"
                        break
                    time.sleep(min(0.25, max(0.0, deadline - time.monotonic())))
            return DesktopDeliveryResult(delivery, parse_status, expected_language, len(text),
                                         "Migaku Clipboard Read was activated; parse status is reported separately")
        finally:
            try:
                connection.close()
            except Exception:
                pass

    @staticmethod
    def _inspect(cdp: "_CDP") -> dict[str, Any]:
        state = cdp.evaluate(INSPECT_EXPRESSION)
        if not isinstance(state, dict):
            raise DesktopReceiverError("Migaku Clipboard returned an unexpected state")
        return state

    def _wait_for_state(self, cdp: "_CDP", predicate, timeout: float) -> dict[str, Any]:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            state = self._inspect(cdp)
            if state["modal"]:
                raise DesktopReceiverError("a Migaku dialog opened during the receiver operation")
            if state["language"] not in TARGET_LANGUAGES:
                raise DesktopReceiverError("Migaku language became unknown during the receiver operation")
            if predicate(state):
                return state
            time.sleep(0.05)
        raise DesktopReceiverError("Migaku Clipboard did not reach the requested mode in time")


class _CDP:
    def __init__(self, connection, timeout: float):
        self.connection = connection
        self.timeout = timeout
        self.sequence = 0

    def call(self, method: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        self.sequence += 1
        request_id = self.sequence
        self.connection.send(json.dumps({"id": request_id, "method": method, "params": params or {}}))
        self.connection.settimeout(self.timeout)
        while True:
            try:
                response = json.loads(self.connection.recv())
            except Exception as exc:
                raise DesktopReceiverError(f"CDP request {method} failed: {exc}") from exc
            if response.get("id") == request_id:
                if "error" in response:
                    raise DesktopReceiverError(f"CDP {method} error: {response['error']}")
                return response.get("result", {})

    def evaluate(self, expression: str) -> Any:
        response = self.call("Runtime.evaluate", {
            "expression": expression,
            "returnByValue": True,
            "awaitPromise": True,
        })
        if response.get("exceptionDetails"):
            raise DesktopReceiverError("Migaku Clipboard JavaScript evaluation failed")
        result = response.get("result", {})
        if result.get("subtype") == "error":
            raise DesktopReceiverError("Migaku Clipboard JavaScript evaluation returned an error")
        return result.get("value")
