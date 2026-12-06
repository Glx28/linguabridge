#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: scripts/run-desktop-bridge.sh --language zh|ja|fr [options]

Options:
  --receiver reader|clipboard  Migaku delivery adapter (default: reader)
  --python PATH                Python executable (default: python3)
  --kimochi-path PATH          Kimochi executable (default: kimochi)
  --db PATH                    SQLite history/queue path
  --log-dir PATH               Local log directory
  --reader-port PORT           Loopback reader port (default: 18765)
  --minimum-confidence VALUE   Automatic language confidence floor (default: 0.65)
  --no-kimochi-auto-ocr       Leave Kimochi Auto OCR unchanged (hook/manual capture)
  --cdp URL                    Loopback CDP origin for clipboard receiver
  --dry-run                    Print the resolved commands without starting them
  -h, --help                   Show this help

The reader receiver uses http://127.0.0.1:PORT and opens no network listener.
EOF
}

fail() { printf 'error: %s\n' "$*" >&2; exit 2; }

language=
receiver=reader
python_bin=python3
kimochi_path=kimochi
reader_port=18765
minimum_confidence=0.65
cdp_url=http://127.0.0.1:9224
dry_run=0
manage_kimochi_auto_ocr=1

state_root=${XDG_STATE_HOME:-"${HOME:?HOME is not set}/.local/state"}/migaku-ocr
db_path=$state_root/bridge-history.sqlite3
log_dir=$state_root/logs

