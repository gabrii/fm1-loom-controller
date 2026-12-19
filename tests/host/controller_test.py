#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""End-to-end host simulator tests for LOOM Control Protocol (LCP v1) covering T01-T11."""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HOST = ROOT / "app/build/host/loom_host"

HDR = bytes([0x7D, 0x4C, 0x50, 0x01])

# Commands
CMD_HELLO = 0x01
CMD_GET_STATE = 0x02
CMD_SELECT_TRACK = 0x03
CMD_PRESET_STEP = 0x04
CMD_PRESET_LOAD = 0x05
CMD_PARAM_DELTA = 0x07
CMD_PARAM_SET = 0x08
CMD_SCENE_SELECT = 0x09
CMD_SCENE_CREATE = 0x0A
CMD_SCENE_PAGE = 0x0B
CMD_TRANSPORT_SET = 0x0C
CMD_RECORD_SET = 0x0D
CMD_PANIC = 0x0E
CMD_TEMPO_SET = 0x0F
CMD_MUTE_SET = 0x10
CMD_PATTERN_SELECT = 0x11
CMD_BYE = 0x13
CMD_DRUM_STEPS_GET = 0x14
CMD_DRUM_STEP_TOGGLE = 0x15
CMD_UI_NAV = 0x18
CMD_PATTERN_CLONE = 0x19
CMD_TRACK_STEPS_GET = 0x1A
CMD_STEP_PAD = 0x1B
CMD_BRAIN_KEY = 0x1C

# Messages
MSG_HELLO_REPLY = 0x40
MSG_ACK = 0x41
MSG_BOUNDARY = 0x42
MSG_TRACK_SEL = 0x43
MSG_TRACK_INFO = 0x44
MSG_PARAM_DESC = 0x45
MSG_PARAM_STATE = 0x46
MSG_SCENE_MASK = 0x47
MSG_SCENE_STATE = 0x48
MSG_TRANSPORT = 0x49
MSG_MUTES = 0x4A
MSG_METERS = 0x4B
MSG_DRUM_HITS = 0x4C
MSG_PATTERNS = 0x4E
MSG_SONG = 0x4F
MSG_DRUM_STEPS = 0x50
MSG_PLAYHEAD = 0x51
MSG_TRACK_STEPS = 0x52


def s7(v: int) -> int:
    return v & 0x7F


def lcp_hex(cmd: int, req: int, *args: int) -> str:
    b = [0xF0, 0x7D, 0x4C, 0x50, 0x01, cmd, req, *args, 0xF7]
    return " ".join(f"{x:02X}" for x in b)


def parse_sysex_stream(raw: bytes) -> list[bytes]:
    frames = []
    i = 0
    while i < len(raw):
        if raw[i] == 0xF0:
            j = raw.find(b"\xF7", i + 1)
            assert j != -1, f"unterminated SysEx at offset {i}"
            frames.append(raw[i : j + 1])
            i = j + 1
        else:
            i += 1
    return frames


def decode_lcp(frame: bytes) -> dict | None:
    if len(frame) < 7 or frame[0] != 0xF0 or frame[-1] != 0xF7:
        return None
    if frame[1:5] != HDR:
        return {"raw": frame}
    msg = frame[5]
    d = frame[6:-1]
    out = {"msg": msg, "raw": d}
    if msg == MSG_HELLO_REPLY:
        out.update(req=d[0], ver=d[1], fw=(d[2], d[3]), caps=d[4] | (d[5] << 7),
                   ntrk=d[6], nscene=d[7], kit0=d[8], gen=d[9], slot=d[10], rev=d[11])
    elif msg == MSG_ACK:
        out.update(req=d[0], cmd=d[1], status=d[2], rev=d[3])
    elif msg == MSG_BOUNDARY:
        out.update(kind=d[0], req=d[1], gen=d[2], slot=d[3], rev=d[4])
    elif msg == MSG_TRACK_SEL:
        out.update(rev=d[0], ui_trk=d[1], inst_trk=d[2], dsound=d[3], page=d[4] if len(d) > 4 else None)
    elif msg == MSG_TRACK_INFO:
        nlen = d[12]
        out.update(rev=d[0], trk=d[1], ch=d[2], midi_out=d[3], eng=d[4], kslot=d[5],
                   rgb=(d[6], d[7], d[8]), pkind=d[9], pid=d[10] | (d[11] << 7),
                   name=d[13 : 13 + nlen].decode("ascii"))
    elif msg == MSG_PARAM_DESC:
        nlen = d[10]
        name = d[11 : 11 + nlen].decode("ascii")
        tpos = 11 + nlen
        tlen = d[tpos]
        txt = d[tpos + 1 : tpos + 1 + tlen].decode("ascii")
        out.update(rev=d[0], trk=d[1], pid=d[2], flags=d[3],
                   lo=d[4] | (d[5] << 7), hi=d[6] | (d[7] << 7), val=d[8] | (d[9] << 7),
                   name=name, txt=txt)
    elif msg == MSG_PARAM_STATE:
        tlen = d[8]
        txt = d[9 : 9 + tlen].decode("ascii")
        out.update(rev=d[0], trk=d[1], pid=d[2], flags=d[3],
                   val=d[4] | (d[5] << 7), live=d[6] | (d[7] << 7), txt=txt)
    elif msg == MSG_SCENE_MASK:
        mask = sum(d[1 + i] << (7 * i) for i in range(5))
        out.update(rev=d[0], mask=mask)
    elif msg == MSG_SCENE_STATE:
        out.update(rev=d[0], active=d[1], cued=d[2], policy=d[3], page=d[4])
    elif msg == MSG_TRANSPORT:
        out.update(rev=d[0], play=d[1], rec=d[2], rmode=d[3], cin=d[4],
                   clk=d[5], song_on=d[6], bpm_x10=d[7] | (d[8] << 7))
    elif msg == MSG_MUTES:
        note = d[1] | (d[2] << 7)
        solo = d[3] | (d[4] << 7)
        mix = [(d[5] >> 0) & 3, (d[5] >> 2) & 3, (d[5] >> 4) & 3,
               (d[6] >> 0) & 3, (d[6] >> 2) & 3, (d[6] >> 4) & 3,
               (d[7] >> 0) & 3, (d[7] >> 2) & 3]
        km = d[8] | (d[9] << 7)
        kx = d[10] | (d[11] << 7)
        out.update(rev=d[0], note=note, solo=solo, mix=mix, km=km, kx=kx)
    elif msg == MSG_METERS:
        out.update(seq=d[0], peaks=list(d[1:9]))
    elif msg == MSG_DRUM_HITS:
        out.update(trk=d[0], mask=d[1] | (d[2] << 7))
    elif msg == MSG_PATTERNS:
        u = 0
        if len(d) >= 27:
            for i in range(10):
                u |= d[17 + i] << (7 * i)
        out.update(rev=d[0], pats=list(d[1:9]), cued=list(d[9:17]), used=u)
    elif msg == MSG_SONG:
        out.update(rev=d[0], len=d[1], loop=d[2], song_on=d[3], pos=d[4], rep=d[5], scene=d[6])
    elif msg == MSG_DRUM_STEPS:
        n_m = (len(d) - 6) // 3
        masks = [d[6 + 3 * i] | (d[7 + 3 * i] << 7) | ((d[8 + 3 * i] & 3) << 14) for i in range(n_m)]
        out.update(rev=d[0], trk=d[1], sound=d[2], pg=d[3], len=d[4] | (d[5] << 7), masks=masks)
    elif msg == MSG_PLAYHEAD:
        out.update(trk=d[0], step_lo=d[1], step_hi=d[2])
    elif msg == MSG_TRACK_STEPS:
        u16 = lambda o: d[o] | (d[o + 1] << 7) | ((d[o + 2] & 3) << 14)
        out.update(rev=d[0], trk=d[1], pg=d[2], len=d[3] | (d[4] << 7),
                   steps=u16(5), tails=u16(8), held=u16(11))
    return out


