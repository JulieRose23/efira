/*
 * nrdc_test.c: the NR-DC secondary cell group (B825's second list), carrier numbers past eight, and logs under a
 * subscription that is no SIM's. Modelled on an SM8850 on Verizon SA: n77 PCell 522 on SSB 647328 and a
 * secondary group of seven n261 carriers, PSCell 955 on SSB 2074267. B825 3.11 and 3.0 list the SCG cells after the
 * MCG's; B97F 3.0 is built as in release_test.c. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/nrdc_test test/nrdc_test.c -lm && /tmp/nrdc_test
 */
#include <sys/socket.h>
/* Bionic-only names; <android/dlext.h> and <sys/prctl.h> come from test/host. */
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#include <time.h>
/* The helper runs on the test's clock. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static void put_word(uint8_t *p, int at, uint32_t v) { for (int i = 0; i < 4; i++) p[at + i] = (uint8_t)(v >> 8 * i); }
static void put_half(uint8_t *p, int at, unsigned v) { p[at] = (uint8_t)v; p[at + 1] = (uint8_t)(v >> 8); }
static uint32_t level_q7(double db) { return (uint32_t)(int32_t)lround(db * 128); }

/* ul: the uplink channel; a cell listed alone without one is the camped cell, not a configured carrier. */
struct nr { int cc, pci; uint32_t ssb, dl; int band; uint32_t ul; };
static const struct nr PCELL = { 0, 522, 647328, 650006, 77, 650006 };   /* TDD: UL on the DL channel */
/* SCG carriers: numbered from 0 again, 100 MHz apart (1667 channels of 60 kHz). */
static struct nr scg[7];

/* Feeds a B825 3.11 (head 72 bytes, cell 30) or 3.0 (63, 22): [n] MCG cells, then [m] SCG cells. */
static void b825_log(int minor, const struct nr *mcg, int n, const struct nr *second, int m) {
    static uint8_t p[2048];
    const int v311 = minor == 11, head = v311 ? 72 : 63, size = v311 ? 30 : 22, count = v311 ? 69 : 60;
    memset(p, 0, sizeof p);
    p[0] = (uint8_t)minor;
    p[2] = 3;
    p[count] = (uint8_t)n;
    p[count + 1] = (uint8_t)m;
    for (int k = 0; k < n + m; k++) {
        const struct nr *cell = k < n ? &mcg[k] : &second[k - n];
        uint8_t *c = p + head + k * size;
        c[0] = (uint8_t)cell->cc;
        put_half(c, 1, (unsigned)cell->pci);
        put_word(c, 3, cell->dl);
        put_word(c, 7, cell->ul);
        put_word(c, 11, cell->ssb);
        put_half(c, 15, (unsigned)cell->band);
        /* 100 MHz: code 14 from 3.3 on (35 and 45 MHz in the list), 12 before */
        c[18] = v311 ? 14 : 12;
        if (v311) {
            c[20] = cell->band >= 257 ? 3 : 1;                /* 120 kHz, 30 kHz */
            c[21] = 2;
        } else {
            c[20] = 2;
        }
    }
    sim_select(0);
    S->last_log = now_ms();
    b825(p, head + (n + m) * size);
}

/* Feeds a B825 2.0: one cell, no second list, [stray] in the byte where 3.0 has the SCG count. */
static void b825_old(const struct nr *cell, int stray) {
    uint8_t p[61 + 22] = { 0, 0, 2, 0 };
    p[59] = 1;
    p[60] = (uint8_t)stray;
    uint8_t *c = p + 61;
    c[0] = (uint8_t)cell->cc;
    put_half(c, 1, (unsigned)cell->pci);
    put_word(c, 3, cell->dl);
    put_word(c, 7, cell->ul);
    put_word(c, 11, cell->ssb);
    put_half(c, 15, (unsigned)cell->band);
    c[18] = 12;
    sim_select(0);
    S->last_log = now_ms();
    b825(p, sizeof p);
}