while (($#)); do
  case "$1" in
    --language)
      (($# >= 2)) || fail "--language requires a value"
      language=$2; shift 2 ;;
    --receiver)
      (($# >= 2)) || fail "--receiver requires a value"
      receiver=$2; shift 2 ;;
    --python)
      (($# >= 2)) || fail "--python requires a value"
      python_bin=$2; shift 2 ;;
    --kimochi-path)
      (($# >= 2)) || fail "--kimochi-path requires a value"
      kimochi_path=$2; shift 2 ;;
    --db)
      (($# >= 2)) || fail "--db requires a value"
      db_path=$2; shift 2 ;;
    --log-dir)
      (($# >= 2)) || fail "--log-dir requires a value"
      log_dir=$2; shift 2 ;;
    --reader-port)
      (($# >= 2)) || fail "--reader-port requires a value"
      reader_port=$2; shift 2 ;;
    --minimum-confidence)
      (($# >= 2)) || fail "--minimum-confidence requires a value"
      minimum_confidence=$2; shift 2 ;;
    --no-kimochi-auto-ocr) manage_kimochi_auto_ocr=0; shift ;;
    --cdp)
      (($# >= 2)) || fail "--cdp requires a value"
      cdp_url=$2; shift 2 ;;
    --dry-run) dry_run=1; shift ;;
    -h|--help) usage; exit 0 ;;
    --) shift; (($# == 0)) || fail "unexpected positional arguments" ;;
    *) fail "unknown option: $1" ;;
  esac
done

case "$language" in zh|ja|fr) ;; *) fail "--language must be zh, ja, or fr" ;; esac
case "$receiver" in reader|clipboard) ;; *) fail "--receiver must be reader or clipboard" ;; esac
[[ $reader_port =~ ^[0-9]+$ ]] || fail "--reader-port must be an integer"
((reader_port >= 1 && reader_port <= 65535)) || fail "--reader-port must be between 1 and 65535"
[[ $minimum_confidence =~ ^[0-9]+([.][0-9]+)?$ ]] || fail "--minimum-confidence must be a number from 0 to 1"
awk -v confidence="$minimum_confidence" 'BEGIN { exit !(confidence >= 0 && confidence <= 1) }' || fail "--minimum-confidence must be a number from 0 to 1"
[[ -n $python_bin && -n $kimochi_path && -n $db_path && -n $log_dir ]] || fail "paths and executable names cannot be empty"

project_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd -- "$project_root"
reader_endpoint=http://127.0.0.1:$reader_port
reader_log=$log_dir/live-reader.log
bridge_log=$log_dir/desktop-bridge.log

if ((dry_run)); then
  printf 'project=%q\nlanguage=%q\nreceiver=%q\ndb=%q\nlog_dir=%q\n' \
    "$project_root" "$language" "$receiver" "$db_path" "$log_dir"
  if ((manage_kimochi_auto_ocr)); then printf 'kimochi_auto_ocr=on\n'; else printf 'kimochi_auto_ocr=unchanged\n'; fi
  if [[ $receiver == reader ]]; then
    printf 'reader: %q -u -m bridge.live_reader --host 127.0.0.1 --port %q\n' "$python_bin" "$reader_port"
  fi
  printf 'bridge: %q -u -m bridge.desktop_bridge --language %q --receiver %q --minimum-confidence %q --reader-endpoint %q --cdp %q --kimochi-path %q --db %q\n' \
    "$python_bin" "$language" "$receiver" "$minimum_confidence" "$reader_endpoint" "$cdp_url" "$kimochi_path" "$db_path"
  if ((!manage_kimochi_auto_ocr)); then printf 'bridge option: --no-kimochi-auto-ocr\n'; fi
  exit 0
fi

command -v "$python_bin" >/dev/null 2>&1 || fail "Python executable not found: $python_bin"
command -v "$kimochi_path" >/dev/null 2>&1 || fail "Kimochi executable not found: $kimochi_path"
mkdir -p -- "$(dirname -- "$db_path")" "$log_dir"

reader_pid=
bridge_pid=
cleanup() {
  local rc=$?
  trap - INT TERM HUP EXIT
  if [[ -n ${bridge_pid:-} ]] && kill -0 "$bridge_pid" 2>/dev/null; then
    # The bridge handles SIGINT by draining/closing SQLite and terminating Kimochi.
    kill -INT -- "-$bridge_pid" 2>/dev/null || kill -INT "$bridge_pid" 2>/dev/null || true
    for _ in {1..100}; do
      kill -0 "$bridge_pid" 2>/dev/null || break
      sleep 0.1
    done
    if kill -0 "$bridge_pid" 2>/dev/null; then
      kill -TERM -- "-$bridge_pid" 2>/dev/null || kill -TERM "$bridge_pid" 2>/dev/null || true
    fi
    wait "$bridge_pid" 2>/dev/null || true
  fi
  if [[ -n ${reader_pid:-} ]] && kill -0 "$reader_pid" 2>/dev/null; then
    kill -TERM "$reader_pid" 2>/dev/null || true
    wait "$reader_pid" 2>/dev/null || true
  fi
  exit "$rc"
}
trap cleanup EXIT INT TERM HUP

if [[ $receiver == reader ]]; then
  if "$python_bin" - "$reader_port" <<'PY'
import socket, sys
sock = socket.socket()
try:
    sock.bind(("127.0.0.1", int(sys.argv[1])))
except OSError:
    raise SystemExit(1)
finally:
    sock.close()
PY
  then :; else fail "127.0.0.1:$reader_port is already in use; refusing to attach to an unknown local server"; fi

  "$python_bin" -u -m bridge.live_reader --host 127.0.0.1 --port "$reader_port" \
    >>"$reader_log" 2>&1 &
  reader_pid=$!
  ready=0
  for _ in {1..50}; do
    kill -0 "$reader_pid" 2>/dev/null || break
    if "$python_bin" - "$reader_endpoint" <<'PY' >/dev/null 2>&1
import sys, urllib.request
with urllib.request.urlopen(sys.argv[1] + "/api/status", timeout=0.25) as response:
    raise SystemExit(0 if response.status == 200 else 1)
PY
    then ready=1; break; fi
    sleep 0.1
  done
  ((ready == 1)) || fail "reader did not become ready; see $reader_log"
  printf 'Live reader: %s/read/%s\n' "$reader_endpoint" "$language"
fi

command -v setsid >/dev/null 2>&1 || fail "setsid is required to shut down the bridge and its Kimochi child as one process group"
args=(--language "$language" --receiver "$receiver" --minimum-confidence "$minimum_confidence" --reader-endpoint "$reader_endpoint"
      --cdp "$cdp_url" --kimochi-path "$kimochi_path" --db "$db_path")
if ((!manage_kimochi_auto_ocr)); then args+=(--no-kimochi-auto-ocr); fi
setsid "$python_bin" -u -m bridge.desktop_bridge "${args[@]}" >>"$bridge_log" 2>&1 &
bridge_pid=$!
printf 'Desktop bridge running for %s; logs: %s\n' "$language" "$bridge_log"
wait "$bridge_pid"
status=$?
bridge_pid=
exit "$status"
