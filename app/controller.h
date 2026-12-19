/* SPDX-License-Identifier: MPL-2.0 */
/* LOOM Control Protocol (LCP v1) — bidirectional SysEx controller link over BLE MIDI and USB MIDI.
 *
 * Wire framing (strictly 7-bit payload bytes, no channel or CC collisions):
 *   F0 7D 4C 50 <ver=01> <msg> [<payload...>] F7
 *
 *   4C 50 ("LP") avoids colliding with fm1-base's USB remote_frame() ("LC" = 7D 4C 43) and
 *   LOOM-8's sample/perf SysEx ("FL" = 7D 46 4C).
 *   0x01..0x3F  Controller -> FM-1 commands
 *   0x40..0x7F  FM-1 -> Controller replies & state notifications
 *
 * Completely silent until a controller sends HELLO. Keeps normal MIDI, sample SysEx (7D 46 4C),
 * fm1-base remote/debug SysEx (7D 4C 43/47/48/53/57), and project storage (PROJ_FORMAT 38) unchanged. */
#pragma once
#include <stdint.h>

#define LCP_HDR0 0x7Du
#define LCP_HDR1 0x4Cu  /* 'L' */
#define LCP_HDR2 0x50u  /* 'P' ("LP" — unified across USB MIDI and BLE MIDI) */
#define LCP_VER  0x01u

/* Capability / subscription bits (14-bit, sent in HELLO and HELLO_REPLY) */
#define LCP_CAP_STATE     (1u << 0)  /* live state delta notifications */
#define LCP_CAP_METERS    (1u << 1)  /* 8-track real post-fader audio meter stream */
#define LCP_CAP_DRUM_HITS (1u << 2)  /* remote kit drum hit bitmask notifications */
#define LCP_CAP_AUTO_SNAP (1u << 3)  /* HELLO automatically starts a full snapshot */
#define LCP_CAP_PATSONG   (1u << 4)  /* pattern & song progress notifications */
#define LCP_CAP_SHIFT_PRM (1u << 5)  /* firmware exposes Shift-layer params (8..15) */
#define LCP_CAP_PRESETCAT (1u << 6)  /* firmware supports GET_PRESETS / PRESET_LOAD */
#define LCP_CAP_ALL       0x7Fu

