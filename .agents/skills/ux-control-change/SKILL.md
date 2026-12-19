---
name: ux-control-change
description: >-
  End-to-end cross-stack workflow for adding or changing LOOM-8 Control UX across the
  FM-1 firmware (LCP v1 & UI hooks), Android companion app (LoomControlEngine, APC LEDs,
  dashboard, and animated Visual Guide), README spec, automated host/unit tests, and
  optional live FM-1 USB verification. Use when the user asks to change APC Key 25 MK2
  mappings, add sequencer/controller workflows, or evolve LCP v1 UX.
---

# Cross-Stack UX & Control Change Workflow

Use this workflow whenever a UX change spans **both** the FM-1 firmware (`app/`) and the Android companion app (`clients/android/`), so firmware, protocol, Android engine, Visual Guide, docs, and tests stay strictly in sync in a single PR branch.

## Environment Defaults

```sh
export PATH="/Users/gab/.pyenv/versions/3.11.5/bin:$PATH"
export PYTHON=/Users/gab/.pyenv/versions/3.11.5/bin/python
export AC79_SDK=/Users/gab/side/fm1-loom-controller/base/.toolchain/ac79-sdk
export UPKR="$HOME/.cargo/bin/upkr"
export ANDROID_HOME="$HOME/Library/Android/sdk"
HW_PY=/Users/gab/g22/base/.venv/bin/python
```

## 1. Branch & Design Audit

Create a feature branch off `origin/loom-control` (never push directly to `loom-control`):

```sh
cd /Users/gab/side/fm1-loom-controller
git fetch origin && git checkout -b feat/<short-name> origin/loom-control
```

Before editing code, verify the three boundaries:

1. **FM-1 native behavior (`app/ui.c`, `app/pages.c`, `app/midicc.c`):** Reuse FM-1's own state machines (`ui.held`, `step_toggle()`, `step_length_to()`, `rec_settings()`, `page_turn()`, `page_knobs()`, `knob_do()`) rather than duplicating logic in Kotlin. Watch for hardware-polling overrides (e.g. `ui.btn = plat_buttons()` overwrites `ui.btn` every frame, so remote holds belong in `ctl.flags` checked by helpers like `ctl_rec_held()`).
2. **Protocol minimalism (`app/controller.h`, `app/controller.c`):** Keep new LCP v1 frames strictly 7-bit, additive, and backwards-compatible. Prefer extending `LCP_CMD_UI_NAV (0x18)` for simple nav/hold opcodes, and clear any remote holds inside `ctl_drop_port()` and `ctl_proj_changed()` so disconnects never leave the FM-1 stuck.
3. **Memory budgets:** Keep `ctl` alignment-packed in regular `.bss` (watch SD Card `pool_spare = 600 B`, Standard `pool_spare = 1520 B`, `.cache_ram <= 8192 B`, and Standard flash slot `<= 597,948 B`). If Standard flash gets tight after adding LCP logic, check `tools/size_fns.py` `COLD` / `OPTSIZE` (`-Os + nooutline`) before shrinking features.

## 2. Firmware Implementation & Host Verification

Edit `app/controller.h`, `app/controller.c`, and any minimal hooks in `app/pages.c` / `app/ui.c`:

- Keep Row 2 mirroring (`ctl_r2_mirror()`, `ctl_r2_page()`) and `ctl_sync_sel()` aligned so changing modes (e.g. held step -> wire page `40`, REC hold -> wire page `39`) automatically pushes fresh `LCP_MSG_PARAM_DESC` frames to the app.
- Build and test on host first:

```sh
./build.sh --host
./build.sh --card --host
"$PYTHON" tests/host/controller_test.py
```

Add focused tests in `tests/host/controller_test.py` exercising every new LCP command, edge case, error status, and state transition.

## 3. Android Engine, Dashboard & Visual Guide

Update the Android app in lockstep inside `clients/android/app/src/main/java/com/example/loom8control/`:

1. **`protocol/LcpConstants.kt`:** Add new command/message IDs, `UI_NAV_*` opcodes, `PAGE_NAMES` entries, and tap-vs-hold timing constants.
2. **`engine/LoomUiState.kt`:** Extend enums (`MiddleView`, `PadMode`, etc.) and UI state fields if needed.
3. **`engine/LoomControlEngine.kt`:**
   - Implement input state transitions (prefer tap-on-release for dual hold/tap buttons like `REC`, `REC ARM`, `SOLO`, and `SHIFT`, using monotonic `nowMs` + `tick(nowMs)` so everything is 100% deterministic in unit tests).
   - Update `isActivelyAnimating()` whenever a new timer is checked inside `tick(nowMs)`.
   - Update `drawAllHardware()` / `drawHardwareButtons()`, `buildUiState()`, `releaseAllHeld()`, and `markDisconnected()`.
4. **`ui/LoomGuideOverlay.kt`:** Keep the interactive hardware Visual Guide in sync (tabs, `OverviewZone` subtitles, action cards, and animated APC mockups — zero MIDI note/CC numbers in user-facing copy).
5. **`clients/android/app/src/test/.../LoomControlEngineTest.kt`:** Update any changed expectations and add deterministic unit tests covering every new tap, hold, pagination, LED color, and disconnect path.

## 4. Update Documentation

Update the **LCP v1** tables and **APC Key 25 MK2 Control Highlights** in `README.md` so the repository root stays the single source of truth for the protocol and controller layout.

## 5. Full Cross-Stack Verification Gate

Run all checks before opening the PR:

```sh
# 1. Host firmware + LCP + BLE + C DSP tests
./build.sh --host && ./build.sh --card --host
"$PYTHON" tests/host/controller_test.py
cc -O2 -Wall -Wextra -Ibase/include -Ibase/bt/ble -Ibase/device \
  -o /tmp/ctl_ble_test tests/host/controller_ble_test.c && /tmp/ctl_ble_test && rm -f /tmp/ctl_ble_test
for t in fx seq synth; do sh "tests/host/${t}_test.sh" >/dev/null || exit 1; done

# 2. Android unit tests + Debug & Release APK builds
(cd clients/android && ./gradlew testDebugUnitTest assembleDebug assembleRelease)

# 3. Real FM-1 Standard & SD Card release builds + UPKR boot_pack check
./build.sh --release <ver>-lc      && UPKR="$UPKR" sh base/tests/boot_pack_test.sh "$PWD/app/build"
./build.sh --card --release <ver>-lc && UPKR="$UPKR" sh base/tests/boot_pack_test.sh "$PWD/app/build"
git checkout -- firmware.json
```

### Optional Live FM-1 Hardware Smoke Check (if connected over USB)

```sh
"$HW_PY" base/tools/fm1_install.py "app/build/loom-<ver>-lc.fwsc" --yes
"$HW_PY" base/tools/fm1_remote.py crashes   # expect: crashes: none saved
# Send a quick Python mido SysEx script verifying HELLO + any new LCP opcodes end-to-end on silicon
```

## 6. Commit & Open PR

Push the feature branch and open a PR targeting `loom-control` (never push directly to `loom-control`):

```sh
git push -u origin feat/<short-name>
gh pr create -R gabrii/fm1-loom-control --base loom-control --head feat/<short-name> \
  --title "<concise UX change title>" \
  --body "<summary of firmware/LCP/Android/Visual Guide changes, build sizes, and test results>"
```
