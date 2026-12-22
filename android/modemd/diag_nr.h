/* NR log decoders. Each reader gets a log's payload (after its 12-byte header) for the SIM selected in diag_model.h,
 * with `lock` held; an unknown version or length changes nothing. A carrier is the modem's own number for it (0-7),
 * shared by measurement and data logs; logs that name a cell instead (PCI and channel) are matched to a carrier by
 * nr_carrier_of(). Part of efira-diagd.c. */
#ifndef DIAG_NR_H
#define DIAG_NR_H

/* ── NR-DC's secondary group ───────────────────────────────────────────────────────────────────────────────── */

/* The carrier for a log's carrier number. In the master group's logs, the number itself. In the secondary group's own
 * logs (nr_scg_log), the group's B825 cell with that number, else the one that many places into the group's list (a
 * group counting from 0; B825 numbered seven n261 cells 8–14, and which numbering the L1 logs use is unknown). -1:
 * none; a secondary group number is never a master group carrier. */
static int nr_log_carrier(unsigned number) {
    if (!nr_scg_log) return number < NR_SLOTS ? (int)number : -1;
    for (int pass = 0; pass < 2; pass++)
        for (int i = 0; i < NR_SLOTS; i++) {
            const struct nr_cell *c = &S->nr_cfg[i];
            if (c->known && c->scg && (pass == 0 ? c->cc : c->scg_place) == (int)number) return i;
        }
    return -1;
}

/* ── B883, B884, B8D2: the uplink ──────────────────────────────────────────────────────────────────────────── */

/* Adds a PUSCH block to its carrier's window. UL BLER is the share of retransmitted bytes (some modems retransmit
 * mostly small grants, so a block count would mislead). Layers are the DMRS ports in use (all ones: unused). The top
 * MCS indices only name a retransmission's modulation (from 28 or 29, by MCS table) and stay out of the mean. */
static void b883_pusch(const int32_t *L, const uint8_t *b, struct nr_win *w) {
    unsigned bytes = f_get(b, L[B883_BYTES]), mcs = f_get(b, L[B883_MCS]);
    unsigned mod = f_has(L[B883_MOD]) ? f_get(b, L[B883_MOD]) : UL_MODS;
    unsigned mode = f_get(b, L[B883_TX_MODE]), marks_from = L[B883_TOP28] >> f_get(b, L[B883_MCS_TABLE]) & 1 ? 29 : 28;
    int layers = 0;
    for (int port = 0; port < 2; port++) layers += f_get(b, L[B883_PORTS + port]) != f_ones(L[B883_PORTS + port]);
    if (L[B883_MOD_BITS]) mod = (mod + 1) / 2;    /* 0 pi/2-BPSK, 1 QPSK, 3 16QAM, 5 64QAM, 7 256QAM */
    w->ul_blocks++;
    w->ul_bytes += bytes;
    if ((int)f_get(b, L[B883_TX_TYPE]) == L[B883_RETX]) w->ul_repeat_bytes += bytes;
    mean_add(&w->ul_rbs, f_get(b, L[B883_RBS]));
    mean_add(&w->ul_layers, layers);
    if (mcs < marks_from) mean_add(&w->ul_mcs, mcs);
    if (mod < UL_MODS) w->ul_mod[mod]++;
    if (mode < 3) w->ul_tx_mode = (int)mode + 1;
}

/* Walk state over a B883 (carrier records, each a header plus the channel blocks its mask names): the rest of the
 * log, and how many records, and carriers in the current record, remain. */
struct b883_walk { struct rest rest; int records, carriers; };
/* Where the walk stops: a carrier, with its PUSCH block if it has one. */
struct b883_part { unsigned carrier; const uint8_t *pusch; };

/* Advances to the next carrier's part, stepping over all its blocks. False at the end of the log, and where a part is
 * truncated or has a block that cannot be skipped. */
static int b883_next(const int32_t *L, struct b883_walk *w, struct b883_part *part) {
    while (w->carriers <= 0) {
        if (w->records-- <= 0) return 0;
        w->carriers = take_count(&w->rest, L[B883_HEAD], L[B883_CARRIERS]);
        if (w->carriers < 0) return 0;
    }
    w->carriers--;
    const uint8_t *head = take(&w->rest, L[B883_CARRIER_HEAD]);
    if (!head) return 0;
    unsigned channels = f_get(head, L[B883_CHANNELS]);
    part->carrier = f_get(head, L[B883_CARRIER]);
    part->pusch = NULL;
    if ((channels & 16) || ((channels & 1) && !f_within(L[B883_BYTES], L[B883_PUSCH]))) return rest_spoilt(&w->rest);
    if ((channels & 1) && !(part->pusch = take(&w->rest, L[B883_PUSCH]))) return 0;
    /* PUCCH and SRS (an X50's PRACH place too): counted entries after a fixed part */
    if ((channels & 2) && !skip_counted(&w->rest, L[B883_PUCCH], L[B883_PUCCH_ITEM])) return 0;
    if ((channels & 4) && !skip_counted(&w->rest, L[B883_SRS], L[B883_SRS_ITEM])) return 0;
    if ((channels & 8) && !(L[B883_PRACH_ITEM] ? skip_counted(&w->rest, L[B883_PRACH], L[B883_PRACH_ITEM])
                                               : take(&w->rest, L[B883_PRACH]) != NULL)) return 0;
    return 1;
}

/* NR5G MAC UL Physical Channel Schedule Report. A log that does not end exactly with its last block is ignored (a
 * broken record must not fill half a window), so it is walked once to check that, then again for its PUSCH blocks. */
static void b883(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B883, nr_version(p));
    if (!L || !f_within(L[B883_RECORDS], n)) return;
    struct b883_walk start = { { p, n }, (int)f_get(p, L[B883_RECORDS]), 0 }, walk;
    struct b883_part part;
    take(&start.rest, L[B883_FIRST]);
    for (walk = start; b883_next(L, &walk, &part);) {}
    if (walk.rest.n != 0) return;
    for (walk = start; b883_next(L, &walk, &part);)
        if (part.pusch && nr_log_carrier(part.carrier) >= 0) {
            struct nr_carrier *c = &S->nr[nr_log_carrier(part.carrier)];
            b883_pusch(L, part.pusch, &c->win);
            if (f_has(L[B883_BWP]) && f_get(part.pusch, L[B883_BWP]) <= 4)
                c->ul_bwp = (struct nr_ul_bwp){ c->seen.cell, 1, (int)f_get(part.pusch, L[B883_BWP]) };
        }
}

/* Adds one log's power samples, by carrier and channel, to the windows. They are gathered separately while reading,
 * since power logs count only when whole. */
static void nr_sent_keep(int log, struct mean sent[NR_SLOTS][NR_CHANNELS]) {
    for (struct nr_carrier *c = S->nr; c < S->nr + NR_SLOTS; c++, sent++)
        for (int channel = 0; channel < NR_CHANNELS; channel++) mean_join(&c->win.sent[log][channel], (*sent)[channel]);
}

/* Adds a B884 channel block to the log's sums. An SRS (3), PUSCH (4) or PUCCH (5) block has the power the power
 * control asked for and the phone's maximum, tenths of a dB; the transmitted power is the lower of the two. A PRACH
 * block (1) likewise has the preamble's, into [prach] (tenths): that is an NR access's PRACH Tx power (on an SM8975 /
 * X105, whose B88A never comes, a PRACH block arrived with every access, 80 ms after its trigger).
 * False for any other kind: such a log is unknown. */
static int b884_block(const int32_t *L, const uint8_t *b, struct mean sent[NR_SLOTS][NR_CHANNELS], int *prach, int *have_prach) {
    static const int CHANNEL_OF[] = { [1] = -1, [3] = NR_SRS, [4] = NR_PUSCH, [5] = NR_PUCCH };
    unsigned kind = f_get(b, L[B884_CHANNEL]);
    int carrier = nr_log_carrier(f_get(b, L[B884_CARRIER]));
    if (kind == 0 || kind == 2 || kind >= sizeof CHANNEL_OF / sizeof CHANNEL_OF[0]) return 0;
    int asked = f_sget(b, L[B884_POWER]), most = f_sget(b, L[B884_MOST]);
    if (CHANNEL_OF[kind] < 0) {
        *prach = asked < most ? asked : most;
        *have_prach = 1;
        return 1;
    }
    if (carrier < 0) return 1;
    mean_add(&sent[carrier][CHANNEL_OF[kind]], (asked < most ? asked : most) / 10.0);
    return 1;
}

/* NR5G MAC UL power control: carrier records of channel blocks, each level a header counting the next. Used only if
 * the blocks end where the log does: a missing header spoils the log. */
