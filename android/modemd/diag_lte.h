/* LTE log decoders. Each reader gets a log's payload (after its 12-byte header) for the SIM selected in diag_model.h,
 * with `lock` held; an unknown version or length changes nothing. Part of efira-diagd.c. */
#ifndef DIAG_LTE_H
#define DIAG_LTE_H

/* ── B173: downlink transport blocks ───────────────────────────────────────────────────────────────────────── */

/* Index of a bits-per-symbol value among QPSK … 1024QAM; -1 for anything else. */
static int dl_mod_index(unsigned bits_per_symbol) {
    return bits_per_symbol >= 2 && bits_per_symbol <= 10 && !(bits_per_symbol & 1) ? (int)bits_per_symbol / 2 - 1 : -1;
}

/* Adds a block addressed to the phone to its carrier's window. `mod` is its modulation's index among QPSK … 1024QAM,
 * -1 when the log names none. A retransmission mostly carries an MCS index that only names the modulation (29 to 31,
 * and 28 with QPSK on the 256QAM table): such a block counts for throughput, not for the MCS mean. */
static void lte_dl_block(struct lte_win *w, int codeword, int passed, int bytes, int rbs, int mcs, int mod) {
    w->blocks++;
    if (passed) w->bytes_passed += bytes;
    w->cw[codeword].bytes += bytes;
    mean_add(&w->rbs, rbs);
    mean_add(&w->mcs_all, mcs);
    if (mcs < 28 || (mcs == 28 && mod != 0)) mean_add(&w->cw[codeword].mcs, mcs);
    if (mod >= 0) w->cw[codeword].mod[mod]++;
}

/* Counts a block of any RNTI kind for its carrier's BLER. */
static void lte_dl_decoded(struct lte_win *w, int passed) {
    w->decoded++;
    if (!passed) w->failed++;
}

/* Versions 3 and 4: first carrier only, record length depending on the block count. A record is a six-byte header plus
 * six bytes per block; version 4 adds two bytes, and twelve per block short of two. Blocks name no modulation, and
 * version 3 has the resource blocks once per record. */
static void b173_early(const uint8_t *p, int n) {
    struct lte_win *w = &S->lte[0].win;
    struct rest log = { p + 4, n - 4 };
    for (int left = p[1]; left > 0 && log.n >= 6; left--) {
        int blocks = log.p[4], size = 6 + 6 * blocks, own = 0;
        if (blocks > 4) return;
        if (p[0] == 4) size += 2 + (blocks < 2 ? 12 * (2 - blocks) : 0);
        const uint8_t *rec = take(&log, size);
        if (!rec) return;
        for (const uint8_t *tb = rec + 6; tb < rec + 6 + 6 * (blocks < 2 ? blocks : 2); tb += 6) {
            lte_dl_decoded(w, tb[0] >> 7);
            if ((tb[1] & 15) > 1) continue;
            lte_dl_block(w, tb[1] >> 4 & 1, tb[0] >> 7, le16(tb + 2) & 0x3FFF, p[0] == 3 ? rec[2] : tb[5], tb[4], -1);
            own = 1;
        }
        if (own) mean_add(&w->layers, rec[3]);
    }
}

/* A block's modulation by its MCS without 256QAM (36.213 table 7.1.7.1-1), as dl_mod_index(); 29-31 are repeats. */
static int dl_mod_of_mcs(unsigned mcs) {
    return mcs <= 9 || mcs == 29 ? 0 : mcs <= 16 || mcs == 30 ? 1 : mcs <= 31 ? 2 : -1;
}

/* Table versions: fixed-size records with room for two blocks. Only blocks for the phone's own identity (RNTI kinds
 * 0 and 1) count beyond the BLER. The codeword is the bit after the RNTI kind: a lone block at rank 2 keeps its own,
 * whatever its slot in the record. Versions without a modulation column (5 and 16..20, Cat-M1/pre-256QAM) derive modulation from
 * the MCS table. Versions 17..20 carry Cat-M1 CE mode, repetition count and narrowband index when repetition_total > 0. */
static void b173_records(const int32_t *L, const uint8_t *p, int n) {
    int records = whole(n - L[B173_FIRST], (int)f_get(p, L[B173_RECORDS]), L[B173_SIZE]);
    for (const uint8_t *rec = p + L[B173_FIRST]; records-- > 0; rec += L[B173_SIZE]) {
        unsigned carrier = f_get(rec, L[B173_CARRIER]), blocks = f_get(rec, L[B173_BLOCKS]);
        if (carrier >= SLOTS) continue;
        struct lte_win *w = &S->lte[carrier].win;
        int own = 0;
        for (unsigned t = 0; t < 2 && t < blocks; t++) {
            const uint8_t *tb = rec + L[B173_TB_FIRST] + t * L[B173_TB_SIZE];
            lte_dl_decoded(w, (int)f_get(tb, L[B173_PASS]));
            if (f_get(tb, L[B173_RNTI]) > 1) continue;
            unsigned mcs = f_get(tb, L[B173_MCS]);
            lte_dl_block(w, (int)bits(tb, f_end(L[B173_RNTI]), 1), (int)f_get(tb, L[B173_PASS]), (int)f_get(tb, L[B173_BYTES]),
                         (int)f_get(tb, L[B173_RBS]), (int)mcs,
                         !f_has(L[B173_MOD]) ? dl_mod_of_mcs(mcs) : dl_mod_index(f_get(tb, L[B173_MOD])));
            if (f_has(L[B173_REP_TOTAL])) {
                unsigned rep_total = f_get(tb, L[B173_REP_TOTAL]);
                if (rep_total > 0) {
                    mean_add(&w->dl_rep, (double)rep_total);
                    w->ce_mode[f_get(tb, L[B173_CE_MODE]) & 1]++;
                    w->nb_idx = (int)f_get(tb, L[B173_NB_IDX]);
                    w->has_nb_idx = 1;
                }
            }
            own = 1;
        }
        if (own) mean_add(&w->layers, f_get(rec, L[B173_LAYERS]));
    }
}

/* LTE PDSCH Stat Indication. */
static void b173(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B173, p[0]);
    if (L) b173_records(L, p, n);
    else if (n >= 4 && (p[0] == 3 || p[0] == 4)) b173_early(p, n);
}

/* ── B139, B16E, B16D: the uplink ──────────────────────────────────────────────────────────────────────────── */

/* Record count of a log that is exactly a header plus fixed-size records; -1 for any other length (the log is then
 * skipped). */
static int exact_records(const uint8_t *p, int n, int32_t count, int first, int size) {
    int records = (int)f_get(p, count);
    return first + records * size == n ? records : -1;
}

/* LTE LL1 PUSCH Tx Report: every block sent counts, retransmissions too, since they are traffic on the air. The carrier
 * is the one the other logs name (dl_carrier) where the version has it: its own index counts uplink carriers only. */
static void b139(const uint8_t *p, int n) {
    const int32_t *L = n < 1 ? NULL : LAYOUT(B139, p[0]);
    if (!L || !f_within(L[B139_RECORDS], n)) return;
    int records = exact_records(p, n, L[B139_RECORDS], L[B139_FIRST], L[B139_SIZE]);
    for (const uint8_t *rec = p + L[B139_FIRST]; records-- > 0; rec += L[B139_SIZE]) {
        unsigned carrier = f_get(rec, L[f_has(L[B139_DL_CARRIER]) ? B139_DL_CARRIER : B139_CARRIER]);
        unsigned mod = f_has(L[B139_MOD]) ? f_get(rec, L[B139_MOD]) : UL_MODS;
        if (carrier >= SLOTS || f_get(rec, L[B139_DROPPED])) continue;
        struct lte_win *w = &S->lte[carrier].win;
        w->ul_blocks++;
        w->ul_bytes += f_get(rec, L[B139_BYTES]);
        if (modem_up.on) {
            modem_up.since += f_get(rec, L[B139_BYTES]);
            modem_up.sender = (struct stamped){ now_ms(), sim };
        }
        /* Versions with the carrier in two bits at 16 have the hopping flag in the same word, at 21. */
        if (L[B139_CARRIER] == FLD(16, 2)) S->lte[carrier].hop = (struct stamped){ now_ms(), (int)bits(rec, 21, 2) };
        if (!f_has(L[B139_RBS])) continue;
        mean_add(&w->ul_rbs, f_get(rec, L[B139_RBS]));
        if (mod < UL_MODS) w->ul_mod[mod]++;
    }
}

