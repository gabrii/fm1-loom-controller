#!/usr/bin/env python3
"""End-to-end restricted Lua 5.1 TouchOSC v0.9 simulator + live loom_host LCP v1 test suite.
Verifies ALL 14 requirements against the real compiled FM-1 firmware."""
import os
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zlib

from lupa.lua51 import LuaRuntime

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
HOST_BIN = os.path.join(ROOT, "app", "build", "host", "loom_host")
TOSC_PATH = os.path.join(ROOT, "tools", "loom_control", "LOOM-Control-v0.9.tosc")

BANNED_LUA_TOKENS = ("pcall", "xpcall", "bit32", "os.", "io.", "debug.", "require(", "dofile(", "loadfile(")


class TouchOSCSandbox:
    """Loads the REAL v0.9 .tosc XML + Lua script into a TouchOSC-restricted Lua 5.1 VM."""

    def __init__(self, tosc_path: str):
        raw = open(tosc_path, "rb").read()
        self.xml_bytes = zlib.decompress(raw)
        xml_root = ET.fromstring(self.xml_bytes)
        root_el = xml_root.find("node")
        assert root_el is not None

        self.now_ms = 1000
        self.tx_apc = []
        self.tx_loom = []
        self.apc_pads = {}    # note -> (mode, color)
        self.apc_btns = {}    # note -> val
        self.prints = []

        def parse_el(el):
            props = {}
            for p in el.findall("./properties/property"):
                k = p.findtext("key")
                t = p.attrib.get("type")
                v = p.find("value")
                if t == "b":
                    props[k] = (v.text == "1")
                elif t == "i":
                    props[k] = int(v.text)
                elif t == "f":
                    props[k] = float(v.text)
                elif t == "s":
                    props[k] = v.text or ""
                elif t == "r":
                    props[k] = (int(v.findtext("x")), int(v.findtext("y")), int(v.findtext("w")), int(v.findtext("h")))
            vals = {}
            for ve in el.findall("./values/value"):
                vk = ve.findtext("key")
                vd = ve.findtext("default") or ""
                vals[vk] = (vd == "true") if vk == "touch" else vd
            return {
                "id": el.attrib["ID"],
                "name": props.get("name", ""),
                "type": el.attrib.get("type", ""),
                "frame": props.get("frame", (0, 0, 0, 0)),
                "visible": props.get("visible", True),
                "interactive": props.get("interactive", False),
                "vals": vals,
                "script": props.get("script", ""),
            }

        root_meta = parse_el(root_el)
        child_metas = {}
        ids = {root_meta["id"]}
        for ch in root_el.find("children"):
            m = parse_el(ch)
            assert m["id"] not in ids, f"Duplicate node ID {m['id']}"
            ids.add(m["id"])
            assert m["name"] and m["name"] not in child_metas, f"Bad/duplicate node name {m['name']!r}"
            assert m["type"] != "BUTTON", f"Unexpected BUTTON node {m['name']!r} in display-only v0.9"
            assert not m["interactive"], f"Node {m['name']!r} should be non-interactive"
            child_metas[m["name"]] = m

        script = root_meta["script"]
        code_only = "\n".join(re.sub(r"--.*$", "", ln) for ln in script.splitlines())
        for tok in BANNED_LUA_TOKENS:
            assert tok not in code_only, f"Forbidden Lua token {tok!r} found in root script!"

        for m in re.finditer(r'(?:setText|setColor|setTextColor|setVisible|el)\("([a-zA-Z0-9_]+)"\s*[,)]', code_only):
            nm = m.group(1)
            assert nm in child_metas, f"Lua references missing UI node {nm!r}"
        for m in re.finditer(r'(?:setText|setColor|setTextColor|setVisible|el)\("([a-zA-Z0-9_]+)"\s*\.\.\s*[tk]', code_only):
            pre = m.group(1)
            for idx in range(1, 9):
                assert f"{pre}{idx}" in child_metas, f"Lua references missing indexed node {pre}{idx}"

        self.lua = LuaRuntime(unpack_returned_tuples=True)
        bootstrap = self.lua.eval("""
            function()
                local function mkColor(r, g, b, a)
                    return {r = r or 0, g = g or 0, b = b or 0, a = a or 1}
                end
                local function mkRect(a, b, c, d)
                    if c == nil then return {x = 0, y = 0, w = a or 0, h = b or 0} end
                    return {x = a, y = b, w = c, h = d}
                end
                local function mkNode(name, ntype, x, y, w, h, vis, inter, vals, parent)
                    local n = {
                        name = name, type = ntype,
                        frame = {x = x, y = y, w = w, h = h},
                        visible = vis, interactive = inter,
                        color = mkColor(0, 0, 0, 1), textColor = mkColor(1, 1, 1, 1),
                        values = vals, parent = parent, _kids = {}
                    }
                    function n:findByName(k) return self._kids[k] end
                    return n
                end
                return mkColor, mkRect, mkNode
            end
        """)
        mkColor, mkRect, mkNode = bootstrap()

        g = self.lua.globals()
        allowed = {
            "error", "ipairs", "next", "pairs", "select", "tonumber", "tostring",
            "unpack", "type", "string", "table", "math", "_VERSION",
        }
        for k in list(g.keys()):
            if k not in allowed:
                g[k] = None
        assert self.lua.eval("pcall == nil and xpcall == nil and os == nil and io == nil and bit32 == nil")

        def lua_print(*args):
            self.prints.append(" ".join(str(a) for a in args))

        def lua_getMillis():
            return self.now_ms

        def lua_sendMIDI(msg_tbl, conn_tbl=None):
            bs = [int(msg_tbl[i]) & 0xFF for i in range(1, len(msg_tbl) + 1)]
            to_apc = True if conn_tbl is None else bool(conn_tbl[1])
            to_loom = True if conn_tbl is None else bool(conn_tbl[2])
            if to_apc:
                self.tx_apc.append(bs)
                if len(bs) == 3 and (bs[0] & 0xF0) == 0x90:
                    ch = bs[0] & 0x0F
                    note, val = bs[1], bs[2]
                    if note < 40:
                        self.apc_pads[note] = (ch, val)
                    else:
                        self.apc_btns[note] = val
            if to_loom:
                self.tx_loom.append(bs)

        rf = root_meta["frame"]
        self.root = mkNode("", "GROUP", rf[0], rf[1], rf[2], rf[3], True, False, self.lua.table_from(root_meta["vals"]), None)
        self.nodes = {}
        for nm, m in child_metas.items():
            f = m["frame"]
            ln = mkNode(nm, m["type"], f[0], f[1], f[2], f[3], m["visible"], m["interactive"], self.lua.table_from(m["vals"]), self.root)
            self.nodes[nm] = ln
            self.root._kids[nm] = ln

        g["print"] = lua_print
        g["getMillis"] = lua_getMillis
        g["Color"] = mkColor
        g["Rectangle"] = mkRect
        g["sendMIDI"] = lua_sendMIDI
        g["self"] = self.root
        g["root"] = self.root

        self.lua.execute(script)
        self._init = g["init"]
        self._update = g["update"]
        self._onReceiveMIDI = g["onReceiveMIDI"]

    def init(self):
        self._init()

    def tick(self, dt_ms=20):
        self.now_ms += dt_ms
        self._update()

    def text(self, name):
        return self.nodes[name]["values"]["text"]

    def rx_midi(self, bs, conn_idx):
        tbl = self.lua.table_from(bs)
        conns = self.lua.table_from([conn_idx == 1, conn_idx == 2, conn_idx == 3])
        self._onReceiveMIDI(tbl, conns)

    def apc_note(self, note, vel=127):
        self.rx_midi([0x90 if vel > 0 else 0x80, note, vel], 1)

    def apc_tap(self, note):
        self.apc_note(note, 127)
        self.tick(20)
        self.apc_note(note, 0)
        self.tick(20)

    def apc_cc(self, cc, val):
        self.rx_midi([0xB0, cc, val], 1)

    def key_note(self, note, vel=100):
        self.rx_midi([0x90 if vel > 0 else 0x80, note, vel], 3)

    def key_cc(self, cc, val):
        self.rx_midi([0xB0, cc, val], 3)

    def drain_loom_sysex(self):
        sx = [m for m in self.tx_loom if m and m[0] == 0xF0]
        self.tx_loom = [m for m in self.tx_loom if not (m and m[0] == 0xF0)]
        return sx

    def drain_loom_midi(self):
        ms = [m for m in self.tx_loom if m and m[0] != 0xF0]
        self.tx_loom = [m for m in self.tx_loom if m and m[0] == 0xF0]
        return ms


