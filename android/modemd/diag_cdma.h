/* CDMA2000 1xRTT and 1xEV-DO (HDR) physical/MAC logs and the "cdma" / "evdo" objects they add to "stats".
 * Part of efira-diagd.c. */
#ifndef DIAG_CDMA_H
#define DIAG_CDMA_H

/* ── CDMA2000 1xRTT & 1xEV-DO ────────────────────────────────────────
 * Physical and MAC logs decoded per SIM:
 *   0x100E Markov Frame Rate Statistics: forward frame and erasure counts (FER).
 *   0x102C Reverse Power Control: band class and reverse channel radio config.
 *   0x1068 1xEV-DO Air Link Summary: per-record predicted DRC, filtered SINR, packet error rate, PA state.
 *   0x1069 1xEV-DO Power (13 bytes per record): TX open-loop, closed-loop adjust, pilot and total power,
 *     RX AGC antenna 0 and 1 (signed Q8, 1/256 dBm).
 *   0x107E 1xEV-DO State (9 bytes): AT state, session state, hybrid mode.
 *   0x108B 1xEV-DO Pilot Sets v2: band class, channel, active / candidate / neighbor sets with PN offset and
 *     pilot energy (10*log10(energy / 512.0) dB).
 *   0x1093 1x Active Set: band class, channel, active set pilot PNs.
 *   0x1183 1xEV-DO Debug Display: channel, band class, RX AGC 0/1 (s8 dBm), TX AGC (s8 dBm), serving PN,
 *     AT / session state, sector ID, color code.
 *   0x119B / 0x119D Srch TNG 1x Searcher Dump & Demod Status: subpacket container carrying searcher state (id 1),
 *     RF band/channel/AGC/TX (id 2), active set PNs (id 3), forward frame erasure stats (id 14), RX AGC (id 25).
 */

#define CDMA_HOLD_MS 5000
#define CDMA_PILOTS 24

struct cdma_pilot {
    int used;
    int pn;           /* 0..511 */
    int set;          /* 0 active, 1 candidate, 2 neighbor */
    int band;         /* -1 unknown, 0..31 */
    int channel;      /* -1 unknown */
    int has_ecio;
    double ecio;      /* dB */
    long seen_ms;
};

struct cdma_state {
    long at_ms;
    int band;         /* -1 unknown */
    int channel;      /* -1 unknown */
    int pn;           /* -1 unknown */
    int state;        /* -1 unknown (Searcher State) */
    int rc;           /* 0 unknown, 1..9 radio config */
    long cell_ms;

    struct mean rssi, rssi_rx[2], ecio, tx;
    double h_rssi, h_rssi_rx[2], h_ecio, h_tx;
    long h_rssi_ms, h_rssi_rx_ms[2], h_ecio_ms, h_tx_ms;

    /* 1x frame erasure counters (Srch TNG subpacket 14 or 0x100E) */
    uint32_t last_rx_frames, last_err_frames;
    int has_last_frames;
    uint64_t win_rx_frames, win_err_frames;
    double h_fer;
    long h_fer_ms;

    struct cdma_pilot pilots[CDMA_PILOTS];
};

struct evdo_state {
    long at_ms;
    int band;         /* -1 unknown */
    int channel;      /* -1 unknown */
    int pn;           /* -1 unknown */
    int color_code;   /* -1 unknown */
    int at_state;     /* -1 unknown, 0..5 */
    int sess_state;   /* -1 unknown, 0..4 */
    int hybrid;       /* -1 unknown, 0/1 */
    long cell_ms;

    struct mean rssi, rssi_rx[2], ecio, sinr, tx, tx_pilot, tx_open, tx_closed, per;
    double h_rssi, h_rssi_rx[2], h_ecio, h_sinr, h_tx, h_tx_pilot, h_tx_open, h_tx_closed, h_per;
    long h_rssi_ms, h_rssi_rx_ms[2], h_ecio_ms, h_sinr_ms, h_tx_ms, h_tx_pilot_ms, h_tx_open_ms, h_tx_closed_ms, h_per_ms;

    int drc;          /* -1 unknown, 0..14 */
    double dl_kbps;
    long drc_ms;

    struct cdma_pilot pilots[CDMA_PILOTS];
};

static struct cdma_state cdma_s[SIMS];
static struct evdo_state evdo_s[SIMS];
#define cd (cdma_s[sim])
#define ev (evdo_s[sim])

