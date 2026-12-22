/* The "stats" answer: one JSON line with a SIM's window, carrier by carrier, after which that SIM's window restarts.
 * The app reads the keys in the order written here. Part of efira-diagd.c. */
#ifndef DIAG_STATS_H
#define DIAG_STATS_H

/* Modulations in the order the logs count them; the downlink's start at QPSK. */
static const char *const MOD_NAMES[UL_MODS] = { "BPSK", "QPSK", "16QAM", "64QAM", "256QAM", "1024QAM" };
#define DL_MOD_NAMES (MOD_NAMES + UL_MODS - DL_MODS)
static const char *const TX_MODE_NAMES[] = { "SISO", "SMSL", "SMDL" };
/* Keys of a carrier's levels; per-receiver values go under the same key plus "_rx". */
static const char *const LTE_LEVEL_NAMES[LTE_LEVELS] = { "rsrp", "rsrq", "sinr" };
static const char *const NR_LEVEL_NAMES[NR_LEVELS] = { "rsrp", "rsrp_last", "beam_rsrp", "rsrq", "sinr", "csinr", "bsinr", "rssi" };
static const int NR_RX_LEVEL_OF[NR_RX_LEVELS] = { [NR_RX_RSRP] = NR_RSRP, [NR_RX_SINR] = NR_SINR, [NR_RX_CSINR] = NR_CSINR, [NR_RX_RSSI] = NR_RSSI };

/* ── Writing ───────────────────────────────────────────────────────────────────────────────────────────────── */

/* An answer's text as it grows. Past the buffer's end nothing is written but the length still counts, so an answer
 * that did not fit shows in its length. */
struct out { char *text; size_t cap, n; };

__attribute__((format(printf, 2, 3)))
static void put(struct out *o, const char *format, ...) {
    va_list args;
    va_start(args, format);
    int k = o->n < o->cap ? vsnprintf(o->text + o->n, o->cap - o->n, format, args) : vsnprintf(NULL, 0, format, args);
    va_end(args);
    if (k > 0) o->n += (size_t)k;
}

/* A number with `decimals` decimals; null when absent. */
static void put_number(struct out *o, const double *v, int decimals) {
    if (v) put(o, "%.*f", decimals, *v);
    else put(o, "null");
}

/* [1.50,null,2.25] */
static void put_numbers(struct out *o, const double *const *v, int n, int decimals) {
    for (int i = 0; i < n; i++) {
        put(o, i ? "," : "[");
        put_number(o, v[i], decimals);
    }
    put(o, "]");
}

/* [1,2,3] */
static void put_counts(struct out *o, const long *count, int n) {
    put(o, "[");
    for (int i = 0; i < n; i++) put(o, i ? ",%ld" : "%ld", count[i]);
    put(o, "]");
}

/* Index of the largest count, the first of equals; -1 when nothing was counted. */
static int most_counted(const long *count, int kinds) {
    int most = 0;
    for (int kind = 1; kind < kinds; kind++)
        if (count[kind] > count[most]) most = kind;
    return count[most] > 0 ? most : -1;
}

/* ,"mod":"64QAM","mods":[0,3,41,0,0]: the most counted kind (omitted when none was), and the counts under the same
 * key plus "s". */
static void put_used(struct out *o, const char *name, const long *count, int kinds, const char *const *kind_names) {
    int most = most_counted(count, kinds);
    if (most >= 0) put(o, ",\"%s\":\"%s\"", name, kind_names[most]);
    put(o, ",\"%ss\":", name);
    put_counts(o, count, kinds);
}

/* ,"name":12.34: a mean, if it has samples. */
static void put_mean(struct out *o, const char *name, struct mean m) {
    if (m.n) put(o, ",\"%s\":%.2f", name, m.sum / m.n);
}

/* ,"name":7.50: part of all in percent; omitted when all is 0. */
static void put_percent(struct out *o, const char *name, long part, long all) {
    if (all > 0) put(o, ",\"%s\":%.2f", name, 100.0 * part / all);
}

/* ,"name":-98.25: the window's mean, or the one held for this cell. */
static void put_level(struct out *o, const char *name, struct held *h, struct mean m, struct cell cell, long now) {
    const double *v = held_value(h, m, cell, now);
    if (v) put(o, ",\"%s\":%.2f", name, *v);
}

/* ,"name_rx":[a,b,null,null]: the same per receiver; omitted when no receiver has a value. NR keeps up to RX_CHAINS
 * receivers, writing four while none above the fourth has a value so 2Rx/4Rx lines keep their shape. */
static void put_level_rx(struct out *o, const char *name, struct held *h, const struct mean *m, int count,
                         struct cell cell, long now) {
    const double *v[RX_CHAINS];
    int any = 0, used = 0;
    for (int rx = 0; rx < count; rx++) {
        v[rx] = held_value(&h[rx], m[rx], cell, now);
        if (v[rx]) { any = 1; used = rx + 1; }
    }
    if (!any) return;
    int shown = count > 4 && used <= 4 ? 4 : count;
    put(o, ",\"%s_rx\":", name);
    put_numbers(o, v, shown, 2);
}

/* Mbit/s for `bytes` in `ms` milliseconds. */
static double mbps(double bytes, long ms) { return bytes * 8.0 / (ms * 1000.0); }

/* ── LTE ───────────────────────────────────────────────────────────────────────────────────────────────────── */

/* How a carrier slot is reported. */
struct lte_row {
    int live;                         /* measured recently: its cell is the measured one */
    int listed;                       /* B184's list names it, and agrees with the measurement if there is one */
    int show;
    struct cell cell;                 /* channel 0 and identity -1: not known */
    const struct ca_cell *entry;      /* the current list's entry for the cell: its band, bandwidth, state */
};

/* Strength of a slot's claim to a channel: the PCell and a slot that carried data in the window always keep theirs;
 * among the rest, a measurement in the window counts most, then being on the list. */
enum { CLAIM_KEPT = 4 };
static int lte_claim(const struct lte_row *row, int i) {
    const struct lte_win *w = &S->lte[i].win;
    if (i == 0 || w->blocks || w->ul_blocks) return CLAIM_KEPT;
    return 2 * (w->level[LTE_RSRP].n || w->filtered[LTE_RSRP].n) + row[i].listed;
}

/* Whether, of two slots naming one channel, [a] stays: the better claim, then the later measurement, then the lower
 * slot. */