def parse_sysex_stream(raw: bytes):
    frames = []
    i = 0
    while i < len(raw):
        if raw[i] == 0xF0:
            j = raw.find(b"\xF7", i + 1)
            assert j != -1
            frames.append(list(raw[i : j + 1]))
            i = j + 1
        else:
            i += 1
    return frames


def run_host_exchange(host_cmds):
    with tempfile.TemporaryDirectory(prefix="loom_v09_") as td:
        syx_path = os.path.join(td, "out.syx")
        xy_path = os.path.join(td, "test.xy")
        with open(xy_path, "w") as f:
            f.write(f"sysex_log {syx_path}\n" + "\n".join(host_cmds) + "\n")
        r = subprocess.run([HOST_BIN, xy_path, td], capture_output=True, text=True, timeout=25)
        if r.returncode != 0:
            raise AssertionError(f"loom_host failed ({r.returncode}):\n{r.stdout}\n{r.stderr}")
        raw = open(syx_path, "rb").read() if os.path.exists(syx_path) else b""
        return parse_sysex_stream(raw), r.stdout


class LiveSession:
    def __init__(self, tosc: TouchOSCSandbox):
        self.tosc = tosc
        self.script = ["wait 1100", "ble connect", "wait 40"]
        self.seen_out = 0

    def sync(self, extra_host_cmds=None, wait_ms=260, post_host_cmds=None, forward_midi=False):
        if forward_midi:
            for m in self.tosc.drain_loom_midi():
                if len(m) == 3:
                    self.script.append(f"midi BLE {m[0]:02X} {m[1]:02X} {m[2]:02X}")
        for f in self.tosc.drain_loom_sysex():
            self.script.append("blesx " + "".join(f"{b:02X}" for b in f))
        if extra_host_cmds:
            self.script.extend(extra_host_cmds)
        if wait_ms > 0:
            self.script.append(f"wait {wait_ms}")
        if post_host_cmds:
            self.script.extend(post_host_cmds)
        frames, stdout = run_host_exchange(self.script)
        new_frames = frames[self.seen_out:]
        self.seen_out = len(frames)
        for f in new_frames:
            self.tosc.rx_midi(f, 2)
        self.tosc.tick(20)
        return new_frames, stdout


