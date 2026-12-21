/* NB-IoT (Cat-NB1/NB2) logs (0xB240..0xB250) and the "nbiot" object they add to a "stats" answer. Part of efira-diagd.c. */
#ifndef DIAG_NBIOT_H
#define DIAG_NBIOT_H

/* ── NB-IoT (LTE Cat-NB1 / Cat-NB2) ─────────────────────────────────
 * Physical and MAC logs decoded per SIM:
 *   0xB240 Random Access Request (MSG1) Report (v1..v3, 24+ bytes): UL EARFCN, CP length (short/long),
 *     enhanced coverage level (ECL 0..2), subcarrier index/offset, PRACH repetitions (raw + 1), RA-RNTI,
 *     requested and actual TX power (s8 dBm in v1..v2, s16 in 0.1 dBm in v3).
 *   0xB241 Random Access Response (MSG2) Report (v1, 12 bytes): RAR RNTI, TA included flag, timing advance (16 Ts).
 *   0xB242 UE Identification Message (MSG3) Report (v1..v2, 10 bytes): subcarrier spacing (3.75/15 kHz),
 *     allocated tones, I_Delay, I_Rep, I_MCS.
 *   0xB243 Contention Resolution Message (MSG4) Report (v1: 8 bytes, v2..v3: 12 bytes): contention pass/fail.
 *   0xB244 ML1 GM DCI Info (v1..v7, 4 + N*8 or 4 + N*12 bytes): NPDCCH DCI N0 (UL) and N1 (DL) scheduling grants,
 *     DCI repetition index, DL/UL repetition index (TS 36.213 tables 16.4.1.3-2 / 16.5.1.1-3), MCS, scheduling delay,
 *     resource assignment, carrier index.
 *   0xB245 ML1 GM TX Report (v1: 4 + N*12, v2..v4: 4 + N*16, v5..v6: 4 + N*20 bytes): NPUSCH Format 1 data
 *     (ITBS, Num RU -> TBS in bits via TS 36.213 table 16.5.1.2-2, New/ReTX, repetitions, tones, UL EARFCN, TX power
 *     in dBm for v1..v4 and 0.1 dBm for v5..v6) and Format 2 DL HARQ ACK/NACK feedback.
 *   0xB246 ML1 GM PDSCH STAT Ind (v1..v3, 4 + N*8 bytes): NPDSCH transport blocks (RNTI type, CRC pass/fail,
 *     TB size in bits, MCS, NDI, HARQ process ID for iBLER).
 *   0xB24B ML1 Sum Sys Info (v1, 12 bytes): operation mode, host measurement bandwidth, PCI, EARFCN, instant RSRP,
 *     Srxlev.
 *   0xB24C ML1 Cell Resel (v1..v7): intra/inter-frequency reselection candidate layers with EARFCN, PCI, rank, Tresel.
 *   0xB24D ML1 Serv Cell Meas Response (v1..v6): PCI, EARFCN (v5..v6), RSSI, RSRP, RSRQ (dBm/dB, dual-RX in v6),
 *     Srxlev, rank, SNR (Q7 signed 1/128 dB in v4..v6, dual-RX in v6).
 *   0xB24E NBR Cell Meas (v1..v4): neighbour cells with EARFCN (v3..v4), PCI, RSSI, RSRP, RSRQ.
 *   0xB250 ML1 Search PBCH Decode (v1..v2, 24 bytes): NPBCH decode status, EARFCN, PCI, operation mode, host
 *     measurement bandwidth, TX antennas, access barring, SIB1 scheduling info.
 */

#define NBIOT_HOLD_MS 10000
#define NBIOT_CELLS 16

struct nbiot_cell_meas {
    int used;
    uint32_t earfcn;
    int pci;
    int has_rsrp, has_rsrq, has_rssi, has_rank;
    double rsrp, rsrq, rssi;
    int rank, tresel;
    long seen_ms;
};

struct nbiot_state {
    long at_ms;

    /* Serving cell identity and broadcast parameters (0xB24B, 0xB250, 0xB24D, 0xB240, 0xB245) */
    uint32_t earfcn, ul_earfcn;
    int pci;                  /* -1 unknown */
    int op_mode;              /* -1 unknown, 0..3 */
    int meas_bw;              /* -1 unknown, 0..5 (host LTE PRBs) */
    int tx_ant;               /* 0 unknown, 1/2/4 */
    int access_barring;       /* -1 unknown, 0/1 */
    int scs_15khz;            /* -1 unknown, 0 = 3.75 kHz, 1 = 15 kHz */
    int srxlev, has_srxlev;
    int rank, has_rank;
    long cell_ms;

    /* Serving measurements (0xB24D, 0xB24B): window accumulators + held values */
    struct mean rsrp, rsrq, rssi, snr;
    struct mean rsrp_rx[2], rsrq_rx[2], rssi_rx[2], snr_rx[2];
    double h_rsrp, h_rsrq, h_rssi, h_snr;
    double h_rsrp_rx[2], h_rsrq_rx[2], h_rssi_rx[2], h_snr_rx[2];
    long h_rsrp_ms, h_rsrq_ms, h_rssi_ms, h_snr_ms;
    long h_rsrp_rx_ms[2], h_rsrq_rx_ms[2], h_rssi_rx_ms[2], h_snr_rx_ms[2];

    /* Timing advance (0xB241) */
    int has_ta, ta;
    long ta_ms;

    /* Neighbour & reselection cells (0xB24E, 0xB24C) */
    struct nbiot_cell_meas cells[NBIOT_CELLS];

    /* NPDSCH downlink window (0xB246) */
    long dl_pass, dl_fail;
    long dl_new_pass, dl_new_fail;
    double dl_bits_pass, dl_bits_sched;
    struct mean dl_mcs;
    int last_ndi[2];          /* per HARQ ID 0..1: -1 unknown, 0/1 last NDI */
    int dl_seen;
    long dl_ms;