static int lte_outranks(const struct lte_row *row, int a, int b) {
    int more = lte_claim(row, a) - lte_claim(row, b);
    long later = S->lte[a].seen.at - S->lte[b].seen.at;
    return more ? more > 0 : later ? later > 0 : a < b;
}

/* How a slot is reported, before comparing with other slots. A measurement says which cell a slot is, since it
 * follows handovers and changes without a new B184; the list adds band, bandwidth and state when it names the same
 * cell, and counts only while its PCell is the measured one (some modems send it on changes only, so it lags after a
 * handover). */
static struct lte_row lte_row_of(int i, long now) {
    const struct lte_carrier *c = &S->lte[i], *pcell = &S->lte[0];
    struct lte_row row;
    int pcell_live = fresh(pcell->seen.at, now, LIVE_MS);
    int list_current = !pcell_live || (pcell->listed.known && same_cell(pcell->listed.cell, pcell->seen.cell));
    /* An SCell slot still naming the PCell holds the cell from before the two swapped: it is no longer this
     * carrier. */
    int was_pcell = i > 0 && pcell_live && same_cell(c->seen.cell, pcell->seen.cell);
    row.live = !was_pcell && fresh(c->seen.at, now, HOLD_MS);
    /* The list outlives its cell (B184 even repeats it as service is lost): without service only a measurement names
     * one. A PCell still measured is in service whatever EMM says: where logs name no SIM, the loss may be the other
     * SIM's. */
    row.listed = c->listed.known && list_current
                 && (row.live ? same_cell(c->listed.cell, c->seen.cell) : pcell_live || !S->nas.lte_lost);
    row.cell = row.live ? c->seen.cell : row.listed ? c->listed.cell : (struct cell){ 0, -1 };
    /* The list numbers its SCells its own way (an entry has "ml_id" and "ll_id"; the slot is the second), which need
     * not match the carrier the cell's data and measurements come under (seen on an X55: the B3
     * carried data with neither band nor bandwidth). So the list's details for a cell come from whichever entry
     * names it. */
    row.entry = row.listed ? &c->listed : NULL;
    for (int other = 0; !row.entry && list_current && row.cell.pci >= 0 && other < SLOTS; other++) {
        const struct ca_cell *listed = &S->lte[other].listed;
        if (listed->known && same_cell(listed->cell, row.cell)) row.entry = listed;
    }
    /* Where the modem reports its SCells in B179, one not measured recently has been released, whatever an old list
     * says; elsewhere the list decides. */
    int configured = i > 0 && S->scells_measured ? !was_pcell && fresh(c->seen.at, now, SCELL_GONE_MS)
                                                 : row.live || (row.listed && (i == 0 || c->listed.state > 0));
    row.show = configured || c->win.blocks || c->win.ul_blocks || (i == 0 && S->lte_up.known) || c->win.demaps
               || c->win.level[LTE_RSRP].n;
    return row;
}

/* Whether a reported slot names a channel another reported slot has a better claim to. */
static int lte_outranked(const struct lte_row *row, int i) {
    if (!row[i].show || !row[i].cell.channel || lte_claim(row, i) == CLAIM_KEPT) return 0;
    for (int other = 0; other < SLOTS; other++)
        if (other != i && row[other].show && row[other].cell.channel == row[i].cell.channel && lte_outranks(row, other, i)) return 1;
    return 0;
}

/* Which slots to report. Each channel is served once: when an SCell moves to another slot, the old slot's last
 * measurement is still held and would report the carrier twice, so among slots naming one channel only the top-ranked
 * stays, plus those that always stay. Settled for all slots before any is dropped. */
static void lte_rows(struct lte_row *row, long now) {
    int gone[SLOTS];
    for (int i = 0; i < SLOTS; i++) row[i] = lte_row_of(i, now);
    for (int i = 0; i < SLOTS; i++) gone[i] = lte_outranked(row, i);
    for (int i = 0; i < SLOTS; i++) row[i].show &= !gone[i];
}

/* LTE carrier bandwidth in MHz by resource blocks. */
static const struct { int blocks; double mhz; } LTE_WIDTHS[6] = { { 6, 1.4 }, { 15, 3 }, { 25, 5 }, { 50, 10 }, { 75, 15 }, { 100, 20 } };
/* The transmission mode of a B126 transmission scheme; 0: none. Schemes 8-11 use ports 7-10: mode 9 (mode 8 is a
 * rare TDD mode). */
static const int TM_OF_SCHEME[16] = { 0, 1, 2, 3, 4, 5, 6, 7, 9, 9, 9, 9 };

/* The phone's channel reports: the window's mean CQI per codeword, the last precoding matrix and rank; without a
 * report in the window, the last one for a few seconds. A CQI of 0 is no level to average with the others (a carrier
 * reports it until it has measured), so it is the window's value only when no report said anything else. */
static void put_lte_csf(struct out *o, const struct lte_carrier *c, long now) {
    const struct lte_win *w = &c->win;
    struct csf last = { { -1, -1 }, -1, -1 };
    if (fresh(c->csf_at, now, CSF_HOLD_MS)) last = c->csf;
    int reported = w->cqi[0].n || w->cqi_out[0];
    for (int cw = 0; cw < 2; cw++) {
        /* the last report's CQI only while the window lacks the first codeword's: the two go together */
        if (w->cqi[cw].n) put(o, ",\"cqi%d\":%.1f", cw, w->cqi[cw].sum / w->cqi[cw].n);
        else if (w->cqi_out[cw]) put(o, ",\"cqi%d\":0.0", cw);
        else if (!reported && last.cqi[cw] >= 0) put(o, ",\"cqi%d\":%d", cw, last.cqi[cw]);
    }
    if (w->has_pmi || last.pmi >= 0) put(o, ",\"pmi\":%d", w->has_pmi ? w->pmi : last.pmi);
    if (w->has_ri || last.ri >= 0) put(o, ",\"ri\":%d", w->has_ri ? w->ri : last.ri);
}

/* The window's DL blocks beyond count and bytes: MCS, resource blocks, modulation, for all blocks and per
 * codeword where either may be missing (null). */
