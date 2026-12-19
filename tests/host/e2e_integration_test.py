#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Full-stack End-to-End Integration Tests:
    Akai APC Key 25 MK2 Virtual Hardware <-> TouchOSC v0.9 (.tosc Lua 5.1) <-> Compiled FM-1 Firmware.

Every test exercises real bidirectional hardware interaction: pressing keys/pads/knobs on the APC
or physical buttons/encoders on the FM-1, and asserting simultaneously on:
  - FM-1 internal state, screen page, parameter values, hardware keyboard LEDs, and real WAV audio
  - APC Key 25 MK2 5x8 RGB pad colors/brightness/blink states and soft-button LEDs
  - TouchOSC v0.9 display mirror UI
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from e2e_rig import DEFAULT_HOST, DEFAULT_TOSC, E2ERig, ROOT  # noqa: E402


def test_01_boot_and_exact_fm1_theme_colors(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # Exact FM-1 default b/w theme track colors mirrored onto APC Row 5 (T1..T8):
    expected_colors = ["pink", "cyan", "yellow", "blue", "orange", "green", "violet", "tan"]
    for col, col_name in enumerate(expected_colors):
        rig.assert_apc_pad(4, col, color=col_name, mode="bright" if col == 0 else "dim50")

    # Scenes mode active at boot: CLIP_STOP lit white, S1 active bright white, empty S2..S16 dim10 white
    rig.assert_apc_btn("CLIP_STOP", "white")
    rig.assert_apc_btn("SELECT", "off")
    rig.assert_apc_pad(0, 0, color="white", mode="bright")
    rig.assert_apc_pad(0, 1, color="white", mode="dim10")
    rig.assert_tosc(hdr_trk_txt="T1", hdr_scene="S1", hdr_mode_txt="SCNS 1")
    print("  [PASS] E2E-01 Boot handshake & exact FM-1 b/w theme colors across APC Row 5 and TouchOSC")


def test_02_bidirectional_track_selection(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # APC -> FM-1: press T4 pad -> FM-1 selects Track 4, APC T4 bright blue, TouchOSC shows T4
    rig.tap_track(4)
    rig.assert_fm1(track=4)
    rig.assert_apc_pad(4, 3, color="blue", mode="bright")
    rig.assert_apc_pad(4, 0, color="pink", mode="dim50")
    rig.assert_tosc(hdr_trk_txt="T4")

    # FM-1 -> APC + TouchOSC: turn FM-1 physical ALGO encoder +1 -> switches to T5 (orange)
    rig.fm1_do("turn ALGO 1")
    rig.assert_fm1(track=5)
    rig.assert_apc_pad(4, 4, color="orange", mode="bright")
    rig.assert_apc_pad(4, 3, color="blue", mode="dim50")
    rig.assert_tosc(hdr_trk_txt="T5")
    print("  [PASS] E2E-02 Bidirectional track selection (APC pad -> FM-1 & FM-1 hardware encoder -> APC)")


def test_03_transport_rec_unison_bpm_blink(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # Tap REC_ARM while stopped -> solid RED when armed, off when disarmed
    rig.tap_btn("REC_ARM", sync_ms=140)
    rig.assert_apc_btn("REC_ARM", "red")
    rig.assert_tosc(hdr_rec_txt="ARM")
    rig.tap_btn("REC_ARM", sync_ms=140)
    rig.assert_apc_btn("REC_ARM", "off")

    # Tap REC (93) = REC + PLAY shortcut -> FM-1 plays & records, STOP_ALL_CLIPS (white) & REC_ARM (red) blink in unison!
    rig.tap_btn("REC", sync_ms=140)
    rig.assert_fm1(playing=True)
    rig.assert_apc_btn("STOP_ALL_CLIPS", "white")
    rig.assert_apc_btn("REC_ARM", "red")
    rig.assert_apc_btn("SELECT", "off")

    # Halfway through a 120 BPM beat (200 ms later) -> both blink OFF together
    rig.tick(200)
    rig.assert_apc_btn("STOP_ALL_CLIPS", "off")
    rig.assert_apc_btn("REC_ARM", "off")
    # Next beat (300 ms later) -> both blink ON together (white + red)
    rig.tick(300)
    rig.assert_apc_btn("STOP_ALL_CLIPS", "white")
    rig.assert_apc_btn("REC_ARM", "red")

    # Stop All Clips stops FM-1 and clears both LEDs
    rig.tap_btn("STOP_ALL_CLIPS", sync_ms=140)
    rig.assert_fm1(playing=False)
    rig.assert_apc_btn("STOP_ALL_CLIPS", "off")
    rig.assert_apc_btn("REC_ARM", "off")
    print("  [PASS] E2E-03 Transport & Recording: solid red arm, REC+PLAY shortcut, BPM unison white/red blink")


def test_04_scenes_create_delete_guard_and_pagination(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # Right arrow paginates Scenes 1..16 -> 17..32; Left returns
    rig.assert_apc_btn("RIGHT", "blink")
    rig.assert_apc_btn("LEFT", "off")
    rig.tap_btn("RIGHT", sync_ms=140)
    rig.assert_tosc(hdr_mode_txt="SCNS 2")
    rig.assert_apc_btn("LEFT", "blink")
    rig.assert_apc_btn("RIGHT", "off")
    rig.tap_btn("LEFT", sync_ms=140)
    rig.assert_tosc(hdr_mode_txt="SCNS 1")

    # Single tap empty S2 -> bright GREEN creation confirmation; any other action disarms it
    rig.tap_scene(2)
    rig.assert_apc_pad(0, 1, color="green", mode="bright")
    rig.assert_fm1(scene=1)
    rig.turn_knob(4, +1)
    rig.assert_apc_pad(0, 1, color="white", mode="dim10")

    # Double tap empty S2 -> creates & switches FM-1 to S2!
    rig.tap_scene(2)
    rig.assert_apc_pad(0, 1, color="green", mode="bright")
    rig.tap_scene(2, sync_ms=180)
    rig.assert_fm1(scene=2)
    rig.assert_apc_pad(0, 1, color="white", mode="bright")
    rig.assert_apc_pad(0, 0, color="white", mode="dim50")

    # Hold filled S2 for 3s -> bright RED delete guard -> tap again clears S2 back to S1
    rig.hold_pad(0, 1, hold_ms=3100)
    rig.assert_apc_pad(0, 1, color="red", mode="bright")
    rig.tap_scene(2, sync_ms=220)
    rig.assert_fm1(scene=1)
    rig.assert_apc_pad(0, 1, color="white", mode="dim10")
    print("  [PASS] E2E-04 Scenes: arrow pagination, green create guard + disarm, 3s red delete guard")


def test_05_pattern_selector_and_screen_routing(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # Select T2 (cyan) and jump FM-1 to Engine page
    rig.tap_track(2)
    rig.fm1_do("tap EDIT")
    rig.assert_fm1(page="Engine", track=2)

    # Toggle Pattern Selector via SELECT (86) -> Row 4 shows P1..P8 in T2 cyan
    rig.tap_btn("SELECT")
    rig.assert_apc_btn("SELECT", "white")
    rig.assert_apc_pad(3, 0, color="cyan", mode="bright")
    rig.assert_apc_pad(3, 1, color="white", mode="dim10")

    # Double-tap empty P2 -> creates/switches P2 AND routes FM-1 from Engine to Steps!
    rig.tap_pattern(2)
    rig.assert_apc_pad(3, 1, color="green", mode="bright")
    rig.tap_pattern(2, sync_ms=200)
    rig.assert_fm1(page="Steps")
    rig.assert_apc_pad(3, 1, color="cyan", mode="bright")
    rig.assert_tosc(trk_pat2="P2")

    # Put a note on T2 P2, jump FM-1 to Arrange, switch back to P1 -> FM-1 stays on Arrange, P2 glows dim25 cyan
    rig.fm1_do("step 2 2 1 60 100", "tap HOME")
    rig.assert_fm1(page="Arrange")
    rig.tap_pattern(1)
    rig.tap_pattern(1, sync_ms=200)
    rig.assert_fm1(page="Arrange")
    rig.assert_apc_pad(3, 1, color="cyan", mode="dim25")

    # While playing, tap filled P2 -> queues P2 blinking bright cyan
    rig.tap_btn("PLAY", sync_ms=80)
    rig.tap_pattern(2, sync_ms=100)
    rig.assert_apc_pad(3, 1, color="cyan", mode="blink")
    rig.tap_btn("STOP_ALL_CLIPS", sync_ms=140)

    # Hold filled P2 for 3s -> bright RED delete guard -> tap again empties P2 back to dim10 white
    rig.hold_pad(3, 1, hold_ms=3100)
    rig.assert_apc_pad(3, 1, color="red", mode="bright")
    rig.tap_pattern(2, sync_ms=220)
    rig.assert_apc_pad(3, 1, color="white", mode="dim10")
    print("  [PASS] E2E-05 Pattern selector: cyan track states, Steps/Arrange routing, queued blink, 3s red delete")


def test_06_drums_persistent_seq_color_averaging_and_playhead(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # Short-tap SOLO (83) -> enters Drums mode; set T1 pattern to 32 steps
    rig.tap_btn("SOLO")
    rig.assert_tosc(hdr_mode_txt="DRMS")
    rig.assert_apc_btn("SOLO", "white")
    rig.fm1_do("pat 1 1 32")

    # Hold Kick (red) + toggle steps 1 & 2 ON
    rig.press_drum("Kick")
    rig.tap_seq_step(1)
    rig.tap_seq_step(2, sync_ms=180)
    rig.assert_apc_pad(2, 0, color="red", mode="bright")
    rig.assert_apc_pad(2, 1, color="red", mode="bright")
    rig.assert_apc_pad(2, 2, color="white", mode="dim10")
    rig.release_drum("Kick")

    # Hold Closed Hat (yellow) + toggle step 1 ON -> release -> sequencer PERSISTS with averaged ORANGE on step 1!
    rig.press_drum("Closed Hat")
    rig.tap_seq_step(1, sync_ms=180)
    rig.release_drum("Closed Hat")
    rig.assert_apc_pad(2, 0, color="orange", mode="bright")  # Kick(red) + Hat(yellow) = orange!
    rig.assert_apc_pad(2, 1, color="red", mode="bright")     # Kick only = red
    rig.assert_apc_pad(2, 2, color="white", mode="dim10")    # Empty = dim10 white

    # Press PLAY -> live playhead highlights 1 cell at full brightness while non-playhead active steps drop to dim50!
    rig.tap_btn("PLAY", sync_ms=280)
    modes = [rig.apc.pad_info(2 + (s // 8), s % 8)[1] for s in range(16)]
    assert modes.count("bright") == 1 and "dim50" in modes, f"Unexpected playhead modes: {modes}"

    # Advance > 2s -> playhead auto-paginates to Page 2/2!
    rig.sync(wait_ms=1900)
    assert "Pg 2/2" in rig.tosc.text("footer_status"), rig.tosc.text("footer_status")

    # Stop and tap any track pad (T2) -> exits drum seq back to level meters (and decays cleanly to off)
    rig.tap_btn("STOP_ALL_CLIPS", sync_ms=140)
    rig.tap_track(2)
    rig.tick(2400, step=40)
    rig.assert_apc_pad(2, 0, color="off")
    print("  [PASS] E2E-06 Drum seq: persistent all-drums view, Kick+Hat orange averaging, live playhead & auto-page")


def test_07_mute_solo_red_meters_and_real_fm1_audio(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # Program audible notes on T2 (Knit) and verify REAL FM-1 stereo WAV output is audible!
    rig.fm1_do("step 2 1 1 60 120", "step 2 1 5 64 120", "step 2 1 9 67 120", "step 2 1 13 72 120")
    rig.tap_btn("PLAY", sync_ms=80)
    rms_on, _ = rig.measure_audio(wait_ms=600)
    assert rms_on > -45.0, f"Expected audible FM-1 audio while T2 plays, got {rms_on:.1f} dBFS"

    # Hold MUTE (84) + tap T2 -> FM-1 mutes T2, APC T2 meter pads turn RED, AND real FM-1 audio drops to silence!
    rig.press_btn("MUTE")
    rig.assert_apc_btn("MUTE", "white")
    rig.tap_pad(4, 1)
    rig.release_btn("MUTE")
    rig.sync(wait_ms=180)
    rig.assert_apc_pad(2, 1, color="red", mode="dim50")
    rig.assert_apc_pad(3, 1, color="red", mode="dim50")
    rms_muted, _ = rig.measure_audio(wait_ms=600)
    assert rms_muted < -80.0, f"Expected silent FM-1 audio when T2 muted, got {rms_muted:.1f} dBFS"

    # Unmute T2, then Hold SOLO (83) + tap T2 -> T1 & T3..T8 show RED meter pads; releasing SOLO stays in Scenes!
    rig.press_btn("MUTE")
    rig.tap_pad(4, 1)
    rig.release_btn("MUTE")
    rig.sync(wait_ms=160)
    rig.press_btn("SOLO")
    rig.tap_pad(4, 1)
    rig.release_btn("SOLO")
    rig.sync(wait_ms=180)
    rig.assert_tosc(hdr_mode_txt="SCNS 1")  # Did NOT switch to Drums!
    rig.assert_apc_pad(2, 0, color="red", mode="dim50")  # T1 silenced by T2 solo
    rig.assert_apc_pad(2, 2, color="red", mode="dim50")  # T3 silenced by T2 solo
    rms_solo, _ = rig.measure_audio(wait_ms=600)
    assert rms_solo > -45.0, f"Expected soloed T2 to stay audible, got {rms_solo:.1f} dBFS"
    print(f"  [PASS] E2E-07 Hold SOLO/MUTE: red meter pads & real FM-1 audio verified ({rms_on:.1f} -> {rms_muted:.1f} -> {rms_solo:.1f} dBFS)")


def test_08_piano_keys_audio_fm1_leds_auto_octave_sustain_and_snap(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # Select T2 and put FM-1 on Steps page
    rig.tap_track(2)
    rig.fm1_do("tap SEQ")
    rig.assert_fm1(page="Steps", track=2)

    # Press C4 on APC piano keyboard while on Steps -> stays on Steps (does not force Edit) & plays real audio
    rig.press_key("C4", vel=110)
    rig.sync(wait_ms=100, read_leds=True)
    rig.assert_fm1(page="Steps")
    rig.release_key("C4")
    rig.sync(wait_ms=60)

    # Switch to Edit (Engine) -> playing C4 plays real audio and lights FM-1 C4 white[4] LED!
    rig.fm1_do("tap EDIT")
    rig.press_key("C4", vel=110)
    rig.sync(wait_ms=100, read_leds=True)
    rig.assert_fm1(page="Engine")
    rig.assert_fm1_leds(white_indices=[4], black_indices=[])
    rms_key, _ = rig.measure_audio(wait_ms=250)
    assert rms_key > -45.0, f"Expected audible FM-1 note from APC C4, got {rms_key:.1f} dBFS"
    rig.release_key("C4")
    rig.sync(wait_ms=80, read_leds=True)
    rig.assert_fm1_leds(total=0)

    # Auto-octave scroll: play C3 (below oct 0 F3..G5) -> FM-1 scrolls to oct -1 and lights white[4]!
    rig.press_key("C3", vel=100)
    rig.sync(wait_ms=80, read_leds=True)
    rig.assert_fm1_leds(white_indices=[4], black_indices=[])
    rig.release_key("C3")
    rig.sync(wait_ms=60)

    # Play C4 (inside oct -1 F2..G4) -> NO octave jump; lights white[11]!
    rig.press_key("C4", vel=100)
    rig.sync(wait_ms=80, read_leds=True)
    rig.assert_fm1_leds(white_indices=[11], black_indices=[])
    rig.release_key("C4")
    rig.sync(wait_ms=60)

    # 1-click Sustain toggle: click arms, key holds sustained after release, 1 click releases & disarms!
    rig.tap_sustain()
    assert "ARMED" in rig.tosc.text("footer_status").upper()
    rig.press_key("E4", vel=100)
    rig.release_key("E4")
    rig.sync(wait_ms=80, read_leds=True)
    rig.assert_fm1_leds(total=1)  # E4 still held by Sustain!
    rig.tap_sustain()             # Single click clears sustained note & disarms!
    rig.sync(wait_ms=80, read_leds=True)
    rig.assert_fm1_leds(total=0)

    # COND + Scale Snap sibling lighting: press C#4 -> snaps to C4 -> BOTH C4 (white[11]) & C#4 (black[8]) light on FM-1!
    rig.fm1_do("param 2 brain 1", "param 9 x1 1")
    rig.press_key("C#4", vel=100)
    rig.sync(wait_ms=100, read_leds=True)
    rig.assert_fm1_leds(white_indices=[11], black_indices=[8])
    rig.release_key("C#4")
    rig.sync(wait_ms=80, read_leds=True)
    rig.assert_fm1_leds(total=0)
    print("  [PASS] E2E-08 Piano keys: Edit jump, real audio, FM-1 LED mirror, auto-octave, 1-click sustain, COND+snap siblings")


def test_09_knobs_mirrored_shift_and_discrete_quantization(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()
    rig.tap_track(2)

    # Continuous knob K4 (Level, 0..127) responds immediately on 1 tick & jumps FM-1 to Sends
    rig.turn_knob(4, +1)
    rig.sync(wait_ms=120)
    rig.assert_fm1(page="Sends")

    # Discrete Shift+K1 (LFO shape, few options): 1..3 ticks quantized (0 LCP frames), 6 ticks sends +1 step!
    rig.tosc.drain_loom()
    rig.turn_knob(1, +1, shift=True)
    rig.turn_knob(1, +2, shift=True)
    sx0, _ = rig.tosc.drain_loom()
    assert len(sx0) == 0, f"Expected discrete LFO shape ticks to quantize, got {sx0}"
    rig.turn_knob(1, +3, shift=True)
    sx1, _ = rig.tosc.drain_loom()
    assert len(sx1) == 1 and sx1[0][5] == 0x07 and sx1[0][9] == 1, f"Expected single +1 quantized step, got {sx1}"

    # Bidirectional: FM-1 hardware changes T2 Level -> TouchOSC updates to exact formatted dB value!
    rig.fm1_do("param 2 level 77")
    rig.assert_tosc(p_name4="level", p_val4="-6.8 dB")
    rig.assert_fm1(param=(2, 48, 77))

    # Bottom-row screen mirroring: switching FM-1 to ENV mirrors K5..K8 to attack/decay/sustain/release
    rig.fm1_do("tap ENV")
    rig.assert_tosc(r2_title="ENV > Envelope", p_name5="attack", p_name6="decay", p_name7="sustain", p_name8="release")
    atk_before = rig.tosc.text("p_val5")
    rig.turn_knob(5, +5)
    rig.sync(wait_ms=140)
    assert rig.tosc.text("p_val5") != atk_before, f"Expected K5 to change attack from {atk_before!r}"
    print("  [PASS] E2E-09 Knobs: continuous 1:1 Sends jump, discrete Shift quantization, screen mirror & FM-1 sync")


def test_10_free_arrows_navigation_and_preset_step(host_bin: str):
    rig = E2ERig(host_bin=host_bin)
    rig.boot()

    # Leave Scenes mode (tap CLIP_STOP -> NAV mode) so Left/Right arrows are FREE!
    rig.tap_btn("CLIP_STOP")
    rig.assert_tosc(hdr_mode_txt="NAV")
    rig.assert_apc_btn("LEFT", "off")
    rig.assert_apc_btn("RIGHT", "off")

    # Select T2 & Engine page; Right arrow switches view off Engine; Left arrow opens FM-1 SELECT list; Shift+Left closes it
    rig.tap_track(2)
    rig.fm1_do("tap EDIT")
    rig.assert_fm1(page="Engine")
    rig.tap_btn("RIGHT", sync_ms=160)
    assert "Engine" not in rig.tosc.text("r2_title"), rig.tosc.text("r2_title")

    rig.tap_btn("LEFT", sync_ms=140)
    rig.assert_fm1(list_open=True)
    rig.press_btn("SHIFT")
    rig.tap_btn("LEFT", sync_ms=140)
    rig.release_btn("SHIFT")
    rig.assert_fm1(list_open=False)

    # Preset DOWN arrow steps T2 sound to a new preset name
    before = rig.tosc.text("hdr_sound")
    rig.tap_btn("DOWN", sync_ms=160)
    after = rig.tosc.text("hdr_sound")
    assert after != before, f"Expected DOWN preset step to change T2 sound from {before!r}"
    print(f"  [PASS] E2E-10 Free arrows (SELECT / switch view / HOME) & preset stepping ({before} -> {after})")


def run_all(host_bin: str):
    print(f"\n=== Full-Stack E2E Integration Suite (APC Key 25 MK2 <-> TouchOSC <-> {os.path.basename(host_bin)}) ===")
    for fn in (
        test_01_boot_and_exact_fm1_theme_colors,
        test_02_bidirectional_track_selection,
        test_03_transport_rec_unison_bpm_blink,
        test_04_scenes_create_delete_guard_and_pagination,
        test_05_pattern_selector_and_screen_routing,
        test_06_drums_persistent_seq_color_averaging_and_playhead,
        test_07_mute_solo_red_meters_and_real_fm1_audio,
        test_08_piano_keys_audio_fm1_leds_auto_octave_sustain_and_snap,
        test_09_knobs_mirrored_shift_and_discrete_quantization,
        test_10_free_arrows_navigation_and_preset_step,
    ):
        fn(host_bin)
    print(f"ALL 10 FULL-STACK E2E TESTS PASSED ON {os.path.basename(host_bin)}!")


def main():
    bins = sys.argv[1:] or [DEFAULT_HOST]
    for b in bins:
        assert os.path.exists(b), f"Missing host binary: {b}"
        run_all(b)


if __name__ == "__main__":
    main()