/* Builds a B97F 3.0: one layer, one serving cell on [ssb] under carrier number [cc]. */
static void b97f_log(int cc, int pci, uint32_t ssb, double rsrp, uint8_t *p, int *len) {
    memset(p, 0, 20 + 40 + 16 + 84);
    p[2] = 3;
    p[8] = 1;
    uint8_t *layer = p + 20, *c = layer + 40, *b = c + 16;
    put_word(layer, 0, ssb);
    layer[4] = (uint8_t)cc;
    layer[5] = 1;
    put_half(layer, 6, (unsigned)pci);
    layer[8] = 0;
    layer[9] = 2;
    put_half(c, 0, (unsigned)pci);
    c[4] = 1;
    put_word(c, 8, level_q7(rsrp));
    put_word(c, 12, level_q7(-11));
    put_half(b, 0, 2);
    put_word(b, 20, level_q7(rsrp));
    put_word(b, 24, level_q7(rsrp));
    put_word(b, 68, level_q7(rsrp));
    put_word(b, 72, level_q7(-11));
    *len = 20 + 40 + 16 + 84;
}

static void b97f_now(int cc, int pci, uint32_t ssb, double rsrp) {
    uint8_t p[256];
    int n;
    b97f_log(cc, pci, ssb, rsrp, p, &n);
    sim_select(0);
    S->last_log = now_ms();
    b97f(p, n);
}

/* Feeds a log as a tagged client gets it ([12-byte log header][payload]) through decode_locked under [sub]. */
static void tagged_log(int sub, uint16_t code, const uint8_t *payload, int n) {
    uint8_t packet[512];
    put_half(packet, 0, (unsigned)(LOG_HEADER + n));
    put_half(packet, 2, code);
    memset(packet + 4, 0, 8);
    memcpy(packet + LOG_HEADER, payload, (size_t)n);
    decode_locked(sub, 1, packet, LOG_HEADER + n);
}

static char out[65536];
static int failed;

static void stats(void) { write_stats(out, sizeof out, 1); }

/* The answer's "nr" carriers as "PCI@SSB nBAND MHz kHz", plus " scg" for an SCG carrier and " rsrp" for a measured
 * one; comma-separated. */
static void carriers(char *said, size_t cap) {
    said[0] = 0;
    const char *at = strstr(out, "\"nr\":[");
    if (!at) { snprintf(said, cap, "none"); return; }
    at += 6;
    while (*at == '{') {
        const char *end = strchr(at, '}');
        char one[2048];
        size_t len = (size_t)(end - at);
        memcpy(one, at, len);
        one[len] = 0;
        int pci = -1, band = 0, bw = 0, scs = 0;
        unsigned arfcn = 0;
        const char *f;
        if ((f = strstr(one, "\"pci\":"))) sscanf(f + 6, "%d", &pci);
        if ((f = strstr(one, "\"arfcn\":"))) sscanf(f + 8, "%u", &arfcn);
        if ((f = strstr(one, "\"band\":"))) sscanf(f + 7, "%d", &band);
        if ((f = strstr(one, "\"bw\":"))) sscanf(f + 5, "%d", &bw);
        if ((f = strstr(one, "\"scs\":"))) sscanf(f + 6, "%d", &scs);
        snprintf(said + strlen(said), cap - strlen(said), "%s%d@%u n%d %d %d%s%s", *said ? ", " : "", pci, arfcn, band, bw, scs,
                 strstr(one, "\"scg\":true") ? " scg" : "", strstr(one, "\"rsrp\":") ? " rsrp" : "");
        at = end + 1;
        if (*at == ',') at++;
    }
}

