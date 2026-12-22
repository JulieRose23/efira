/* What the helper keeps of decoded logs, per SIM: per carrier, the sums of the window a "stats" answer covers, and
 * what outlives a window (which cell a carrier is, an idle cell's last values, the timing advance, the neighbours).
 * A SIM's state is one struct sim_state; readers and the answer work on the one `S` points at. Part of
 * efira-diagd.c; everything here is accessed with `lock` held. */
#ifndef DIAG_MODEL_H
#define DIAG_MODEL_H

#define SIMS 2
#define SLOTS 8                       /* carriers of one technology a SIM can have: 0 is the primary */
/* NR carriers per SIM: the master group's plus, in NR-DC, the secondary group's (seen on Verizon: n77 with its SCells,
 * then seven n261 carriers). */
#define NR_SLOTS 16
#define LTE_RX_CHAINS 4               /* receivers B193 reports per LTE carrier */
#define RX_CHAINS 6                   /* receivers NR logs report per carrier (up to 6Rx) */
#define DL_MODS 5                     /* QPSK … 1024QAM */
#define UL_MODS 6                     /* BPSK … 1024QAM */

/* ── How long things hold ──────────────────────────────────────────────────────────────────────────────────── */

/* A SIM silent this long is off or out of service (an idle one still measures every paging cycle, 2.56 s at most);
 * its carriers are dropped. */
#define SILENT_MS 10000
/* How long a carrier counts as the cell its last measurement named, when matching other logs to it. */
#define LIVE_MS 3000
/* Where the modem reports configured SCells about five times a second (B179), one unmeasured this long is gone; 3 s
 * would keep a released SCell too long. */
#define SCELL_GONE_MS 1500
/* An idle modem measures once per paging cycle, so many one-second windows have no sample: a row stays this long
 * after its last measurement, and a value keeps its last mean as long, for the same cell only. */
#define HOLD_MS 5000
/* A random access completing a handover reports the new cell while measurements still name the old one: a timing
 * advance younger than this moves to the new cell instead of being dropped. */
#define REBIND_MS 5000
/* An LTE carrier's last channel state report is kept this long through windows without one. */
#define CSF_HOLD_MS 3000
/* An SCell's carrier and its RRC index stay paired this long after the last log that confirmed it: B179 while the
 * SCell is configured, the CSF reports while it is activated. */
#define SCELL_PAIR_MS 10000
/* An LTE neighbour is listed this long after its last measurement; after a B195 one, less: connected, the modem
 * measures again every 0.2 s (nine in ten within a second), and on the move ten seconds doubled the list QMI gives.
 * Idle, it measures once in up to six seconds. */
#define LTE_NB_HOLD_MS 10000
#define LTE_NB_CONNECTED_MS 3000
/* The NR neighbour list outlives its window by twice the interval between the last two lists (idle phones measure
 * once per paging cycle, connected ones many times a second), at least this long, at most HOLD_MS, so bursts of
 * measuring beside LTE leave the table with their burst. */
#define NB_HOLD_MIN_MS 500
/* DRX stands this long after its last log: an old modem sends 32 events together, two or three to a cycle, and a cycle
 * is up to 10.24 s, commonly 40 to 320 ms. */
#define DRX_QUIET_MS 20000
/* The longest time between two DRX events, in their ticks: two of the longest cycles. */
#define DRX_STEP_TICKS (2 * 10240 * 8)
/* The shortest stretch an awake share is told of, in ticks. */
#define DRX_SHARE_TICKS (400 * 8)
/* How far behind the newest event the state is told, in ticks: the time between the last two logs, within these. */
#define DRX_LAG_MIN (500 * 8)
#define DRX_LAG_MAX (2500 * 8)
/* A block's B139 comes up to this long after its subframe; B067 comes as its 100 ms end. */
#define UP_LATE_MS 30
/* The SIM that sent last is still the one sending this long after. */
#define UP_SENDER_MS 1000
/* Lists closer than this belong to one measurement round. */
#define ONE_MEASURING_MS 30

/* Whether an event at `at` (0: never) is younger than `span` at `now`. */
static int fresh(long at, long now, long span) { return at && now - at < span; }

/* ── The pieces ────────────────────────────────────────────────────────────────────────────────────────────── */

