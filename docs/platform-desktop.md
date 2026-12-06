# Desktop launcher setup

The desktop launcher starts the loopback Migaku reader (for the `reader` receiver) and `bridge.desktop_bridge`. The bridge starts Kimochi's JSONL watch process, filters and stabilizes its events through the shared Python core, then delivers bounded batches. The launchers do not install Kimochi, change system packages, start a browser, or modify browser profiles.

## Prerequisites

- Python 3 available as `python3` on Linux or `python` on Windows. Run the repository from its checked-out directory.
- Kimochi installed and configured separately, with the desired OCR/game source selected. The runner expects Kimochi's `watch scan line source` command.
- Migaku available in a browser.
- For the default `reader` receiver: open the matching local route in Migaku Web (Android) or a Migaku-enabled desktop browser, enable Migaku for the local site, and select **Full power**. Set Migaku's learning language to the same value passed to the bridge.

These launchers only orchestrate the existing interfaces. Kimochi v1.3.0's release AppImage was verified against its published size and updater signature, then run from isolated XDG directories on the Niri workstation. Its startup reported `Wayland capture: native driver niri`; a dedicated local Brave fixture was selectable by name, and the source plus PaddleOCR engine restored after a cold restart. Auto OCR itself restarted **off**. Turning it on through the Kimochi CLI (without a scan command) emitted Japanese and Chinese finalized Log lines and a scan event; that scan included unrelated interface strings, so raw scans still require filtering. This verifies post-restart capture after explicit Auto OCR activation, but not unattended Auto OCR startup or long-idle behavior. Earlier manual scans and French Auto OCR forwarding into the reader are recorded in the research report; the cold-restart result narrows the current limitation to Auto OCR not being automatically enabled on startup. Kimochi is not installed persistently, and Windows runtime capture remains unverified. Current Kimochi Linux documentation explicitly lists Niri as supported and says it enumerates its own screens/windows; its generic Wayland portal-picker instructions apply to other compositors. Configure the desired source in Kimochi. The launcher does not depend on X11 utilities such as `xrandr` or `xdotool`.

Kimochi's CLI has a documented `auto-ocr on|off` command. Kimochi-backed desktop launches enable that runtime toggle by default for the bridge session. The bridge reads the current state, enables only when needed, retries the transient “no source selected” restoration condition, and supervises the `watch scan line source` process with bounded exponential reconnect backoff (0.5–15 seconds by default). After each watch restart it rechecks Auto OCR and enables it again if Kimochi reset the runtime toggle. At final shutdown it restores the Auto OCR state observed at bridge startup, including preserving an initially enabled state across Kimochi restarts. Shutdown uses `--no-start`, so it will not reopen Kimochi if the user closed it. The final scan surface is closed on stream EOF so duplicate/reappearance policy remains correct across restarts. Use `--no-kimochi-auto-ocr` for hook-only or manual setups; stdin replay never starts or changes Kimochi. `--kimochi-reconnect-limit N` bounds restarts for diagnostics; zero (the default) keeps monitoring until stopped. This does not bypass Kimochi's source selection or OS screen-capture permission, and Kimochi still starts Auto OCR off on later cold launches.

## Linux (including Wayland/Niri)

From the repository root:

```sh
./scripts/run-desktop-bridge.sh --language zh
```

The script uses the `reader` receiver by default. Before it can deliver to Migaku, open this route in the Migaku-enabled browser and enable Migaku for the local site:

```text
http://127.0.0.1:18765/read/zh
```

Use `/read/ja` or `/read/fr` for Japanese or French. Select the same active Migaku learning language. The reader route is site-specific and must be enabled in Migaku; the bridge does not change that setting automatically.

The script starts the reader bound to `127.0.0.1`, waits for its status route, then starts the bridge. Press Ctrl+C to stop the bridge, its Kimochi child, and the reader. It refuses to attach to an already occupied reader port.

Useful options:

```sh
./scripts/run-desktop-bridge.sh --language ja --reader-port 18766
./scripts/run-desktop-bridge.sh --language fr --db "$HOME/private/migaku-fr.sqlite3" --log-dir "$HOME/private/migaku-logs"
./scripts/run-desktop-bridge.sh --language zh --python /path/to/python --kimochi-path /path/to/kimochi
./scripts/run-desktop-bridge.sh --language zh --dry-run
```

The default database and logs are stored under `${XDG_STATE_HOME:-~/.local/state}/migaku-ocr`. Logs include captured text and should be treated as private. Paths and executable names can be overridden.

## Windows

Run from PowerShell 7 in the repository checkout:

```powershell
pwsh -File .\scripts\run-desktop-bridge.ps1 -Language zh
```

Open `http://127.0.0.1:18765/read/zh` in a Migaku-enabled browser, enable Migaku for that local site with **Full power**, and make sure its learning language is Chinese. Change both the route and `-Language` for Japanese or French.

Examples:

```powershell
pwsh -File .\scripts\run-desktop-bridge.ps1 -Language ja -ReaderPort 18766
pwsh -File .\scripts\run-desktop-bridge.ps1 -Language fr -DbPath 'D:\Migaku Private\fr.sqlite3' -LogDir 'D:\Migaku Private\logs'
pwsh -File .\scripts\run-desktop-bridge.ps1 -Language zh -Python 'C:\Tools\Python\python.exe' -KimochiPath 'C:\Tools\Kimochi\kimochi.exe' -DryRun
```

The default database and logs are under `%LOCALAPPDATA%\MigakuImmersionBridge`. Log files contain captured text and should be treated as private. Ctrl+C stops the bridge and reader; the bridge handles shutdown of its Kimochi child before the launcher stops the local server.

## Optional Clipboard receiver

The clipboard receiver uses Migaku's Clipboard UI through a dedicated Chromium profile and loopback-only CDP. It does not use the operating-system clipboard. The script does not launch or configure this browser; start the isolated profile yourself with its debugging listener bound only to `127.0.0.1`, open Migaku Clipboard, then run:

```sh
./scripts/run-desktop-bridge.sh --language zh --receiver clipboard --cdp http://127.0.0.1:9224
```

The receiver checks Migaku Clipboard's selected language before it writes. Install the optional Python dependency with `python3 -m pip install -r requirements-desktop.txt` if needed. This is an unofficial, version-sensitive Migaku UI adapter. It is not an official API and must not be connected to an everyday browser profile.

## Resource and delivery notes

- Both launchers pass the learning language explicitly. The reader API checks that language and preserves the exact payload, but it cannot inspect Migaku's private language setting; verify the Migaku setting matches.
- Automatic delivery requires classifier confidence of at least `0.65` by default, matching the Android shared-core gate. This blocks low-confidence Han-only selected-language guesses even for finalized game-hook/OCR events. Set `--minimum-confidence 0.55` in the desktop launcher or CLI only when you intentionally prefer recall over Chinese/Japanese precision; the launcher validates values from 0 to 1 on Linux and Windows.
- `delivered` means the receiver accepted a handoff. The local reader does not report a Migaku parse callback; its parsing status remains `unverified`.
- The processor's current language classifier is exploratory. It still has known Han-only Chinese/Japanese ambiguity, short French false negatives, and mixed-language span leakage. Do not treat this prototype as strict production filtering.
- The SQLite queue and logs are local. Choose a private directory and retention policy appropriate for the text being captured.