def run_scenario(script_lines: list[str]) -> tuple[str, list[dict]]:
    with tempfile.TemporaryDirectory(prefix="loom_ctl_") as td:
        td_path = Path(td)
        syx_path = td_path / "out.syx"
        xy_path = td_path / "test.xy"
        lines = [f"sysex_log {syx_path}", *script_lines]
        xy_path.write_text("\n".join(lines) + "\n")
        r = subprocess.run([str(HOST), str(xy_path), str(td_path)], capture_output=True, text=True)
        if r.returncode != 0:
            raise AssertionError(f"loom_host failed (rc={r.returncode}):\n{r.stdout}\n{r.stderr}")
        raw = syx_path.read_bytes() if syx_path.exists() else b""
        msgs = [decode_lcp(f) for f in parse_sysex_stream(raw)]
        return r.stdout, [m for m in msgs if m is not None]


def test_silent_before_hello():
    _, msgs = run_scenario([
        "wait 100",
        "midi 91 3C 64",
        "wait 100",
        "midi 81 3C 00",
        "turn ALGO 1",
        "wait 100",
    ])
    assert len(msgs) == 0, f"expected zero unsolicited SysEx before HELLO, got {len(msgs)}"
    print("  ok   silent before HELLO (zero unsolicited traffic)")


def test_t01_handshake_and_reconnect():
    # HELLO with all caps + AUTO_SNAP (0x3F = state|meters|drum_hits|auto_snap|patsong|shift)
    _, msgs = run_scenario([
        "wait 40",
        f"sysex {lcp_hex(CMD_HELLO, 1, 0x3F, 0x00, 50)}",
        "wait 250",
        "expect dirty 0",
        "usb unplug",
        "wait 60",
        "usb plug",
        "wait 40",
        f"sysex {lcp_hex(CMD_HELLO, 2, 0x3F, 0x00, 50)}",
        "wait 250",
    ])
    hellos = [m for m in msgs if m.get("msg") == MSG_HELLO_REPLY]
    assert len(hellos) == 2, f"expected 2 HELLO_REPLYs (boot + reconnect), got {len(hellos)}"
    h = hellos[0]
    assert h["ver"] == 1 and h["fw"] == (0, 39) and h["ntrk"] == 8 and h["nscene"] == 32 and h["kit0"] == 36
    bounds = [m for m in msgs if m.get("msg") == MSG_BOUNDARY]
    assert [(b["kind"], b["req"]) for b in bounds] == [(0, 1), (1, 1), (0, 2), (1, 2)]
    trks = [m for m in msgs if m.get("msg") == MSG_TRACK_INFO][:8]
    assert len(trks) == 8 and [t["trk"] for t in trks] == list(range(8))
    assert trks[0]["eng"] == 8  # T1 is EG_DRUMLINE
    assert trks[0]["rgb"] != (0, 0, 0)  # real theme RGB color reported
    pdescs = [m for m in msgs if m.get("msg") == MSG_PARAM_DESC][:16]
    assert len(pdescs) == 16 and [p["pid"] for p in pdescs] == list(range(16))
    # T1 boots on P_STEPS: slots 0..3 are Sends (fx I, fx II, pan, level); 4..7 mirror P_STEPS; 12..15 are kit filter
    assert pdescs[0]["name"] == "fx I" and pdescs[3]["name"] == "level"
    assert [pdescs[i]["name"] for i in range(4, 8)] == ["PATTERN", "PAT LEN", "SCALE", "PLAY DIR"]
    assert pdescs[12]["flags"] & 0x01 and pdescs[15]["flags"] & 0x01
    smasks = [m for m in msgs if m.get("msg") == MSG_SCENE_MASK]
    assert smasks[0]["mask"] & 1 == 1
    sstates = [m for m in msgs if m.get("msg") == MSG_SCENE_STATE]
    assert sstates[0]["active"] == 0 and sstates[0]["cued"] == 0x7F and sstates[0]["raw"][5] == 2  # default b/w theme
    print("  ok   T01 startup handshake, full snapshot, untouched project, reconnect")


def test_t02_t03_t04_tracks_presets_params():
    _, msgs = run_scenario([
        "wait 40",
        f"sysex {lcp_hex(CMD_HELLO, 1, 0x3F, 0x00, 67)}",
        "wait 250",
        # T02: Select T2 (index 1) from controller and jump to Arrange so Row 2 defaults to ENV (ADSR)
        f"sysex {lcp_hex(CMD_SELECT_TRACK, 10, 1)}",
        "wait 120",
        "tap HOME",
        "wait 120",
        "expect trk 2",
        # T03: Step preset forward on T2 (synth) and T1 (kit)
        f"sysex {lcp_hex(CMD_PRESET_STEP, 11, 1, s7(1))}",
        "wait 120",
        f"sysex {lcp_hex(CMD_PRESET_STEP, 12, 0, s7(1))}",
        "wait 120",
        # T04: Set Level (pid 3 = TP_LEVEL) to 80, Sustain (pid 6 = TP_S) to 55 then +5, kit key fx I (pid 0) SET + DELTA
        f"sysex {lcp_hex(CMD_PARAM_SET, 13, 1, 3, 80, 0)}",
        "wait 40",
        "expect par2.48 80",
        f"sysex {lcp_hex(CMD_PARAM_SET, 14, 1, 6, 55, 0)}",
        "wait 40",
        "expect par2.11 55",
        f"sysex {lcp_hex(CMD_PARAM_DELTA, 15, 1, 6, s7(5))}",
        "wait 40",
        "expect par2.11 60",
        f"sysex {lcp_hex(CMD_PARAM_SET, 16, 0, 0, 50, 0)}",   # kit key FX1 send SET -> OK (0)
        f"sysex {lcp_hex(CMD_PARAM_DELTA, 17, 0, 0, s7(4))}",  # kit key FX1 send DELTA -> OK (0)
        "wait 40",
        # FM-1 hardware edits T2 level to 95, then a fresh edit to 110 + undo back to 95, then selects T5 on hardware
        "param 2 level 95",
        "wait 1200",
        f"sysex {lcp_hex(CMD_PARAM_SET, 19, 1, 3, 110, 0)}",
        "wait 80",
        "expect par2.48 110",
        "undo",
        "wait 80",
        "expect par2.48 95",
        "turn ALGO 3",  # T2 -> T5
        "wait 150",
        "expect trk 5",
        # Aux track selection (AUX_FX1 = 10) keeps inst_trk = 4 (T5)
        f"sysex {lcp_hex(CMD_SELECT_TRACK, 18, 10)}",
        "wait 80",
    ])
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    assert acks[10]["status"] == 0
    assert acks[11]["status"] == 0 and acks[12]["status"] == 0
    assert acks[13]["status"] == 0 and acks[14]["status"] == 0 and acks[15]["status"] == 0
    assert acks[16]["status"] == 0 and acks[17]["status"] == 0
    # Verify T2 descriptors include sustain (pid 6) once on Arrange
    t2_descs = [m for m in msgs if m.get("msg") == MSG_PARAM_DESC and m["trk"] == 1 and m["pid"] == 6]
    assert any(m["name"] == "sustain" for m in t2_descs), f"expected sustain in {t2_descs}"
    # Verify PARAM_STATE confirmations reported 80, 95, 110, and undo back to 95
    p3_vals = [m["val"] for m in msgs if m.get("msg") == MSG_PARAM_STATE and m["trk"] == 1 and m["pid"] == 3]
    assert 80 in p3_vals and 95 in p3_vals and 110 in p3_vals and p3_vals[-1] == 95, f"p3_vals={p3_vals}"
    p6_vals = [m["val"] for m in msgs if m.get("msg") == MSG_PARAM_STATE and m["trk"] == 1 and m["pid"] == 6]
    assert 55 in p6_vals and 60 in p6_vals
    # Verify kit preset step updated T1 name away from "Loom"
    t1_names = [m["name"] for m in msgs if m.get("msg") == MSG_TRACK_INFO and m["trk"] == 0]
    assert len(set(t1_names)) >= 2, f"expected T1 kit name to change on PRESET_STEP: {t1_names}"
    # Verify FM-1 hardware track change + aux selection
    sels = [(m["ui_trk"], m["inst_trk"]) for m in msgs if m.get("msg") == MSG_TRACK_SEL]
    assert (1, 1) in sels and (4, 4) in sels and (10, 4) in sels, f"sels={sels}"
    print("  ok   T02/T03/T04 bidirectional track select, aux, synth/kit preset step, ADSR/kit params & undo")