/* A running mean. */
struct mean { double sum; long n; };
static void mean_add(struct mean *m, double v) { m->sum += v; m->n++; }
/* Adds one log's samples, gathered separately while it was read, to a window. */
static void mean_join(struct mean *m, struct mean more) { m->sum += more.sum; m->n += more.n; }

/* The largest receiver value among the first `count` whose bit is set in `which`, into `best`; false when none. */
static int best_of(const double *v, unsigned which, int count, double *best) {
    const double *top = NULL;
    for (int rx = 0; rx < count; rx++)
        if ((which >> rx & 1) && (!top || v[rx] > *top)) top = &v[rx];
    if (top) *best = *top;
    return top != NULL;
}

/* A cell as logs name it: channel number and physical identity. An NR cell goes by its SSB's channel wherever that is
 * known. */
struct cell { uint32_t channel; int pci; };
static int same_cell(struct cell a, struct cell b) { return a.channel == b.channel && a.pci == b.pci; }

/* A cell and when it was last heard of (0: never). */
struct seen { struct cell cell; long at; };
/* A number and when it was read. */
struct stamped { long at; int value; };

/* A value's last mean, with its cell. */
struct held { double v; long at; struct cell cell; };

/* The window's mean when it has samples (then remembered for this cell), else the remembered one while fresh and for
 * the same cell. An unknown cell (pci < 0) holds nothing. NULL: no value. */
static const double *held_value(struct held *h, struct mean m, struct cell cell, long now) {
    if (m.n) *h = (struct held){ m.sum / m.n, now, cell };
    else if (cell.pci < 0 || !fresh(h->at, now, HOLD_MS) || !same_cell(h->cell, cell)) return NULL;
    return &h->v;
}

/* The helper keeps a few tables of recently heard cells, such as neighbours: arrays of structs that start with a
 * struct seen, one entry per cell. */

/* A cell's entry in such a table; NULL: it has none. */
static void *cell_entry(void *table, size_t entries, size_t size, struct cell cell) {
    for (char *e = table; entries-- > 0; e += size) {
        const struct seen *s = (const struct seen *)e;
        if (s->at && same_cell(s->cell, cell)) return e;
    }
    return NULL;
}

/* The entry to write a cell into: its own, else the one heard of least recently, unused entries first. */
static void *cell_place(void *table, size_t entries, size_t size, struct cell cell) {
    void *own = cell_entry(table, entries, size, cell);
    struct seen *oldest = table;
    for (char *e = table; !own && entries-- > 0; e += size)
        if (((const struct seen *)e)->at < oldest->at) oldest = (struct seen *)e;
    return own ? own : oldest;
}

#define ENTRY_OF(table, cell) cell_entry(table, sizeof table / sizeof table[0], sizeof table[0], cell)
#define PLACE_FOR(table, cell) cell_place(table, sizeof table / sizeof table[0], sizeof table[0], cell)

/* The timing advance of the last random access (the index the cell sent) and its cell. The log does not name the
 * cell: the advance is tied to the first serving cell known after it came. */
enum { TA_NONE, TA_LOOSE, TA_TIED };
struct ta { int state, value; long at; struct cell cell; };

static void ta_take(struct ta *t, int value) {
    *t = (struct ta){ .state = TA_LOOSE, .value = value, .at = now_ms() };
}

/* Whether the timing advance is the serving cell's (NULL: no serving cell known now), tying it on the way. */
static int ta_shown(struct ta *t, const struct cell *serving, long now) {
    switch (t->state) {
    case TA_LOOSE:
        if (!serving) return 0;
        t->state = TA_TIED;
        t->cell = *serving;
        return 1;
    case TA_TIED:
        if (!serving || same_cell(t->cell, *serving)) return 1;
        if (now - t->at > REBIND_MS) {
            t->state = TA_NONE;       /* it was the old cell's */
            return 0;
        }
        t->cell = *serving;
        t->at = now;
        return 1;
    default:
        return 0;
    }
}

/* ── LTE ───────────────────────────────────────────────────────────────────────────────────────────────────── */

/* The levels of an LTE carrier, for the cell as a whole and per receiver. */
enum { LTE_RSRP, LTE_RSRQ, LTE_SINR, LTE_LEVELS };