static void b884(const uint8_t *p, int n) {
    const int32_t *L = n < 8 ? NULL : LAYOUT(B884, nr_version(p));
    if (!L) return;
    struct mean sent[NR_SLOTS][NR_CHANNELS];
    memset(sent, 0, sizeof sent);
    int prach = 0, have_prach = 0;
    struct rest log = { p, n };
    take(&log, L[B884_FIRST]);
    for (int records = (int)f_get(p, L[B884_RECORDS]); records > 0; records--)
        for (int carriers = take_count(&log, L[B884_HEAD], L[B884_CARRIERS]); carriers > 0; carriers--)
            for (int blocks = take_count(&log, L[B884_CARRIER_HEAD], L[B884_BLOCKS]); blocks > 0; blocks--) {
                const uint8_t *block = take(&log, L[B884_SIZE]);
                if (!block || !b884_block(L, block, sent, &prach, &have_prach)) return;
            }
    if (log.n != 0) return;
    nr_sent_keep(BY_B884, sent);
    if (have_prach) {
        S->nr_prach_tenths = prach;
        S->nr_prach_at = now_ms();
    }
}

/* The next subpacket of a run: a word with its code (8 bits) and length (12 bits, the word included), then the body.
 * Returns the code, the body in `body`. -1 at the end of the run, when less than a word is left, and at a subpacket
 * with a bad length, which spoils the run. */
static int take_subpacket(struct rest *run, struct rest *body) {
    if (run->n < 4) return -1;
    uint32_t word = le32(run->p);
    int length = (int)(word >> 8 & 0xFFF);
    const uint8_t *subpacket = take(run, length < 4 ? -1 : length);
    if (!subpacket) return -1;
    *body = (struct rest){ subpacket + 4, length - 4 };
    return (int)(word & 0xFF);
}

/* NR LL1 FW MAC TX IU Power (B8D2): after its header, subpackets of {code 8 bits, length 12 bits (including these four
 * bytes)}; a container (0xFC) holds the TX IU Power subpacket (0x5A) with payload version 4 (or 5 in the high four
 * bits on 1.1, with a variant id in the low four — 0 on 15 kHz FDD, 1 on 30 kHz TDD): after that byte the log header
 * (sequence 4 bits, SFN 10, fractional unit slot 7, log2 slot-to-unit 3), the carrier (3 bits) and the channel type
 * (5: 1 PUSCH, 2 PUCCH, 3 SRS, 4 PRACH). Channels 1–3 carry transmit power (signed 12 bits, 1/4 dB), pathloss (signed
 * 12, dB), TPC (8) and MTPL (6, dBm); channel 4 (PRACH) carries the target transmit power (signed 16 bits, 1 dB,
 * unclamped), attempt (8), pathloss (10, dB) and MTPL (6, dBm at bit 66) — capped at MTPL, like B884's PRACH block.
 * The header is the version (u32): 1 on a Snapdragon 750G (X52), alone; 1.0 (minor and major, 16 bits each) on a
 * Snapdragon 888 (X60), followed by a 64-bit timer (19.2 MHz), whose upper word grows by one every 224 s and so is no
 * field to check; 1.1 (Snapdragon 780G X53, Snapdragon 888 X60) has the same head and fields. On n78 (X52)
 * PUSCH and PUCCH fall in the uplink slots (4, 9, 14, 19) and SRS only in the special slots (8, 18); a PRACH preamble's
 * power matches RRC preambleReceivedTargetPower + pathloss + (attempt - 1) * powerRampingStep. Other versions are
 * skipped, as is a log with a subpacket longer than its
 * container. */
static void b8d2(const uint8_t *p, int n) {
    int head = n >= 4 && le32(p) == 1 ? 4 : n >= 12 && (le32(p) == 0x10000 || le32(p) == 0x10001) ? 12 : 0;
    if (!head) return;
    struct mean sent[NR_SLOTS][NR_CHANNELS];
    memset(sent, 0, sizeof sent);
    int prach = 0, have_prach = 0;
    struct rest log = { p + head, n - head }, container, power;
    for (int code; (code = take_subpacket(&log, &container)) >= 0;) {
        if (code != 0xFC) continue;
        while ((code = take_subpacket(&container, &power)) >= 0) {
            if (code != 0x5A || power.n < 12 || (le32(p) == 0x10001 ? (power.p[0] >> 4) != 5 : power.p[0] != 4)) continue;
            const uint8_t *r = power.p + 1;         /* after the payload's version byte */
            unsigned channel = bits(r, 27, 5);
            if (channel == 4) {
                int asked = sbits(r, 32, 16), most = (int)bits(r, 66, 6);
                int dbm = most && asked > most ? most : asked;
                if (between(dbm, -60, 33)) { prach = dbm * 10; have_prach = 1; }
                continue;
            }
            int carrier = nr_log_carrier(bits(r, 24, 3));
            double dbm = sbits(r, 32, 12) / 4.0;
            if (carrier >= 0 && channel >= 1 && channel <= NR_CHANNELS && between(dbm, -60, 33)) mean_add(&sent[carrier][channel - 1], dbm);
        }
        if (container.n < 0) return;
    }
    if (log.n < 0) return;
    nr_sent_keep(BY_B8D2, sent);
    if (have_prach) {
        S->nr_prach_tenths = prach;
        S->nr_prach_at = now_ms();
    }
}

/* ── B825, B823: what RRC configured ───────────────────────────────────────────────────────────────────────── */

/* Where a B825 cell is stored. Its id is only a slot (cells are matched to carriers by identity), and a cell whose id
 * is past the table or taken (secondary group cells can be numbered so) gets the first free slot. NULL: none free. */
static struct nr_cell *b825_place(unsigned id) {
    if (id < NR_SLOTS && !S->nr_cfg[id].known) return &S->nr_cfg[id];
    for (struct nr_cell *c = S->nr_cfg; c < S->nr_cfg + NR_SLOTS; c++)
        if (!c->known) return c;
    return NULL;
}

/* NR5G RRC Configuration Info: after two counted lists, the serving cells: from 3.0 the master group's, then NR-DC's
 * secondary group's ("NR5G NRDC SCG Serving Cell Info", 3.0–3.11), each counted and laid out alike. Each log replaces
 * the SIM's whole configuration (an empty list, or a lone cell without an uplink; see b825). */
/* NR RRC state names, matching the other modems' readers (Shannon: CONNECTED, IDLE, CONNECTING). */
static const char *const NR_RRC_WORDS[] = { NULL, "CONNECTED", "IDLE", "INACTIVE", "SUSPENDED", "CONNECTING" };

/* Maps B825's state to NR_RRC_WORDS: 0.x numbers it one way (0 deactivated, 1 initial, 2 inactive, 3 idle not camped,
 * 4 idle, 5 connecting, 6 connected not camped, 7 connected, 8 suspended …), 2.0 another (0 inactive, 1 idle not
 * camped, 2 connected, 3 suspended, 4 idle, 5 IRAT, 6 invalid). Anything else: none (RRC moved to another technology,
 * or is starting). */
static int nr_rrc_of(unsigned code, int old) {
    static const int8_t NOW[] = { 3, 2, 1, 4, 2 };
    static const int8_t OLD[] = { 0, 0, 3, 2, 2, 5, 1, 1, 4 };
    if (old) return code < sizeof OLD ? OLD[code] : 0;
    return code < sizeof NOW ? NOW[code] : 0;
}

static int nr_valid_channel(uint32_t channel) { return channel >= 82000 && channel <= 3279165; }

