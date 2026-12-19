/* SPDX-License-Identifier: MPL-2.0 */
/* LOOM Control Protocol (LCP v1) firmware module (controller.h).
 *
 * Compact unified pack-compare-emit design: each state section has ONE packer used by both
 * initial snapshots and live delta detection, keeping flash and RAM footprint minimal.
 *
 * Memory placement:
 *   - ctl main-loop state + RX buffer + delta cache + ctl_ble_q[32] in SRAM .bss (~360 B total;
 *     keeps NOINIT/.spare, .cache_ram (2-way 8192 B), and SRAM pool headroom within upstream budgets). */

/* ---- BLE SysEx TX stream (plat_ble_stream: lock-free single-producer ring) ---- */
#define CTL_BQ 32u                                     /* 32 USB-MIDI packets = 96 SysEx bytes (128 B) */
static uint32_t ctl_ble_q[CTL_BQ];
static volatile uint32_t ctl_ble_w, ctl_ble_r;
static uint8_t ctl_ble_ok;

static int ctl_ble_peek(uint32_t *pkt)
{
    uint32_t r = ctl_ble_r;
    if (r == ctl_ble_w)
        return 0;
    *pkt = ctl_ble_q[r & (CTL_BQ - 1u)];
    return 1;
}
static void ctl_ble_pop(void)
{
    if (ctl_ble_r != ctl_ble_w)
        ctl_ble_r++;
}
static int ctl_ble_mid(void)
{
    uint32_t r = ctl_ble_r;
    return r != ctl_ble_w && ((ctl_ble_q[r & (CTL_BQ - 1u)] >> 8) & 0xFFu) != 0xF0u;
}
static const struct plat_ble_stream CTL_BLE_STREAM = {ctl_ble_peek, ctl_ble_pop, ctl_ble_mid};

static void ctl_ble_push(const uint8_t *f, uint32_t n)
{
    uint32_t np = (n + 2u) / 3u, w = ctl_ble_w, i = 0, k = 0;
    if (np > CTL_BQ - (w - ctl_ble_r))
        return;
    while (i < n) {
        uint32_t rem = n - i, cin = rem > 3u ? 4u : 4u + rem;
        uint32_t b0 = f[i], b1 = rem > 1u ? f[i + 1u] : 0u, b2 = rem > 2u ? f[i + 2u] : 0u;
        i += rem > 3u ? 3u : rem;
        ctl_ble_q[(w + k++) & (CTL_BQ - 1u)] = cin | b0 << 8 | b1 << 16 | b2 << 24;
    }
    __asm__ volatile("" ::: "memory");
    ctl_ble_w = w + np;
}

/* ---- Main-loop session, RX buffer, snapshot cursor and wire-byte delta cache ---- */
#define CTL_RX_MAX 16u
#define CTL_CAPS_SUP (LCP_CAP_STATE | LCP_CAP_METERS | LCP_CAP_DRUM_HITS | LCP_CAP_AUTO_SNAP | LCP_CAP_SHIFT_PRM | LCP_CAP_PATSONG)
#define CTL_PM(p) (1u << (p))

enum {
    SNAP_IDLE = 0,
    SNAP_BEGIN,
    SNAP_TRK0,
    SNAP_SEL = SNAP_TRK0 + NTRK,
    SNAP_SCENES,
    SNAP_TRANS,
    SNAP_MUTES,
    SNAP_PAT,
    SNAP_PRM0,
    SNAP_END = SNAP_PRM0 + LCP_NPARAM
};

static struct {
    uint32_t usb_sess, usb_stall_t, meter_send_t, ext_notes[4];
    uint16_t c_trk_h[NTRK], usb_q_last, c_pat_h, dw_h, tw_h, step_t, last_ph;
    uint8_t ports, caps, rev, proj_gen, seen_gen;
    uint8_t meter_ms, meter_seq, edited;
    uint8_t rx[CTL_RX_MAX], rx_n, rx_on;
    uint8_t snap_stage, snap_req, snap_sec, snap_to;
    uint8_t hello_pend, hello_req;
    uint8_t c_sel[4], c_smask[5], c_scene[5], c_trans[8], c_mute[11];
    uint8_t c_pdesc[LCP_NPARAM], c_pval[LCP_NPARAM], c_plive[LCP_NPARAM], c_pflags[LCP_NPARAM];
    uint8_t mpeak[NTRK], msent[NTRK];
    uint8_t ext_trk, dw_trk, dw_pg, tw_trk, tw_pg, flags;
} ctl;
#define CTL_F_REC_HOLD 1u
#define CTL_F_STEP_HLD 2u

static int ctl_rec_held(void) { return ctl.ports && (ctl.flags & CTL_F_REC_HOLD); }

static void ctl_clear_remote_holds(void)
{
    ctl.flags &= (uint8_t)~CTL_F_REC_HOLD;
    if (ctl.flags & CTL_F_STEP_HLD) {
        ui.held = 0;
        smv.keys = 0;
        smv.on &= smv.rot;
        ui.lockpg = ui.trickpg = 0;
        ctl.flags &= (uint8_t)~CTL_F_STEP_HLD;
    }
}

#define CTL_USB_STALL_MS 600u

static int ctl_usb_dead(uint32_t now)
{
    if (!plat_usb_alive() || plat_usb_session() != ctl.usb_sess)
        return 1;
    uint32_t q = plat_sysex_queued();
    if (q == 0u || q < (uint32_t)ctl.usb_q_last) {
        ctl.usb_stall_t = now;
        ctl.usb_q_last = (uint16_t)q;
        return 0;
    }
    ctl.usb_q_last = (uint16_t)q;
    return now - ctl.usb_stall_t >= CTL_USB_STALL_MS;
}

static void ctl_clear_ext_notes(int release_brain)
{
    if (release_brain && ctl.ext_trk == AUX_BRAIN) {
        for (int w = 0; w < 4; w++) {
            uint32_t bits = ctl.ext_notes[w];
            while (bits) {
                int n = (w << 5) + __builtin_ctz(bits);
                bits &= bits - 1u;
                engine_brain_key(n, 0);
                chord_del(n);
            }
        }
    }
    memset(ctl.ext_notes, 0, sizeof ctl.ext_notes);
}

static void ctl_drop_port(uint32_t port)
{
    ctl.ports &= (uint8_t)~port;
    ctl.hello_pend &= (uint8_t)~port;
    ctl.snap_to &= (uint8_t)~port;
    if (port & TO_BLE_HOST)
        ctl_ble_r = ctl_ble_w;
    if (!ctl.ports) {
        ctl.tw_trk = 0;
        ctl_clear_remote_holds();
        ctl_clear_ext_notes(1);
    }
}

/* ---- Core framing & tiny shared helpers ---- */
static uint8_t *ctl_p14(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v & 0x7Fu);
    p[1] = (uint8_t)((v >> 7) & 0x7Fu);
    return p + 2;
}

static uint32_t ctl_u14(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 7);
}

static int ctl_trk(uint8_t x)
{
    int t = x == LCP_NONE_7 ? inst_trk() : (int)x;
    return (unsigned)t < NTRK ? t : -1;
}

static int ctl_seqt(uint8_t x)
{
    int t = x == LCP_NONE_7 ? (is_seqt(sel_trk()) && !mod_sel() ? sel_trk() : inst_trk()) : (int)x;
    return (unsigned)t < NSEQT ? t : -1;
}

static int ctl_kit_trk(int pref)
{
    if (pref >= 0 && is_drum(pref))
        return pref;
    for (int t = 0; t < NTRK; t++)
        if (is_drum(t))
            return t;
    return -1;
}

static uint8_t ctl_pk_q(uint32_t pk)
{
    if (pk <= 64u)
        return 0u;
    int msb = 31 - __builtin_clz(pk);
    int l = ((msb - 6) << 4) | (int)((pk >> (msb - 4)) & 15u);
    uint32_t q = 1u + ((uint32_t)l * 113u >> 7);
    return (uint8_t)(q > 127u ? 127u : q);
}

static int ctl_tx_room(uint32_t to, uint32_t bytes)
{
    if ((to & TO_USB) && plat_sysex_room() < bytes)
        return 0;
    if ((to & TO_BLE_HOST) && ctl_ble_ok && CTL_BQ - (ctl_ble_w - ctl_ble_r) < (bytes + 2u) / 3u)
        return 0;
    return 1;
}