/* 1xEV-DO Rev. 0 / Rev. A nominal forward link data rate (kbps) by DRC index 0..14 (3GPP2 C.S0024). */
static const double EVDO_DRC_KBPS[15] = {
    0.0, 38.4, 76.8, 153.6, 307.2, 307.2, 614.4, 614.4,
    921.6, 1228.8, 1228.8, 1843.2, 2457.6, 1536.0, 3072.0,
};

static const char *const EVDO_AT_STATES[6] = {
    "Inactive", "Acquisition", "Sync", "Idle", "Access", "Connected",
};

static const char *const EVDO_SESSION_STATES[5] = {
    "Closed", "AMP Setup", "AT Negotiation", "AN Negotiation", "Open",
};

static const char *const CDMA_SRCH_STATES[10] = {
    "Inactive", "CDMA", "Acq", "Sync", "Idle", "Access", "Traffic", "Sleep", "Meas", "Scan",
};

static int cdma_valid_rssi(double v) { return v >= -130.0 && v <= -15.0; }
static int cdma_valid_ecio(double v) { return v >= -32.0 && v <= 0.5; }
static int cdma_valid_sinr(double v) { return v >= -20.0 && v <= 30.0; }
static int cdma_valid_tx(double v) { return v >= -65.0 && v <= 35.0; }

static void cdma_init_if_needed(long now) {
    if (!cd.at_ms) {
        cd.band = cd.channel = cd.pn = cd.state = -1;
    }
    cd.at_ms = now;
}

static void evdo_init_if_needed(long now) {
    if (!ev.at_ms) {
        ev.band = ev.channel = ev.pn = ev.color_code = ev.at_state = ev.sess_state = ev.hybrid = ev.drc = -1;
    }
    ev.at_ms = now;
}

static struct cdma_pilot *cdma_pilot_slot(struct cdma_pilot *pool, int pn, int set, int band, int ch, long now) {
    struct cdma_pilot *free_s = NULL, *oldest = &pool[0];
    for (int i = 0; i < CDMA_PILOTS; i++) {
        struct cdma_pilot *p = &pool[i];
        if (p->used && p->pn == pn && (band < 0 || p->band < 0 || p->band == band) && (ch < 0 || p->channel < 0 || p->channel == ch)) {
            p->set = set;
            if (band >= 0) p->band = band;
            if (ch >= 0) p->channel = ch;
            p->seen_ms = now;
            return p;
        }
        if (!p->used && !free_s) free_s = p;
        if (p->used && p->seen_ms < oldest->seen_ms) oldest = p;
    }
    struct cdma_pilot *slot = free_s ? free_s : oldest;
    memset(slot, 0, sizeof *slot);
    slot->used = 1;
    slot->pn = pn;
    slot->set = set;
    slot->band = band;
    slot->channel = ch;
    slot->seen_ms = now;
    return slot;
}

/* Converts raw linear EV-DO pilot energy (1..1022, reference 512 = 0 dB) to Ec/Io in dB. */
static int evdo_energy_db(uint16_t raw, double *out) {
    if (raw < 1 || raw > 1022) return 0;
    double db = 10.0 * log10((double)raw / 512.0);
    if (!cdma_valid_ecio(db)) return 0;
    *out = db;
    return 1;
}

/* 0x1093: CDMA2000 1x Active Set. */
static void cdma_1093(const uint8_t *p, int n, long now) {
    if (n < 5) return;
    int band = p[1];
    int ch = (int)le16(p + 2);
    int np = p[4];
    if (band > 31) return;
    cdma_init_if_needed(now);
    cd.band = band;
    cd.channel = ch;
    cd.cell_ms = now;
    int pos = 5;
    for (int i = 0; i < np && pos + 15 <= n; i++, pos += 15) {
        int pn = (int)le16(p + pos);
        if (pn >= 0 && pn < 512) {
            if (i == 0) cd.pn = pn;
            cdma_pilot_slot(cd.pilots, pn, 0, band, ch, now);
        }
    }
}

/* 0x102C: CDMA2000 1x Reverse Power Control. */
static void cdma_102c(const uint8_t *p, int n, long now) {
    if (n < 4) return;
    int band = p[1];
    int rc = p[2] & 0x0F;
    if (band > 31) return;
    cdma_init_if_needed(now);
    cd.band = band;
    if (rc > 0 && rc <= 9) cd.rc = rc;
    cd.cell_ms = now;
}