def test_t05_t08_t09_scenes_transport_mutes():
    _, msgs = run_scenario([
        "wait 40",
        f"sysex {lcp_hex(CMD_HELLO, 1, 0x3F, 0x00, 67)}",
        "wait 250",
        # T05: Empty scene safeguard (scene 3 unused -> ERR_EMPTY = 4)
        f"sysex {lcp_hex(CMD_SCENE_SELECT, 20, 3, 0)}",
        "wait 40",
        "expect scene 1",
        # Explicit create scene 3 (S4)
        f"sysex {lcp_hex(CMD_SCENE_CREATE, 21, 3, 1)}",
        "wait 80",
        "expect scene 4",
        # Scene page toggle
        f"sysex {lcp_hex(CMD_SCENE_PAGE, 22, 0x7F)}",
        "wait 40",
        # T08: Tempo set & Play with internal clock (default clock is receive, still plays internally when no ext clock)
        f"sysex {lcp_hex(CMD_TEMPO_SET, 23, 1350 & 0x7F, 1350 >> 7)}",
        "wait 40",
        "expect tempo 135",
        f"sysex {lcp_hex(CMD_TRANSPORT_SET, 24, 1)}",  # PLAY
        "wait 80",
        "expect playing 1",
        # Cue scene 0 while playing -> must report active=3, cued=0 first, then land at next bar!
        f"sysex {lcp_hex(CMD_SCENE_SELECT, 25, 0, 0)}",
        "wait 80",
        "expect scene 4",
        "wait 2200",  # > 1 bar at 135 BPM (~1.78 s)
        "expect scene 1",
        # Record latched while playing, then Stop clears latch
        f"sysex {lcp_hex(CMD_RECORD_SET, 26, 1)}",
        "wait 80",
        f"sysex {lcp_hex(CMD_TRANSPORT_SET, 27, 0)}",  # STOP
        "wait 80",
        "expect playing 0",
        # Step record arm while stopped
        f"sysex {lcp_hex(CMD_RECORD_SET, 28, 2)}",
        "wait 60",
        f"sysex {lcp_hex(CMD_RECORD_SET, 29, 0)}",
        "wait 60",
        # T09: Note mute T2, Mix audio mute T3, Solo T4, Kit sound note mute T1 snd 1, Kit sound audio mute T1 snd 2
        f"sysex {lcp_hex(CMD_MUTE_SET, 30, 0, 1, 0, 1)}",  # note mute T2
        "wait 40",
        "expect mute 2",
        f"sysex {lcp_hex(CMD_MUTE_SET, 31, 1, 2, 0, 2)}",  # mix wet-only T3
        "wait 40",
        f"sysex {lcp_hex(CMD_MUTE_SET, 32, 2, 3, 0, 1)}",  # solo T4
        "wait 40",
        f"sysex {lcp_hex(CMD_MUTE_SET, 33, 3, 0, 1, 1)}",  # kit note mute T1 snd 1
        "wait 40",
        f"sysex {lcp_hex(CMD_MUTE_SET, 34, 4, 0, 2, 1)}",  # kit audio mute T1 snd 2
        "wait 40",
        # Project reset bumps proj_gen and streams fresh snapshot
        "projnew",
        "wait 250",
    ])
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    assert acks[20]["status"] == 4  # LCP_ERR_EMPTY safeguard
    assert all(acks[k]["status"] == 0 for k in (21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34))
    masks = [m["mask"] for m in msgs if m.get("msg") == MSG_SCENE_MASK]
    assert (masks[0] & (1 << 3)) == 0 and any(m & (1 << 3) for m in masks)
    sstates = [(m["active"], m["cued"], m["page"]) for m in msgs if m.get("msg") == MSG_SCENE_STATE]
    assert any(a == 3 and c == 0 for a, c, _ in sstates), f"missing cued state before landing: {sstates}"
    assert any(a == 0 and c == 0x7F for a, c, _ in sstates[-3:]), f"missing landed state: {sstates}"
    assert any(pg == 1 for _, _, pg in sstates)
    trans = [(m["play"], m["rec"], m["bpm_x10"]) for m in msgs if m.get("msg") == MSG_TRANSPORT]
    assert any(p == 1 and r == 4 and b == 1350 for p, r, b in trans), f"missing live latched rec: {trans}"
    assert any(p == 0 and r == 1 for p, r, _ in trans), f"missing armed step rec: {trans}"
    assert trans[-1][0] == 0 and trans[-1][1] == 0
    mutes = [m for m in msgs if m.get("msg") == MSG_MUTES]
    assert any(m["note"] == 2 and m["mix"][2] == 2 and m["solo"] == (1 << 3) and m["km"] == (1 << 1) and m["kx"] == (1 << 2) for m in mutes)
    # Project new triggered fresh STATE_BOUNDARY with incremented proj_gen
    gens = [m["gen"] for m in msgs if m.get("msg") == MSG_BOUNDARY and m["kind"] == 0]
    assert len(gens) >= 2 and gens[-1] != gens[0], f"projnew did not bump proj_gen: {gens}"
    print("  ok   T05/T08/T09 scenes/cue/safeguard, transport/record/tempo, mutes/solo, projnew snapshot")


def test_t06_t07_t10_meters_drums_robustness():
    _, msgs = run_scenario([
        "wait 40",
        f"sysex {lcp_hex(CMD_HELLO, 1, 0x3F, 0x00, 40)}",
        "wait 250",
        # Select T2 so T1 kit is NOT selected
        f"sysex {lcp_hex(CMD_SELECT_TRACK, 2, 1)}",
        "wait 120",
        # T06: Play loud note on T2 -> meters must spike on T2 (> 0) and later decay to 0
        "midi 91 3C 7F",
        "wait 200",
        "midi 81 3C 00",
        f"sysex {lcp_hex(CMD_PANIC, 3)}",
        "wait 2200",  # decay well past -48 dB at 24 dB/s
        # T07: Trigger T1 drum kit pads 0 (note 36=0x24) and 2 (note 38=0x26) while T2 is selected
        "midi 90 24 7F",
        "midi 90 26 7F",
        "wait 80",
        "midi 80 24 00",
        "midi 80 26 00",
        # T10: Unsupported protocol version -> ERR_UNSUP; echoed state msg -> ignored; samples.c PING still works!
        "sysex F0 7D 4C 50 02 01 09 F7",
        "sysex F0 7D 4C 50 01 48 00 00 7F 00 00 F7",
        "sysex F0 7D 4C 43 01 01 01 7F 00 50 F7",
        "sysex F0 7D 46 4C 19 F7",
        "wait 40",
        # BYE shuts off telemetry
        f"sysex {lcp_hex(CMD_BYE, 4)}",
        "wait 40",
    ])
    meters = [m["peaks"] for m in msgs if m.get("msg") == MSG_METERS]
    assert any(p[1] > 20 for p in meters), f"expected T2 meter activity, got {meters[:10]}"
    assert any(all(x == 0 for x in p) for p in meters), f"expected meters to decay cleanly to zero"
    hits = [m for m in msgs if m.get("msg") == MSG_DRUM_HITS]
    assert any(h["trk"] == 0 and (h["mask"] & 0x05) == 0x05 for h in hits), f"expected T1 drum hits (0 and 2): {hits}"
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    assert acks[9]["status"] == 2  # wrong protocol version -> LCP_ERR_UNSUP
    assert acks[3]["status"] == 0 and acks[4]["status"] == 0
    # Verify samples.c PING reply F0 7D 46 4C 19 00 F7 still works
    assert any(m.get("raw") == bytes([0xF0, 0x7D, 0x46, 0x4C, 0x19, 0x00, 0xF7]) for m in msgs)
    print("  ok   T06/T07/T10 real audio meters & decay, remote T1 drum hits, error handling & samples SysEx")