/* One LTE carrier over a window. */
struct lte_win {
    /* B173: DL transport blocks addressed to the phone, bytes of those that passed. */
    long blocks, bytes_passed;
    /* Every block decoded on the carrier, failed ones: paging, system information and access answers too. The BLER is
     * the channel's, so it is known in idle as well. */
    long decoded, failed;
    /* One sample per block: its resource blocks, and its MCS whatever it is, kept for comparison beside the mean
     * below, which skips indices that only mark a retransmission. */
    struct mean rbs, mcs_all;
    struct mean layers;               /* one sample per record with such a block */
    /* The same blocks by codeword (the block's own index, not its slot in the record): bytes, the MCS of
     * non-retransmissions, use count per modulation. */
    struct { long bytes; struct mean mcs; long mod[DL_MODS]; } cw[2];
    /* Cat-M1 / eMTC PDSCH repetitions, CE mode (0: Mode A, 1: Mode B) and narrowband index when B173 reports
     * repetition_total > 0. */
    struct mean dl_rep;
    long ce_mode[2];
    int nb_idx, has_nb_idx;
    /* B139: PUSCH blocks sent, retransmissions among them; resource blocks where the log gives them */
    long ul_blocks, ul_bytes, ul_mod[UL_MODS];
    struct mean ul_rbs;
    /* B16D: PUSCH records, retransmissions among them, the MCS of the rest; PUCCH power in whole dBm */
    long pusch, pusch_repeats;
    struct mean ul_mcs, pucch_power;
    struct mean pusch_power;          /* B16E, dBm */
    /* B126: records, their rank and transmission scheme codes, the antennas of the last */
    long demaps, rank[4], scheme[16];
    int tx, rx;
    /* B14D, B14E: each codeword's wideband CQI, and its reports of 0 ("out of range": what a carrier sends until it
     * has measured, as after an SCell's activation), which stay out of the mean; the last precoding matrix and rank
     * reported, if any (has_…) */
    struct mean cqi[2];
    long cqi_out[2];
    int has_pmi, pmi, has_ri, ri;
    /* B193: one sample per packet */
    struct mean level[LTE_LEVELS], level_rx[LTE_LEVELS][LTE_RX_CHAINS];
    /* B179: the modem's filtered RSRP and RSRQ and their cell, used when B193 has none (a sleeping SCell) */
    struct mean filtered[2];
    struct cell filtered_cell;
};

/* A carrier of B184's list. */
struct ca_cell { int known; struct cell cell; int band, bw_raw, state; };   /* state: 0 absent, 1 configured, 2 active */

/* A channel state report, or the part that came: -1 for what it does not carry. */
struct csf { int cqi[2], pmi, ri; };

/* An LTE carrier: [0] the PCell, [n] the SCell the modem carries as n. */
struct lte_carrier {
    struct lte_win win;
    struct seen seen;                 /* the cell it was last measured as */
    struct ca_cell listed;            /* what B184 lists under it */
    struct held held[LTE_LEVELS], held_rx[LTE_LEVELS][LTE_RX_CHAINS];
    /* Reported while fresh: the frequency hopping of its last PUSCH (0: off), the antennas that PUSCH used, and its
     * frame timing on receivers 0 and 1 with the cell it belonged to. */
    struct stamped hop, ul_antennas;
    struct seen timed;
    uint32_t timing[2];
    /* The last channel state report, kept a few seconds through windows without one. */
    struct csf csf;
    long csf_at;
    /* The cell this carrier is known to be, and that cell's RRC index (see "Which carrier an SCell's measurements
     * belong to" in diag_lte.h). demap_pci/demap_seen debounce single-record B126 pairing across two subframes. */
    struct seen paired;
    int paired_index;
    int demap_pci, demap_seen;
};

/* A cell's downlink width in resource blocks, as B18F or B197 named it. A cell keeps its width, so it is not aged. */
#define LTE_WIDTHS_MAX 16
struct lte_width { struct cell cell; int blocks; };

/* What is known of an SCell's RRC index: the cell B179 last named under it, and the carrier a CSF report gave it. */
struct rrc_index { struct seen cell; struct stamped carrier; };

/* A cell the searches found, and how often with each cyclic prefix since the helper started. */
#define CP_CELLS 24
struct cp_cell { struct seen seen; long normal, extended; };

/* The uplink cyclic prefix B164 last gave (b164() in diag_lte.h) and its PCell: B164 names no cell, so it adopts the
 * PCell of the next "stats" ([adopted]), and the prefix is reported only for that cell. */