/* 0x100E: CDMA2000 Markov Frame Rate Statistics. */
static void cdma_100e(const uint8_t *p, int n, long now) {
    if (n < 12) return;
    uint32_t total = le32(p + 4);
    uint32_t bad = le32(p + 8);
    if (total == 0 || bad > total) return;
    cdma_init_if_needed(now);
    cd.win_rx_frames += total;
    cd.win_err_frames += bad;
    cd.h_fer = 100.0 * (double)bad / (double)total;
    cd.h_fer_ms = now;
}

/* 0x119B / 0x119D: Srch TNG 1x Searcher Dump & Demod Status (subpacket container). */
static void cdma_srch_tng(const uint8_t *p, int n, long now) {
    if (n < 4) return;
    int ver = p[0];
    int nsub = p[1];
    if (ver == 0 || ver > 8 || nsub == 0 || nsub > 32) return;
    cdma_init_if_needed(now);
    int pos = 4;
    for (int s = 0; s < nsub && pos + 4 <= n; s++) {
        uint8_t sp_id = p[pos];
        uint8_t sp_ver = p[pos + 1];
        uint16_t sp_sz = le16(p + pos + 2);
        if (sp_sz < 4 || pos + sp_sz > n) break;
        const uint8_t *sp = p + pos;
        if (sp_id == 1 && sp_sz >= 8) {
            /* Subpacket 1: Searcher State and Forward Channel RC */
            cd.state = sp[4];
            int fch_rc = sp[6] & 0x0F;
            if (fch_rc > 0 && fch_rc <= 9) cd.rc = fch_rc;
            cd.cell_ms = now;
        } else if (sp_id == 2) {
            /* Subpacket 2: RF Info (band, channel, RX0/RX1 AGC, TX AGC) */
            if (sp_ver == 1 && sp_sz >= 16) {
                int band = sp[4];
                int ch = (int)le16(sp + 6);
                double rx0 = (double)(int8_t)sp[10];
                double rx1 = (double)(int8_t)sp[11];
                double tx = (double)(int8_t)sp[14];
                if (band <= 31) { cd.band = band; cd.channel = ch; cd.cell_ms = now; }
                if (cdma_valid_rssi(rx0)) {
                    mean_add(&cd.rssi_rx[0], rx0); cd.h_rssi_rx[0] = rx0; cd.h_rssi_rx_ms[0] = now;
                }
                if (cdma_valid_rssi(rx1)) {
                    mean_add(&cd.rssi_rx[1], rx1); cd.h_rssi_rx[1] = rx1; cd.h_rssi_rx_ms[1] = now;
                }
                double best = cdma_valid_rssi(rx0) && cdma_valid_rssi(rx1) ? (rx0 > rx1 ? rx0 : rx1)
                            : cdma_valid_rssi(rx0) ? rx0 : rx1;
                if (cdma_valid_rssi(best)) {
                    mean_add(&cd.rssi, best); cd.h_rssi = best; cd.h_rssi_ms = now;
                }
                if (cdma_valid_tx(tx) && tx != 0.0) {
                    mean_add(&cd.tx, tx); cd.h_tx = tx; cd.h_tx_ms = now;
                }
            } else if (sp_ver == 2 && sp_sz >= 20) {
                int band = sp[13];
                int ch = (int)le16(sp + 14);
                double rx0 = (double)(int8_t)sp[16];
                if (band <= 31) { cd.band = band; cd.channel = ch; cd.cell_ms = now; }
                if (cdma_valid_rssi(rx0)) {
                    mean_add(&cd.rssi, rx0); cd.h_rssi = rx0; cd.h_rssi_ms = now;
                    mean_add(&cd.rssi_rx[0], rx0); cd.h_rssi_rx[0] = rx0; cd.h_rssi_rx_ms[0] = now;
                }
            }
        } else if (sp_id == 3 && sp_sz >= 12) {
            /* Subpacket 3: Active Set (num_sectors @ +8, max_peaks @ +9, ref_pn @ +10) */
            int nsec = sp[8];
            int max_peaks = sp[9];
            int ref_pn = (int)le16(sp + 10);
            if (ref_pn >= 0 && ref_pn < 512) { cd.pn = ref_pn; cd.cell_ms = now; }
            int off = 12;
            int sec_stride = 12 + (max_peaks > 0 && max_peaks <= 8 ? max_peaks * 4 : 0);
            for (int k = 0; k < nsec && off + 12 <= sp_sz; k++, off += sec_stride) {
                int pn = (int)le16(sp + off);
                if (pn >= 0 && pn < 512) {
                    struct cdma_pilot *pl = cdma_pilot_slot(cd.pilots, pn, 0, cd.band, cd.channel, now);
                    if (max_peaks > 0 && off + 16 <= sp_sz) {
                        uint16_t eng = le16(sp + off + 14);
                        double ecio = 0.0;
                        if (evdo_energy_db(eng, &ecio)) {
                            pl->ecio = ecio;
                            pl->has_ecio = 1;
                            if (pn == cd.pn || k == 0) {
                                mean_add(&cd.ecio, ecio); cd.h_ecio = ecio; cd.h_ecio_ms = now;
                            }
                        }
                    }
                }
            }
        } else if (sp_id == 14 && sp_sz >= 16) {
            /* Subpacket 14: Forward Frame & Erasure Counts (cumulative) */
            uint32_t rx_f = le32(sp + 8);
            uint32_t err_f = le32(sp + 12);
            if (cd.has_last_frames && rx_f >= cd.last_rx_frames && err_f >= cd.last_err_frames) {
                uint32_t dr = rx_f - cd.last_rx_frames;
                uint32_t de = err_f - cd.last_err_frames;
                if (dr > 0 && de <= dr && dr < 100000u) {
                    cd.win_rx_frames += dr;
                    cd.win_err_frames += de;
                    cd.h_fer = 100.0 * (double)de / (double)dr;
                    cd.h_fer_ms = now;
                }
            }
            cd.last_rx_frames = rx_f;
            cd.last_err_frames = err_f;
            cd.has_last_frames = 1;
        } else if (sp_id == 25 && sp_sz >= 8) {
            /* Subpacket 25: RX AGC (i16, Q8 or whole dBm) */
            int16_t raw = (int16_t)le16(sp + 6);
            double dbm = (raw < -150 || raw > 0) ? (double)raw / 256.0 : (double)raw;
            if (cdma_valid_rssi(dbm)) {
                mean_add(&cd.rssi, dbm); cd.h_rssi = dbm; cd.h_rssi_ms = now;
            }
        }
        pos += sp_sz;
    }
}

