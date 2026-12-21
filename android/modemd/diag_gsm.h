/* 2G logs: GPRS/EDGE and GSM, each with the object it adds to a "stats" answer. Part of efira-diagd.c. */
#ifndef DIAG_GSM_H
#define DIAG_GSM_H

/* ── GPRS (EDGE) ──────────────────────────────────────────────────
 * Layouts from a Snapdragon 750G (X52) on EDGE under load:
 *   0x5231 GPRS Air Interface Summary (50 bytes): u32 frame number, u8 band, u8 DL timeslots (a count: 4 after a
 *     DL TBF on 0x0F), u8 UL timeslots, s16 RX power (dBm), u8 TX power (dBm) of 4 UL timeslots, u8 timing advance,
 *     then u32 counters: RLC blocks received, sent, resent; LLC PDUs sent, resent, received, received in error; user
 *     data octets down and up (after SNDCP decompression, so they grow faster than EDGE carries).
 *   0x5234 GPRS Power Control (11): u8 burst type, u8 TX timeslot, s16 TX power control level, u8 coding scheme
 *     (1–4 CS-1–4, 5/6 access bursts, 7–15 MCS-1–9; MCS-6 here as the network's PUAN commanded), ...
 *   0x522A GPRS MAC DL TBF Establishment (8): u8 TFI, u8 RLC mode, u8 timeslots (bit 0 = TS 7 … bit 7 = TS 0: an
 *     uplink on 0x03 sends on TS 6 and 7 per 0x5234), u8 EGPRS, u16 EGPRS window size, ...; 0x5228 UL (12): u8 cause,
 *     u8 access type, u8 radio priority, u8 peak throughput, u8 TFI, u8 RLC mode, u8 timeslots, u8 EGPRS, u16 window,
 *     ...; 0x522B / 0x5229 DL / UL TBF release (u8 TFI first).
 *   0x524D–0x5253 GPRS Receive Message Metrics ("GPRS L1 Message Metrics", 25 bytes), one per received block, each
 *     log one timeslot of the TBF: u32 FN, u8 TN, u8 channel (4 = PDCH/D), u8 coding scheme (as 0x5234), u16 DSP RX
 *     quality, u8 status (bit 2 header CRC, 3 and 4 the data parts' CRC, 7 the block's TFI is ours), u16 length, ...
 *     Our blocks received whole give the DL RLC rate (their RLC data octets) and the DL coding scheme (MCS-5, MCS-6,
 *     MCS-9 on Telekom.de EDGE, lengths 57, 75, 150).
 * Rates come from two 0x5231 a second apart, timed by their frame numbers (60/13 ms, wrapping at 2715648): user data
 * kbit/s each way, RLC data blocks per second each way (two per radio block from MCS-7 up), the resent share of RLC
 * blocks and LLC PDUs, and the share of LLC PDUs received in error. */
struct gprs_tbf { int on, tfi, ts, egprs, window; };
struct gprs_state {
    long at_ms;                         /* the last 0x5231 */
    uint32_t fn, ctr[9];
    int have, dl_ts, ul_ts, rx, tx, ta;
    double dl_kbps, ul_kbps, dl_blocks, ul_blocks, rlc_retx, llc_retx, llc_bler;   /* < 0: not known */
    int cs_count[16];                   /* UL coding schemes in the stats window */
    int dl_cs_count[16];                /* DL coding schemes of our blocks in the window */
    double dl_bytes; int dl_seen;       /* DL RLC data octets of our whole blocks in the window */
    int dl_cs; long dl_cs_ms;
    int cs; long cs_ms;                 /* the commonest of the last window that had any */
    struct gprs_tbf tbf[2];             /* [0] down, [1] up */
    /* 0x5202 (UL RLC stats), 0x520A (DL RLC stats), passive 0x5211 (EGPRS DL Ack/Nack BEP/C). */
    int have_ul_rlc, have_dl_rlc;
    uint32_t ul_rlc_oct, dl_rlc_oct;
    long ul_rlc_at, dl_rlc_at;
    double ul_rlc_kbps, dl_rlc_fb_kbps;
    long ul_rlc_ms, dl_rlc_fb_ms;
    int egprs_c, gmsk_bep, psk8_bep, gmsk_cv_bep, psk8_cv_bep, have_egprs_q;
    long egprs_q_ms;
};
static struct gprs_state gprs_s[SIMS];
#define gp (gprs_s[sim])
#define GPRS_HOLD_MS 5000
#define GSM_FRAMES 2715648u

/* RLC data octets per block of a coding scheme (0x5234 numbering), TS 44.060 Table 10.2.1. */
static int rlc_octets(int cs) {
    static const int octets[16] = { 0, 20, 30, 36, 50, 0, 0, 22, 28, 37, 44, 56, 74, 56, 68, 74 };
    return cs >= 0 && cs < 16 ? octets[cs] : 0;
}

/* [part] as % of [part] + [rest]; < 0 when both are 0. */
static double gprs_share(uint32_t part, uint32_t rest) { return part + rest ? 100.0 * part / (part + rest) : -1; }