static void ctl_emit(uint32_t to, uint8_t msg, const uint8_t *body, uint32_t n, int with_rev)
{
    uint32_t k = 6u;
    rp.b[0] = 0xF0u; rp.b[1] = LCP_HDR0; rp.b[2] = LCP_HDR1; rp.b[3] = LCP_HDR2;
    rp.b[4] = LCP_VER; rp.b[5] = msg;
    if (with_rev)
        rp.b[k++] = ctl.rev;
    for (uint32_t i = 0; i < n; i++)
        rp.b[k++] = body[i] & 0x7Fu;
    rp.b[k++] = 0xF7u;
    if ((to & TO_USB) && plat_sysex_room() >= k)
        plat_sysex_send(rp.b, k);
    if (to & TO_BLE_HOST) {
        if (ctl_ble_ok)
            ctl_ble_push(rp.b, k);
#ifdef PLAT_HOST
        else
            plat_sysex_send(rp.b, k);
#endif
    }
}

static void ctl_emit_hello_reply(uint32_t to, uint8_t req)
{
    int kt = ctl_kit_trk(inst_trk());
    uint8_t kn0 = kt >= 0 ? (uint8_t)(kit_note0(proj.trk[kt].par) & 0x7Fu) : KIT_NOTE0;
    uint8_t rep[12] = {req, LCP_VER, 0u, 39u, CTL_CAPS_SUP & 0x7Fu, CTL_CAPS_SUP >> 7,
                       NTRK, NSCENE, kn0, ctl.proj_gen, proj_slot < NPROJ ? proj_slot : LCP_NONE_7, ctl.rev};
    ctl_emit(to, LCP_MSG_HELLO_REPLY, rep, 12u, 0);
}

static int ctl_diff_emit(uint32_t to, uint8_t msg, const uint8_t *cur, uint8_t *cache, uint32_t n, int force)
{
    if (!force && memcmp(cur, cache, n) == 0)
        return 0;
    if (!ctl_tx_room(to, n + 8u))
        return 0;
    memcpy(cache, cur, n);
    if (!force)
        ctl.rev = (uint8_t)((ctl.rev + 1u) & 0x7Fu);
    ctl_emit(to, msg, cur, n, 1);
    return 1;
}

static uint32_t ctl_put_str(uint8_t *dst, const char *s, uint32_t max)
{
    uint32_t n = 0;
    if (s)
        while (n < max && s[n]) {
            uint8_t c = (uint8_t)s[n] & 0x7Fu;
            dst[++n] = c >= 0x20u ? c : ' ';
        }
    dst[0] = (uint8_t)n;
    return 1u + n;
}

/* ---- Screen-mirrored Row 2 policy & logical parameter resolution ---- */
#define CTL_NO_MIRROR_LO (CTL_PM(P_SENDS) | CTL_PM(P_ARRANGE) | CTL_PM(P_SONG) | CTL_PM(P_MIX))

static int ctl_r2_mirror(void)
{
    uint8_t p = ui.page;
    if (rec_settings())
        return 1;
    if (lst.open || ui.ask)
        return 0;
    if (ui.lockpg || ui.trickpg || (steps_page(p) && ui.held))
        return 1;
    if (p >= P_SETUP && p <= P_STATUS)
        return 0;
    return p >= 32u || !((CTL_NO_MIRROR_LO >> p) & 1u);
}

/* Map internal PAGE_NAME enum to stable LCP v1 wire page IDs (P_EUC=38, Record Settings=39, Held Step=40) */
static uint8_t ctl_wire_page(uint8_t p)
{
    return p < P_EUC ? p : p == P_EUC ? 38u : (uint8_t)(p - 1u);
}

static uint8_t ctl_r2_page(int trk)
{
    if (rec_settings())
        return 39u;
    if (step_held())
        return 40u;
    return ctl_wire_page(ctl_r2_mirror() ? ui.page : is_midi(trk) ? P_SUB : P_ENV);
}

/* Row 1 = FX > Sends (P_SENDS); Row 2 = screen-mirrored or ENV; Shift Row 1 = LFO; Shift Row 2 = Filter */
static const uint8_t CTL_SYN_TP[LCP_NPARAM] = {
    TP_SEND1, TP_SEND2, TP_PAN, TP_LEVEL,
    TP_A, TP_D, TP_S, TP_R,
    TP_LTYPE, TP_LSPEED, TP_LAMT, TP_LDEST,
    TP_CUT, TP_RES, TP_FENV, TP_KTRK
};

typedef struct {
    int tp;
    uint8_t flags, mirrored;
    uint16_t lo, hi, val;
    int16_t live;
    const char *name;
    char txt[24];
} ctl_pdesc_t;

static void ctl_param_resolve(int trk, int pid, ctl_pdesc_t *o)
{
    const uint8_t *par = proj.trk[trk].par;
    int eng = par[TP_ENGINE];
    memset(o, 0, sizeof *o);
    o->tp = -1; o->live = -1; o->name = "-"; o->txt[0] = '-';
    if ((unsigned)trk >= NTRK || (unsigned)pid >= LCP_NPARAM)
        return;

    /* Row 2 (PIDs 4..7): mirror current FM-1 screen page when on a sound/FX/master knob page */
    if ((unsigned)(pid - 4) < 4u && trk == inst_trk() && ctl_r2_mirror()) {
        knob_t kb[4];
        page_knobs(kb);
        const knob_t *kn = &kb[pid - 4];
        o->mirrored = 1;
        if (!kn->name || kn->name[0] == '-')
            return;
        o->flags = (uint8_t)(LCP_PF_AVAIL | (kn->ctr ? LCP_PF_BIPOLAR : 0u));
        if (kn->max > 0) {
            int32_t mx = kn->max > 16382 ? 16382 : kn->max;
            int32_t nv = kn->num < 0 ? 0 : (kn->num > mx ? mx : kn->num);
            o->hi = (uint16_t)mx;
            o->val = (uint16_t)nv;
            if (kn->live >= 0) {
                o->live = (int16_t)(kn->live > mx ? mx : kn->live);
                o->flags |= LCP_PF_LIVE;
            }
        }
        o->name = kn->name;
        s_cat(o->txt, kn->val[0] ? kn->val : "-");
        return;
    }

    if (eng == EG_MIDI) {
        if (pid >= 12)
            return;
        o->tp = pid < 4 ? TP_E1 + pid : pid < 8 ? TP_X1 + pid - 4 : CTL_SYN_TP[pid];
    } else if (eng == EG_DRUMLINE && pid < 2) {
        o->tp = TP_DRUM(ui.dsound % DL_NSOUND, DP_SEND1 + pid);
    } else if (eng == EG_DRUMLINE && pid >= 4 && pid < 8) {
        o->tp = TP_DRUM(ui.dsound % DL_NSOUND, DP_ATTACK + pid - 4);
    } else {
        o->tp = CTL_SYN_TP[pid];
    }

    const tp_info_t *in = tp_info_par(o->tp, par);
    if (!in || in->name[0] == '-') { o->tp = -1; return; }
    o->flags = LCP_PF_AVAIL;
    if (in->kind == PK_BIP || in->kind == PK_BIPST || in->kind == PK_CENT || o->tp == TP_PAN)
        o->flags |= LCP_PF_BIPOLAR;
    o->lo = in->lo; o->hi = in->hi; o->val = par[o->tp];
    o->live = (int16_t)engine_live(trk, o->tp);
    if (o->live >= 0) o->flags |= LCP_PF_LIVE;
    o->name = in->name;
    char num[16] = {0}, unit[8] = {0};
    tp_text_par(o->tp, (int)o->val, par, num, unit);
    char *e = s_cat(o->txt, num);
    if (unit[0]) s_cat(s_cat(e, " "), unit);
}

static int ctl_sync_param(uint32_t to, int trk, int pid, int mode)
{
    ctl_pdesc_t d;
    uint8_t b[44];
    ctl_param_resolve(trk, pid, &d);
    uint32_t dh32 = hash_s(hash_u(2166136261u, (uint32_t)(d.flags & ~LCP_PF_LIVE) | (uint32_t)d.lo << 8 | (uint32_t)d.hi << 16), d.name);
    uint8_t dh = (uint8_t)(dh32 ^ (dh32 >> 8) ^ (dh32 >> 16));
    uint32_t vh32 = hash_s(hash_u(2166136261u, d.val), d.txt);
    uint8_t vh = (uint8_t)(vh32 ^ (vh32 >> 8) ^ (vh32 >> 16));
    uint8_t lv = d.live >= 0 ? (uint8_t)(d.live & 0xFEu) : 0xFFu;
    int desc = mode == 1 || (mode == 0 && dh != ctl.c_pdesc[pid]);
    if (mode == 0 && !desc && vh == ctl.c_pval[pid] && lv == ctl.c_plive[pid] && d.flags == ctl.c_pflags[pid])
        return 0;
    if (!ctl_tx_room(to, 44u))
        return 0;
    if (mode != 1)
        ctl.rev = (uint8_t)((ctl.rev + 1u) & 0x7Fu);
    b[0] = (uint8_t)trk; b[1] = (uint8_t)pid; b[2] = d.flags;
    uint8_t *p = b + 3;
    if (desc) {
        p = ctl_p14(ctl_p14(ctl_p14(p, d.lo), d.hi), d.val);
        p += ctl_put_str(p, d.name, 10u);
    } else {
        p = ctl_p14(ctl_p14(p, d.val), d.live >= 0 ? (uint32_t)d.live : LCP_NONE_14);
    }
    p += ctl_put_str(p, d.txt, 14u);
    ctl_emit(to, desc ? LCP_MSG_PARAM_DESC : LCP_MSG_PARAM_STATE, b, (uint32_t)(p - b), 1);
    if (trk == inst_trk()) {
        ctl.c_pdesc[pid] = dh; ctl.c_pval[pid] = vh; ctl.c_plive[pid] = lv; ctl.c_pflags[pid] = d.flags;
    }
    return 1;
}

