/* 3G WCDMA / HSPA+ logs and the "wcdma" object they add to a "stats" answer. Part of efira-diagd.c. */
#ifndef DIAG_WCDMA_H
#define DIAG_WCDMA_H

/* ── WCDMA / HSPA+ ────────────────────────────────────────────────
 * Physical, MAC and RLC logs decoded per SIM:
 *   0x4005 UMTS Cell Reselection (v0: 2 + nw*10, v1: 2 + nw*11, v2: 7 + nw*16): serving and neighbour WCDMA cells
 *     with UARFCN, PSC, RSCP (s8 − 21 dBm) and Ec/Io (s8 / 2 dB).
 *   0x4023 WCDMA UL/DL Power Control Ed 2 (v7/v8, 15-byte header + 34 bytes per sample, up to 50): slot pilot energy,
 *     weighted pilot/traffic amplitude, weighted NT/Io, slot format (1–12), DL FPC and UL RTCP 15-slot TPC decision
 *     histories with their validity mask.
 *   0x410D WCDMA PRACH (12 bytes): max TX power (s16 dBm), power offset (s8 dB), max preamble transmissions (u8).
 *   0x4116 WCDMA Block Error Rate (3 + 9*N): CRCs received and in error per transport channel; N == 0 is ignored.
 *   0x4125 WCDMA RRC States (1 byte): 0 IDLE, 1 CONNECTING, 2 CELL_FACH, 3 CELL_DCH, 4 CELL_PCH, 5 URA_PCH.
 *   0x4127 WCDMA Cell ID (32 bytes): UL/DL UARFCN, 28-bit cell identity, URA, camped flag, PSC, BCD MCC/MNC, LAC, RAC.
 *   0x4138 WCDMA RLC UL AM Statistics V2 (1 + 39*N): cumulative PDU/SDU bytes and TX/ReTX PDU counts per channel.
 *   0x414A WCDMA RLC DL AM Statistics (1 + 23*N): cumulative PDU/SDU bytes and RX/erroneous PDU counts per channel.
 *   0x4160 WCDMA RACH Parameters (17 bytes): message length (ms), preambles sent, last AICH status, TX RF power (dBm).
 *   0x4176 WCDMA AGC Ed 2 (v2: 10 + 55*N, v3: 10 + 66*N): per-chain RX AGC ((raw − 548) / 10 dBm) and TX AGC C0
 *     ((raw − 188) / 10 dBm when TX state is active).
 *   0x4179 WCDMA PN Search Ed 2 (v5/v7/v8): active, monitored and detected PSCs with integration lengths, RX diversity
 *     mode and filtered peak energies converted to Ec/Io (tables v0 and v1) and RSCP = RSSI + Ec/Io.
 *   0x41AC WCDMA Active Set v2 (v1, 7 + 12*(np + ns)): primary and secondary (DC-HSDPA) carrier UARFCNs and PSCs.
 *   0x421C WCDMA UL HS-DPCCH V2 (v2/v3, 5 + 18*N): reported CQI and ACK/NACK/DTX per carrier.
 *   0x4222 WCDMA HS Decode Status With Data V3 (v4: 5 + 32*N, a sample 4 B longer when a block passed CRC and 2 B
 *     shorter with an HS-SCCH order; v5/v7: 4 + 16*N; v6/v8: 6 + 19*N likewise, one carrier without MIMO; v9/v10:
 *     6 + 51*N, DC included; v11–v15: 6 + (25/29/33/41)*N*C): per-carrier HS-DSCH transport block size, CRC
 *     pass/fail, modulation (QPSK/16QAM/64QAM), code count, NDI/HARQ process, Final CQI (Q4), UE category, 64QAM/DC.
 *   0x4342 WCDMA Multi Carrier EUL UL E-DPCH (v1, 6 + 4*N): per-TTI E-DPDCH spreading factor / 16QAM code.
 *   0x4344 WCDMA Multi Carrier EUL Combined L1/MAC (v4, 6 + 9*N): per-TTI HICH ACK/NAK, DTX, happy bit, SG, E-TFCI.
 *   0x4345 WCDMA Multi Carrier EUL Link Statistics (v1, 65 bytes): TTI (2/10 ms), new/retx/DTX counts, raw/scheduled/
 *     non-scheduled bits (in 64-bit units), sum E-TFCI, sum serving grant, sum DPCCH power, happy count.
 */

#define WCDMA_HOLD_MS 5000
#define WCDMA_CELLS 20
#define WCDMA_HS_CARRIERS 2
#define WCDMA_RLC_CHS 16

struct wcdma_cell_meas {
    int used;
    int uarfcn, psc;
    int set;          /* 0 ASET primary, 1 ASET secondary (DC-HSDPA), 2 monitored/resel, 3 detected */
    int ref;          /* 1 reference cell from 0x41AC */
    int has_level;
    double rscp, ecio;
    long seen_ms;
};

struct wcdma_hs_cc {
    long tb_pass, tb_fail;
    long new_pass, new_fail;
    double bits_pass, bits_sched;
    long mods[3];     /* QPSK, 16QAM, 64QAM */
    struct mean cqi, codes;
    int last_ndi[8];  /* per HARQ process id: -1 unknown, 0/1 last NDI */
};

struct wcdma_rlc_ctr {
    int used, ch;
    uint32_t pdu_bytes, sdu_bytes;
    uint16_t pdus, errs;
    long at_ms;
};

struct wcdma_state {
    long at_ms;

    /* 0x4125 RRC state */
    int rrc;          /* -1 unknown, 0..5 */
    long rrc_ms;

    /* 0x4127 serving cell identity */
    int has_cell;
    int cell_dl, cell_ul, cell_psc, cell_lac, cell_rac, cell_ura;
    uint32_t cell_id;
    char mcc[4], mnc[4];
    long cell_ms;

    /* 0x41AC active set */
    int aset_dl[2];   /* primary, secondary UARFCN */
    int aset_n[2];
    int aset_psc[2][8];
    int aset_ref_psc;
    long aset_ms;

    /* 0x4176 AGC (window accumulators + held) */
    struct mean rssi_c0[2], rssi_c1, tx_pwr;
    double held_rssi, held_rssi_rx[2], held_rssi_c1, held_tx;
    int has_held_rssi_rx[2];
    long held_rssi_ms, held_rssi_c1_ms, held_tx_ms;

    /* 0x4023 power control (window + held) */
    struct mean sir;
    long tpc_dl_up, tpc_dl_all, tpc_ul_up, tpc_ul_all;
    double held_sir, held_tpc_dl, held_tpc_ul;
    long held_sir_ms, held_tpc_dl_ms, held_tpc_ul_ms;

    /* 0x4116 TrCH BLER (window + held) */
    uint64_t trch_rx, trch_err;
    double held_bler;
    long held_bler_ms;

    /* 0x410D, 0x4160 RACH & 0x410C UL DPCH */
    int has_prach, rach_max, rach_offset, rach_max_tx;
    int has_rach, rach_preambles, rach_len, rach_aich, rach_tx;
    int has_dpch, pca, tpc_step;
    long prach_ms, rach_ms, dpch_ms;

    /* Measured cells (0x4179 + 0x4005 + 0x41AC) */
    struct wcdma_cell_meas cells[WCDMA_CELLS];

    /* 0x4222 + 0x421C HSDPA */
    struct wcdma_hs_cc hs[WCDMA_HS_CARRIERS];
    struct mean dpcch_cqi[WCDMA_HS_CARRIERS];
    long hs_ack, hs_nack, hs_dtx;
    int hs_nc, hs_cat, hs_qam64, hs_seen;
    long hs_ms;

    /* 0x4345 + 0x4344 + 0x4342 HSUPA */
    double ul_bits_raw, ul_bits_mac;
    long ul_new, ul_retx, ul_dtx, ul_frames, ul_happy;
    double ul_etfci_sum, ul_sg_sum, ul_dpcch_sum;
    long ul_etfci_n, ul_sg_n, ul_dpcch_n;
    long ul_hich_ack, ul_hich_nack;
    long ul_sf_cnt[12];
    int ul_tti;       /* 2 or 10 ms; 0 unknown */
    int ul_seen, ul_4345_seen;
    long ul_ms;

    /* 0x414A & 0x4138 RLC AM */
    struct wcdma_rlc_ctr rlc_dl[WCDMA_RLC_CHS], rlc_ul[WCDMA_RLC_CHS];
    double rlc_dl_mbps, rlc_ul_mbps, rlc_dl_err, rlc_ul_retx;
    int has_rlc_dl_err, has_rlc_ul_retx;
    long rlc_dl_ms, rlc_ul_ms;
};