static void gprs_log(uint16_t code, const uint8_t *p, int n) {
    if (code == 0x5231 && n >= 50) {
        uint32_t fn = le32(p), c[9];
        for (int i = 0; i < 9; i++) c[i] = le32(p + 14 + 4 * i);
        gp.dl_ts = p[5];
        gp.ul_ts = p[6];
        gp.rx = (int16_t)le16(p + 7);
        gp.tx = 0;
        for (int i = 0; i < 4; i++) if (p[9 + i] > gp.tx) gp.tx = p[9 + i];
        gp.ta = p[13];
        gp.dl_kbps = gp.ul_kbps = gp.dl_blocks = gp.ul_blocks = gp.rlc_retx = gp.llc_retx = gp.llc_bler = -1;
        if (gp.have) {
            double ms = ((fn + GSM_FRAMES - gp.fn) % GSM_FRAMES) * 60.0 / 13.0;
            int back = 0;
            for (int i = 0; i < 9; i++) if (c[i] < gp.ctr[i]) back = 1;
            if (!back && ms >= 200 && ms <= 10000) {
                uint32_t d[9];
                for (int i = 0; i < 9; i++) d[i] = c[i] - gp.ctr[i];
                gp.dl_kbps = d[7] * 8.0 / ms;
                gp.ul_kbps = d[8] * 8.0 / ms;
                gp.dl_blocks = d[0] * 1000.0 / ms;
                gp.ul_blocks = d[1] * 1000.0 / ms;
                gp.rlc_retx = gprs_share(d[2], d[1]);
                gp.llc_retx = gprs_share(d[4], d[3]);
                gp.llc_bler = d[5] ? 100.0 * d[6] / d[5] : -1;
            }
        }
        memcpy(gp.ctr, c, sizeof c);
        gp.fn = fn;
        gp.have = 1;
        gp.at_ms = now_ms();
    } else if (code >= 0x524D && code <= 0x5253 && n == 25) {
        int cs = p[6], st = p[9];
        if (p[5] == 4 && (st & 0x80) && rlc_octets(cs)) {
            /* MCS-7…9 carry two RLC blocks, each with its own CRC; MCS-1…6 one (data CRC); CS-1…4 one (CRC). */
            int whole = cs >= 13 ? ((st >> 3) & 1) + ((st >> 4) & 1) : cs >= 7 ? (st >> 3) & 1 : (st >> 2) & 1;
            gp.dl_cs_count[cs]++;
            gp.dl_bytes += whole * rlc_octets(cs);
            gp.dl_seen = 1;
        }
    } else if (code == 0x5234 && n >= 11) {
        if (p[4] >= 1 && p[4] <= 15) gp.cs_count[p[4]]++;
    } else if (code == 0x522A && n >= 8) {
        gp.tbf[0] = (struct gprs_tbf){ 1, p[0], p[2], p[3], le16(p + 4) };
    } else if (code == 0x5228 && n >= 12) {
        gp.tbf[1] = (struct gprs_tbf){ 1, p[4], p[6], p[7], le16(p + 8) };
    } else if ((code == 0x522B || code == 0x5229) && n >= 1) {
        struct gprs_tbf *t = &gp.tbf[code == 0x5229];
        if (t->tfi == p[0]) t->on = 0;
    } else if (code == 0x5202 && n >= 46) {
        /* GPRS RLC UL Statistics (46 B): u32 RLC state and substate, then u32 LL PDUs and octets sent in ack mode
         * (+8/+12) and in unack mode (+16/+20), cumulative. A shorter record is not read. */
        long now = now_ms();
        uint32_t oct = le32(p + 12) + le32(p + 20);
        if (gp.have_ul_rlc && oct >= gp.ul_rlc_oct && now - gp.ul_rlc_at >= 100 && now - gp.ul_rlc_at <= 15000) {
            uint32_t d = oct - gp.ul_rlc_oct;
            if (d < (1u << 24)) {
                gp.ul_rlc_kbps = (double)d * 8.0 / (double)(now - gp.ul_rlc_at);
                gp.ul_rlc_ms = now;
            }
        }
        gp.ul_rlc_oct = oct;
        gp.ul_rlc_at = now;
        gp.have_ul_rlc = 1;
    } else if (code == 0x520A && n >= 47) {
        /* GPRS RLC DL Statistics (47 B): u32 RLC state, u32 LL PDUs and octets received in ack mode (+4/+8), u32 LL
         * PDUs, filled LL PDUs and octets in unack mode (+12/+16/+20), cumulative. A shorter record is not read. */
        long now = now_ms();
        uint32_t oct = le32(p + 8) + le32(p + 20);
        if (gp.have_dl_rlc && oct >= gp.dl_rlc_oct && now - gp.dl_rlc_at >= 100 && now - gp.dl_rlc_at <= 15000) {
            uint32_t d = oct - gp.dl_rlc_oct;
            if (d < (1u << 24)) {
                gp.dl_rlc_fb_kbps = (double)d * 8.0 / (double)(now - gp.dl_rlc_at);
                gp.dl_rlc_fb_ms = now;
            }
        }
        gp.dl_rlc_oct = oct;
        gp.dl_rlc_at = now;
        gp.have_dl_rlc = 1;
    } else if (code == 0x5211 && n >= 45) {
        /* Passive EGPRS RLC DL Ack/Nack: GMSK/8PSK mean and CV BEP (bits 0..4 and 5..7 at 42/43) and C value (byte 44). */
        gp.gmsk_bep = ((p[1] >> 6) & 1) ? (p[42] & 0x1F) : -1;
        gp.psk8_bep = ((p[1] >> 7) & 1) ? (p[43] & 0x1F) : -1;
        gp.gmsk_cv_bep = p[42] >> 5;
        gp.psk8_cv_bep = p[43] >> 5;
        gp.egprs_c = p[44];
        gp.have_egprs_q = 1;
        gp.egprs_q_ms = now_ms();
    }
}