/* ---- Unified section packers (shared by snapshot and delta collector) ---- */
static void ctl_sync_track(uint32_t to, int t, int force)
{
    const uint8_t *par = proj.trk[t].par;
    uint16_t ink = trk_ink(t);
    uint8_t b[30];
    int ks = kit_slot(t), eng = par[TP_ENGINE];
    const char *nm = proj.trk[t].name;
    uint32_t h = hash_u(2166136261u, (uint32_t)tp_midi_ch(par, t) | (uint32_t)(par[TP_CHAN] & 1u) << 4 |
                                     (uint32_t)eng << 5 | (uint32_t)(ks + 1) << 10 |
                                     (uint32_t)(ctl.edited >> t & 1u) << 15 | (uint32_t)ink << 16);
    for (int i = 0; i < NAME_LEN && nm[i]; i++)
        h = hash_u(h, (uint8_t)nm[i]);
    uint16_t h16 = (uint16_t)(h ^ (h >> 16));
    if ((!force && h16 == ctl.c_trk_h[t]) || !ctl_tx_room(to, 36u))
        return;
    ctl.c_trk_h[t] = h16;
    if (!force)
        ctl.rev = (uint8_t)((ctl.rev + 1u) & 0x7Fu);
    uint32_t r5 = ink >> 11, g6 = (ink >> 5) & 63u, b5 = ink & 31u;
    b[0] = (uint8_t)t; b[1] = (uint8_t)tp_midi_ch(par, t); b[2] = par[TP_CHAN] & 1u;
    b[3] = (uint8_t)eng; b[4] = ks >= 0 ? (uint8_t)ks : LCP_NONE_7;
    b[5] = (uint8_t)((r5 << 2) | (r5 >> 3));
    b[6] = (uint8_t)((g6 << 1) | (g6 >> 5));
    b[7] = (uint8_t)((b5 << 2) | (b5 >> 3));
    b[8] = (ctl.edited >> t & 1u) ? LCP_PK_EDITED : 0u;
    b[9] = 0x7Fu; b[10] = 0x7Fu;
    uint32_t n = 11u + ctl_put_str(b + 11, nm, NAME_LEN);
    ctl_emit(to, LCP_MSG_TRACK_INFO, b, n, 1);
}

static void ctl_sync_sel(uint32_t to, int force)
{
    int it = inst_trk();
    uint8_t cur[4] = {proj.trk_sel, (uint8_t)it, (uint8_t)(ui.dsound % DL_NSOUND), ctl_r2_page(it)};
    int ui_chg = !force && cur[0] != ctl.c_sel[0];
    int inst_chg = !force && cur[1] != ctl.c_sel[1];
    int ds_chg = !force && cur[2] != ctl.c_sel[2];
    int pg_chg = !force && cur[3] != ctl.c_sel[3];
    if (ctl_diff_emit(to, LCP_MSG_TRACK_SELECTED, cur, ctl.c_sel, 4u, force)) {
        if (inst_chg)
            for (int p = 0; p < LCP_NPARAM; p++) ctl.c_pdesc[p] ^= 0xFFu;
        else {
            if (ds_chg) {
                ctl.c_pdesc[0] ^= 0xFFu; ctl.c_pdesc[1] ^= 0xFFu;
                for (int p = 4; p < 8; p++) ctl.c_pdesc[p] ^= 0xFFu;
            }
            if (pg_chg || ui_chg)
                for (int p = 4; p < 8; p++) ctl.c_pdesc[p] ^= 0xFFu;
        }
    }
}

static void ctl_sync_scenes(uint32_t to, int force)
{
    uint32_t m = 0;
    uint8_t mb[5];
    for (int s = 0; s < NSCENE; s++)
        if (pats.scene[s].used) m |= 1u << s;
    for (int i = 0; i < 5; i++)
        mb[i] = (uint8_t)((m >> (7 * i)) & 0x7Fu);
    ctl_diff_emit(to, LCP_MSG_SCENE_MASK, mb, ctl.c_smask, 5u, force);
    uint8_t cur[5] = {(uint8_t)cur_scene(), seq.cue < NSCENE ? seq.cue : LCP_NONE_7,
                      (proj.rsv[2] & SCENES_AT_END) ? 1u : 0u, ui.scene_pg & 1u, (uint8_t)theme_ix()};
    ctl_diff_emit(to, LCP_MSG_SCENE_STATE, cur, ctl.c_scene, 5u, force);
}

static void ctl_sync_trans(uint32_t to, int force)
{
    uint8_t rec = (seq.count_in || seq.rec_wait) ? 2u : seq.rec ? (ui.rec_latched ? 4u : 3u) : (ui.rec_armed && !playing()) ? 1u : 0u;
    uint32_t bpm = seq.ext && seq.ext_lock ? (uint32_t)(seq.ext_bpm * 10.0f + 0.5f) : proj.tempo_x10;
    uint8_t cur[8] = {
        (uint8_t)(playing() ? 1u : (seq.clock == SEQ_CLK_RECEIVE && seq.ext ? 2u : 0u)),
        rec, (uint8_t)rec_mode(),
        (uint8_t)((seq.count_in & 0x0Fu) | ((uint32_t)count_in() << 4)),
        (uint8_t)(seq.clock | (seq.ext ? 4u : 0u) | (seq.ext_lock ? 8u : 0u)),
        seq.song_on ? 1u : 0u, 0u, 0u
    };
    ctl_p14(cur + 6, bpm);
    ctl_diff_emit(to, LCP_MSG_TRANSPORT_STATE, cur, ctl.c_trans, 8u, force);
}

static void ctl_sync_mutes(uint32_t to, int force)
{
    int kt = ctl_kit_trk(-1), ks = kt >= 0 ? kit_slot(kt) : -1;
    uint16_t km = ks >= 0 ? (seq.kmute[ks] & KIT_ALL) : 0u;
    uint16_t kx = kt >= 0 ? ((uint16_t)mix_keys(kt) & KIT_ALL) : 0u;
    uint8_t cur[11];
    uint8_t *p = ctl_p14(ctl_p14(cur, seq.mute & 0x3FFu), ui.solo & 0xFFu);
    for (int g = 0; g < 3; g++) {
        int i = g * 3;
        *p++ = (uint8_t)((proj.mixm[i] % 3u) | (proj.mixm[i + 1] % 3u) << 2 |
                         (i + 2 < NTRK ? (proj.mixm[i + 2] % 3u) << 4 : 0u));
    }
    ctl_p14(ctl_p14(p, km), kx);
    ctl_diff_emit(to, LCP_MSG_MUTE_STATE, cur, ctl.c_mute, 11u, force);
}

static int ctl_pat_used(int t, int p)
{
    const tpat_t *tp = &pats.pat[t][p];
    int len = tp_len(tp);
    for (int q = 0; q < NQUART; q++)
        if (tp->pg[q]) {
            int s0 = q * PAGE_STEPS, s1 = s0 + PAGE_STEPS;
            if (s1 > len) s1 = len;
            for (int s = s0; s < s1; s++)
                if (!step_empty(pat_st(&pats, tp, s)))
                    return 1;
        }
    return 0;
}

static void ctl_sync_pats(uint32_t to, int force)
{
    uint8_t pcur[26];
    memset(pcur + 16, 0, 10u);
    for (int t = 0; t < NTRK; t++) {
        int none = pat_none(t);
        pcur[t] = none ? LCP_NONE_7 : (uint8_t)cur_pat(t);
        pcur[NTRK + t] = !none && playing() && seq.pcue[t] < NPATT ? seq.pcue[t] : LCP_NONE_7;
        for (int p = 0; p < NPATT; p++)
            if (ctl_pat_used(t, p)) {
                int bit = t * NPATT + p;
                pcur[16 + bit / 7] |= (uint8_t)(1u << (bit % 7));
            }
    }
    uint32_t h = 2166136261u;
    for (int i = 0; i < 26; i++)
        h = hash_u(h, pcur[i]);
    uint16_t h16 = (uint16_t)(h ^ (h >> 16));
    if ((!force && h16 == ctl.c_pat_h) || !ctl_tx_room(to, 34u))
        return;
    ctl.c_pat_h = h16;
    if (!force)
        ctl.rev = (uint8_t)((ctl.rev + 1u) & 0x7Fu);
    ctl_emit(to, LCP_MSG_PATTERN_STATE, pcur, 26u, 1);
}