static void b825(const uint8_t *p, int n) {
    /* The master group's RRC gives the whole configuration; a secondary group's own (never seen) would truncate it. */
    if (nr_scg_log) return;
    const int32_t *L = n < 4 ? NULL : LAYOUT(B825, nr_version(p));
    struct rest log = { p, n };
    /* The modem writes a B825 at every RRC state change (seen on an X105: CONNECTED and IDLE in the same second as RRC
     * Setup and RRC Release), so the last one holds until the next. */
    if (L && f_within(L[B825_STATE], n)) S->nr_rrc = nr_rrc_of(f_get(p, L[B825_STATE]), L[B825_STATE_OLD]);
    /* The connectivity mode is two bytes after the state in every version. */
    if (L && f_within(f_moved(L[B825_STATE], 16), n)) S->nr_mode = (int)f_get(p, f_moved(L[B825_STATE], 16));
    if (!L || !f_within(L[B825_CELLS], n) || !take(&log, L[B825_LISTS])) return;
    for (int list = 0; list < 2; list++) {
        int entries = f_within(L[B825_SKIP + list], n) ? (int)f_get(p, L[B825_SKIP + list]) : -1;
        if (entries < 0 || entries > 64 || !take(&log, entries * L[B825_SKIP_SIZE + list])) return;
    }
    int cells = (int)f_get(p, L[B825_CELLS]);
    int scg = f_has(L[B825_SCG]) && f_within(L[B825_SCG], n) ? (int)f_get(p, L[B825_SCG]) : 0;
    if (cells > 32 || cells * L[B825_SIZE] > log.n) return;
    if (scg > 32 || (cells + scg) * L[B825_SIZE] > log.n) scg = 0;   /* a second list that does not fit is no list */
    memset(S->nr_cfg, 0, sizeof S->nr_cfg);
    S->nr_cfg_at = now_ms();
    for (int k = 0; k < cells + scg; k++) {
        const uint8_t *c = take(&log, L[B825_SIZE]);
        unsigned pci = f_get(c, L[B825_PCI]), band = f_get(c, L[B825_BAND]);
        uint32_t dl = f_get(c, L[B825_DL_ARFCN]), ssb = f_get(c, L[B825_SSB_ARFCN]);
        /* Early 0.7 logs can report cells=1 with uninitialized cell bytes when an EN-DC SCG is released (drb=0): skip
         * impossible entries (PCI > 1007, band > 512, or ARFCN outside TS 38.101 FR1/FR2) so nr_cfg clears cleanly. */
        int ok_ch = dl ? nr_valid_channel(dl) && (!ssb || nr_valid_channel(ssb)) : nr_valid_channel(ssb);
        if (pci > 1007 || band > 512 || !ok_ch) continue;
        unsigned width = f_get(c, L[B825_BW]), mu = f_get(c, L[B825_MU]);
        /* In every layout the word after the DL channel (nr_v3_layouts_test). */
        uint32_t ul = f_get(c, f_moved(L[B825_DL_ARFCN], 32));
        int cc = f_has(L[B825_CC]) ? (int)f_get(c, L[B825_CC]) : k;
        /* A secondary group's cell may have a number the master group's has: it then takes the first free place. */
        struct nr_cell *cell = b825_place((unsigned)cc);
        if (!cell) continue;
        *cell = (struct nr_cell){
            .known = 1,
            .cc = cc,
            .scg_place = k >= cells ? k - cells : -1,
            .pci = (int)pci,
            .ssb_channel = ssb,
            .dl_channel = dl,
            .ul_channel = ul,
            .band = (int)band,
            .mhz = width < 18 ? L[B825_BW_MHZ + width] : 0,
            .scs_khz = f_has(L[B825_MU]) && mu < 5 ? 15 << mu : 0,
            .max_layers = (int)f_get(c, L[B825_MAX_LAYERS]),
            .scg = k >= cells,
            /* A cell listed alone without an uplink is no configured carrier: the only serving cell is the SpCell,
             * which has one. The modem lists the camped cell so in idle and for a moment in connected state; its DL
             * channel and width are not its carrier's, but it names the cell (PCI, band, spacing). A cell with an
             * uplink, or one beside others (a DL-only SCell), is configuration. */
            .initial = cells + scg == 1 && !ul,
        };
    }
}

/* NR5G RRC Serving Cell Info: the PCell and, where the version has it, its band: the modem's own word, which resolves
 * overlapping bands where a channel number cannot. */
static void b823(const uint8_t *p, int n) {
    if (nr_scg_log) return;
    const int32_t *L = n < 4 ? NULL : LAYOUT(B823, nr_version(p));
    if (!L || !f_within(L[B823_PCI], n) || !f_within(L[B823_DL_ARFCN], n)) return;
    S->nr_pcell.known = 1;
    S->nr_pcell.cell = (struct cell){ f_get(p, L[B823_DL_ARFCN]), (int)f_get(p, L[B823_PCI]) };
    S->nr_pcell.band = f_within(L[B823_BAND], n) ? (int)f_get(p, L[B823_BAND]) : 0;
    int mhz = f_within(L[B823_MHZ], n) ? (int)f_get(p, L[B823_MHZ]) : 0;
    /* The FR1 widths in TS 38.101-1, in MHz, not a bandwidth index. */
    S->nr_pcell.mhz = mhz >= 5 && mhz <= 100 && mhz % (mhz <= 50 ? 5 : 10) == 0 ? mhz : 0;
    S->nr_pcell.at = now_ms();
}

/* ── B887: downlink transport blocks ───────────────────────────────────────────────────────────────────────── */

/* MHz for a B887 bandwidth code; 0: unknown. The code walks TS 38.101-1's list of widths: the whole list where the
 * layout says so (B887_WIDTHS), else without 35 and 45 MHz: 5 to 30 in steps of 5, then 40 to 100 in steps of 10. On
 * mmWave only code 1, 100 MHz, is known. */
static int b887_mhz(unsigned code, int fr2, int whole) {
    static const uint8_t WHOLE[] = { 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100 };
    if (fr2) return code == 1 ? 100 : 0;
    if (whole) return code < sizeof WHOLE ? WHOLE[code] : 0;
    return code < 6 ? 5 * ((int)code + 1) : code < 13 ? 10 * ((int)code - 2) : 0;
}

/* One block of a B887 record. Every block counts for the BLER, only the phone's own (RNTI kinds 0 and 3) for the rest.
 * The block names its cell; if no carrier is known to be that cell, the block's own carrier field is used. Where it
 * gives a PCI without a channel, that field comes first and the cell is the one the carrier is measured as. A
 * retransmission may carry an MCS index that only names the modulation: where the version flags new blocks, a
 * retransmission with 28 or more stays out of the MCS mean; elsewhere 29 and up, reserved in every table. */
static void b887_block(const int32_t *L, const uint8_t *b) {
    unsigned rnti = f_get(b, L[B887_RNTI]), bytes = f_get(b, L[B887_BYTES]), mcs = f_get(b, L[B887_MCS]);
    struct cell cell = { f_get(b, L[B887_ARFCN]), (int)f_get(b, L[B887_PCI]) };
    int carrier = f_has(L[B887_ARFCN]) ? nr_carrier_of(cell) : -1;
    if (carrier < 0) carrier = nr_log_carrier(f_get(b, L[B887_SCELL]));
    if (carrier < 0) return;
    if (!f_has(L[B887_ARFCN]) && S->nr[carrier].seen.cell.pci == cell.pci) cell = S->nr[carrier].seen.cell;
    struct nr_win *w = &S->nr[carrier].win;
    const int passed = f_get(b, L[B887_PASS]) == 1;    /* where it is a code: 1 passed, 0 and 2 not acknowledged */
    w->decoded += bytes;
    if (passed) w->decoded_passed += bytes;
    if (rnti != 0 && rnti != 3) return;
    unsigned width = f_has(L[B887_BW]) ? f_get(b, L[B887_BW]) : 99, mu = f_has(L[B887_MU]) ? f_get(b, L[B887_MU]) : 99;
    unsigned mod = f_has(L[B887_MOD]) ? f_get(b, L[B887_MOD]) : DL_MODS, receivers = f_has(L[B887_RX]) ? f_get(b, L[B887_RX]) : 4;
    int mhz = b887_mhz(width, f_get(b, L[B887_FR2]) != 0, L[B887_WIDTHS]);
    struct nr_tb_info *tb = &S->nr[carrier].tb;
    int bwp = f_has(L[B887_BWP]) ? (int)f_get(b, L[B887_BWP]) : -1;
    /* 7, a block at the moment of a switch, names no part: the one before it stands. */
    if (bwp > 4) bwp = same_cell(tb->cell, cell) ? tb->bwp : -1;
    *tb = (struct nr_tb_info){ cell, mhz, mu < 4 ? 15 << mu : 0, bwp };
    w->blocks++;
    w->bytes += bytes;
    if (passed) w->bytes_passed += bytes;
    mean_add(&w->mcs_all, mcs);
    if (f_has(L[B887_NEW_TX]) ? f_get(b, L[B887_NEW_TX]) || mcs < 28 : mcs < 29) mean_add(&w->mcs, mcs);
    mean_add(&w->rbs, f_get(b, L[B887_RBS]));
    mean_add(&w->layers, f_get(b, L[B887_LAYERS]) + !L[B887_LAYER_COUNT]);
    if (mod < DL_MODS) w->mod[mod]++;
    if (receivers < 6 && receivers != 4) w->rx[receivers]++;
}

/* Whether `records` records (a header each plus up to sixteen blocks; a record without blocks is its header alone)
 * fill the rest of a log exactly. */
static int b887_fills(const int32_t *L, struct rest log, int records) {
    for (; records > 0; records--) {
        int blocks = take_count(&log, L[B887_HEAD], L[B887_BLOCKS]);
        if (blocks < 0 || blocks > 16 || !take(&log, blocks * L[B887_SIZE])) return 0;
    }
    return log.n == 0;
}

/* NR5G MAC PDSCH Status: records, each a header and up to sixteen blocks, read as far as the log is whole. A record
 * that counts no block is stepped over where the log confirms it is only a header (read so, the records fill the log
 * exactly), so the records after it are not lost; no capture has shown one. Where the log does not confirm it,
 * reading ends there, as at any record the helper cannot place. */