def pad_note_of(row0, col0):
    return (4 - row0) * 8 + col0


def test_r1_r9_transport_unison_and_white_softkeys():
    tosc = TouchOSCSandbox(TOSC_PATH)
    sess = LiveSession(tosc)
    tosc.init()
    tosc.tick(20)
    sess.sync(wait_ms=420)

    # Soft keys use white (3), NEVER green (1); Scenes (82) starts lit white (3)
    assert tosc.apc_btns[82] == 3, f"Scenes (82) should be white (3), got {tosc.apc_btns[82]}"
    assert tosc.apc_btns[86] == 0, f"SELECT (86) must start off (0), got {tosc.apc_btns[86]}"

    # REC ARM (85) while stopped: solid RED (5) when armed, off (0) when disarmed
    tosc.apc_note(85, 127)
    sess.sync(wait_ms=140)
    assert tosc.apc_btns[85] == 5, f"Armed REC ARM (85) must be solid red (5), got {tosc.apc_btns[85]}"
    tosc.apc_note(85, 127)
    sess.sync(wait_ms=140)
    assert tosc.apc_btns[85] == 0

    # REC (93) = REC + PLAY shortcut: starts playing + live recording!
    # STOP ALL CLIPS (81) blinks WHITE (3) and REC ARM (85) blinks RED (5) IN EXACT UNISON!
    # SELECT (86) stays OFF (not play!).
    tosc.apc_note(93, 127)
    sess.sync(wait_ms=140)
    assert tosc.apc_btns[81] == 3, f"STOP ALL CLIPS (81) must be white (3) on beat 1, got {tosc.apc_btns[81]}"
    assert tosc.apc_btns[85] == 5, f"REC ARM (85) must be red (5) in unison on beat 1, got {tosc.apc_btns[85]}"
    assert tosc.apc_btns[86] == 0, f"SELECT (86) must NOT blink for play, got {tosc.apc_btns[86]}"

    # Mid-beat at 120 BPM (500ms beat, 140ms ON pulse): BOTH 81 and 85 turn OFF in unison!
    tosc.tick(200)
    assert tosc.apc_btns[81] == 0 and tosc.apc_btns[85] == 0, (tosc.apc_btns[81], tosc.apc_btns[85])
    # Beat 2: BOTH 81 (white 3) and 85 (red 5) flash ON in exact unison!
    tosc.tick(300)
    assert tosc.apc_btns[81] == 3 and tosc.apc_btns[85] == 5, (tosc.apc_btns[81], tosc.apc_btns[85])

    # Stop All Clips (81) stops playback & clears rec
    tosc.apc_note(81, 127)
    sess.sync(wait_ms=140)
    assert tosc.apc_btns[81] == 0 and tosc.apc_btns[85] == 0
    print("  [PASS] R1 & R9: REC ARM solid red / unison BPM blink with STOP ALL CLIPS white, SELECT decoupled, all soft keys white")
    return tosc, sess