    /* NPUSCH uplink window (0xB245) */
    double ul_bits_mac, ul_bits_phy;
    long ul_new, ul_retx;
    long fmt2_ack, fmt2_nack;
    struct mean ul_mcs, ul_ru, ul_rep, ul_tx;
    int ul_tones;             /* last NPUSCH tone count (1, 3, 6, 12) */
    int ul_seen;
    long ul_ms;

    /* NPDCCH DCI scheduling window (0xB244) */
    long dci_n0, dci_n1;
    struct mean dci_rep_n0, dci_rep_n1, dl_rep, ul_dci_rep;
    int dci_carrier;
    int dci_seen;
    long dci_ms;

    /* Last NB-IoT RACH attempt summary (0xB240..0xB243) */
    int has_rach;
    int rach_ecl;             /* -1 unknown, 0..2 */
    int rach_cp_long;         /* -1 unknown, 0 short, 1 long */
    int rach_rep;             /* 0 unknown, 1..128 */
    int rach_ra_rnti;         /* -1 unknown */
    int rach_has_tx, rach_has_actual_tx;
    double rach_tx, rach_actual_tx;
    int rach_msg3_mcs, rach_msg3_delay, rach_msg3_tones;
    int rach_result;          /* -1 unknown, 0 fail, 1 pass */
    long rach_ms;
};

static struct nbiot_state nbiot_s[SIMS];
#define nb (nbiot_s[sim])

static const char *const NBIOT_OP_MODES[4] = {
    "In-Band Same-PCI", "In-Band Diff-PCI", "Guard-Band", "Standalone"
};

static const double NBIOT_HOST_BW_MHZ[6] = { 1.4, 3.0, 5.0, 10.0, 15.0, 20.0 };

/* 3GPP TS 36.213 table 16.4.1.3-2: NPDSCH repetitions by 4-bit I_Rep. */
static const int NBIOT_DL_REP_TBL[16] = {
    1, 2, 4, 8, 16, 32, 64, 128, 192, 256, 384, 512, 768, 1024, 1536, 2048
};

/* 3GPP TS 36.213 table 16.5.1.1-3: NPUSCH repetitions by 3-bit I_Rep. */
static const int NBIOT_UL_REP_TBL[8] = { 1, 2, 4, 8, 16, 32, 64, 128 };

/* 3GPP TS 36.213 table 16.5.1.2-2: NPUSCH Format 1 transport block size (bits) by I_TBS (0..13) and N_RU (1..10). */
static const uint16_t NBIOT_UL_TBS[14][10] = {
    {  16,  32,  56,   88,  120,  152,  176,  208,  224,  256 },
    {  24,  56,  88,  144,  176,  208,  224,  256,  328,  344 },
    {  32,  72, 144,  176,  208,  256,  296,  328,  376,  424 },
    {  40, 104, 176,  208,  256,  328,  392,  440,  504,  568 },
    {  56, 120, 208,  256,  328,  408,  488,  552,  632,  696 },
    {  72, 144, 224,  328,  424,  504,  600,  680,  776,  872 },
    {  88, 176, 256,  392,  504,  600,  712,  808,  936, 1032 },
    { 104, 224, 328,  472,  584,  712,  840,  968, 1096, 1224 },
    { 120, 256, 392,  536,  680,  808,  968, 1096, 1256, 1384 },
    { 136, 296, 456,  616,  776,  936, 1096, 1256, 1416, 1544 },
    { 144, 328, 504,  680,  872, 1032, 1224, 1384, 1544, 1736 },
    { 176, 376, 584,  776, 1000, 1192, 1384, 1608, 1800, 2024 },
    { 208, 440, 680,  904, 1128, 1352, 1608, 1800, 2024, 2280 },
    { 224, 488, 744, 1000, 1256, 1544, 1800, 2024, 2280, 2536 },
};

static int nbiot_valid_level(int32_t v) { return v > -500 && v < 100; }
static int nbiot_valid_snr(double v) { return v >= -50.0 && v <= 60.0; }

static int nbiot_best_i32(int32_t a, int32_t b, int32_t *out) {
    int va = nbiot_valid_level(a), vb = nbiot_valid_level(b);
    if (va && vb) { *out = a >= b ? a : b; return 1; }
    if (va) { *out = a; return 1; }
    if (vb) { *out = b; return 1; }
    return 0;
}

static int nbiot_best_snr(double a, int va, double b, int vb, double *out) {
    if (va && vb) { *out = a >= b ? a : b; return 1; }
    if (va) { *out = a; return 1; }
    if (vb) { *out = b; return 1; }
    return 0;
}

static void nbiot_touch_serving(uint32_t earfcn, int pci, long now) {
    if (!nb.at_ms) {
        nb.pci = -1;
        nb.op_mode = -1;
        nb.meas_bw = -1;
        nb.access_barring = -1;
        nb.scs_15khz = -1;
        nb.last_ndi[0] = nb.last_ndi[1] = -1;
        nb.rach_ecl = nb.rach_cp_long = nb.rach_ra_rnti = nb.rach_result = -1;
        nb.rach_msg3_mcs = nb.rach_msg3_delay = -1;
    }
    int changed = (pci >= 0 && pci <= 503 && nb.pci >= 0 && nb.pci != pci) ||
                  (earfcn > 0 && nb.earfcn > 0 && nb.earfcn != earfcn);
    if (changed) {
        nb.h_rsrp_ms = nb.h_rsrq_ms = nb.h_rssi_ms = nb.h_snr_ms = 0;
        for (int i = 0; i < 2; i++) {
            nb.h_rsrp_rx_ms[i] = nb.h_rsrq_rx_ms[i] = nb.h_rssi_rx_ms[i] = nb.h_snr_rx_ms[i] = 0;
        }
        nb.has_ta = 0;
        nb.ta_ms = 0;
        nb.last_ndi[0] = nb.last_ndi[1] = -1;
    }
    if (earfcn > 0) nb.earfcn = earfcn;
    if (pci >= 0 && pci <= 503) nb.pci = pci;
    nb.at_ms = nb.cell_ms = now;
}

