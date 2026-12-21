/*
 * b97f_block_test.c: B97F 3.2 and 3.3, whose layer header holds a counted block of 8- or 12-byte entries
 * (diag_layouts.txt: block, block_size) plus 24 fixed bytes; 4.0 is laid out as 2.9. 3.3's entries (receiver RSRP,
 * SNR, antenna) and the cell's SNR are read. The 3.3 packet mirrors a real 324-byte one from an SM8975: two layers,
 * two entries each, one cell and one beam per layer. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/b97f_block_test test/b97f_block_test.c -lm && /tmp/b97f_block_test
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

struct layer { uint32_t arfcn; int cc, pci; double rsrp, snr; };
static int no_receiver_snr;                                   /* 3.3's entries say no SNR (0x8000 below zero) */
static unsigned inactive_rx_mask;                             /* bit e set: entry e in 3.3 is unmeasured (0, -256 dB) */

/* Builds a B97F of [version], one layer per [layers] entry (serving cell, one beam on SSB 2); returns its size.
 * Block entries hold level-like values so a misread shows; [fixed], [cell], [beam] are the part sizes. */
static int b97f_log(uint8_t *p, uint32_t version, const struct layer *layers, int n, int fixed, int entries, int entry,
                    int cell, int beam) {
    memset(p, 0, 20);
    put_word(p, 0, version);
    p[8] = (uint8_t)n;
    uint8_t *at = p + 20;
    for (int k = 0; k < n; k++) {
        uint8_t *head = at;
        int size = fixed + entries * entry;
        memset(head, 0, (size_t)size);
        put_word(head, 0, layers[k].arfcn);
        head[4] = (uint8_t)layers[k].cc;
        head[5] = 1;                                          /* cells */
        put_half(head, 6, (unsigned)layers[k].pci);
        head[8] = 0;                                          /* the serving cell */
        head[9] = 2;                                          /* its SSB */
        if (entry) head[10] = (uint8_t)entries;               /* the block's count, bits 80–83 */
        /* 3.3: the serving cell's receivers (RSRP, SNR, antenna). 3.2 (never seen in a log): must not be read. */
        for (int e = 0; e < entries; e++) {
            uint8_t *x = head + 12 + e * entry;
            if (entry == 12) {
                int active = !(inactive_rx_mask >> e & 1);
                put_word(x, 0, active ? level_q7(layers[k].rsrp - 3 - e) : 0);
                put_word(x, 4, !active || no_receiver_snr ? 0xFFFF8000u : level_q7(7.5 + e));
                put_word(x, 8, (uint32_t)(5 + e));
            } else {
                for (int w = 0; w < entry; w += 4) put_word(x, w, level_q7(-60.25));
            }
        }
        for (int t = 12 + entries * entry; t < size; t++) head[t] = 0x5A;   /* beam ids, RFIC, subarrays */
        uint8_t *c = head + size, *b = c + cell;
        memset(c, 0, (size_t)(cell + beam));
        put_half(c, 0, (unsigned)layers[k].pci);
        c[4] = 1;                                             /* beams */
        put_word(c, 8, level_q7(layers[k].rsrp));
        put_word(c, 12, level_q7(-10.5));
        put_word(c, 16, level_q7(layers[k].snr));               /* 3.1 on: the cell's SNR (read in 3.3) */
        put_half(b, 0, 2);                                    /* SSB 2 */
        if (beam >= 84) {
            put_word(b, 20, level_q7(layers[k].rsrp - 1));     /* receivers 0 and 1 */
            put_word(b, 24, level_q7(layers[k].rsrp - 2));
            put_word(b, 68, level_q7(layers[k].rsrp));
            put_word(b, 72, level_q7(-10.5));
        } else {
            put_word(b, 20, level_q7(layers[k].rsrp - 1));
            put_word(b, 24, level_q7(layers[k].rsrp - 2));
            put_word(b, 28, level_q7(layers[k].rsrp));
            put_word(b, 32, level_q7(-10.5));
        }
        at = b + beam;
    }
    return (int)(at - p);
}

static char out[65536];
static int failed;

static void check(int ok, const char *what) {
    printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    failed |= !ok;
}

/* The "nr" carrier [index]'s value of [key] in the stats, as text. */
static const char *carrier_value(int index, const char *key, char *said, size_t cap) {
    snprintf(said, cap, "none");
    const char *at = strstr(out, "\"nr\":[");
    for (int i = 0; at && i <= index; i++) at = strstr(at + 1, "{\"");
    if (!at) return said;
    const char *end = strchr(at, '}');
    char find[32];
    snprintf(find, sizeof find, "\"%s\":", key);
    const char *k = strstr(at, find);
    if (k && (!end || k < end)) sscanf(k + strlen(find), "%31[-0-9.]", said);
    return said;
}

static void stats(void) {
    test_ms += 500;
    write_stats(out, sizeof out, 1);
}

static void reset(void) {
    test_ms += 2 * HOLD_MS;
    stats();
}