def test_ble_cin_path_and_edge_cases():
    # End-to-end BLE CIN 4..7 packet reassembly via engine.c -> ccq -> midicc.c -> controller.c,
    # plus BLE disconnect cleanup, EG_ACID / EG_MIDI descriptors, ENV_HI > 127 clamping, cue cancel,
    # muted-track ghost note silence on meters, and live recording automation!
    def ble(cmd: int, req: int, *args: int) -> str:
        return "blesx " + lcp_hex(cmd, req, *args).replace(" ", "")

    _, msgs = run_scenario([
        "wait 1100",       # let simulated BLE radio become BLE_READY
        "ble connect",
        "wait 40",
        ble(CMD_HELLO, 1, 0x3F, 0x00, 40),
        "wait 250",
        "tap HOME",        # Arrange: Row 2 defaults to MIDI Sub / Synth ENV (ADSR)
        "wait 40",
        # Switch T4 (trk 3) to EG_MIDI (9) and select it -> pids 0..7 are "cc NN", Shift (pid 12) & PRESET_STEP -> ERR_UNSUP (2)
        "param 4 0 9",
        ble(CMD_SELECT_TRACK, 4, 3),
        "wait 160",
        ble(CMD_PARAM_SET, 3, 3, 12, 40, 0),  # Shift filter on EG_MIDI -> ERR_UNSUP (2)
        ble(CMD_PRESET_STEP, 5, 3, s7(1)),
        "wait 40",
        # Select T2 (trk 1, knit synth): test ENV_HI (> 127) on Attack (pid 4 = TP_A) + clamping
        ble(CMD_SELECT_TRACK, 6, 1),
        "wait 160",
        ble(CMD_PARAM_SET, 7, 1, 4, 140 & 0x7F, 140 >> 7),
        "wait 40",
        "expect par2.9 140",
        ble(CMD_PARAM_DELTA, 8, 1, 4, s7(50)),  # clamps at ENV_HI (146)
        "wait 40",
        # Cue scene 1 while playing, then cancel cue by selecting current scene 0
        ble(CMD_SCENE_CREATE, 9, 1, 0),
        "wait 40",
        ble(CMD_SCENE_SELECT, 10, 0, 0),
        "wait 40",
        ble(CMD_TRANSPORT_SET, 11, 1),  # PLAY
        "wait 80",
        ble(CMD_SCENE_SELECT, 12, 1, 0),  # cue S2
        "wait 60",
        ble(CMD_SCENE_SELECT, 13, 0, 0),  # cancel cue back to S1
        "wait 60",
        # Live record knob automation via PARAM_DELTA
        ble(CMD_RECORD_SET, 14, 1),
        "wait 40",
        ble(CMD_PARAM_DELTA, 15, 1, 0, s7(-10)),
        "wait 120",
        ble(CMD_TRANSPORT_SET, 16, 0),  # STOP
        "wait 80",
        # Muted track ghost note check: write loud note on T2 step 1, note-mute T2, play -> T2 meter stays 0
        "step 2 1 1 60 127",
        ble(CMD_MUTE_SET, 17, 0, 1, 0, 1),
        "wait 40",
        ble(CMD_TRANSPORT_SET, 18, 1),
        "wait 300",
        ble(CMD_TRANSPORT_SET, 19, 0),
        "wait 60",
        # BLE disconnect cleans up session cleanly (no errors/crashes)
        "ble disconnect",
        "wait 80",
    ])
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    hellos = [m for m in msgs if m.get("msg") == MSG_HELLO_REPLY]
    assert len(hellos) == 1 and hellos[0]["req"] == 1
    assert acks[3]["status"] == 2   # EG_ACID glide unavailable -> ERR_UNSUP
    assert acks[5]["status"] == 2   # EG_MIDI PRESET_STEP -> ERR_UNSUP
    assert acks[7]["status"] == 0 and acks[8]["status"] == 0
    # Verify EG_MIDI knob 0 descriptor is labeled "cc ..."
    midi_d0 = [m for m in msgs if m.get("msg") == MSG_PARAM_DESC and m["trk"] == 3 and m["pid"] == 0]
    assert midi_d0 and midi_d0[0]["name"].startswith("cc "), f"EG_MIDI pid 0 desc: {midi_d0}"
    # Verify Attack (pid 4) reached 140 then clamped > 140 (ENV_HI = 146)
    a_vals = [m["val"] for m in msgs if m.get("msg") == MSG_PARAM_STATE and m["trk"] == 1 and m["pid"] == 4]
    assert 140 in a_vals and a_vals[-1] > 140, f"expected ENV_HI > 140 clamping, got {a_vals}"
    # Verify cue set (active=0, cued=1) then cancelled (active=0, cued=0x7F)
    sstates = [(m["active"], m["cued"]) for m in msgs if m.get("msg") == MSG_SCENE_STATE]
    assert (0, 1) in sstates, f"missing cued S2: {sstates}"
    idx_cue = sstates.index((0, 1))
    assert (0, 0x7F) in sstates[idx_cue + 1 :], f"cue cancel did not clear cued: {sstates[idx_cue:]}"
    # Verify muted T2 never produced fake meter activity (T2 was never played unmuted in this scenario)
    meters = [m["peaks"] for m in msgs if m.get("msg") == MSG_METERS]
    assert all(p[1] == 0 for p in meters), f"muted T2 had non-zero ghost meter: {meters}"
    print("  ok   BLE CIN 4..7 path, disconnect, EG_ACID/EG_MIDI descriptors, ENV_HI clamp, cue cancel, muted-meter silence")


def test_usb_unplug_stall_and_ble_failover():
    """Verify USB unplug cleanup, 600ms deaf-host stall drop, BLE failover without starvation, and deferred HELLO_REPLY."""
    sx = lambda cmd, req, *a: f"sysex {lcp_hex(cmd, req, *a)}"
    ble = lambda cmd, req, *a: "blesx " + lcp_hex(cmd, req, *a).replace(" ", "")

    # 1. USB HELLO -> abrupt usb unplug -> usb plug -> silent (TO_USB was dropped on unplug), then fresh HELLO works
    _, msgs1 = run_scenario([
        "wait 100",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        "usb unplug",
        "wait 60",
        "usb plug",
        "wait 60",
        "tap PLAY",   # would emit TRANSPORT_STATE if TO_USB were still attached
        "wait 100",
        "tap PLAY",
        "wait 60",
        sx(CMD_HELLO, 2, 0x3F, 0x00, 50),
        "wait 200",
    ])
    h1 = [i for i, m in enumerate(msgs1) if m.get("msg") == MSG_HELLO_REPLY and m["req"] == 1]
    h2 = [i for i, m in enumerate(msgs1) if m.get("msg") == MSG_HELLO_REPLY and m["req"] == 2]
    assert h1 and h2 and h1[0] < h2[0], f"missing unplug/replug HELLO_REPLY: {h1} {h2}"
    assert any(m.get("msg") == MSG_HELLO_REPLY and m["fw"] == (0, 39) for m in msgs1)
    # Between end of snapshot 1 and HELLO 2, tap PLAY must NOT have produced any TRANSPORT_STATE (TO_USB dropped!)
    e1 = [i for i, m in enumerate(msgs1) if m.get("msg") == MSG_BOUNDARY and m["kind"] == 1 and m["req"] == 1][0]
    between = [m for m in msgs1[e1 + 1 : h2[0]] if m.get("msg") == MSG_TRANSPORT]
    assert not between, f"TO_USB was not dropped on usb unplug: {between}"

    # 2. USB deaf-host stall (cable stays plugged, host stops reading) -> wait >600ms -> TO_USB auto-dropped ->
    #    BLE HELLO + SELECT_TRACK succeed without starvation while USB remains stalled!
    _, msgs2 = run_scenario([
        "wait 1100",
        sx(CMD_HELLO, 5, 0x3F, 0x00, 50),
        "wait 200",
        "usb stall",
        sx(CMD_TEMPO_SET, 6, 1250 & 0x7F, 1250 >> 7),  # queues 1 small frame into sx_out_q while stalled
        "wait 700",                                    # > 600ms CTL_USB_STALL_MS -> TO_USB auto-dropped
        "ble connect",
        "wait 20",
        ble(CMD_HELLO, 7, 0x01, 0x00, 50),
        "wait 80",
        ble(CMD_SELECT_TRACK, 8, 5),
        "wait 80",
        "ble disconnect",
        "usb read",
        "wait 40",
    ])
    assert any(m.get("msg") == MSG_HELLO_REPLY and m["req"] == 7 for m in msgs2), "BLE HELLO starved after USB stall"
    assert any(m.get("msg") == MSG_TRACK_SEL and m["inst_trk"] == 5 for m in msgs2), "BLE delta starved after USB stall"

    # 3. Fill sx_out_q completely while stalled -> fresh USB HELLO(req=10) defers HELLO_REPLY ->
    #    usb read drains sx_out_q -> HELLO_REPLY(req=10) arrives cleanly BEFORE STATE_BOUNDARY(BEGIN, req=10)
    _, msgs3 = run_scenario([
        "wait 100",
        sx(CMD_HELLO, 9, 0x3F, 0x00, 50),
        "wait 200",
        "usb stall",
        sx(CMD_GET_STATE, 11, 0x7F),
        "wait 100",
        sx(CMD_HELLO, 10, 0x3F, 0x00, 50),
        "wait 40",
        "usb read",
        "wait 300",
    ])
    h10 = [i for i, m in enumerate(msgs3) if m.get("msg") == MSG_HELLO_REPLY and m["req"] == 10]
    b10 = [i for i, m in enumerate(msgs3) if m.get("msg") == MSG_BOUNDARY and m["kind"] == 0 and m["req"] == 10]
    e10 = [i for i, m in enumerate(msgs3) if m.get("msg") == MSG_BOUNDARY and m["kind"] == 1 and m["req"] == 10]
    assert h10 and b10 and e10 and h10[0] < b10[0] < e10[0], (
        f"deferred HELLO_REPLY ordering failed: h10={h10} b10={b10} e10={e10}"
    )
    print("  ok   USB unplug cleanup, 600ms deaf-host stall drop + BLE failover, deferred HELLO_REPLY")