static uint8_t *ctl_p16(uint8_t *p, uint16_t m)
{
    p = ctl_p14(p, m);
    *p++ = (uint8_t)((m >> 14) & 3u);
    return p;
}

static uint16_t ctl_track_page_hash(int trk, int page, uint16_t out[3], int *out_len, int *out_pg)
{
    out[0] = out[1] = out[2] = 0;
    if ((unsigned)trk >= NSEQT || pat_none(trk)) {
        if (out_len) *out_len = 0;
        if (out_pg) *out_pg = 0;
        return 0x5AA5u;
    }
    const tpat_t *tp = tpat(trk);
    int slen = shown_len(trk), plen = tp_len(tp);
    if (slen < 1) slen = 1;
    if (plen < 1) plen = 1;
    if (plen > NSTEP) plen = NSTEP;
    int max_pg = (slen - 1) / 16;
    if (page < 0) page = 0;
    if (page > max_pg) page = max_pg;
    int b0 = page * 16;
    uint16_t sm = 0, tm = 0;
    for (int i = 0; i < 16; i++) {
        int s = b0 + i;
        if (s < slen) {
            const step_t *st = pat_st(&pats, tp, s);
            int on = pl_type(trk) == PL_RAND ? step_slot_on(&pats, tp, s) : step_on(st, trk);
            if (on) sm |= (uint16_t)(1u << i);
        }
    }
    for (int s0 = 0; s0 < plen; s0++) {
        const step_t *st = pat_st(&pats, tp, s0);
        int c = step_cover(st);
        if (step_empty(st) || c < 2) continue;
        if (c > plen) c = plen;
        for (int k = 1; k < c; k++) {
            int j = ((s0 + k) % plen) - b0;
            if (j >= 0 && j < 16)
                tm |= (uint16_t)(1u << j);
        }
    }
    uint16_t hm = (trk == sel_trk() && steps_page(ui.page) && page == ui.bar) ? ui.held : 0u;
    out[0] = sm; out[1] = tm; out[2] = hm;
    if (out_len) *out_len = slen;
    if (out_pg) *out_pg = page;
    uint32_t h = hash_u(2166136261u, (uint32_t)cur_pat(trk) | (uint32_t)slen << 8 | (uint32_t)page << 20);
    h = hash_u(hash_u(hash_u(h, sm), tm), hm);
    return (uint16_t)(h ^ (h >> 16));
}

static void ctl_send_track_steps(uint32_t to, int trk, int page)
{
    uint16_t m[3];
    int len = 16, pg = 0;
    uint16_t h = ctl_track_page_hash(trk, page, m, &len, &pg);
    if (!ctl_tx_room(to, 24u))
        return;
    uint8_t b[13];
    b[0] = (uint8_t)trk; b[1] = (uint8_t)pg;
    uint8_t *p = ctl_p14(b + 2, (uint32_t)len);
    p = ctl_p16(ctl_p16(ctl_p16(p, m[0]), m[1]), m[2]);
    ctl.tw_trk = (uint8_t)(trk + 1); ctl.tw_pg = (uint8_t)pg; ctl.tw_h = h;
    ctl_emit(to, LCP_MSG_TRACK_STEPS, b, (uint32_t)(p - b), 1);
}

static uint16_t ctl_drum_page_hash(int trk, int page, uint16_t masks[NDRUM], int *out_len, int *out_pg)
{
    if (pat_none(trk)) {
        memset(masks, 0, NDRUM * sizeof *masks);
        if (out_len) *out_len = 0;
        if (out_pg) *out_pg = 0;
        return 0xA55Au;
    }
    const tpat_t *tp = tpat(trk);
    int len = tp_len(tp), max_pg = (len - 1) / 16;
    if (page < 0) page = 0;
    if (page > max_pg) page = max_pg;
    uint32_t h = hash_u(2166136261u, (uint32_t)cur_pat(trk) | (uint32_t)len << 8 | (uint32_t)page << 20);
    memset(masks, 0, NDRUM * sizeof *masks);
    for (int i = 0; i < 16; i++) {
        int st = page * 16 + i;
        if (st < len) {
            uint32_t km = kit_mask(pat_st(&pats, tp, st));
            for (int s = 0; s < NDRUM; s++)
                if (km >> s & 1u)
                    masks[s] |= (uint16_t)(1u << i);
        }
    }
    for (int s = 0; s < NDRUM; s++) h = hash_u(h, masks[s]);
    if (out_len) *out_len = len;
    if (out_pg) *out_pg = page;
    return (uint16_t)(h ^ (h >> 16));
}

static void ctl_send_drum_steps(uint32_t to, int trk, int sound, int page)
{
    uint16_t masks[NDRUM];
    int len = 16, pg = 0, all = (sound == LCP_NONE_7);
    uint16_t h = ctl_drum_page_hash(trk, page, masks, &len, &pg);
    uint32_t n = 5u + (all ? NDRUM : 1u) * 3u;
    if (!ctl_tx_room(to, n + 10u))
        return;
    uint8_t b[5 + NDRUM * 3];
    b[0] = (uint8_t)trk; b[1] = (uint8_t)sound; b[2] = (uint8_t)pg;
    uint8_t *p = ctl_p14(b + 3, (uint32_t)len);
    int s0 = all ? 0 : sound, s1 = all ? NDRUM : sound + 1;
    for (int s = s0; s < s1; s++)
        p = ctl_p16(p, masks[s]);
    if (all) { ctl.dw_trk = (uint8_t)(trk + 1); ctl.dw_pg = (uint8_t)pg; ctl.dw_h = h; }
    else if (ctl.dw_trk == (uint8_t)(trk + 1) && ctl.dw_pg == (uint8_t)pg) ctl.dw_h = h;
    ctl_emit(to, LCP_MSG_DRUM_STEPS, b, n, 1);
}

/* ---- Snapshot & command helpers ---- */
static void ctl_snap_start(uint8_t req, uint8_t sec, uint32_t to)
{
    ctl.rev = (uint8_t)((ctl.rev + 1u) & 0x7Fu);
    ctl.snap_stage = SNAP_BEGIN; ctl.snap_req = req; ctl.snap_sec = sec ? sec : 0x7Fu; ctl.snap_to = (uint8_t)to;
}

static void ctl_send_ack(uint32_t to, uint8_t req, uint8_t cmd, uint8_t st)
{
    uint8_t b[4] = {req, cmd, st, ctl.rev};
    ctl_emit(to, LCP_MSG_ACK, b, 4u, 0);
}

static void ctl_rec_start_play(void)
{
    seq.count_in = (uint8_t)(count_in() == CIN_NOTE ? 0 : count_in());
    rec_begin();
    ui.rec_latched = 1;
}

static int ctl_want_bit(uint32_t cur, uint8_t v) { return v == 2u ? !cur : (v != 0u); }

static void ctl_goto_steps(int t)
{
    if (t == inst_trk() && !lst.open && !ui.ask && ui.page != P_ARRANGE && !steps_page(ui.page)) {
        ui.page = P_STEPS;
        ui.touched = -1;
    }
}

static void ctl_clear_lanes(int t, int p)
{
    for (int k = 0; k < NLANE; k++)
        if (pats.lane[k].used && pats.lane[k].trk == t && pats.lane[k].pat == p)
            lane_clear(pats.lane, k);
}

static void ctl_pat_select(int t, int p)
{
    if (p == LCP_NONE_7) {
        if (!pat_none(t)) {
            undo_arr();
            pats.scene[cur_scene()].pat[t] = PAT_NONE;
            seq.pcue[t] = 0xFF;
            ui.bar = 0;
            mark_dirty();
        }
    } else if (pat_none(t)) {
        undo_arr();
        pats.scene[cur_scene()].pat[t] = (uint8_t)p;
        seq.pcue[t] = 0xFF;
        if (p != cur_pat(t))
            seq_cue_pattern(&seq, t, p);
        ui.bar = 0;
        mark_dirty();
    } else {
        pattern_pick(t, p);
    }
}

/* Minimum argument count per command (0xFF = unsupported) */
static const uint8_t CTL_MIN_NA[0x1D] = {
    0xFF, 0, 0, 1, 2, 0xFF, 0xFF, 3, 4, 1, 1, 1, 1, 1, 0, 2, 4, 2, 0xFF, 0, 3, 4, 1, 2, 1, 3, 2, 4, 2
};