def test_r4_r5_r8_r12_scenes_create_delete_and_pagination(tosc: TouchOSCSandbox, sess: LiveSession):
    # R8: In Scenes mode, S1 active = full bright white (6,3), empty S2 = lightest dim white (0,3)
    assert tosc.apc_pads[pad_note_of(0, 0)] == (6, 3), tosc.apc_pads[pad_note_of(0, 0)]
    assert tosc.apc_pads[pad_note_of(0, 1)] == (0, 3), f"Empty scene should be dimmest white (0,3), got {tosc.apc_pads[pad_note_of(0, 1)]}"

    # R12: Scene pagination via Left (66) / Right (67) instead of double-tap on 82
    assert tosc.apc_btns[67] == 2 and tosc.apc_btns[66] == 0, (tosc.apc_btns[66], tosc.apc_btns[67])
    tosc.apc_note(67, 127)
    sess.sync(wait_ms=140)
    assert tosc.apc_btns[66] == 2 and tosc.apc_btns[67] == 0, "Page 2 should blink Left (66) only"
    assert tosc.text("hdr_mode_txt") == "SCNS 2"
    tosc.apc_note(66, 127)
    sess.sync(wait_ms=140)
    assert tosc.text("hdr_mode_txt") == "SCNS 1"

    # R4: Tap empty scene S2 -> turns solid full-bright GREEN (6, 21) confirmation!
    tosc.apc_tap(pad_note_of(0, 1))
    assert tosc.apc_pads[pad_note_of(0, 1)] == (6, 21), f"Armed create scene must be bright green (6,21), got {tosc.apc_pads[pad_note_of(0, 1)]}"
    # Doing any other action (e.g. turn K4 level knob) disarms green confirmation!
    tosc.apc_cc(51, 1)
    tosc.tick(20)
    assert tosc.apc_pads[pad_note_of(0, 1)] == (0, 3), "Other action must disarm green confirmation"

    # Tap S2 twice -> creates & switches to S2!
    tosc.apc_tap(pad_note_of(0, 1))
    assert tosc.apc_pads[pad_note_of(0, 1)] == (6, 21)
    tosc.apc_tap(pad_note_of(0, 1))
    sess.sync(wait_ms=180)
    assert tosc.text("hdr_scene") == "S2", tosc.text("hdr_scene")
    assert tosc.apc_pads[pad_note_of(0, 1)] == (6, 3)  # S2 now active bright white
    assert tosc.apc_pads[pad_note_of(0, 0)] == (2, 3)  # S1 now filled idle (50% white)

    # R5: Hold filled S2 for 3 seconds -> turns solid full-bright RED (6, 5) delete confirmation!
    tosc.apc_note(pad_note_of(0, 1), 127)
    tosc.tick(2000)
    assert tosc.apc_pads[pad_note_of(0, 1)] != (6, 5), "Should not arm delete before 3s"
    tosc.tick(1100)
    assert tosc.apc_pads[pad_note_of(0, 1)] == (6, 5), f"3s hold must arm solid red (6,5), got {tosc.apc_pads[pad_note_of(0, 1)]}"
    # Release after 3s hold -> stays armed red!
    tosc.apc_note(pad_note_of(0, 1), 0)
    tosc.tick(20)
    assert tosc.apc_pads[pad_note_of(0, 1)] == (6, 5)
    # Clicking S2 while armed red -> deletes/empties S2 and falls back to S1!
    tosc.apc_tap(pad_note_of(0, 1))
    sess.sync(wait_ms=220)
    assert tosc.text("hdr_scene") == "S1", tosc.text("hdr_scene")
    assert tosc.apc_pads[pad_note_of(0, 1)] == (0, 3), f"Deleted S2 must return to empty (0,3), got {tosc.apc_pads[pad_note_of(0, 1)]}"
    print("  [PASS] R4, R5, R8, R12: Scene empty dim-white, green create guard + disarm, 3s red delete guard, arrow pagination")


def test_r2_r3_r4_r5_pattern_selector(tosc: TouchOSCSandbox, sess: LiveSession):
    # Select T2 (cyan-teal, APC color 36) and jump to Engine page
    tosc.apc_tap(pad_note_of(4, 1))
    sess.sync(["tap EDIT"], wait_ms=200, post_host_cmds=["expect page Engine"])

    # Open Pattern Selector with SELECT (86) -> lit white (3)
    tosc.apc_note(86, 127)
    tosc.tick(20)
    assert tosc.apc_btns[86] == 3
    # Row 4 (row0 = 3): P1 active = full bright (6, 36), empty P2 = lightest dim white (0, 3)
    assert tosc.apc_pads[pad_note_of(3, 0)] == (6, 36), tosc.apc_pads[pad_note_of(3, 0)]
    assert tosc.apc_pads[pad_note_of(3, 1)] == (0, 3), tosc.apc_pads[pad_note_of(3, 1)]

    # R4: Tap empty P2 once -> solid bright green (6, 21) confirmation!
    tosc.apc_tap(pad_note_of(3, 1))
    assert tosc.apc_pads[pad_note_of(3, 1)] == (6, 21)
    # Tap empty P2 again -> confirms create/switch AND R2 jumps FM-1 to Steps (Sequencer)!
    tosc.apc_tap(pad_note_of(3, 1))
    sess.sync(wait_ms=200, post_host_cmds=["expect page Steps"])
    assert tosc.text("trk_pat2") == "P2"
    assert tosc.apc_pads[pad_note_of(3, 1)] == (6, 36)

    # Put a note on T2 P2 step 0 so P2 is FILLED, switch back to P1 while on Arrange -> R2 stays on Arrange!
    sess.sync(["step 2 2 1 60 100", "tap HOME"], wait_ms=220, post_host_cmds=["expect page Arrange"])
    # Now P2 is filled! Tap P1 (active P2 -> switches to P1; P1 empty -> arm green, confirm)
    tosc.apc_tap(pad_note_of(3, 0))
    tosc.apc_tap(pad_note_of(3, 0))
    sess.sync(wait_ms=200, post_host_cmds=["expect page Arrange"])
    # P2 is filled & inactive -> light color of T2: (1, 36)!
    assert tosc.apc_pads[pad_note_of(3, 1)] == (1, 36), f"Filled inactive P2 must be light T2 (1,36), got {tosc.apc_pads[pad_note_of(3, 1)]}"

    # While playing, tap filled P2 -> queues P2 and blinks at full bright (9, 36)!
    tosc.apc_note(91, 127)
    sess.sync(wait_ms=80)
    tosc.apc_tap(pad_note_of(3, 1))
    sess.sync(wait_ms=100)
    assert tosc.apc_pads[pad_note_of(3, 1)] == (9, 36), f"Queued P2 must blink full bright (9,36), got {tosc.apc_pads[pad_note_of(3, 1)]}"
    tosc.apc_note(81, 127)
    sess.sync(wait_ms=140)

    # R5: Hold filled P2 for 3s -> turns solid RED (6, 5); tap again -> clears P2 back to empty (0, 3)!
    tosc.apc_note(pad_note_of(3, 1), 127)
    tosc.tick(3100)
    assert tosc.apc_pads[pad_note_of(3, 1)] == (6, 5), f"3s hold on P2 must arm red (6,5), got {tosc.apc_pads[pad_note_of(3, 1)]}"
    tosc.apc_note(pad_note_of(3, 1), 0)
    tosc.tick(20)
    tosc.apc_tap(pad_note_of(3, 1))
    sess.sync(wait_ms=220)
    assert tosc.apc_pads[pad_note_of(3, 1)] == (0, 3), f"Cleared P2 must return to empty (0,3), got {tosc.apc_pads[pad_note_of(3, 1)]}"

    # Close Pattern Selector (86)
    tosc.apc_note(86, 127)
    tosc.tick(20)
    assert tosc.apc_btns[86] == 0
    print("  [PASS] R2, R3, R4, R5: Pattern selector via SELECT (86), light/bright/blink states, green create, 3s red delete, Steps/Arrange jump")