def test_pattern_clone():
    """Verify LCP_CMD_PATTERN_CLONE (0x19): clone steps+locks+length, switch/cue flags, overwrite guard, errors."""
    sx = lambda cmd, req, *a: f"sysex {lcp_hex(cmd, req, *a)}"
    _, msgs = run_scenario([
        "wait 100",
        "step 2 1 1 60 110",
        "step 2 1 5 64 100",
        "lock 2 1 1 cut 42",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        # 1. Clone T2 P1 (idx 0) -> P3 (idx 2) with flags=1 (switch to P3)
        sx(CMD_PATTERN_CLONE, 2, 1, 0, 2, 1),
        "wait 80",
        # 2. Refuses overwrite of non-empty P3 with flags=1 -> ERR_STATE (3)
        sx(CMD_PATTERN_CLONE, 3, 1, 0, 2, 1),
        "wait 40",
        # 3. Clone from empty P5 (idx 4) -> P6 (idx 5) -> ERR_EMPTY (4)
        sx(CMD_PATTERN_CLONE, 4, 1, 4, 5, 1),
        "wait 40",
        # 4. Invalid range: src == dst -> ERR_RANGE (1)
        sx(CMD_PATTERN_CLONE, 5, 1, 0, 0, 1),
        "wait 40",
        # 5. Format error: only 2 args -> ERR_FORMAT (5)
        sx(CMD_PATTERN_CLONE, 6, 1, 0),
        "wait 40",
        # 6. Clone via active track (0x7F) with flags=0 (no switch): select T2, clone P3 -> P4 (idx 3) without switching
        sx(CMD_SELECT_TRACK, 7, 1),
        "wait 40",
        sx(CMD_PATTERN_CLONE, 8, 0x7F, 2, 3, 0),
        "wait 80",
        # 7. Overwrite non-empty P4 with flags=3 (allow overwrite + switch to P4) -> OK
        sx(CMD_PATTERN_CLONE, 9, 1, 0, 3, 3),
        "wait 80",
        # 8. While playing, clone P1 -> P5 (idx 4) with default flags (omitted = 1) -> cues P5
        sx(CMD_TRANSPORT_SET, 10, 1),
        "wait 60",
        sx(CMD_PATTERN_CLONE, 11, 1, 0, 4),
        "wait 80",
        sx(CMD_TRANSPORT_SET, 12, 0),
        "wait 40",
    ])
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    assert acks[2]["status"] == 0, f"clone P1->P3 failed: {acks[2]}"
    assert acks[3]["status"] == 3, f"expected ERR_STATE on overwrite: {acks[3]}"
    assert acks[4]["status"] == 4, f"expected ERR_EMPTY on empty src: {acks[4]}"
    assert acks[5]["status"] == 1, f"expected ERR_RANGE on src==dst: {acks[5]}"
    assert acks[6]["status"] == 5, f"expected ERR_FORMAT on short args: {acks[6]}"
    assert acks[8]["status"] == 0, f"clone active trk flags=0 failed: {acks[8]}"
    assert acks[9]["status"] == 0, f"clone overwrite flags=3 failed: {acks[9]}"
    assert acks[11]["status"] == 0, f"clone while playing failed: {acks[11]}"

    pats = [m for m in msgs if m.get("msg") == MSG_PATTERNS]
    # After clone P1->P3 (flags=1), T2 (idx 1) has P1 and P3 used and active pat == 2
    assert any(p["pats"][1] == 2 and (p["used"] >> (1 * 8 + 2)) & 1 for p in pats), f"P3 not active/used: {pats}"
    # After clone P3->P4 (flags=0), P4 is used while active pat stays 2
    assert any(p["pats"][1] == 2 and (p["used"] >> (1 * 8 + 3)) & 1 for p in pats), f"P4 not cloned without switch: {pats}"
    # After overwrite flags=3, active pat == 3
    assert any(p["pats"][1] == 3 for p in pats), f"P4 not switched on flags=3: {pats}"
    # While playing, clone P1->P5 cues P5 (cued[1] == 4) and marks P5 used
    assert any(p["cued"][1] == 4 and (p["used"] >> (1 * 8 + 4)) & 1 for p in pats), f"P5 not cued while playing: {pats}"
    print("  ok   LCP_CMD_PATTERN_CLONE (0x19): steps/locks copy, flags=0/1/3, playing cue, overwrite & error guards")


def test_ui_nav_global_arp():
    # P_FX1 = 19, P_PLAYERS = 24, P_WEAVE = 27 (app/pages.c; Players 2/Hold appear once arp is enabled)
    sx = lambda cmd, req, *a: f"sysex {lcp_hex(cmd, req, *a)}"
    _, msgs = run_scenario([
        "wait 100",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        sx(CMD_SELECT_TRACK, 2, 1),         # synth track T2
        "wait 60",
        sx(CMD_UI_NAV, 3, 5),               # op=5 -> B_ARP (P_PLAYERS=24)
        "wait 80",
        sx(CMD_UI_NAV, 4, 1),               # op=1 -> next Arp view (P_WEAVE=27)
        "wait 80",
        sx(CMD_UI_NAV, 5, 4),               # op=4 -> B_GLO (P_MIX)
        "wait 80",
        sx(CMD_UI_NAV, 6, 1),               # op=1 -> next Global view (P_FX1=19)
        "wait 80",
        sx(CMD_UI_NAV, 8, 6),               # op=6 -> B_EDIT (P_ENGINE=4)
        "wait 80",
        sx(CMD_UI_NAV, 9, 7),               # op=7 -> B_SEQ (P_STEPS=2)
        "wait 80",
        sx(CMD_UI_NAV, 7, 14),              # op=14 -> invalid -> ERR_FORMAT (5)
        "wait 40",
    ])
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    for r in (3, 4, 5, 6, 8, 9):
        assert acks[r]["status"] == 0, f"UI_NAV req={r} failed: {acks[r]}"
    assert acks[7]["status"] == 5, f"expected ERR_FORMAT for op=14: {acks[7]}"
    pages = [m["page"] for m in msgs if m.get("msg") == MSG_TRACK_SEL and m.get("page") is not None]
    assert 24 in pages and 27 in pages, f"expected P_PLAYERS(24) & P_WEAVE(27) in {pages}"
    assert 19 in pages, f"expected Global P_FX1(19) after B_GLO + next view in {pages}"
    assert 4 in pages and 2 in pages, f"expected P_ENGINE(4) & P_STEPS(2) in {pages}"
    print("  ok   LCP_CMD_UI_NAV (0x18): Global/Arp/Edit/Seq nav, view paging & op>=14 ERR_FORMAT")