__attribute__((noinline)) static void ctl_rx(const uint8_t *p, uint32_t n, uint32_t src)
{
    if (n < 6u || p[0] != LCP_HDR0 || p[1] != LCP_HDR1 || p[2] != LCP_HDR2)
        return;
    uint8_t ver = p[3], cmd = p[4], req = p[5], rc = LCP_ERR_OK;
    const uint8_t *a = p + 6;
    uint32_t na = n - 6u;
    if (ver != LCP_VER) { ctl_send_ack(src, req, cmd, LCP_ERR_UNSUP); return; }
    if (cmd >= 0x40u) return;
    if (cmd >= sizeof CTL_MIN_NA || CTL_MIN_NA[cmd] == 0xFFu) { rc = LCP_ERR_UNSUP; goto ack; }
    if (na < CTL_MIN_NA[cmd]) { rc = LCP_ERR_FORMAT; goto ack; }

    switch (cmd) {
    case LCP_CMD_HELLO: {
        uint32_t caps = na >= 2u ? ctl_u14(a) : (LCP_CAP_STATE | LCP_CAP_METERS | LCP_CAP_AUTO_SNAP);
        uint32_t now = plat_ms();
        /* Immediately drop a dead or stalled peer transport so USB <-> BLE failover never starves */
        if (src == TO_BLE_HOST && (ctl.ports & TO_USB)) {
            if (ctl_usb_dead(now) || (plat_sysex_queued() > 0u && plat_sysex_room() < 64u))
                ctl_drop_port(TO_USB);
        }
        if (src == TO_USB) {
            ctl.usb_sess = plat_usb_session();
            ctl.usb_stall_t = now;
            ctl.usb_q_last = (uint16_t)plat_sysex_queued();
            if ((ctl.ports & TO_BLE_HOST) && !plat_ble_connected())
                ctl_drop_port(TO_BLE_HOST);
        }
        ctl.ports |= (uint8_t)src;
        ctl.caps = (uint8_t)(caps & CTL_CAPS_SUP);
        ctl.meter_ms = (na >= 3u && a[2] >= 30u) ? a[2] : 67u;
        memset(ctl.mpeak, 0, sizeof ctl.mpeak);
        memset(ctl.msent, 0, sizeof ctl.msent);
        /* Defer HELLO_REPLY if sx_out_q is still draining stale packets after a force-close */
        if (ctl_tx_room(src, 20u)) {
            ctl.hello_pend &= (uint8_t)~src;
            ctl_emit_hello_reply(src, req);
        } else {
            ctl.hello_pend |= (uint8_t)src;
            ctl.hello_req = req;
        }
        if (caps & LCP_CAP_AUTO_SNAP)
            ctl_snap_start(req, 0x7Fu, src);
        return;
    }
    case LCP_CMD_BYE:
        ctl_drop_port(src);
        break;
    case LCP_CMD_GET_STATE:
        ctl.ports |= (uint8_t)src;
        ctl_send_ack(src, req, cmd, LCP_ERR_OK);
        ctl_snap_start(req, na >= 1u ? a[0] : 0x7Fu, src);
        return;
    case LCP_CMD_SELECT_TRACK:
        if (a[0] >= NALLTRK && a[0] != AUX_MOD) rc = LCP_ERR_RANGE;
        else {
            if (a[0] != ctl.ext_trk) ctl_clear_ext_notes(0);
            track_select(a[0]);
            if (a[0] == AUX_MOD) {
                if (ui.page != P_MOD) { ui.mod_from = ui.page; ui.page = P_MOD; ui.touched = -1; }
            } else if (a[0] == AUX_BRAIN || a[0] == AUX_PUNCH || a[0] == AUX_WEAVE) {
                int ok = ui.page == P_ENGINE ||
                         (a[0] == AUX_BRAIN && (ui.page == P_PLAY || ui.page == P_SUB)) ||
                         (a[0] == AUX_PUNCH && ui.page == P_THROWS) ||
                         (steps_page(ui.page) && ctl.tw_trk > 0);
                if (!ok) { ui.page = P_ENGINE; ui.touched = -1; }
            }
            eng_midi_trk = (proj.rsv[3] & OTHER_CH_OFF) ? 0xFFu : (uint8_t)inst_trk();
        }
        break;
    case LCP_CMD_PRESET_STEP: {
        int t = ctl_trk(a[0]), d = (int)(int8_t)(a[1] << 1) >> 1;
        if (t < 0 || !d) rc = LCP_ERR_RANGE;
        else if (is_midi(t)) rc = LCP_ERR_UNSUP;
        else if (is_drum(t)) {
            uint8_t list[NKITS]; int cnt = 0, at = -1;
            for (int k = 0; k < NKITS; k++) {
                const char *nm = k < NFKITS ? kit_name(k) : user_kit_name[k - NFKITS];
                if (nm[0]) { if (at < 0 && name_is(nm, proj.trk[t].name)) at = cnt; list[cnt++] = (uint8_t)k; }
            }
            if (!cnt || act_kit_trk(t, list[at < 0 ? (d > 0 ? 0 : cnt - 1) : ((at + d) % cnt + cnt) % cnt]))
                rc = LCP_ERR_EMPTY;
            else
                ctl.edited &= (uint8_t)~(1u << t);
        } else { preset_step(t, d); ctl.edited &= (uint8_t)~(1u << t); }
        break;
    }
    case LCP_CMD_PARAM_DELTA:
    case LCP_CMD_PARAM_SET: {
        int is_set = cmd == LCP_CMD_PARAM_SET, t = ctl_trk(a[0]), pid = a[1];
        ctl_pdesc_t d;
        if (t < 0 || pid >= LCP_NPARAM) { rc = LCP_ERR_RANGE; break; }
        ctl_param_resolve(t, pid, &d);
        if (!(d.flags & LCP_PF_AVAIL)) { rc = LCP_ERR_UNSUP; break; }
        int dv = (int)(int8_t)(a[2] << 1) >> 1, k4 = pid & 3;
        if (d.mirrored) {
            if (is_set) {
                int tp = tp_page_param(ui.page, k4, t);
                if (tp < 0) { rc = LCP_ERR_UNSUP; break; }
                set_tp(t, tp, (int)ctl_u14(a + 2));
            } else if (dv) {
                ui.enc_t[EN_K1 + k4] = plat_ms() - 1000u;
                knob_do(k4, dv);
            }
        } else {
            if (!is_set && t == inst_trk() && !lst.open && !ui.ask && !is_aux(sel_trk())) {
                ui.page = pid < 4 ? (is_midi(t) ? P_ENGINE : P_SENDS)
                        : pid < 8 ? (is_midi(t) ? P_SUB : P_ENV)
                        : pid < 12 ? P_LFO
                        : (is_drum(t) ? P_KITF : P_FILTER);
                touch(k4);
            }
            set_tp(t, d.tp, is_set ? (int)ctl_u14(a + 2) : (int)proj.trk[t].par[d.tp] + dv);
            if (seq.rec && playing()) seq_rec_knob(&seq, t, d.tp, proj.trk[t].par[d.tp]);
            if (d.tp != TP_LEVEL && d.tp != TP_PAN) ctl.edited |= (uint8_t)(1u << t);
        }
        ctl_send_ack(src, req, cmd, LCP_ERR_OK);
        ctl_sync_param(ctl.ports | src, t, pid, 2);
        return;
    }
    case LCP_CMD_SCENE_SELECT:
    case LCP_CMD_SCENE_CREATE: {
        int s = a[0], fl = na >= 2u ? a[1] : (cmd == LCP_CMD_SCENE_CREATE);
        if (s >= NSCENE) rc = LCP_ERR_RANGE;
        else if (cmd == LCP_CMD_SCENE_CREATE && pats.scene[s].used) rc = LCP_ERR_STATE;
        else if (cmd == LCP_CMD_SCENE_SELECT && !pats.scene[s].used && !(fl & 1)) rc = LCP_ERR_EMPTY;
        else scene_go(s, (fl & 2) || !playing() ? SCENE_NOW : scene_when());
        break;
    }
    case LCP_CMD_SCENE_PAGE:
        if (a[0] == LCP_NONE_7) ui.scene_pg = (uint8_t)((ui.scene_pg ^ 1u) & 1u);
        else if (a[0] <= 1u) ui.scene_pg = a[0];
        else rc = LCP_ERR_RANGE;
        break;
    case LCP_CMD_TRANSPORT_SET: {
        if (a[0] > 4u) { rc = LCP_ERR_RANGE; break; }
        int m = a[0] == 4u ? !playing() : (int)a[0];
        if (m == 3) { rc = LCP_ERR_UNSUP; break; }
        if (m == 0) { if (playing()) engine_transport(0); else ui.rec_armed = 0; rec_off(); }
        else if (!playing()) {
            if (m == 1) {
                seq.song_on = 0;
                if (ui.rec_armed) { ui.rec_armed = 0; if (count_in()) ctl_rec_start_play(); }
            }
            engine_transport(m == 2 ? 2 : 3);
        }
        break;
    }
    case LCP_CMD_RECORD_SET: {
        if (a[0] > 3u) { rc = LCP_ERR_RANGE; break; }
        int m = a[0];
        if (m == 3) m = playing() ? ((ui.rec_latched || seq.rec || seq.rec_wait) ? 0 : 1) : (ui.rec_armed ? 0 : 2);
        if (m == 0) { ui.rec_armed = 0; rec_off(); }
        else if (m == 1) {
            ui.rec_armed = 0; ui.rec_latched = 1;
            if (!playing()) { seq.song_on = 0; ctl_rec_start_play(); engine_transport(3); }
            else if (!seq.rec && !seq.rec_wait) rec_begin();
        } else if (playing() || mod_sel()) rc = LCP_ERR_STATE;
        else if (!ui.rec_armed) { ui.rec_armed = 1; step_rec_start(); }
        break;
    }
    case LCP_CMD_PANIC:
        ctl_clear_ext_notes(1);
        engine_panic();
        break;
    case LCP_CMD_TEMPO_SET:
        set_tempo_x10((int)ctl_u14(a));
        break;
    case LCP_CMD_MUTE_SET: {
        uint8_t k = a[0], t = a[1], sub = a[2], v = a[3];
        if (t >= NTRK || k > 4u) { rc = LCP_ERR_RANGE; break; }
        if (k == 0u) set_mute(t, ctl_want_bit(seq.mute >> t & 1u, v));
        else if (k == 1u) { mix_put(t, v == 3u ? (proj.mixm[t] == MIX_ON ? MIX_MUTE : MIX_ON) : (int)(v % 3u)); mix_send(); }
        else if (k == 2u) {
            int on = ctl_want_bit(ui.solo >> t & 1u, v);
            if (sub != 1u) solo_end();
            if (on) { solo_begin(t); ui.solo_lat = sub == 1u ? (uint16_t)(ui.solo_lat | (1u << t)) : (uint16_t)(1u << t); }
            else if (sub == 1u) { ui.solo &= (uint16_t)~(1u << t); ui.solo_lat &= (uint16_t)~(1u << t); }
            mix_send();
        } else {
            int ks = kit_slot(t);
            if (sub >= DL_NSOUND || (k == 3u ? ks < 0 : !is_drum(t))) rc = LCP_ERR_RANGE;
            else {
                uint32_t cur = ((k == 3u ? seq.kmute[ks] : (uint32_t)mix_keys(t)) >> sub) & 1u;
                if ((int)cur != ctl_want_bit(cur, v)) { if (k == 3u) kit_sound_mute(t, sub); else { mix_sound(t, sub); mix_send(); } }
            }
        }
        break;
    }
    case LCP_CMD_PATTERN_SELECT: {
        int t = ctl_trk(a[0]);
        if (t < 0 || (a[1] >= NPATT && a[1] != LCP_NONE_7)) rc = LCP_ERR_RANGE;
        else { ctl_pat_select(t, a[1]); ctl_goto_steps(t); }
        break;
    }
    case LCP_CMD_DRUM_STEPS_GET: {
        int t = ctl_trk(a[0]), snd = a[1];
        if (t < 0 || (snd >= NDRUM && snd != LCP_NONE_7) || !is_drum(t)) { rc = LCP_ERR_RANGE; break; }
        if (snd < NDRUM && t == inst_trk()) ui.dsound = (uint8_t)snd;
        ctl_send_ack(src, req, cmd, LCP_ERR_OK);
        ctl_send_drum_steps(src, t, snd, a[2]);
        return;
    }
    case LCP_CMD_DRUM_STEP_TOGGLE: {
        int t = ctl_trk(a[0]), snd = a[1], st_i = (int)ctl_u14(a + 2);
        if (t < 0 || snd >= NDRUM || !is_drum(t)) { rc = LCP_ERR_RANGE; break; }
        if (pat_none(t)) { rc = LCP_ERR_STATE; break; }
        if (st_i >= tp_len(tpat(t))) { rc = LCP_ERR_RANGE; break; }
        undo_pat(t, cur_pat(t), 0);
        step_t *st = pat_stw(&pats, tpat(t), st_i);
        if (step_empty(st)) memset(st, 0, sizeof *st);
        kit_toggle(st, snd + 1);
        if (!kit_has(st, snd + 1)) hit_sound_off(t, cur_pat(t), st_i, snd);
        step_fresh_if_empty(st);
        mark_dirty();
        ctl.rev = (uint8_t)((ctl.rev + 1u) & 0x7Fu);
        ctl_send_ack(src, req, cmd, LCP_ERR_OK);
        ctl_send_drum_steps(ctl.ports | src, t, snd, st_i / 16);
        return;
    }
    case LCP_CMD_SCENE_CLEAR:
        if (a[0] >= NSCENE) rc = LCP_ERR_RANGE;
        else if (!pats.scene[a[0]].used) rc = LCP_ERR_EMPTY;
        else { ui.ask_arg = a[0]; ui.scene_from = 0xFF; act_clear_scene(); }
        break;
    case LCP_CMD_PATTERN_CLEAR: {
        int t = ctl_trk(a[0]), p = a[1];
        if (t < 0 || p >= NPATT) { rc = LCP_ERR_RANGE; break; }
        undo_keep();
        pat_free(&pats.pat[t][p]);
        if (seq.pcue[t] == p) seq.pcue[t] = 0xFF;
        ctl_clear_lanes(t, p);
        mark_dirty();
        break;
    }
    case LCP_CMD_UI_NAV:
        if (a[0] > 13u) rc = LCP_ERR_FORMAT;
        else if (a[0] == 1u || a[0] == 2u) {
            int d = a[0] == 1u ? 1 : -1;
            if (lst.open) list_move(d); else page_turn(d);
        } else if (a[0] == 7u) {
            if (ui.page != P_STEPS) button_up(B_SEQ);
            ui.freeplay = 0;
        } else if (a[0] == 8u || a[0] == 9u) {
            if (a[0] == 8u) ctl.flags |= CTL_F_REC_HOLD;
            else ctl.flags &= (uint8_t)~CTL_F_REC_HOLD;
        } else if (a[0] == 10u || a[0] == 11u) {
            if (!step_held()) rc = LCP_ERR_STATE;
            else {
                step_move(a[0] == 11u ? 1 : -1);
                ctl_send_ack(src, req, cmd, LCP_ERR_OK);
                ctl_send_track_steps(ctl.ports | src, sel_trk(), ui.bar);
                return;
            }
        } else if (a[0] == 12u || a[0] == 13u) {
            if (mod_sel() || is_aux(sel_trk())) rc = LCP_ERR_UNSUP;
            else {
                int t = sel_trk(), ne = eg_step(proj.trk[t].par[TP_ENGINE], a[0] == 12u ? 1 : -1);
                if (ne != proj.trk[t].par[TP_ENGINE]) {
                    ui.pick_engine = (uint8_t)ne;
                    action_run(A_ENGINE);
                    if (grp_index(ui.page) < 0)
                        ui.page = (uint8_t)grp_page(page_group(ui.page), 0);
                    ctl.edited &= (uint8_t)~(1u << t);
                    for (int p = 0; p < LCP_NPARAM; p++) ctl.c_pdesc[p] ^= 0xFFu;
                }
            }
        } else {
            static const uint8_t NAV_BTN[7] = {B_SEL, 0, 0, B_HOME, B_GLO, B_ARP, B_EDIT};
            button_up(NAV_BTN[a[0]]);
        }
        break;
    case LCP_CMD_TRACK_STEPS_GET: {
        if (a[1] == 0x7Eu) {
            ctl.tw_trk = 0;
            if (ctl.flags & CTL_F_STEP_HLD) {
                ui.held = 0; smv.keys = 0; smv.on &= smv.rot; ui.lockpg = ui.trickpg = 0;
                ctl.flags &= (uint8_t)~CTL_F_STEP_HLD;
            }
            break;
        }
        int t = ctl_seqt(a[0]);
        if (t < 0 || (a[1] >= NSTEP / 16 && a[1] != LCP_NONE_7)) { rc = LCP_ERR_RANGE; break; }
        int pg = a[1] == LCP_NONE_7 ? (int)ui.bar : (int)a[1];
        if (!pat_none(t)) {
            int max_pg = (shown_len(t) - 1) / 16;
            if (pg > max_pg) pg = max_pg;
        } else pg = 0;
        if (t == sel_trk() && steps_page(ui.page) && a[1] != LCP_NONE_7)
            ui.bar = (uint8_t)pg;
        ctl_send_ack(src, req, cmd, LCP_ERR_OK);
        ctl_send_track_steps(src, t, pg);
        return;
    }
    case LCP_CMD_STEP_PAD: {
        int t = ctl_seqt(a[0]), w = a[2], down = a[3];
        if (t < 0 || w >= 16 || down > 1 || (a[1] >= NSTEP / 16 && a[1] != LCP_NONE_7)) { rc = LCP_ERR_RANGE; break; }
        if (pat_none(t)) { rc = LCP_ERR_STATE; break; }
        if (t != sel_trk()) track_select(t);
        if (!steps_page(ui.page)) { ui.page = P_STEPS; ui.touched = -1; }
        ui.freeplay = 0;
        int slen = shown_len(t), max_pg = (slen > 0 ? slen - 1 : 0) / 16;
        int pg = down ? (a[1] == LCP_NONE_7 ? (int)ui.bar : (int)a[1]) : (int)ui.bar;
        if (pg > max_pg) pg = max_pg;
        if (down) ui.bar = (uint8_t)pg;
        if (down) {
            if (pg * 16 + w >= slen) { rc = LCP_ERR_RANGE; break; }
            if (ui.held && smv.keys) {
                ctl_send_ack(src, req, cmd, LCP_ERR_OK);
                return;
            }
            ui.touched = -1;
            smv.keys = 0;
            if (ui.held) {
                int alone = !(ui.held & (ui.held - 1u));
                ui.len_key = (uint8_t)(alone && !ui.len_key && w > ui.held_first ? w + 1 : 0);
                if (ui.len_key) ui.held_used = 0;
                ui.held |= (uint16_t)(1u << w);
                ui.held_multi = 1;
            } else {
                ui.held = (uint16_t)(1u << w);
                ui.held_first = (uint8_t)w;
                ui.held_used = 0;
                ui.held_multi = 0;
                ui.held_pg = 0;
                ui.len_key = 0;
                ctl.step_t = (uint16_t)plat_ms();
            }
            ctl.flags |= CTL_F_STEP_HLD;
        } else if (smv.keys >> w & 1u) {
            smv.keys &= (uint16_t)~(1u << w);
            if (!smv.keys) {
                ui.held = 0;
                ui.lockpg = ui.trickpg = 0;
                lst.open = 0;
                ui.touched = -1;
                smv.on &= smv.rot;
                ctl.flags &= (uint8_t)~CTL_F_STEP_HLD;
            }
        } else if (ui.held >> w & 1u) {
            if (ui.len_key && (ui.held >> (ui.len_key - 1) & 1u) && (w == ui.len_key - 1 || w == ui.held_first)) {
                if (!ui.held_used)
                    step_length_to(ui.len_key - 1);
                ui.held_used = 1;
                ui.len_key = 0;
            }
            if (!ui.held_used && !ui.held_multi && (uint16_t)(plat_ms() - ctl.step_t) < STEP_TAP_MS)
                step_toggle(w);
            ui.held &= (uint16_t)~(1u << w);
            if (!ui.held) {
                smv.on &= smv.rot;
                ui.lockpg = ui.trickpg = 0;
                lst.open = 0;
                ctl.flags &= (uint8_t)~CTL_F_STEP_HLD;
            } else {
                held_first_fix();
            }
            ui.touched = -1;
        }
        ctl_send_ack(src, req, cmd, LCP_ERR_OK);
        ctl_send_track_steps(ctl.ports | src, t, pg);
        return;
    }
    case LCP_CMD_PATTERN_CLONE: {
        int t = ctl_trk(a[0]), sp = a[1], dp = a[2];
        uint8_t fl = na >= 4u ? a[3] : 1u;
        if (t < 0 || sp >= NPATT || dp >= NPATT || sp == dp) { rc = LCP_ERR_RANGE; break; }
        if (!ctl_pat_used(t, sp)) { rc = LCP_ERR_EMPTY; break; }
        if (!(fl & 2u) && ctl_pat_used(t, dp)) { rc = LCP_ERR_STATE; break; }
        undo_arr();
        if (pat_copy(&pats, &pats.pat[t][dp], &pats.pat[t][sp])) {
            pat_no_room = 1;
            rc = LCP_ERR_STATE;
            break;
        }
        ctl_clear_lanes(t, dp);
        for (int k = 0; k < NLANE; k++)
            if (pats.lane[k].used && pats.lane[k].trk == t && pats.lane[k].pat == sp) {
                int d = lane_alloc(pats.lane, t, dp, pats.lane[k].param,
                                   lane_page(&pats.lane[k]) * PAGE_STEPS);
                if (d >= 0)
                    memcpy(pats.lane[d].val, pats.lane[k].val, PAGE_STEPS);
            }
        mark_dirty();
        if (fl & 1u) { ctl_pat_select(t, dp); ctl_goto_steps(t); }
        break;
    }
    case LCP_CMD_BRAIN_KEY: {
        int note = a[0], on = a[1];
        if (note < 1 || note > 127 || on > 1) { rc = LCP_ERR_RANGE; break; }
        int was_down = ctl.ext_trk == AUX_BRAIN && (ctl.ext_notes[(unsigned)note >> 5] >> (note & 31) & 1u);
        engine_brain_key(note, on);
        ctl_ext_note(AUX_BRAIN, note, on);
        if (on) {
            chord_remember(note);
            if (sel_trk() == AUX_BRAIN && ui.rec_armed && !playing())
                step_rec_key(note);
        } else {
            chord_del(note);
            if (was_down && sel_trk() == AUX_BRAIN && ui.rec_armed && !playing())
                step_rec_key_up();
        }
        break;
    }
    }
ack:
    ctl_send_ack(src, req, cmd, rc);
}