/* The "gprs" part of the stats, while 0x5231 logs arrive. */
static size_t gprs_put(char *out, size_t cap, long now, long ms) {
    size_t o = 0;
#define GPUT(...) do { int k = snprintf(out + o, o < cap ? cap - o : 0, __VA_ARGS__); if (k > 0) o += (size_t)k; } while (0)
    /* The UL coding scheme: the window's commonest, access bursts excluded. */
    int best = 0;
    for (int i = 1; i < 16; i++) if (i != 5 && i != 6 && gp.cs_count[i] > gp.cs_count[best]) best = i;
    if (best && gp.cs_count[best]) { gp.cs = best; gp.cs_ms = now; }
    memset(gp.cs_count, 0, sizeof gp.cs_count);
    int dl_best = 0;
    for (int i = 1; i < 16; i++) if (gp.dl_cs_count[i] > gp.dl_cs_count[dl_best]) dl_best = i;
    if (dl_best && gp.dl_cs_count[dl_best]) { gp.dl_cs = dl_best; gp.dl_cs_ms = now; }
    memset(gp.dl_cs_count, 0, sizeof gp.dl_cs_count);
    double dl_rlc = gp.dl_seen ? gp.dl_bytes * 8.0 / (ms > 0 ? ms : 1) : -1;
    gp.dl_bytes = 0;
    gp.dl_seen = 0;
    if (!gp.at_ms || now - gp.at_ms > GPRS_HOLD_MS) return 0;
    GPUT(",\"gprs\":{\"dl_ts\":%d,\"ul_ts\":%d,\"rx\":%d,\"tx\":%d,\"ta\":%d", gp.dl_ts, gp.ul_ts, gp.rx, gp.tx, gp.ta);
    const char *names[7] = { "dl_kbps", "ul_kbps", "dl_blocks", "ul_blocks", "rlc_retx", "llc_retx", "llc_bler" };
    double values[7] = { gp.dl_kbps, gp.ul_kbps, gp.dl_blocks, gp.ul_blocks, gp.rlc_retx, gp.llc_retx, gp.llc_bler };
    for (int i = 0; i < 7; i++) {
        if (values[i] >= 0) GPUT(",\"%s\":%.2f", names[i], values[i]);
        else GPUT(",\"%s\":null", names[i]);
    }
    if (gp.cs && now - gp.cs_ms <= GPRS_HOLD_MS) GPUT(",\"ul_cs\":%d", gp.cs);
    if (gp.dl_cs && now - gp.dl_cs_ms <= GPRS_HOLD_MS) GPUT(",\"dl_cs\":%d", gp.dl_cs);
    if (dl_rlc >= 0) GPUT(",\"dl_rlc_kbps\":%.2f", dl_rlc);
    else if (gp.dl_rlc_fb_ms && now - gp.dl_rlc_fb_ms <= GPRS_HOLD_MS) GPUT(",\"dl_rlc_kbps\":%.2f", gp.dl_rlc_fb_kbps);
    if (gp.ul_rlc_ms && now - gp.ul_rlc_ms <= GPRS_HOLD_MS) GPUT(",\"ul_rlc_kbps\":%.2f", gp.ul_rlc_kbps);
    if (gp.have_egprs_q && now - gp.egprs_q_ms <= GPRS_HOLD_MS) {
        GPUT(",\"egprs_c\":%d", gp.egprs_c);
        if (gp.gmsk_bep >= 0) GPUT(",\"gmsk_bep\":%d", gp.gmsk_bep);
        if (gp.psk8_bep >= 0) GPUT(",\"psk8_bep\":%d", gp.psk8_bep);
        if (gp.gmsk_bep >= 0) GPUT(",\"gmsk_cv_bep\":%d", gp.gmsk_cv_bep);
        if (gp.psk8_bep >= 0) GPUT(",\"psk8_cv_bep\":%d", gp.psk8_cv_bep);
    }
    for (int i = 0; i < 2; i++) {
        struct gprs_tbf *t = &gp.tbf[i];
        if (t->on) GPUT(",\"%s\":[%d,%d,%d,%d]", i ? "ul_tbf" : "dl_tbf", t->tfi, t->ts, t->egprs, t->window);
    }
    GPUT("}");
#undef GPUT
    return o;
}

/* ── GSM ──────────────────────────────────────────────────────────
 * Layouts from a Snapdragon 750G (X52) on Telekom.de GSM in a call (AMR-WB on TCH/F):
 *   0x506C GSM L1 Burst Metrics: u8 channel, 4 records of 23 bytes: u32 FN, u16 ARFCN|band, u32 RSSI, s16 RX power
 *     (1/16 dBm), s16 DC I, DC Q, frequency and timing offsets, u16 SNR estimate (linear, 1/256; saturates at
 *     32767 = 21.1 dB), s8 gain state; a record with RX power 0 is empty. C/I is the mean of the bursts'
 *     10 log10(SNR / 256), bursts with SNR 0 excluded: in a call the dedicated channel's bursts, otherwise the
 *     serving cell's CCCH, listed as timeslot 0.
 *   0x5135 GSM RR Channel Configuration: u8 dedicated channels, u8 DTX, u8 power level, u8 + u16 starting time, u8
 *     ciphering on, u8 algorithm (0 = A5/1), u8 channel mode after and before (TS 44.018 §10.5.2.6: 0x82 = speech
 *     version 5, FR AMR-WB), then the channel after: u8 type (0 TCH/F, 1 TCH/H, 2 SDCCH/4, 3 SDCCH/8), u8
 *     subchannel (0xFF none), u8 TN, u8 TSC, u8 hopping, u8 MAIO, u8 HSN, u8 frequencies, u16 each (ARFCN, low 12).
 *     A hopping channel's list is taken as its frequencies.
 *   0x5076 GSM L1 TxLev/Timing Advance, 4 bytes: u16 ARFCN|band, u8 TX power control level, u8 TA (a longer version
 *     has s16 RX power after the ARFCN).
 *   0x5139 GSM RR Radio Link Timeout: u8 current counter.
 *   0x513A GSM RR SACCH Measurement Report: u16 ARFCN|band, u8 RxLev full, sub (0–63), u8 RxQual full, sub (0–7), ...
 *   0x5134 GSM RR Cell Information (13 bytes), at each cell (re)selection: u16 BCCH ARFCN|band (top four bits: 8 GSM
 *     900, 9 DCS 1800, 10 PCS 1900, 11 GSM 850, 12 GSM 450, 0 the 900/1800 setting), u8 NCC, u8 BCC,
 *     u16 CI, the LAI as in TS 24.008 (MCC and MNC in BCD, LAC big-endian), u8 priority, u8 NCC permitted. CI and LAC
 *     agree with the cell's SI 3.
 *   0x5071 GSM L1 Surround Cell BA List (1 + 12 bytes per cell): u8 cells, then u16 ARFCN|band, s16 RX power (1/16 dBm),
 *     u8 BSIC known, u8 BSIC (BCC in bits 0–2, NCC in 3–5), u32 frame offset, s16 time offset.
 *   0x51FC GSM RR Cell Reselection Measurements ("GPRS GRR", 26 bytes plus 25 per neighbour): u16 BCCH ARFCN|band,
 *     u16 PBCCH, u8 priority, u8 RxLev average, s32 C1, C2, C31, C32, u8 timer, reselection, recent, u8 neighbours;
 *     a neighbour: u16 ARFCN|band, u16 PBCCH, u8 HCS priority, u8 RxLev, s32 C1, C2, C31, C32, 3 × u8.
 *     C1 = RxLev − RXLEV_ACCESS_MIN on Telekom.de, as in TS 45.008.
 *   0x5245–0x5249 GPRS burst metrics per timeslot (37 bytes): u8 version 4, u32 FN, u8 TN, u16 ARFCN|band, u32 RSSI,
 *     s16 RX power (1/16 dBm), DC I/Q, frequency and timing offsets, u8, u16 SNR (as 0x506C): rows for the TBF's own
 *     timeslots, beside the row C/I comes from. A PDCH off the BCCH carrier is silent while nobody is sent to: those
 *     bursts read about -105 dBm and SNR 0 dB and are excluded (only bursts within TS_QUIET_DB of the timeslot's
 *     strongest in the window count). In packet transfer 0x506C stops (SM8250, EDGE on 4 DL timeslots):
 *     C/I is then the mean of the timeslots' bursts within TS_QUIET_DB of the strongest of all. On a hopping PDCH the
 *     ARFCN changes frame by frame (26, 96, 26… on TN 5 of consecutive frames there).
 *   0x5079 GSM L1 Enhanced Message Metrics (20 bytes): u32 FN, u8 channel (7 TCH FS, 10 HS, 11 AFS,
 *     12 AHS, 15–18 and 22–23 SID, 26 onset, 27 TCH WFS), u16 RX quality, u8 status (bit 0 BFI, 2 CRC, 3–4 SID, 5
 *     UFI), u16 length, u16 soft quality, u8 codec mode (0–7 AMR 4.75–12.2; 8 + i AMR-WB mode i: 10 = 12.65 here with
 *     CMI DL = 2 of set 0x07), u16 AMR status (bits 0–1 CMC DL, 2–3 CMR UL, 4–5 CMI DL, 6–7 CMI UL), u8 normalised
 *     C/I, u8 DL and UL active codec sets. Speech frames are sorted by quality: good, degraded (UFI), onset, bad
 *     (BFI), SID first, SID update, SID bad.
 * The dedicated channel is reported while SACCH reports or TxLev arrive (a call or an SDCCH), and DED_HOLD_MS after
 * the last. */