static struct nbiot_cell_meas *nbiot_cell_slot(uint32_t earfcn, int pci, long now) {
    struct nbiot_cell_meas *free_s = NULL, *oldest = &nb.cells[0];
    for (int i = 0; i < NBIOT_CELLS; i++) {
        struct nbiot_cell_meas *c = &nb.cells[i];
        if (c->used && c->earfcn == earfcn && c->pci == pci) return c;
        if (!c->used && !free_s) free_s = c;
        if (c->used && c->seen_ms < oldest->seen_ms) oldest = c;
    }
    struct nbiot_cell_meas *slot = free_s ? free_s : oldest;
    memset(slot, 0, sizeof *slot);
    slot->used = 1;
    slot->earfcn = earfcn;
    slot->pci = pci;
    slot->seen_ms = now;
    return slot;
}

/* 0xB24B: LTE NB1 ML1 Sum Sys Info (v1, 12 bytes). */
static void nbiot_b24b(const uint8_t *p, int n, long now) {
    if (n < 12 || p[0] != 1) return;
    int op = (int)bits(p, 8, 3);
    int bw = (int)bits(p, 11, 3);
    int pci = (int)bits(p, 14, 9);
    uint32_t earfcn = le32(p + 4);
    int32_t rsrp = sbits(p, 64, 11);
    int srxlev = (int)bits(p, 75, 7);
    if (pci > 503) return;
    nbiot_touch_serving(earfcn, pci, now);
    if (op >= 0 && op < 4) nb.op_mode = op;
    if (bw >= 0 && bw < 6) nb.meas_bw = bw;
    nb.srxlev = srxlev;
    nb.has_srxlev = 1;
    if (nbiot_valid_level(rsrp)) {
        mean_add(&nb.rsrp, (double)rsrp);
        nb.h_rsrp = (double)rsrp;
        nb.h_rsrp_ms = now;
    }
}

/* 0xB250: LTE NB1 ML1 Search PBCH Decode (v1/v2, 24 bytes). */
static void nbiot_b250(const uint8_t *p, int n, long now) {
    if (n < 24 || (p[0] != 1 && p[0] != 2)) return;
    uint32_t earfcn = le32(p + 8);
    int pci = (int)le16(p + 12);
    int ok = (int)bits(p, 112, 1);
    int op = (int)bits(p, 113, 3);
    int bw = (int)bits(p, 116, 3);
    int ab = (int)bits(p, 119, 1);
    int tx_ant = p[15];
    if (!ok || pci > 503) return;
    nbiot_touch_serving(earfcn, pci, now);
    if (op >= 0 && op < 4) nb.op_mode = op;
    if (bw >= 0 && bw < 6) nb.meas_bw = bw;
    if (tx_ant == 1 || tx_ant == 2 || tx_ant == 4) nb.tx_ant = tx_ant;
    nb.access_barring = ab;
}

/* 0xB24D: LTE NB1 ML1 Serv Cell Meas Response (v1..v6). */
static void nbiot_b24d(const uint8_t *p, int n, long now) {
    if (n < 24) return;
    int ver = p[0];
    if (ver < 1 || ver > 6) return;
    int pci = (int)bits(p, 8, 9);
    if (pci > 503) return;
    if (ver == 6) {
        if (n < 60) return;
        uint32_t earfcn = le32(p + 4);
        nbiot_touch_serving(earfcn, pci, now);
        int valid_rx = p[3] & 3;
        int32_t rssi[2] = { (int32_t)le32(p + 12), (int32_t)le32(p + 16) };
        int32_t rsrp[2] = { (int32_t)le32(p + 20), (int32_t)le32(p + 24) };
        int32_t rsrq[2] = { (int32_t)le32(p + 28), (int32_t)le32(p + 32) };
        nb.srxlev = (int32_t)le32(p + 36); nb.has_srxlev = 1;
        nb.rank = (int32_t)le32(p + 40); nb.has_rank = 1;
        double snr[2] = { (int32_t)le32(p + 52) / 128.0, (int32_t)le32(p + 56) / 128.0 };
        int snr_ok[2] = { 0, 0 };
        for (int rx = 0; rx < 2; rx++) {
            int rx_on = valid_rx ? ((valid_rx >> rx) & 1) : nbiot_valid_level(rsrp[rx]);
            if (nbiot_valid_level(rssi[rx])) { mean_add(&nb.rssi_rx[rx], rssi[rx]); nb.h_rssi_rx[rx] = rssi[rx]; nb.h_rssi_rx_ms[rx] = now; }
            if (nbiot_valid_level(rsrp[rx])) { mean_add(&nb.rsrp_rx[rx], rsrp[rx]); nb.h_rsrp_rx[rx] = rsrp[rx]; nb.h_rsrp_rx_ms[rx] = now; }
            if (nbiot_valid_level(rsrq[rx])) { mean_add(&nb.rsrq_rx[rx], rsrq[rx]); nb.h_rsrq_rx[rx] = rsrq[rx]; nb.h_rsrq_rx_ms[rx] = now; }
            if (rx_on && nbiot_valid_snr(snr[rx])) {
                snr_ok[rx] = 1;
                mean_add(&nb.snr_rx[rx], snr[rx]); nb.h_snr_rx[rx] = snr[rx]; nb.h_snr_rx_ms[rx] = now;
            }
        }
        int32_t best_rssi = 0, best_rsrp = 0, best_rsrq = 0;
        double best_snr = 0.0;
        if (nbiot_best_i32(rssi[0], rssi[1], &best_rssi)) { mean_add(&nb.rssi, best_rssi); nb.h_rssi = best_rssi; nb.h_rssi_ms = now; }
        if (nbiot_best_i32(rsrp[0], rsrp[1], &best_rsrp)) { mean_add(&nb.rsrp, best_rsrp); nb.h_rsrp = best_rsrp; nb.h_rsrp_ms = now; }
        if (nbiot_best_i32(rsrq[0], rsrq[1], &best_rsrq)) { mean_add(&nb.rsrq, best_rsrq); nb.h_rsrq = best_rsrq; nb.h_rsrq_ms = now; }
        if (nbiot_best_snr(snr[0], snr_ok[0], snr[1], snr_ok[1], &best_snr)) {
            mean_add(&nb.snr, best_snr); nb.h_snr = best_snr; nb.h_snr_ms = now;
        }
        return;
    }
    static const int min_len[6] = { 0, 24, 28, 32, 36, 40 };
    if (n < min_len[ver]) return;
    uint32_t earfcn = ver == 5 ? le32(p + 4) : 0;
    nbiot_touch_serving(earfcn, pci, now);
    int off = ver == 1 ? 4 : ver == 5 ? 12 : 8;
    int32_t rssi = (int32_t)le32(p + off);
    int32_t rsrp = (int32_t)le32(p + off + 4);
    int32_t rsrq = (int32_t)le32(p + off + 8);
    nb.srxlev = (int32_t)le32(p + off + 12); nb.has_srxlev = 1;
    nb.rank = (int32_t)le32(p + off + 16); nb.has_rank = 1;
    if (nbiot_valid_level(rssi)) { mean_add(&nb.rssi, rssi); nb.h_rssi = rssi; nb.h_rssi_ms = now; }
    if (nbiot_valid_level(rsrp)) { mean_add(&nb.rsrp, rsrp); nb.h_rsrp = rsrp; nb.h_rsrp_ms = now; }
    if (nbiot_valid_level(rsrq)) { mean_add(&nb.rsrq, rsrq); nb.h_rsrq = rsrq; nb.h_rsrq_ms = now; }
    if (ver == 4 || ver == 5) {
        double snr = (int32_t)le32(p + off + 24) / 128.0;
        if (nbiot_valid_snr(snr)) { mean_add(&nb.snr, snr); nb.h_snr = snr; nb.h_snr_ms = now; }
    }
}