def test_r11_solo_mute_red_meters_and_drums_short_release(tosc: TouchOSCSandbox, sess: LiveSession):
    # Hold MUTE (84) + tap T3 -> T3 muted -> T3 meter pads (row 2 & 3, col 2) turn solid RED (2, 5)!
    tosc.apc_note(84, 127)
    tosc.tick(20)
    assert tosc.apc_btns[84] == 3  # white while held
    tosc.apc_tap(pad_note_of(4, 2))
    tosc.apc_note(84, 0)
    sess.sync(wait_ms=180)
    assert tosc.apc_pads[pad_note_of(2, 2)] == (2, 5) and tosc.apc_pads[pad_note_of(3, 2)] == (2, 5), (
        tosc.apc_pads[pad_note_of(2, 2)], tosc.apc_pads[pad_note_of(3, 2)]
    )
    # Unmute T3
    tosc.apc_note(84, 127)
    tosc.apc_tap(pad_note_of(4, 2))
    tosc.apc_note(84, 0)
    sess.sync(wait_ms=180)
    assert tosc.apc_pads[pad_note_of(2, 2)] != (2, 5)

    # Hold SOLO (83) + tap T2 -> T2 soloed -> T1 & T3..T8 show RED meter pads, T2 does NOT!
    # Releasing SOLO (83) after clicking a track must NOT switch to Drums mode!
    assert tosc.text("hdr_mode_txt") == "SCNS 1"
    tosc.apc_note(83, 127)
    tosc.apc_tap(pad_note_of(4, 1))
    tosc.apc_note(83, 0)
    sess.sync(wait_ms=200)
    assert tosc.text("hdr_mode_txt") == "SCNS 1", "Holding SOLO + track pad must NOT enter Drums mode!"
    assert tosc.apc_pads[pad_note_of(2, 0)] == (2, 5) and tosc.apc_pads[pad_note_of(3, 0)] == (2, 5)  # T1 red
    assert tosc.apc_pads[pad_note_of(2, 1)] != (2, 5)  # T2 soloed (not red)
    assert tosc.apc_pads[pad_note_of(2, 3)] == (2, 5)  # T4 red

    # Un-solo T2 via Hold SOLO (83) + tap T2
    tosc.apc_note(83, 127)
    tosc.apc_tap(pad_note_of(4, 1))
    tosc.apc_note(83, 0)
    sess.sync(wait_ms=200)
    assert tosc.apc_pads[pad_note_of(2, 0)] != (2, 5)

    # Short tap + release SOLO (83) without touching a track -> switches to Drums mode!
    tosc.apc_tap(83)
    assert tosc.text("hdr_mode_txt") == "DRMS"
    assert tosc.apc_btns[83] == 3
    print("  [PASS] R11: Hold SOLO/MUTE + track pad, red level-meter pads for muted/non-soloed tracks, Drums on short SOLO release")