/* Controller -> Firmware commands (0x01..0x3F) */
enum {
    LCP_CMD_HELLO            = 0x01,  /* req, caps_lo, caps_hi, meter_ms */
    LCP_CMD_GET_STATE        = 0x02,  /* req, sections (0x7F = all) */
    LCP_CMD_SELECT_TRACK     = 0x03,  /* req, trk (0..7 or 0..AUX_MOD) */
    LCP_CMD_PRESET_STEP      = 0x04,  /* req, trk (0..7 or 0x7F=active), dir (signed 7-bit) */
    LCP_CMD_PRESET_LOAD      = 0x05,  /* req, trk, kind (1..4), id_lo, id_hi */
    LCP_CMD_GET_PRESETS      = 0x06,  /* req, kind (1..4), eng (or 0x7F), from_lo, from_hi, count */
    LCP_CMD_PARAM_DELTA      = 0x07,  /* req, trk (or 0x7F), pid (0..15), delta (signed 7-bit) */
    LCP_CMD_PARAM_SET        = 0x08,  /* req, trk (or 0x7F), pid (0..15), val_lo, val_hi */
    LCP_CMD_SCENE_SELECT     = 0x09,  /* req, scene (0..31), flags (bit0=create, bit1=now) */
    LCP_CMD_SCENE_CREATE     = 0x0A,  /* req, scene (0..31), flags (bit0=switch) */
    LCP_CMD_SCENE_PAGE       = 0x0B,  /* req, page (0, 1, or 0x7F=toggle) */
    LCP_CMD_TRANSPORT_SET    = 0x0C,  /* req, mode (0=stop,1=play,2=cont,3=song,4=toggle) */
    LCP_CMD_RECORD_SET       = 0x0D,  /* req, mode (0=off,1=live,2=step_arm,3=toggle) */
    LCP_CMD_PANIC            = 0x0E,  /* req */
    LCP_CMD_TEMPO_SET        = 0x0F,  /* req, bpm_x10_lo, bpm_x10_hi */
    LCP_CMD_MUTE_SET         = 0x10,  /* req, kind (0=note,1=mix,2=solo,3=knote,4=kmix), trk, sub, val */
    LCP_CMD_PATTERN_SELECT   = 0x11,  /* req, trk (0..7), pat (0..7) */
    LCP_CMD_SONG_SLOT_SELECT = 0x12,  /* req, slot (0..63) */
    LCP_CMD_BYE              = 0x13,  /* req */
    LCP_CMD_DRUM_STEPS_GET   = 0x14,  /* req, trk (0..7), sound (0..10 or 0x7F=all), page (0..15) */
    LCP_CMD_DRUM_STEP_TOGGLE = 0x15,  /* req, trk (0..7), sound (0..10), step_lo, step_hi */
    LCP_CMD_SCENE_CLEAR      = 0x16,  /* req, scene (0..31) */
    LCP_CMD_PATTERN_CLEAR    = 0x17,  /* req, trk (0..7 or 0x7F), pat (0..7) */
    LCP_CMD_UI_NAV           = 0x18,  /* req, op (0=B_SEL,1=next,2=prev,3=HOME,4=GLO,5=ARP,6=EDIT,7=SEQ,8=rec_on,9=rec_off,10=mv_l,11=mv_r,12=eng+,13=eng-) */
    LCP_CMD_PATTERN_CLONE    = 0x19,  /* req, trk (0..7 or 0x7F), src_pat (0..7), dst_pat (0..7)[, flags] */
    LCP_CMD_TRACK_STEPS_GET  = 0x1A,  /* req, trk (0..9 or 0x7F), page (0..15, 0x7F=cur bar, 0x7E=unwatch) */
    LCP_CMD_STEP_PAD         = 0x1B,  /* req, trk (0..9 or 0x7F), page (0..15 or 0x7F), step (0..15), down (0/1) */
    LCP_CMD_BRAIN_KEY        = 0x1C   /* req, note (1..127), on (0/1) — Conductor chord/degree key (+ hear link) */
};

/* Firmware -> Controller replies & state notifications (0x40..0x7F) */
enum {
    LCP_MSG_HELLO_REPLY      = 0x40,  /* req, ver, fw_maj, fw_min, caps_lo, caps_hi, ntrk, nscene, kit0, gen, slot, rev */
    LCP_MSG_ACK              = 0x41,  /* req, cmd, status (LCP_ERR_*), rev */
    LCP_MSG_STATE_BOUNDARY   = 0x42,  /* kind (0=begin,1=end), req, gen, slot, rev */
    LCP_MSG_TRACK_SELECTED   = 0x43,  /* rev, ui_trk, inst_trk, dsound */
    LCP_MSG_TRACK_INFO       = 0x44,  /* rev, trk, ch, midi_out, eng, kslot, r7, g7, b7, pkind, pid_lo, pid_hi, nlen, name... */
    LCP_MSG_PARAM_DESC       = 0x45,  /* rev, trk, pid, pflags, lo2, hi2, val2, nlen, name..., tlen, txt... */
    LCP_MSG_PARAM_STATE      = 0x46,  /* rev, trk, pid, pflags, val2, live2, tlen, txt... */
    LCP_MSG_SCENE_MASK       = 0x47,  /* rev, m0, m1, m2, m3, m4 (32-bit mask in 5x7b, LSB first) */
    LCP_MSG_SCENE_STATE      = 0x48,  /* rev, active, cued (0x7F=none), policy, page */
    LCP_MSG_TRANSPORT_STATE  = 0x49,  /* rev, play, rec, rmode, cin, clk, song_on, bpm_lo, bpm_hi */
    LCP_MSG_MUTE_STATE       = 0x4A,  /* rev, nlo, nhi, slo, shi, mx0, mx1, mx2, kmlo, kmhi, kxlo, kxhi */
    LCP_MSG_TRACK_METERS     = 0x4B,  /* seq7, p0..p7 (0..127 logarithmic -48..+6 dB) */
    LCP_MSG_DRUM_HITS        = 0x4C,  /* trk, mask_lo, mask_hi (11-bit kit hit mask) */
    LCP_MSG_PRESET_LIST      = 0x4D,  /* req, kind, total_lo, total_hi, from_lo, from_hi, count, entries... */
    LCP_MSG_PATTERN_STATE    = 0x4E,  /* rev, p0..p7, c0..c7 (0x7F=no cue), u0..u9 (64-bit pat-used mask) */
    LCP_MSG_SONG_STATE       = 0x4F,  /* rev, len, loop, song_on, pos, rep, slot_scene */
    LCP_MSG_DRUM_STEPS       = 0x50,  /* rev, trk, sound (0..10 or 0x7F=all 11x3B), page, len2, mask... */
    LCP_MSG_PLAYHEAD         = 0x51,  /* trk, step_lo, step_hi (0x7F,0x7F=stopped) */
    LCP_MSG_TRACK_STEPS      = 0x52   /* rev, trk, page, len2, step_m3, tail_m3, held_m3 */
};