/* ---- Entry points ---- */
static void ctl_init(void)
{
    uint8_t gen = ctl.proj_gen;
    memset(&ctl, 0, sizeof ctl);
    ctl.proj_gen = ctl.seen_gen = gen;
    ctl.meter_ms = 67u;
    ctl.last_ph = 0xFFFFu;
    ctl.ext_trk = 0xFFu;
    ctl_ble_w = ctl_ble_r = 0;
    ctl_ble_ok = (uint8_t)(plat_ble_stream(&CTL_BLE_STREAM) != 0);
}

static void ctl_proj_changed(void)
{
    ctl.proj_gen = (uint8_t)((ctl.proj_gen + 1u) & 0x7Fu);
    ctl.edited = 0;
    ctl.dw_trk = 0;
    ctl.tw_trk = 0;
    ctl_clear_remote_holds();
    ctl.last_ph = 0xFFFFu;
    ctl_clear_ext_notes(1);
}

static void ctl_ext_note(int trk, int raw_note, int on)
{
    if (!ctl.ports || (unsigned)raw_note > 127u)
        return;
    uint32_t bit = 1u << (raw_note & 31);
    if (!on) {
        if (trk == ctl.ext_trk)
            ctl.ext_notes[(unsigned)raw_note >> 5] &= ~bit;
        return;
    }
    if (trk != ctl.ext_trk) {
        ctl_clear_ext_notes(0);
        ctl.ext_trk = (uint8_t)trk;
    }
    ctl.ext_notes[(unsigned)raw_note >> 5] |= bit;
    if (!is_drum(trk) && trk == sel_trk() && !ui.keys) {
        while (raw_note < key_note(0) && ui.oct > -4) ui.oct--;
        while (raw_note > key_note(26) && ui.oct < 4) ui.oct++;
    }
}