def test_v038_adaptations():
    """Verify upstream 0.38 adaptations: kit FIRST NOTE, kit Amp env + MIDI LFO + P_EUC wire ID, scene '-' PAT_NONE."""
    sx = lambda cmd, req, *a: f"sysex {lcp_hex(cmd, req, *a)}"
    # 1. Adaptation 1: Kit FIRST NOTE (60 = C4) reflected in HELLO_REPLY and ctl_ext_keys_mask LED mirror
    out1, msgs1 = run_scenario([
        "wait 100",
        "tap EDIT",
        "tap SEL",
        "listgo FIRST_NOTE",
        "turn ALGO 24",
        "wait 60",
        "tap SEQ",                          # kit edit/steps shows black key LEDs
        "wait 40",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        "midi 90 3D 64",                    # note 61 = kit_note0(60) + 1 -> sound 1 -> black key 1 lit!
        "wait 40",
        "leds",
        "midi 80 3D 00",
        "wait 40",
    ])
    h1 = [m for m in msgs1 if m.get("msg") == MSG_HELLO_REPLY]
    assert h1 and h1[0]["kit0"] == 60, f"expected kit0=60 in HELLO_REPLY, got {h1}"
    # black key 0 (selected dsound=0) AND black key 1 (held MIDI note 61 = 60+1) must both be lit ('#')
    assert "black ##" in out1, f"expected black key 1 lit for kit FIRST NOTE 60+1, got:\n{out1}"

    # 2. Adaptation 2: Kit Row 2 = per-drum Amp env (P_ENV=wire 10), MIDI Track LFO (pid 8..11), P_EUC=wire 38
    _, msgs2 = run_scenario([
        "wait 100",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        # Touch Kit Row 2 pid 4 (attack) from Arrange -> jumps to P_ENV (wire 10) and updates drum 0 attack
        "tap HOME",
        "wait 60",
        sx(CMD_PARAM_DELTA, 2, 0, 4, s7(10)),
        "wait 60",
        # Switch to P_EUC (SEQ -> UI_NAV next -> UI_NAV next = Steps -> Feel -> Euclid): verify wire page ID 38
        "tap SEQ",
        "wait 60",
        sx(CMD_UI_NAV, 6, 1),
        "wait 60",
        sx(CMD_UI_NAV, 7, 1),
        "wait 80",
        # Switch T4 (idx 3) to EG_MIDI (9) and verify pids 8..11 (P_LFO) are AVAIL and settable while pid 12 is ERR_UNSUP
        "param 4 0 9",
        "wait 30",
        sx(CMD_SELECT_TRACK, 3, 3),
        "wait 200",
        sx(CMD_PARAM_SET, 4, 3, 8, 1, 0),   # TP_LTYPE = 1 (wave) -> OK
        "wait 60",
        sx(CMD_PARAM_SET, 5, 3, 12, 40, 0), # Shift Filter on EG_MIDI -> ERR_UNSUP (2)
        "wait 40",
    ])
    acks2 = {m["req"]: m for m in msgs2 if m.get("msg") == MSG_ACK}
    assert acks2[2]["status"] == 0, f"kit Row 2 PARAM_DELTA failed: {acks2[2]}"
    assert acks2[4]["status"] == 0, f"MIDI P_LFO PARAM_SET failed: {acks2[4]}"
    assert acks2[5]["status"] == 2, f"MIDI Filter expected ERR_UNSUP(2): {acks2[5]}"
    pages2 = [m["page"] for m in msgs2 if m.get("msg") == MSG_TRACK_SEL and m.get("page") is not None]
    assert 10 in pages2, f"expected wire P_ENV(10) on kit Row 2 delta, got {pages2}"
    assert 38 in pages2, f"expected wire P_EUC(38) on Euclid page, got {pages2}"
    midi_lfo_d = [m for m in msgs2 if m.get("msg") == MSG_PARAM_DESC and m["trk"] == 3 and m["pid"] == 8]
    assert midi_lfo_d and (midi_lfo_d[0]["flags"] & 1), f"expected AVAIL MIDI LFO desc pid=8, got {midi_lfo_d}"

    # 3. Adaptation 3: Scene '-' (PAT_NONE = 0x7F) in PATTERN_STATE, PATTERN_SELECT, DRUM_STEPS, TOGGLE, PLAYHEAD
    _, msgs3 = run_scenario([
        "wait 100",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        # Toggle step 0 on T1 P1 so P1 is non-empty, then select '-' (0x7F) on T1
        sx(CMD_DRUM_STEP_TOGGLE, 2, 0, 0, 0, 0),
        "wait 60",
        sx(CMD_PATTERN_SELECT, 3, 0, 0x7F),
        "wait 80",
        sx(CMD_DRUM_STEPS_GET, 4, 0, 0x7F, 0),
        "wait 40",
        sx(CMD_DRUM_STEP_TOGGLE, 5, 0, 0, 1, 0),   # must fail with ERR_STATE (3) on '-'
        "wait 40",
        sx(CMD_TRANSPORT_SET, 6, 1),               # play while T1 is '-' -> playhead stays stopped (0x7F, 0x7F)
        "wait 120",
        sx(CMD_TRANSPORT_SET, 7, 0),
        "wait 40",
        # Exit '-' back to P1 (0) even though seq.ppat[0] is already 0!
        sx(CMD_PATTERN_SELECT, 8, 0, 0),
        "wait 80",
        sx(CMD_DRUM_STEP_TOGGLE, 9, 0, 0, 1, 0),   # must succeed again!
        "wait 60",
    ])
    acks3 = {m["req"]: m for m in msgs3 if m.get("msg") == MSG_ACK}
    assert acks3[2]["status"] == 0 and acks3[3]["status"] == 0 and acks3[4]["status"] == 0
    assert acks3[5]["status"] == 3, f"expected ERR_STATE(3) toggling step on '-', got {acks3[5]}"
    assert acks3[8]["status"] == 0 and acks3[9]["status"] == 0, f"exit '-' -> P1 failed: {acks3[8]} {acks3[9]}"
    pats3 = [m for m in msgs3 if m.get("msg") == MSG_PATTERNS]
    assert any(p["pats"][0] == 0x7F and p["cued"][0] == 0x7F for p in pats3), f"expected 0x7F in PATTERN_STATE: {pats3}"
    assert pats3[-1]["pats"][0] == 0, f"expected exit '-' back to P1 (0), got {pats3[-1]}"
    dsteps3 = [m for m in msgs3 if m.get("msg") == MSG_DRUM_STEPS]
    assert any(d["len"] == 0 and all(mk == 0 for mk in d["masks"]) for d in dsteps3), f"expected empty len=0 DRUM_STEPS on '-': {dsteps3}"
    phs3 = [m for m in msgs3 if m.get("msg") == MSG_PLAYHEAD]
    assert all(p["step_lo"] == 0x7F and p["step_hi"] == 0x7F for p in phs3), f"expected no running playhead while T1 is '-': {phs3}"
    print("  ok   0.38 adaptations: kit FIRST NOTE, kit Amp env + MIDI LFO + P_EUC(38), scene '-' (PAT_NONE)")