/* LTE PUSCH Power Control: each record's transmit power, in whole dBm. */
static void b16e(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B16E, p[0]);
    if (!L) return;
    int records = exact_records(p, n, L[B16E_RECORDS], L[B16E_FIRST], L[B16E_SIZE]);
    for (const uint8_t *rec = p + L[B16E_FIRST]; records-- > 0; rec += L[B16E_SIZE]) {
        unsigned carrier = f_get(rec, L[B16E_CARRIER]);
        if (carrier < SLOTS) mean_add(&S->lte[carrier].win.pusch_power, f_sget(rec, L[B16E_POWER]));
    }
}

/* The next B16D record, and how many bytes longer than usual it is (a flag within its first eight bytes marks a longer
 * record). NULL when it is truncated. */
static const uint8_t *b16d_next(const int32_t *L, struct rest *log, int *longer) {
    if (log->n < 8) return take(log, 8);
    *longer = f_get(log->p, L[B16D_CA]) ? L[B16D_CA_SIZE] : 0;
    return take(log, L[B16D_SIZE] + *longer);
}

/* Adds a B16D record to its carrier's window: a PUSCH (its MCS, and whether it is a retransmission; their share is the
 * UL BLER) or a PUCCH (its power). In a longer record, fields after the flag are shifted by the extra length. */
static void b16d_record(const int32_t *L, const uint8_t *rec, int longer) {
    int pusch = (int)f_get(rec, L[B16D_PUSCH]);
    unsigned carrier = f_get(rec, L[pusch ? B16D_CARRIER : B16D_PUCCH_CARRIER]);
    if (carrier >= SLOTS) return;
    struct lte_carrier *c = &S->lte[carrier];
    if (!pusch) {
        mean_add(&c->win.pucch_power, f_sget(rec, f_moved(L[B16D_PUCCH_POWER], 8 * longer)));
        return;
    }
    if (f_has(L[B16D_ANTENNAS])) c->ul_antennas = (struct stamped){ now_ms(), (int)f_get(rec, f_moved(L[B16D_ANTENNAS], 8 * longer)) };
    c->win.pusch++;
    if (f_get(rec, f_moved(L[B16D_RETX], 8 * longer))) c->win.pusch_repeats++;
    if (f_has(L[B16D_MCS])) {
        unsigned mcs = f_get(rec, f_moved(L[B16D_MCS], 8 * longer));
        if (mcs <= 28) mean_add(&c->win.ul_mcs, mcs);       /* 29-31 only name a retransmission's redundancy version */
    }
}

/* LTE GM TX Report. Read in two passes: a log that does not end exactly with its last record is ignored entirely, so
 * the first pass only checks that. */
static void b16d(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B16D, p[0]);
    if (!L) return;
    struct rest log = { p, n };
    int count = (int)f_get(p, L[B16D_RECORDS]), longer = 0;
    take(&log, L[B16D_FIRST]);
    const struct rest records = log;
    for (int left = count; left > 0; left--) b16d_next(L, &log, &longer);
    if (log.n != 0) return;
    for (log = records; count > 0; count--) {
        const uint8_t *rec = b16d_next(L, &log, &longer);
        b16d_record(L, rec, longer);
    }
}

/* ── B126: how the downlink is sent ────────────────────────────────────────────────────────────────────────── */

static void scell_b126(int carrier, int pci, int sfn_sf);

/* LTE PDSCH Demapper Configuration: one carrier per log; rank and transmission scheme of each record for the phone,
 * antennas of the last. A transmit antenna code of 3 is unknown and keeps the previous count. Single-record versions
 * with a carrier index (24–28, 101–143) also carry the cell's PCI at bit 8, which pairs SCell carriers with B179's RRC
 * indices when older CSF logs have no SCell index. */
static void b126(const uint8_t *p, int n) {
    const int32_t *L = n < 8 ? NULL : LAYOUT(B126, p[0]);
    if (!L || !f_within(L[B126_CARRIER], n)) return;
    unsigned carrier = f_get(p, L[B126_CARRIER]);
    if (carrier >= SLOTS) return;
    struct lte_win *w = &S->lte[carrier].win;
    int records = whole(n - L[B126_FIRST], f_has(L[B126_RECORDS]) ? (int)f_get(p, L[B126_RECORDS]) : 1, L[B126_SIZE]);
    int own = 0;
    for (const uint8_t *rec = p + L[B126_FIRST]; records-- > 0; rec += L[B126_SIZE]) {
        if (f_get(rec, L[B126_RNTI]) > 1) continue;
        unsigned tx = f_get(rec, L[B126_TX]) & 3;
        w->demaps++;
        w->rank[f_get(rec, L[B126_RANK]) & 3]++;
        w->scheme[f_get(rec, L[B126_SCHEME]) & 15]++;
        if (tx < 3) w->tx = 1 << tx;
        w->rx = (int)(f_get(rec, L[B126_RX]) & 3) + 1;
        own = 1;
    }
    if (own && carrier > 0 && !f_has(L[B126_RECORDS])) scell_b126((int)carrier, (int)bits(p, 8, 9), (int)bits(p, 17, 14));
}

/* ── B14D, B14E, B115: channel state reports and the cyclic prefix ───────────────────────────────────────────
 * Seen on a Snapdragon 435 (B14D version 24, B14E 23), on an X52 (162 and 163, B115 version 122) and later modems
 * (B115 version 128 from an X105, below). */

/* A codeword's CQI into its window: 1 to 15 into the mean, 0 counted apart; -1 (none) changes nothing. */
static void csf_cqi(struct lte_win *w, int codeword, int cqi) {
    if (cqi > 0) mean_add(&w->cqi[codeword], cqi);
    else if (cqi == 0) w->cqi_out[codeword]++;
}

/* Adds a carrier's report to its window and keeps it as the carrier's last report. */
static void csf_report(int carrier, struct csf r) {
    if (carrier < 0 || carrier >= SLOTS) return;
    struct lte_carrier *c = &S->lte[carrier];
    if (!c->csf_at) c->csf = (struct csf){ { -1, -1 }, -1, -1 };
    c->csf_at = now_ms();
    if (r.cqi[0] >= 0) {
        csf_cqi(&c->win, 0, r.cqi[0]);
        c->csf.cqi[0] = r.cqi[0];
        c->csf.cqi[1] = r.cqi[1];
    }
    csf_cqi(&c->win, 1, r.cqi[1]);
    if (r.pmi >= 0) {
        c->win.has_pmi = 1;
        c->win.pmi = c->csf.pmi = r.pmi;
    }
    if (r.ri >= 0) {
        c->win.has_ri = 1;
        c->win.ri = c->csf.ri = r.ri;
    }
}

static void scell_csf(int carrier, int index);

/* Both CSF logs give a report's carrier at bit 22, and in version 142 and 161 to `newest` the SCell's RRC index too,
 * at bit 26: the two numbers form a pairing (see scell_of()). */
static void csf_numbers(const uint8_t *p, int n, int newest) {
    if (n >= 4 && (p[0] == 142 || (p[0] >= 161 && p[0] <= newest))) scell_csf((int)bits(p, 22, 4), (int)bits(p, 26, 5));
}

/* LTE LL1 PUCCH CSF: periodic reports. Type 3 carries the rank, types 2 and 4 the wideband CQI (2 with the precoding
 * matrix); subband reports (type 1) are not counted. A second-codeword CQI of 0 means there is none. The oldest
 * versions count the types from 0. */