/* 0x1069: 1xEV-DO Power (13-byte records: flags, TX open/closed/pilot/total, RX0/RX1 in Q8 dBm). */
static void evdo_1069(const uint8_t *p, int n, long now) {
    if (n < 13) return;
    evdo_init_if_needed(now);
    for (int off = 0; off + 13 <= n; off += 13) {
        int pa_on = (p[off] >> 5) & 1;
        double tx_open = (double)(int16_t)le16(p + off + 1) / 256.0;
        double tx_closed = (double)(int16_t)le16(p + off + 3) / 256.0;
        double tx_pilot = (double)(int16_t)le16(p + off + 5) / 256.0;
        double tx_total = (double)(int16_t)le16(p + off + 7) / 256.0;
        double rx0 = (double)(int16_t)le16(p + off + 9) / 256.0;
        double rx1 = (double)(int16_t)le16(p + off + 11) / 256.0;
        int v0 = cdma_valid_rssi(rx0), v1 = cdma_valid_rssi(rx1);
        if (v0) { mean_add(&ev.rssi_rx[0], rx0); ev.h_rssi_rx[0] = rx0; ev.h_rssi_rx_ms[0] = now; }
        if (v1) { mean_add(&ev.rssi_rx[1], rx1); ev.h_rssi_rx[1] = rx1; ev.h_rssi_rx_ms[1] = now; }
        if (v0 || v1) {
            double best = v0 && v1 ? (rx0 > rx1 ? rx0 : rx1) : v0 ? rx0 : rx1;
            mean_add(&ev.rssi, best); ev.h_rssi = best; ev.h_rssi_ms = now;
        }
        if (pa_on) {
            if (cdma_valid_tx(tx_total)) { mean_add(&ev.tx, tx_total); ev.h_tx = tx_total; ev.h_tx_ms = now; }
            if (cdma_valid_tx(tx_pilot)) { mean_add(&ev.tx_pilot, tx_pilot); ev.h_tx_pilot = tx_pilot; ev.h_tx_pilot_ms = now; }
            if (cdma_valid_tx(tx_open)) { mean_add(&ev.tx_open, tx_open); ev.h_tx_open = tx_open; ev.h_tx_open_ms = now; }
            if (tx_closed >= -40.0 && tx_closed <= 40.0) {
                mean_add(&ev.tx_closed, tx_closed); ev.h_tx_closed = tx_closed; ev.h_tx_closed_ms = now;
            }
        }
    }
}