#define TS_BURSTS 256
#define GSM_AROUND 32            /* a BA list's most */
#define TS_QUIET_DB 12
#define HOP_FREQS 8
#define FREQ_WINDOWS 16
#define FREQ_SPAN_MS 2000
/* A frequency's bursts: timeslots (bit n = TN n), summed RX power (dBm) and C/I (dB), and how many of each. */
struct freq_acc { int arfcn, ts_mask, n_rx, n_ci; double rx, ci; };
struct freq_window { long at; int n; struct freq_acc f[HOP_FREQS]; };
struct gsm_state {
    double snr_sum; int snr_n;          /* the stats window's bursts */
    double ci; long ci_ms; int ci_pdch;   /* ci_pdch: from the GPRS timeslots, not 0x506C */
    int ch_known, ch_type, ch_sub, ch_tn, ch_tsc, ch_hop, ch_maio, ch_hsn, ch_arfcn, ch_freqs;
    int ch_list[HOP_FREQS], ch_listed;  /* 0x5135: the channel's first HOP_FREQS frequencies (its hopping list) */
    int cipher_on, cipher_alg, mode, power, dtx;
    int txlev, ta; long txlev_ms;
    int rlt; long rlt_ms;
    int rxlev_full, rxlev_sub, rxqual_full, rxqual_sub; long meas_ms;
    double rx_sum;                      /* 0x506C RX power of the window's bursts (dBm) */
    /* 0x51FC: [0] the serving cell, then up to 6 neighbours: ARFCN, RxLev average, C1, C2 */
    int resel_n, resel[7][4]; long resel_ms;
    /* 0x5134: the cell last selected (ARFCN, band, BSIC, CI, LAC, network); 0x5071: cells around, ARFCN, RX power
     * (1/16 dBm), BSIC (-1 unknown) and band */
    int cell_arfcn, cell_band, cell_bsic, cell_ci, cell_lac; char cell_mcc[4], cell_mnc[4]; long cell_ms;
    int around_n, around[GSM_AROUND][4]; long around_ms;
    int burst_arfcn; double row_rx;     /* 0x506C: the bursts' channel, and the level of the last window that had any */
    /* GPRS per timeslot (0x5245–0x5249), bursts in the window: ARFCN, RX power (1/16 dBm) and SNR of each */
    int ts_arfcn[8], ts_n[8]; int16_t ts_rx[8][TS_BURSTS]; uint16_t ts_snr[8][TS_BURSTS];
    /* the ARFCNs each timeslot's bursts came on in the window: more than one while the PDCH hops */
    int ts_freq[8][HOP_FREQS], ts_nf[8];
    uint16_t ts_burst_arfcn[8][TS_BURSTS];
    /* By frequency: this window's 0x506C bursts, and the figures of the last FREQ_WINDOWS windows (a TBF's timeslots
     * or a call's bursts), summed over FREQ_SPAN_MS: one window's difference between two frequencies is noise. */
    struct freq_acc bq[HOP_FREQS]; int bq_n;
    struct freq_window fw[FREQ_WINDOWS]; int fw_next;
    /* 0x5079 speech frames in the window: DL codec modes, UL codec mode indications, quality */
    int sp_mode[32], sp_cmi_ul[4], sp_quality[8], sp_channel, sp_acs_dl, sp_acs_ul, sp_n;
    int sp_dl, sp_ul, sp_q, sp_ch; long sp_ms;
    /* 0x5138 downlink signaling counter, 0x513C BA list. */
    int dsc; long dsc_ms;
    int ba_n; long ba_ms;
};
static struct gsm_state gsm_s[SIMS];
#define gs (gsm_s[sim])
#define DED_HOLD_MS 3000