static void b14d(const uint8_t *p, int n) {
    csf_numbers(p, n, 165);
    const int32_t *L = n < 1 ? NULL : LAYOUT(B14D, p[0]);
    if (!L || n < L[B14D_LENGTH]) return;
    int carrier = (int)f_get(p, L[B14D_CARRIER]), type = (int)f_get(p, L[B14D_TYPE]) + L[B14D_TYPE_PLUS];
    int second = (int)f_get(p, L[B14D_CQI + 1]);
    if (type == 3) csf_report(carrier, (struct csf){ { -1, -1 }, -1, (int)f_get(p, L[B14D_RANK]) + 1 });
    if (type == 2 || type == 4)
        csf_report(carrier, (struct csf){ { (int)f_get(p, L[B14D_CQI]), second ? second : -1 }, type == 2 ? (int)f_get(p, L[B14D_PMI]) : -1, -1 });
}

/* LTE LL1 PUSCH CSF: reports the cell requests with a grant. Each carries the rank; a second codeword's CQI only in
 * modes 1-2, 2-2 and 3-1 (codes 0, 2 and 4; modes 2-0 and 3-0 report CW0 only, TS 36.213 7.2.1); a single wideband
 * precoding matrix only in modes 2-2 and 3-1 (codes 2 and 4). */
static void b14e(const uint8_t *p, int n) {
    csf_numbers(p, n, 164);
    const int32_t *L = n < 1 ? NULL : LAYOUT(B14E, p[0]);
    if (!L || n < L[B14E_LENGTH]) return;
    int mode = (int)f_get(p, L[B14E_MODE]), rank = (int)f_get(p, L[B14E_RANK]) + 1;
    int two_cw = mode == 0 || mode == 2 || mode == 4;
    struct csf r = {
        { (int)f_get(p, L[B14E_CQI]), rank >= 2 && two_cw ? (int)f_get(p, L[B14E_CQI + 1]) : -1 },
        mode == 2 || mode == 4 ? (int)f_get(p, L[B14E_PMI]) : -1, rank,
    };
    csf_report((int)f_get(p, L[B14E_CARRIER]), r);
}

/* A cell an SSS search found on [channel]: its 9-bit identity at bit 16 of the entry, the cyclic prefix it was found
 * with in the next bit. */
static void b115_found(uint32_t channel, const uint8_t *found) {
    struct cell cell = { channel, (int)bits(found, 16, 9) };
    struct cp_cell *c = PLACE_FOR(S->cp, cell);
    if (!c->seen.at || !same_cell(c->seen.cell, cell)) *c = (struct cp_cell){ .seen = { .cell = cell } };
    c->seen.at = now_ms();
    if (bits(found, 25, 1)) c->extended++;
    else c->normal++;
}

/* LTE LL1 SSS results: cells a search found on a channel, each with its cyclic prefix. Version 122: channel as u32 at
 * 4, sixteen-byte entries from 8 to the end. Version 128 (seen on an X105): entry count in the
 * top four bits of byte 1, channel in 18 bits from bit 46, twenty-byte entries from 28, four bytes after the last. */
static void b115(const uint8_t *p, int n) {
    if (n >= 24 && p[0] == 122) {
        const uint32_t channel = le32(p + 4);
        for (const uint8_t *found = p + 8; found + 16 <= p + n; found += 16) b115_found(channel, found);
    } else if (n >= 28 && p[0] == 128) {
        const uint32_t channel = (uint32_t)bits(p, 46, 18);
        for (int k = 0, count = p[1] >> 4; k < count && 28 + 20 * (k + 1) <= n; k++) b115_found(channel, p + 28 + 20 * k);
    }
}

/* LTE ML1 GM Common Configuration ("LTE Grant Manager Common Configuration"): the uplink the cell configured, logged
 * at each connection setup. Version (u8), three bytes, then bit fields of fixed places: every part follows its
 * presence bit whether present or not. The uplink frequency (its bit, then the EARFCN's own bit and 16 bits, the width
 * in RBs, 7, the additional spectrum emission's bit and 5), PUCCH, power control, SRS (its bit, the on bit, 9), the
 * cyclic prefix (its bit, then 1: extended), PUSCH (its bit, 64QAM). PUCCH and power control are 22 and 34 bits in
 * version 1, 23 and 38 in 2, 23 and 49 in 40. So read, every log of version 2 (MSM8996 to SDM845) and 40 (X52,
 * SM8250) ends in zeros right after the PUSCH part. */
static void b164(const uint8_t *p, int n) {
    int pucch, power;
    switch (n < 1 ? -1 : p[0]) {
    case 1: pucch = 22; power = 34; break;
    case 2: pucch = 23; power = 38; break;
    case 40: pucch = 23; power = 49; break;
    default: return;
    }
    const int at = 32 + 31 + 1 + pucch + 1 + power + 11;
    if (at + 2 > n * 8 || !bits(p, at, 1)) return;
    S->ul_cp = (struct ul_cp){ .known = 1, .extended = (int)bits(p, at + 1, 1) };
}

/* ── B184: the carrier list ────────────────────────────────────────────────────────────────────────────────── */

/* A carrier as B184 writes it (channel, identity, band, bandwidth), located by the four given table columns: the
 * PCell's or an SCell's. */
static struct ca_cell b184_carrier(const int32_t *columns, const uint8_t *block, int state) {
    return (struct ca_cell){
        .known = 1,
        .cell = { f_get(block, columns[0]), (int)f_get(block, columns[1]) },
        .band = (int)f_get(block, columns[2]),
        .bw_raw = f_has(columns[3]) ? (int)f_get(block, columns[3]) : -1,
        .state = state,
    };
}
_Static_assert(B184_P_PCI == B184_P_EARFCN + 1 && B184_P_BAND == B184_P_EARFCN + 2 && B184_P_BW == B184_P_EARFCN + 3 &&
               B184_S_PCI == B184_S_EARFCN + 1 && B184_S_BAND == B184_S_EARFCN + 2 && B184_S_BW == B184_S_EARFCN + 3,
               "b184_carrier() reads a carrier's four columns in this order");

/* LTE CA Metrics: the PCell and SCells with their states; each log replaces the SIM's whole list. An SCell goes under
 * its own carrier number where the version has one (while two SCells swap, a lone one can be listed first as carrier
 * 2), else under its list position. */
static void b184(const uint8_t *p, int n) {
    const int32_t *L = n < 2 ? NULL : LAYOUT(B184, p[0]);
    if (!L || L[B184_FIRST] > n || !f_within(L[B184_SCELLS], n)) return;
    int scells = (int)f_get(p, L[B184_SCELLS]), size = L[B184_SIZE];
    /* An SCell entry with counters after its cell (v50, v51) is 88 bytes on an SDX55, which pads before the 64-bit
     * counters, and 84 on an X85, which doesn't. The fields read are in the first 12 bytes of either, so the entry
     * size comes from the log's length where the table's does not fit it. */
    if (size > 12 && scells > 0 && L[B184_FIRST] + scells * size != n && (n - L[B184_FIRST]) % scells == 0
        && (n - L[B184_FIRST]) / scells >= 12)
        size = (n - L[B184_FIRST]) / scells;
    if (scells > 32 || L[B184_FIRST] + scells * size > n) return;
    for (int column = B184_P_EARFCN; column <= B184_P_BW; column++)
        if (!f_within(L[column], n - L[B184_PCELL])) return;
    for (struct lte_carrier *c = S->lte; c < S->lte + SLOTS; c++) c->listed = (struct ca_cell){ 0 };
    S->lte[0].listed = b184_carrier(&L[B184_P_EARFCN], p + L[B184_PCELL], 2);
    for (int i = 0; i < scells && i + 1 < SLOTS; i++) {
        const uint8_t *scell = p + L[B184_FIRST] + i * size;
        unsigned slot = f_get(scell, L[B184_S_SLOT]);
        if (slot < 1 || slot >= SLOTS) slot = (unsigned)i + 1;
        S->lte[slot].listed = b184_carrier(&L[B184_S_EARFCN], scell, (int)f_get(scell, L[B184_S_STATE]) + L[B184_STATE_PLUS]);
    }
    S->ca_seen = 1;
}

/* ── B18F, B197: a cell's width ────────────────────────────────────────────────────────────────────────────── */