int main(void) {
    static uint8_t p[4096];
    char a[32], b[32];
    const struct layer two[2] = { { 372750, 0, 598, -103.5, 11.25 }, { 156510, 1, 668, -97.25, 4.5 } };

    /* 3.3: layers of 24 + 2 × 12 bytes, 20-byte cells, 84-byte beams: the real packet's 324 bytes. */
    int n = b97f_log(p, 0x00030003, two, 2, 24, 2, 12, 20, 84);
    check(n == 324, "3.3 in the real packet's shape: 324 bytes");
    sim_select(0);
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(0, "rsrp", a, sizeof a), "-103.50") && !strcmp(carrier_value(1, "rsrp", b, sizeof b), "-97.25"),
          "3.3: both layers' serving cells, at their places past the block");
    printf("     carriers' rsrp: %s %s\n", a, b);
    check(strstr(out, "598") && strstr(out, "668"), "3.3: both cells named");
    check(!strcmp(carrier_value(0, "sinr", a, sizeof a), "8.50") && !strcmp(carrier_value(1, "sinr", b, sizeof b), "8.50"),
          "3.3: each carrier's SS-SINR is its best receiver's (7.5 and 8.5 dB), not the cell's (11.25, 4.5)");
    check(strstr(out, "\"rsrp_rx\":[-106.50,-107.50,null,null]") && strstr(out, "\"sinr_rx\":[7.50,8.50,null,null]") &&
          strstr(out, "\"rsrp_rx\":[-100.25,-101.25,null,null]"), "3.3: the block's receivers, RSRP and SNR, each carrier's own");

    /* No receiver has an SNR: the carrier takes the cell's. */
    reset();
    no_receiver_snr = 1;
    n = b97f_log(p, 0x00030003, two, 2, 24, 2, 12, 20, 84);
    no_receiver_snr = 0;
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(0, "sinr", a, sizeof a), "11.25") && !strcmp(carrier_value(1, "sinr", b, sizeof b), "4.50"),
          "3.3, no receiver's SNR: the cell's SNR");

    /* 6Rx (5G-A): all six receivers active in the block; RX5 has the strongest SNR (12.50 dB) and wins carrier sinr. */
    reset();
    n = b97f_log(p, 0x00030003, two, 2, 24, 6, 12, 20, 84);
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(0, "sinr", a, sizeof a), "12.50") && !strcmp(carrier_value(1, "sinr", b, sizeof b), "12.50"),
          "3.3, 6Rx: best receiver SNR picks RX5 (12.50 dB)");
    check(strstr(out, "\"rsrp_rx\":[-106.50,-107.50,-108.50,-109.50,-110.50,-111.50]") &&
          strstr(out, "\"sinr_rx\":[7.50,8.50,9.50,10.50,11.50,12.50]"),
          "3.3, 6Rx: all six chains reported in rsrp_rx and sinr_rx");

    /* Dropping from 6Rx to 4Rx on the same cell clears RX4/RX5 in both RSRP and SNR and returns to four-element arrays. */
    inactive_rx_mask = (1u << 4) | (1u << 5);
    n = b97f_log(p, 0x00030003, two, 2, 24, 6, 12, 20, 84);
    inactive_rx_mask = 0;
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(0, "sinr", a, sizeof a), "10.50"),
          "3.3, 6Rx -> 4Rx: carrier sinr drops to RX3 (10.50 dB)");
    check(strstr(out, "\"rsrp_rx\":[-106.50,-107.50,-108.50,-109.50]") &&
          strstr(out, "\"sinr_rx\":[7.50,8.50,9.50,10.50]"),
          "3.3, 6Rx -> 4Rx: RX4/RX5 cleared and arrays shrink back to four");

    /* Sparse 6Rx (RX4 unmeasured, RX5 active): six-element array keeps null at index 4 and value at index 5. */
    reset();
    inactive_rx_mask = 1u << 4;
    n = b97f_log(p, 0x00030003, two, 1, 24, 6, 12, 20, 84);
    inactive_rx_mask = 0;
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(strstr(out, "\"rsrp_rx\":[-106.50,-107.50,-108.50,-109.50,null,-111.50]") &&
          strstr(out, "\"sinr_rx\":[7.50,8.50,9.50,10.50,null,12.50]"),
          "3.3, sparse 6Rx: null at RX4 preserved beside RX5");

    /* A larger count shifts the next layer. */
    reset();
    n = b97f_log(p, 0x00030003, two, 2, 24, 5, 12, 20, 84);
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(1, "rsrp", b, sizeof b), "-97.25"), "3.3, five entries: the second layer still found");

    reset();
    n = b97f_log(p, 0x00030002, two, 2, 24, 2, 8, 20, 84);
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(0, "rsrp", a, sizeof a), "-103.50") && !strcmp(carrier_value(1, "rsrp", b, sizeof b), "-97.25"),
          "3.2: both layers");
    check(!strstr(out, "-60.25") && !strcmp(carrier_value(0, "sinr", a, sizeof a), "none"),
          "3.2: nothing of its block, nor the cell's SNR, read (never seen in a log)");

    /* A count past the end of the log: no carrier, no out-of-bounds read. */
    reset();
    n = b97f_log(p, 0x00030003, two, 1, 24, 2, 12, 20, 84);
    p[20 + 10] = 15;
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(0, "rsrp", a, sizeof a), "none"), "3.3, a block longer than the log: no carrier");

    /* 3.1: a 40-byte layer, no block. */
    reset();
    n = b97f_log(p, 0x00030001, two, 2, 40, 0, 0, 20, 84);
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(1, "rsrp", b, sizeof b), "-97.25"), "3.1: unchanged");

    /* 4.0 as 2.9: a 32-byte layer, a cell of 16, a beam of 44. */
    reset();
    n = b97f_log(p, 0x00040000, two, 2, 32, 0, 0, 16, 44);
    S->last_log = now_ms();
    b97f(p, n);
    stats();
    check(!strcmp(carrier_value(0, "rsrp", a, sizeof a), "-103.50") && !strcmp(carrier_value(1, "rsrp", b, sizeof b), "-97.25"),
          "4.0: read as 2.9");

    printf(failed ? "FAILED\n" : "all passed\n");
    return failed;
}