static uint32_t ctl_ext_keys_mask(int trk)
{
    if (!ctl.ports || trk != ctl.ext_trk || (unsigned)trk > AUX_BRAIN)
        return 0u;
    uint32_t m = 0u;
    if (is_drum(trk)) {
        int n0 = kit_note0(proj.trk[trk].par);
        for (int d = 0; d < NDRUM; d++) {
            int n = n0 + d;
            if ((unsigned)n <= 127u && (ctl.ext_notes[(unsigned)n >> 5] >> (n & 31) & 1u))
                m |= 1u << BLACK_K[d];
        }
        return m;
    }
    int lo = key_note(0), hi = key_note(26);
    for (int w = 0; w < 4; w++) {
        uint32_t bits = ctl.ext_notes[w];
        while (bits) {
            int n = (w << 5) + __builtin_ctz(bits);
            bits &= bits - 1u;
            if (n >= lo && n <= hi)
                m |= 1u << (n - lo);
        }
    }
    return m;
}

static int ctl_sysex(const uint8_t *p, uint32_t n)
{
    if (n < 5u || p[0] != LCP_HDR0 || p[1] != LCP_HDR1 || p[2] != LCP_HDR2) return 0;
    ctl_rx(p, n, TO_USB);
    return 1;
}

static void ctl_midi_pkt(uint32_t pkt)
{
    uint32_t cin = pkt & 0x0Fu, n = (cin == 4u || cin == 7u) ? 3u : (cin == 6u ? 2u : 1u);
    for (uint32_t i = 0; i < n; i++) {
        uint8_t x = (uint8_t)(pkt >> (8u + 8u * i));
        if (x == 0xF0u) { ctl.rx_on = 1u; ctl.rx_n = 0u; }
        else if (x == 0xF7u) { if (ctl.rx_on) { ctl.rx_on = 0u; ctl_rx(ctl.rx, ctl.rx_n, TO_BLE_HOST); } }
        else if (x & 0x80u) ctl.rx_on = 0u;
        else if (ctl.rx_on) { if (ctl.rx_n < CTL_RX_MAX) ctl.rx[ctl.rx_n++] = x; else ctl.rx_on = 0u; }
    }
}