/* The band of an ARFCN|band field (its top four bits), in MHz; 0 unknown. */
static int gsm_band(unsigned arfcn_band) {
    static const int mhz[16] = { [8] = 900, [9] = 1800, [10] = 1900, [11] = 850, [12] = 450 };
    return mhz[arfcn_band >> 12 & 15];
}

/* A burst's SNR estimate in dB: the field is linear, in 1/256. */
static double burst_snr_db(unsigned raw) { return 10.0 * log10(raw / 256.0); }

/* Adds a burst (tn < 0: timeslot unknown, snr 0: no C/I) to a list of frequencies; one past its room is left out. */
static void freq_add(struct freq_acc *f, int *n, int room, int arfcn, int tn, double rx, unsigned snr) {
    int i = 0;
    while (i < *n && f[i].arfcn != arfcn) i++;
    if (i == *n) {
        if (*n >= room) return;
        memset(&f[i], 0, sizeof f[i]);
        f[i].arfcn = arfcn;
        (*n)++;
    }
    if (tn >= 0) f[i].ts_mask |= 1 << tn;
    f[i].rx += rx;
    f[i].n_rx++;
    if (snr) { f[i].ci += burst_snr_db(snr); f[i].n_ci++; }
}

static void sort_freqs(int *f, int n) {
    for (int i = 1; i < n; i++)
        for (int k = i; k > 0 && f[k - 1] > f[k]; k--) { int t = f[k]; f[k] = f[k - 1]; f[k - 1] = t; }
}

static void gsm_log(uint16_t code, const uint8_t *p, int n) {
    long now = now_ms();
    if (code == 0x506C && n >= 1 + 23) {
        for (int i = 0; i < 4 && 1 + 23 * (i + 1) <= n; i++) {
            const uint8_t *r = p + 1 + 23 * i;
            unsigned snr = le16(r + 20);
            if ((int16_t)le16(r + 10) == 0 || snr == 0) continue;
            gs.snr_sum += burst_snr_db(snr);
            gs.rx_sum += (int16_t)le16(r + 10) / 16.0;
            gs.snr_n++;
            gs.burst_arfcn = le16(r + 4) & 0x0FFF;
            freq_add(gs.bq, &gs.bq_n, HOP_FREQS, gs.burst_arfcn, -1, (int16_t)le16(r + 10) / 16.0, snr);
        }
    } else if (code == 0x5135 && n >= 18) {
        gs.dtx = p[1];
        gs.power = p[2];
        gs.cipher_on = p[6];
        gs.cipher_alg = p[7];
        gs.mode = p[8];
        gs.ch_type = p[10];
        gs.ch_sub = p[11];
        gs.ch_tn = p[12];
        gs.ch_tsc = p[13];
        gs.ch_hop = p[14];
        gs.ch_maio = p[15];
        gs.ch_hsn = p[16];
        gs.ch_freqs = p[17];
        gs.ch_arfcn = n >= 20 && p[17] ? (le16(p + 18) & 0x0FFF) : -1;
        gs.ch_listed = 0;
        for (int i = 0; i < p[17] && i < HOP_FREQS && 20 + 2 * i <= n; i++) gs.ch_list[gs.ch_listed++] = le16(p + 18 + 2 * i) & 0x0FFF;
        gs.ch_known = 1;
    } else if (code == 0x5076 && n >= 4) {
        gs.txlev = p[n >= 7 ? 4 : 2];
        gs.ta = p[n >= 7 ? 5 : 3];
        gs.txlev_ms = now;
    } else if (code == 0x5072 && n >= 7) {
        /* Passive GSM L1 Serving Cell Info (7B): ARFCN|band, s16 RX power (1/16 dBm), txlev, TA. */
        if (!gs.txlev_ms || now - gs.txlev_ms > DED_HOLD_MS) {
            gs.txlev = p[4];
            gs.ta = p[5];
            gs.txlev_ms = now;
        }
        int arfcn = le16(p) & 0x0FFF;
        int16_t rx16 = (int16_t)le16(p + 2);
        if (arfcn && rx16 != 0 && (!gs.ci_ms || now - gs.ci_ms > DED_HOLD_MS)) {
            gs.burst_arfcn = arfcn;
            gs.row_rx = rx16 / 16.0;
        }
    } else if (code == 0x5139 && n >= 1) {
        gs.rlt = p[0];
        gs.rlt_ms = now;
    } else if (code == 0x51FC && n >= 26 && (n - 26) % 25 == 0) {
        int count = p[25], room = (n - 26) / 25;
        if (count > room) count = room;
        if (count > 6) count = 6;
        gs.resel[0][0] = le16(p) & 0x0FFF;
        gs.resel[0][1] = p[5];
        gs.resel[0][2] = (int32_t)le32(p + 6);
        gs.resel[0][3] = (int32_t)le32(p + 10);
        for (int i = 0; i < count; i++) {
            const uint8_t *r = p + 26 + 25 * i;
            gs.resel[i + 1][0] = le16(r) & 0x0FFF;
            gs.resel[i + 1][1] = r[5];
            gs.resel[i + 1][2] = (int32_t)le32(r + 6);
            gs.resel[i + 1][3] = (int32_t)le32(r + 10);
        }
        gs.resel_n = count + 1;
        gs.resel_ms = now;
    } else if (code >= 0x5245 && code <= 0x5249 && n == 37 && p[0] == 4) {
        int tn = p[5] & 7, arfcn = le16(p + 6) & 0x0FFF, seen = 0;
        gs.ts_arfcn[tn] = arfcn;
        for (int i = 0; i < gs.ts_nf[tn]; i++) if (gs.ts_freq[tn][i] == arfcn) seen = 1;
        if (!seen && gs.ts_nf[tn] < HOP_FREQS) gs.ts_freq[tn][gs.ts_nf[tn]++] = arfcn;
        if (gs.ts_n[tn] < TS_BURSTS) {
            gs.ts_rx[tn][gs.ts_n[tn]] = (int16_t)le16(p + 12);
            gs.ts_snr[tn][gs.ts_n[tn]] = (uint16_t)le16(p + 23);
            gs.ts_burst_arfcn[tn][gs.ts_n[tn]] = (uint16_t)arfcn;
            gs.ts_n[tn]++;
        }
    } else if (code == 0x5079 && n >= 18) {
        int ch = p[4], st = p[7], mode = p[12], amr = le16(p + 13);
        int speech = ch == 7 || ch == 10 || ch == 11 || ch == 12 || ch == 27;
        int sid_first = ch == 15 || ch == 17 || ch == 22, sid_update = ch == 16 || ch == 18 || ch == 23;
        if (!speech && !sid_first && !sid_update && ch != 26) return;
        int q = ch == 26 ? 2 : sid_first ? ((st & 1) ? 6 : 4) : sid_update ? ((st & 1) ? 6 : 5)
              : (st & 1) ? 3 : (st & 0x20) ? 1 : 0;
        gs.sp_quality[q]++;
        if (speech) {
            gs.sp_channel = ch;
            if (mode < 32) gs.sp_mode[mode]++;
            if (amr != 0xFFFF) gs.sp_cmi_ul[(amr >> 6) & 3]++;
            if (p[16] != 0xFF) gs.sp_acs_dl = p[16];
            if (p[17] != 0xFF) gs.sp_acs_ul = p[17];
        }
        gs.sp_n++;
    } else if (code == 0x5134 && n >= 11) {
        static const char digit[] = "0123456789";
        int d[6] = { p[6] & 15, p[6] >> 4, p[7] & 15, p[8] & 15, p[8] >> 4, p[7] >> 4 };
        if (d[0] > 9 || d[1] > 9 || d[2] > 9 || d[3] > 9 || d[4] > 9 || (d[5] > 9 && d[5] != 15)) return;
        gs.cell_arfcn = le16(p) & 0x0FFF;
        gs.cell_band = gsm_band(le16(p));
        gs.cell_bsic = p[2] < 8 && p[3] < 8 ? p[2] << 3 | p[3] : -1;
        gs.cell_ci = le16(p + 4);
        gs.cell_lac = p[9] << 8 | p[10];
        for (int i = 0; i < 3; i++) gs.cell_mcc[i] = digit[d[i]];
        gs.cell_mcc[3] = 0;
        gs.cell_mnc[0] = digit[d[3]];
        gs.cell_mnc[1] = digit[d[4]];
        gs.cell_mnc[2] = d[5] == 15 ? 0 : digit[d[5]];
        gs.cell_mnc[3] = 0;
        gs.cell_ms = now;
    } else if (code == 0x5071 && n >= 1 && n == 1 + 12 * p[0]) {
        gs.around_n = 0;
        for (int i = 0; i < p[0] && gs.around_n < GSM_AROUND; i++) {
            const uint8_t *r = p + 1 + 12 * i;
            int *a = gs.around[gs.around_n++];
            a[0] = le16(r) & 0x0FFF;
            a[1] = (int16_t)le16(r + 2);
            a[2] = r[4] ? r[5] & 0x3F : -1;
            a[3] = gsm_band(le16(r));
        }
        gs.around_ms = now;
    } else if (code == 0x513A && n >= 6) {
        gs.rxlev_full = p[2];
        gs.rxlev_sub = p[3];
        gs.rxqual_full = p[4];
        gs.rxqual_sub = p[5];
        gs.meas_ms = now;
    } else if (code == 0x5088 && n >= 35) {
        if (!gs.txlev_ms || now - gs.txlev_ms > DED_HOLD_MS) {
            gs.txlev = (int)le16(p + 9);
            gs.ta = p[2];
            gs.txlev_ms = now;
        }
    } else if (code == 0x5138 && n >= 1) {
        gs.dsc = n >= 4 ? (int)le32(p) : p[0];
        gs.dsc_ms = now;
    } else if (code == 0x513C && n >= 1) {
        int cnt = p[0];
        if (1 + cnt * 2 <= n) {
            gs.ba_n = cnt;
            gs.ba_ms = now;
        }
    }
}