struct ul_cp { int known, extended, adopted; struct cell cell; };

/* Bytes the uplink grants gave, and those of them filled with data (B067). */
struct lte_grants { double granted, used; };

/* The uplink of the whole modem since the last lte_up_settle() (diag_lte.h): B067 is one count for both SIMs, whichever
 * it is logged under. */
static struct {
    int on;                           /* a raw log is read: its recorder may have thinned B139 out */
    struct lte_grants of[SIMS];       /* by the SIM that sent */
    struct { double granted; long at; } last;   /* the latest record, and when it came */
    double sent, since;               /* B139's bytes, both SIMs': up to the latest record, and after it */
    struct stamped sender;            /* the SIM of the latest B139 block */
} modem_up;

/* A neighbour as measured: B193's best receiver, or the combined levels of B192 and B195 (no SNR there). */
#define LTE_NB_MAX 24
struct lte_nb { struct seen seen; int hold_ms, have_rsrq, have_sinr; double rsrp, rsrq, sinr; };

/* ── NR ────────────────────────────────────────────────────────────────────────────────────────────────────── */

/* NR carrier levels: B97F's serving cell RSRP (the window's mean, and the newest alone as a mean of one), the newest
 * filtered RSRP of the serving beam (B975, a mean of one), B97F's RSRQ, the best receiver's SNR on the SSB and on the
 * tracking signal (B8D8, B8DD), the strongest beam's SNR (B96A), and the best receiver's inband RSSI (B8C9). The second
 * enum: those available per receiver. */
enum { NR_RSRP, NR_RSRP_LAST, NR_BEAM_RSRP, NR_RSRQ, NR_SINR, NR_CSINR, NR_BSINR, NR_RSSI, NR_LEVELS };
enum { NR_RX_RSRP, NR_RX_SINR, NR_RX_CSINR, NR_RX_RSSI, NR_RX_LEVELS };
/* Uplink channels whose power is logged, and the logs that carry it. */
enum { NR_PUSCH, NR_PUCCH, NR_SRS, NR_CHANNELS };
enum { BY_B884, BY_B8D2, NR_POWER_LOGS };

enum { DCI_LEVELS = 5, DCI_FORMATS = 4 };

/* One NR carrier over a window. */
struct nr_win {
    /* B887: DL transport blocks addressed to the phone, as for LTE; rx[i]: those received with i + 1 receivers
     * (rx[5]: six, the modem's "4x6"; it has no code for five) */
    long blocks, bytes, bytes_passed, mod[DL_MODS], rx[6];
    /* The bytes of every block of the carrier, whatever its RNTI, and of those that passed: the BLER is their share. */
    long decoded, decoded_passed;
    struct mean mcs, mcs_all, rbs, layers;
    /* B883: PUSCH blocks, retransmitted bytes among them, and one sample per block of the uplink values */
    long ul_blocks, ul_bytes, ul_repeat_bytes, ul_mod[UL_MODS];
    struct mean ul_rbs, ul_layers, ul_mcs;
    int ul_tx_mode;                   /* the last block's, code + 1; 0: none */
    /* Transmit power, dBm, per source log: B884, or B8D2 where the modem writes no B884. */
    struct mean sent[NR_POWER_LOGS][NR_CHANNELS];
    struct mean level[NR_LEVELS], level_rx[NR_RX_LEVELS][RX_CHAINS];
    int cqi, ri, have_csf;            /* B8A7: the last report */
    /* B885: the phone's own DCIs by aggregation level (1, 2, 4, 8, 16) and by format (0_0, 0_1, 1_0, 1_1). */
    long dci_level[DCI_LEVELS], dci_format[DCI_FORMATS];
};

/* What B887's blocks say of the cell a carrier is. bwp: the downlink bandwidth part of the last one (0 initial, 1-4
 * added by RRC; -1 unknown); it stands through seconds without blocks, as a part stays active until a DCI switches it. */
struct nr_tb_info { struct cell cell; int mhz, scs_khz, bwp; };

/* The uplink bandwidth part of a carrier's last PUSCH block (B883, in the X50's versions B885; numbered as bwp above),
 * and the cell it was sent on. */
struct nr_ul_bwp { struct cell cell; int known, id; };