/* Keeps [cell]'s downlink width in resource blocks; a count that is no LTE width (101: not decoded) is not kept. */
static void lte_width_learn(struct cell cell, int blocks) {
    if (cell.pci < 0 || (blocks != 6 && blocks != 15 && blocks != 25 && blocks != 50 && blocks != 75 && blocks != 100)) return;
    for (struct lte_width *w = S->lte_widths; w < S->lte_widths + LTE_WIDTHS_MAX; w++)
        if (w->blocks && same_cell(w->cell, cell)) {
            w->blocks = blocks;
            return;
        }
    S->lte_widths[S->lte_widths_next] = (struct lte_width){ cell, blocks };
    S->lte_widths_next = (S->lte_widths_next + 1) % LTE_WIDTHS_MAX;
}

/* [cell]'s downlink width in resource blocks as last named; 0: unknown. */
static int lte_width_of(struct cell cell) {
    for (const struct lte_width *w = S->lte_widths; w < S->lte_widths + LTE_WIDTHS_MAX; w++)
        if (w->blocks && same_cell(w->cell, cell)) return w->blocks;
    return 0;
}

/* LTE ML1 AdvRx IC Cell List: one carrier with its channel, serving cell and downlink width in resource blocks. Read
 * for that width only, which stands in for B184's where a raw log has no B184 (recorded without it). Its widths
 * equal B184's. It comes in bursts, so the width is kept per cell. */
static void b18f(const uint8_t *p, int n) {
    const int32_t *L = n < 1 ? NULL : LAYOUT(B18F, p[0]);
    if (!L || n < L[B18F_LENGTH]) return;
    lte_width_learn((struct cell){ f_get(p, L[B18F_EARFCN]), (int)f_get(p, L[B18F_PCI]) }, (int)f_get(p, L[B18F_BLOCKS]));
}

/* LTE ML1 Serving Cell Information, logged when the modem decodes a serving cell's MIB: its channel, identity and the
 * MIB's downlink width. Without a decoded MIB the width is 0, 101 or the last one, and is not taken. */
static void b197(const uint8_t *p, int n) {
    const int32_t *L = n < 1 ? NULL : LAYOUT(B197, p[0]);
    if (!L || n < L[B197_LENGTH] || !f_get(p, L[B197_MIB])) return;
    lte_width_learn((struct cell){ f_get(p, L[B197_EARFCN]), (int)f_get(p, L[B197_PCI]) }, (int)f_get(p, L[B197_BLOCKS]));
}

/* Whether B184's list belongs to the PCell measured now. */
static int ca_list_current(void) {
    const struct lte_carrier *pcell = &S->lte[0];
    return pcell->listed.known && pcell->seen.at && same_cell(pcell->listed.cell, pcell->seen.cell);
}

/* ── Which carrier an SCell's measurements belong to ───────────────────────────────────────────────────────────
 * Logs number an SCell in two ways. The modem's own carrier order, first SCell = 1: the data logs (B173, B139, B16D,
 * B126), B184's SCell id and the CSF reports' "Carrier Index". The network's RRC index for the SCell (sCellIndex-r10,
 * 1-7): B179's "Serving Cell Index" and B193's. They differ when the network does not number its SCells from 1 (seen
 * on Vodafone UA with an X55: after a PCell/SCell swap within one eNB the SCell came back as index 2, while the modem
 * carried its data as carrier 1). So a measurement goes to the carrier its cell is known to be:
 *   - the CSF reports carry both numbers (B14D and B14E: "Carrier Index" at bit 22, "Scell Index" at bit 26 in
 *     versions 142 and 161-165 / 161-164), and B179 names the cell under its RRC index about every 200 ms: together
 *     they give the cell's carrier;
 *   - single-record B126 with a carrier index (versions 24–28, 101–143) carries both the cell's PCI (bit 8) and the
 *     modem's carrier index, pairing them against B179's RRC cells when CSF reports are older and B184 is absent;
 *   - B179 version 56 has both numbers itself ("FW Serving Cell Index" beside the RRC one);
 *   - else a current B184 that lists the cell.
 * Without any of these it stays under the log's own number.
 * State: per RRC index, the cell B179 last named there and the carrier a CSF report gave it (S->rrc); per carrier,
 * the cell it was found to be and that cell's index (its `paired`). */

/* Carrier [carrier] is this cell, under RRC index [index]: any other carrier that had the cell or the index is now
 * stale. */
static void scell_pair(int index, int carrier, struct cell cell) {
    if (index < 1 || index >= SLOTS || carrier < 1 || carrier >= SLOTS) return;
    for (int other = 1; other < SLOTS; other++) {
        struct lte_carrier *c = &S->lte[other];
        if (other != carrier && c->paired.at && (c->paired_index == index || same_cell(c->paired.cell, cell))) c->paired.at = 0;
    }
    S->lte[carrier].paired = (struct seen){ cell, now_ms() };
    S->lte[carrier].paired_index = index;
}

/* A CSF report's two numbers. */
static void scell_csf(int carrier, int index) {
    if (carrier < 1 || carrier >= SLOTS || index < 1 || index >= SLOTS) return;
    struct rrc_index *rrc = &S->rrc[index];
    long now = now_ms();
    rrc->carrier = (struct stamped){ now, carrier };
    if (fresh(rrc->cell.at, now, LIVE_MS)) scell_pair(index, carrier, rrc->cell.cell);
}

/* Single-record B126's carrier and PCI, matched to B179's fresh RRC SCell with that PCI. On MSM8998 two carriers
 * active in the same subframe can race over the log buffer and mix one carrier's PCI with the other's tail, so a
 * pairing requires the same (carrier, PCI) on two distinct subframes and an unambiguous SCell in B179. */
static void scell_b126(int carrier, int pci, int sfn_sf) {
    if (carrier < 1 || carrier >= SLOTS || pci > 503) return;
    struct lte_carrier *c = &S->lte[carrier];
    int confirmed = c->demap_seen && c->demap_pci == pci && c->demap_seen != sfn_sf + 1;
    c->demap_pci = pci;
    c->demap_seen = sfn_sf + 1;
    if (!confirmed) return;
    long now = now_ms();
    int match = 0;
    for (int idx = 1; idx < SLOTS; idx++) {
        const struct seen *cell = &S->rrc[idx].cell;
        if (!fresh(cell->at, now, LIVE_MS) || cell->cell.pci != pci) continue;
        if (match) {
            if (!same_cell(S->rrc[match].cell.cell, cell->cell)) return;
            if (cell->at <= S->rrc[match].cell.at) continue;
        }
        match = idx;
    }
    if (match) scell_pair(match, carrier, S->rrc[match].cell.cell);
}

/* B179's cell under an RRC index. The same cell under the same index keeps its pairing; under another index it was
 * reconfigured and waits for a CSF report. */
static void scell_rrc(int index, struct cell cell) {
    if (index < 1 || index >= SLOTS) return;
    struct rrc_index *rrc = &S->rrc[index];
    long now = now_ms();
    rrc->cell = (struct seen){ cell, now };
    for (struct lte_carrier *c = S->lte + 1; c < S->lte + SLOTS; c++)
        if (c->paired.at && same_cell(c->paired.cell, cell)) c->paired.at = c->paired_index == index ? now : 0;
    if (fresh(rrc->carrier.at, now, LIVE_MS)) scell_pair(index, rrc->carrier.value, cell);
}

/* Whether a carrier is known to be this cell (1), another one (-1), or neither (0). */
static int scell_known_as(int carrier, struct cell cell, long now) {
    const struct seen *paired = &S->lte[carrier].paired;
    if (!fresh(paired->at, now, SCELL_PAIR_MS)) return 0;
    return same_cell(paired->cell, cell) ? 1 : -1;
}

/* The carrier that a measurement of a cell, logged under RRC index [index], belongs to. The PCell is 0 both ways. */
static int scell_of(int index, struct cell cell) {
    if (index <= 0 || index >= SLOTS) return index;
    long now = now_ms();
    for (int c = 1; c < SLOTS; c++)
        if (scell_known_as(c, cell, now) > 0) return c;
    for (int c = 1; c < SLOTS && ca_list_current(); c++) {
        const struct ca_cell *listed = &S->lte[c].listed;
        if (listed->known && listed->state > 0 && same_cell(listed->cell, cell)) return c;
    }
    /* Its own number, unless that carrier is known to be another cell; then the first carrier that is no other cell's
     * (with two SCells and one paired, the other carrier). */
    if (scell_known_as(index, cell, now) >= 0) return index;
    for (int c = 1; c < SLOTS; c++)
        if (scell_known_as(c, cell, now) >= 0) return c;
    return index;
}