static void put_lte_blocks(struct out *o, const struct lte_win *w) {
    struct mean mcs = w->cw[0].mcs;
    long mods[DL_MODS];
    double mcs_cw[2];
    const double *mcs_of[2];
    int mod_cw[2];
    mean_join(&mcs, w->cw[1].mcs);
    for (int mod = 0; mod < DL_MODS; mod++) mods[mod] = w->cw[0].mod[mod] + w->cw[1].mod[mod];
    for (int cw = 0; cw < 2; cw++) {
        mcs_cw[cw] = w->cw[cw].mcs.n ? w->cw[cw].mcs.sum / w->cw[cw].mcs.n : 0;
        mcs_of[cw] = w->cw[cw].mcs.n ? &mcs_cw[cw] : NULL;      /* none without a fresh block (rank 1) */
        mod_cw[cw] = most_counted(w->cw[cw].mod, DL_MODS);
    }
    put_mean(o, "mcs", mcs);
    put(o, ",\"mcs_cw\":");
    put_numbers(o, mcs_of, 2, 2);
    put_mean(o, "mcs_all", w->mcs_all);
    put_mean(o, "rbs", w->rbs);
    if (w->dl_rep.n) {
        put(o, ",\"ce_mode\":\"%s\"", w->ce_mode[1] > w->ce_mode[0] ? "B" : "A");
        put_mean(o, "dl_rep", w->dl_rep);
        if (w->has_nb_idx) put(o, ",\"nb_idx\":%d", w->nb_idx);
    }
    put_used(o, "mod", mods, DL_MODS, DL_MOD_NAMES);
    if (mod_cw[0] < 0 && mod_cw[1] < 0) return;
    put(o, ",\"mod_cw\":[");
    for (int cw = 0; cw < 2; cw++) {
        if (cw) put(o, ",");
        if (mod_cw[cw] < 0) put(o, "null");
        else put(o, "\"%s\"", DL_MOD_NAMES[mod_cw[cw]]);
    }
    put(o, "]");
}

/* How the DL was sent per B126: the commonest rank with each rank's count, the transmission mode and the antennas.
 * The scheme is per grant (a mode 4 cell can fall back to transmit diversity), so the commonest one names the mode. */
static void put_lte_demapper(struct out *o, const struct lte_win *w) {
    int rank = most_counted(w->rank, 4), scheme = most_counted(w->scheme, 16);
    int mode = scheme < 0 ? 0 : TM_OF_SCHEME[scheme];
    if (rank >= 0) put(o, ",\"rank\":%d", rank + 1);
    put(o, ",\"ranks\":");
    put_counts(o, w->rank, 4);
    if (mode) put(o, ",\"tm\":%d", mode);
    if (w->tx) put(o, ",\"tx\":%d", w->tx);
    if (w->rx) put(o, ",\"rx\":%d", w->rx);
}

static void put_lte_carrier(struct out *o, int i, const struct lte_row *row, long now, long ms) {
    struct lte_carrier *c = &S->lte[i];
    const struct lte_win *w = &c->win;
    const struct cell cell = row->cell;
    put(o, "{\"slot\":%d", i);
    /* The PCell is always active; an SCell per the list, or without one, active if it carried data in the window,
     * else configured. */
    const struct ca_cell *entry = row->entry;
    if (row->live || row->listed)
        put(o, ",\"earfcn\":%u,\"pci\":%d,\"state\":%d", cell.channel, cell.pci, i == 0 ? 2 : entry ? entry->state : w->blocks > 0 ? 2 : 1);
    if (entry) put(o, ",\"band\":%d", entry->band);
    /* Bandwidth comes from B184 as a resource block count or as an index among the six; without it, the block count
     * B18F or B197 named for this cell. */
    int width = entry && entry->bw_raw >= 0 ? entry->bw_raw : -1;
    if (width < 0 && cell.pci >= 0 && lte_width_of(cell)) width = lte_width_of(cell);
    for (int k = 0; k < 6; k++)
        if (width == k || width == LTE_WIDTHS[k].blocks) put(o, ",\"bw\":%.1f", LTE_WIDTHS[k].mhz);
    /* B193's levels; B179's filtered ones when B193 measured nothing of this cell in the window. */
    int filtered = !w->level[LTE_RSRP].n && w->filtered[LTE_RSRP].n && same_cell(w->filtered_cell, cell);
    for (int kind = 0; kind < LTE_LEVELS; kind++)
        put_level(o, LTE_LEVEL_NAMES[kind], &c->held[kind], filtered && kind != LTE_SINR ? w->filtered[kind] : w->level[kind], cell, now);
    for (int kind = 0; kind < LTE_LEVELS; kind++)
        put_level_rx(o, LTE_LEVEL_NAMES[kind], c->held_rx[kind], w->level_rx[kind], LTE_RX_CHAINS, cell, now);
    /* counts of this cell's cyclic prefix in searches: [normal, extended] */
    const struct cp_cell *found = cell.pci < 0 ? NULL : ENTRY_OF(S->cp, cell);
    if (found) put(o, ",\"cp\":[%ld,%ld]", found->normal, found->extended);
    /* the UL cyclic prefix B164 last gave, for its PCell (the first one reported after it) */
    if (i == 0 && S->ul_cp.known && cell.pci >= 0) {
        if (!S->ul_cp.adopted) S->ul_cp = (struct ul_cp){ .known = 1, .extended = S->ul_cp.extended, .adopted = 1, .cell = cell };
        if (same_cell(S->ul_cp.cell, cell)) put(o, ",\"ul_ecp\":%s", S->ul_cp.extended ? "true" : "false");
    }
    /* the frame timing on receivers 0 and 1, in Ts */
    if (fresh(c->timed.at, now, HOLD_MS) && same_cell(c->timed.cell, cell)) put(o, ",\"ft\":[%u,%u]", c->timing[0], c->timing[1]);
    /* the PUSCH frequency hopping of the last uplink records, and the antennas the last PUSCH went out on */
    if (fresh(c->hop.at, now, HOLD_MS)) put(o, ",\"ul_hop\":%d", c->hop.value);
    if (fresh(c->ul_antennas.at, now, HOLD_MS) && c->ul_antennas.value > 0) put(o, ",\"ul_ant\":%d", c->ul_antennas.value);
    put_lte_csf(o, c, now);

    put(o, ",\"tb\":%ld,\"mbps\":%.3f,\"mbps_sched\":%.3f", w->blocks, mbps(w->bytes_passed, ms), mbps(w->cw[0].bytes + w->cw[1].bytes, ms));
    if (w->blocks > 0) put(o, ",\"mbps_cw\":[%.3f,%.3f]", mbps(w->cw[0].bytes, ms), mbps(w->cw[1].bytes, ms));
    /* B067 names no carrier: the SIM's whole uplink stands on the PCell. The few blocks of B139 are then no measure of
     * the window, nor are B16D's, which nothing here shows to be whole. */
    const int counted = S->lte_up.known;
    if (counted && i == 0) put(o, ",\"ul_mbps\":%.3f", mbps(S->lte_up.bytes.granted, ms));
    else if (!counted && w->ul_blocks > 0) put(o, ",\"ul_mbps\":%.3f", mbps(w->ul_bytes, ms));
    if (!counted) {
        put_mean(o, "ul_rbs", w->ul_rbs);
        if (w->ul_rbs.n) put_used(o, "ul_mod", w->ul_mod, UL_MODS, MOD_NAMES);
        put_mean(o, "ul_mcs", w->ul_mcs);
    }
    put_mean(o, "ul_pwr", w->pusch_power);
    put_mean(o, "ul_pucch", w->pucch_power);
    if (!counted) put_percent(o, "ul_bler", w->pusch_repeats, w->pusch);
    put_percent(o, "bler", w->failed, w->decoded);
    if (w->blocks > 0) put_lte_blocks(o, w);
    put_mean(o, "layers", w->layers);
    if (w->demaps > 0) put_lte_demapper(o, w);
    put(o, "}");
}