static void b887(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B887, nr_version(p));
    if (!L || !f_within(L[B887_RECORDS], n)) return;
    struct rest log = { p, n };
    take(&log, L[B887_FIRST]);
    int records = (int)f_get(p, L[B887_RECORDS]), exact = b887_fills(L, log, records);
    for (; records > 0; records--) {
        int blocks = take_count(&log, L[B887_HEAD], L[B887_BLOCKS]);
        if (blocks == 0 && exact) continue;
        if (blocks < 1 || blocks > 16) return;
        while (blocks-- > 0) {
            const uint8_t *block = take(&log, L[B887_SIZE]);
            if (!block) return;
            b887_block(L, block);
        }
    }
}

/* ── B97F: cell measurements, beam by beam ─────────────────────────────────────────────────────────────────── */

static double q7(uint32_t raw) { return (int32_t)raw / 128.0; }   /* signed, 1/128 */

#define BEAM_SNR_UNIT 65536           /* 0 dB in a beam's linear SNR (B97F 1.1, 1.2; B975 1.3, 1.5) */

/* Adds a serving cell's level to its carrier. A sleeping SCell is often all zeros, and an RSRQ of 0 dB would pass for a
 * value: it counts only beside a real RSRP. False without one. */
static int nr_cell_level(struct nr_carrier *c, double rsrp, double rsrq) {
    if (!between(rsrp, -160, -20)) return 0;
    mean_add(&c->win.level[NR_RSRP], rsrp);
    c->win.level[NR_RSRP_LAST] = (struct mean){ rsrp, 1 };
    if (between(rsrq, -40, 10)) mean_add(&c->win.level[NR_RSRQ], rsrq);
    return 1;
}

/* An NR channel number's frequency in kHz: the global raster of TS 38.104, three ranges, each starting at a channel
 * and frequency with its own step. */
static long nr_khz(uint32_t channel) {
    static const struct { uint32_t first; long khz, step; } RASTER[3] = { { 0, 0, 5 }, { 600000, 3000000, 15 }, { 2016667, 24250080, 60 } };
    int range = (channel >= RASTER[1].first) + (channel >= RASTER[2].first);
    return RASTER[range].khz + RASTER[range].step * (channel - RASTER[range].first);
}

/* Older B825 versions name a carrier by its own channel only, older B97F versions by its SSB's, which lies elsewhere
 * in the same carrier. The configured cell without an SSB channel whose bandwidth holds this SSB (the nearest; with
 * the same identity, when the layer serves one) is that carrier and learns its SSB channel, so the other matches work.
 * -1: none. */
static int nr_learn_ssb(uint32_t ssb, unsigned serving_pci) {
    struct nr_cell *nearest = NULL;
    long away = 0;
    for (struct nr_cell *c = S->nr_cfg; c < S->nr_cfg + NR_SLOTS; c++) {
        if (!c->known || c->ssb_channel || !c->mhz) continue;
        if (serving_pci != 0xFFFF && (int)serving_pci != c->pci) continue;
        long off = labs(nr_khz(ssb) - nr_khz(c->dl_channel));
        if (off > c->mhz * 500L || (nearest && off >= away)) continue;
        nearest = c;
        away = off;
    }
    if (!nearest) return -1;
    nearest->ssb_channel = ssb;
    return nr_cfg_carrier(nearest);
}

/* The carrier for a layer that serves a cell while no cell is listed (idle, or a helper started mid-connection):
 * the carrier already measured on this channel, else the first one not measured recently. -1 while cells are
 * configured: a layer the configuration does not name is no carrier. */
static int nr_idle_carrier(uint32_t channel) {
    long now = now_ms();
    int unused = -1;
    for (const struct nr_cell *c = S->nr_cfg; c < S->nr_cfg + NR_SLOTS; c++)
        if (c->known) return -1;
    for (int i = 0; i < NR_SLOTS; i++) {
        int measured = fresh(S->nr[i].seen.at, now, LIVE_MS);
        if (measured && S->nr[i].seen.cell.channel == channel) return i;
        if (!measured && unused < 0) unused = i;
    }
    return unused;
}

/* The oldest versions give a layer's frequency in another raster: the carrier is the one configured cell with the
 * serving identity, and its channel that cell's. -1 when there is none, or more than one. */
static int nr_carrier_by_pci(unsigned pci, uint32_t *channel) {
    int only = -1, cells = 0;
    for (int i = 0; i < NR_SLOTS; i++) {
        if (!S->nr_cfg[i].known || S->nr_cfg[i].pci != (int)pci) continue;
        only = i;
        cells++;
    }
    if (cells != 1) return -1;
    *channel = nr_cell_name(&S->nr_cfg[only]).channel;
    return only;
}

/* A layer's carrier: its own field from 2.9; before that, by its channel; in the oldest versions, by the serving
 * identity alone. A number past the table falls back to the channel, as in a version without the field. A layer in
 * the secondary group's own log is the group's configured cell on its channel, else its number as the group's
 * (nr_log_carrier); never a master group carrier. */
static int b97f_carrier(const int32_t *L, const uint8_t *layer, unsigned serving_pci, uint32_t *channel) {
    if (nr_scg_log) {
        if (f_has(L[B97F_ARFCN]))
            for (int i = 0; i < NR_SLOTS; i++)
                if (S->nr_cfg[i].scg && nr_cell_on(&S->nr_cfg[i], *channel)) return i;
        return f_has(L[B97F_CC]) ? nr_log_carrier(f_get(layer, L[B97F_CC])) : -1;
    }
    if (f_has(L[B97F_CC]) && f_get(layer, L[B97F_CC]) < NR_SLOTS) return (int)f_get(layer, L[B97F_CC]);
    if (!f_has(L[B97F_ARFCN])) return f_has(L[B97F_SERVING_PCI]) ? nr_carrier_by_pci(serving_pci, channel) : -1;
    for (int i = 0; i < NR_SLOTS; i++)
        if (nr_cell_on(&S->nr_cfg[i], *channel)) return nr_cfg_carrier(&S->nr_cfg[i]);
    int carrier = nr_learn_ssb(*channel, serving_pci);
    return carrier < 0 && serving_pci != 0xFFFF ? nr_idle_carrier(*channel) : carrier;
}

/* The beam the serving cell's receivers 0 and 1 are read from: that of the layer's serving SSB. From 2.9 an SCell has
 * no serving SSB (255) and its main beam comes first; both receivers stay on it, even when another beam is stronger.
 * NULL: none. */
static const uint8_t *b97f_serving_beam(const int32_t *L, unsigned ssb, const uint8_t *beams, int count) {
    if (ssb == 255) return count > 0 && L[B97F_VERSION] >= VER(2, 9) && f_get(beams, L[B97F_BEAM_SSB]) < 64 ? beams : NULL;
    for (; count > 0; count--, beams += L[B97F_BEAM_SIZE])
        if (f_get(beams, L[B97F_BEAM_SSB]) == ssb) return beams;
    return NULL;
}

/* The serving cell's RSRP per receiver: receivers 0 and 1 in a beam, 2 and 3 in the layer, 0 when only two measured.
 * 0 ("not measured") and -156 dBm (the floor) are not values; and a receiver the modem says it did not measure must
 * not keep a level from when four did. */
static void b97f_receivers(const int32_t *L, const uint8_t *layer, const uint8_t *beam, struct nr_carrier *c) {
    for (int i = 0; i < 4; i++) {
        uint32_t raw = i >= 2 ? f_get(layer, L[B97F_RX23 + i - 2]) : beam ? f_get(beam, L[B97F_RX01 + i]) : 0;
        if (between(q7(raw), -156, -20)) mean_add(&c->win.level_rx[NR_RX_RSRP][i], q7(raw));
        if (i >= 2 && !raw) c->held_rx[NR_RX_RSRP][i].at = 0;
    }
}

/* 1.1, 1.2: the serving beam's SNR and its two receivers'. A receiver the modem did not measure is 0. */
static void b97f_beam_snr(const int32_t *L, const uint8_t *beam, struct nr_carrier *c) {
    double db;
    if (linear_db(f_get(beam, L[B97F_BEAM_SNR]), BEAM_SNR_UNIT, &db)) mean_add(&c->win.level[NR_SINR], db);
    for (int i = 0; i < 2; i++) {
        uint32_t raw = f_get(beam, L[B97F_BEAM_SNR_RX + i]);
        if (linear_db(raw, BEAM_SNR_UNIT, &db)) mean_add(&c->win.level_rx[NR_RX_SINR][i], db);
        if (!raw) c->held_rx[NR_RX_SINR][i].at = c->held_rx[NR_RX_RSRP][i].at = 0;
    }
}