/* The "gsm" part of the stats: C/I over the window's bursts (held briefly), reselection values, the timeslots
 * received on and, while there is one, the dedicated channel. */
static size_t gsm_put(char *out, size_t cap, long now) {
    size_t o = 0;
#define SPUT(...) do { int put_ = snprintf(out + o, o < cap ? cap - o : 0, __VA_ARGS__); if (put_ > 0) o += (size_t)put_; } while (0)
    long last = gs.meas_ms > gs.txlev_ms ? gs.meas_ms : gs.txlev_ms;
    int ded = last && now - last <= DED_HOLD_MS;
    double rx = gs.snr_n ? gs.rx_sum / gs.snr_n : 0;
    int bursts = gs.snr_n;
    /* GPRS timeslots: the bursts the cell actually sent on each (within TS_QUIET_DB of the timeslot's strongest) give
     * its level and C/I; across the timeslots, those within TS_QUIET_DB of the strongest of all give the PDCH C/I. */
    int ts_used[8] = {0}, ts_heard[8] = {0}, top_all = -32768, pdch_n = 0;
    double ts_level[8] = {0}, ts_quality[8] = {0}, pdch_sum = 0;
    for (int i = 0; i < 8; i++) {
        int top = -32768;
        for (int k = 0; k < gs.ts_n[i]; k++) if (gs.ts_rx[i][k] > top) top = gs.ts_rx[i][k];
        if (top > top_all) top_all = top;
        for (int k = 0; k < gs.ts_n[i]; k++) {
            if (gs.ts_rx[i][k] < top - TS_QUIET_DB * 16) continue;
            ts_level[i] += gs.ts_rx[i][k] / 16.0;
            ts_used[i]++;
            if (gs.ts_snr[i][k]) { ts_quality[i] += burst_snr_db(gs.ts_snr[i][k]); ts_heard[i]++; }
        }
    }
    for (int i = 0; i < 8; i++)
        for (int k = 0; k < gs.ts_n[i]; k++)
            if (gs.ts_snr[i][k] && gs.ts_rx[i][k] >= top_all - TS_QUIET_DB * 16) { pdch_sum += burst_snr_db(gs.ts_snr[i][k]); pdch_n++; }
    /* In a call the channel's bursts, otherwise the serving cell's CCCH (in idle a paging block every 0.5–2 s, so it
     * is held over windows without one). In packet transfer the modem stops logging 0x506C: the TBF's timeslots then. */
    if (gs.snr_n) { gs.ci = gs.snr_sum / gs.snr_n; gs.row_rx = rx; gs.ci_ms = now; gs.ci_pdch = 0; }
    else if (pdch_n) { gs.ci = pdch_sum / pdch_n; gs.ci_ms = now; gs.ci_pdch = 1; }
    gs.snr_sum = gs.rx_sum = 0;
    gs.snr_n = 0;
    int ci = gs.ci_ms && now - gs.ci_ms <= DED_HOLD_MS;
    /* The window's commonest speech-frame DL mode, UL mode indication and quality, held briefly. */
    if (gs.sp_n) {
        int m = -1, u = -1, q = -1;
        for (int i = 0; i < 32; i++) if (gs.sp_mode[i] && (m < 0 || gs.sp_mode[i] > gs.sp_mode[m])) m = i;
        for (int i = 0; i < 4; i++) if (gs.sp_cmi_ul[i] && (u < 0 || gs.sp_cmi_ul[i] > gs.sp_cmi_ul[u])) u = i;
        for (int i = 0; i < 8; i++) if (gs.sp_quality[i] && (q < 0 || gs.sp_quality[i] > gs.sp_quality[q])) q = i;
        gs.sp_dl = m; gs.sp_ul = u; gs.sp_q = q; gs.sp_ch = gs.sp_channel; gs.sp_ms = now;
    }
    memset(gs.sp_mode, 0, sizeof gs.sp_mode);
    memset(gs.sp_cmi_ul, 0, sizeof gs.sp_cmi_ul);
    memset(gs.sp_quality, 0, sizeof gs.sp_quality);
    gs.sp_n = 0;
    int speech = gs.sp_ms && now - gs.sp_ms <= DED_HOLD_MS;
    int resel = gs.resel_n && now - gs.resel_ms <= 10000;
    int around = gs.around_n && now - gs.around_ms <= 10000;
    int tss = 0;
    for (int i = 0; i < 8; i++) if (gs.ts_n[i]) tss++;
    int call_row = ded && bursts && gs.ch_known && gs.ch_type <= 1;
    /* Outside a call: the channel C/I comes from, at timeslot 0 (the CCCH's), or at the dedicated channel's timeslot
     * on an SDCCH; from the timeslots, they are the rows. */
    int ci_row = !call_row && ci && !gs.ci_pdch && gs.burst_arfcn;
    int cell_recent = gs.cell_ms && now - gs.cell_ms <= 10000;
    int dsc_ok = gs.dsc_ms && now - gs.dsc_ms <= 10000;
    int ba_ok = gs.ba_ms && now - gs.ba_ms <= 10000;
    if (!ci && !ded && !speech && !resel && !around && !tss && !call_row && !dsc_ok && !ba_ok) { gs.bq_n = 0; return 0; }
    SPUT(",\"gsm\":{\"v\":1");
    if (ci) SPUT(",\"ci\":%.1f", gs.ci);
    /* The cell last selected: [ARFCN, BSIC (-1 unknown), MCC, MNC, LAC, CI, band MHz (0 unknown)]; a reader takes it
     * for the cell on its ARFCN. Cells around: [ARFCN, RX power dBm, BSIC (-1 not decoded), band MHz]. */
    if (gs.cell_ms)
        SPUT(",\"cell\":[%d,%d,\"%s\",\"%s\",%d,%d,%d]", gs.cell_arfcn, gs.cell_bsic, gs.cell_mcc, gs.cell_mnc, gs.cell_lac,
             gs.cell_ci, gs.cell_band);
    if (cell_recent) SPUT(",\"bcch_arfcn\":%d,\"bsic\":%d,\"cid\":%d,\"lac\":%d", gs.cell_arfcn, gs.cell_bsic, gs.cell_ci, gs.cell_lac);
    if (dsc_ok) SPUT(",\"dsc\":%d", gs.dsc);
    if (ba_ok) SPUT(",\"ba\":%d", gs.ba_n);
    if (around) {
        SPUT(",\"surround\":%d,\"around\":[", gs.around_n);
        for (int i = 0; i < gs.around_n; i++)
            SPUT("%s[%d,%.1f,%d,%d]", i ? "," : "", gs.around[i][0], gs.around[i][1] / 16.0, gs.around[i][2], gs.around[i][3]);
        SPUT("]");
    }
    if (resel) {
        SPUT(",\"resel\":[");
        for (int i = 0; i < gs.resel_n; i++) SPUT("%s[%d,%d,%d,%d]", i ? "," : "", gs.resel[i][0], gs.resel[i][1], gs.resel[i][2], gs.resel[i][3]);
        SPUT("]");
    }
    /* One row per timeslot: [ARFCN, TN, RX power dBm, C/I dB]. A row whose channel hops has its frequencies, lowest
     * first, at the same index of "chan_hops" (null for the others) and the lowest as its ARFCN: a TBF's from the
     * timeslot's bursts, a call's or an SDCCH's from 0x5135. */
    if (tss || call_row || ci_row) {
        int hop[9][HOP_FREQS], hops[9], rows = 0, hopping = 0;
        SPUT(",\"chans\":[");
        if (call_row || ci_row) {
            int own = ded && gs.ch_known && gs.ch_hop && gs.ch_listed > 1;
            hops[rows] = own ? gs.ch_listed : 0;
            if (own) { memcpy(hop[rows], gs.ch_list, sizeof gs.ch_list); sort_freqs(hop[rows], hops[rows]); hopping = 1; }
            if (call_row) SPUT("[%d,%d,%.1f,%.1f]", own ? hop[rows][0] : gs.ch_arfcn, gs.ch_tn, rx, gs.ci);
            else SPUT("[%d,%d,%.1f,%.1f]", own ? hop[rows][0] : gs.burst_arfcn, ded && gs.ch_known ? gs.ch_tn : 0, gs.row_rx, gs.ci);
            rows++;
        }
        if (!call_row)
            for (int i = 0; i < 8; i++) {
                if (!gs.ts_n[i]) continue;
                hops[rows] = gs.ts_nf[i] > 1 ? gs.ts_nf[i] : 0;
                if (hops[rows]) { memcpy(hop[rows], gs.ts_freq[i], sizeof gs.ts_freq[i]); sort_freqs(hop[rows], hops[rows]); hopping = 1; }
                SPUT("%s[%d,%d,%.1f,", rows ? "," : "", hops[rows] ? hop[rows][0] : gs.ts_arfcn[i], i, ts_level[i] / ts_used[i]);
                if (ts_heard[i]) SPUT("%.1f]", ts_quality[i] / ts_heard[i]); else SPUT("null]");
                rows++;
            }
        SPUT("]");
        if (hopping) {
            SPUT(",\"chan_hops\":[");
            for (int r = 0; r < rows; r++) {
                if (r) SPUT(",");
                if (!hops[r]) { SPUT("null"); continue; }
                for (int j = 0; j < hops[r]; j++) SPUT("%s%d", j ? "," : "[", hop[r][j]);
                SPUT("]");
            }
            SPUT("]");
        }
        /* This window by frequency: a hopping call's bursts, else the timeslots' bursts the cell sent (within
         * TS_QUIET_DB of the strongest of all). While a row hops: "freqs", [ARFCN, timeslots, RX power dBm, C/I dB]
         * over FREQ_SPAN_MS, lowest ARFCN first. */
        struct freq_window *w = &gs.fw[gs.fw_next];
        gs.fw_next = (gs.fw_next + 1) % FREQ_WINDOWS;
        w->at = now;
        w->n = 0;
        if (call_row) {
            if (gs.ch_hop) {
                memcpy(w->f, gs.bq, sizeof gs.bq);
                w->n = gs.bq_n;
                for (int f = 0; f < w->n; f++) w->f[f].ts_mask = 1 << (gs.ch_tn & 7);
            }
        } else {
            for (int i = 0; i < 8; i++)
                for (int k = 0; k < gs.ts_n[i]; k++)
                    if (gs.ts_rx[i][k] >= top_all - TS_QUIET_DB * 16)
                        freq_add(w->f, &w->n, HOP_FREQS, gs.ts_burst_arfcn[i][k], i, gs.ts_rx[i][k] / 16.0, gs.ts_snr[i][k]);
        }
        struct freq_acc span[2 * HOP_FREQS];
        int spanned = 0;
        for (int v = 0; v < FREQ_WINDOWS && hopping; v++) {
            const struct freq_window *u = &gs.fw[v];
            if (!u->at || now - u->at > FREQ_SPAN_MS) continue;
            for (int f = 0; f < u->n; f++) {
                int j = 0;
                while (j < spanned && span[j].arfcn != u->f[f].arfcn) j++;
                if (j == spanned) {
                    if (spanned >= 2 * HOP_FREQS) continue;
                    span[spanned++] = u->f[f];
                    continue;
                }
                span[j].ts_mask |= u->f[f].ts_mask;
                span[j].rx += u->f[f].rx; span[j].n_rx += u->f[f].n_rx;
                span[j].ci += u->f[f].ci; span[j].n_ci += u->f[f].n_ci;
            }
        }
        if (spanned > 1) {
            for (int i = 1; i < spanned; i++)
                for (int k = i; k > 0 && span[k - 1].arfcn > span[k].arfcn; k--) { struct freq_acc t = span[k]; span[k] = span[k - 1]; span[k - 1] = t; }
            SPUT(",\"freqs\":[");
            for (int f = 0; f < spanned; f++) {
                SPUT("%s[%d,%d,%.1f,", f ? "," : "", span[f].arfcn, span[f].ts_mask, span[f].rx / span[f].n_rx);
                if (span[f].n_ci) SPUT("%.1f]", span[f].ci / span[f].n_ci); else SPUT("null]");
            }
            SPUT("]");
        }
    }
    gs.bq_n = 0;
    memset(gs.ts_n, 0, sizeof gs.ts_n);
    memset(gs.ts_nf, 0, sizeof gs.ts_nf);
    if (speech) SPUT(",\"speech\":{\"ch\":%d,\"dl\":%d,\"ul\":%d,\"acs\":[%d,%d],\"q\":%d}", gs.sp_ch, gs.sp_dl, gs.sp_ul, gs.sp_acs_dl, gs.sp_acs_ul, gs.sp_q);
    if (ded) {
        SPUT(",\"ded\":{");
        if (gs.ch_known)
            SPUT("\"type\":%d,\"sub\":%d,\"tn\":%d,\"tsc\":%d,\"hop\":%d,\"maio\":%d,\"hsn\":%d,\"arfcn\":%d,\"freqs\":%d,"
                 "\"cipher\":%d,\"mode\":%d,\"dtx\":%d,",
                 gs.ch_type, gs.ch_sub == 0xFF ? -1 : gs.ch_sub, gs.ch_tn, gs.ch_tsc, gs.ch_hop, gs.ch_maio, gs.ch_hsn,
                 gs.ch_arfcn, gs.ch_freqs, gs.cipher_on ? gs.cipher_alg : -1, gs.mode, gs.dtx);
        if (gs.txlev_ms && now - gs.txlev_ms <= DED_HOLD_MS) SPUT("\"txlev\":%d,\"ta\":%d,", gs.txlev, gs.ta);
        if (gs.rlt_ms && now - gs.rlt_ms <= DED_HOLD_MS) SPUT("\"rlt\":%d,", gs.rlt);
        if (gs.meas_ms && now - gs.meas_ms <= DED_HOLD_MS)
            SPUT("\"rxlev\":[%d,%d],\"rxqual\":[%d,%d],", gs.rxlev_full, gs.rxlev_sub, gs.rxqual_full, gs.rxqual_sub);
        if (out[o - 1] == ',') o--;
        SPUT("}");
    }
    SPUT("}");
#undef SPUT
    return o;
}

#endif