/* ── NR ────────────────────────────────────────────────────────────────────────────────────────────────────── */

/* How a carrier is reported: whether it was measured recently as a cell, and the configured cell it is. */
struct nr_row { int live; const struct nr_cell *cfg; };

/* Whether RRC released a carrier: a configuration (B825) came after its last measurement without that cell (an SCell
 * released, or the connection or the leg beside LTE ended: an empty one). Its last measurement is then no longer held
 * (held HOLD_MS, a released n28 SCell would still be reported for 5 s after every RRC Release). Not NR's lone PCell
 * (carrier 0, serving cell index 0): after release the phone camps on it, measured once per paging cycle. Beside a
 * measured LTE cell NR has no such cell. */
static int nr_released(const struct nr_carrier *carrier, long now) {
    if (!S->nr_cfg_at || carrier->seen.at > S->nr_cfg_at || nr_config_of(carrier->seen.cell)) return 0;
    return carrier != &S->nr[0] || fresh(S->lte[0].seen.at, now, LIVE_MS);
}

/* Whether a carrier is reported as the cell it was last measured as: recently, with no other carrier measured as the
 * same cell since, and not released by RRC (nr_released). After a reconfiguration a cell's old carrier can linger
 * while the new one already reports it: the fresher stays. */
static int nr_measured(const struct nr_carrier *carrier, long now) {
    for (const struct nr_carrier *other = S->nr; other < S->nr + NR_SLOTS; other++)
        if (fresh(other->seen.at, now, HOLD_MS) && other->seen.at > carrier->seen.at && same_cell(other->seen.cell, carrier->seen.cell)) return 0;
    return fresh(carrier->seen.at, now, HOLD_MS) && !nr_released(carrier, now);
}

/* Whether the carriers are what is left of a leg beside LTE whose anchor is lost: the modem keeps its last configuration
 * as connected until the next one, and alone it would pass for SA. A carrier still measured is no leftover: the phone
 * went on to NR alone and the configuration that says so has not come yet. */
static int nr_leg_lost(long now) {
    if (S->nr_mode != 1 || !S->nas.lte_lost || fresh(S->lte[0].seen.at, now, HOLD_MS)) return 0;
    for (const struct nr_carrier *carrier = S->nr; carrier < S->nr + NR_SLOTS; carrier++)
        if (fresh(carrier->seen.at, now, LIVE_MS)) return 0;
    return 1;
}

/* The reported PCell (NSA: PSCell); -1: not known. B823 names it, but the modem writes it on SA cells: beside LTE its
 * last word is the cell NR served alone on before, and the leg may have that cell as an SCell. So a configuration that
 * came later goes first, where only one of its cells has an uplink: the SpCell always has one. With several (uplink
 * CA) or none B823 decides, beside LTE only if it came last. */
static int nr_pcell_row(const struct nr_row *row) {
    int named = -1, up = -1, ups = 0;
    for (int i = 0; i < NR_SLOTS; i++) {
        const struct nr_cell *cfg = row[i].cfg;
        if (cfg && !cfg->scg && nr_valid_channel(cfg->ul_channel)) up = i, ups++;
        if (named >= 0 || !S->nr_pcell.known) continue;
        if ((cfg && nr_cell_is(cfg, S->nr_pcell.cell)) || (row[i].live && same_cell(S->nr[i].seen.cell, S->nr_pcell.cell))) named = i;
    }
    if (named >= 0 && S->nr_pcell.at > S->nr_cfg_at) return named;
    if (ups == 1) return up;
    return S->nr_mode == 1 ? -1 : named;
}

/* The carriers to report, by the modem's carrier number, and which is the PCell (-1: not known). B825
 * numbers its cells its own way, and the number changes when an SCell is replaced while the carrier stays: its cells
 * are matched to measured carriers by identity, and one no measured carrier matches stands under its own number. */
static int nr_rows(struct nr_row *row, long now) {
    memset(row, 0, NR_SLOTS * sizeof *row);
    if (nr_leg_lost(now)) return -1;
    for (int i = 0; i < NR_SLOTS; i++) {
        row[i].live = nr_measured(&S->nr[i], now);
        row[i].cfg = row[i].live ? nr_config_of(S->nr[i].seen.cell) : NULL;
    }
    for (const struct nr_cell *cell = S->nr_cfg; cell < S->nr_cfg + NR_SLOTS; cell++) {
        struct nr_row *own = &row[cell - S->nr_cfg];
        int claimed = own->live || !cell->known;
        for (int i = 0; i < NR_SLOTS; i++) claimed |= row[i].cfg == cell;
        if (!claimed) own->cfg = cell;
    }
    return nr_pcell_row(row);
}

/* A reported carrier's identity: as measured, else as configured. */
static struct cell nr_row_cell(const struct nr_row *row, int i) {
    return row[i].live ? S->nr[i].seen.cell : nr_cell_name(row[i].cfg);
}

/* The first carrier reported as measured; -1: none. */
static int nr_first_measured(const struct nr_row *row) {
    int i = 0;
    while (i < NR_SLOTS && !row[i].live) i++;
    return i < NR_SLOTS ? i : -1;
}

/* A carrier's transmit power on a channel: B884's, else B8D2's. */
static struct mean nr_sent(const struct nr_win *w, int channel) {
    return w->sent[w->sent[BY_B884][channel].n ? BY_B884 : BY_B8D2][channel];
}