/* ── B193: serving cell measurements ───────────────────────────────────────────────────────────────────────── */

/* One cell's values from a log record: its levels and each receiver's. A bit of `have` is a level kind (LTE_RSRP …);
 * a bit of have_rx[kind], a receiver. */
struct lte_meas {
    struct cell cell;
    unsigned have, have_rx[LTE_LEVELS];
    double v[LTE_LEVELS], rx[LTE_LEVELS][LTE_RX_CHAINS];
    int timed;
    uint32_t timing[2];               /* frame timing on receivers 0 and 1 (see b193_timing()) */
};

/* ML1 writes RSRP and RSRQ in 1/16 dB above a floor. Two codes of each mean "nothing", and a value past the top of
 * the scale is no level either. */
static const struct { double floor, top; uint32_t nothing[2]; } ML1_LEVEL[] = {
    [LTE_RSRP] = { -180, -30, { 0xFFF, 0x961 } },
    [LTE_RSRQ] = { -30, 10, { 0x1FF, 0x281 } },
};

static double ml1_db(int kind, uint32_t code) { return ML1_LEVEL[kind].floor + code / 16.0; }

static int level_db(int kind, uint32_t code, double *db) {
    if (code == ML1_LEVEL[kind].nothing[0] || code == ML1_LEVEL[kind].nothing[1]) return 0;
    *db = ml1_db(kind, code);
    return *db <= ML1_LEVEL[kind].top;
}

/* Whether a receiver's RSRP code is a measurement: not zero, not all ones, not the "nothing" code. */
static int rsrp_code_real(uint32_t code, int32_t field) {
    return code != 0 && code != f_ones(field) && code != ML1_LEVEL[LTE_RSRP].nothing[1];
}

/* One receiver's SNR in dB. Most versions count tenths of a dB from -20, up to 30 dB in nine bits and 40 in ten; the
 * code past the top and nine set bits mean "nothing". Versions so marked in the table have a linear 32-bit value
 * against 0xFD00. */
static int b193_snr_db(const int32_t *L, const uint8_t *r, int receiver, double *db) {
    int32_t f = L[B193_SNR_RX + receiver];
    uint32_t raw = f_get(r, f), past_top = f_width(f) == 10 ? 601 : 501;
    if (!f_has(f)) return 0;
    if (L[B193_SNR_LINEAR]) return linear_db(raw, 0xFD00, db);
    if (raw == past_top || raw == 0x1FF) return 0;
    *db = -20.0 + (int)raw / 10.0;
    return *db >= -20.0 && *db <= 45.0;
}

/* The receivers a record marks as in use; all four where the version does not say. */
static unsigned b193_in_use(const int32_t *L, const uint8_t *r) {
    return f_has(L[B193_VALID_RX]) ? f_get(r, L[B193_VALID_RX]) : 0xF;
}

/* Each in-use receiver's own levels in a record. A receiver counts only with a real RSRP code, and so do its RSRQ and
 * SNR: in versions before the in-use flags an unused receiver still has fields, and an RSRQ code of 0 would read as
 * -30 dB. */
static void b193_receivers(const int32_t *L, const uint8_t *r, unsigned in_use, struct lte_meas *m) {
    for (int i = 0; i < LTE_RX_CHAINS; i++) {
        int32_t rsrp = L[B193_RSRP_RX + i], rsrq = L[B193_RSRQ_RX + i];
        if (!(in_use >> i & 1)) continue;
        if (!f_has(rsrp) || !rsrp_code_real(f_get(r, rsrp), rsrp) || !level_db(LTE_RSRP, f_get(r, rsrp), &m->rx[LTE_RSRP][i])) continue;
        m->have_rx[LTE_RSRP] |= 1u << i;
        if (f_has(rsrq) && level_db(LTE_RSRQ, f_get(r, rsrq), &m->rx[LTE_RSRQ][i])) m->have_rx[LTE_RSRQ] |= 1u << i;
        if (b193_snr_db(L, r, i, &m->rx[LTE_SINR][i])) m->have_rx[LTE_SINR] |= 1u << i;
    }
}

/* The combined RSRP code counts from -180 dBm in some versions and from -140 in others, while receivers' codes always
 * count from -180. In every capture the combined value is at most 17 dB below the best receiver and never above it;
 * read from the wrong base it is 40 dB below. So each record with both votes for its version (a gap over 28 dB for
 * -140, smaller for -180), and once a version leads by eight votes, that is its base. Until then a record goes by its
 * own gap, and one without a receiver code by the table. Kept per version for both SIMs: the version is the modem's. */
static int rsrp_votes[256];           /* above 0: from -140 */

/* What a record alone says of the base: 1 for -140, -1 for -180; 0 when it cannot tell (it lacks a real code of
 * either kind, or its combined value is well above every receiver). */
static int b193_base_hint(const int32_t *L, const uint8_t *r, unsigned in_use) {
    uint32_t combined = f_get(r, L[B193_RSRP]), best = 0;
    for (int i = 0; i < LTE_RX_CHAINS; i++) {
        int32_t f = L[B193_RSRP_RX + i];
        uint32_t code = (in_use >> i & 1) && f_has(f) ? f_get(r, f) : 0;
        if (rsrp_code_real(code, f) && code > best) best = code;
    }
    if (!best || !rsrp_code_real(combined, L[B193_RSRP])) return 0;
    int gap = (int)best - (int)combined;
    return gap > 28 * 16 ? 1 : gap >= -32 ? -1 : 0;
}

/* Offset to add to a record's combined RSRP code: 640 where it counts from -140. */
static int b193_rsrp_plus(const int32_t *L, const uint8_t *r, unsigned in_use) {
    int *votes = &rsrp_votes[L[B193_VERSION] & 255], hint = b193_base_hint(L, r, in_use);
    if (hint > 0 ? *votes < 1000 : hint < 0 && *votes > -1000) *votes += hint;
    if (*votes >= 8 || *votes <= -8) return *votes > 0 ? 640 : 0;
    return hint > 0 ? 640 : hint < 0 ? 0 : L[B193_RSRP_PLUS];
}

/* Puts one level of the cell into the record's measurement: the combined field, else the best counted receiver
 * (b193_receivers, read first); never a receiver missing from the receivers' own rows. */
static void b193_level(int kind, const uint8_t *r, int32_t combined, int plus, struct lte_meas *m) {
    uint32_t code = f_get(r, combined);
    int said = code != f_ones(combined) && level_db(kind, code + (uint32_t)plus, &m->v[kind]);
    if (said || best_of(m->rx[kind], m->have_rx[kind], LTE_RX_CHAINS, &m->v[kind])) m->have |= 1u << kind;
}

/* Non-serving cells in B193: neighbours the modem is measuring, with the same fields as a serving cell, including
 * the SNR, which no other log gives for a neighbour. The last values of each are kept a few seconds and reported as
 * "lte_nb". Levels are the best receiver's: receiver codes have one base in every version, the combined code does
 * not. */
static void b193_neighbour(const int32_t *L, const uint8_t *r, uint32_t channel) {
    struct lte_meas m = { .cell = { channel, (int)f_get(r, L[B193_PCI]) } };
    b193_receivers(L, r, b193_in_use(L, r), &m);
    if (!m.have_rx[LTE_RSRP]) return;
    struct lte_nb nb = { .seen = { m.cell, now_ms() }, .hold_ms = LTE_NB_HOLD_MS }, *place = PLACE_FOR(S->lte_nb, m.cell);
    best_of(m.rx[LTE_RSRP], m.have_rx[LTE_RSRP], LTE_RX_CHAINS, &nb.rsrp);
    nb.have_rsrq = best_of(m.rx[LTE_RSRQ], m.have_rx[LTE_RSRQ], LTE_RX_CHAINS, &nb.rsrq);
    nb.have_sinr = best_of(m.rx[LTE_SINR], m.have_rx[LTE_SINR], LTE_RX_CHAINS, &nb.sinr);
    *place = nb;
}