/* 0x107E: 1xEV-DO State (9 bytes). */
static void evdo_107e(const uint8_t *p, int n, long now) {
    if (n < 2) return;
    evdo_init_if_needed(now);
    if (p[0] < 6) ev.at_state = p[0];
    if (p[1] < 5) ev.sess_state = p[1];
    if (n >= 9) ev.hybrid = p[8] ? 1 : 0;
    ev.cell_ms = now;
}

/* 0x1183: 1xEV-DO Debug Display (17+ bytes). */
static void evdo_1183(const uint8_t *p, int n, long now) {
    if (n < 17) return;
    evdo_init_if_needed(now);
    int ch = (int)bits(p, 0, 11);
    int band = (int)bits(p, 11, 5);
    double rx0 = (double)(int8_t)p[2];
    double rx1 = (double)(int8_t)p[3];
    double tx = (double)(int8_t)p[4];
    int pn = (int)le16(p + 5);
    ev.band = band;
    ev.channel = ch;
    if (pn >= 0 && pn < 512) ev.pn = pn;
    if (p[11] < 6) ev.at_state = p[11];
    if (p[12] < 5) ev.sess_state = p[12];
    ev.color_code = p[16];
    ev.cell_ms = now;
    int v0 = cdma_valid_rssi(rx0), v1 = cdma_valid_rssi(rx1);
    if (v0) { mean_add(&ev.rssi_rx[0], rx0); ev.h_rssi_rx[0] = rx0; ev.h_rssi_rx_ms[0] = now; }
    if (v1) { mean_add(&ev.rssi_rx[1], rx1); ev.h_rssi_rx[1] = rx1; ev.h_rssi_rx_ms[1] = now; }
    if (v0 || v1) {
        double best = v0 && v1 ? (rx0 > rx1 ? rx0 : rx1) : v0 ? rx0 : rx1;
        mean_add(&ev.rssi, best); ev.h_rssi = best; ev.h_rssi_ms = now;
    }
    if (cdma_valid_tx(tx) && tx != 0.0) {
        mean_add(&ev.tx, tx); ev.h_tx = tx; ev.h_tx_ms = now;
    }
}

/* 0x108B: 1xEV-DO Pilot Sets, Version 2 (11-byte header + active/candidate/neighbor arrays of 10-byte entries). */
static void evdo_108b(const uint8_t *p, int n, long now) {
    if (n < 11) return;
    int n_act = p[1];
    int ch = (int)bits(p, 24, 11);
    int band = (int)bits(p, 35, 5);
    int n_cand = p[6];
    int n_nbr = p[8];
    if (n_act > 16 || n_cand > 16 || n_nbr > 64) return;
    evdo_init_if_needed(now);
    ev.band = band;
    ev.channel = ch;
    ev.cell_ms = now;
    int pos = 11;
    double best_ecio = -1000.0;
    int best_pn = -1;
    for (int i = 0; i < n_act && pos + 10 <= n; i++, pos += 10) {
        int pn = (int)le16(p + pos);
        uint16_t eng = le16(p + pos + 2);
        if (pn >= 0 && pn < 512) {
            struct cdma_pilot *pl = cdma_pilot_slot(ev.pilots, pn, 0, band, ch, now);
            double ecio = 0.0;
            if (evdo_energy_db(eng, &ecio)) {
                pl->ecio = ecio;
                pl->has_ecio = 1;
                if (ecio > best_ecio) { best_ecio = ecio; best_pn = pn; }
            } else if (best_pn < 0) {
                best_pn = pn;
            }
        }
    }
    if (best_pn >= 0) ev.pn = best_pn;
    if (best_ecio > -999.0) {
        mean_add(&ev.ecio, best_ecio); ev.h_ecio = best_ecio; ev.h_ecio_ms = now;
    }
    for (int i = 0; i < n_cand && pos + 10 <= n; i++, pos += 10) {
        int pn = (int)le16(p + pos);
        uint16_t eng = le16(p + pos + 2);
        int cch = (int)bits(p + pos, 32, 11);
        int cband = (int)bits(p + pos, 43, 5);
        if (pn >= 0 && pn < 512) {
            struct cdma_pilot *pl = cdma_pilot_slot(ev.pilots, pn, 1, cband, cch, now);
            double ecio = 0.0;
            if (evdo_energy_db(eng, &ecio)) { pl->ecio = ecio; pl->has_ecio = 1; }
        }
    }
    for (int i = 0; i < n_nbr && pos + 10 <= n; i++, pos += 10) {
        int pn = (int)le16(p + pos);
        uint16_t eng = le16(p + pos + 2);
        int nch = (int)bits(p + pos, 32, 11);
        int nband = (int)bits(p + pos, 43, 5);
        if (pn >= 0 && pn < 512) {
            struct cdma_pilot *pl = cdma_pilot_slot(ev.pilots, pn, 2, nband, nch, now);
            double ecio = 0.0;
            if (evdo_energy_db(eng, &ecio)) { pl->ecio = ecio; pl->has_ecio = 1; }
        }
    }
}