/* 0xB24E: LTE NB1 NBR Cell Meas (v1..v4). */
static void nbiot_b24e(const uint8_t *p, int n, long now) {
    if (n < 4) return;
    int ver = p[0];
    if (ver < 1 || ver > 4) return;
    int nc = p[1] & 0x0F;
    if (nc == 0) return;
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    if (ver == 1) {
        /* 28-bit header (+3.4), 16-byte bit-shifted records (128 bits each). */
        for (int i = 0; i < nc; i++) {
            int base = 28 + i * 128;
            if ((base + 128 + 7) / 8 > n) break;
            int pci = (int)bits(p, base, 9);
            if (pci > 503) continue;
            int32_t rssi = sbits(p, base + 64, 8);
            int32_t rsrp = sbits(p, base + 96, 16);
            int32_t rsrq = sbits(p, base + 112, 16);
            struct nbiot_cell_meas *c = nbiot_cell_slot(nb.earfcn, pci, now);
            c->seen_ms = now;
            if (nbiot_valid_level(rssi)) { c->rssi = rssi; c->has_rssi = 1; }
            if (nbiot_valid_level(rsrp)) { c->rsrp = rsrp; c->has_rsrp = 1; }
            if (nbiot_valid_level(rsrq)) { c->rsrq = rsrq; c->has_rsrq = 1; }
        }
        return;
    }
    int stride = ver == 2 ? 24 : ver == 3 ? 28 : 40;
    for (int i = 0; i < nc && 4 + (i + 1) * stride <= n; i++) {
        const uint8_t *r = p + 4 + i * stride;
        int pci = (int)bits(r, 0, 9);
        if (pci > 503) continue;
        uint32_t earfcn = ver >= 3 ? le32(r + 4) : nb.earfcn;
        int32_t rssi, rsrp, rsrq;
        if (ver == 2) {
            rssi = (int8_t)r[8];
            rsrp = (int16_t)le16(r + 12);
            rsrq = (int16_t)le16(r + 14);
        } else if (ver == 3) {
            rssi = (int32_t)le32(r + 16);
            rsrp = (int32_t)le32(r + 20);
            rsrq = (int32_t)le32(r + 24);
        } else {
            int32_t rssi0 = (int32_t)le32(r + 16), rssi1 = (int32_t)le32(r + 20);
            int32_t rsrp0 = (int32_t)le32(r + 24), rsrp1 = (int32_t)le32(r + 28);
            int32_t rsrq0 = (int32_t)le32(r + 32), rsrq1 = (int32_t)le32(r + 36);
            rssi = -1000; rsrp = -1000; rsrq = -1000;
            nbiot_best_i32(rssi0, rssi1, &rssi);
            nbiot_best_i32(rsrp0, rsrp1, &rsrp);
            nbiot_best_i32(rsrq0, rsrq1, &rsrq);
        }
        struct nbiot_cell_meas *c = nbiot_cell_slot(earfcn, pci, now);
        c->seen_ms = now;
        if (nbiot_valid_level(rssi)) { c->rssi = rssi; c->has_rssi = 1; }
        if (nbiot_valid_level(rsrp)) { c->rsrp = rsrp; c->has_rsrp = 1; }
        if (nbiot_valid_level(rsrq)) { c->rsrq = rsrq; c->has_rsrq = 1; }
    }
}