/* A cell's beam for an SSB in a list (any beam of the cell when `ssb` is negative), or NULL. */
static struct nr_beam *beam_in(struct beam_list *list, struct cell cell, int ssb) {
    for (struct nr_beam *b = list->beam; b < list->beam + list->n; b++)
        if (same_cell(b->cell, cell) && (ssb < 0 || b->ssb == ssb)) return b;
    return NULL;
}

/* Puts a beam's newest values into a list; serving beams are one per cell. A full list takes no more. */
static void beam_put(struct beam_list *list, struct nr_beam beam, int one_a_cell) {
    struct nr_beam *place = beam_in(list, beam.cell, one_a_cell ? -1 : beam.ssb);
    if (!place && list->n < NR_NB_MAX) place = &list->beam[list->n++];
    if (place) *place = beam;
}

/* The serving beam of a cell measured within HOLD_MS, or -1. */
static int nr_serving_ssb(struct cell cell, long now) {
    const struct serving_beam *b = ENTRY_OF(S->serving_beam, cell);
    return b && fresh(b->seen.at, now, HOLD_MS) ? b->ssb : -1;
}

/* A beam for the neighbour list: its filtered RSRP and RSRQ, or the second pair when the filtered RSRP is 0 (not
 * measured). True when both are in a plausible range. */
static int b97f_beam(const int32_t *L, const uint8_t *b, struct nr_beam *beam) {
    int second = q7(f_get(b, L[B97F_BEAM_RSRP])) > -0.001;
    beam->ssb = (int)f_get(b, L[B97F_BEAM_SSB]);
    beam->rsrp = q7(f_get(b, L[second ? B97F_BEAM_L2_RSRP : B97F_BEAM_RSRP]));
    beam->rsrq = q7(f_get(b, L[second ? B97F_BEAM_L2_RSRQ : B97F_BEAM_RSRQ]));
    return between(beam->rsrp, -150, -20) && between(beam->rsrq, -40, 20);
}

/* From 3.2 the layer's counted block follows the header's first 12 bytes (layouts: B97F "block"). */
#define B97F_BLOCK_AT 12

/* A B97F layer while its cells are read. */
struct b97f_layer {
    const uint8_t *head;
    uint32_t channel;                 /* the SSB's, which carriers go by */
    int carrier;                      /* outside 0 … NR_SLOTS - 1: not a carrier */
    unsigned serving_pci;             /* 0xFFFF: it serves no cell */
    unsigned serving_ssb;             /* 255: none, or the version does not know beams */
    int serves;                       /* belongs to a serving carrier, in a version that knows beams */
    int beam_found;                   /* its serving beam was among the beams read so far */
    const uint8_t *block;             /* 3.2 on: the counted block of the serving cell's receivers, and its count */
    int receivers;
};

/* 1.1, 1.2: the layer names its serving cell by its place among the cells that follow, and that cell its serving SSB.
 * Finds both in the rest of the log. */
static void b97f_by_place(const int32_t *L, struct rest log, struct b97f_layer *layer) {
    layer->serving_pci = 0xFFFF;
    layer->serving_ssb = 255;
    if (!layer->serves || f_get(layer->head, L[B97F_SERVING_CELL]) >= f_get(layer->head, L[B97F_CELLS])) return;
    for (int before = (int)f_get(layer->head, L[B97F_SERVING_CELL]);; before--) {
        const uint8_t *cell = take(&log, L[B97F_CELL_SIZE]);
        if (!cell || !take(&log, (int)f_get(cell, L[B97F_BEAMS]) * L[B97F_BEAM_SIZE])) return;
        if (before) continue;
        layer->serving_pci = f_get(cell, L[B97F_PCI]);
        layer->serving_ssb = f_get(cell, L[B97F_CELL_SSB]);
        return;
    }
}

/* A cell's beams for the neighbour list: one row per beam with its newest values; a serving carrier's serving beam is
 * kept separately (the serving SSB's, or else the serving cell's first good beam). */
static void b97f_beams(const int32_t *L, struct b97f_layer *layer, struct cell cell, const uint8_t *beams, int count) {
    for (; count > 0; count--, beams += L[B97F_BEAM_SIZE]) {
        struct nr_beam beam = { .cell = cell };
        if (!b97f_beam(L, beams, &beam)) continue;
        int its_ssb = layer->serving_ssb > 254 || (int)layer->serving_ssb == beam.ssb;
        if (!layer->serves || layer->beam_found || cell.pci != (int)layer->serving_pci || !its_ssb) {
            beam_put(&S->beams, beam, 0);
            continue;
        }
        beam_put(&S->serving_beams, beam, 1);
        /* The serving beam outlives the window: an idle cell is measured once per paging cycle. */
        struct serving_beam *kept = PLACE_FOR(S->serving_beam, cell);
        *kept = (struct serving_beam){ { cell, now_ms() }, beam.ssb };
        layer->beam_found = 1;
    }
}

/* 3.3: the serving cell's receivers from the layer's block (each one's RSRP and SNR, 1/128 dB; 0 and 0x8000 below
 * zero mean none) and the carrier's SS-SINR: the best receiver's, like B8D8's; where the block has no SNR, the
 * cell's. A modem that sends its own SS-SINR log (B8D8, B8DD) keeps that one: the two are measured separately and
 * would not average meaningfully. On an SM8975 (X105) that log is encrypted, so this is the only
 * SS-SINR there, SCells' too (the best receiver here reads about 0.2 dB above that log in the median). */
static void b97f_snr(const int32_t *L, const struct b97f_layer *layer, struct nr_carrier *c, double cell_snr) {
    double db[RX_CHAINS], best;
    unsigned good = 0, measured = 0;
    if (layer->block && f_has(L[B97F_BLOCK_RSRP]))
        for (int i = 0; i < RX_CHAINS; i++) {
            const uint8_t *entry = i < layer->receivers ? layer->block + i * L[B97F_BLOCK_SIZE] : NULL;
            double rsrp = entry ? q7(f_get(entry, L[B97F_BLOCK_RSRP])) : 0;
            if (!between(rsrp, -156, -20)) {
                c->held_rx[NR_RX_RSRP][i].at = 0;   /* not measured now: drop the level kept from before */
                continue;
            }
            measured |= 1u << i;
            mean_add(&c->win.level_rx[NR_RX_RSRP][i], rsrp);
            db[i] = q7(f_get(entry, L[B97F_BLOCK_SNR]));
            if (between(db[i], -30, 60)) good |= 1u << i;
        }
    if (c->ll1_snr_at && now_ms() - c->ll1_snr_at < HOLD_MS) return;
    for (int i = 0; i < RX_CHAINS; i++) {
        if (good >> i & 1) mean_add(&c->win.level_rx[NR_RX_SINR][i], db[i]);
        else if (!(measured >> i & 1)) c->held_rx[NR_RX_SINR][i].at = 0;
    }
    if (best_of(db, good, RX_CHAINS, &best)) mean_add(&c->win.level[NR_SINR], best);
    else if (between(cell_snr, -30, 60)) mean_add(&c->win.level[NR_SINR], cell_snr);
}

/* Puts a layer's serving cell into the layer's carrier: RSRP and RSRQ, per-receiver RSRP where the version knows
 * beams (in 3.3 the receivers' own block, with their SNR), and which cell the carrier is. A version without a cell's
 * own level (1.1, 1.2) has its serving beam's; its list holds four beams at most, not always that one: then B975 gives
 * the level. */
static void b97f_serving(const int32_t *L, const struct b97f_layer *layer, struct cell cell, double rsrp, double rsrq, double snr,
                         const uint8_t *beams, int count) {
    struct nr_carrier *c = &S->nr[layer->carrier];
    const uint8_t *beam = f_has(L[B97F_BEAM_RSRP]) ? b97f_serving_beam(L, layer->serving_ssb, beams, count) : NULL;
    if (f_has(L[B97F_CELL_SSB])) {
        rsrp = beam ? q7(f_get(beam, L[B97F_BEAM_RSRP])) : 0;
        rsrq = beam ? q7(f_get(beam, L[B97F_BEAM_RSRQ])) : 0;
        c->beam_left_out = !beam && layer->serving_ssb != 255;
        if (c->beam_left_out) {
            struct serving_beam *kept = PLACE_FOR(S->serving_beam, cell);
            *kept = (struct serving_beam){ { cell, now_ms() }, (int)layer->serving_ssb };
        }
    }
    int measured = nr_cell_level(c, rsrp, rsrq);   /* the carrier is this cell either way */
    if (f_has(L[B97F_BLOCK_RSRP])) {
        if (measured) b97f_snr(L, layer, c, snr);
    } else if (f_has(L[B97F_BEAM_RSRP])) {
        b97f_receivers(L, layer->head, beam, c);
        if (f_has(L[B97F_BEAM_SNR]) && beam) b97f_beam_snr(L, beam, c);
    }
    c->seen = (struct seen){ cell, now_ms() };
    /* Back on a cell after another one, the part its earlier connection was on says nothing. */
    if (!same_cell(c->tb.cell, cell)) c->tb.bwp = -1;
}