/* 0x1068: 1xEV-DO Air Link Summary (compact 7-byte core record or full 44-byte record). */
static void evdo_1068(const uint8_t *p, int n, long now) {
    if (n < 7) return;
    evdo_init_if_needed(now);
    /* Core fields at bytes 0..6: best ASP index (4b), PA state (1b), pkt rx flag (1b), inst PER (u16, 0.01% or Q8). */
    int asp = p[0] & 0x0F;
    uint16_t per_raw = le16(p + 1);
    if (per_raw <= 10000) {
        double per_pct = (double)per_raw / 100.0;
        mean_add(&ev.per, per_pct); ev.h_per = per_pct; ev.h_per_ms = now;
    }
    /* Full Air Link Summary layout when additional slot DRC / ASP SINR / ASP PN arrays follow. */
    if (n >= 44) {
        int drc = p[7] & 0x0F;
        if (drc <= 14) {
            ev.drc = drc;
            ev.dl_kbps = EVDO_DRC_KBPS[drc];
            ev.drc_ms = now;
        }
        int asp_idx = asp < 6 ? asp : 0;
        /* Filtered SINR (Q9 dB, 1/512 dB) at offset 16 + 2*asp_idx */
        int16_t sinr_raw = (int16_t)le16(p + 16 + asp_idx * 2);
        double sinr = (double)sinr_raw / 512.0;
        if (cdma_valid_sinr(sinr)) {
            mean_add(&ev.sinr, sinr); ev.h_sinr = sinr; ev.h_sinr_ms = now;
        }
        /* Serving ASP Pilot PN at offset 28 + 2*asp_idx */
        int pn = (int)le16(p + 28 + asp_idx * 2);
        if (pn >= 0 && pn < 512) { ev.pn = pn; ev.cell_ms = now; }
    }
}

static void cdma_log(uint16_t code, const uint8_t *p, int n) {
    long now = now_ms();
    switch (code) {
        case 0x100E: cdma_100e(p, n, now); break;
        case 0x102C: cdma_102c(p, n, now); break;
        case 0x1068: evdo_1068(p, n, now); break;
        case 0x1069: evdo_1069(p, n, now); break;
        case 0x107E: evdo_107e(p, n, now); break;
        case 0x108B: evdo_108b(p, n, now); break;
        case 0x1093: cdma_1093(p, n, now); break;
        case 0x1183: evdo_1183(p, n, now); break;
        case 0x119B:
        case 0x119D: cdma_srch_tng(p, n, now); break;
        default: break;
    }
}

static void cdma_window_reset(void) {
    cd.rssi = cd.ecio = cd.tx = (struct mean){ 0 };
    cd.rssi_rx[0] = cd.rssi_rx[1] = (struct mean){ 0 };
    cd.win_rx_frames = cd.win_err_frames = 0;
}

static void evdo_window_reset(void) {
    ev.rssi = ev.ecio = ev.sinr = ev.tx = ev.tx_pilot = ev.tx_open = ev.tx_closed = ev.per = (struct mean){ 0 };
    ev.rssi_rx[0] = ev.rssi_rx[1] = (struct mean){ 0 };
}

