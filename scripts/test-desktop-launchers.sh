#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
launcher=$root/scripts/run-desktop-bridge.sh

reader_output=$(
  "$launcher" --language ja --receiver reader --reader-port 19001 \
    --minimum-confidence 0.7 --db '/tmp/linguabridge test/history.sqlite3' --log-dir '/tmp/linguabridge test/logs' --dry-run
)
grep -Fq 'language=ja' <<<"$reader_output"
grep -Fq -- '--reader-endpoint http://127.0.0.1:19001' <<<"$reader_output"
grep -Fq -- '--minimum-confidence 0.7' <<<"$reader_output"
grep -Fq -- 'kimochi_auto_ocr=on' <<<"$reader_output"
grep -Fq -- '--db /tmp/bridge\ data/history.sqlite3' <<<"$reader_output" || \
  grep -Fq -- '--db /tmp/linguabridge\ test/history.sqlite3' <<<"$reader_output"

clipboard_output=$("$launcher" --language fr --receiver clipboard --dry-run)
grep -Fq 'receiver=clipboard' <<<"$clipboard_output"
grep -Fq 'kimochi_auto_ocr=on' <<<"$clipboard_output"
if grep -Fq 'reader:' <<<"$clipboard_output"; then
  printf 'clipboard mode unexpectedly starts a reader\n' >&2
  exit 1
fi

opt_out_output=$("$launcher" --language ja --no-kimochi-auto-ocr --dry-run)
grep -Fq 'kimochi_auto_ocr=unchanged' <<<"$opt_out_output"
grep -Fq -- 'bridge option: --no-kimochi-auto-ocr' <<<"$opt_out_output"

if "$launcher" --language en --dry-run >/dev/null 2>&1; then
  printf 'invalid language was accepted\n' >&2
  exit 1
fi
if "$launcher" --language zh --minimum-confidence 1.1 --dry-run >/dev/null 2>&1; then
  printf 'desktop launcher accepted an invalid confidence threshold\n' >&2
  exit 1
fi

if command -v pwsh >/dev/null 2>&1; then
  powershell_output=$(
    pwsh -NoProfile -File "$root/scripts/run-desktop-bridge.ps1" \
      -Language fr \
      -Python 'C:\Python Tools\python.exe' \
      -KimochiPath 'C:\Kimochi Tools\kimochi.exe' \
      -MinimumConfidence 0.7 \
      -DbPath "$root/test state/history.sqlite3" \
      -LogDir "$root/test state/logs" \
      -DryRun
  )
  grep -Fq 'Language: fr' <<<"$powershell_output"
  grep -Fq 'Reader: "C:\Python Tools\python.exe"' <<<"$powershell_output"
  grep -Fq -- '--kimochi-path "C:\Kimochi Tools\kimochi.exe"' <<<"$powershell_output"
  grep -Fq -- '--minimum-confidence 0.7' <<<"$powershell_output"
  grep -Fq 'Kimochi Auto OCR: on for this session' <<<"$powershell_output"

  powershell_opt_out=$(pwsh -NoProfile -File "$root/scripts/run-desktop-bridge.ps1" \
    -Language ja -NoKimochiAutoOcr -DbPath "$root/test state/opt-out.sqlite3" \
    -LogDir "$root/test state/opt-out-logs" -DryRun)
  grep -Fq 'Kimochi Auto OCR: unchanged' <<<"$powershell_opt_out"
  grep -Fq -- '--no-kimochi-auto-ocr' <<<"$powershell_opt_out"

  if pwsh -NoProfile -File "$root/scripts/run-desktop-bridge.ps1" -Language en -DryRun >/dev/null 2>&1; then
    printf 'PowerShell launcher accepted an invalid language\n' >&2
    exit 1
  fi
  if pwsh -NoProfile -File "$root/scripts/run-desktop-bridge.ps1" -Language zh -ReaderPort 0 -DryRun >/dev/null 2>&1; then
    printf 'PowerShell launcher accepted an invalid reader port\n' >&2
    exit 1
  fi
  if pwsh -NoProfile -File "$root/scripts/run-desktop-bridge.ps1" -Language zh -MinimumConfidence 1.1 -DryRun >/dev/null 2>&1; then
    printf 'PowerShell launcher accepted an invalid confidence threshold\n' >&2
    exit 1
  fi
else
  printf 'PowerShell dry-run skipped: pwsh is unavailable\n'
fi

printf 'desktop launcher dry-run checks passed\n'