/* A serving cell's frame timing on receivers 0 and 1, in Ts (1/30.72 MHz, 0-307199 within the frame). In record
 * layouts where the first receiver's RSRP is 138 bits after the PCI (139 in version 24), the PCI word is followed by
 * Current SFN (10 bits at +32) and subframe (4 bits), then a restricted flag and Cell Timing [0] (19 bits at +65),
 * Cell Timing [1] (19 at +96) and Cell Timing SFN [0] (10 at +115). At subframes 8–9 Cell Timing SFN rolls to
 * Current SFN + 1 (seen across B193 versions 40–66); a record whose SFNs differ by more than one frame is skipped. */
static void b193_timing(const int32_t *L, const uint8_t *r, struct lte_meas *m) {
    int base = f_bit(L[B193_PCI]);
    int rsrp = f_has(L[B193_RSRP_RX]) ? f_bit(L[B193_RSRP_RX]) - base : 0;
    if (rsrp != 138 && rsrp != 139) return;
    uint32_t sfn = bits(r, base + 32, 10), taken = bits(r, base + 115, 10);
    if (((taken - sfn + 1) & 1023) > 2) return;
    uint32_t t0 = bits(r, base + 65, 19), t1 = bits(r, base + 96, 19);
    if (t0 >= 307200 || t1 >= 307200) return;
    m->timed = 1;
    m->timing[0] = t0;
    m->timing[1] = t1;
}

/* Puts a serving cell's record into `found`, one per carrier per packet. When a packet has two records for a
 * carrier, the one with the stronger RSRP wins. */
static void b193_serving(const int32_t *L, const uint8_t *r, uint32_t channel, struct lte_meas *found) {
    unsigned index = f_get(r, L[B193_INDEX]), in_use = b193_in_use(L, r);
    if (index >= SLOTS) return;
    struct lte_meas m = { .cell = { channel, (int)f_get(r, L[B193_PCI]) } };
    int plus = b193_rsrp_plus(L, r, in_use);
    b193_receivers(L, r, in_use, &m);
    b193_level(LTE_RSRP, r, L[B193_RSRP], plus, &m);
    b193_level(LTE_RSRQ, r, L[B193_RSRQ], 0, &m);
    /* The cell's SNR is its best receiver's: the log has no combined one. */
    if (best_of(m.rx[LTE_SINR], m.have_rx[LTE_SINR], LTE_RX_CHAINS, &m.v[LTE_SINR])) m.have |= 1u << LTE_SINR;
    b193_timing(L, r, &m);
    struct lte_meas *was = &found[scell_of((int)index, m.cell)];   /* the modem's carrier, not the RRC index */
    int stronger = (m.have >> LTE_RSRP & 1) && m.v[LTE_RSRP] >= was->v[LTE_RSRP];
    if (!(was->have >> LTE_RSRP & 1) || stronger) *was = m;
}

/* Size of a cell record. Older modems (v24, v35, v40, v48) send a fixed four-slot array (list = 4 * size) regardless
 * of how many cells are filled, so dividing list by 2 or 3 lands between slots; a list that is already a multiple of
 * the table's size and holds every listed cell keeps that size. Otherwise one version can come with two record sizes
 * and the same fields (59, 60: 164 bytes on one SM8550 firmware, 148 on another), so a list that divides evenly among
 * its cells into records long enough for every field gives the size; else the table's. */
static int b193_cell_size(const int32_t *L, int list, unsigned cells) {
    int longest = 0;
    for (int column = B193_PCI; column < B193_COLUMNS; column++)
        if (f_end(L[column]) > longest) longest = f_end(L[column]);
    if (!f_has(L[B193_CELLS]) || !cells) return L[B193_SIZE];
    if ((unsigned)list / (unsigned)L[B193_SIZE] >= cells && (unsigned)list % (unsigned)L[B193_SIZE] == 0) return L[B193_SIZE];
    if ((unsigned)list % cells || (unsigned)list / cells * 8 < (unsigned)longest) return L[B193_SIZE];
    return (int)((unsigned)list / cells);
}

/* A subpacket's cells: neighbours to their table, serving cells into `found`. The oldest versions have no list: the
 * body is the one cell. */
static void b193_cells(const int32_t *L, const uint8_t *body, int size, struct lte_meas *found) {
    unsigned listed = f_has(L[B193_CELLS]) ? f_get(body, L[B193_CELLS]) : 1;
    int list = size - L[B193_FIRST], each = b193_cell_size(L, list, listed), cells = whole(list, (int)listed, each);
    uint32_t channel = cells && f_within(L[B193_EARFCN], size) ? f_get(body, L[B193_EARFCN]) : 0;
    for (const uint8_t *r = body + L[B193_FIRST]; cells-- > 0; r += each) {
        if (f_has(L[B193_SERVING]) && !f_get(r, L[B193_SERVING])) b193_neighbour(L, r, channel);
        else b193_serving(L, r, channel, found);
    }
}

/* The next B193 subpacket: a type byte, a version byte and two bytes of size, then the body. Some firmware counts
 * those four bytes in the size and some does not; counting them is assumed whenever that fits. False when the log
 * ends before the subpacket. */
struct b193_subpacket { const uint8_t *head, *body; int size; };
static int b193_next(struct rest *log, struct b193_subpacket *s) {
    s->head = take(log, 4);
    if (!s->head) return 0;
    s->size = le16(s->head + 2);
    if (s->size >= 4 && s->size - 4 <= log->n) s->size -= 4;
    s->body = take(log, s->size);
    return s->body != NULL;
}

/* Whether the log holds all its subpackets: one whose subpackets run past its end is ignored entirely. */
static int b193_whole(struct rest log, int count) {
    struct b193_subpacket s;
    for (; count > 0; count--)
        if (!b193_next(&log, &s)) return 0;
    return 1;
}

/* Earliest B193 subpacket 0x19 (v1/v2): 16-bit EARFCN, 9-bit PCI, 11-bit RSRP (/16 - 140) and 9-bit RSRQ (/16 - 30). */
static void b193_v12(const uint8_t *body, int size, struct lte_meas *found) {
    if (size < 28) return;
    uint32_t earfcn = le16(body);
    int pci = (int)bits(body, 16, 9);
    if (pci > 503) return;
    double rsrp = bits(body, 128, 11) / 16.0 - 140.0;
    double rsrq = bits(body, 160, 9) / 16.0 - 30.0;
    if (!between(rsrp, -160, -20)) return;
    struct lte_meas m = { .cell = { earfcn, pci } };
    m.v[LTE_RSRP] = rsrp;
    m.have |= 1u << LTE_RSRP;
    if (between(rsrq, -40, 0)) { m.v[LTE_RSRQ] = rsrq; m.have |= 1u << LTE_RSRQ; }
    if (!(found[0].have >> LTE_RSRP & 1) || rsrp >= found[0].v[LTE_RSRP]) found[0] = m;
}

/* B193 subpackets; 0x19 has the cells. An incomplete log gives nothing: no measurement, no neighbour, no vote on the
 * RSRP base. False for it. */
static int b193_subpackets(struct rest log, int count, struct lte_meas *found) {
    struct b193_subpacket s;
    if (!b193_whole(log, count)) return 0;
    for (; count > 0; count--) {
        b193_next(&log, &s);
        if (s.head[0] != 0x19) continue;
        const int32_t *L = LAYOUT(B193, s.head[1]);
        if (L && s.size >= L[B193_FIRST] && f_within(L[B193_CELLS], s.size)) b193_cells(L, s.body, s.size, found);
        else if (s.head[1] == 1 || s.head[1] == 2) b193_v12(s.body, s.size, found);
    }
    return 1;
}

/* Adds a packet's findings for a carrier to its window, one sample of each level. A measured carrier is that cell
 * from now on, and its frame timing outlives the window (an idle cell is measured once per paging cycle). */
