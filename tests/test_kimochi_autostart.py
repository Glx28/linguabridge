from __future__ import annotations

import json
import subprocess
import unittest

from bridge.kimochi_autostart import KimochiAutoOcr, KimochiAutoOcrError


class KimochiAutoOcrTests(unittest.TestCase):
    def completed(self, state: bool, code: int = 0, stderr: str = ""):
        return subprocess.CompletedProcess([], code, json.dumps({"autoOcr": state}), stderr)

    def test_preserves_auto_ocr_that_was_already_enabled(self):
        calls = []

        def run(command, **_kwargs):
            calls.append(command)
            return self.completed(True)

        control = KimochiAutoOcr("/path with spaces/kimochi", run=run)
        self.assertFalse(control.enable_for_session())
        self.assertFalse(control.enabled_by_bridge)
        self.assertFalse(control.restore_after_session())
        self.assertEqual(len(calls), 1)

    def test_enables_then_restores_only_state_it_changed(self):
        states = [self.completed(False), self.completed(True), self.completed(False)]
        calls = []

        def run(command, **_kwargs):
            calls.append(command)
            return states.pop(0)

        control = KimochiAutoOcr("kimochi", run=run)
        self.assertTrue(control.enable_for_session())
        self.assertTrue(control.enabled_by_bridge)
        self.assertTrue(control.restore_after_session())
        self.assertFalse(control.enabled_by_bridge)
        self.assertEqual(calls[1][1:4], ["auto-ocr", "on", "--json"])
        self.assertIn("--no-start", calls[2])

    def test_restart_reenables_ocr_but_restores_initially_enabled_state(self):
        states = [
            self.completed(True),   # bridge startup: already enabled
            self.completed(False),  # Kimochi restart reset the runtime state
            self.completed(True),   # re-enable after restart
            self.completed(True),   # restore startup state on final shutdown
        ]
        calls = []

        def run(command, **_kwargs):
            calls.append(command)
            return states.pop(0)

        control = KimochiAutoOcr("kimochi", run=run)
        self.assertFalse(control.enable_for_session())
        self.assertTrue(control.enable_for_session())
        self.assertTrue(control.enabled_by_bridge)
        self.assertTrue(control.restore_after_session())
        self.assertEqual(calls[2][1:4], ["auto-ocr", "on", "--json"])
        self.assertEqual(calls[3][1:4], ["auto-ocr", "on", "--json"])

    def test_retries_only_the_transient_source_restore_error(self):
        states = [
            self.completed(False),
            self.completed(False, code=1, stderr="invalid: no source is selected"),
            self.completed(True),
        ]
        calls = []

        def run(command, **_kwargs):
            calls.append(command)
            return states.pop(0)

        control = KimochiAutoOcr("kimochi", run=run, sleep=lambda _seconds: None)
        self.assertTrue(control.enable_for_session())
        self.assertEqual(len(calls), 3)

    def test_fails_closed_for_other_cli_errors(self):
        states = [self.completed(False), self.completed(False, code=1, stderr="permission denied")]

        def run(_command, **_kwargs):
            return states.pop(0)

        control = KimochiAutoOcr("kimochi", run=run)
        with self.assertRaisesRegex(KimochiAutoOcrError, "permission denied"):
            control.enable_for_session()
        self.assertFalse(control.enabled_by_bridge)

    def test_missing_source_timeout_has_screen_source_and_opt_out_guidance(self):
        states = [
            self.completed(False),
            self.completed(False, code=1, stderr="invalid: no source is selected"),
        ]

        def run(_command, **_kwargs):
            return states.pop(0)

        ticks = iter((0.0, 0.0, 0.01, 0.01))
        control = KimochiAutoOcr(
            "kimochi", timeout_seconds=0.005, retry_seconds=0.001,
            run=run, monotonic=lambda: next(ticks), sleep=lambda _seconds: None,
        )
        with self.assertRaisesRegex(KimochiAutoOcrError, "--no-kimochi-auto-ocr"):
            control.enable_for_session()
        self.assertFalse(control.enabled_by_bridge)

    def test_does_not_restart_kimochi_during_cleanup(self):
        states = [self.completed(False), self.completed(True), self.completed(False, code=3)]
        calls = []

        def run(command, **_kwargs):
            calls.append(command)
            return states.pop(0)

        control = KimochiAutoOcr("kimochi", run=run)
        control.enable_for_session()
        self.assertFalse(control.restore_after_session())
        self.assertIn("--no-start", calls[-1])

    def test_invalid_timing_is_rejected(self):
        for timeout, retry in ((0, 1), (1, 0), (float("inf"), 1)):
            with self.subTest(timeout=timeout, retry=retry), self.assertRaises(ValueError):
                KimochiAutoOcr("kimochi", timeout_seconds=timeout, retry_seconds=retry)


if __name__ == "__main__":
    unittest.main()