/* NR5G ML1 Searcher Measurement Database Update Ext: layers (one per carrier), their cells and each cell's beams,
 * read as far as they are whole. A layer's serving cell feeds its carrier and says which cell the carrier is. From
 * 2.6 the beams are known too: the serving cell's receivers, and every measured beam for the neighbour list. A list
 * whose first layer has a channel updates the whole list. */
static void b97f(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B97F, nr_version(p));
    struct rest log = { p, n };
    if (!L || !take(&log, L[B97F_FIRST])) return;
    int beams_known = f_has(L[B97F_BEAM_RSRP]);
    unsigned layers = f_get(p, L[B97F_LAYERS]);
    for (unsigned l = 0; l < layers && log.n >= L[B97F_LAYER_SIZE]; l++) {
        /* From 3.2 a counted block makes the header longer; its count sits in the fixed part before it. */
        int head = L[B97F_LAYER_SIZE] + (int)f_get(log.p, L[B97F_BLOCK]) * L[B97F_BLOCK_SIZE];
        struct b97f_layer layer = { .head = take(&log, head) };
        if (!layer.head) return;
        if (f_has(L[B97F_BLOCK])) {
            layer.block = layer.head + B97F_BLOCK_AT;
            layer.receivers = (int)f_get(layer.head, L[B97F_BLOCK]);
        }
        layer.channel = f_get(layer.head, L[B97F_ARFCN]);
        layer.serving_pci = f_get(layer.head, L[B97F_SERVING_PCI]);
        layer.serving_ssb = beams_known ? f_get(layer.head, L[B97F_SERVING_SSB]) : 255;
        layer.serves = beams_known && f_get(layer.head, L[B97F_SERVING_CELL]) != 255;
        if (beams_known && !f_has(L[B97F_SERVING_PCI])) b97f_by_place(L, log, &layer);
        if (beams_known && l == 0 && layer.channel) {
            /* List cadence (put_nr_beams): logs a few milliseconds apart belong to one measurement round. */
            long now = now_ms();
            /* The secondary group's lists come between the master group's: the gap is the master group's alone. */
            if (S->beams_at && now - S->beams_at >= ONE_MEASURING_MS && !nr_scg_log) S->beams_gap = now - S->beams_at;
            S->beams_at = now;
            S->beams_seen = 1;
        }
        layer.carrier = b97f_carrier(L, layer.head, layer.serving_pci, &layer.channel);
        for (unsigned cells = f_get(layer.head, L[B97F_CELLS]); cells > 0 && log.n >= L[B97F_CELL_SIZE]; cells--) {
            const uint8_t *head = take(&log, L[B97F_CELL_SIZE]);
            struct cell cell = { layer.channel, (int)f_get(head, L[B97F_PCI]) };
            double rsrp = q7(f_get(head, L[B97F_RSRP])), rsrq = q7(f_get(head, L[B97F_RSRQ]));
            double snr = f_has(L[B97F_CELL_SNR]) ? q7(f_get(head, L[B97F_CELL_SNR])) : NAN;
            int beams = (int)f_get(head, L[B97F_BEAMS]), whole_beams = whole(log.n, beams, L[B97F_BEAM_SIZE]);
            int level = !f_has(L[B97F_RSRP]) || (between(rsrp, -150, -1) && between(rsrq, -40, 20));
            if (beams_known && level) b97f_beams(L, &layer, cell, log.p, whole_beams);
            int served = layer.serving_pci != 0xFFFF && cell.pci == (int)layer.serving_pci;
            if (served && layer.carrier >= 0 && layer.carrier < NR_SLOTS) b97f_serving(L, &layer, cell, rsrp, rsrq, snr, log.p, whole_beams);
            take(&log, beams * L[B97F_BEAM_SIZE]);
        }
    }
}

/* NR5G ML1 Serving Cell Beam Management: the filtered RSRP of a carrier's serving beam. The carrier must have last
 * been seen as the log's cell. It is the cell's level too where B97F had no place for that beam. */
static void b975(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B975, nr_version(p));
    if (!L || n < L[B975_LENGTH]) return;
    int carrier = nr_log_carrier(f_get(p, L[B975_CARRIER]));
    double rsrp = q7(f_get(p, L[B975_RSRP])), rsrq = q7(f_get(p, L[B975_RSRQ]));
    if (carrier < 0 || !between(rsrp, -150, -20) || !between(rsrq, -40, 20)) return;
    struct nr_carrier *c = &S->nr[carrier];
    if (!c->seen.at || now_ms() - c->seen.at >= HOLD_MS || c->seen.cell.pci != (int)f_get(p, L[B975_PCI])) return;
    c->win.level[NR_BEAM_RSRP] = (struct mean){ rsrp, 1 };
    double snr;
    if (!f_has(L[B975_SNR]) || !c->beam_left_out) return;
    nr_cell_level(c, rsrp, rsrq);
    const uint32_t raw = f_get(p, L[B975_SNR]);
    if (!(raw >> 31) && linear_db(raw, BEAM_SNR_UNIT, &snr)) mean_add(&c->win.level[NR_SINR], snr);
}

/* ── B8D8, B8DD, B96A: signal to noise ─────────────────────────────────────────────────────────────────────── */

/* A carrier's serving SNR on its receivers (up to RX_CHAINS = 6): linear, 1024 = 0 dB; 0: no value. The carrier's
 * SNR is the best plausible receiver's: one receiver reading nonsense does not affect the others, and a record with
 * no plausible value is skipped. A record measured on the SSB gives SS-SINR, one on the tracking signal CSI-SINR
 * (two measurements, some dB apart). Where the record names a cell rather than a carrier, the carrier is that cell's. */
static void nr_serving_snr(const int32_t *L, const uint8_t *p, int n) {
    if (!L || !f_within(L[B8D8_CARRIER], n) || !f_within(L[B8D8_TRS], n) || (L[B8D8_LENGTH] && n != L[B8D8_LENGTH])) return;
    int carrier = nr_log_carrier(f_get(p, L[B8D8_CARRIER]));
    if (f_has(L[B8D8_PCI])) {
        if (!f_within(L[B8D8_PCI], n) || !f_within(L[B8D8_ARFCN], n)) return;
        carrier = nr_carrier_of((struct cell){ f_get(p, L[B8D8_ARFCN]), (int)f_get(p, L[B8D8_PCI]) });
    }
    if (carrier < 0 || carrier >= NR_SLOTS) return;
    double db[RX_CHAINS], best;
    unsigned good = 0;
    for (int i = 0; i < RX_CHAINS; i++) {
        int32_t fld = L[B8D8_SNR + i];
        if (!f_has(fld)) continue;
        if (!f_within(fld, n)) return;
        if (linear_db(f_get(p, fld), 1024, &db[i])) good |= 1u << i;
    }
    if (!best_of(db, good, RX_CHAINS, &best)) return;
    struct nr_win *w = &S->nr[carrier].win;
    int tracking = f_get(p, L[B8D8_TRS]) != 0;
    if (!tracking) S->nr[carrier].ll1_snr_at = now_ms();
    mean_add(&w->level[tracking ? NR_CSINR : NR_SINR], best);
    for (int i = 0; i < RX_CHAINS; i++)
        if (good >> i & 1) mean_add(&w->level_rx[tracking ? NR_RX_CSINR : NR_RX_SINR][i], db[i]);
}

static void b8d8(const uint8_t *p, int n) { if (n >= 4) nr_serving_snr(LAYOUT(B8D8, nr_version(p)), p, n); }
static void b8dd(const uint8_t *p, int n) { if (n >= 4) nr_serving_snr(LAYOUT(B8DD, nr_version(p)), p, n); }

/* Walk state over a B96A: groups of beams, in older versions inside a counted outer list whose entries count their
 * groups, in newer ones just groups to the end of the log. */
struct b96a_walk { struct rest rest; int nested, parents, groups; };
/* Where the walk stops: one group's beams, all on one SSB channel. */
struct b96a_group { const uint8_t *beams; int count; uint32_t channel; };