static void b193_keep(struct lte_carrier *c, const struct lte_meas *m) {
    for (int kind = 0; kind < LTE_LEVELS; kind++) {
        if (m->have >> kind & 1) mean_add(&c->win.level[kind], m->v[kind]);
        for (int rx = 0; rx < LTE_RX_CHAINS; rx++)
            if (m->have_rx[kind] >> rx & 1) mean_add(&c->win.level_rx[kind][rx], m->rx[kind][rx]);
    }
    if (m->have) c->seen = (struct seen){ m->cell, now_ms() };
    if (!m->timed) return;
    c->timed = (struct seen){ m->cell, now_ms() };
    memcpy(c->timing, m->timing, sizeof c->timing);
}

/* LTE ML1 Serving Cell Meas Response, log version 1: subpacket count in the second byte, subpackets from the fifth.
 * An incomplete log gives no measurement. */
static void b193(const uint8_t *p, int n) {
    struct lte_meas found[SLOTS];
    memset(found, 0, sizeof found);
    if (n < 4 || p[0] != 1 || !b193_subpackets((struct rest){ p + 4, n - 4 }, p[1], found)) return;
    for (int i = 0; i < SLOTS; i++) b193_keep(&S->lte[i], &found[i]);
}

/* ── B067: the uplink B139 lacks ───────────────────────────────────────────────────────────────────────────── */

/* LTE MAC UL Tx Statistics, for raw logs only: a record a 100 ms, stamped as they end, with the bytes granted for new
 * data (no retransmissions) and those filled. It counts both SIMs' grants, and the SIM it is logged under need not be
 * the one that sent (seen for seconds on end); B139's blocks name that one. */
static void b067(const uint8_t *p, int n) {
    if (!modem_up.on || n < 4 || p[0] != 1) return;
    struct rest log = { p + 4, n - 4 };
    if (!b193_whole(log, p[1])) return;
    for (int left = p[1]; left > 0; left--) {
        struct b193_subpacket s;
        b193_next(&log, &s);
        const int32_t *L = s.head[0] == 0x0B ? LAYOUT(B067, s.head[1]) : NULL;
        if (!L || !f_within(L[B067_USED], s.size)) continue;
        const double granted = f_get(s.body, L[B067_GRANTED]), used = f_get(s.body, L[B067_USED]);
        if (used > granted) continue;
        const long now = now_ms();
        struct lte_grants *g = &modem_up.of[fresh(modem_up.sender.at, now, UP_SENDER_MS) ? modem_up.sender.value : sim];
        g->granted += granted;
        g->used += used;
        modem_up.last.granted = granted;
        modem_up.last.at = now;
        modem_up.sent += modem_up.since;
        modem_up.since = 0;
    }
}

/* Settles, before the SIMs' "stats", whether B139 has the uplink of the window that ends now: some recorders keep a few
 * subframes of it a second. A whole B139 has all of B067's bytes and the retransmissions; with less than half of them,
 * B067's stand for the window (put_lte_carrier, put_layers). Compared from one B067 record to another, not by the
 * window's ends, and without a record so new that the blocks it counts may still come. Called by the raw logs' reader. */
static inline void lte_up_settle(void) {
    double granted = 0;
    for (int i = 0; i < SIMS; i++) granted += modem_up.of[i].granted;
    if (fresh(modem_up.last.at, now_ms(), UP_LATE_MS)) granted -= modem_up.last.granted;
    const int thinned = 2 * (modem_up.sent + modem_up.since) < granted;
    for (int i = 0; i < SIMS; i++) {
        double sent = 0;
        for (int c = 0; c < SLOTS; c++) sent += sims[i].lte[c].win.ul_bytes;
        sims[i].lte_up.known = thinned && modem_up.of[i].granted > sent;
        sims[i].lte_up.bytes = modem_up.of[i];
        modem_up.of[i] = (struct lte_grants){ 0, 0 };
    }
    modem_up.last.granted = 0;
    modem_up.sent = 0;
}

/* ── B192, B195: neighbour measurements ────────────────────────────────────────────────────────────────────── */

/* The cells the modem measured on one channel: a subpacket asking for them, then the one with the answers (0x1B in
 * idle, B192; 0x1F connected, B195), one layout for both. B193 has a neighbour only in some states (an X85 stopped
 * giving those it reported to the network), these have every measured one: in raw logs, without QMI, they are the
 * list. Each level is the modem's combined value, the one QMI gives. The carriers' own cells are listed among the
 * others; the reader of "lte_nb" leaves those out. */
static void lte_measured(const int32_t *L, const struct b193_subpacket *s, int hold_ms) {
    if (s->size < L[B192_FIRST]) return;
    uint32_t channel = f_get(s->body, L[B192_EARFCN]);
    int cells = whole(s->size - L[B192_FIRST], (int)f_get(s->body, L[B192_CELLS]), L[B192_SIZE]);
    for (const uint8_t *r = s->body + L[B192_FIRST]; cells-- > 0; r += L[B192_SIZE]) {
        struct lte_nb nb = { .seen = { { channel, (int)f_get(r, L[B192_PCI]) }, now_ms() }, .hold_ms = hold_ms };
        uint32_t rsrp = f_get(r, L[B192_RSRP]), rsrq = f_get(r, L[B192_RSRQ]);
        if (!rsrp_code_real(rsrp, L[B192_RSRP]) || !level_db(LTE_RSRP, rsrp, &nb.rsrp)) continue;
        nb.have_rsrq = rsrq != 0 && level_db(LTE_RSRQ, rsrq, &nb.rsrq);
        struct lte_nb *place = PLACE_FOR(S->lte_nb, nb.seen.cell);
        *place = nb;
    }
}

static void lte_nb_put(uint32_t channel, int pci, double rsrp, int have_rsrq, double rsrq, int hold_ms) {
    if (pci < 0 || pci > 503 || !between(rsrp, -160, -20)) return;
    struct lte_nb nb = { .seen = { { channel, pci }, now_ms() }, .hold_ms = hold_ms, .rsrp = rsrp };
    if (have_rsrq && between(rsrq, -40, 0)) { nb.have_rsrq = 1; nb.rsrq = rsrq; }
    struct lte_nb *place = PLACE_FOR(S->lte_nb, nb.seen.cell);
    *place = nb;
}

static void b192_b195(const uint8_t *p, int n, int connected) {
    struct rest log = { p + 4, n - 4 };
    struct b193_subpacket s;
    if (n < 4 || p[0] != 1 || !b193_whole(log, p[1])) return;
    for (int count = p[1]; count > 0; count--) {
        b193_next(&log, &s);
        if (s.head[0] != (connected ? 0x1F : 0x1B)) continue;
        int hold = connected ? LTE_NB_CONNECTED_MS : LTE_NB_HOLD_MS;
        const int32_t *L = connected ? LAYOUT(B195, s.head[1]) : LAYOUT(B192, s.head[1]);
        if (L) {
            lte_measured(L, &s, hold);
        } else if (!connected && s.head[1] == 1 && s.size >= 4) {
            /* Idle v1 uses narrower fields and different level offsets. */
            uint32_t earfcn = le16(s.body);
            int cells = (int)bits(s.body, 16, 5);
            if (s.size != 4 + cells * 40) continue;
            for (const uint8_t *r = s.body + 4; cells-- > 0; r += 40) {
                double rsrp = bits(r, 64, 11) / 16.0 - 140.0;
                double rsrq = bits(r, 96, 9) / 16.0 - 30.0;
                lte_nb_put(earfcn, (int)bits(r, 0, 9), rsrp, 1, rsrq, hold);
            }
        }
    }
}
static void b192(const uint8_t *p, int n) { b192_b195(p, n, 0); }
static void b195(const uint8_t *p, int n) { b192_b195(p, n, 1); }

/* ── B168, B179 ────────────────────────────────────────────────────────────────────────────────────────────── */

/* LTE Random Access Response: the timing advance the cell answered with. PCell only (an SCell's random access has its
 * own, much smaller one), only when the answer has it, and without the modem's filler above the 11-bit index. */