/* An NR carrier, under the modem's own number for it. For NR the cell's channel is the SSB's. */
struct nr_carrier {
    struct nr_win win;
    struct seen seen;                 /* the cell it was last measured as */
    struct nr_tb_info tb;
    struct nr_ul_bwp ul_bwp;
    struct held held[NR_LEVELS], held_rx[NR_RX_LEVELS][RX_CHAINS];
    struct held held_sent[NR_CHANNELS];   /* last power of channels that are not sent continuously */
    long ll1_snr_at;                  /* when B8D8 / B8DD last gave SS-SINR; B97F's SNR then stays out (b97f_snr) */
    int beam_left_out;                /* the last B97F named the serving beam without listing it (b975 then has its level) */
};

/* A cell of B825's list, with the channels of its SSB (0 where the log does not say), its carrier and its uplink. */
struct nr_cell {
    int known, pci;
    uint32_t ssb_channel, dl_channel, ul_channel;
    int band, mhz, scs_khz, max_layers;
    int scg;                          /* in NR-DC's secondary cell group: B825's second list */
    int cc;                           /* the modem's own number for the cell in B825 */
    int scg_place;                    /* position in the secondary group's list (0 first); -1 in the master group */
    int initial;                      /* alone without an uplink (camped cell): no DL channel, width or layers of it */
};

/* Whether the configured cell is on a channel, given as SSB or carrier channel; and whether it is a given cell. */
static int nr_cell_on(const struct nr_cell *c, uint32_t channel) {
    return c->known && (c->ssb_channel == channel || c->dl_channel == channel);
}
static int nr_cell_is(const struct nr_cell *c, struct cell cell) { return c->pci == cell.pci && nr_cell_on(c, cell.channel); }
/* A configured cell's identity: by its SSB channel where known. */
static struct cell nr_cell_name(const struct nr_cell *c) {
    return (struct cell){ c->ssb_channel ? c->ssb_channel : c->dl_channel, c->pci };
}

/* A beam of a cell as B97F measured it, and a list of them. */
#define NR_NB_MAX 48
struct nr_beam { struct cell cell; int ssb; double rsrp, rsrq; };
struct beam_list { int n; struct nr_beam beam[NR_NB_MAX]; };

/* Connected-mode DRX (B890): the network's timers (retransmission timers in slots, the rest in ms), and the last record's
 * state and time. The awake share is of the records' own time, kept by "stats" windows: they come in batches, up to 32 a
 * log, so the newest window may hold none. The modem hands a batch over while it is awake, so the last record nearly
 * always says so (91 % of an X75's seconds where it was awake for 56 %): the state is looked up a little further back,
 * in the changes between awake and asleep. */
#define DRX_PARTS 5
#define DRX_CHANGES 64
struct nr_drx {
    long at;                          /* when a log with DRX configured last came; 0: none yet */
    int enabled;                      /* whether the last log had it configured */
    int on_ms, idle_ms, long_ms, short_ms, shorts, down_retx, up_retx;   /* -1: not told */
    int state;                        /* 0 off, 1 asleep, more: awake for one reason or another */
    uint32_t ticks;                   /* 1/8 ms */
    uint32_t lag;                     /* DRX_LAG_MIN … DRX_LAG_MAX */
    long heard;                       /* when the last log came */
    struct { uint32_t ticks; int awake; } change[DRX_CHANGES];
    int changes;                      /* how many since the count began; the newest DRX_CHANGES are kept */
    struct { double awake, all; } part[DRX_PARTS];   /* ticks; [0] is the current window */
};

/* The beam (SSB index) a cell is served on. */
#define NR_SB_MAX 8
struct serving_beam { struct seen seen; int ssb; };

/* ── A SIM ─────────────────────────────────────────────────────────────────────────────────────────────────── */

struct sim_state {
    long window_start;                /* when the window began: the last "stats" for this SIM */
    long last_log;                    /* when its last log came */

    struct lte_carrier lte[SLOTS];
    struct rrc_index rrc[SLOTS];
    /* What this modem's logs have shown: a B184 was read; B179 reports the SCells. */
    int ca_seen, scells_measured;
    struct ta lte_ta;
    struct lte_nb lte_nb[LTE_NB_MAX];
    struct cp_cell cp[CP_CELLS];
    struct ul_cp ul_cp;
    /* What the window's uplink was by B067, where B139 has less than half of it ([known]; lte_up_settle). */
    struct { int known; struct lte_grants bytes; } lte_up;
    struct lte_width lte_widths[LTE_WIDTHS_MAX];  /* the cells' widths where B184 gives none; the oldest is replaced */
    int lte_widths_next;