/* Advances to the next group. False at the end of the log and where a piece is truncated. */
static int b96a_next(const int32_t *L, struct b96a_walk *w, struct b96a_group *group) {
    while (w->nested && w->groups <= 0) {
        if (w->parents-- <= 0) return 0;
        w->groups = take_count(&w->rest, L[B96A_PARENT_SIZE], L[B96A_PARENT_GROUPS]);
        if (w->groups < 0) return 0;
    }
    if (w->nested ? w->groups-- <= 0 : w->rest.n <= 0) return 0;
    const uint8_t *head = take(&w->rest, L[B96A_GROUP_SIZE]);
    if (!head) return 0;
    group->count = (int)f_get(head, L[B96A_BEAMS]);
    group->channel = f_get(head, L[B96A_ARFCN]);
    group->beams = take(&w->rest, group->count * L[B96A_BEAM_SIZE]);
    return group->beams != NULL;
}

/* One group's beams: for each carrier among them, the strongest beam's SNR as a sample. Older groups mix beams of
 * several cells, each naming its own; newer ones belong to the cell the log names. A beam's level and SNR are the
 * better of its two receivers. */
static void b96a_beams(const int32_t *L, const struct b96a_group *group, int log_pci) {
    double strongest[NR_SLOTS], snr[NR_SLOTS];
    unsigned carriers = 0;                       /* one bit per carrier with a beam here */
    for (const uint8_t *beam = group->beams; beam < group->beams + group->count * L[B96A_BEAM_SIZE]; beam += L[B96A_BEAM_SIZE]) {
        struct cell cell = { group->channel, f_has(L[B96A_BEAM_PCI]) ? (int)f_get(beam, L[B96A_BEAM_PCI]) : log_pci };
        int carrier = nr_carrier_of(cell);
        if (carrier < 0 || carrier >= NR_SLOTS) continue;
        double level[2], ratio[2], rsrp = 0, beam_snr = 0;
        for (int rx = 0; rx < 2; rx++) {
            level[rx] = (int16_t)f_get(beam, L[B96A_RSRP + rx]) / 128.0;
            ratio[rx] = (int16_t)f_get(beam, L[B96A_SNR + rx]) / 128.0;
        }
        best_of(level, 3, 2, &rsrp);
        best_of(ratio, 3, 2, &beam_snr);
        if (!between(rsrp, -160, -20) || ((carriers >> carrier & 1) && rsrp <= strongest[carrier])) continue;
        carriers |= 1u << carrier;
        strongest[carrier] = rsrp;
        snr[carrier] = beam_snr;
    }
    for (int c = 0; c < NR_SLOTS; c++)
        if ((carriers >> c & 1) && between(snr[c], -30, 60)) mean_add(&S->nr[c].win.level[NR_BSINR], snr[c]);
}

/* NR5G ML1 beam measurements, where the modem writes them instead of the serving SNR log's per-beam part. Used only
 * when the groups end where the log does: walked once to check, then again for the beams. */
static void b96a(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B96A, nr_version(p));
    if (!L || !f_within(L[B96A_PCI], n) || !f_within(L[B96A_PARENTS], n)) return;
    int nested = f_has(L[B96A_PARENTS]), log_pci = (int)f_get(p, L[B96A_PCI]);
    struct b96a_walk start = { { p, n }, nested, nested ? (int)f_get(p, L[B96A_PARENTS]) : 0, 0 }, walk;
    struct b96a_group group;
    take(&start.rest, L[nested ? B96A_PARENTS_FIRST : B96A_GROUPS_FIRST]);
    for (walk = start; b96a_next(L, &walk, &group);) {}
    if (walk.rest.n != 0) return;
    for (walk = start; b96a_next(L, &walk, &group);) b96a_beams(L, &group, log_pci);
}

/* ── B885, B890: the PDCCH and DRX ─────────────────────────────────────────────────────────────────────────── */

/* up_bwp: the uplink bandwidth part of the last uplink DCI, plus one; 0: none. */
struct dci_counts { long level[DCI_LEVELS], format[DCI_FORMATS]; int up_bwp; };

/* Counts the DCIs of [records] records, each a slot with its own list: uplink ones, downlink ones ([down] 0, 1), or both
 * in one list, told apart by the format ([down] -1). Only the phone's own count: RNTI types 0 (C-RNTI) and 3 (CS-RNTI).
 * A log that ends early leaves [log] spoilt. */
static void b885_records(const int32_t *L, struct rest *log, int records, int down, struct dci_counts *counts) {
    while (records-- > 0)
        for (int dcis = take_count(log, L[B885_HEAD], L[B885_DCIS]); dcis != 0; dcis--) {
            /* The fields read are the first four bytes', in the X50's versions as far as the level. */
            const uint8_t *dci = dcis < 0 || log->n < 4 || !f_within(L[B885_UP_LEVEL], log->n) ? NULL : log->p;
            if (!dci) { rest_spoilt(log); return; }
            int is_down = down < 0 ? f_get(dci, L[B885_UP_FORMAT]) >= 2 : down;
            unsigned format = f_get(dci, L[is_down ? B885_DOWN_FORMAT : B885_UP_FORMAT]);
            unsigned level = f_get(dci, L[is_down ? B885_DOWN_LEVEL : B885_UP_LEVEL]), rnti = f_get(dci, L[B885_RNTI]);
            int raw = f_get(dci, L[is_down ? B885_DOWN_RAW : B885_UP_RAW]) ? L[B885_RAW_SIZE] : 0;
            int carrier = nr_log_carrier(f_get(dci, L[B885_CARRIER]));
            if (!take(log, L[is_down ? B885_DOWN_SIZE : B885_UP_SIZE] + raw)) return;
            if (carrier < 0 || (rnti != 0 && rnti != 3)) continue;
            if (level < DCI_LEVELS) counts[carrier].level[level]++;
            if (format < DCI_FORMATS) counts[carrier].format[format]++;
            if (!is_down && f_has(L[B885_UP_BWP])) counts[carrier].up_bwp = (int)f_get(dci, L[B885_UP_BWP]) + 1;
        }
}

/* NR5G MAC DCI Info. The kinds after the first two (broadcast, slot format …) are not read, so a log's end is checked only
 * where it has none of them. The byte before the kinds' counts is no sum of theirs (from three less to one more). */
static void b885(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B885, nr_version(p));
    struct rest log = { p, n };
    if (!L || !take(&log, L[B885_FIRST])) return;
    struct dci_counts counts[NR_SLOTS];
    memset(counts, 0, sizeof counts);
    int others = 0;
    if (L[B885_KINDS]) {
        const uint8_t *kind = p + L[B885_KINDS];
        for (int down = 0; down < 2; down++) b885_records(L, &log, kind[down], down, counts);
        for (int k = 2; k < 8; k++) others += kind[k];
    } else b885_records(L, &log, (int)f_get(p, L[B885_RECORDS]), -1, counts);
    if (log.n < 0 || (log.n > 0 && !others)) return;
    S->dci_read = 1;
    for (int i = 0; i < NR_SLOTS; i++) {
        for (int k = 0; k < DCI_LEVELS; k++) S->nr[i].win.dci_level[k] += counts[i].level[k];
        for (int k = 0; k < DCI_FORMATS; k++) S->nr[i].win.dci_format[k] += counts[i].format[k];
        if (counts[i].up_bwp) S->nr[i].ul_bwp = (struct nr_ul_bwp){ S->nr[i].seen.cell, 1, counts[i].up_bwp - 1 };
    }
}

/* NR5G MAC CDRX Events Info: the DRX settings, then a record per event (a timer that started or ran out, an access) with
 * the state before and after it. The settings: enabled, the on duration's fraction (bytes), on duration, inactivity timer
 * (u16, ms), two HARQ RTT timers (bytes), DL and UL retransmission timers (u16, slots), start offset (u32), long cycle
 * (u16, ms), short cycle enabled, its timer (bytes), short cycle (u16, ms). An on duration below 1 ms comes as a fraction
 * whose unit is not known: then it is not told. Time between two records counts only where the second starts in the state
 * the first left, so neither lost records nor an idle spell do. */
static void b890(const uint8_t *p, int n) {
    if (nr_scg_log) return;          /* the secondary group has a DRX of its own */
    const int32_t *L = n < 4 ? NULL : LAYOUT(B890, nr_version(p));
    if (!L || n < L[B890_FIRST] || n != L[B890_FIRST] + (int)f_get(p, L[B890_RECORDS]) * L[B890_SIZE]) return;
    struct nr_drx *drx = &S->drx;
    const uint8_t *set = p + L[B890_CONFIG];
    drx->enabled = set[0] != 0;
    if (drx->enabled) {
        drx->on_ms = set[1] ? -1 : le16(set + 2);
        drx->idle_ms = le16(set + 4);
        drx->down_retx = le16(set + 8);
        drx->up_retx = le16(set + 10);
        drx->long_ms = le16(set + 16);
        drx->short_ms = set[18] ? le16(set + 20) : -1;
        drx->shorts = set[18] ? set[19] : -1;
        drx->at = now_ms();
    }
    const uint32_t before = drx->ticks;
    for (const uint8_t *r = p + L[B890_FIRST]; r < p + n; r += L[B890_SIZE]) {
        uint32_t ticks = f_get(r, L[B890_TICKS]), passed = ticks - drx->ticks;
        if (drx->state && (int)f_get(r, L[B890_BEFORE]) == drx->state && passed <= DRX_STEP_TICKS) {
            drx->part[0].all += passed;
            if (drx->state != 1) drx->part[0].awake += passed;
        }
        if (passed > DRX_STEP_TICKS) drx->changes = 0;
        drx->state = (int)f_get(r, L[B890_STATE]);
        drx->ticks = ticks;
        const int awake = drx->state != 1;
        if (drx->changes && drx->change[(drx->changes - 1) % DRX_CHANGES].awake == awake) continue;
        drx->change[drx->changes % DRX_CHANGES].ticks = ticks;
        drx->change[drx->changes++ % DRX_CHANGES].awake = awake;
    }
    const uint32_t lag = drx->ticks - before;
    drx->lag = lag < DRX_LAG_MIN ? DRX_LAG_MIN : lag > DRX_LAG_MAX ? DRX_LAG_MAX : lag;
    drx->heard = now_ms();
}