static void b168(const uint8_t *p, int n) {
    const int32_t *L = n < 1 ? NULL : LAYOUT(B168, p[0]);
    if (!L || n < L[B168_LENGTH] || f_get(p, L[B168_CELL]) || !f_get(p, L[B168_TA_INCLUDED])) return;
    unsigned ta = f_get(p, L[B168_TA]);
    if (ta <= 1282) ta_take(&S->lte_ta, (int)ta);
}

/* LTE ML1 connected-mode intra-frequency measurements: a record per serving carrier with the modem's filtered RSRP
 * and RSRQ, on B193's scales. A sleeping SCell is missing from B193 but still measured here, so it keeps its values.
 * The log names the carrier by RRC index; where the version also has the modem's carrier number, the two form a
 * pairing. */
static void b179(const uint8_t *p, int n) {
    const int32_t *L = n < 1 ? NULL : LAYOUT(B179, p[0]);
    if (!L || n < L[B179_LENGTH]) return;
    struct cell cell = { f_get(p, L[B179_EARFCN]), (int)f_get(p, L[B179_PCI]) };
    int index = (int)f_get(p, L[B179_INDEX]), slot;
    if (cell.pci > 503) return;
    scell_rrc(index, cell);
    if (f_has(L[B179_CARRIER])) {
        slot = (int)f_get(p, L[B179_CARRIER]);
        if (index > 0 && slot > 0) scell_pair(index, slot, cell);
    } else {
        slot = scell_of(index, cell);
    }
    if (slot >= SLOTS) return;
    double rsrp = ml1_db(LTE_RSRP, f_get(p, L[B179_RSRP])), rsrq = ml1_db(LTE_RSRQ, f_get(p, L[B179_RSRQ]));
    if (!between(rsrp, -160, -20)) return;
    /* Around an SCell change B179 can name the old cell for a second or two after the new list; while that list
     * belongs to the measured PCell, only its cells count (under either number: see lte_row_of). */
    struct lte_carrier *c = &S->lte[slot];
    int in_list = 0;
    for (int other = 1; other < SLOTS && !in_list; other++) {
        const struct ca_cell *listed = &S->lte[other].listed;
        in_list = listed->known && listed->state != 0 && same_cell(listed->cell, cell);
    }
    if (slot > 0 && ca_list_current() && !in_list) return;
    struct lte_win *w = &c->win;
    if (w->filtered[LTE_RSRP].n && !same_cell(w->filtered_cell, cell)) w->filtered[LTE_RSRP] = w->filtered[LTE_RSRQ] = (struct mean){ 0, 0 };
    w->filtered_cell = cell;
    mean_add(&w->filtered[LTE_RSRP], rsrp);
    if (between(rsrq, -40, 0)) mean_add(&w->filtered[LTE_RSRQ], rsrq);
    c->seen = (struct seen){ cell, now_ms() };
    if (slot > 0) S->scells_measured = 1;
}

/* Passive LTE ML1 Inter Frequency Log (0xB19E v1/v2): inter-frequency neighbor RSRP/RSRQ. */
static void b19e(const uint8_t *p, int n) {
    if (n < 26) return;
    uint32_t earfcn = 0;
    int nc = 0, first = 0;
    if (p[0] == 1) {
        earfcn = le16(p + 20);
        nc = p[22];
        first = 26;
    } else if (p[0] == 2 && n >= 28) {
        earfcn = le32(p + 20);
        nc = p[24];
        first = 28;
    } else {
        return;
    }
    int cells = whole(n - first, nc, 12);
    for (const uint8_t *r = p + first; cells-- > 0; r += 12) {
        int pci = (int)le16(r);
        double rsrp = (double)le16(r + 4) / 16.0 - 180.0;
        double rsrq = (double)le16(r + 8) / 16.0 - 30.0;
        lte_nb_put(earfcn, pci, rsrp, 1, rsrq, LTE_NB_HOLD_MS);
    }
}

/* Passive LTE ML1 LTE Neighbor Measurements (0xB180 v4/v5): neighbor RSRP/RSRQ (12-bit/10-bit). */
static void b180(const uint8_t *p, int n) {
    if (n < 8) return;
    uint32_t earfcn = 0;
    int nc = 0, first = 0;
    if (p[0] == 4) {
        earfcn = le16(p + 4);
        nc = (int)bits(p, 54, 5);
        first = 8;
    } else if (p[0] == 5 && n >= 12) {
        earfcn = le32(p + 4);
        nc = (int)bits(p, 70, 5);
        first = 12;
    } else {
        return;
    }
    int cells = whole(n - first, nc, 32);
    for (const uint8_t *r = p + first; cells-- > 0; r += 32) {
        int pci = (int)bits(r, 0, 9);
        double rsrp = 0, rsrq = 0;
        if (!level_db(LTE_RSRP, bits(r, 20, 12), &rsrp)) continue;
        int hq = level_db(LTE_RSRQ, bits(r, 76, 10), &rsrq);
        lte_nb_put(earfcn, pci, rsrp, hq, rsrq, LTE_NB_HOLD_MS);
    }
}

/* Passive LTE ML1 Intra/Inter Frequency Cell Reselection (0xB181 v1, subpacket 0x0B): neighbor RSRP/RSRQ. */
static void b181_sub0b(int ver, const uint8_t *b, int sz) {
    int body_off = 0, n_layers = 1, lay_hdr = 0, nc_bit = 0, nc_w = 5, cell_sz = 12, earfcn16 = 0;
    if (ver == 1) { body_off = 0; n_layers = 1; lay_hdr = 4; nc_bit = 27; nc_w = 4; earfcn16 = 1; }
    else if (ver == 2) { body_off = 0; n_layers = 1; lay_hdr = 8; nc_bit = 43; nc_w = 4; }
    else if (ver == 3 || ver == 4 || ver == 16 || ver == 24) {
        if (sz < 4) return;
        n_layers = (int)bits(b, 0, 4) + 1; body_off = 4; lay_hdr = 8; nc_bit = 43;
    } else if (ver == 5 || ver == 25 || ver == 32 || ver == 40) {
        if (sz < 8) return;
        n_layers = (int)bits(b, 32, 4) + 1; body_off = 8; lay_hdr = 8; nc_bit = 43;
    } else if (ver == 56 || ver == 57) {
        if (sz < 8) return;
        n_layers = (int)bits(b, 32, 4) + 1; body_off = 8; lay_hdr = 12; nc_bit = 40;
    } else if (ver == 58 || ver == 59 || ver == 60) {
        if (sz < 8) return;
        n_layers = (int)bits(b, 32, 4) + 1; body_off = 8; lay_hdr = 12; nc_bit = 40; cell_sz = 16;
    } else {
        return;
    }
    int off = body_off;
    for (int l = 0; l < n_layers && off + lay_hdr <= sz; l++) {
        const uint8_t *lh = b + off;
        uint32_t earfcn = earfcn16 ? le16(lh) : le32(lh);
        int nc = (int)bits(lh, nc_bit, nc_w);
        off += lay_hdr;
        if (off + nc * cell_sz > sz) break;
        for (int i = 0; i < nc; i++) {
            const uint8_t *c = b + off + i * cell_sz;
            int pci = (int)bits(c, 0, 9);
            uint32_t rsrp_raw = bits(c, 43, 11);
            if (!rsrp_raw) rsrp_raw = bits(c, 32, 11);
            double rsrp = rsrp_raw / 16.0 - 140.0;
            uint32_t rsrq_raw = bits(c, 64, 9);
            if (!rsrq_raw) rsrq_raw = bits(c, 54, 9);
            double rsrq = rsrq_raw / 16.0 - 30.0;
            if (earfcn) lte_nb_put(earfcn, pci, rsrp, rsrq_raw != 0, rsrq, LTE_NB_HOLD_MS);
        }
        off += nc * cell_sz;
    }
}

static void b181(const uint8_t *p, int n) {
    if (n < 4 || p[0] != 1) return;
    struct rest log = { p + 4, n - 4 };
    struct b193_subpacket s;
    if (!b193_whole(log, p[1])) return;
    for (int count = p[1]; count > 0; count--) {
        b193_next(&log, &s);
        if (s.head[0] == 0x0B) b181_sub0b(s.head[1], s.body, s.size);
    }
}

#endif