static int wcdma_top(const long *cnt, int kinds) {
    int best = 0;
    for (int i = 1; i < kinds; i++) if (cnt[i] > cnt[best]) best = i;
    return cnt[best] > 0 ? best : -1;
}

static struct wcdma_state wcdma_s[SIMS];
#define wc (wcdma_s[sim])

static const char *const WCDMA_RRC_NAMES[6] = {
    "IDLE", "CONNECTING", "CELL_FACH", "CELL_DCH", "CELL_PCH", "URA_PCH"
};

static const char *const WCDMA_MOD_NAMES[3] = { "QPSK", "16QAM", "64QAM" };

static const char *const WCDMA_SF_NAMES[11] = {
    "2xSF2+2xSF4", "2xSF2+2xSF4", "2xSF2", "2xSF4", "SF4",
    "SF8", "SF16", "SF32", "SF64", "SF128", "SF256"
};

/* Slot-format correction table for 0x4023 SIR calculation (slot formats 1..12). */
static const double WCDMA_SIR_CORR[12] = {
    1.956695, 1.354613, 1.266607, 1.505127, 1.456696, 1.718121,
    1.684636, 1.204100, 1.178532, 1.456600, 1.435985, 1.266603
};

static int wcdma_pop15(unsigned v) {
    v &= 0x7FFFu;
    int c = 0;
    while (v) { v &= v - 1; c++; }
    return c;
}

/* Converts a 0x4179 PN search peak energy to Ec/Io (dB). Returns 0 when valid. */
static int wcdma_pn_ecio(int tbl, uint32_t energy, int coh, int noncoh, int rxd_sep, double *out) {
    if (energy == 0) return -1;
    int nc = (coh + 1) * 64, nn = noncoh + 1;
    double y = -1.0;
    if (tbl == 1) {
        double x = (double)energy / 40000.0;
        double x2 = x * x, x3 = x2 * x;
        if (nc == 128 && nn == 36) {
            y = rxd_sep
                ? 0.00035972 * x3 - 0.00020421 * x2 + 1.8251 * x - 0.0036724
                : 0.00074557 * x3 - 0.00044700 * x2 + 2.4842 * x - 0.005;
        } else if (nc == 2048 && nn <= 2) {
            y = -0.010608 * x3 + 0.0025288 * x2 + 4.3423 * x - 0.00043258;
        } else if (nc == 1024 && nn == 1) {
            y = 0.0026581 * x3 - 0.0011455 * x2 + 4.3446 * x - 0.00092415;
        } else if (nc == 256 && nn == 16) {
            y = energy <= 99
                ? 877690.0 * x3 - 5409.7 * x2 + 15.719 * x - 0.011082
                : 4.1287 * x3 - 2.7384 * x2 + 4.4774 * x - 0.0031634;
        } else {
            return -1;
        }
    } else {
        double e = (double)energy;
        if (nc == 2048 && nn == 1) {
            y = e * 455.33 / 4194304.0 - (1.0 / 1024.0);
        } else if (nc == 2048 && nn == 2) {
            y = e * 910.67 / 8388608.0 - (1.0 / 1024.0);
        } else if (nc == 1024) {
            y = e * 113.89 / (double)((uint64_t)nn << 20);
        } else if (nc == 128) {
            y = e * 36.505 / (double)((uint64_t)nn << 14) - 0.005;
        } else if (nc == 256 && nn == 16) {
            y = e * 114.22 / 1048576.0;
        } else {
            return -1;
        }
    }
    if (y <= 0.0) return -1;
    double db = 10.0 * log10(y);
    if (db < -30.0 || db > 20.0) return -1;
    *out = db;
    return 0;
}

static void wcdma_cell_update(int uarfcn, int psc, int set, int ref, int overwrite_set,
                              int has_level, double rscp, double ecio, long now) {
    if (uarfcn <= 0 || uarfcn > 16383 || psc < 0 || psc > 511) return;
    if (has_level && (rscp < -127.0 || rscp > -20.0 || ecio < -30.0 || ecio > 20.0)) has_level = 0;
    struct wcdma_cell_meas *slot = NULL, *oldest = NULL;
    for (int i = 0; i < WCDMA_CELLS; i++) {
        struct wcdma_cell_meas *c = &wc.cells[i];
        if (c->used && c->uarfcn == uarfcn && c->psc == psc) { slot = c; break; }
        if (!c->used) { if (!slot) slot = c; }
        else if (!oldest || c->seen_ms < oldest->seen_ms) oldest = c;
    }
    if (!slot) slot = oldest;
    if (!slot->used || slot->uarfcn != uarfcn || slot->psc != psc) {
        memset(slot, 0, sizeof *slot);
        slot->used = 1;
        slot->uarfcn = uarfcn;
        slot->psc = psc;
        slot->set = set;
    } else if (overwrite_set || set <= slot->set || now - slot->seen_ms > 1500) {
        slot->set = set;
        if (overwrite_set && set > 0) slot->ref = 0;
    }
    if (ref) slot->ref = 1;
    if (has_level) {
        slot->has_level = 1;
        slot->rscp = rscp;
        slot->ecio = ecio;
    }
    slot->seen_ms = now;
}

/* Re-apply authoritative Active Set roles from 0x41AC when fresh. */
static void wcdma_apply_aset(long now) {
    if (!wc.aset_ms || now - wc.aset_ms > WCDMA_HOLD_MS) return;
    for (int i = 0; i < WCDMA_CELLS; i++) {
        struct wcdma_cell_meas *c = &wc.cells[i];
        if (!c->used || now - c->seen_ms > WCDMA_HOLD_MS) continue;
        int matched = 0;
        for (int car = 0; car < 2; car++) {
            if (wc.aset_dl[car] <= 0 || c->uarfcn != wc.aset_dl[car]) continue;
            for (int k = 0; k < wc.aset_n[car]; k++) {
                if (wc.aset_psc[car][k] == c->psc) {
                    c->set = car;
                    c->ref = (car == 0 && c->psc == wc.aset_ref_psc);
                    matched = 1;
                    break;
                }
            }
            if (matched) break;
        }
        if (!matched && c->set <= 1) {
            c->set = 2;
            c->ref = 0;
        }
    }
}

static void wcdma_rlc_update(struct wcdma_rlc_ctr *tbl, int ch, uint32_t pdu_b, uint32_t sdu_b,
                             uint16_t pdus, uint16_t errs, long now, double *out_mbps, double *out_pct, int *has_pct, long *out_ms) {
    struct wcdma_rlc_ctr *slot = NULL, *spare = NULL;
    for (int i = 0; i < WCDMA_RLC_CHS; i++) {
        if (tbl[i].used && tbl[i].ch == ch) { slot = &tbl[i]; break; }
        if (!tbl[i].used && !spare) spare = &tbl[i];
    }
    if (!slot) {
        if (!spare) return;
        *spare = (struct wcdma_rlc_ctr){ 1, ch, pdu_b, sdu_b, pdus, errs, now };
        return;
    }
    long dt = now - slot->at_ms;
    if (dt >= 100 && dt <= 15000) {
        uint32_t dp = pdu_b >= slot->pdu_bytes ? pdu_b - slot->pdu_bytes : 0;
        uint32_t ds = sdu_b >= slot->sdu_bytes ? sdu_b - slot->sdu_bytes : 0;
        uint32_t bytes = dp > ds ? dp : ds;
        if (bytes < (1u << 28)) {
            double rate = (double)bytes * 8.0 / ((double)dt * 1000.0);
            /* Accumulate within the current second if multiple DTCHs report. */
            if (*out_ms && now - *out_ms < 50) *out_mbps += rate;
            else *out_mbps = rate;
            *out_ms = now;
        }
        uint16_t d_pdus = (uint16_t)(pdus - slot->pdus);
        uint16_t d_errs = (uint16_t)(errs - slot->errs);
        if (d_pdus > 0 && d_errs <= d_pdus * 4) {
            *out_pct = 100.0 * d_errs / (d_pdus + d_errs);
            *has_pct = 1;
        }
    }
    slot->pdu_bytes = pdu_b;
    slot->sdu_bytes = sdu_b;
    slot->pdus = pdus;
    slot->errs = errs;
    slot->at_ms = now;
}

/* One HS-DSCH transport block with a 2-bit DSCH status: 0 CRC fail, 1 CRC pass, 2 DTX (no block, not counted).
 * Returns 1 when counted. */
static int wcdma_hs_tb(struct wcdma_hs_cc *cc, int status, unsigned tbs) {
    if (status > 1) return 0;
    cc->bits_sched += tbs;
    if (status) { cc->tb_pass++; cc->bits_pass += tbs; }
    else cc->tb_fail++;
    return 1;
}