/* 0xB24C: LTE NB1 ML1 Cell Resel (v1..v7). */
static void nbiot_b24c(const uint8_t *p, int n, long now) {
    if (n < 4) return;
    int ver = p[0];
    if (ver < 1 || ver > 7) return;
    int nl = p[1];
    if (nl == 0 || nl > 16) return;
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    int pos = 4;
    for (int l = 0; l < nl; l++) {
        uint32_t earfcn;
        int nc;
        if (ver == 7) {
            if (pos + 8 > n) return;
            earfcn = le32(p + pos);
            nc = (int)le16(p + pos + 4);
            pos += 8;
        } else {
            if (pos + 4 > n) return;
            nc = (int)le16(p + pos);
            earfcn = le16(p + pos + 2);
            pos += 4;
        }
        int cell_sz = ver <= 3 ? 4 : 8;
        int slots = ver == 2 ? 16 : (ver == 3 || ver == 4) ? 4 : ver == 5 ? 8 : nc;
        if (slots < 0 || slots > 32 || pos + slots * cell_sz > n) return;
        int use = nc < slots ? nc : slots;
        for (int i = 0; i < use; i++) {
            const uint8_t *c = p + pos + i * cell_sz;
            int pci, rank, tresel;
            if (ver == 1) {
                pci = (int)bits(c, 0, 9);
                rank = sbits(c, 9, 8);
                tresel = (int)bits(c, 17, 8);
            } else if (ver <= 3) {
                pci = (int)bits(c, 0, 10);
                rank = sbits(c, 10, 10);
                tresel = (int)bits(c, 20, 12);
            } else {
                pci = (int)le16(c);
                rank = (int16_t)le16(c + 2);
                tresel = (int)le16(c + 4);
            }
            if (pci > 503) continue;
            struct nbiot_cell_meas *slot = nbiot_cell_slot(earfcn, pci, now);
            slot->seen_ms = now;
            slot->rank = rank;
            slot->has_rank = 1;
            slot->tresel = tresel;
        }
        pos += slots * cell_sz;
    }
}

/* 0xB244: LTE NB1 ML1 GM DCI Info (v1..v7). */
static void nbiot_b244(const uint8_t *p, int n, long now) {
    if (n < 4) return;
    int ver = p[0];
    if (ver < 1 || ver > 7) return;
    int nr = ver <= 5 ? p[3] : p[2];
    int stride = ver == 7 ? 12 : 8;
    if (nr == 0 || 4 + nr * stride > n) return;
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    if (ver >= 6) nb.dci_carrier = p[3];
    for (int i = 0; i < nr; i++) {
        const uint8_t *b = p + 4 + i * stride + (ver == 7 ? 4 : 0);
        int ul_grant = (int)bits(b, 27, 1);
        int dl_grant = (int)bits(b, 28, 1);
        int rep_idx = (int)bits(b, 49, 4);
        int dci_rep = (int)bits(b, ver <= 4 ? 53 : 57, 2);
        if (ul_grant) {
            nb.dci_n0++;
            mean_add(&nb.dci_rep_n0, (double)dci_rep);
            if (rep_idx < 8) mean_add(&nb.ul_dci_rep, (double)NBIOT_UL_REP_TBL[rep_idx]);
        }
        if (dl_grant) {
            nb.dci_n1++;
            mean_add(&nb.dci_rep_n1, (double)dci_rep);
            mean_add(&nb.dl_rep, (double)NBIOT_DL_REP_TBL[rep_idx & 15]);
        }
        if (ul_grant || dl_grant) {
            nb.dci_seen = 1;
            nb.dci_ms = now;
        }
    }
}

/* 0xB246: LTE NB1 ML1 GM PDSCH STAT Ind (v1..v3). */
static void nbiot_b246(const uint8_t *p, int n, long now) {
    if (n < 4) return;
    int ver = p[0];
    if (ver < 1 || ver > 3) return;
    int nr = p[3];
    if (nr == 0 || 4 + nr * 8 > n) return;
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    for (int i = 0; i < nr; i++) {
        const uint8_t *r = p + 4 + i * 8;
        int rnti = (int)bits(r, 14, 3);
        /* Count UE-dedicated unicast traffic (1 = C-RNTI, 4 = TC-RNTI); skip SI/P/RA broadcasts. */
        if (rnti != 1 && rnti != 4) continue;
        int crc = (int)bits(r, 17, 1);
        int tb_bits = (int)bits(r, 18, 14);
        int mcs = (int)bits(r, 42, 4);
        int ndi = ver >= 2 ? (int)bits(r, 50, 1) : -1;
        int harq = ver >= 3 ? (int)bits(r, 51, 1) : 0;
        nb.dl_bits_sched += tb_bits;
        if (crc) {
            nb.dl_pass++;
            nb.dl_bits_pass += tb_bits;
        } else {
            nb.dl_fail++;
        }
        mean_add(&nb.dl_mcs, (double)mcs);
        if (ndi >= 0) {
            if (nb.last_ndi[harq] != ndi) {
                if (crc) nb.dl_new_pass++;
                else nb.dl_new_fail++;
                nb.last_ndi[harq] = ndi;
            }
        }
        nb.dl_seen = 1;
        nb.dl_ms = now;
    }
}

/* 0xB245: LTE NB1 ML1 GM TX Report (v1..v6). */
static void nbiot_b245(const uint8_t *p, int n, long now) {
    if (n < 4) return;
    int ver = p[0];
    if (ver < 1 || ver > 6) return;
    int nr = p[3];
    int stride = ver == 1 ? 12 : ver <= 4 ? 16 : 20;
    if (nr == 0 || 4 + nr * stride > n) return;
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    nb.scs_15khz = (p[2] >> 7) & 1;
    for (int i = 0; i < nr; i++) {
        const uint8_t *r = p + 4 + i * stride;
        int fmt, itbs, rep, num_ru, num_tone, tx_type, ack;
        double tx_pwr;
        if (ver == 1) {
            fmt = (int)bits(r, 14, 1);
            itbs = (int)bits(r, 16, 4);
            rep = (int)bits(r, 20, 8);
            num_ru = (int)bits(r, 28, 4);
            num_tone = (int)bits(r, 33, 4);
            tx_pwr = (double)sbits(r, 44, 8);
            tx_type = (int)bits(r, 52, 1);
            ack = (int)bits(r, 53, 1);
        } else {
            fmt = (int)bits(r, 24, 1);
            itbs = (int)bits(r, 26, 4);
            rep = (int)bits(r, 32, 8);
            num_ru = (int)bits(r, 40, 4);
            num_tone = (int)bits(r, 45, 4);
            tx_type = (int)bits(r, 64, 1);
            ack = (int)bits(r, 65, 1);
            if (ver >= 4) {
                uint32_t ul = (uint32_t)bits(r, 77, 19);
                if (ul > 0) nb.ul_earfcn = ul;
            }
            tx_pwr = ver <= 4 ? (double)(int8_t)r[7] : (double)(int16_t)le16(r + 12) / 10.0;
        }
        if (tx_pwr >= -50.0 && tx_pwr <= 35.0) mean_add(&nb.ul_tx, tx_pwr);
        if (fmt == 0) {
            /* Format 1: NPUSCH data transmission */
            int tbs = (itbs >= 0 && itbs < 14 && num_ru >= 1 && num_ru <= 10) ? NBIOT_UL_TBS[itbs][num_ru - 1] : 0;
            nb.ul_bits_phy += tbs;
            if (tx_type == 1) {
                nb.ul_bits_mac += tbs;
                nb.ul_new++;
            } else {
                nb.ul_retx++;
            }
            mean_add(&nb.ul_mcs, (double)itbs);
            if (num_ru > 0) mean_add(&nb.ul_ru, (double)num_ru);
            if (rep > 0) mean_add(&nb.ul_rep, (double)rep);
            if (num_tone > 0) nb.ul_tones = num_tone;
        } else {
            /* Format 2: NPUSCH DL HARQ-ACK feedback */
            if (ack) nb.fmt2_ack++;
            else nb.fmt2_nack++;
        }
        nb.ul_seen = 1;
        nb.ul_ms = now;
    }
}