/* ── B8A7, B891, B88A ────────────────────────────────────────────────────────────────────────────────────────────── */

/* The rank and wideband CQI the phone reported for a carrier; the window keeps the last. Beam level reports (quantity
 * bit 32) carry neither. */
static void nr_csf(unsigned number, unsigned quantity, unsigned ri, unsigned cqi) {
    int carrier = nr_log_carrier(number);
    if ((quantity & 32) || carrier < 0) return;
    struct nr_win *w = &S->nr[carrier].win;
    w->ri = (int)ri + 1;
    w->cqi = (int)cqi;
    w->have_csf = 1;
}

/* A B8A7 report, with `room` bytes of log from its start. False when its fields do not fit in the room. */
static int b8a7_report(const int32_t *L, const uint8_t *report, int room) {
    for (int column = B8A7_CARRIER; column <= B8A7_CQI; column++)
        if (!f_within(L[column], room)) return 0;
    nr_csf(f_get(report, L[B8A7_CARRIER]), f_get(report, L[B8A7_QUANTITY]), f_get(report, L[B8A7_RI]), f_get(report, L[B8A7_CQI]));
    return 1;
}
_Static_assert(B8A7_QUANTITY > B8A7_CARRIER && B8A7_RI > B8A7_CARRIER && B8A7_QUANTITY < B8A7_CQI && B8A7_RI < B8A7_CQI,
               "b8a7_report() takes a report's fields to be the columns from the carrier to the CQI");

/* Whether a B8A7 with fixed-size reports is whole: its records and reports end where the log does. */
static int b8a7_whole(const int32_t *L, struct rest log, int records) {
    for (; records > 0; records--) {
        if (!f_within(L[B8A7_REPORTS], log.n)) return 0;
        const uint8_t *head = take(&log, L[B8A7_HEAD]);
        if (!head) return 0;
        uint32_t reports = f_get(head, L[B8A7_REPORTS]);
        if (reports > (uint32_t)(log.n / L[B8A7_SIZE]) || !take(&log, (int)reports * L[B8A7_SIZE])) return 0;
    }
    return log.n == 0;
}

/* The CSI report of a modem that writes no B8A7: records of one size, read when they fill the log. */
static void b891(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B891, nr_version(p));
    if (!L || n < L[B891_FIRST] || n != L[B891_FIRST] + (int)f_get(p, L[B891_RECORDS]) * L[B891_SIZE]) return;
    for (const uint8_t *r = p + L[B891_FIRST]; r < p + n; r += L[B891_SIZE])
        nr_csf(f_get(r, L[B891_CARRIER]), f_get(r, L[B891_QUANTITY]), f_get(r, L[B891_RI]), f_get(r, L[B891_CQI]));
}

/* NR5G MAC CSF Report: records, each a header counting its reports. With fixed-size reports the whole log is checked
 * before any is used; otherwise only the first report of the first record can be found. */
static void b8a7(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B8A7, nr_version(p));
    if (!L || !f_within(L[B8A7_RECORDS], n)) return;
    int records = (int)f_get(p, L[B8A7_RECORDS]), size = L[B8A7_SIZE];
    struct rest log = { p, n };
    take(&log, L[B8A7_FIRST]);
    if (!size) {
        if (records < 1 || !f_within(L[B8A7_REPORTS], log.n)) return;
        int room = log.n - L[B8A7_HEAD];
        if ((int)f_get(log.p, L[B8A7_REPORTS]) > 0 && room >= 0) b8a7_report(L, log.p + L[B8A7_HEAD], room);
        return;
    }
    if (!b8a7_whole(L, log, records)) return;
    for (; records > 0; records--)
        for (int reports = take_count(&log, L[B8A7_HEAD], L[B8A7_REPORTS]); reports > 0; reports--) {
            if (!b8a7_report(L, log.p, log.n)) return;
            take(&log, size);
        }
}

/* NR5G MAC RACH Attempt: the timing advance is valid only with Msg2, at a version-specific offset.
 * Indices above 3846 are reserved. */
static void b88a(const uint8_t *p, int n) {
    const int32_t *L = n < 4 ? NULL : LAYOUT(B88A, nr_version(p));
    /* The secondary group's access is to its PSCell: its timing advance is not the PCell's. */
    if (nr_scg_log || !L || n < L[B88A_LENGTH] || !f_get(p, L[B88A_MSG2])) return;
    unsigned ta = f_get(p, L[B88A_TA]);
    if (ta <= 3846) ta_take(&S->nr_ta, (int)ta);
}

/* Passive NR5G LL1 FW RX Control AGC (0xB8C9, v0.0..v5.0): per-carrier and per-RX inband RSSI.
 * Subpacket container starts at p + 4 for major 0 and p + 12 for major >= 1; container 0xFC wraps
 * subpackets 0x04 / 0xFD. Each 0x04/0xFD body holds carrier index at le32(body+4) bits 20..22 (20..23
 * for major >= 2), active RX mask at le32(body+8) bits 28..31, and per-RX blocks of stride 24/28/32
 * bytes starting at body + 12 where bit 32 (ro + 4) is signed 12-bit (10-bit on v0.0) inband RSSI
 * in 1/8 dBm (sentinel 0x800 = -256 dBm excluded by range check). */
static void b8c9_sub(const uint8_t *body, int len, unsigned maj, unsigned min) {
    if (len < 12) return;
    uint32_t lh = le32(body + 4), ac = le32(body + 8);
    int carrier = nr_log_carrier((lh >> 20) & (maj >= 2 ? 0xFu : 0x7u));
    if (carrier < 0 || carrier >= NR_SLOTS) return;
    unsigned rx_mask = (ac >> 28) & 0xFu;
    int nrx = 0;
    for (int i = 0; i < 4; i++) nrx += (rx_mask >> i) & 1;
    if (!nrx) return;
    int rem = len - 12;
    int stride = (rem % nrx == 0) ? rem / nrx : (maj >= 2 ? 32 : 28);
    if (stride != 24 && stride != 28 && stride != 32) return;
    if (12 + nrx * stride > len) return;
    double db[4], best = 0;
    unsigned good = 0;
    int bits_w = (maj == 0 && min == 0) ? 10 : 12;
    for (int rx = 0, k = 0; rx < 4; rx++) {
        if (!(rx_mask >> rx & 1)) continue;
        const uint8_t *ro = body + 12 + k * stride;
        k++;
        double v = sbits(ro + 4, 0, bits_w) / 8.0;
        if (between(v, -140.0, -10.0)) {
            db[rx] = v;
            good |= 1u << rx;
        }
    }
    if (!best_of(db, good, 4, &best)) return;
    struct nr_win *w = &S->nr[carrier].win;
    mean_add(&w->level[NR_RSSI], best);
    for (int rx = 0; rx < 4; rx++)
        if (good >> rx & 1) mean_add(&w->level_rx[NR_RX_RSSI][rx], db[rx]);
}

static void b8c9_walk(struct rest run, unsigned maj, unsigned min, int depth) {
    if (depth > 2) return;
    struct rest body;
    for (int code; (code = take_subpacket(&run, &body)) >= 0;) {
        if (code == 0xFC) b8c9_walk(body, maj, min, depth + 1);
        else if (code == 0x04 || code == 0xFD) b8c9_sub(body.p, body.n, maj, min);
    }
}

static void b8c9(const uint8_t *p, int n) {
    if (n < 8) return;
    uint32_t ver = nr_version(p);
    unsigned maj = ver >> 16, min = ver & 0xFFFFu;
    if (maj > 5) return;
    int head = maj == 0 ? 4 : 12;
    if (n <= head) return;
    b8c9_walk((struct rest){ p + head, n - head }, maj, min, 0);
}

#endif