/* Whether an NR band is unpaired (TS 38.101-1 table 5.2-1, 38.101-2 5.2-1). */
static int nr_tdd_band(int band) {
    static const int UNPAIRED[] = { 34, 38, 39, 40, 41, 46, 47, 48, 50, 51, 53, 54, 77, 78, 79, 90, 96, 101, 102, 104 };
    for (size_t i = 0; i < sizeof UNPAIRED / sizeof UNPAIRED[0]; i++)
        if (UNPAIRED[i] == band) return 1;
    return band >= 257;
}

/* The active downlink bandwidth part; -1: not known. B887 names it from 3.11 on. Before that the uplink's tells it in
 * TDD, where the two parts of one number are switched together (TS 38.213, 12); in FDD each is switched by itself.
 * When a log starts mid-session without B825/B823, `band` is 0; from 3 GHz up (NR-ARFCN >= 600000) every 3GPP NR band
 * (n48, n77, n78, n79, n46, n47, n96, n102, n104 and all FR2) is unpaired TDD. */
static int nr_bwp(const struct nr_carrier *carrier, int by_blocks, struct cell cell, int band) {
    if (by_blocks && carrier->tb.bwp >= 0) return carrier->tb.bwp;
    const struct nr_ul_bwp *up = &carrier->ul_bwp;
    int unpaired = band ? nr_tdd_band(band) : cell.channel >= 600000;
    return up->known && unpaired && same_cell(up->cell, cell) ? up->id : -1;
}

/* How NR serves by the last configuration: "NSA", "SA", or "left": an SA one, but the serving LTE cell was measured since
 * anything came from NR; NULL before any. Both technologies' carriers stand in the statistics for some seconds after the
 * phone has changed over, and only one of them is measured on. */
static const char *nr_mode(void) {
    if (S->nr_mode == 1) return "NSA";
    if (S->nr_mode != 2) return NULL;
    long at = S->nr_cfg_at;
    for (const struct nr_carrier *c = S->nr; c < S->nr + NR_SLOTS; c++)
        if (c->seen.at > at) at = c->seen.at;
    return S->lte[0].seen.at > at ? "left" : "SA";
}

static void put_nr_carrier(struct out *o, int i, const struct nr_row *row, int pcell, long now, long ms) {
    struct nr_carrier *carrier = &S->nr[i];
    const struct nr_win *w = &carrier->win;
    const struct nr_cell *c = row[i].cfg;
    const struct nr_tb_info *tb = &carrier->tb;
    const struct cell cell = nr_row_cell(row, i);
    /* "pcell" only when it is known; otherwise the app decides. */
    put(o, "{\"cc\":%d,\"pcell\":%s,\"pci\":%d,\"arfcn\":%u", i, pcell < 0 ? "null" : pcell == i ? "true" : "false", cell.pci, cell.channel);
    /* Band: the configuration's, else for the PCell the one B823 named. Bandwidth and subcarrier spacing: the
     * configuration's too, else from the carrier's blocks if they are of this cell (for a carrier that is not
     * configured as far as the helper saw, and for the spacing the oldest configurations lack). A cell listed alone
     * without an uplink (initial) counts as not configured for the width, the DL channel and the layers. */
    const struct nr_cell *cfg = c && !c->initial ? c : NULL;
    int named = pcell == i && (c ? nr_cell_is(c, S->nr_pcell.cell) : same_cell(cell, S->nr_pcell.cell));
    int band = c && c->band ? c->band : named ? S->nr_pcell.band : 0;
    int by_blocks = c ? nr_cell_is(c, tb->cell) : same_cell(tb->cell, cell);
    int mhz = cfg ? cfg->mhz : by_blocks ? tb->mhz : 0, scs = c && c->scs_khz ? c->scs_khz : by_blocks ? tb->scs_khz : 0;
    /* In idle there may be neither a configuration nor a block. B823 names only the serving cell. */
    if (!mhz && pcell == i && same_cell(cell, S->nr_pcell.cell)) mhz = S->nr_pcell.mhz;
    if (cfg) put(o, ",\"dl_arfcn\":%u", cfg->dl_channel);
    if (c || band) put(o, ",\"band\":%d", band);
    if (c && c->ul_channel && c->ul_channel < 3279166) put(o, ",\"ul_arfcn\":%u", c->ul_channel);
    if (mhz) put(o, ",\"bw\":%d", mhz);
    if (scs) put(o, ",\"scs\":%d", scs);
    int bwp = nr_bwp(carrier, by_blocks, cell, band);
    if (bwp >= 0) put(o, ",\"bwp\":%d", bwp);
    if (cfg && cfg->max_layers) put(o, ",\"max_layers\":%d", cfg->max_layers);
    if (c && c->scg) put(o, ",\"scg\":true");
    for (int kind = 0; kind < NR_LEVELS; kind++) put_level(o, NR_LEVEL_NAMES[kind], &carrier->held[kind], w->level[kind], cell, now);
    for (int kind = 0; kind < NR_RX_LEVELS; kind++)
        put_level_rx(o, NR_LEVEL_NAMES[NR_RX_LEVEL_OF[kind]], carrier->held_rx[kind], w->level_rx[kind], RX_CHAINS, cell, now);
    /* the SSB beam the cell is served on */
    int ssb = nr_serving_ssb(cell, now);
    if (ssb >= 0) put(o, ",\"ssb\":%d", ssb);
    if (w->have_csf) put(o, ",\"cqi\":%d,\"ri\":%d", w->cqi, w->ri);

    put(o, ",\"tb\":%ld,\"mbps\":%.3f,\"mbps_sched\":%.3f", w->blocks, mbps(w->bytes_passed, ms), mbps(w->bytes, ms));
    if (w->ul_blocks > 0) put(o, ",\"ul_mbps\":%.3f,\"ul_tb\":%ld", mbps(w->ul_bytes, ms), w->ul_blocks);
    put_mean(o, "ul_rbs", w->ul_rbs);
    put_mean(o, "ul_layers", w->ul_layers);
    put_mean(o, "ul_mcs", w->ul_mcs);
    if (w->ul_blocks > 0) put_used(o, "ul_mod", w->ul_mod, UL_MODS, MOD_NAMES);
    if (w->ul_tx_mode) put(o, ",\"ul_tx_mode\":\"%s\"", TX_MODE_NAMES[w->ul_tx_mode - 1]);
    put_mean(o, "ul_pwr", nr_sent(w, NR_PUSCH));
    /* The last PUCCH and SRS power are held like levels: a busy uplink carries acknowledgements in its PUSCH, so
     * seconds pass without a PUCCH, and SRS is sent only now and then. */
    put_level(o, "ul_pucch", &carrier->held_sent[NR_PUCCH], nr_sent(w, NR_PUCCH), cell, now);
    put_level(o, "ul_srs", &carrier->held_sent[NR_SRS], nr_sent(w, NR_SRS), cell, now);
    put_percent(o, "ul_bler", w->ul_repeat_bytes, w->ul_bytes);
    put_percent(o, "bler", w->decoded - w->decoded_passed, w->decoded);
    if (w->blocks > 0) {
        int receivers = most_counted(w->rx, 6);
        put_mean(o, "mcs", w->mcs);
        put_mean(o, "mcs_all", w->mcs_all);
        put_mean(o, "rbs", w->rbs);
        put_mean(o, "layers", w->layers);
        put_used(o, "mod", w->mod, DL_MODS, DL_MOD_NAMES);
        if (receivers >= 0) put(o, ",\"rx\":%d", receivers + 1);
    }
    /* From the first B885 on in every line, so the rows it fills stay through seconds without a DCI. */
    if (S->dci_read) {
        put(o, ",\"al\":");
        put_counts(o, w->dci_level, DCI_LEVELS);
        put(o, ",\"dci\":");
        put_counts(o, w->dci_format, DCI_FORMATS);
    }
    put(o, "}");
}