static size_t cdma_put_pilots(char *out, size_t cap, size_t o, const struct cdma_pilot *pool, long now, int *sep) {
    int any = 0;
    for (int i = 0; i < CDMA_PILOTS; i++) {
        const struct cdma_pilot *pl = &pool[i];
        if (!pl->used || !fresh(pl->seen_ms, now, CDMA_HOLD_MS)) continue;
        if (!any++) {
            int k = snprintf(out + o, o < cap ? cap - o : 0, "%s\"pilots\":[", (*sep)++ ? "," : "");
            if (k > 0) o += (size_t)k;
        } else {
            int k = snprintf(out + o, o < cap ? cap - o : 0, ",");
            if (k > 0) o += (size_t)k;
        }
        int k;
        if (pl->has_ecio)
            k = snprintf(out + o, o < cap ? cap - o : 0, "[%d,%.2f,%d,%d,%d]", pl->pn, pl->ecio, pl->set, pl->band, pl->channel);
        else
            k = snprintf(out + o, o < cap ? cap - o : 0, "[%d,null,%d,%d,%d]", pl->pn, pl->set, pl->band, pl->channel);
        if (k > 0) o += (size_t)k;
    }
    if (any) {
        int k = snprintf(out + o, o < cap ? cap - o : 0, "]");
        if (k > 0) o += (size_t)k;
    }
    return o;
}

/* Writes ,"cdma":{...} when CDMA2000 1xRTT logs arrived within CDMA_HOLD_MS. */
static size_t cdma_put(char *out, size_t cap, long now) {
    if (!cd.at_ms || now - cd.at_ms > CDMA_HOLD_MS) {
        cdma_window_reset();
        return 0;
    }
    size_t o = 0;
    int sep = 0;
#define CPUT(...) do { int k_ = snprintf(out + o, o < cap ? cap - o : 0, __VA_ARGS__); if (k_ > 0) o += (size_t)k_; } while (0)
#define CSEP() do { if (sep++) CPUT(","); } while (0)
    CPUT(",\"cdma\":{");
    if (cd.band >= 0 && fresh(cd.cell_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"band\":%d", cd.band); }
    if (cd.channel >= 0 && fresh(cd.cell_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"ch\":%d", cd.channel); }
    if (cd.pn >= 0 && fresh(cd.cell_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"pn\":%d", cd.pn); }
    if (cd.state >= 0 && cd.state < 10 && fresh(cd.cell_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"state\":\"%s\"", CDMA_SRCH_STATES[cd.state]); }
    if (cd.rc > 0 && fresh(cd.cell_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"rc\":%d", cd.rc); }
    if (cd.rssi.n || fresh(cd.h_rssi_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"rssi\":%.2f", cd.rssi.n ? cd.rssi.sum / cd.rssi.n : cd.h_rssi); }
    if (cd.rssi_rx[0].n || fresh(cd.h_rssi_rx_ms[0], now, CDMA_HOLD_MS) || cd.rssi_rx[1].n || fresh(cd.h_rssi_rx_ms[1], now, CDMA_HOLD_MS)) {
        CSEP(); CPUT("\"rssi_rx\":[");
        for (int rx = 0; rx < 2; rx++) {
            if (rx) CPUT(",");
            if (cd.rssi_rx[rx].n) CPUT("%.2f", cd.rssi_rx[rx].sum / cd.rssi_rx[rx].n);
            else if (fresh(cd.h_rssi_rx_ms[rx], now, CDMA_HOLD_MS)) CPUT("%.2f", cd.h_rssi_rx[rx]);
            else CPUT("null");
        }
        CPUT("]");
    }
    if (cd.ecio.n || fresh(cd.h_ecio_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"ecio\":%.2f", cd.ecio.n ? cd.ecio.sum / cd.ecio.n : cd.h_ecio); }
    if (cd.tx.n || fresh(cd.h_tx_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"tx\":%.2f", cd.tx.n ? cd.tx.sum / cd.tx.n : cd.h_tx); }
    if (cd.win_rx_frames > 0) { CSEP(); CPUT("\"fer\":%.2f", 100.0 * (double)cd.win_err_frames / (double)cd.win_rx_frames); }
    else if (fresh(cd.h_fer_ms, now, CDMA_HOLD_MS)) { CSEP(); CPUT("\"fer\":%.2f", cd.h_fer); }
    o = cdma_put_pilots(out, cap, o, cd.pilots, now, &sep);
    CPUT("}");
#undef CSEP
#undef CPUT
    cdma_window_reset();
    return sep ? o : 0;
}

