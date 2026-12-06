"""Package-scoped Android delivery to Migaku's verified ACTION_SEND receiver.

This ADB adapter is for development/desktop-connected use. The Android app should
use the same action/extras natively; it must not depend on a computer or ADB.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shlex
import subprocess
from dataclasses import asdict, dataclass


MIGAKU_PACKAGE = "com.migaku.android.alpha"
TEXT_EXTRA = "android.intent.extra.TEXT"


@dataclass(frozen=True)
class AndroidDeliveryResult:
    status: str
    package: str
    mime_type: str
    text_sha256: str
    character_count: int
    expected_language: str | None
    parse_status: str
    detail: str


def send_command(text: str, package: str = MIGAKU_PACKAGE) -> list[str]:
    if not text.strip():
        raise ValueError("refusing to deliver empty text")
    if "\x00" in text:
        raise ValueError("Android intent text cannot contain NUL")
    remote = shlex.join([
        "am", "start", "-W", "-a", "android.intent.action.SEND",
        "-t", "text/plain", "-p", package, "--es", TEXT_EXTRA, text,
    ])
    return ["adb", "shell", remote]


def submit_text(text: str, expected_language: str | None = None,
                package: str = MIGAKU_PACKAGE) -> AndroidDeliveryResult:
    """Deliver one already-filtered payload; report activity handoff, not parse success."""
    result = subprocess.run(send_command(text, package), text=True,
                            capture_output=True, check=False)
    detail = (result.stdout + result.stderr).strip()
    successful = result.returncode == 0 and "Status: ok" in detail
    return AndroidDeliveryResult(
        status="activity_accepted" if successful else "delivery_failed",
        package=package,
        mime_type="text/plain",
        text_sha256=hashlib.sha256(text.encode("utf-8")).hexdigest(),
        character_count=len(text),
        expected_language=expected_language,
        parse_status="unverified",
        detail=detail,
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Send filtered text to Migaku Android")
    parser.add_argument("text", help="One filtered text batch; only use after selecting the same Migaku learning language")
    parser.add_argument("--language", choices=("zh", "ja", "fr"), required=True,
                        help="Expected active Migaku language; this tool cannot change or detect it")
    parser.add_argument("--package", default=MIGAKU_PACKAGE)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    command = send_command(args.text, args.package)
    if args.dry_run:
        print(json.dumps({"status": "dry_run", "language": args.language,
                          "command": command}, ensure_ascii=False))
        return 0
    result = submit_text(args.text, args.language, args.package)
    print(json.dumps(asdict(result), ensure_ascii=False))
    return 0 if result.status == "activity_accepted" else 1


if __name__ == "__main__":
    raise SystemExit(main())