/* Whether DRX is told: configured by the last log, or a moment ago (a handover takes it off and sets it again), and the
 * phone is still connected on NR as far as B825 said (older modems log no end of DRX when the connection is released). */
static int nr_drx_shown(long now) {
    const struct nr_drx *drx = &S->drx;
    if (!fresh(drx->at, now, drx->enabled ? DRX_QUIET_MS : HOLD_MS)) return 0;
    if (!S->nr_cfg_at) return 1;
    int cells = 0;
    for (int i = 0; i < NR_SLOTS; i++) cells += S->nr_cfg[i].known;
    return cells > 0 && (!S->nr_rrc || S->nr_rrc == 1);
}

/* Whether the phone was listening [lag] before the modem's present time, as reckoned from the last log. */
static int nr_drx_awake(const struct nr_drx *drx, long now) {
    const uint32_t then = drx->ticks + (uint32_t)((now - drx->heard) * 8) - drx->lag;
    const int oldest = drx->changes > DRX_CHANGES ? drx->changes - DRX_CHANGES : 0;
    if (!drx->changes) return drx->state != 1;
    for (int i = drx->changes - 1; i >= oldest; i--)
        if ((int32_t)(then - drx->change[i % DRX_CHANGES].ticks) >= 0) return drx->change[i % DRX_CHANGES].awake;
    /* Before all of them: the other state where older changes were dropped, else the first one known. */
    return drx->change[oldest % DRX_CHANGES].awake != (oldest > 0);
}

/* ,"drx":{"active":true,"awake":67.1,"t":{"on":10,"idle":200,"long":80,"rtx_dl":8,"rtx_ul":16}} */
static void put_nr_drx(struct out *o, long now) {
    const struct nr_drx *drx = &S->drx;
    if (!nr_drx_shown(now)) return;
    const struct { const char *name; int value; } timers[] = {
        { "on", drx->on_ms }, { "idle", drx->idle_ms }, { "long", drx->long_ms }, { "short", drx->short_ms },
        { "shorts", drx->shorts }, { "rtx_dl", drx->down_retx }, { "rtx_ul", drx->up_retx },
    };
    double awake = 0, all = 0;
    for (int i = 0; i < DRX_PARTS; i++) {
        awake += drx->part[i].awake;
        all += drx->part[i].all;
    }
    put(o, ",\"drx\":{\"active\":%s", nr_drx_awake(drx, now) ? "true" : "false");
    if (all >= DRX_SHARE_TICKS) put(o, ",\"awake\":%.1f", 100.0 * awake / all);
    put(o, ",\"t\":{");
    for (size_t i = 0, told = 0; i < sizeof timers / sizeof timers[0]; i++)
        if (timers[i].value >= 0) put(o, "%s\"%s\":%d", told++ ? "," : "", timers[i].name, timers[i].value);
    put(o, "}}");
}

/* How long the last list stands: twice the interval between the last two lists, within NB_HOLD_MIN_MS … HOLD_MS
 * (HOLD_MS before there are two). A fixed HOLD_MS would keep NR cells that LTE measures only occasionally in the list
 * for 5 s after the measuring. */
static long nr_beams_hold(void) {
    long hold = 2 * S->beams_gap;
    return !S->beams_gap || hold > HOLD_MS ? HOLD_MS : hold < NB_HOLD_MIN_MS ? NB_HOLD_MIN_MS : hold;
}

/* Neighbour beams as [channel, PCI, SSB, RSRP, RSRQ], strongest first: the window's beams minus the serving ones,
 * rebuilt whenever a measured list came in the window, else the last list while it stands (nr_beams_hold). */
static void put_nr_beams(struct out *o, int silent, long now) {
    struct beam_list *shown = &S->shown_beams;
    if (S->beams_seen) {
        shown->n = 0;
        for (const struct nr_beam *b = S->beams.beam; b < S->beams.beam + S->beams.n; b++) {
            if (beam_in(&S->serving_beams, b->cell, b->ssb)) continue;
            struct nr_beam *place = &shown->beam[shown->n++];
            for (; place > shown->beam && place[-1].rsrp < b->rsrp; place--) place[0] = place[-1];
            *place = *b;
        }
    }
    if (silent || !fresh(S->beams_at, now, S->beams_seen ? HOLD_MS : nr_beams_hold())) return;
    put(o, ",\"nr_nb\":[");
    for (const struct nr_beam *b = shown->beam; b < shown->beam + shown->n; b++)
        put(o, "%s[%u,%d,%d,%.2f,%.2f]", b > shown->beam ? "," : "", b->cell.channel, b->cell.pci, b->ssb, b->rsrp, b->rsrq);
    put(o, "]");
}

/* ── The rest of the answer ────────────────────────────────────────────────────────────────────────────────── */