/* 0xB240: LTE NB1 Random Access Request (MSG1) Report (v1..v3, 24 bytes). */
static void nbiot_b240(const uint8_t *p, int n, long now) {
    if (n < 24 || p[0] < 1 || p[0] > 3) return;
    int ver = p[0];
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    uint32_t ul = (uint32_t)bits(p, 32, 18);
    if (ul > 0) nb.ul_earfcn = ul;
    nb.has_rach = 1;
    nb.rach_cp_long = (int)bits(p, 55, 1);
    nb.rach_ecl = (int)bits(p, 56, 3);
    nb.rach_rep = (int)bits(p, 84, 7) + 1;
    nb.rach_ra_rnti = (int)le16(p + 12);
    if (ver <= 2) {
        nb.rach_tx = (double)sbits(p, 76, 8);
        nb.rach_actual_tx = (double)(int8_t)p[20];
    } else {
        nb.rach_tx = (double)(int16_t)le16(p + 20) / 10.0;
        nb.rach_actual_tx = (double)(int16_t)le16(p + 22) / 10.0;
    }
    nb.rach_has_tx = (nb.rach_tx >= -50.0 && nb.rach_tx <= 35.0);
    nb.rach_has_actual_tx = (nb.rach_actual_tx >= -50.0 && nb.rach_actual_tx <= 35.0);
    nb.rach_result = -1;
    nb.rach_ms = now;
}

/* 0xB241: LTE NB1 Random Access Response (MSG2) Report (v1, 12 bytes). */
static void nbiot_b241(const uint8_t *p, int n, long now) {
    if (n < 12 || p[0] != 1) return;
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    int ta_inc = (int)bits(p, 54, 1);
    int ta = (int)le16(p + 8);
    if (ta_inc && ta <= 1282) {
        nb.has_ta = 1;
        nb.ta = ta;
        nb.ta_ms = now;
    }
}

/* 0xB242: LTE NB1 UE Identification Message (MSG3) Report (v1..v2, 10 bytes). */
static void nbiot_b242(const uint8_t *p, int n, long now) {
    if (n < 10 || (p[0] != 1 && p[0] != 2)) return;
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    nb.scs_15khz = (int)bits(p, 32, 1);
    nb.has_rach = 1;
    nb.rach_msg3_tones = (int)bits(p, 39, 4);
    nb.rach_msg3_delay = (int)bits(p, 49, 2);
    nb.rach_msg3_mcs = (int)bits(p, 54, 3);
    nb.rach_ms = now;
}

/* 0xB243: LTE NB1 Contention Resolution Message (MSG4) Report (v1: 8 bytes, v2..v3: 12 bytes). */
static void nbiot_b243(const uint8_t *p, int n, long now) {
    if (n < 8 || p[0] < 1 || p[0] > 3) return;
    int ver = p[0];
    if (ver >= 2 && n < 12) return;
    if (!nb.at_ms) nbiot_touch_serving(0, -1, now);
    else nb.at_ms = now;
    nb.has_rach = 1;
    nb.rach_result = (int)bits(p, ver == 1 ? 46 : 56, 1);
    nb.rach_ms = now;
}

static void nbiot_log(uint16_t code, const uint8_t *p, int n) {
    long now = now_ms();
    switch (code) {
    case 0xB240: nbiot_b240(p, n, now); break;
    case 0xB241: nbiot_b241(p, n, now); break;
    case 0xB242: nbiot_b242(p, n, now); break;
    case 0xB243: nbiot_b243(p, n, now); break;
    case 0xB244: nbiot_b244(p, n, now); break;
    case 0xB245: nbiot_b245(p, n, now); break;
    case 0xB246: nbiot_b246(p, n, now); break;
    case 0xB24B: nbiot_b24b(p, n, now); break;
    case 0xB24C: nbiot_b24c(p, n, now); break;
    case 0xB24D: nbiot_b24d(p, n, now); break;
    case 0xB24E: nbiot_b24e(p, n, now); break;
    case 0xB250: nbiot_b250(p, n, now); break;
    default: break;
    }
}

static void nbiot_window_reset(void) {
    nb.rsrp = nb.rsrq = nb.rssi = nb.snr = (struct mean){ 0 };
    for (int i = 0; i < 2; i++) {
        nb.rsrp_rx[i] = nb.rsrq_rx[i] = nb.rssi_rx[i] = nb.snr_rx[i] = (struct mean){ 0 };
    }
    nb.dl_pass = nb.dl_fail = nb.dl_new_pass = nb.dl_new_fail = 0;
    nb.dl_bits_pass = nb.dl_bits_sched = 0;
    nb.dl_mcs = (struct mean){ 0 };
    nb.dl_seen = 0;
    nb.ul_bits_mac = nb.ul_bits_phy = 0;
    nb.ul_new = nb.ul_retx = nb.fmt2_ack = nb.fmt2_nack = 0;
    nb.ul_mcs = nb.ul_ru = nb.ul_rep = nb.ul_tx = (struct mean){ 0 };
    nb.ul_seen = 0;
    nb.dci_n0 = nb.dci_n1 = 0;
    nb.dci_rep_n0 = nb.dci_rep_n1 = nb.dl_rep = nb.ul_dci_rep = (struct mean){ 0 };
    nb.dci_seen = 0;
}