def test_sequencer_step_pad_and_rec_hold():
    """Verify track sequencer pads (tap toggle, hold+tap length, hold knobs + Shift->Nudge, pagination),
    no forced Edit jump on MIDI keys, and remote REC-hold Record Settings mirroring."""
    sx = lambda cmd, req, *a: f"sysex {lcp_hex(cmd, req, *a)}"
    _, msgs = run_scenario([
        "wait 100",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        sx(CMD_SELECT_TRACK, 2, 1),             # T2 (synth, ch 2)
        "wait 60",
        sx(CMD_UI_NAV, 3, 7),                   # UI_NAV_SEQ -> P_STEPS (wire 2)
        "wait 60",
        sx(CMD_UI_NAV, 4, 7),                   # repeated UI_NAV_SEQ must stay on P_STEPS (no freeplay toggle)
        "wait 60",
        # Playing external MIDI note E4 (64) on ch 2 while on P_STEPS must NOT jump to P_ENGINE and updates ui.rem
        "midi 91 40 64",
        "wait 40",
        "midi 81 40 00",
        "wait 40",
        sx(CMD_TRACK_STEPS_GET, 5, 1, 0),       # watch T2 page 0
        "wait 60",
        # Short tap step 0 -> adds E4 onto step 0
        sx(CMD_STEP_PAD, 6, 1, 0, 0, 1),
        "wait 40",
        sx(CMD_STEP_PAD, 7, 1, 0, 0, 0),
        "wait 60",
        # Hold step 0 + tap step 3 -> sets length to 4 steps (tail_mask bits 1..3 = 0x0E), does NOT delete step 0
        sx(CMD_STEP_PAD, 8, 1, 0, 0, 1),
        "wait 80",
        sx(CMD_STEP_PAD, 9, 1, 0, 3, 1),
        "wait 40",
        sx(CMD_STEP_PAD, 10, 1, 0, 3, 0),
        "wait 40",
        sx(CMD_STEP_PAD, 11, 1, 0, 0, 0),
        "wait 60",
        # Hold step 0 -> mirrors Step Edit (wire page 40, VELOCITY/LENGTH/CHANCE); Shift tap -> NUDGE; release keeps step
        sx(CMD_STEP_PAD, 12, 1, 0, 0, 1),
        "wait 100",
        sx(CMD_PARAM_DELTA, 13, 1, 5, s7(4)),   # turn K6 (LENGTH) while holding step 0 -> held_used=1
        "wait 80",
        sx(CMD_UI_NAV, 14, 1),                  # view_next while holding step 0 -> flips to NUDGE page!
        "wait 100",
        sx(CMD_STEP_PAD, 15, 1, 0, 0, 0),
        "wait 60",
        # Short tap step 0 again -> deletes step 0 (step_mask & tail_mask return to 0)
        sx(CMD_STEP_PAD, 16, 1, 0, 0, 1),
        "wait 40",
        sx(CMD_STEP_PAD, 17, 1, 0, 0, 0),
        "wait 60",
        # Grow pattern length to 32 via K6 on P_STEPS, then paginate to page 1 (steps 17..32)
        sx(CMD_PARAM_DELTA, 18, 1, 5, s7(16)),
        "wait 80",
        sx(CMD_TRACK_STEPS_GET, 19, 1, 1),
        "wait 60",
        # Unwatch track steps
        sx(CMD_TRACK_STEPS_GET, 20, 0x7F, 0x7E),
        "wait 40",
        # Remote REC-hold ON (op=8) -> wire page 39, K5..K8 = CLICK/COUNT/QUANT/MODE; tweak CLICK +1; REC-hold OFF (op=9)
        sx(CMD_UI_NAV, 21, 8),
        "wait 100",
        sx(CMD_PARAM_DELTA, 22, 1, 4, s7(1)),   # K5 = CLICK +1
        "wait 80",
        sx(CMD_UI_NAV, 23, 9),
        "wait 100",
    ])
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    for r in range(2, 24):
        assert acks[r]["status"] == 0, f"req={r} failed: {acks[r]}"
    tsteps = [m for m in msgs if m.get("msg") == MSG_TRACK_STEPS]
    # Verify step 0 added, then stretched to length 4 (tails 0x0E), then deleted (0), then page 1 len=32
    assert any(ts["steps"] == 0x01 and ts["tails"] == 0 for ts in tsteps), f"missing step 0 onset: {tsteps}"
    assert any(ts["steps"] == 0x01 and ts["tails"] == 0x0E for ts in tsteps), f"missing 4-step tail 0x0E: {tsteps}"
    assert any(ts["held"] == 0x01 for ts in tsteps), f"missing held_mask bit 0: {tsteps}"
    assert any(ts["pg"] == 1 and ts["len"] == 32 for ts in tsteps), f"missing page 1 len=32: {tsteps}"
    # Verify wire pages: never jumped to P_ENGINE(4) on MIDI note; saw Step Edit(40) and Record Settings(39)
    pages = [m["page"] for m in msgs if m.get("msg") == MSG_TRACK_SEL and m.get("page") is not None]
    assert 4 not in pages, f"MIDI note on P_STEPS unexpectedly jumped to P_ENGINE(4): {pages}"
    assert 40 in pages, f"expected wire page 40 (Step Edit) when holding step: {pages}"
    assert 39 in pages, f"expected wire page 39 (Record Settings) when REC held: {pages}"
    # Verify held-step knobs (VELOCITY, LENGTH, NUDGE) and REC-hold knobs (CLICK, COUNT, MODE)
    pnames = {m["name"] for m in msgs if m.get("msg") == MSG_PARAM_DESC}
    for expected in ("VELOCITY", "LENGTH", "NUDGE", "CLICK", "COUNT", "MODE"):
        assert expected in pnames, f"missing mirrored knob {expected!r} in {sorted(pnames)}"
    print("  ok   Track Seq (0x1A/0x1B/0x52): toggle, hold+tap length, step knobs/Nudge, pagination & REC-hold settings")


def test_aux_tracks_and_brain_keys():
    """Verify aux track selection (COND/THROW/WEAVE/MOD), Row 2 mirroring, LCP_CMD_BRAIN_KEY (0x1C),
    hear-track auditioning, and COND 16-step chord sequencing."""
    sx = lambda cmd, req, *a: f"sysex {lcp_hex(cmd, req, *a)}"
    _, msgs = run_scenario([
        "wait 100",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        # From Arrange, select COND (8) -> jumps to P_ENGINE (4) and mirrors key/scale/hear/snap
        sx(CMD_SELECT_TRACK, 2, 8),
        "wait 120",
        # Turn K7 (pid=6, hear) +2 -> sets hear = T2 (brain_link = 2)
        sx(CMD_PARAM_DELTA, 3, 0x7F, 6, s7(2)),
        "wait 80",
        # Play C4+E4 chord via CMD_BRAIN_KEY (0x1C) -> updates chord, auditions on T2, populates ui.rem
        sx(CMD_BRAIN_KEY, 4, 60, 1),
        sx(CMD_BRAIN_KEY, 5, 64, 1),
        "wait 120",
        sx(CMD_BRAIN_KEY, 6, 60, 0),
        sx(CMD_BRAIN_KEY, 7, 64, 0),
        "wait 60",
        # Open COND steps & tap step 0 -> writes remembered chord onto COND step 0
        sx(CMD_UI_NAV, 8, 7),
        "wait 60",
        sx(CMD_TRACK_STEPS_GET, 9, 8, 0),
        "wait 60",
        sx(CMD_STEP_PAD, 10, 8, 0, 0, 1),
        "wait 40",
        sx(CMD_STEP_PAD, 11, 8, 0, 0, 0),
        "wait 80",
        sx(CMD_TRACK_STEPS_GET, 12, 0x7F, 0x7E),
        "wait 40",
        # Select THROW (9), WEAVE (12), MOD (13) from app
        sx(CMD_SELECT_TRACK, 13, 9),
        "wait 100",
        sx(CMD_SELECT_TRACK, 14, 12),
        "wait 100",
        sx(CMD_SELECT_TRACK, 15, 13),
        "wait 100",
        # Range validation on CMD_BRAIN_KEY
        sx(CMD_BRAIN_KEY, 16, 0, 1),
        sx(CMD_BRAIN_KEY, 17, 60, 2),
        "wait 60",
    ])
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    for r in range(2, 16):
        assert acks[r]["status"] == 0, f"req={r} failed: {acks[r]}"
    assert acks[16]["status"] == 1 and acks[17]["status"] == 1, f"expected ERR_RANGE: {acks[16]}, {acks[17]}"
    sels = [(m["ui_trk"], m["page"]) for m in msgs if m.get("msg") == MSG_TRACK_SEL]
    assert (8, 4) in sels, f"COND should land on P_ENGINE(4): {sels}"
    assert (13, 37) in sels, f"MOD should land on P_MOD(37): {sels}"
    assert any(u == 9 for u, _ in sels) and any(u == 12 for u, _ in sels), f"missing THROW/WEAVE in {sels}"
    pnames = {m["name"] for m in msgs if m.get("msg") == MSG_PARAM_DESC}
    for expected in ("key", "scale", "hear", "snap"):
        assert expected in pnames, f"missing COND mirrored knob {expected!r} in {sorted(pnames)}"
    # Verify COND step 0 was written via TRACK_STEPS (trk=8, steps=0x01)
    cond_steps = [m for m in msgs if m.get("msg") == MSG_TRACK_STEPS and m["trk"] == 8]
    assert any(ts["steps"] & 1 for ts in cond_steps), f"expected COND step 0 set: {cond_steps}"
    # Verify hear=T2 produced real audio meter signal on T2 (index 1) while playing BRAIN_KEY
    t2_peaks = [m["peaks"][1] for m in msgs if m.get("msg") == MSG_METERS]
    assert any(pk > 0 for pk in t2_peaks), f"expected audio on hear=T2 during BRAIN_KEY: {t2_peaks}"
    print("  ok   Aux tracks (COND/THROW/WEAVE/MOD) & BRAIN_KEY (0x1C): mirroring, hear audio & COND steps")