/* The neighbours measured in the last seconds (B193, and B192, B195 in a raw log): [EARFCN, PCI, RSRP, RSRQ, SNR], null where none. */
static void put_lte_neighbours(struct out *o, long now) {
    int listed = 0;
    for (const struct lte_nb *nb = S->lte_nb; nb < S->lte_nb + LTE_NB_MAX; nb++) {
        if (!nb->seen.at || now - nb->seen.at > nb->hold_ms) continue;
        put(o, "%s[%u,%d,%.1f,", listed++ ? "," : ",\"lte_nb\":[", nb->seen.cell.channel, nb->seen.cell.pci, nb->rsrp);
        put_number(o, nb->have_rsrq ? &nb->rsrq : NULL, 1);
        put(o, ",");
        put_number(o, nb->have_sinr ? &nb->sinr : NULL, 1);
        put(o, "]");
    }
    if (listed) put(o, "]");
}

/* Throughput by layer over the window, Mbit/s, [LTE, NR] each: MAC down/up from the transport blocks (passed ones
 * down, new ones up: retransmissions left out), RLC and PDCP from their counters; null where unknown. */
static void put_layers(struct out *o, long ms) {
    /* The counters of layer_stats.h behind RLC down, RLC up, PDCP down, PDCP up; -1: not read (LTE's PDCP UL,
     * 0xB0B4). */
    static const int COUNTED[2][4] = {
        { LAYER_LTE_RLC_DL, LAYER_LTE_RLC_UL, LAYER_LTE_PDCP_DL, -1 },
        { LAYER_NR_RLC_DL, LAYER_NR_RLC_UL, LAYER_NR_PDCP_DL, LAYER_NR_PDCP_UL },
    };
    /* Per technology, down and up: transport blocks of all carriers and the bytes that count. */
    long blocks[2][2] = { { 0 } };
    double mac[2][2] = { { 0 } }, megabits = 8.0 / (ms * 1000.0);
    for (const struct lte_carrier *c = S->lte; c < S->lte + SLOTS; c++) {
        /* LTE UL blocks do not mark retransmissions: B16D's retransmission share is subtracted. */
        double fresh_share = c->win.pusch > 0 ? 1.0 - (double)c->win.pusch_repeats / c->win.pusch : 1.0;
        blocks[0][0] += c->win.blocks;
        blocks[0][1] += c->win.ul_blocks;
        mac[0][0] += c->win.bytes_passed;
        mac[0][1] += c->win.ul_bytes * fresh_share;
    }
    if (S->lte_up.known) {
        blocks[0][1] = 1;
        mac[0][1] = S->lte_up.bytes.used;
    }
    for (const struct nr_carrier *c = S->nr; c < S->nr + NR_SLOTS; c++) {
        blocks[1][0] += c->win.blocks;
        blocks[1][1] += c->win.ul_blocks;
        mac[1][0] += c->win.bytes_passed;
        mac[1][1] += c->win.ul_bytes - c->win.ul_repeat_bytes;
    }
    for (int tech = 0; tech < 2; tech++) {
        double v[6];
        const double *known[6] = { NULL, NULL, NULL, NULL, NULL, NULL };
        for (int way = 0; way < 2; way++) {
            if (!blocks[tech][way]) continue;
            v[way] = mac[tech][way] * megabits;
            known[way] = &v[way];
        }
        for (int k = 0; k < 4; k++) {
            int counter = COUNTED[tech][k];
            if (counter < 0 || !layer_seen_s[sim][counter]) continue;
            v[2 + k] = layer_bytes_s[sim][counter] * megabits;
            known[2 + k] = &v[2 + k];
        }
        put(o, tech ? ",\"nr\":" : ",\"layers\":{\"lte\":");
        put_numbers(o, known, 6, 3);
    }
    put(o, "}");
}

/* Restarts the SIM's window. */
static void window_restart(long now) {
    for (int i = 0; i < SLOTS; i++) memset(&S->lte[i].win, 0, sizeof S->lte[i].win);
    for (int i = 0; i < NR_SLOTS; i++) memset(&S->nr[i].win, 0, sizeof S->nr[i].win);
    S->beams.n = 0;
    S->serving_beams.n = 0;
    S->beams_seen = 0;
    S->lte_up.known = 0;
    memmove(&S->drx.part[1], &S->drx.part[0], (DRX_PARTS - 1) * sizeof S->drx.part[0]);
    memset(&S->drx.part[0], 0, sizeof S->drx.part[0]);
    memset(layer_bytes_s[sim], 0, sizeof layer_bytes_s[sim]);
    memset(layer_seen_s[sim], 0, sizeof layer_seen_s[sim]);
    S->window_start = now;
}

/* Writes the answer for a SIM (1 or 2; anything else means the first) and restarts its window; the other SIM's keeps
 * counting, so the app can ask for both every round. Returns the line's length, or -1 if it did not fit. */
