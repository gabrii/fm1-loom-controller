# LOOM-8 Control

A fork of [LOOM-8](https://github.com/charlesvestal/fm1-loom) for the **M-VAVE FM-1** that adds the bidirectional **LOOM Control Protocol (LCP v1)** over USB Cable MIDI and Bluetooth LE MIDI, paired with a native Android companion app for controlling LOOM-8 with an **Akai APC Key 25 MK2** — plus a few personal firmware UX tweaks kept intentionally on this fork.

- **Web Installer** (Chrome or Edge, FM-1 connected over USB): <https://gabrii.github.io/fm1-loom-control/install/>
- **Web Installer — LOOM-8 Control SD** (m-card mod or FAT32 USB drive): <https://gabrii.github.io/fm1-loom-control/install/card/>
- **Releases** (FM-1 firmware `.fwsc` & Android `.apk`): <https://github.com/gabrii/fm1-loom-control/releases>
- **Android Companion App**: [`clients/android/`](clients/android/)
- **Protocol Specification**: [LOOM Control Protocol (LCP v1)](#loom-control-protocol-lcp-v1) (below)
- **LOOM-8 Manual**: [`docs/MANUAL.md`](docs/MANUAL.md) (upstream: [charlesvestal/fm1-loom](https://github.com/charlesvestal/fm1-loom))

> Installing custom firmware is at your own risk — back up your projects first. The web installer includes a Backup tool and can restore M-VAVE's stock firmware at any time.

## What's Added Over Upstream LOOM-8

### 1. LOOM Control Protocol & Companion App
- **Full-feature firmware + LCP v1 (`app/controller.h`, `app/controller.c`)**: bidirectional track, pattern, scene, track/drum step sequencer, parameter, transport, live-meter, playhead, record-settings hold, and hardware key-LED sync over both USB MIDI and BLE MIDI — with all upstream features (14 engines, Bluetooth MIDI/audio, 10-channel USB audio, dual-core rendering) kept intact.
- **Android companion app (`clients/android/`)**: live dashboard matching the FM-1's colors and layout, full Akai APC Key 25 MK2 pad/LED/knob/keyboard bridge (Scenes, Patterns with hold-to-clone & 3s delete guards, 16-step Track & Drum sequencers with step-length bars & held-step knobs, hold-Record settings, Shift tap view cycling, and live meters), an interactive animated Visual Guide, and automatic USB/BLE transport switching.

### 2. Firmware UX Enhancements (Non-LCP)
Personal tweaks added directly to the base LOOM-8 firmware on this fork (not specific to external controllers and not targeted for upstreaming):

- **Conductor-snap sibling key LEDs (`app/ui.c`, `app/seq/seq.c`)**: When a synth track follows the Conductor with scale snapping active (`seq_brain_note()`), holding any key (built-in or external MIDI) lights *all* keys on the FM-1 keyboard that resolve to the same snapped pitch — making it immediately clear which neighboring keys collapse to the same note and where the next distinct scale degree sits.
- **LOOM-8 Control boot splash (`app/app.c`)**: Two-strip boot splash displaying `C O N T R O L` beneath the woven tracks so fork builds are visually distinct at power-on.

---

## LOOM Control Protocol (LCP v1)

Wire protocol implemented by the LOOM-8 Control firmware (`app/controller.h`, `app/controller.c`).

### Transport & Framing

- **SysEx framing:** `F0 7D 4C 50 01 <msg> [<payload...>] F7`
  - `7D` = non-commercial/educational manufacturer ID
  - `4C 50` = `"LP"` (unified across both **USB Cable MIDI** and **Bluetooth LE MIDI**; avoids colliding with `fm1-base`'s USB `remote_frame()` `"LC"` `7D 4C 43` and LOOM-8 sample/perf SysEx `"FL"` `7D 46 4C`)
  - `01` = protocol version 1
  - Every payload byte is strictly 7-bit (`0x00..0x7F`). Multi-byte unsigned integers are 14-bit little-endian (`lo = v & 0x7F`, `hi = (v >> 7) & 0x7F`); signed 7-bit deltas use 2's complement (`0x01..0x3F` = `+1..+63`, `0x40..0x7F` = `-64..-1`).
  - Length-prefixed ASCII strings: `<len> <c0> ... <c_{len-1}>` (7-bit printable ASCII).
- **Transports:** Identical framing over **Bluetooth LE MIDI** (RX via `ble_midi_dec` -> `CIN 4..7` -> `ctl_midi_pkt`, TX via `plat_ble_stream` lock-free ring prioritizing musical MIDI between frames) and **USB MIDI** (RX via `app_sysex`, TX via `plat_sysex_send`).
- **Opt-in activation & USB robustness:** Completely silent (zero unsolicited SysEx, zero meter traffic) until a controller sends `HELLO`. Automatically deactivates on `BYE`, BLE disconnect, USB cable pull / bus suspend (`!plat_usb_alive()`), USB bus reset (`plat_usb_session()`), or after **600 ms** if the USB host stops draining `sx_out_q` (`plat_sysex_queued() > 0` stalled). Sending `HELLO` on BLE immediately drops a dead/backpressured `TO_USB` port so failover never starves BLE; sending `HELLO` on USB while `sx_out_q` is still full defers `HELLO_REPLY` until room opens so it is never dropped and always precedes `STATE_BOUNDARY(BEGIN)`. Ordinary MIDI and project storage formats stay 100% compatible with upstream LOOM-8.

### Capabilities (`caps`, 14-bit mask)

| Bit | Name | Meaning |
| --- | --- | --- |
| 0 | `CAP_STATE` | Live authoritative state delta notifications |
| 1 | `CAP_METERS` | 8-track real post-fader audio meter stream |
| 2 | `CAP_DRUM_HITS` | Remote kit drum-hit bitmasks |
| 3 | `CAP_AUTO_SNAP` | `HELLO` automatically streams a full initial snapshot |
| 4 | `CAP_PATSONG` | Pattern & song state + `PATTERN_SELECT` / `PATTERN_CLONE` |
| 5 | `CAP_SHIFT_PRM` | Momentary Shift-layer parameters (PIDs `8..15`) |

### Controller → Firmware Commands (`0x01..0x3F`)

| Msg | Name | Payload | Semantics |
| --- | --- | --- | --- |
| `0x01` | `HELLO` | `req, caps_lo, caps_hi, meter_ms` | Activate session on receiving port (`meter_ms`: `0` = 67 ms / ~15 Hz, else `30..127` ms). Replies with `HELLO_REPLY`, then streams snapshot if `CAP_AUTO_SNAP` is set. |
| `0x02` | `GET_STATE` | `req, sections` | Stream snapshot (`sections` bitmask, `0x7F` = all: bit0 tracks/sel, bit1 scenes, bit2 transport, bit3 mutes, bit4 pat/song, bit5 params). |
| `0x03` | `SELECT_TRACK` | `req, trk` | Select track (`0..7` instruments, `8..13` aux: `8`=`COND`, `9`=`THROW`, `10`=`FX I`, `11`=`FX II`, `12`=`WEAVE`, `13`=`MOD`). Calls `track_select()`, moves aux selections onto an active page (`P_ENGINE` / `P_MOD`) when needed, and updates `eng_midi_trk`. |
| `0x04` | `PRESET_STEP` | `req, trk, dir` | Step synth preset or drum kit by signed 7-bit `dir` (`trk=0x7F` = active instrument). Skips empty user slots; never touches scenes/patterns. |
| `0x07` | `PARAM_DELTA` | `req, trk, pid, delta` | Relative signed 7-bit edit on logical `pid` (`0..15`, `trk=0x7F` = active). Clamps natively, records automation if live-recording, immediately emits `PARAM_STATE`. |
| `0x08` | `PARAM_SET` | `req, trk, pid, val_lo, val_hi` | Absolute 14-bit set on scalar logical `pid` (rejected with `ERR_UNSUP` when unavailable or non-scalar mirrored knob). |
| `0x09` | `SCENE_SELECT` | `req, scene, flags` | Select/cue scene `0..31`. `flags` bit0=allow create on empty (default `0`: refuses empty with `ERR_EMPTY`), bit1=immediate `SCENE_NOW`. |
| `0x0A` | `SCENE_CREATE` | `req, scene, flags` | Explicitly create copy of current scene in unused slot `0..31` using native `scene_go()`. Refuses already-used slot with `ERR_STATE`. |
| `0x0B` | `SCENE_PAGE` | `req, page` | Set browse page `0` (S1–S16), `1` (S17–S32), or `0x7F` (toggle). |
| `0x0C` | `TRANSPORT_SET` | `req, mode` | `0` stop, `1` play from top, `2` continue, `4` toggle play/stop (`3` returns `ERR_UNSUP`). Works with internal and external clock. |
| `0x0D` | `RECORD_SET` | `req, mode` | `0` off, `1` live latched (starts playback with count-in if stopped), `2` arm step record (stopped only), `3` toggle. |
| `0x0E` | `PANIC` | `req` | Native `engine_panic()` (chokes voices & sends note-offs; does not erase patterns). |
| `0x0F` | `TEMPO_SET` | `req, bpm_lo, bpm_hi` | Set project tempo in tenths of BPM (`400..3000`). |
| `0x10` | `MUTE_SET` | `req, kind, trk, sub, val` | `kind`: `0` track note mute (`val`: 0/1/2=toggle), `1` Mix audio mute (`0` on, `1` mute, `2` wet, `3` toggle), `2` Mix solo (`sub=0` exclusive, `sub=1` additive multi-track toggle), `3` kit sound note mute (`sub` 0..10), `4` kit sound audio mute (`sub` 0..10). |
| `0x11` | `PATTERN_SELECT` | `req, trk, pat` | Pick/cue track pattern `0..7` or `0x7F` (`"-"` / `PAT_NONE`, no pattern in active scene; `trk=0x7F` = active instrument); jumps FM-1 to `P_STEPS` unless already on `P_ARRANGE` or a steps page. |
| `0x13` | `BYE` | `req` | Cleanly deactivate session on receiving port. |
| `0x14` | `DRUM_STEPS_GET` | `req, trk, sound, page` | Read 16-step active mask + pattern length for kit track `trk`, drum `sound` (`0..10`, or `0x7F` = all 11 sounds packed in one frame + enables live-change push), 16-step `page` (`0..15`). Returns `len=0` and zero masks when `trk` is set to `"-"` (`PAT_NONE`). |
| `0x15` | `DRUM_STEP_TOGGLE` | `req, trk, sound, step_lo, step_hi` | Toggle drum `sound` (`0..10`) on `step` (`0..255`) with native undo + dirty marking; replies with `ACK` + refreshed `DRUM_STEPS` (or `ERR_STATE` when `trk` is set to `"-"`). |
| `0x16` | `SCENE_CLEAR` | `req, scene` | Undoable native clear/delete of scene `0..31` (`act_clear_scene()`). |
| `0x17` | `PATTERN_CLEAR` | `req, trk, pat` | Undoable clear of all notes and lock/note lanes in `(trk, pat)`. |
| `0x18` | `UI_NAV` | `req, op` | Remote FM-1 page navigation & hold overlays (`0`=`B_SEL`, `1`=next view/list/held-step page, `2`=prev view/list, `3`=`B_HOME`, `4`=`B_GLO`, `5`=`B_ARP`, `6`=`B_EDIT`, `7`=`B_SEQ` without toggling freeplay, `8`=REC-settings hold ON, `9`=REC-settings hold OFF, `10`=move held step left, `11`=move held step right, `12`=next engine, `13`=prev engine). |
| `0x19` | `PATTERN_CLONE` | `req, trk, src, dst[, flags]` | Undoable clone of `src` pattern (`0..7`) into `dst` (`0..7`) on `trk` (`0..7` or `0x7F` = active instrument), copying steps, locks, motion lanes, and loop length. `flags`: bit 0 = switch/cue `dst` (default `1`, also exits `"-"`), bit 1 = allow overwrite if `dst` is non-empty (default `0`, else `ERR_STATE`). Returns `ERR_EMPTY` if `src` is empty. |
| `0x1A` | `TRACK_STEPS_GET` | `req, trk, page` | Read & subscribe to the 16-step window (`page` `0..15`, or `0x7F` = current `ui.bar`) for sequenced track `trk` (`0..9` = T1–T8, `COND`, `THROW`, or `0x7F` = active), syncing FM-1's `ui.bar` when on a steps page. Pass `page = 0x7E` to stop watching and clear any remote step holds. |
| `0x1B` | `STEP_PAD` | `req, trk, page, step, down` | Mirror FM-1's `KM_STEP` pad press (`down=1`) / release (`down=0`) on `step` (`0..15`) of `page` (`0..15` or `0x7F`) for sequenced track `0..9`: short tap toggles step (adding last-played keyboard notes `ui.rem` or deleting existing step), hold mirrors FM-1's Step Edit knobs (`VELOCITY/LENGTH/CHANCE`, Shift tap -> `NUDGE`) onto K5–K8 without toggling, and hold step A + tap later step B sets step A's length to B (`step_length_to`). Immediately emits refreshed `TRACK_STEPS`. |
| `0x1C` | `BRAIN_KEY` | `req, note, on` | Native Conductor (`AUX_BRAIN`) keyboard press (`on=1`) / release (`on=0`) for MIDI `note` (`1..127`): sets live chord/degree, auditions through Conductor's `hear` (`brain_link`) track, records into `COND` (live or step-record), stores `ui.rem` for step writing, auto-scrolls FM-1 octave, and lights held keys on FM-1's keyboard LEDs. Released cleanly on panic or disconnect. |

### Firmware → Controller Replies & Notifications (`0x40..0x7F`)

| Msg | Name | Payload |
| --- | --- | --- |
| `0x40` | `HELLO_REPLY` | `req, ver, fw_maj, fw_min, caps_lo, caps_hi, ntrk(8), nscene(32), kit_note0, proj_gen, proj_slot, rev` (`kit_note0` = active/primary kit's `kit_note0()`, default `36`) |
| `0x41` | `ACK` | `req, cmd, status, rev` (`status`: `0` OK, `1` RANGE, `2` UNSUP, `3` STATE, `4` EMPTY, `5` FORMAT) |
| `0x42` | `STATE_BOUNDARY` | `kind(0=BEGIN,1=END), req, proj_gen, proj_slot, rev` |
| `0x43` | `TRACK_SELECTED` | `rev, ui_trk(0..13), inst_trk(0..7), dsound(0..10), r2_page(0..40)` (stable wire page IDs: `0..3` Arrange/Song/Steps/Feel, `4..37` Engine..Lanes, `38` Euclid, `39` Record Settings hold, `40` Held Step Edit) |
| `0x44` | `TRACK_INFO` | `rev, trk, ch(0..15), midi_out, eng, kit_slot(0..3|0x7F), r7, g7, b7, pkind, pid_lo, pid_hi, name_str` |
| `0x45` | `PARAM_DESC` | `rev, trk, pid, pflags, lo_lo, lo_hi, hi_lo, hi_hi, val_lo, val_hi, name_str, txt_str` |
| `0x46` | `PARAM_STATE` | `rev, trk, pid, pflags, val_lo, val_hi, live_lo, live_hi, txt_str` (`live=0x3FFF` when no lock/modulation active) |
| `0x47` | `SCENE_MASK` | `rev, m0, m1, m2, m3, m4` (32-bit existence mask in 5 × 7-bit groups, LSB first) |
| `0x48` | `SCENE_STATE` | `rev, active(0..31), cued(0..31|0x7F), policy(0=bar,1=T1_end), page(0|1), theme_ix(0..2)` |
| `0x49` | `TRANSPORT_STATE` | `rev, play(0=stop,1=play,2=wait_clk), rec(0=off,1=step,2=countin/wait,3=live,4=latched), rmode(0..3), cin, clk, song_on, bpm_lo, bpm_hi` |
| `0x4A` | `MUTE_STATE` | `rev, note_lo, note_hi, solo_lo, solo_hi, mix0, mix1, mix2, km_lo, km_hi, kx_lo, kx_hi` |
| `0x4B` | `TRACK_METERS` | `seq7, p0..p7` (`0` = silent `<= -48 dB`, `1..127` = logarithmic `-48..+6 dB`, delta-only) |
| `0x4C` | `DRUM_HITS` | `trk, mask_lo, mask_hi` (11-bit drum sound trigger bitmask) |
| `0x4E` | `PATTERN_STATE` | `rev, pat[0..7], cued[0..7], used[0..9]` (`pat[t] = 0..7` or `0x7F` for `"-"` `PAT_NONE`; `cued[t] = 0..7` or `0x7F`; `used[0..9]` = 64-bit pattern-used mask packed 7 bits/byte) |
| `0x50` | `DRUM_STEPS` | `rev, trk, sound(0..10|0x7F), page(0..15), len_lo, len_hi, mask...` (3 bytes for single sound, or `11 × 3 = 33` bytes when `sound=0x7F`) |
| `0x51` | `PLAYHEAD` | `trk, step_lo, step_hi` (active track playhead when watching `TRACK_STEPS`, else kit playhead; `0x7F, 0x7F` when stopped or track is set to `"-"`) |
| `0x52` | `TRACK_STEPS` | `rev, trk, page(0..15), len_lo, len_hi, step_m[0..2], tail_m[0..2], held_m[0..2]` (16-bit active onset mask, sustained-length tail mask, and held-step mask, each packed as 3 × 7-bit bytes) |

### Logical Parameter IDs (`pid`, `0..15`, Aligned 1:1 with FM-1 4-Knob Pages)

Turning an encoder automatically switches the FM-1 screen to its matching 4-knob page and highlights that knob. Row 2 (`4..7`) dynamically mirrors whichever sound/FX/master/sequencer page is currently shown on the FM-1 screen (via `page_knobs()` / `knob_do()` — including `Steps`, `Feel`, `Euclid`, held-step `Step Edit`, and held-REC `Record Settings`), defaulting to `ENV > Amp env` (or `MIDI > Sub`) when FM-1 is on `FX > Sends`, `Arrange`, `Song`, or `Mix`.

| PID | Row / Page | Synth | Drum Kit (`EG_DRUMLINE`, selected sound) | MIDI (`EG_MIDI`) |
| --- | --- | --- | --- | --- |
| `0` | Row 1 (`FX > Sends`) | FX I (`TP_SEND1`) | Key FX I (`DP_SEND1`) | CC knob 1 (`TP_E1`) |
| `1` | Row 1 (`FX > Sends`) | FX II (`TP_SEND2`) | Key FX II (`DP_SEND2`) | CC knob 2 (`TP_E2`) |
| `2` | Row 1 (`FX > Sends`) | Pan (`TP_PAN`) | Kit pan (`TP_PAN`) | CC knob 3 (`TP_E3`) |
| `3` | Row 1 (`FX > Sends`) | Level (`TP_LEVEL`) | Kit level (`TP_LEVEL`) | CC knob 4 (`TP_E4`) |
| `4` | Row 2 (Screen / `ENV`) | Attack (`TP_A`) or live knob 1 | Key attack (`DP_ATTACK`) or live knob 1 | CC knob 5 (`TP_X1`) |
| `5` | Row 2 (Screen / `ENV`) | Decay (`TP_D`) or live knob 2 | Key hold (`DP_HOLD`) or live knob 2 | CC knob 6 (`TP_X2`) |
| `6` | Row 2 (Screen / `ENV`) | Sustain (`TP_S`) or live knob 3 | Key decay (`DP_DECAY`) or live knob 3 | CC knob 7 (`TP_X3`) |
| `7` | Row 2 (Screen / `ENV`) | Release (`TP_R`) or live knob 4 | Key delay (`DP_LAG`) or live knob 4 | CC knob 8 (`TP_X4`) |
| `8` | Shift Row 1 (`LFO`) | Shape (`TP_LTYPE`) | Shape (`TP_LTYPE`) | Shape (`TP_LTYPE`) |
| `9` | Shift Row 1 (`LFO`) | Speed (`TP_LSPEED`) | Speed (`TP_LSPEED`) | Speed (`TP_LSPEED`) |
| `10` | Shift Row 1 (`LFO`) | Depth (`TP_LAMT`) | Depth (`TP_LAMT`) | Depth (`TP_LAMT`) |
| `11` | Shift Row 1 (`LFO`) | Dest (`TP_LDEST`) | Dest (`TP_LDEST`) | Dest (`TP_LDEST`) |
| `12` | Shift Row 2 (`Filter`) | Cutoff (`TP_CUT`) | Kit lo cut (`TP_CUT`) | unavailable |
| `13` | Shift Row 2 (`Filter`) | Reso (`TP_RES`) | Kit comp (`TP_RES`) | unavailable |
| `14` | Shift Row 2 (`Filter`) | Env (`TP_FENV`) | Kit drive (`TP_FENV`) | unavailable |
| `15` | Shift Row 2 (`Filter`) | Keytrack (`TP_KTRK`) | Kit hi cut (`TP_KTRK`) | unavailable |

### Akai APC Key 25 MK2 Control Highlights

- **Sequencer (`STOP ALL CLIPS`):** Toggles the 16-step Track Sequencer on Rows 3–4 and jumps FM-1 to `Steps` without stopping playback (tap again for live meters; `Shift + Stop All` = Panic). Keys play normally without leaving Steps, load FM-1's note memory (`ui.rem`), and temporarily show held keys + Conductor-snapped sibling LEDs on FM-1 while held. Tap a dim-white pad to add/delete a step (bright track color), hold step A + tap later step B to set length (sustained tail lights dimmer track color), hold a step + `◀`/`▶` to slide it left/right (auto-paginating across 16-step boundaries), or hold a step to edit `VELOCITY / LENGTH / CHANCE` on K5–K8 (tap `Shift` while holding for `NUDGE`).
- **View Shortcuts, Presets & Engines:** `PAN` → Arp/Players, `SEND` → Global, `DEVICE` → Edit (also returns middle rows to live meters). `▲`/`▼` step presets or kits; hold `SHIFT + ▲`/`▼` to step the track's engine (same as `EDIT + ALGORITHM` on FM-1). Quick-tap `SHIFT` (released unused) to cycle FM-1 sub-pages; hold `SHIFT` for LFO & Filter knobs or other Shift combos.
- **Pagination (`◀` / `▶`):** Moves a held Sequencer step left/right (`step_move`), or paginates 16-step bars in Track/Drum Sequencers and Pages 1–2 in Scenes whenever >1 page exists (arrows blink in available directions).
- **Hold Record Settings (`REC` / `REC ARM`):** Hold either Record button to mirror FM-1's Record Settings (`CLICK`, `COUNT`, `QUANT`, `MODE`) onto K5–K8 and tweak without starting recording; quick-tap fires on release to arm or toggle recording as usual.
- **Aux Tracks (`COND | THROW | WEAVE | MOD`) & Native Conductor Keys:** A 4-button row below T8 in the Android dashboard stays bidirectionally synced with FM-1's aux tracks (tapping any button selects it on FM-1 and mirrors its knobs onto K5–K8; scrolling FM-1's `ALGORITHM` knob highlights the active aux button instead of sticking on T1/T8). While `COND` is selected, playing APC keys drives FM-1's Conductor natively (setting live chords/degrees, auditioning via `hear`, supporting Sustain and `COND` step sequencing on Rows 3–4, and lighting held keys on FM-1).

---

## Building

Clone with submodules (`base/` and `base/bsp/`):

```sh
git clone --recursive https://github.com/gabrii/fm1-loom-control.git
```

- **Firmware**: see [`BUILDING.md`](BUILDING.md) — e.g. `./build.sh --release 0.39-lc` (host tests: `./build.sh --host && python3 tests/host/controller_test.py`).
- **Android app**: open `clients/android/` in Android Studio or build directly from CLI: `cd clients/android && ANDROID_HOME="$HOME/Library/Android/sdk" ./gradlew testDebugUnitTest assembleDebug assembleRelease`.

## Licensing & Credits

Built on [LOOM-8](https://github.com/charlesvestal/fm1-loom) by Charles Vestal, [fm1-base](https://github.com/charlesvestal/fm1-base), and [felucca-bsp](https://github.com/hugelton/felucca-bsp) (from [Felucca](https://github.com/hugelton/Felucca) by Leo Kuroshita / Hügelton Instruments). See [`LICENSING.md`](LICENSING.md) for full upstream credits and per-file provenance; the firmware as a whole is **GPL-3.0-only** ([`COPYING`](COPYING)), with most files individually **MPL-2.0** ([`LICENSE`](LICENSE)).