/* A 0x4222 v4 or v6/v8 sample's length: [base] bytes, 4 more when either block's status (bits 3–4 and 5–6 of the
 * status byte at [st]) is 1, a CRC pass; 2 fewer with an HS-SCCH order (bit 2 at [ord]). 0 when either byte lies past
 * the [left] bytes. */
static int wcdma_hs_sample(const uint8_t *r, int left, int base, int st, int ord) {
    if (st >= left || ord >= left) return 0;
    int pass = ((r[st] >> 3) & 3) == 1 || ((r[st] >> 5) & 3) == 1;
    return base + 4 * pass - 2 * ((r[ord] >> 2) & 1);
}

/* Whether [ns] such samples from [at] end exactly at the record's end. */
static int wcdma_hs_walk(const uint8_t *p, int n, int at, int ns, int base, int st, int ord) {
    for (int s = 0; s < ns; s++) {
        int size = wcdma_hs_sample(p + at, n - at, base, st, ord);
        if (!size) return 0;
        at += size;
    }
    return at == n;
}

static void wcdma_log(uint16_t code, const uint8_t *p, int n) {
    long now = now_ms();

    if (code == 0x4125 && n >= 1) {
        if (p[0] <= 5) {
            wc.rrc = p[0];
            wc.rrc_ms = now;
            if (p[0] == 0) {
                wc.aset_ms = 0;
                wc.hs_ms = 0;
                wc.ul_ms = 0;
                wc.held_sir_ms = 0;
                wc.held_tpc_dl_ms = 0;
                wc.held_tpc_ul_ms = 0;
            } else {
                wc.at_ms = now;
            }
        }
    } else if (code == 0x4127 && n >= 32) {
        uint32_t ul = le32(p), dl = le32(p + 4), cid = le32(p + 8);
        int ura = le16(p + 12);
        int not_camped = (p[14] >> 3) & 1;
        int psc = (le16(p + 16) >> 4) & 0x1FF;
        uint32_t lac = le32(p + 24), rac = le32(p + 28);
        if (!not_camped && dl >= 1 && dl <= 16383) {
            wc.has_cell = 1;
            wc.cell_dl = (int)dl;
            wc.cell_ul = (ul >= 1 && ul <= 16383) ? (int)ul : 0;
            wc.cell_psc = psc;
            wc.cell_id = (cid >= 1 && cid <= 0x0FFFFFFFu) ? cid : 0;
            wc.cell_lac = (lac >= 1 && lac <= 0xFFFEu) ? (int)lac : -1;
            wc.cell_rac = (rac <= 0xFFu) ? (int)rac : -1;
            wc.cell_ura = ura;
            if (p[18] <= 9 && p[19] <= 9 && p[20] <= 9) {
                wc.mcc[0] = (char)('0' + p[18]);
                wc.mcc[1] = (char)('0' + p[19]);
                wc.mcc[2] = (char)('0' + p[20]);
                wc.mcc[3] = '\0';
            } else wc.mcc[0] = '\0';
            if (p[21] <= 9 && p[22] <= 9) {
                wc.mnc[0] = (char)('0' + p[21]);
                wc.mnc[1] = (char)('0' + p[22]);
                if (p[23] <= 9) { wc.mnc[2] = (char)('0' + p[23]); wc.mnc[3] = '\0'; }
                else wc.mnc[2] = '\0';
            } else wc.mnc[0] = '\0';
            wc.cell_ms = now;
            wc.at_ms = now;
            wcdma_cell_update((int)dl, psc, 0, 1, 0, 0, 0, 0, now);
        }
    } else if (code == 0x4116 && n >= 3) {
        int nt = p[0];
        if (nt > 0) {
            for (int i = 0; i < nt && 3 + 9 * (i + 1) <= n; i++) {
                const uint8_t *r = p + 3 + 9 * i;
                uint32_t rx = le32(r + 1), err = le32(r + 5);
                if (rx > 0 && err <= rx) {
                    wc.trch_rx += rx;
                    wc.trch_err += err;
                }
            }
            if (wc.trch_rx > 0) wc.at_ms = now;
        }
    } else if (code == 0x410C && n >= 17) {
        /* Passive WCDMA UL DPCH: byte 0 Max TX Power (s8), byte 4 Power Control Algorithm (0->1, 1->2), byte 5 TPC Step Size (dB). */
        int max_tx = (int8_t)p[0];
        int pca = p[4] <= 1 ? (p[4] + 1) : (p[4] == 2 ? 2 : 0);
        int step = (p[5] == 1 || p[5] == 2) ? p[5] : 0;
        if (pca > 0) {
            wc.has_dpch = 1;
            wc.pca = pca;
            wc.tpc_step = pca == 1 ? step : 0;
            wc.dpch_ms = now;
            wc.at_ms = now;
        }
        if (!wc.has_prach && max_tx >= -50 && max_tx <= 33) {
            wc.rach_max_tx = max_tx;
        }
    } else if (code == 0x4110 && n >= 3) {
        /* Passive WCDMA Active Set fallback when 0x41AC is stale: p[0]=nc, le16(p+1)=DL UARFCN, 12B per cell (r[0]=ref, le16(r+1)&0x1FF=PSC). */
        int nc = p[0], dl0 = le16(p + 1);
        if (nc > 0 && dl0 >= 1 && dl0 <= 16383 && 3 + 12 * nc <= n && (!wc.aset_ms || now - wc.aset_ms > WCDMA_HOLD_MS)) {
            wc.aset_dl[0] = dl0;
            wc.aset_dl[1] = 0;
            wc.aset_n[0] = wc.aset_n[1] = 0;
            wc.aset_ref_psc = -1;
            for (int i = 0; i < nc; i++) {
                const uint8_t *r = p + 3 + 12 * i;
                int ref = r[0] & 1, psc = le16(r + 1) & 0x1FF;
                if (wc.aset_n[0] < 8) wc.aset_psc[0][wc.aset_n[0]++] = psc;
                if (ref) wc.aset_ref_psc = psc;
                wcdma_cell_update(dl0, psc, 0, ref, 1, 0, 0, 0, now);
            }
            wc.aset_ms = now;
            wc.at_ms = now;
            wcdma_apply_aset(now);
        }
    } else if (code == 0x4111 && n >= 4) {
        /* Passive WCDMA Neighbor Set: p[0]=nfreq, each freq: u16 DL UARFCN, u8 nc, then nc * 7B (u16 PSC, u8, u32 pos). */
        int nf = p[0], off = 1, any = 0;
        for (int f = 0; f < nf && off + 3 <= n; f++) {
            int dl = le16(p + off), nc = p[off + 2];
            off += 3;
            if (off + nc * 7 > n) break;
            for (int i = 0; i < nc; i++) {
                int psc = le16(p + off + i * 7) & 0x1FF;
                wcdma_cell_update(dl, psc, 2, 0, 0, 0, 0, 0, now);
                any = 1;
            }
            off += nc * 7;
        }
        if (any) wc.at_ms = now;
    } else if (code == 0x410D && n >= 12) {
        int max_tx = (int16_t)le16(p);
        int off = (int8_t)p[10];
        int max_pre = p[11];
        if (max_tx >= -50 && max_tx <= 33 && max_pre >= 1 && max_pre <= 64) {
            wc.has_prach = 1;
            wc.rach_max_tx = max_tx;
            wc.rach_offset = off;
            wc.rach_max = max_pre;
            wc.prach_ms = now;
            wc.at_ms = now;
        }
    } else if (code == 0x4160 && n >= 17) {
        wc.has_rach = 1;
        wc.rach_len = p[0];
        wc.rach_preambles = p[1];
        wc.rach_aich = p[2];
        wc.rach_tx = (int8_t)p[16];
        wc.rach_ms = now;
        wc.at_ms = now;
    } else if (code == 0x41AC && n >= 7 && p[0] == 1) {
        int np = p[1], dl0 = le16(p + 2), ns = p[4], dl1 = le16(p + 5);
        if (7 + 12 * (np + ns) <= n) {
            wc.aset_dl[0] = (dl0 >= 1 && dl0 <= 16383) ? dl0 : 0;
            wc.aset_dl[1] = (dl1 >= 1 && dl1 <= 16383) ? dl1 : 0;
            wc.aset_n[0] = 0;
            wc.aset_n[1] = 0;
            wc.aset_ref_psc = -1;
            for (int i = 0; i < np; i++) {
                const uint8_t *r = p + 7 + 12 * i;
                int ref = r[0] & 1, psc = le16(r + 1) & 0x1FF;
                if (wc.aset_n[0] < 8) wc.aset_psc[0][wc.aset_n[0]++] = psc;
                if (ref) wc.aset_ref_psc = psc;
                if (wc.aset_dl[0]) wcdma_cell_update(wc.aset_dl[0], psc, 0, ref, 1, 0, 0, 0, now);
            }
            for (int i = 0; i < ns; i++) {
                const uint8_t *r = p + 7 + 12 * (np + i);
                int psc = le16(r + 1) & 0x1FF;
                if (wc.aset_n[1] < 8) wc.aset_psc[1][wc.aset_n[1]++] = psc;
                if (wc.aset_dl[1]) wcdma_cell_update(wc.aset_dl[1], psc, 1, 0, 1, 0, 0, 0, now);
            }
            wc.aset_ms = now;
            wc.at_ms = now;
            wcdma_apply_aset(now);
        }
    } else if (code == 0x4005 && n >= 2) {
        int ver = p[0] >> 6, nw = p[0] & 0x3F;
        int off = ver == 2 ? 7 : 2;
        int stride = ver == 2 ? 16 : ver == 1 ? 11 : 10;
        if (ver <= 2 && nw > 0 && off + nw * stride <= n) {
            for (int i = 0; i < nw; i++) {
                const uint8_t *r = p + off + i * stride;
                int uarfcn = le16(r), psc = le16(r + 2) & 0x1FF;
                double rscp = (double)(int8_t)r[4] - 21.0;
                double ecio = (double)(int8_t)r[7] / 2.0;
                /* First entry is the serving cell during idle/FACH cell reselection. */
                int set = (i == 0 && wc.rrc != 3) ? 0 : 2;
                wcdma_cell_update(uarfcn, psc, set, i == 0 && set == 0, 0, 1, rscp, ecio, now);
            }
            wc.at_ms = now;
        }
    } else if (code == 0x4176 && n >= 10) {
        int ver = p[0], sub_id = p[4], sub_ver = p[5], ns = p[8];
        int stride = (ver == 2 || sub_ver == 2) ? 55 : (ver == 3 || sub_ver == 3) ? 66 : 0;
        if (sub_id == 1 && stride > 0 && ns > 0 && 10 + ns * stride <= n) {
            int any = 0;
            for (int i = 0; i < ns; i++) {
                const uint8_t *r = p + 10 + i * stride;
                uint8_t mask = r[0];
                int tx_on = (r[4] >> 6) & 1;
                int16_t c0ch0 = (int16_t)le16(r + 6);
                int16_t c1ch0 = (int16_t)le16(r + 8);
                int16_t c0ch1 = (int16_t)le16(r + 14);
                int16_t tx0 = (int16_t)le16(r + 22);
                if ((mask & 1) && c0ch0 > -512 && c0ch0 < 512) {
                    mean_add(&wc.rssi_c0[0], (c0ch0 - 548.0) / 10.0);
                    any = 1;
                }
                if ((mask & 0x10) && c0ch1 > -512 && c0ch1 < 512) {
                    mean_add(&wc.rssi_c0[1], (c0ch1 - 548.0) / 10.0);
                    any = 1;
                }
                if ((mask & 2) && c1ch0 > -512 && c1ch0 < 512) {
                    mean_add(&wc.rssi_c1, (c1ch0 - 548.0) / 10.0);
                    any = 1;
                }
                if (tx_on && tx0 > -512 && tx0 < 550) {
                    double pwr = (tx0 - 188.0) / 10.0;
                    if (pwr >= -70.0 && pwr <= 35.0) {
                        mean_add(&wc.tx_pwr, pwr);
                        any = 1;
                    }
                }
            }
            if (any) wc.at_ms = now;
        }
    } else if (code == 0x4179 && n >= 14) {
        int ver = p[0], tbl = p[1];
        int hdr = 0, nt = 0, lead = 0, uarfcn_off = 0, max_car = 0;
        const int task_sz = 11, agc_off = 3;
        if (ver == 5 && n >= 28) { hdr = 28; nt = p[26]; lead = 12; uarfcn_off = 16; max_car = 3; }
        else if (ver == 7 && n >= 18) { hdr = 18; nt = p[16]; lead = 12; uarfcn_off = 12; max_car = 2; }
        else if (ver == 8) { hdr = 14; nt = p[12]; lead = 4; uarfcn_off = 8; max_car = 1; }
        if (hdr > 0 && nt > 0 && hdr + nt * task_sz <= n) {
            int foff = hdr + nt * task_sz;
            int any = 0;
            for (int i = 0; i < nt; i++) {
                const uint8_t *t = p + hdr + i * task_sz;
                int coh = t[0], noncoh = t[1];
                int rxd = t[2] & 3;
                int car = (t[2] >> 5) & 1;
                int psc = (le16(t + 6) >> 4) & 0x1FF;
                int st = t[10] & 7;
                int fsz = lead + (rxd == 3 ? 96 : 48);
                if (foff + fsz > n) break;
                uint32_t tot_e = le32(p + foff);
                uint32_t peak0 = le32(p + foff + lead + 24);
                if (rxd == 3) {
                    uint32_t peak1 = le32(p + foff + lead + 48 + 24);
                    if (peak1 > peak0) peak0 = peak1;
                }
                foff += fsz;
                if (car >= max_car) continue;
                int uarfcn = le16(p + uarfcn_off + 2 * car);
                if (uarfcn <= 0 || uarfcn > 16383) continue;
                int16_t agc0 = (int16_t)le16(p + agc_off + 4 * car);
                int16_t agc1 = (int16_t)le16(p + agc_off + 4 * car + 2);
                int have_rssi = 0;
                double rssi = 0;
                if (agc0 > -512 && agc0 < 512) { rssi = (agc0 - 548.0) / 10.0; have_rssi = 1; }
                if (agc1 > -512 && agc1 < 512) {
                    double r1 = (agc1 - 548.0) / 10.0;
                    if (!have_rssi || r1 > rssi) { rssi = r1; have_rssi = 1; }
                }
                if (!have_rssi) continue;
                uint32_t e = tot_e > 0 ? tot_e : peak0;
                double ecio = 0;
                if (wcdma_pn_ecio(tbl, e, coh, noncoh, rxd == 3, &ecio) != 0) continue;
                double rscp = rssi + ecio;
                int set = st == 0 ? (car == 0 ? 0 : 1) : (st == 4 ? 3 : 2);
                wcdma_cell_update(uarfcn, psc, set, 0, 1, 1, rscp, ecio, now);
                any = 1;
            }
            if (any) {
                wc.at_ms = now;
                wcdma_apply_aset(now);
            }
        }
    } else if (code == 0x4023 && n >= 15 + 34 && (p[0] == 7 || p[0] == 8)) {
        int ns = p[1];
        if (ns > 50) ns = 50;
        uint16_t slot_pilot = le16(p + 9);
        uint16_t wt_pilot = le16(p + 11);
        int slot_fmt = (p[14] >> 1) & 0x0F;
        int any = 0;
        for (int i = 0; i < ns && 15 + (i + 1) * 34 <= n; i++) {
            const uint8_t *r = p + 15 + i * 34;
            uint16_t wt_ntio = le16(r);
            uint32_t wt_tamp = le32(r + 2);
            uint16_t fpc = le16(r + 8);
            uint16_t rtcp = le16(r + 12);
            uint16_t valid = le16(r + 16) & 0x7FFFu;
            if (slot_fmt >= 1 && slot_fmt <= 12 && slot_pilot > 0 && wt_pilot > 0 && wt_ntio > 0 && wt_tamp > 0) {
                double sir = 10.0 * (log10((double)slot_pilot) + log10((double)wt_tamp)
                                   - log10((double)wt_pilot) - log10((double)wt_ntio)
                                   + 0.6020599913279624 - log10((double)slot_fmt)
                                   - 2.0 * WCDMA_SIR_CORR[slot_fmt - 1]);
                if (sir >= -30.0 && sir <= 40.0) {
                    mean_add(&wc.sir, sir);
                    any = 1;
                }
            }
            if (valid > 0) {
                int slots = wcdma_pop15(valid);
                wc.tpc_dl_up += wcdma_pop15(fpc & valid);
                wc.tpc_dl_all += slots;
                wc.tpc_ul_up += wcdma_pop15(rtcp & valid);
                wc.tpc_ul_all += slots;
                any = 1;
            }
        }
        if (any) wc.at_ms = now;
    } else if (code == 0x4222 && n >= 5 && (p[0] >= 4 && p[0] <= 15)) {
        int ver = p[0];
        if (ver == 5 || ver == 7) {
            /* 4-B header, 16 B per sample: HS-SCCH order +1.4, SCCH valid +4.1, DSCH status +4.2, 16QAM +5.6,
             * 15-bit TB size +7. */
            int ns = p[1] & 0x7F;
            if (ns > 0 && 4 + ns * 16 == n) {
                wc.hs_nc = 1;
                wc.hs_seen = 1;
                wc.hs_ms = now;
                wc.at_ms = now;
                struct wcdma_hs_cc *cc = &wc.hs[0];
                for (int s = 0; s < ns; s++) {
                    const uint8_t *r = p + 4 + s * 16;
                    int order = (r[1] >> 4) & 1;
                    int scch_valid = (r[4] >> 1) & 1;
                    if (!scch_valid || order) continue;
                    if (wcdma_hs_tb(cc, (r[4] >> 2) & 3, le16(r + 7) & 0x7FFFu)) cc->mods[(r[5] >> 6) & 1]++;
                }
            }
        } else if (ver == 4) {
            /* Samples from 32 B (wcdma_hs_sample): status +8 (SCCH valid bit 1, two blocks bit 2), order +10.2, TB1
             * size +14, TB2 size +16 (status +8, as in v9/v10), read with MIMO (header bit 33). */
            int ns = p[1];
            int mimo = (p[4] >> 1) & 1;
            if (ns > 0 && wcdma_hs_walk(p, n, 5, ns, 32, 8, 10)) {
                wc.hs_nc = 1;
                wc.hs_qam64 = (p[4] >> 3) & 1;
                wc.hs_seen = 1;
                wc.hs_ms = now;
                wc.at_ms = now;
                struct wcdma_hs_cc *cc = &wc.hs[0];
                for (int s = 0, at = 5; s < ns; s++) {
                    const uint8_t *r = p + at;
                    at += wcdma_hs_sample(r, n - at, 32, 8, 10);
                    int scch_valid = (r[8] >> 1) & 1;
                    int order = (r[10] >> 2) & 1;
                    if (!scch_valid || order) continue;
                    wcdma_hs_tb(cc, (r[8] >> 3) & 3, le16(r + 14));
                    if (mimo && ((r[8] >> 2) & 1)) wcdma_hs_tb(cc, (r[8] >> 5) & 3, le16(r + 16));
                }
            }
        } else if ((ver == 6 || ver == 8) && n >= 6) {
            /* Samples from 19 B (wcdma_hs_sample): status +4, order +6.2, TB size +10; no second block's size, so
             * MIMO and DC records are not read. */
            int ns = p[1];
            int cat = (p[5] >> 3) & 0x1F;
            if (ns > 0 && !(p[4] & 2) && !(p[5] & 1) && wcdma_hs_walk(p, n, 6, ns, 19, 4, 6)) {
                wc.hs_nc = 1;
                if (cat > 0) wc.hs_cat = cat;
                wc.hs_qam64 = (p[4] >> 3) & 1;
                wc.hs_seen = 1;
                wc.hs_ms = now;
                wc.at_ms = now;
                struct wcdma_hs_cc *cc = &wc.hs[0];
                for (int s = 0, at = 6; s < ns; s++) {
                    const uint8_t *r = p + at;
                    at += wcdma_hs_sample(r, n - at, 19, 4, 6);
                    int scch_valid = (r[4] >> 1) & 1;
                    int order = (r[6] >> 2) & 1;
                    if (!scch_valid || order) continue;
                    wcdma_hs_tb(cc, (r[4] >> 3) & 3, le16(r + 10));
                }
            }
        } else if ((ver == 9 || ver == 10) && n >= 6) {
            /* 51 B per sample. One carrier: status byte at +4, or at +8 with MIMO CQI reporting (header bit 33); then
             * the status byte also holds a 2-block flag (bit 2) and the TB2 status (bits 5–6), and the TB2 size
             * follows the TB1 size (status +8). DC-HSDPA: a byte of carrier-present bits, then a 25-B block per
             * carrier with the status at +4. With MIMO a DC block is 31 B and two do not fit the sample: such
             * records are not read. */
            int ns = p[1];
            int mimo = (p[4] >> 1) & 1;
            int dc = p[5] & 1;
            int cat = (p[5] >> 3) & 0x1F;
            if (ns > 0 && 6 + ns * 51 == n && !(dc && mimo)) {
                wc.hs_nc = dc ? 2 : 1;
                if (cat > 0) wc.hs_cat = cat;
                wc.hs_qam64 = (p[4] >> 3) & 1;
                wc.hs_seen = 1;
                wc.hs_ms = now;
                wc.at_ms = now;
                for (int s = 0; s < ns; s++) {
                    const uint8_t *r = p + 6 + s * 51;
                    for (int c = 0; c < (dc ? 2 : 1); c++) {
                        if (dc && !((r[0] >> c) & 1)) continue;
                        const uint8_t *b = dc ? r + 5 + 25 * c : r + (mimo ? 8 : 4);
                        int scch_valid = (b[0] >> 1) & 1;
                        int order = (b[2] >> 2) & 1;
                        if (!scch_valid || order) continue;
                        struct wcdma_hs_cc *cc = &wc.hs[c];
                        wcdma_hs_tb(cc, (b[0] >> 3) & 3, le16(b + 6));
                        if (mimo && ((b[0] >> 2) & 1)) wcdma_hs_tb(cc, (b[0] >> 5) & 3, le16(b + 8));
                    }
                }
            }
        } else if (ver >= 11 && n >= 6) {
            int ns = ver == 11 ? p[1] : (p[1] & 0x1F);
            int nc = ((p[3] >> 6) & 3) + 1;
            int qam64 = (p[4] >> 4) & 1;
            int cat = (p[5] >> 3) & 0x1F;
            int stride = ver == 11 ? 25 : ver == 12 ? 29 : ver == 13 ? 33 : 41;
            if (ns > 0 && nc >= 1 && nc <= 4 && 6 + ns * nc * stride <= n) {
                wc.hs_nc = nc;
                if (cat > 0) wc.hs_cat = cat;
                if (ver >= 14) wc.hs_qam64 = qam64;
                wc.hs_seen = 1;
                wc.hs_ms = now;
                wc.at_ms = now;
                for (int s = 0; s < ns; s++) {
                    for (int c = 0; c < nc; c++) {
                        if (c >= WCDMA_HS_CARRIERS) continue;
                        const uint8_t *r = p + 6 + (s * nc + c) * stride;
                        struct wcdma_hs_cc *cc = &wc.hs[c];
                        if (ver >= 14) {
                            /* Final CQI (9-bit Q4): at +35.7 in v14, +37.1 in v15. */
                            unsigned cqi_raw = ver == 14
                                ? ((unsigned)(le16(r + 35) >> 7) & 0x1FFu)
                                : ((unsigned)(le16(r + 37) >> 1) & 0x1FFu);
                            if (cqi_raw > 0 && cqi_raw <= 30 * 16)
                                mean_add(&cc->cqi, cqi_raw / 16.0);
                        }
                        int scch_valid = (r[2] >> 5) & 1;
                        int dsch_ok = (r[2] >> 6) & 1;
                        int order = ver >= 14 ? ((r[3] >> 4) & 1) : 0;
                        if (!scch_valid || order) continue;
                        uint16_t tbs = le16(r + 8);
                        cc->bits_sched += tbs;
                        if (dsch_ok) { cc->tb_pass++; cc->bits_pass += tbs; }
                        else cc->tb_fail++;
                        if (ver >= 14) {
                            int codes = (r[4] >> 4) & 0x0F;
                            int mod = r[5] & 3;
                            int harq = (r[5] >> 2) & 7;
                            int ndi = (r[6] & 1) + 1; /* 1 or 2; 0 means unseen */
                            if (cc->last_ndi[harq] != ndi) {
                                if (dsch_ok) cc->new_pass++;
                                else cc->new_fail++;
                                cc->last_ndi[harq] = ndi;
                            }
                            if (mod < 3) cc->mods[mod]++;
                            if (codes >= 1 && codes <= 15) mean_add(&cc->codes, codes);
                        }
                    }
                }
            }
        }
    } else if (code == 0x421C && n >= 4) {
        int ver = p[0] & 0x1F, ns = p[1], any = 0;
        if ((ver == 2 || ver == 3 || ver == 4) && n >= 5) {
            int stride = ver == 4 ? 20 : 18, shift = ver == 4 ? 2 : 0;
            if (ns > 0 && 5 + ns * stride <= n) {
                for (int i = 0; i < ns; i++) {
                    const uint8_t *r = p + 5 + i * stride + shift;
                    int valid_mask = (r[0] >> 1) & 0x0F;
                    int cqi0 = (le16(r) >> 5) & 0x1F;
                    int cqi1 = (le16(r + 1) >> 2) & 0x1F;
                    if ((valid_mask & 1) && cqi0 >= 1 && cqi0 <= 30) { mean_add(&wc.dpcch_cqi[0], cqi0); any = 1; }
                    if ((valid_mask & 2) && cqi1 >= 1 && cqi1 <= 30) { mean_add(&wc.dpcch_cqi[1], cqi1); any = 1; }
                    int ack0 = r[4] & 7;
                    if (ack0 == 1) { wc.hs_dtx++; any = 1; }
                    else if (ack0 == 2) { wc.hs_ack++; any = 1; }
                    else if (ack0 == 3) { wc.hs_nack++; any = 1; }
                }
            }
        } else if ((ver == 0 || ver == 1 || ver == 5) && ns > 0) {
            const int stride = 10;
            if (4 + ns * stride <= n) {
                for (int i = 0; i < ns; i++) {
                    const uint8_t *r = p + 4 + i * stride;
                    /* Only v0 has a separate CQI number. */
                    if (ver == 0) {
                        int cqi = (int)bits(r, 1, 8);
                        if (cqi >= 1 && cqi <= 30) { mean_add(&wc.dpcch_cqi[0], cqi); any = 1; }
                    }
                    int ack = (r[1] >> 4) & 0x0F;
                    if (ver == 0) {
                        if (ack == 0) { wc.hs_ack++; any = 1; }
                        else if (ack == 1) { wc.hs_nack++; any = 1; }
                        else if (ack == 2) { wc.hs_ack += 2; any = 1; }
                        else if (ack == 3 || ack == 4) { wc.hs_ack++; wc.hs_nack++; any = 1; }
                        else if (ack == 5) { wc.hs_nack += 2; any = 1; }
                        else if (ack == 8) { wc.hs_dtx++; any = 1; }
                    } else {
                        if (ack == 0 || ack == 8) { wc.hs_ack++; any = 1; }
                        else if (ack == 1 || ack == 9) { wc.hs_nack++; any = 1; }
                        else if (ack == 2 || ack == 10) { wc.hs_ack += 2; any = 1; }
                        else if (ack == 3 || ack == 4 || ack == 11 || ack == 12) { wc.hs_ack++; wc.hs_nack++; any = 1; }
                        else if (ack == 5 || ack == 13) { wc.hs_nack += 2; any = 1; }
                        else if (ack == 14) { wc.hs_dtx++; any = 1; }
                    }
                }
            }
        }
        if (any) { wc.hs_seen = 1; wc.hs_ms = now; wc.at_ms = now; }
    } else if (code == 0x4345 && n >= 65 && p[0] == 1) {
        int tti = ((p[3] >> 4) & 1) ? 10 : 2;
        int nfr = p[4];
        uint16_t sum_sg = le16(p + 13);
        int new_tx = p[15], retx = p[16], dtx = p[17];
        uint16_t sum_etfci = le16(p + 21);
        uint16_t raw_b = le16(p + 23), sched_b = le16(p + 25), ns_b = le16(p + 27);
        int16_t sum_dpcch = (int16_t)le16(p + 35);
        int happy = p[57];
        wc.ul_tti = tti;
        wc.ul_bits_raw += (double)raw_b * 64.0;
        wc.ul_bits_mac += (double)(sched_b + ns_b) * 64.0;
        wc.ul_new += new_tx;
        wc.ul_retx += retx;
        wc.ul_dtx += dtx;
        wc.ul_frames += nfr;
        wc.ul_happy += happy;
        if (new_tx + retx > 0) {
            wc.ul_etfci_sum += sum_etfci;
            wc.ul_etfci_n += new_tx + retx;
        }
        if (nfr > 0) {
            wc.ul_sg_sum += sum_sg;
            wc.ul_sg_n += nfr;
            wc.ul_dpcch_sum += sum_dpcch;
            wc.ul_dpcch_n += nfr;
        }
        wc.ul_seen = 1;
        wc.ul_4345_seen = 1;
        wc.ul_ms = now;
        wc.at_ms = now;
    } else if (code == 0x4344 && n >= 6 && p[0] >= 1 && p[0] <= 6) {
        int hdr = (p[0] == 2 || p[0] == 5) ? 7 : 6;
        int stride = p[0] == 6 ? 12 : 9;
        int ns = p[2] & 0x3F;
        int tti = ((p[2] >> 6) & 1) ? 10 : 2;
        if (ns > 0 && hdr + ns * stride <= n) {
            wc.ul_tti = tti;
            for (int i = 0; i < ns; i++) {
                const uint8_t *r = p + hdr + i * stride;
                int hich = r[0] & 3;
                if (hich == 1) wc.ul_hich_ack++;
                else if (hich == 2) wc.ul_hich_nack++;
                if (!wc.ul_4345_seen) {
                    int dtx = (r[0] >> 4) & 1;
                    int happy = (r[0] >> 6) & 1;
                    int retx_ctr = r[5] & 0x0F;
                    int sg = r[6] & 0x3F;
                    int etfci = r[8] & 0x7F;
                    wc.ul_frames++;
                    if (happy) wc.ul_happy++;
                    wc.ul_sg_sum += sg;
                    wc.ul_sg_n++;
                    if (dtx) wc.ul_dtx++;
                    else {
                        if (retx_ctr > 0) wc.ul_retx++;
                        else wc.ul_new++;
                        wc.ul_etfci_sum += etfci;
                        wc.ul_etfci_n++;
                    }
                }
            }
            wc.ul_seen = 1;
            wc.ul_ms = now;
            wc.at_ms = now;
        }
    } else if (code == 0x4342 && n >= 6 && p[0] == 1) {
        int nfr = p[3] & 0x3F;
        if (nfr > 0 && 6 + nfr * 4 <= n) {
            int any = 0;
            for (int i = 0; i < nfr; i++) {
                const uint8_t *r = p + 6 + i * 4;
                int on = r[3] & 1;
                int sf = (r[3] >> 4) & 0x0F;
                if (on && sf < 11) {
                    wc.ul_sf_cnt[sf]++;
                    any = 1;
                }
            }
            if (any) { wc.ul_seen = 1; wc.ul_ms = now; wc.at_ms = now; }
        }
    } else if (code == 0x414A && n >= 1) {
        int nch = p[0];
        for (int i = 0; i < nch && 1 + (i + 1) * 23 <= n; i++) {
            const uint8_t *r = p + 1 + i * 23;
            if (r[2] != 5) continue; /* DTCH only */
            wcdma_rlc_update(wc.rlc_dl, r[0], le32(r + 3), le32(r + 7), le16(r + 13), le16(r + 11),
                             now, &wc.rlc_dl_mbps, &wc.rlc_dl_err, &wc.has_rlc_dl_err, &wc.rlc_dl_ms);
            wc.at_ms = now;
        }
    } else if (code == 0x4138 && n >= 1) {
        int nch = p[0];
        for (int i = 0; i < nch && 1 + (i + 1) * 39 <= n; i++) {
            const uint8_t *r = p + 1 + i * 39;
            if (r[2] != 5) continue; /* DTCH only */
            wcdma_rlc_update(wc.rlc_ul, r[0], le32(r + 5), le32(r + 9), le16(r + 13), le16(r + 15),
                             now, &wc.rlc_ul_mbps, &wc.rlc_ul_retx, &wc.has_rlc_ul_retx, &wc.rlc_ul_ms);
            wc.at_ms = now;
        }
    }
}