static int write_stats(char *text, size_t cap, int for_sim) {
    struct out o = { text, cap, 0 };
    struct lte_row lte[SLOTS];
    struct nr_row nr[NR_SLOTS];
    const int sip_on = sip_cap_is_active();
    pthread_mutex_lock(&lock);
    sim_select(for_sim > 1 && for_sim <= SIMS ? for_sim - 1 : 0);
    const long now = now_ms(), ms = now > S->window_start ? now - S->window_start : 1;
    /* An off or out-of-service SIM reports no carriers: its tables hold stale data. */
    const int silent = !S->last_log || now - S->last_log > SILENT_MS;
    put(&o, "{\"ok\":true,\"version\":\"%s\",\"lib\":\"%s\",\"ms\":%ld,\"logs\":%ld,\"events\":%ld,\"sim\":%d,\"sim_tags\":%s,\"ca_known\":%s,",
        HELPER_VERSION, lib_route, ms, n_logs, n_events, sim + 1, sim_tags ? "true" : "false", S->ca_seen ? "true" : "false");
    /* time since anything came, and how often the subscription was resent */
    put(&o, "\"quiet\":%ld,\"asked\":%ld,", now - heard_ms, n_asked);
    /* how logs arrive: the MD stream's state and its logs by SIM byte (none, 1, 2, 0 or less, more), each DCI
     * client's logs without and with the subscription header, and the GSM stack's DSDS twins among them */
    put(&o, "\"dsds_logs\":%u,", dsds_logs);
    /* the route to the modem: "dci", or "md" (the helper's own memory-device session, no DCI client; why: dci_off),
     * and where that session is: the kernel's node or the vendor's router */
    put(&o, "\"route\":\"%s\",\"md_dev\":\"%s\",", md_only ? "md" : "dci", md_dev);
    /* whether the modem has joined the kernel's DIAG driver ("joined", "absent", "unknown"; efira-diagd.c
     * modem_probe), with the probe's answers per file system subsystem and the driver's DCI list per processor */
    put(&o, "\"modem_diag\":\"%s\",\"probe\":[%d,%d],\"dci_modem\":[%d,%d],", modem_diag_word(), probe_said[0], probe_said[1],
        probe_dci[0], probe_dci[1]);
    char beside[512];
    if (second_json(beside, sizeof beside)) put(&o, "%s", beside);
    if (md_only) put(&o, "\"dci_off\":\"%s\",\"md_events\":%ld,\"md_cmds\":[%ld,%ld],", logs_off, md_events_in, md_asked_n_total, md_answered_n);
    put(&o, "\"md_mode\":\"%s\",\"md_want\":%d,\"md\":\"%s\",\"md_logs\":[%ld,%ld,%ld,%ld,%ld],\"md_told\":%ld,\"md_lost\":%ld,\"dci_logs\":[[%ld,%ld],[%ld,%ld]],\"carriers\":[",
        md_mode, md_want, md_state, md_subs[0], md_subs[1], md_subs[2], md_subs[3], md_subs[4], md_kicks, md_lost, dci_logs[0][0], dci_logs[0][1], dci_logs[1][0], dci_logs[1][1]);

    lte_rows(lte, now);
    for (int i = 0, shown = 0; i < SLOTS; i++) {
        if (silent || !lte[i].show) continue;
        if (shown++) put(&o, ",");
        put_lte_carrier(&o, i, &lte[i], now, ms);
    }
    const int pcell = nr_rows(nr, now);
    /* A timing advance is reported only while its cell is the PCell. For LTE that is the first slot's measured cell;
     * for NR the PCell where it is known, else the first measured carrier, which is the PCell when there is one
     * carrier. */
    const struct seen *lte_pcell = &S->lte[0].seen;
    int nr_ta_carrier = pcell < 0 ? nr_first_measured(nr) : pcell;
    /* A leg's first configuration may lack its SSB: until then, or until it is measured, it is not known which cell. */
    if (nr_ta_carrier >= 0 && !nr[nr_ta_carrier].live && !nr[nr_ta_carrier].cfg->ssb_channel) nr_ta_carrier = -1;
    const struct cell nr_ta_cell = nr_ta_carrier < 0 ? (struct cell){ 0, -1 } : nr_row_cell(nr, nr_ta_carrier);
    const int lte_ta = ta_shown(&S->lte_ta, fresh(lte_pcell->at, now, HOLD_MS) ? &lte_pcell->cell : NULL, now);
    const int nr_ta = ta_shown(&S->nr_ta, nr_ta_carrier < 0 ? NULL : &nr_ta_cell, now);
    put(&o, "],\"nr\":[");
    for (int i = 0, shown = 0; i < NR_SLOTS; i++) {
        if (silent || (!nr[i].live && !nr[i].cfg)) continue;
        if (shown++) put(&o, ",");
        put_nr_carrier(&o, i, nr, pcell, now, ms);
    }
    put(&o, "]");
    put_nr_beams(&o, silent, now);
    if (!silent) {
        put_lte_neighbours(&o, now);
        put_layers(&o, ms);
        /* LTE's uplink by B067: its blocks' figures are unknown, not absent for want of traffic */
        if (S->lte_up.known) put(&o, ",\"lte_ul_part\":true");
        if (lte_ta) put(&o, ",\"lte_ta\":%d", S->lte_ta.value);
        if (nr_ta) put(&o, ",\"nr_ta\":%d", S->nr_ta.value);
        if (S->nr_rrc) put(&o, ",\"nr_rrc\":\"%s\"", NR_RRC_WORDS[S->nr_rrc]);
        const char *mode = nr_mode();
        if (mode) put(&o, ",\"nr_mode\":\"%s\"", mode);
        put_nr_drx(&o, now);
        /* The last NR preamble's power, held until the next access */
        if (S->nr_prach_at) put(&o, ",\"nr_prach\":%.1f", S->nr_prach_tenths / 10.0);
        if (S->nas.has_emm || S->nas.has_cm) {
            int ns = 0;
            put(&o, ",\"nas\":{");
            if (S->nas.has_emm) put(&o, "%s\"emm\":%d,\"emm_sub\":%d", ns++ ? "," : "", S->nas.emm_state, S->nas.emm_substate);
            if (S->nas.has_cm) put(&o, "%s\"cm_srv\":%d,\"cm_dom\":%d", ns++ ? "," : "", S->nas.cm_srv_status, S->nas.cm_srv_domain);
            put(&o, "}");
        }
        if (S->esm_bearer.has && fresh(S->esm_bearer.at, now, HOLD_MS)) {
            put(&o, ",\"esm\":{\"type\":%d,\"bid\":%d,\"st\":%d,\"rbid\":%d", S->esm_bearer.ctx_type, S->esm_bearer.bid, S->esm_bearer.state, S->esm_bearer.rbid);
            if (S->esm_bearer.has_qci) put(&o, ",\"qci\":%d", S->esm_bearer.qci);
            put(&o, "}");
        }
    }
    if (o.n < cap) o.n += gprs_put(text + o.n, cap - o.n, now, ms);
    if (o.n < cap) o.n += gsm_put(text + o.n, cap - o.n, now);
    if (o.n < cap) o.n += wcdma_put(text + o.n, cap - o.n, now, ms);
    if (o.n < cap) o.n += nbiot_put(text + o.n, cap - o.n, now, ms);
    if (o.n < cap) o.n += cdma_put(text + o.n, cap - o.n, now);
    if (o.n < cap) o.n += evdo_put(text + o.n, cap - o.n, now);
    if (!silent && o.n < cap) o.n += rtp_put(text + o.n, cap - o.n, ms);
    put(&o, ",\"subs\":[%ld,%ld,%ld,%ld]", sub_counts[0], sub_counts[1], sub_counts[2], sub_counts[3]);
    if (sip_on) put(&o, ",\"sip_cap\":true");
    for (int i = 0; i < SUB_LOGS && sub_logs[i].n; i++)
        put(&o, "%s[%d,\"%04X\",%ld]", i ? "," : ",\"sub_logs\":[", sub_logs[i].sub, sub_logs[i].code, sub_logs[i].n);
    if (sub_logs[0].n) put(&o, "]");
    put(&o, "}\n");
    window_restart(now);
    pthread_mutex_unlock(&lock);
    return o.n < cap ? (int)o.n : -1;
}

#endif