def test_step_move_engine_step_and_seq_snap_leds():
    """Verify Sequencer snapped sibling key LEDs while holding external MIDI keys on P_STEPS,
    step move left/right (UI_NAV 10/11) + cross-page pagination + smv.keys stuck-pad release fix
    (both via UI_NAV and hardware OCT+), and engine step (UI_NAV 12/13)."""
    import re
    sx = lambda cmd, req, *a: f"sysex {lcp_hex(cmd, req, *a)}"
    out, msgs = run_scenario([
        "wait 100",
        sx(CMD_HELLO, 1, 0x3F, 0x00, 50),
        "wait 200",
        sx(CMD_SELECT_TRACK, 2, 1),             # T2 (synth, ch 2, knit)
        "wait 60",
        sx(CMD_UI_NAV, 3, 7),                   # ensure P_STEPS
        "wait 60",
        # 1. Conductor snap sibling LEDs while on P_STEPS!
        "param 2 brain 1",                      # T2 follows Conductor diatonically
        "param 9 x1 1",                         # COND snap = on (C major)
        "midi 91 3D 64",                        # C#4 (61) -> snaps to C4 (60) -> BOTH C4 & C#4 must light!
        "wait 100",
        "leds",
        "midi 81 3D 00",
        "wait 80",
        "leds",
        # 2. Step move with no step held -> ERR_STATE (3)
        sx(CMD_UI_NAV, 4, 10),
        "wait 40",
        # 3. Grow T2 pattern to 32 steps, write step 15 (last step of Page 0)
        sx(CMD_PARAM_DELTA, 5, 1, 5, s7(16)),   # PAT LEN 16 -> 32
        "wait 80",
        sx(CMD_TRACK_STEPS_GET, 6, 1, 0),
        "wait 60",
        sx(CMD_STEP_PAD, 7, 1, 0, 15, 1),
        "wait 40",
        sx(CMD_STEP_PAD, 8, 1, 0, 15, 0),       # tap step 15 -> adds note
        "wait 60",
        # Hold step 15 on page 0 -> move right (op=11) crosses into page 1 (step 16 = bit 0)!
        sx(CMD_STEP_PAD, 9, 1, 0, 15, 1),
        "wait 80",
        sx(CMD_UI_NAV, 10, 11),                 # move right -> page 1, step 0
        "wait 80",
        sx(CMD_UI_NAV, 11, 10),                 # move left -> back to page 0, step 15
        "wait 80",
        sx(CMD_UI_NAV, 12, 11),                 # move right -> page 1, step 0 again
        "wait 80",
        # Release ORIGINAL pad 15 (page 0) -> MUST clear held=0 AND stay on page 1!
        sx(CMD_STEP_PAD, 13, 1, 0, 15, 0),
        "wait 80",
        # Also test hardware OCT+ while holding step 0 on page 1 -> release pad 0 must NOT stick!
        sx(CMD_STEP_PAD, 14, 1, 1, 0, 1),
        "wait 80",
        "tap OCT+",
        "wait 80",
        sx(CMD_STEP_PAD, 15, 1, 1, 0, 0),
        "wait 80",
        sx(CMD_TRACK_STEPS_GET, 16, 0x7F, 0x7E),
        "wait 40",
        # 4. Engine step via UI_NAV 12 (next -> rayon=1) and 13 (prev -> knit=0); aux returns ERR_UNSUP (2)
        sx(CMD_UI_NAV, 17, 12),
        "wait 100",
        sx(CMD_UI_NAV, 18, 13),
        "wait 100",
        sx(CMD_SELECT_TRACK, 19, 8),            # COND
        "wait 60",
        sx(CMD_UI_NAV, 20, 12),                 # engine step on COND -> ERR_UNSUP (2)
        "wait 40",
    ])
    acks = {m["req"]: m for m in msgs if m.get("msg") == MSG_ACK}
    assert acks[4]["status"] == 3, f"expected ERR_STATE for step_move without hold: {acks[4]}"
    for r in (2, 3, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19):
        assert acks[r]["status"] == 0, f"req={r} failed: {acks[r]}"
    assert acks[20]["status"] == 2, f"expected ERR_UNSUP for engine step on COND: {acks[20]}"

    # Verify Sequencer snap sibling LEDs (while holding C#4 on P_STEPS, BOTH C4 white[4/11] & C#4 black[3/8] light!)
    led_lines = [ln for ln in out.splitlines() if "leds:" in ln and "white " in ln]
    assert len(led_lines) >= 2, f"expected 2 leds outputs, got: {led_lines}"
    m_down = re.search(r"white\s+(\S+)\s+black\s+(\S+)", led_lines[0])
    m_up = re.search(r"white\s+(\S+)\s+black\s+(\S+)", led_lines[1])
    assert m_down and m_up, f"unexpected leds format: {led_lines}"
    w_down = [i for i, ch in enumerate(m_down.group(1)) if ch not in (".", "d")]
    b_down = [i for i, ch in enumerate(m_down.group(2)) if ch not in (".", "d")]
    assert len(w_down) == 1 and len(b_down) == 1, f"expected C4 white + C#4 black snap siblings on P_STEPS, got {led_lines[0]}"
    assert all(ch == "." for ch in m_up.group(2)), f"expected black LEDs cleared after release on P_STEPS, got {led_lines[1]}"

    # Verify cross-page step move + clean release (no stuck held pad!) + hardware OCT+ release
    tsteps = [m for m in msgs if m.get("msg") == MSG_TRACK_STEPS and m["trk"] == 1]
    assert any(ts["pg"] == 1 and ts["steps"] == 0x01 and ts["held"] == 0x01 for ts in tsteps), f"missing moved page 1 held: {tsteps}"
    assert any(ts["pg"] == 1 and ts["steps"] == 0x01 and ts["held"] == 0x00 for ts in tsteps), f"missing clean release on page 1: {tsteps}"
    assert any(ts["pg"] == 1 and ts["steps"] == 0x02 and ts["held"] == 0x00 for ts in tsteps), f"missing OCT+ move to bit 1 + clean release: {tsteps}"

    # Verify engine stepped knit(0) -> rayon(1) -> knit(0)
    t2_engs = [m["eng"] for m in msgs if m.get("msg") == MSG_TRACK_INFO and m["trk"] == 1]
    assert 1 in t2_engs and t2_engs[-1] == 0, f"expected knit->rayon->knit engine step: {t2_engs}"
    print("  ok   P_STEPS snap LEDs, step move (UI_NAV 10/11 + OCT+ stuck-pad fix + auto-page), engine step (12/13)")


def main():
    assert HOST.exists(), f"missing {HOST}: run ./build.sh --host first"
    test_silent_before_hello()
    test_t01_handshake_and_reconnect()
    test_t02_t03_t04_tracks_presets_params()
    test_t05_t08_t09_scenes_transport_mutes()
    test_t06_t07_t10_meters_drums_robustness()
    test_ble_cin_path_and_edge_cases()
    test_usb_unplug_stall_and_ble_failover()
    test_pattern_clone()
    test_ui_nav_global_arp()
    test_v038_adaptations()
    test_sequencer_step_pad_and_rec_hold()
    test_aux_tracks_and_brain_keys()
    test_step_move_engine_step_and_seq_snap_leds()
    print("ALL LCP HOST TESTS PASSED")


if __name__ == "__main__":
    main()