static int wcdma_cell_cmp(const void *a, const void *b) {
    const struct wcdma_cell_meas *x = *(const struct wcdma_cell_meas *const *)a;
    const struct wcdma_cell_meas *y = *(const struct wcdma_cell_meas *const *)b;
    if (x->set != y->set) return x->set - y->set;
    if (x->ref != y->ref) return y->ref - x->ref;
    if (x->has_level != y->has_level) return y->has_level - x->has_level;
    if (x->has_level && x->rscp != y->rscp) return x->rscp < y->rscp ? 1 : -1;
    return x->psc - y->psc;
}

static void wcdma_win_reset(void) {
    memset(wc.rssi_c0, 0, sizeof wc.rssi_c0);
    memset(&wc.rssi_c1, 0, sizeof wc.rssi_c1);
    memset(&wc.tx_pwr, 0, sizeof wc.tx_pwr);
    memset(&wc.sir, 0, sizeof wc.sir);
    wc.tpc_dl_up = wc.tpc_dl_all = wc.tpc_ul_up = wc.tpc_ul_all = 0;
    wc.trch_rx = wc.trch_err = 0;
    for (int c = 0; c < WCDMA_HS_CARRIERS; c++) {
        int ndi[8];
        memcpy(ndi, wc.hs[c].last_ndi, sizeof ndi);
        memset(&wc.hs[c], 0, sizeof wc.hs[c]);
        memcpy(wc.hs[c].last_ndi, ndi, sizeof ndi);
        memset(&wc.dpcch_cqi[c], 0, sizeof wc.dpcch_cqi[c]);
    }
    wc.hs_ack = wc.hs_nack = wc.hs_dtx = 0;
    wc.hs_seen = 0;
    wc.ul_bits_raw = wc.ul_bits_mac = 0;
    wc.ul_new = wc.ul_retx = wc.ul_dtx = wc.ul_frames = wc.ul_happy = 0;
    wc.ul_etfci_sum = wc.ul_sg_sum = wc.ul_dpcch_sum = 0;
    wc.ul_etfci_n = wc.ul_sg_n = wc.ul_dpcch_n = 0;
    wc.ul_hich_ack = wc.ul_hich_nack = 0;
    memset(wc.ul_sf_cnt, 0, sizeof wc.ul_sf_cnt);
    wc.ul_seen = 0;
    wc.ul_4345_seen = 0;
}