static size_t nbiot_put_rx(char *out, size_t cap, size_t o, const char *key,
                           const struct mean *m, const double *h, const long *hms, long now) {
#define NBPUT(...) do { int nk_ = snprintf(out + o, o < cap ? cap - o : 0, __VA_ARGS__); if (nk_ > 0) o += (size_t)nk_; } while (0)
    double v[2];
    int ok[2];
    for (int i = 0; i < 2; i++) {
        if (m[i].n) { v[i] = m[i].sum / m[i].n; ok[i] = 1; }
        else if (fresh(hms[i], now, NBIOT_HOLD_MS)) { v[i] = h[i]; ok[i] = 1; }
        else ok[i] = 0;
    }
    if (!ok[0] && !ok[1]) return o;
    NBPUT(",\"%s\":[", key);
    for (int i = 0; i < 2; i++) {
        if (i) NBPUT(",");
        if (ok[i]) NBPUT("%.2f", v[i]);
        else NBPUT("null");
    }
    NBPUT("]");
#undef NBPUT
    return o;
}

/* Writes ,"nbiot":{...} when NB-IoT logs have been seen within NBIOT_HOLD_MS, then resets the window accumulators. */
static size_t nbiot_put(char *out, size_t cap, long now, long ms) {
    if (!nb.at_ms || now - nb.at_ms > NBIOT_HOLD_MS) {
        nbiot_window_reset();
        return 0;
    }
    if (ms <= 0) ms = 1;
    size_t o = 0;
#define NBPUT(...) do { int nk_ = snprintf(out + o, o < cap ? cap - o : 0, __VA_ARGS__); if (nk_ > 0) o += (size_t)nk_; } while (0)
    int sep = 0;
    NBPUT(",\"nbiot\":{");
#define NB_SEP() do { if (sep++) NBPUT(","); } while (0)
    if (nb.earfcn > 0 && fresh(nb.cell_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"earfcn\":%u", nb.earfcn); }
    if (nb.ul_earfcn > 0 && fresh(nb.at_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"ul_earfcn\":%u", nb.ul_earfcn); }
    if (nb.pci >= 0 && fresh(nb.cell_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"pci\":%d", nb.pci); }
    if (nb.op_mode >= 0 && nb.op_mode < 4 && fresh(nb.cell_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"op\":\"%s\"", NBIOT_OP_MODES[nb.op_mode]); }
    if (nb.meas_bw >= 0 && nb.meas_bw < 6 && fresh(nb.cell_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"bw\":%.1f", NBIOT_HOST_BW_MHZ[nb.meas_bw]); }
    if (nb.tx_ant > 0 && fresh(nb.cell_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"tx\":%d", nb.tx_ant); }
    if (nb.scs_15khz >= 0) { NB_SEP(); NBPUT("\"scs\":%.2f", nb.scs_15khz ? 15.0 : 3.75); }
    if (nb.access_barring >= 0 && fresh(nb.cell_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"ab\":%s", nb.access_barring ? "true" : "false"); }
    if (nb.has_srxlev && fresh(nb.cell_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"srxlev\":%d", nb.srxlev); }
    if (nb.has_rank && fresh(nb.cell_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"rank\":%d", nb.rank); }
    if (nb.has_ta && fresh(nb.ta_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"ta\":%d", nb.ta); }

    /* Levels (window mean else held) */
    if (nb.rsrp.n || fresh(nb.h_rsrp_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"rsrp\":%.2f", nb.rsrp.n ? nb.rsrp.sum / nb.rsrp.n : nb.h_rsrp); }
    if (nb.rsrq.n || fresh(nb.h_rsrq_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"rsrq\":%.2f", nb.rsrq.n ? nb.rsrq.sum / nb.rsrq.n : nb.h_rsrq); }
    if (nb.rssi.n || fresh(nb.h_rssi_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"rssi\":%.2f", nb.rssi.n ? nb.rssi.sum / nb.rssi.n : nb.h_rssi); }
    if (nb.snr.n || fresh(nb.h_snr_ms, now, NBIOT_HOLD_MS)) { NB_SEP(); NBPUT("\"snr\":%.2f", nb.snr.n ? nb.snr.sum / nb.snr.n : nb.h_snr); }
    if (sep) {
        o = nbiot_put_rx(out, cap, o, "rsrp_rx", nb.rsrp_rx, nb.h_rsrp_rx, nb.h_rsrp_rx_ms, now);
        o = nbiot_put_rx(out, cap, o, "rsrq_rx", nb.rsrq_rx, nb.h_rsrq_rx, nb.h_rsrq_rx_ms, now);
        o = nbiot_put_rx(out, cap, o, "rssi_rx", nb.rssi_rx, nb.h_rssi_rx, nb.h_rssi_rx_ms, now);
        o = nbiot_put_rx(out, cap, o, "snr_rx", nb.snr_rx, nb.h_snr_rx, nb.h_snr_rx_ms, now);
    }

    /* Neighbour & reselection cells */
    int any_cell = 0;
    for (int i = 0; i < NBIOT_CELLS; i++) {
        struct nbiot_cell_meas *c = &nb.cells[i];
        if (!c->used || !fresh(c->seen_ms, now, NBIOT_HOLD_MS)) continue;
        if (c->earfcn == nb.earfcn && c->pci == nb.pci) continue;
        if (!any_cell++) { NB_SEP(); NBPUT("\"cells\":["); }
        else NBPUT(",");
        NBPUT("[%u,%d,", c->earfcn, c->pci);
        if (c->has_rsrp) NBPUT("%.2f,", c->rsrp); else NBPUT("null,");
        if (c->has_rsrq) NBPUT("%.2f,", c->rsrq); else NBPUT("null,");
        if (c->has_rssi) NBPUT("%.2f,", c->rssi); else NBPUT("null,");
        if (c->has_rank) NBPUT("%d]", c->rank); else NBPUT("null]");
    }
    if (any_cell) NBPUT("]");

    /* NPDSCH downlink (0xB246) */
    if (nb.dl_seen) {
        long tot = nb.dl_pass + nb.dl_fail;
        long new_tot = nb.dl_new_pass + nb.dl_new_fail;
        NB_SEP();
        NBPUT("\"dl\":{\"tb\":%ld,\"kbps\":%.2f,\"kbps_sched\":%.2f",
              tot, nb.dl_bits_pass / (double)ms, nb.dl_bits_sched / (double)ms);
        if (tot > 0) NBPUT(",\"bler\":%.2f", 100.0 * nb.dl_fail / tot);
        if (new_tot > 0) NBPUT(",\"ibler\":%.2f", 100.0 * nb.dl_new_fail / new_tot);
        if (nb.dl_mcs.n) NBPUT(",\"mcs\":%.2f", nb.dl_mcs.sum / nb.dl_mcs.n);
        NBPUT("}");
    }

    /* NPUSCH uplink (0xB245) */
    if (nb.ul_seen) {
        long ul_tot = nb.ul_new + nb.ul_retx;
        long f2_tot = nb.fmt2_ack + nb.fmt2_nack;
        NB_SEP();
        NBPUT("\"ul\":{\"tb\":%ld,\"kbps\":%.2f,\"kbps_phy\":%.2f",
              ul_tot, nb.ul_bits_mac / (double)ms, nb.ul_bits_phy / (double)ms);
        if (ul_tot > 0) NBPUT(",\"bler\":%.2f", 100.0 * nb.ul_retx / ul_tot);
        if (nb.ul_mcs.n) NBPUT(",\"mcs\":%.2f", nb.ul_mcs.sum / nb.ul_mcs.n);
        if (nb.ul_ru.n) NBPUT(",\"ru\":%.2f", nb.ul_ru.sum / nb.ul_ru.n);
        if (nb.ul_rep.n) NBPUT(",\"rep\":%.2f", nb.ul_rep.sum / nb.ul_rep.n);
        if (nb.ul_tones > 0) NBPUT(",\"tones\":%d", nb.ul_tones);
        if (nb.ul_tx.n) {
            double pwr = nb.ul_tx.sum / nb.ul_tx.n;
            NBPUT(",\"tx\":%.2f,\"phr\":%.2f", pwr, 23.0 - pwr);
        }
        if (f2_tot > 0) {
            NBPUT(",\"ack\":%.2f,\"nack\":%.2f", 100.0 * nb.fmt2_ack / f2_tot, 100.0 * nb.fmt2_nack / f2_tot);
        }
        NBPUT("}");
    }

    /* NPDCCH DCI scheduling (0xB244) */
    if (nb.dci_seen) {
        NB_SEP();
        NBPUT("\"dci\":{\"n0\":%ld,\"n1\":%ld", nb.dci_n0, nb.dci_n1);
        if (nb.dci_rep_n0.n) NBPUT(",\"dci_rep_n0\":%.2f", nb.dci_rep_n0.sum / nb.dci_rep_n0.n);
        if (nb.dci_rep_n1.n) NBPUT(",\"dci_rep_n1\":%.2f", nb.dci_rep_n1.sum / nb.dci_rep_n1.n);
        if (nb.dl_rep.n) NBPUT(",\"dl_rep\":%.2f", nb.dl_rep.sum / nb.dl_rep.n);
        if (nb.ul_dci_rep.n) NBPUT(",\"ul_rep\":%.2f", nb.ul_dci_rep.sum / nb.ul_dci_rep.n);
        NBPUT("}");
    }

    /* Last NB-IoT RACH attempt (0xB240..0xB243) */
    if (nb.has_rach && fresh(nb.rach_ms, now, NBIOT_HOLD_MS)) {
        int rs = 0;
        NB_SEP();
        NBPUT("\"rach\":{");
#define NB_RSEP() do { if (rs++) NBPUT(","); } while (0)
        if (nb.rach_ecl >= 0) { NB_RSEP(); NBPUT("\"ecl\":%d", nb.rach_ecl); }
        if (nb.rach_cp_long >= 0) { NB_RSEP(); NBPUT("\"cp\":\"%s\"", nb.rach_cp_long ? "Long" : "Short"); }
        if (nb.rach_rep > 0) { NB_RSEP(); NBPUT("\"rep\":%d", nb.rach_rep); }
        if (nb.rach_ra_rnti >= 0) { NB_RSEP(); NBPUT("\"ra_rnti\":%d", nb.rach_ra_rnti); }
        if (nb.rach_has_tx) { NB_RSEP(); NBPUT("\"tx\":%.1f", nb.rach_tx); }
        if (nb.rach_has_actual_tx) { NB_RSEP(); NBPUT("\"actual_tx\":%.1f", nb.rach_actual_tx); }
        if (nb.rach_msg3_mcs >= 0) { NB_RSEP(); NBPUT("\"msg3_mcs\":%d", nb.rach_msg3_mcs); }
        if (nb.rach_msg3_delay >= 0) { NB_RSEP(); NBPUT("\"msg3_delay\":%d", nb.rach_msg3_delay); }
        if (nb.rach_msg3_tones > 0) { NB_RSEP(); NBPUT("\"msg3_tones\":%d", nb.rach_msg3_tones); }
        if (nb.rach_result >= 0) { NB_RSEP(); NBPUT("\"ok\":%s", nb.rach_result ? "true" : "false"); }
#undef NB_RSEP
        NBPUT("}");
    }
#undef NB_SEP
    NBPUT("}");
#undef NBPUT
    nbiot_window_reset();
    return sep ? o : 0;
}

#undef nb
#endif