static void check(const char *what, const char *said, const char *wanted) {
    int ok = !strcmp(said, wanted);
    printf("%s %s: [%s]%s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : "\n     wanted [", ok ? "" : wanted, ok ? "" : "]");
    failed |= !ok;
}

static void check_nr(const char *what, const char *wanted) {
    char said[4096];
    stats();
    carriers(said, sizeof said);
    check(what, said, wanted);
}

static void check_in(const char *what, const char *wanted) {
    int ok = strstr(out, wanted) != NULL;
    const char *tail = strstr(out, "\"subs\"");
    printf("%s %s: %s%s%s\n", ok ? "ok  " : "FAIL", what, wanted, ok ? "" : "\n     said: ", ok ? "" : tail ? tail : out);
    failed |= !ok;
}

int main(void) {
    for (int k = 0; k < 7; k++) scg[k] = (struct nr){ k, 955, 2074267u + 1667u * (unsigned)k, 2074267u + 1667u * (unsigned)k + 1000, 261 };
    char wanted[4096] = "522@647328 n77 100 30";
    for (int k = 0; k < 7; k++) snprintf(wanted + strlen(wanted), sizeof wanted - strlen(wanted), ", 955@%u n261 100 120 scg", scg[k].ssb);

    /* 3.11: the MCG PCell and seven SCG carriers, each kept apart although their numbers repeat the MCG's. */
    b825_log(11, &PCELL, 1, scg, 7);
    check_nr("3.11: n77 and seven of n261", wanted);

    /* The PSCell measured under carrier number 9 (past eight), the PCell under 0. */
    for (int k = 0; k < 5; k++) {
        b97f_now(0, PCELL.pci, PCELL.ssb, -80);
        b97f_now(9, 955, scg[0].ssb, -82);
        test_ms += 100;
    }
    stats();
    char said[4096];
    carriers(said, sizeof said);
    check("measured under 9: the PSCell has its level", strstr(said, "955@2074267 n261 100 120 scg rsrp") ? "yes" : said, "yes");
    check("measured under 0: the PCell has its level", strstr(said, "522@647328 n77 100 30 rsrp") ? "yes" : said, "yes");

    /* A number past the table (20): the layer is matched by channel to the configured carrier. */
    for (int k = 0; k < 5; k++) { b97f_now(20, 955, scg[1].ssb, -85); test_ms += 100; }
    stats();
    carriers(said, sizeof said);
    char second[64];
    snprintf(second, sizeof second, "955@%u n261 100 120 scg rsrp", scg[1].ssb);
    check("measured under 20: by its channel", strstr(said, second) ? "yes" : said, "yes");

    /* SCG released: only the PCell is left. */
    b825_log(11, &PCELL, 1, NULL, 0);
    test_ms += 50;
    check_nr("3.11: the secondary group released", "522@647328 n77 100 30 rsrp");

    /* 3.0 has the second list too. */
    test_ms += HOLD_MS + 1000;
    b825_log(0, &PCELL, 1, scg, 2);
    char three[512];
    snprintf(three, sizeof three, "522@647328 n77 100 0, 955@%u n261 100 0 scg, 955@%u n261 100 0 scg", scg[0].ssb, scg[1].ssb);
    check_nr("3.0: n77 and two of n261", three);

    /* A second list running past the log end is ignored; the MCG cells stay. */
    {
        uint8_t p[72 + 30] = { 11, 0, 3, 0 };
        p[69] = 1;
        p[70] = 5;
        put_half(p + 72, 1, (unsigned)PCELL.pci);
        put_word(p + 72, 3, PCELL.dl);
        put_word(p + 72, 7, PCELL.ul);
        put_word(p + 72, 11, PCELL.ssb);
        put_half(p + 72, 15, 77);
        p[72 + 18] = 14;
        p[72 + 20] = 1;
        sim_select(0);
        S->last_log = now_ms();
        b825(p, sizeof p);
    }
    check_nr("3.11: a second list cut short", "522@647328 n77 100 30");

    /* 2.0 has no second list: the byte where 3.0 has the count is not read as one. */
    b825_old(&PCELL, 3);
    check_nr("2.0: no second list", "522@647328 n77 100 0");

    /* Logs under a subscription that is no SIM's are counted, not decoded; under the second SIM's, NR logs are
     * counted too, LTE logs not. */
    {
        uint8_t p[256];
        int n;
        b97f_log(0, 955, scg[2].ssb, -70, p, &n);
        tagged_log(3, 0xB97F, p, n);
        tagged_log(3, 0xB97F, p, n);
        tagged_log(2, 0xB97F, p, n);
        tagged_log(2, 0xB0C0, p, 8);
    }
    stats();
    check_in("by subscription", "\"subs\":[0,0,2,2]");
    check_in("which logs", "\"sub_logs\":[[3,\"B97F\",2],[2,\"B97F\",1]]");
    carriers(said, sizeof said);
    snprintf(second, sizeof second, "%u", scg[2].ssb);
    check("subscription 3's B97F read by nobody", strstr(said, second) ? said : "not read", "not read");

    /* As on the SM8850: B825 numbers the seven SCG cells 8–14, and the SCG's own logs come under subscription
     * 17 (0x10 + SIM 1). They are read as SIM 1's secondary group. */
    test_ms += HOLD_MS + 1000;
    struct nr real[7];
    for (int k = 0; k < 7; k++) real[k] = (struct nr){ 8 + k, 508, scg[k].ssb, scg[k].dl, 261 };
    b825_log(11, &PCELL, 1, real, 7);
    {
        uint8_t p[256];
        int n;
        for (int k = 0; k < 5; k++) {
            b97f_log(0, PCELL.pci, PCELL.ssb, -70, p, &n);
            tagged_log(1, 0xB97F, p, n);
            /* The SCG numbers its first carrier 0, like the MCG PCell: matched by channel, not to the PCell. */
            b97f_log(0, 508, real[0].ssb, -88, p, &n);
            tagged_log(17, 0xB97F, p, n);
            /* Under its B825 number. */
            b97f_log(9, 508, real[1].ssb, -91, p, &n);
            tagged_log(17, 0xB97F, p, n);
            test_ms += 100;
        }
    }
    stats();
    carriers(said, sizeof said);
    char pscell[64], scell[64];
    snprintf(pscell, sizeof pscell, "508@%u n261 100 120 scg rsrp", real[0].ssb);
    snprintf(scell, sizeof scell, "508@%u n261 100 120 scg rsrp", real[1].ssb);
    check("subscription 17: the PSCell has its level", strstr(said, pscell) ? "yes" : said, "yes");
    check("subscription 17: the next carrier has its level", strstr(said, scell) ? "yes" : said, "yes");
    check("subscription 17: the PCell keeps its own", strstr(out, "\"rsrp\":-70.00") || strstr(out, "\"rsrp\":-70.0,") || strstr(out, "\"rsrp\":-70,") ? "yes" : out, "yes");
    {
        const char *pc = strstr(out, "\"pci\":522");
        const char *end = pc ? strchr(pc, '}') : NULL;
        char one[1024] = "none";
        if (pc && end && (size_t)(end - pc) < sizeof one) { memcpy(one, pc, (size_t)(end - pc)); one[end - pc] = 0; }
        check("subscription 17: no -88 on the PCell", strstr(one, "-88") ? one : "clean", "clean");
    }

    /* An SCG carrier number maps to its B825 number, else its place in the SCG list; never to an MCG carrier. */
    nr_scg_log = 1;
    sim_select(0);
    char numbers[128];
    snprintf(numbers, sizeof numbers, "%d %d %d %d", nr_log_carrier(9) == nr_log_carrier(1) && nr_log_carrier(9) >= 0,
             S->nr_cfg[nr_log_carrier(0)].cc, nr_log_carrier(20), S->nr_cfg[nr_log_carrier(14)].scg_place);
    nr_scg_log = 0;
    check("group numbers: 9 = place 1, 0 = cc 8, 20 none, 14 = place 6", numbers, "1 8 -1 6");
    snprintf(numbers, sizeof numbers, "%d %d", nr_log_carrier(3), nr_log_carrier(16));
    check("master numbers as they are", numbers, "3 -1");

    /* RLC counters of both groups under one bearer number are counted separately. */
    sim_select(0);
    memset(layer_bytes_s, 0, sizeof layer_bytes_s);
    memset(layer_ctr_s, 0, sizeof layer_ctr_s);
    uint32_t mcg_bytes = 1000000, scg_bytes = 90000000;
    for (int k = 0; k < 10; k++) {
        layer_add(LAYER_NR_RLC_DL, 1, mcg_bytes += 1000);
        nr_scg_log = 1;
        layer_add(LAYER_NR_RLC_DL, 1, scg_bytes += 50000);
        nr_scg_log = 0;
    }
    snprintf(numbers, sizeof numbers, "%.0f", layer_bytes_s[0][LAYER_NR_RLC_DL]);
    check("RLC of both groups, one bearer number", numbers, "459000");

    stats();
    check_in("subscription 17 still counted apart", "\"subs\":[0,");

    printf(failed ? "FAILED\n" : "all passed\n");
    return failed;
}