/* The "wcdma" part of the stats, while WCDMA logs arrive. */
static size_t wcdma_put(char *out, size_t cap, long now, long ms) {
    size_t o = 0;
#define WPUT(...) do { int wk_ = snprintf(out + o, o < cap ? cap - o : 0, __VA_ARGS__); if (wk_ > 0) o += (size_t)wk_; } while (0)
    /* Update held values from the current window before deciding whether to emit. */
    if (wc.rssi_c0[0].n || wc.rssi_c0[1].n) {
        double r0 = wc.rssi_c0[0].n ? wc.rssi_c0[0].sum / wc.rssi_c0[0].n : 0;
        double r1 = wc.rssi_c0[1].n ? wc.rssi_c0[1].sum / wc.rssi_c0[1].n : 0;
        wc.held_rssi = wc.rssi_c0[0].n && wc.rssi_c0[1].n ? (r0 > r1 ? r0 : r1)
                     : wc.rssi_c0[0].n ? r0 : r1;
        wc.has_held_rssi_rx[0] = wc.rssi_c0[0].n > 0;
        wc.has_held_rssi_rx[1] = wc.rssi_c0[1].n > 0;
        wc.held_rssi_rx[0] = r0;
        wc.held_rssi_rx[1] = r1;
        wc.held_rssi_ms = now;
    }
    if (wc.rssi_c1.n) {
        wc.held_rssi_c1 = wc.rssi_c1.sum / wc.rssi_c1.n;
        wc.held_rssi_c1_ms = now;
    }
    if (wc.tx_pwr.n) {
        wc.held_tx = wc.tx_pwr.sum / wc.tx_pwr.n;
        wc.held_tx_ms = now;
    }
    if (wc.sir.n) {
        wc.held_sir = wc.sir.sum / wc.sir.n;
        wc.held_sir_ms = now;
    }
    if (wc.tpc_dl_all > 0) {
        wc.held_tpc_dl = 100.0 * wc.tpc_dl_up / wc.tpc_dl_all;
        wc.held_tpc_dl_ms = now;
    }
    if (wc.tpc_ul_all > 0) {
        wc.held_tpc_ul = 100.0 * wc.tpc_ul_up / wc.tpc_ul_all;
        wc.held_tpc_ul_ms = now;
    }
    if (wc.trch_rx > 0) {
        wc.held_bler = 100.0 * (double)wc.trch_err / (double)wc.trch_rx;
        wc.held_bler_ms = now;
    }

    if (!wc.at_ms || now - wc.at_ms > WCDMA_HOLD_MS) {
        wcdma_win_reset();
        return 0;
    }
    if (ms <= 0) ms = 1;

    int sep = 0;
#define WSEP() do { if (sep++) WPUT(","); } while (0)
    WPUT(",\"wcdma\":{");

    if (wc.held_tx_ms && now - wc.held_tx_ms <= WCDMA_HOLD_MS) { WSEP(); WPUT("\"tx\":%.1f", wc.held_tx); }
    if (wc.held_sir_ms && now - wc.held_sir_ms <= WCDMA_HOLD_MS) { WSEP(); WPUT("\"sir\":%.2f", wc.held_sir); }
    if (wc.held_bler_ms && now - wc.held_bler_ms <= WCDMA_HOLD_MS) { WSEP(); WPUT("\"bler\":%.2f", wc.held_bler); }
    if (wc.held_tpc_dl_ms && now - wc.held_tpc_dl_ms <= WCDMA_HOLD_MS) { WSEP(); WPUT("\"tpc_dl\":%.1f", wc.held_tpc_dl); }
    if (wc.held_tpc_ul_ms && now - wc.held_tpc_ul_ms <= WCDMA_HOLD_MS) { WSEP(); WPUT("\"tpc_ul\":%.1f", wc.held_tpc_ul); }
    if (wc.rrc_ms && wc.rrc >= 0 && wc.rrc <= 5) { WSEP(); WPUT("\"rrc\":\"%s\"", WCDMA_RRC_NAMES[wc.rrc]); }
    if (wc.has_dpch && now - wc.dpch_ms <= WCDMA_HOLD_MS) {
        WSEP(); WPUT("\"pca\":%d", wc.pca);
        if (wc.tpc_step > 0) WPUT(",\"tpc_step\":%d", wc.tpc_step);
    }
    if (wc.held_rssi_ms && now - wc.held_rssi_ms <= WCDMA_HOLD_MS) {
        WSEP(); WPUT("\"rssi\":%.1f", wc.held_rssi);
        if (wc.has_held_rssi_rx[0] || wc.has_held_rssi_rx[1]) {
            WPUT(",\"rssi_rx\":[");
            if (wc.has_held_rssi_rx[0]) WPUT("%.1f", wc.held_rssi_rx[0]); else WPUT("null");
            WPUT(",");
            if (wc.has_held_rssi_rx[1]) WPUT("%.1f", wc.held_rssi_rx[1]); else WPUT("null");
            WPUT("]");
        }
    }
    if (wc.held_rssi_c1_ms && now - wc.held_rssi_c1_ms <= WCDMA_HOLD_MS) { WSEP(); WPUT("\"rssi_c1\":%.1f", wc.held_rssi_c1); }

    /* RACH parameters */
    if (wc.has_prach) {
        WSEP(); WPUT("\"rach_max\":%d,\"rach_offset\":%d,\"rach_max_tx\":%d", wc.rach_max, wc.rach_offset, wc.rach_max_tx);
    }
    if (wc.has_rach) {
        WSEP(); WPUT("\"rach_tx\":%d,\"rach_preambles\":%d,\"rach_len\":%d,\"rach_aich\":%d",
                     wc.rach_tx, wc.rach_preambles, wc.rach_len, wc.rach_aich);
    }

    /* Measured cells: Active Set (primary & DC secondary), monitored, detected */
    const struct wcdma_cell_meas *list[WCDMA_CELLS];
    int ncells = 0;
    for (int i = 0; i < WCDMA_CELLS; i++) {
        if (wc.cells[i].used && now - wc.cells[i].seen_ms <= WCDMA_HOLD_MS) list[ncells++] = &wc.cells[i];
    }
    if (ncells > 0) qsort(list, (size_t)ncells, sizeof list[0], wcdma_cell_cmp);

    /* Serving cell identity (0x4127). After a soft handover in DCH, 0x4127 may still name the previous PSC:
     * if live ASET measurements disagree with it, keep PLMN/LAC/RAC and omit the stale cell id / PSC. */
    if (wc.has_cell && wc.cell_dl > 0) {
        int has_aset = 0, matches_aset = 0;
        for (int i = 0; i < ncells; i++) {
            if (list[i]->set == 0 && list[i]->has_level) {
                has_aset = 1;
                if (list[i]->uarfcn == wc.cell_dl && list[i]->psc == wc.cell_psc) matches_aset = 1;
            }
        }
        int cell_current = !has_aset || matches_aset;
        int dl = cell_current ? wc.cell_dl : list[0]->uarfcn;
        int psc = cell_current ? wc.cell_psc : list[0]->psc;
        WSEP();
        WPUT("\"cell\":{\"dl\":%d,\"psc\":%d", dl, psc);
        if (cell_current && wc.cell_ul > 0) WPUT(",\"ul\":%d", wc.cell_ul);
        if (cell_current && wc.cell_id > 0) WPUT(",\"cid\":%u", wc.cell_id);
        if (wc.cell_lac >= 0) WPUT(",\"lac\":%d", wc.cell_lac);
        if (wc.cell_rac >= 0) WPUT(",\"rac\":%d", wc.cell_rac);
        if (wc.mcc[0]) WPUT(",\"mcc\":\"%s\"", wc.mcc);
        if (wc.mnc[0]) WPUT(",\"mnc\":\"%s\"", wc.mnc);
        WPUT("}");
    }

    if (ncells > 0) {
        if (ncells > 16) ncells = 16;
        WSEP();
        WPUT("\"cells\":[");
        for (int i = 0; i < ncells; i++) {
            const struct wcdma_cell_meas *c = list[i];
            if (i) WPUT(",");
            if (c->has_level) WPUT("[%d,%d,%.1f,%.1f,%d]", c->uarfcn, c->psc, c->rscp, c->ecio, c->set);
            else WPUT("[%d,%d,null,null,%d]", c->uarfcn, c->psc, c->set);
        }
        WPUT("]");
    }

    /* HSDPA / DC-HSDPA */
    if (wc.hs_seen || (wc.hs_ms && now - wc.hs_ms <= WCDMA_HOLD_MS && wc.hs_cat > 0)) {
        double pass_bits = 0, sched_bits = 0;
        long tb_pass = 0, tb_fail = 0, new_pass = 0, new_fail = 0;
        long mods[3] = { 0, 0, 0 };
        struct mean cqi = { 0, 0 }, codes = { 0, 0 };
        int active_cc = 0;
        for (int c = 0; c < WCDMA_HS_CARRIERS; c++) {
            struct wcdma_hs_cc *cc = &wc.hs[c];
            pass_bits += cc->bits_pass;
            sched_bits += cc->bits_sched;
            tb_pass += cc->tb_pass;
            tb_fail += cc->tb_fail;
            new_pass += cc->new_pass;
            new_fail += cc->new_fail;
            for (int m = 0; m < 3; m++) mods[m] += cc->mods[m];
            if (cc->cqi.n) mean_join(&cqi, cc->cqi);
            else if (wc.dpcch_cqi[c].n) mean_join(&cqi, wc.dpcch_cqi[c]);
            mean_join(&codes, cc->codes);
            if (cc->tb_pass + cc->tb_fail > 0 || cc->cqi.n > 0 || wc.dpcch_cqi[c].n > 0) active_cc++;
        }
        WSEP();
        WPUT("\"hsdpa\":{\"mbps\":%.3f,\"mbps_sched\":%.3f", pass_bits / (ms * 1000.0), sched_bits / (ms * 1000.0));
        if (tb_pass + tb_fail > 0) WPUT(",\"bler\":%.2f", 100.0 * tb_fail / (tb_pass + tb_fail));
        if (new_pass + new_fail > 0) WPUT(",\"ibler\":%.2f", 100.0 * new_fail / (new_pass + new_fail));
        if (cqi.n) WPUT(",\"cqi\":%.1f", cqi.sum / cqi.n);
        if (codes.n) WPUT(",\"codes\":%.1f", codes.sum / codes.n);
        int top_mod = wcdma_top(mods, 3);
        if (top_mod >= 0) WPUT(",\"mod\":\"%s\",\"mods\":[%ld,%ld,%ld]", WCDMA_MOD_NAMES[top_mod], mods[0], mods[1], mods[2]);
        if (wc.hs_cat > 0) WPUT(",\"cat\":%d", wc.hs_cat);
        if (wc.hs_qam64) WPUT(",\"qam64\":true");
        if (wc.hs_nc >= 2 || (wc.aset_ms && now - wc.aset_ms <= WCDMA_HOLD_MS && wc.aset_n[1] > 0)) WPUT(",\"dc\":true");
        long htot = wc.hs_ack + wc.hs_nack + wc.hs_dtx;
        if (htot > 0) {
            WPUT(",\"ack\":%.1f,\"nack\":%.1f,\"dtx\":%.1f",
                 100.0 * wc.hs_ack / htot, 100.0 * wc.hs_nack / htot, 100.0 * wc.hs_dtx / htot);
        }
        if (active_cc > 0) {
            WPUT(",\"cc\":[");
            for (int c = 0, out_c = 0; c < WCDMA_HS_CARRIERS; c++) {
                struct wcdma_hs_cc *cc = &wc.hs[c];
                long tb = cc->tb_pass + cc->tb_fail;
                struct mean cq = cc->cqi.n ? cc->cqi : wc.dpcch_cqi[c];
                if (tb == 0 && !cq.n) continue;
                if (out_c++) WPUT(",");
                WPUT("{\"i\":%d,\"tb\":%ld,\"mbps\":%.3f,\"mbps_sched\":%.3f",
                     c, tb, cc->bits_pass / (ms * 1000.0), cc->bits_sched / (ms * 1000.0));
                if (tb > 0) WPUT(",\"bler\":%.2f", 100.0 * cc->tb_fail / tb);
                if (cq.n) WPUT(",\"cqi\":%.1f", cq.sum / cq.n);
                if (cc->codes.n) WPUT(",\"codes\":%.1f", cc->codes.sum / cc->codes.n);
                int cm = wcdma_top(cc->mods, 3);
                if (cm >= 0) WPUT(",\"mod\":\"%s\",\"mods\":[%ld,%ld,%ld]", WCDMA_MOD_NAMES[cm], cc->mods[0], cc->mods[1], cc->mods[2]);
                WPUT("}");
            }
            WPUT("]");
        }
        WPUT("}");
    }

    /* HSUPA / EUL */
    if (wc.ul_seen) {
        WSEP();
        WPUT("\"hsupa\":{");
        int usep = 0;
#define USEP() do { if (usep++) WPUT(","); } while (0)
        if (wc.ul_4345_seen) {
            USEP(); WPUT("\"mbps\":%.3f,\"mbps_phy\":%.3f", wc.ul_bits_mac / (ms * 1000.0), wc.ul_bits_raw / (ms * 1000.0));
        }
        if (wc.ul_tti > 0) { USEP(); WPUT("\"tti\":%d", wc.ul_tti); }
        long tx_tot = wc.ul_new + wc.ul_retx;
        if (tx_tot > 0) { USEP(); WPUT("\"retx\":%.2f", 100.0 * wc.ul_retx / tx_tot); }
        long all_tti = tx_tot + wc.ul_dtx;
        if (all_tti > 0) { USEP(); WPUT("\"dtx\":%.1f", 100.0 * wc.ul_dtx / all_tti); }
        if (wc.ul_etfci_n > 0) { USEP(); WPUT("\"etfci\":%.1f", wc.ul_etfci_sum / wc.ul_etfci_n); }
        if (wc.ul_sg_n > 0) { USEP(); WPUT("\"sg\":%.1f", wc.ul_sg_sum / wc.ul_sg_n); }
        if (wc.ul_frames > 0) { USEP(); WPUT("\"happy\":%.1f", 100.0 * wc.ul_happy / wc.ul_frames); }
        if (wc.ul_dpcch_n > 0) { USEP(); WPUT("\"dpcch\":%.1f", wc.ul_dpcch_sum / wc.ul_dpcch_n); }
        long hich = wc.ul_hich_ack + wc.ul_hich_nack;
        if (hich > 0) {
            USEP(); WPUT("\"ack\":%.1f,\"nack\":%.1f", 100.0 * wc.ul_hich_ack / hich, 100.0 * wc.ul_hich_nack / hich);
        }
        int top_sf = wcdma_top(wc.ul_sf_cnt, 11);
        if (top_sf >= 0) {
            const char *umod = top_sf == 0 ? "16QAM" : top_sf <= 3 ? "QPSK" : "BPSK";
            USEP(); WPUT("\"sf\":\"%s\",\"mod\":\"%s\"", WCDMA_SF_NAMES[top_sf], umod);
        }
#undef USEP
        WPUT("}");
    }

    /* RLC AM L2 throughput */
    if (wc.rlc_dl_ms && now - wc.rlc_dl_ms <= WCDMA_HOLD_MS) {
        WSEP(); WPUT("\"rlc_dl\":%.3f", wc.rlc_dl_mbps);
        if (wc.has_rlc_dl_err) WPUT(",\"rlc_dl_err\":%.2f", wc.rlc_dl_err);
    }
    if (wc.rlc_ul_ms && now - wc.rlc_ul_ms <= WCDMA_HOLD_MS) {
        WSEP(); WPUT("\"rlc_ul\":%.3f", wc.rlc_ul_mbps);
        if (wc.has_rlc_ul_retx) WPUT(",\"rlc_ul_retx\":%.2f", wc.rlc_ul_retx);
    }

    WPUT("}");
#undef WSEP
#undef WPUT
    wcdma_win_reset();
    return o;
}

#endif