def test_r6_r7_drum_seq_persist_color_avg_playhead_and_exit(tosc: TouchOSCSandbox, sess: LiveSession):
    # Switch to T1 (kit) and set 32-step pattern length
    tosc.apc_tap(pad_note_of(4, 0))
    sess.sync(["pat 1 1 32"], wait_ms=220)

    # Hold Kick (d=1, color 5 red): toggle step 0 & step 1 ON
    tosc.apc_note(pad_note_of(0, 0), 127)
    sess.sync(wait_ms=180)
    tosc.apc_tap(pad_note_of(2, 0))  # step 0
    tosc.apc_tap(pad_note_of(2, 1))  # step 1
    sess.sync(wait_ms=180)
    tosc.apc_note(pad_note_of(0, 0), 0)
    tosc.tick(20)

    # Hold Closed Hat (d=3, color 13 yellow): toggle step 0 ON (now step 0 = Kick red + Hat yellow!)
    tosc.apc_note(pad_note_of(0, 2), 127)
    sess.sync(wait_ms=180)
    tosc.apc_tap(pad_note_of(2, 0))  # step 0
    sess.sync(wait_ms=180)
    # Release Closed Hat -> R7: sequencer REMAINS open showing ALL drums with AVERAGED color!
    tosc.apc_note(pad_note_of(0, 2), 0)
    tosc.tick(20)
    assert "ALL DRUMS" in tosc.text("footer_status"), tosc.text("footer_status")
    m0, c0 = tosc.apc_pads[pad_note_of(2, 0)]
    assert m0 == 6 and c0 in (9, 96), f"Kick(red)+Hat(yellow) average must be orange (9 or 96), got ({m0},{c0})"
    assert tosc.apc_pads[pad_note_of(2, 1)] == (6, 5), "Single-drum step 1 must stay exact Kick red (6,5)"
    assert tosc.apc_pads[pad_note_of(2, 2)] == (0, 3), "Empty step 2 must be dimmest white (0,3)"

    # R6: Start playback -> LCP_MSG_PLAYHEAD highlights playing step at mode 6 (100%) vs active steps at mode 2 (50%)!
    tosc.apc_note(91, 127)
    sess.sync(wait_ms=280)
    # At ~120 BPM after 280ms, playhead is on step 2 (empty -> bright white (6,3)) or step 1 (filled -> bright (6,5))!
    # Verify non-playhead filled steps dropped to mode 2 (50%) and EXACTLY ONE step on the page is at mode 6 (playhead)!
    modes = [tosc.apc_pads[pad_note_of(2 + (s // 8), s % 8)][0] for s in range(16)]
    assert modes.count(6) == 1, f"Expected exactly 1 playhead cell at full brightness mode 6, got modes={modes}"
    assert 2 in modes, f"Expected non-playhead filled steps at mode 2 (50%), got modes={modes}"

    # Advance playback > 2000ms (past 16 sixteenths at 120 BPM = 2000ms) -> auto-scrolls to Page 2!
    sess.sync(wait_ms=1900)
    assert "Pg 2/2" in tosc.text("footer_status"), f"Playhead should auto-scroll to Page 2, got {tosc.text('footer_status')}"

    # Stop playback, then click any instrument on Row 5 (T2) -> R7 switches back to level meters!
    tosc.apc_note(81, 127)
    sess.sync(wait_ms=140)
    tosc.apc_tap(pad_note_of(4, 1))
    sess.sync(wait_ms=180)
    assert "DRUM SEQ" not in tosc.text("footer_status")
    # Offloaded 60 fps 24 dB/s meter decay in TouchOSC: advance TouchOSC clock past full 54 dB falloff (~2.3s)
    for _ in range(120):
        tosc.tick(20)
    assert tosc.apc_pads[pad_note_of(2, 0)] == (0, 0)  # meters decayed cleanly to silent = off
    print("  [PASS] R6 & R7: Persistent all-drums seq, Kick+Hat orange color average, live playhead highlight & page auto-scroll, track-click exit")


def test_r13_r14_quantized_knobs_and_free_arrows(tosc: TouchOSCSandbox, sess: LiveSession):
    # Currently in Drums mode with level meters showing -> arrows Left (66) & Right (67) are FREE!
    assert tosc.apc_btns[66] == 0 and tosc.apc_btns[67] == 0

    # R13: Quantized discrete knob sensitivity (Shift + K1 = LFO shape, small span ~4..6 options)
    tosc.apc_note(98, 127)  # Hold Shift
    tosc.tick(20)
    tosc.drain_loom_sysex()
    # 1 tick on discrete LFO shape -> absorbed by accumulator (0 LCP frames sent!)
    tosc.apc_cc(48, 1)
    assert len(tosc.drain_loom_sysex()) == 0, "Single tick on discrete LFO shape must be quantized (not sent yet)"
    # 2 more ticks (total 3) -> still below threshold (4 or 5)
    tosc.apc_cc(48, 2)
    assert len(tosc.drain_loom_sysex()) == 0, "3 ticks on small discrete LFO shape should still accumulate"
    # 3 more ticks (total 6 >= threshold) -> emits exactly ONE +1 PARAM_DELTA step!
    tosc.apc_cc(48, 3)
    sx = tosc.drain_loom_sysex()
    assert len(sx) == 1 and sx[0][5] == 0x07 and sx[0][9] == 1, f"Expected single +1 quantized step, got {sx}"
    tosc.apc_note(98, 0)  # Release Shift
    tosc.tick(20)

    # Continuous numeric knob (K4 = level, 0..127) responds immediately on a single tick!
    tosc.apc_cc(51, 1)
    sx = tosc.drain_loom_sysex()
    assert len(sx) == 1 and sx[0][5] == 0x07, "Continuous numeric knob must respond immediately 1:1"

    # R14: Free arrows Left (66) = SELECT, Right (67) = switch view in current page!
    sess.sync(["tap EDIT"], wait_ms=180, post_host_cmds=["expect page Engine"])
    tosc.apc_note(67, 127)  # Right arrow -> switch view in EDIT group (Engine -> Osc 2 / Play!)
    sess.sync(wait_ms=200)
    assert "Engine" not in tosc.text("r2_title"), f"Right arrow should switch view off Engine, got {tosc.text('r2_title')}"

    # Left arrow (66) -> opens SELECT context list; Shift + Left (66) -> closes it (HOME)
    tosc.apc_note(66, 127)
    sess.sync(wait_ms=160, post_host_cmds=["expect listopen 1"])
    tosc.apc_note(98, 127)
    tosc.apc_note(66, 127)
    tosc.apc_note(98, 0)
    sess.sync(wait_ms=160, post_host_cmds=["expect listopen 0"])
    print("  [PASS] R13 & R14: Discrete knob quantization vs 1:1 continuous knobs, free arrows = SELECT & Switch View")


def test_r10_piano_keys_edit_jump_fm1_leds_and_snap_siblings(tosc: TouchOSCSandbox, sess: LiveSession):
    # Put FM-1 on Steps (Sequencer) on T2
    sess.sync(["tap SEQ"], wait_ms=160, post_host_cmds=["expect page Steps"])

    # Playing piano key C4 (60) while on Steps keeps FM-1 on Steps (enabling external keyboard sequencing)
    tosc.key_note(60, 100)
    sess.sync(wait_ms=80, post_host_cmds=["expect page Steps"], forward_midi=True)
    tosc.key_note(60, 0)
    sess.sync(wait_ms=60, forward_midi=True)

    # Switch FM-1 to Engine (Edit) -> playing C4 (60) lights FM-1 C4 LED!
    sess.sync(["tap EDIT"], wait_ms=80, post_host_cmds=["expect page Engine"])
    tosc.key_note(60, 100)
    _, out1 = sess.sync(wait_ms=120, post_host_cmds=["expect page Engine", "leds"], forward_midi=True)
    # Release C4
    tosc.key_note(60, 0)
    _, out2 = sess.sync(wait_ms=120, post_host_cmds=["leds"], forward_midi=True)

    def parse_lit_keys(stdout_txt):
        lines = [ln for ln in stdout_txt.splitlines() if "leds:" in ln and "white " in ln]
        assert lines, f"Missing leds line in:\n{stdout_txt[-400:]}"
        m = re.search(r"white\s+(\S+)\s+black\s+(\S+)", lines[-1])
        assert m, f"Unexpected leds format: {lines[-1]}"
        w, b = m.group(1), m.group(2)
        return w, b, sum(c != "." for c in w), sum(c != "." for c in b), lines[-1]

    w1, b1, wn1, bn1, ln1 = parse_lit_keys(out1)
    w2, b2, wn2, bn2, ln2 = parse_lit_keys(out2)
    assert wn1 == 1 and bn1 == 0 and w1[4] != ".", f"Expected C4 (white[4] at oct 0) lit on FM-1 keyboard, got {ln1}"
    assert wn2 == 0 and bn2 == 0, f"Expected 0 keys lit after release, got {ln2}"

    # Auto-octave scroll: FM-1 is at oct 0 (F3=53..G5=79). Play C3 (48 < 53) -> auto-scrolls FM-1 to oct -1 (F2=41..G4=67)!
    tosc.key_note(48, 100)
    _, out_oct_dn = sess.sync(wait_ms=100, post_host_cmds=["leds"], forward_midi=True)
    tosc.key_note(48, 0)
    sess.sync(wait_ms=80, forward_midi=True)
    wd, bd, wnd, bnd, lnd = parse_lit_keys(out_oct_dn)
    assert wnd == 1 and wd[4] != ".", f"C3 (48) after auto-scroll to oct -1 must light white[4], got {lnd}"

    # Now play C4 (60) which IS inside oct -1 (41..67) -> NO octave scroll! C4 sits at white[11] (60-41=19)!
    tosc.key_note(60, 100)
    _, out_in_range = sess.sync(wait_ms=100, post_host_cmds=["leds"], forward_midi=True)
    tosc.key_note(60, 0)
    sess.sync(wait_ms=80, forward_midi=True)
    wi, bi, wni, bni, lni = parse_lit_keys(out_in_range)
    assert wni == 1 and wi[11] != ".", f"C4 (60) inside oct -1 must stay at oct -1 and light white[11], got {lni}"

    # Play C5 (72 > 67) -> auto-scrolls FM-1 back up to oct 0 (53..79), lighting C5 at white[11] (72-53=19)!
    tosc.key_note(72, 100)
    _, out_oct_up = sess.sync(wait_ms=100, post_host_cmds=["leds"], forward_midi=True)
    tosc.key_note(72, 0)
    sess.sync(wait_ms=80, forward_midi=True)
    wu, bu, wnu, bnu, lnu = parse_lit_keys(out_oct_up)
    assert wnu == 1 and wu[11] != ".", f"C5 (72) after auto-scroll to oct 0 must light white[11], got {lnu}"

    # Simplified 1-click Sustain toggle: click 1 arms, click 1 while sustaining clears AND disarms!
    tosc.drain_loom_midi()
    tosc.key_cc(64, 127); tosc.key_cc(64, 0)  # click 1 -> armed
    tosc.tick(20)
    assert "ARMED" in tosc.text("footer_status").upper()
    tosc.key_note(60, 100); tosc.key_note(60, 0)  # latches ON (holds C4)
    assert tosc.drain_loom_midi() == [[0x91, 60, 100]]
    tosc.key_cc(64, 127); tosc.key_cc(64, 0)  # 1 click while ON -> releases C4 AND disarms to OFF!
    tosc.tick(20)
    assert tosc.drain_loom_midi() == [[0x81, 60, 0]]
    assert "OFF" in tosc.text("footer_status").upper()
    # Playing E4 now must NOT sustain (confirms fully disarmed in 1 click!)
    tosc.key_note(64, 95); tosc.key_note(64, 0)
    assert tosc.drain_loom_midi() == [[0x91, 64, 95], [0x81, 64, 0]]
    # Double-click workflow (disarm -> re-arm) + Stop All Clips clear
    tosc.key_cc(64, 127); tosc.key_cc(64, 0)  # arm
    tosc.key_note(67, 90); tosc.key_note(67, 0)  # sustain G4
    tosc.drain_loom_midi()
    tosc.apc_note(81, 127)  # Stop All Clips clears G4 & disarms
    assert tosc.drain_loom_midi() == [[0x81, 67, 0]]
    tosc.drain_loom_sysex()

    # Scale Snap sibling lighting (Idea A): enable COND diatonic on T2 + SNAP=1 (C major), press C#4 (61) ->
    # C#4 snaps to C4, so BOTH C4 (white) and C#4 (black) must light up on the FM-1 keyboard!
    tosc.key_note(61, 100)
    _, out_snap = sess.sync(
        ["param 2 brain 1", "param 9 x1 1"],
        wait_ms=120,
        post_host_cmds=["leds"],
        forward_midi=True,
    )
    tosc.key_note(61, 0)
    _, out_snap_rel = sess.sync(wait_ms=100, post_host_cmds=["leds"], forward_midi=True)
    ws, bs, wns, bns, lns = parse_lit_keys(out_snap)
    assert wns >= 1 and bns >= 1 and (wns + bns) >= 2, (
        f"Expected BOTH C4 (white) AND C#4 (black) lit under COND+snap, got {lns}"
    )
    _, _, wnr, bnr, lnr = parse_lit_keys(out_snap_rel)
    assert wnr == 0 and bnr == 0, f"Expected 0 keys lit after C#4 release, got {lnr}"
    print(f"  [PASS] R10: Piano keys jump to Edit (Engine), mirror onto FM-1 keyboard LEDs, and light COND+snap sibling keys ({lns.strip()})")


def main():
    assert os.path.exists(HOST_BIN), f"Missing {HOST_BIN}"
    assert os.path.exists(TOSC_PATH), f"Missing {TOSC_PATH}"
    print(f"Testing {TOSC_PATH} in strict TouchOSC Lua 5.1 sandbox against {HOST_BIN}...")
    tosc, sess = test_r1_r9_transport_unison_and_white_softkeys()
    test_r4_r5_r8_r12_scenes_create_delete_and_pagination(tosc, sess)
    test_r2_r3_r4_r5_pattern_selector(tosc, sess)
    test_r11_solo_mute_red_meters_and_drums_short_release(tosc, sess)
    test_r6_r7_drum_seq_persist_color_avg_playhead_and_exit(tosc, sess)
    test_r13_r14_quantized_knobs_and_free_arrows(tosc, sess)
    test_r10_piano_keys_edit_jump_fm1_leds_and_snap_siblings(tosc, sess)
    print("ALL 14 TOUCHOSC v0.9 + LIVE FIRMWARE REQUIREMENTS PASSED!")


if __name__ == "__main__":
    main()