    struct nr_carrier nr[NR_SLOTS];
    struct ta nr_ta;
    struct nr_cell nr_cfg[NR_SLOTS];  /* replaced by every B825; empty: idle, or no NR; in idle maybe the camped cell */
    long nr_cfg_at;                   /* when the last B825 came; 0: none yet */
    int nr_rrc;                       /* the NR RRC state the last B825 named (NR_RRC_WORDS); 0: none known */
    int nr_mode;                      /* its connectivity mode: 1 NSA, 2 SA; 0: none known */
    int nr_prach_tenths;              /* the last NR preamble's power, tenths of a dBm (B884's or B8D2's PRACH block) */
    long nr_prach_at;                 /* when it came; 0: none yet */
    /* B823's PCell (its channel is the carrier's), its band and DL width (0: unknown), when it came. */
    struct { int known; struct cell cell; int band, mhz; long at; } nr_pcell;
    int dci_read;                     /* a B885 was read: the DCI shares are known, if only as "none" */
    struct nr_drx drx;
    struct serving_beam serving_beam[NR_SB_MAX];   /* outlives the window: idle cells measured once per paging cycle */
    /* The window's beams and serving beams (newest values of each), whether a measured list came in it, and the
     * list last reported; when the last measured list came and the gap before it. */
    struct beam_list beams, serving_beams, shown_beams;
    int beams_seen;
    long beams_at, beams_gap;

    /* Compact non-identifying NAS and CM service states (no TMSI, GUTI, PLMN, TAC or LAC). */
    struct {
        int has_emm, emm_state, emm_substate;
        int lte_lost;                 /* EMM has no LTE cell (lte_service) */
        int has_cm, cm_srv_status, cm_srv_domain;
    } nas;
    /* Passive LTE ESM bearer context (0xB0E5). */
    struct { int has, ctx_type, bid, state, rbid, has_qci, qci; long at; } esm_bearer;
};
static struct sim_state sims[SIMS];
/* The SIM being decoded or reported: with the extended header every log names its own (1 or 2); without it,
 * everything is the first SIM's. */
static int sim;
static struct sim_state *S = &sims[0];
static void sim_select(int index) { sim = index; S = &sims[index]; }
/* Whether the current log is NR-DC's secondary group's own (decode_locked: the SIM's subscription plus SCG_SUB). Its
 * carrier numbers are the group's, never the master group's (nr_log_carrier). */
static int nr_scg_log;

/* The configured cell that is this one; NULL: none. */
static const struct nr_cell *nr_config_of(struct cell cell) {
    for (const struct nr_cell *c = S->nr_cfg; c < S->nr_cfg + NR_SLOTS; c++)
        if (nr_cell_is(c, cell)) return c;
    return NULL;
}

/* The carrier a configured cell is: its place counted from the lowest number of the cells configured beside it. In NSA
 * an X53 numbers its NR leg 8 (after LTE's carriers) where its L1 logs call it carrier 0; where the lowest is 0 the
 * place is the cell's own number. NR-DC's secondary group keeps its slot. */
static int nr_cfg_carrier(const struct nr_cell *c) {
    int slot = (int)(c - S->nr_cfg);
    if (c->scg) return slot;
    int base = c->cc;
    for (const struct nr_cell *o = S->nr_cfg; o < S->nr_cfg + NR_SLOTS; o++)
        if (o->known && !o->scg && o->cc < base) base = o->cc;
    int place = c->cc - base;
    return place >= 0 && place < NR_SLOTS ? place : slot;
}

/* The carrier a cell is: the one last measured as it, else the configured cell's ([nr_cfg_carrier]); -1: neither. */
static int nr_carrier_of(struct cell cell) {
    long now = now_ms();
    for (int i = 0; i < NR_SLOTS; i++)
        if (fresh(S->nr[i].seen.at, now, LIVE_MS) && same_cell(S->nr[i].seen.cell, cell)) return i;
    const struct nr_cell *c = nr_config_of(cell);
    return c ? nr_cfg_carrier(c) : -1;
}

#endif
