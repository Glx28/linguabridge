"""Delivery adapter for the loopback Migaku-compatible semantic live reader.

This adapter reports only that the local reader server accepted an append. Its
HTTP response is not evidence that a browser received the event or Migaku parsed
it; those stages must be observed separately through the reader and Migaku UI.
"""
from __future__ import annotations

import ipaddress
import json
import math
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass

from .core import TARGET_LANGUAGES


class LiveReaderDeliveryError(RuntimeError):
    """The local live-reader server rejected or did not accept a submission."""


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


@dataclass(frozen=True)
class LiveReaderDeliveryResult:
    delivery_status: str
    parse_status: str
    language: str
    appended_characters: int
    event_id: str
    sequence: int
    detail: str


def _validate_endpoint(endpoint: str) -> str:
    parsed = urllib.parse.urlsplit(endpoint)
    if parsed.scheme != "http" or not parsed.hostname or parsed.username or parsed.password:
        raise ValueError("live-reader endpoint must be plain HTTP on a loopback IP literal")
    if parsed.path not in {"", "/"} or parsed.query or parsed.fragment:
        raise ValueError("live-reader endpoint must be an origin only, e.g. http://127.0.0.1:18765")
    try:
        address = ipaddress.ip_address(parsed.hostname)
    except ValueError as exc:
        raise ValueError("live-reader host must be a loopback IP literal") from exc
    if not address.is_loopback:
        raise ValueError("live-reader endpoint must use a loopback IP address")
    if parsed.port is None:
        raise ValueError("live-reader endpoint must include its port")
    return f"http://{parsed.netloc}"


class LiveReaderReceiver:
    """Append already-filtered text to a local live-reader event feed."""

    def __init__(self, endpoint: str = "http://127.0.0.1:18765", timeout: float = 3.0):
        self.endpoint = _validate_endpoint(endpoint)
        if not math.isfinite(timeout) or timeout <= 0:
            raise ValueError("timeout must be finite and positive")
        self.timeout = timeout

    def submit_text(self, text: str, expected_language: str, *, parse_timeout: float = 0.0) -> LiveReaderDeliveryResult:
        # parse_timeout is accepted to fit the common desktop receiver shape;
        # this protocol has no parse callback, so it is deliberately ignored.
        if not math.isfinite(parse_timeout) or parse_timeout < 0:
            raise ValueError("parse_timeout must be finite and non-negative")
        if expected_language not in TARGET_LANGUAGES:
            raise ValueError(f"expected_language must be one of {sorted(TARGET_LANGUAGES)}")
        if not isinstance(text, str) or not text.strip():
            raise ValueError("text must contain non-whitespace characters")
        if len(text) > 10_000:
            raise ValueError("text exceeds the 10,000 character live-reader limit")

        event_id = f"bridge-{uuid.uuid4().hex}"
        payload = json.dumps({
            "event_id": event_id,
            "language": expected_language,
            "action": "append",
            "text": text,
        }, ensure_ascii=False).encode("utf-8")
        request = urllib.request.Request(
            self.endpoint + "/api/capture",
            data=payload,
            headers={"Content-Type": "application/json; charset=utf-8", "Accept": "application/json"},
            method="POST",
        )
        try:
            opener = urllib.request.build_opener(_NoRedirect)
            with opener.open(request, timeout=self.timeout) as response:
                status_code = response.status
                if response.geturl() != self.endpoint + "/api/capture":
                    raise LiveReaderDeliveryError("local reader response changed origin")
                value = json.loads(response.read().decode("utf-8"))
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, UnicodeDecodeError) as exc:
            if isinstance(exc, urllib.error.HTTPError):
                exc.close()
            raise LiveReaderDeliveryError(f"local reader did not accept the append: {exc}") from exc

        if status_code != 201 or not isinstance(value, dict) or value.get("status") != "server_accepted":
            raise LiveReaderDeliveryError("local reader returned an unexpected acceptance response")
        if (value.get("event_id") != event_id or value.get("language") != expected_language
                or value.get("action") != "append" or value.get("text") != text):
            raise LiveReaderDeliveryError("local reader acceptance did not preserve the submitted payload")
        sequence = value.get("sequence")
        if not isinstance(sequence, int) or sequence < 1:
            raise LiveReaderDeliveryError("local reader returned an invalid event sequence")

        return LiveReaderDeliveryResult(
            delivery_status="delivered",
            parse_status="unverified",
            language=expected_language,
            appended_characters=len(text),
            event_id=event_id,
            sequence=sequence,
            detail="local reader server accepted the append; browser receipt, DOM insertion, and Migaku parsing remain unverified",
        )