/* ACK / ERROR status codes */
enum {
    LCP_ERR_OK     = 0,
    LCP_ERR_RANGE  = 1,
    LCP_ERR_UNSUP  = 2,
    LCP_ERR_STATE  = 3,
    LCP_ERR_EMPTY  = 4,
    LCP_ERR_FORMAT = 5
};

/* Logical parameter IDs (stable external API aligned 1:1 with FM-1 4-knob pages) */
enum {
    /* Row 1: FX > Sends (P_SENDS) */
    LCP_P_SEND1  = 0,  /* fx I */
    LCP_P_SEND2  = 1,  /* fx II */
    LCP_P_PAN    = 2,  /* pan */
    LCP_P_LEVEL  = 3,  /* level */
    /* Row 2: ENV > Envelope (P_ENV / kit P_ENV2) */
    LCP_P_ENV1   = 4,  /* attack / kit delay */
    LCP_P_ENV2   = 5,  /* decay / kit attack */
    LCP_P_ENV3   = 6,  /* sustain / kit random */
    LCP_P_ENV4   = 7,  /* release / kit length */
    /* Shift Row 1: LFO (P_LFO) */
    LCP_P_LTYPE  = 8,  /* shape */
    LCP_P_LSPEED = 9,  /* speed */
    LCP_P_LAMT   = 10, /* depth */
    LCP_P_LDEST  = 11, /* dest */
    /* Shift Row 2: ENV > Filter (P_FILTER / kit P_KITF) */
    LCP_P_CUT    = 12, /* cutoff / kit lo cut */
    LCP_P_RES    = 13, /* reso / kit comp */
    LCP_P_FENV   = 14, /* env / kit drive */
    LCP_P_KTRK   = 15, /* keytrack / kit hi cut */
    LCP_NPARAM   = 16
};

/* Parameter descriptor flags */
#define LCP_PF_AVAIL    (1u << 0)  /* control is active for this engine/track */
#define LCP_PF_REL_ONLY (1u << 1)  /* offset-only (e.g. kit-wide FX sends; no single scalar value) */
#define LCP_PF_BIPOLAR  (1u << 2)  /* center-zero control (pan, bipolar amount, etc.) */
#define LCP_PF_LIVE     (1u << 3)  /* live parameter lock / automation currently active */
#define LCP_PF_INACTIVE (1u << 4)  /* parameter exists but module currently off (e.g. insert slot off) */

/* Preset / kit identity kinds */
enum {
    LCP_PK_UNKNOWN = 0,
    LCP_PK_FACTORY = 1,
    LCP_PK_USER    = 2,
    LCP_PK_FKIT    = 3,
    LCP_PK_UKIT    = 4
};
#define LCP_PK_EDITED (1u << 3)  /* OR'd into pkind when track sound was edited after load */

/* Sentinel values */
#define LCP_NONE_7  0x7Fu
#define LCP_NONE_14 0x3FFFu

/* Hooks called from app.c / pages.c / ui.c / midicc.c / project.c */
static void ctl_init(void);
static void ctl_proj_changed(void);
static void ctl_midi_pkt(uint32_t pkt);
static int  ctl_sysex(const uint8_t *p, uint32_t n);
static void ctl_ext_note(int trk, int raw_note, int on);
static uint32_t ctl_ext_keys_mask(int trk);
static int  ctl_rec_held(void);
static void ctl_frame(void);
