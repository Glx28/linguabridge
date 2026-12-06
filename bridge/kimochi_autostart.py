"""Temporarily enable Kimochi Auto OCR through its supported CLI.

Kimochi's Auto OCR toggle is runtime view state and returns to off on cold
launch. This helper lets a bridge session opt in while preserving an already
enabled state and restoring off only when this helper enabled it.
"""

from __future__ import annotations

import json
import subprocess
import time
from collections.abc import Callable, Sequence


class KimochiAutoOcrError(RuntimeError):
    pass


class KimochiAutoOcr:
    def __init__(
        self,
        executable: str,
        *,
        timeout_seconds: float = 20.0,
        retry_seconds: float = 0.5,
        run: Callable[..., subprocess.CompletedProcess[str]] = subprocess.run,
        monotonic: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], None] = time.sleep,
    ):
        if timeout_seconds <= 0 or not timeout_seconds < float("inf"):
            raise ValueError("timeout_seconds must be finite and positive")
        if retry_seconds <= 0 or not retry_seconds < float("inf"):
            raise ValueError("retry_seconds must be finite and positive")
        if not executable.strip():
            raise ValueError("Kimochi executable cannot be empty")
        self.executable = executable
        self.timeout_seconds = timeout_seconds
        self.retry_seconds = retry_seconds
        self._run = run
        self._monotonic = monotonic
        self._sleep = sleep
        self._enabled_by_bridge = False
        self._initial_state: bool | None = None

    @property
    def enabled_by_bridge(self) -> bool:
        return self._enabled_by_bridge

    def enable_for_session(self) -> bool:
        """Ensure Auto OCR is on; return True only when this instance turned it on.

        `auto-ocr --json` uses Kimochi's documented CLI and starts the app when
        needed. If its saved source is still restoring, `auto-ocr on` can report
        that no source is selected; that specific transient condition is retried.
        Other failures are surfaced immediately.
        """
        result = self._call(("auto-ocr", "--json"))
        state = self._read_state(result, "query Auto OCR")
        if self._initial_state is None:
            self._initial_state = state
        if state:
            return False

        deadline = self._monotonic() + self.timeout_seconds
        last_error = ""
        while self._monotonic() < deadline:
            result = self._call(("auto-ocr", "on", "--json"))
            if result.returncode == 0:
                self._enabled_by_bridge = True
                if self._read_state(result, "enable Auto OCR"):
                    return True
                self._enabled_by_bridge = False
                raise KimochiAutoOcrError("Kimochi reported success but Auto OCR remains off")

            last_error = self._error_text(result)
            if "no source is selected" not in last_error.casefold():
                raise KimochiAutoOcrError(f"could not enable Kimochi Auto OCR: {last_error}")
            self._sleep(min(self.retry_seconds, max(0.0, deadline - self._monotonic())))

        raise KimochiAutoOcrError(
            "timed out waiting for Kimochi's saved capture source; select a screen/window in Kimochi, "
            "or use --no-kimochi-auto-ocr for hook-only/manual capture. "
            f"Auto OCR was not enabled ({last_error or 'no source selected'})"
        )

    def restore_after_session(self) -> bool:
        """Restore the Auto OCR state observed at bridge startup; never start Kimochi."""
        if not self._enabled_by_bridge:
            return False
        desired = self._initial_state if self._initial_state is not None else False
        result = self._call(("auto-ocr", "on" if desired else "off", "--json", "--no-start"))
        if result.returncode != 0:
            if result.returncode == 3:
                # Kimochi was closed while the bridge was running. The
                # --no-start guard prevents cleanup from reopening its UI.
                self._enabled_by_bridge = False
                return False
            raise KimochiAutoOcrError(
                f"could not restore Kimochi Auto OCR: {self._error_text(result)}"
            )
        state = self._read_state(result, "restore Auto OCR")
        self._enabled_by_bridge = False
        if state != desired:
            raise KimochiAutoOcrError("Kimochi Auto OCR did not return to its initial state after shutdown")
        return True

    def _call(self, arguments: Sequence[str]) -> subprocess.CompletedProcess[str]:
        try:
            return self._run(
                [self.executable, *arguments, "--timeout", str(self.timeout_seconds)],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                # Kimochi's CLI may need up to 60 seconds to finish a first
                # detached app launch, regardless of its --timeout value.
                timeout=max(self.timeout_seconds + 2, 62),
                check=False,
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise KimochiAutoOcrError(f"Kimochi CLI did not respond: {exc}") from exc

    @staticmethod
    def _read_state(result: subprocess.CompletedProcess[str], operation: str) -> bool:
        if result.returncode != 0:
            raise KimochiAutoOcrError(
                f"could not {operation}: {KimochiAutoOcr._error_text(result)}"
            )
        try:
            payload = json.loads(result.stdout)
        except (json.JSONDecodeError, TypeError) as exc:
            raise KimochiAutoOcrError(f"Kimochi returned invalid JSON while attempting to {operation}") from exc
        state = payload.get("autoOcr") if isinstance(payload, dict) else None
        if not isinstance(state, bool):
            raise KimochiAutoOcrError(f"Kimochi omitted its Auto OCR state while attempting to {operation}")
        return state

    @staticmethod
    def _error_text(result: subprocess.CompletedProcess[str]) -> str:
        return (result.stderr or result.stdout or f"exit code {result.returncode}").strip()