/* ---- Main-loop service ---- */
__attribute__((noinline)) static void ctl_frame(void)
{
    if (!ctl.ports) return;
    uint32_t now = plat_ms();
    if ((ctl.ports & TO_BLE_HOST) && !plat_ble_connected())
        ctl_drop_port(TO_BLE_HOST);
    if ((ctl.ports & TO_USB) && ctl_usb_dead(now))
        ctl_drop_port(TO_USB);
    if (!ctl.ports) {
        ctl.snap_stage = SNAP_IDLE;
        ctl.hello_pend = 0;
        ctl.dw_trk = 0;
        ctl.last_ph = 0xFFFFu;
        ctl_clear_ext_notes(1);
        return;
    }
    uint32_t to = ctl.ports;

    /* Flush any deferred HELLO_REPLY before streaming snapshot or live deltas */
    if (ctl.hello_pend) {
        uint32_t hp = ctl.hello_pend & to;
        if (!hp) {
            ctl.hello_pend = 0;
        } else {
            if ((hp & TO_USB) && ctl_tx_room(TO_USB, 20u)) {
                ctl_emit_hello_reply(TO_USB, ctl.hello_req);
                ctl.hello_pend &= (uint8_t)~TO_USB;
            }
            if ((hp & TO_BLE_HOST) && ctl_tx_room(TO_BLE_HOST, 20u)) {
                ctl_emit_hello_reply(TO_BLE_HOST, ctl.hello_req);
                ctl.hello_pend &= (uint8_t)~TO_BLE_HOST;
            }
            if (ctl.hello_pend & to)
                return;
        }
    }

    if (ctl.proj_gen != ctl.seen_gen) { ctl.seen_gen = ctl.proj_gen; ctl_snap_start(0u, 0x7Fu, to); }

    if (ctl.snap_stage != SNAP_IDLE) {
        uint32_t sto = ctl.snap_to & ctl.ports;
        int budget = 4;
        if (!sto) { ctl.snap_stage = SNAP_IDLE; return; }
        while (ctl.snap_stage != SNAP_IDLE && budget-- > 0 && ctl_tx_room(sto, 50u)) {
            uint8_t st = ctl.snap_stage;
            if (st == SNAP_BEGIN || st == SNAP_END) {
                uint8_t b[5] = {st == SNAP_END, ctl.snap_req, ctl.proj_gen, proj_slot < NPROJ ? proj_slot : LCP_NONE_7, ctl.rev};
                ctl_emit(sto, LCP_MSG_STATE_BOUNDARY, b, 5u, 0);
                if (st == SNAP_END) { ctl.snap_stage = SNAP_IDLE; break; }
            } else if (st < SNAP_SEL) { if (ctl.snap_sec & 1u) ctl_sync_track(sto, st - SNAP_TRK0, 1); }
            else if (st == SNAP_SEL) { if (ctl.snap_sec & 1u) ctl_sync_sel(sto, 1); }
            else if (st == SNAP_SCENES) { if (ctl.snap_sec & 2u) ctl_sync_scenes(sto, 1); }
            else if (st == SNAP_TRANS) { if (ctl.snap_sec & 4u) ctl_sync_trans(sto, 1); }
            else if (st == SNAP_MUTES) { if (ctl.snap_sec & 8u) ctl_sync_mutes(sto, 1); }
            else if (st == SNAP_PAT) { if (ctl.snap_sec & 16u) ctl_sync_pats(sto, 1); }
            else { if (ctl.snap_sec & 32u) ctl_sync_param(sto, inst_trk(), st - SNAP_PRM0, 1); }
            ctl.snap_stage = (uint8_t)(st + 1u);
        }
        return;
    }

    if (ctl.caps & LCP_CAP_STATE) {
        int it = inst_trk(), pb = 4;
        ctl_sync_sel(to, 0);
        for (int t = 0; t < NTRK; t++) ctl_sync_track(to, t, 0);
        ctl_sync_scenes(to, 0);
        ctl_sync_trans(to, 0);
        ctl_sync_mutes(to, 0);
        if (ctl.caps & LCP_CAP_PATSONG) ctl_sync_pats(to, 0);
        for (int p = 0; p < LCP_NPARAM && pb > 0; p++)
            if (ctl_sync_param(to, it, p, 0)) pb--;
        if (ctl.dw_trk > 0) {
            int dt = ctl.dw_trk - 1;
            if (dt < NTRK && is_drum(dt)) {
                uint16_t dm[NDRUM];
                if (ctl_drum_page_hash(dt, ctl.dw_pg, dm, 0, 0) != ctl.dw_h)
                    ctl_send_drum_steps(to, dt, LCP_NONE_7, ctl.dw_pg);
            } else ctl.dw_trk = 0;
        }
        if (ctl.tw_trk > 0) {
            int tt = is_seqt(sel_trk()) && !mod_sel() ? sel_trk() : it;
            int tpg = (tt == sel_trk() && steps_page(ui.page)) ? (int)ui.bar : (int)ctl.tw_pg;
            if (ctl.tw_trk != (uint8_t)(tt + 1)) {
                ctl.tw_trk = (uint8_t)(tt + 1);
                tpg = (tt == sel_trk() && steps_page(ui.page)) ? (int)ui.bar : 0;
                ctl.tw_h ^= 0xFFFFu;
            }
            uint16_t tm[3];
            if (ctl_track_page_hash(tt, tpg, tm, 0, 0) != ctl.tw_h)
                ctl_send_track_steps(to, tt, tpg);
        }
        int pt = ctl.tw_trk > 0 ? (ctl.tw_trk - 1) : ctl_kit_trk(it);
        if (pt >= 0 && pt < NSEQT) {
            uint16_t ph = playing() && !pat_none(pt) ? (uint16_t)(((uint32_t)pt << 9) | (uint32_t)(shown_pos(pt) & 0x1FFu)) : 0xFFFFu;
            if (ph != ctl.last_ph && ctl_tx_room(to, 12u)) {
                ctl.last_ph = ph;
                uint8_t b[3] = {(uint8_t)pt, LCP_NONE_7, LCP_NONE_7};
                if (ph != 0xFFFFu) ctl_p14(b + 1, ph & 0x1FFu);
                ctl_emit(to, LCP_MSG_PLAYHEAD, b, 3u, 0);
            }
        }
    }

    if (ctl.caps & LCP_CAP_METERS) {
        for (int t = 0; t < NTRK; t++) {
            uint8_t q = ctl_pk_q(ui_peak[t]);
            if (q > ctl.mpeak[t]) ctl.mpeak[t] = q;
        }
        if (now - ctl.meter_send_t >= ctl.meter_ms && ctl_tx_room(to, 18u)) {
            ctl.meter_send_t = now;
            if (memcmp(ctl.mpeak, ctl.msent, NTRK) != 0) {
                uint8_t b[1 + NTRK];
                b[0] = ctl.meter_seq = (uint8_t)((ctl.meter_seq + 1u) & 0x7Fu);
                memcpy(ctl.msent, ctl.mpeak, NTRK);
                memcpy(b + 1, ctl.mpeak, NTRK);
                ctl_emit(to, LCP_MSG_TRACK_METERS, b, 1u + NTRK, 0);
            }
            memset(ctl.mpeak, 0, NTRK);
        }
    }

    if (ctl.caps & LCP_CAP_DRUM_HITS) {
        for (int t = 0; t < NTRK; t++) {
            uint16_t h = eng_kit_hit[t];
            if (h && ctl_tx_room(to, 12u)) {
                uint8_t b[3] = {(uint8_t)t, 0u, 0u};
                ctl_p14(b + 1, h & 0x7FFu);
                eng_kit_hit[t] = 0;
                ctl_emit(to, LCP_MSG_DRUM_HITS, b, 3u, 0);
            }
        }
    }
}