/* Writes ,"evdo":{...} when 1xEV-DO logs arrived within CDMA_HOLD_MS. */
static size_t evdo_put(char *out, size_t cap, long now) {
    if (!ev.at_ms || now - ev.at_ms > CDMA_HOLD_MS) {
        evdo_window_reset();
        return 0;
    }
    size_t o = 0;
    int sep = 0;
#define EPUT(...) do { int k_ = snprintf(out + o, o < cap ? cap - o : 0, __VA_ARGS__); if (k_ > 0) o += (size_t)k_; } while (0)
#define ESEP() do { if (sep++) EPUT(","); } while (0)
    EPUT(",\"evdo\":{");
    if (ev.band >= 0 && fresh(ev.cell_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"band\":%d", ev.band); }
    if (ev.channel >= 0 && fresh(ev.cell_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"ch\":%d", ev.channel); }
    if (ev.pn >= 0 && fresh(ev.cell_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"pn\":%d", ev.pn); }
    if (ev.color_code >= 0 && fresh(ev.cell_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"color\":%d", ev.color_code); }
    if (ev.at_state >= 0 && ev.at_state < 6 && fresh(ev.cell_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"state\":\"%s\"", EVDO_AT_STATES[ev.at_state]); }
    if (ev.sess_state >= 0 && ev.sess_state < 5 && fresh(ev.cell_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"session\":\"%s\"", EVDO_SESSION_STATES[ev.sess_state]); }
    if (ev.hybrid >= 0 && fresh(ev.cell_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"hybrid\":%s", ev.hybrid ? "true" : "false"); }
    if (ev.rssi.n || fresh(ev.h_rssi_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"rssi\":%.2f", ev.rssi.n ? ev.rssi.sum / ev.rssi.n : ev.h_rssi); }
    if (ev.rssi_rx[0].n || fresh(ev.h_rssi_rx_ms[0], now, CDMA_HOLD_MS) || ev.rssi_rx[1].n || fresh(ev.h_rssi_rx_ms[1], now, CDMA_HOLD_MS)) {
        ESEP(); EPUT("\"rssi_rx\":[");
        for (int rx = 0; rx < 2; rx++) {
            if (rx) EPUT(",");
            if (ev.rssi_rx[rx].n) EPUT("%.2f", ev.rssi_rx[rx].sum / ev.rssi_rx[rx].n);
            else if (fresh(ev.h_rssi_rx_ms[rx], now, CDMA_HOLD_MS)) EPUT("%.2f", ev.h_rssi_rx[rx]);
            else EPUT("null");
        }
        EPUT("]");
    }
    if (ev.ecio.n || fresh(ev.h_ecio_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"ecio\":%.2f", ev.ecio.n ? ev.ecio.sum / ev.ecio.n : ev.h_ecio); }
    if (ev.sinr.n || fresh(ev.h_sinr_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"sinr\":%.2f", ev.sinr.n ? ev.sinr.sum / ev.sinr.n : ev.h_sinr); }
    if (ev.tx.n || fresh(ev.h_tx_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"tx\":%.2f", ev.tx.n ? ev.tx.sum / ev.tx.n : ev.h_tx); }
    if (ev.tx_pilot.n || fresh(ev.h_tx_pilot_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"tx_pilot\":%.2f", ev.tx_pilot.n ? ev.tx_pilot.sum / ev.tx_pilot.n : ev.h_tx_pilot); }
    if (ev.tx_open.n || fresh(ev.h_tx_open_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"tx_open\":%.2f", ev.tx_open.n ? ev.tx_open.sum / ev.tx_open.n : ev.h_tx_open); }
    if (ev.tx_closed.n || fresh(ev.h_tx_closed_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"tx_closed\":%.2f", ev.tx_closed.n ? ev.tx_closed.sum / ev.tx_closed.n : ev.h_tx_closed); }
    if (ev.drc >= 0 && fresh(ev.drc_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"drc\":%d,\"dl_kbps\":%.1f", ev.drc, ev.dl_kbps); }
    if (ev.per.n || fresh(ev.h_per_ms, now, CDMA_HOLD_MS)) { ESEP(); EPUT("\"per\":%.2f", ev.per.n ? ev.per.sum / ev.per.n : ev.h_per); }
    o = cdma_put_pilots(out, cap, o, ev.pilots, now, &sep);
    EPUT("}");
#undef ESEP
#undef EPUT
    evdo_window_reset();
    return sep ? o : 0;
}

#undef cd
#undef ev
#endif
