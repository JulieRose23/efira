/*
 * x50_test.c: the NR logs of an X50 (the modem beside a Snapdragon 855), in the versions of its two firmware sets:
 * B97F 1.1 / 1.2, B975 1.3 / 1.5, B887 1.11 / 1.17, B883 1.4 / 1.5, B885 1.10 / 1.12, B891 1.1 / 1.3, B825 0.2 / 0.3. The records are
 * made up in the shape of real ones. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/x50_test test/x50_test.c -lm && /tmp/x50_test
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

#define SSB 641280
#define PCI 41

static uint8_t p[4096];
static char out[65536];
static int failed;

static void check(int ok, const char *what) {
    printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    failed |= !ok;
}
static int has(const char *text) { return strstr(out, text) != NULL; }

/* Writes a bit field of the piece at [at]. */
static void put_field(int at, int bit, int width, uint32_t v) {
    for (int i = 0; i < width; i++) {
        uint8_t *b = p + at + (bit + i) / 8, one = (uint8_t)(1 << (bit + i) % 8);
        *b = v >> i & 1 ? *b | one : *b & ~one;
    }
}
static uint32_t level_q7(double db) { return (uint32_t)(int32_t)lround(db * 128); }
static void fresh_log(uint32_t version) { memset(p, 0, sizeof p); put_field(0, 0, 32, version); }

static void stats(void) {
    test_ms += 500;
    write_stats(out, sizeof out, 1);
}
static void reset(void) {
    test_ms += 100000;
    memset(sims, 0, sizeof sims);
    sim_select(0);
    write_stats(out, sizeof out, 1);
    S->last_log = now_ms();
}

/* A layer with a neighbour first, then the serving cell with two beams, the second (SSB 3) serving. [serving]: the
 * serving cell's place in the list, 255 none. */
static int measured(int newer, int serving) {
    const int beam = newer ? 56 : 48, level = newer ? 20 : 12, rx = newer ? 32 : 24;
    fresh_log(newer ? VER(1, 2) : VER(1, 1));
    p[4] = 1;
    put_field(8, 0, 32, SSB);
    p[12] = 2;
    p[13] = (uint8_t)serving;
    int at = 16;
    for (int cell = 0; cell < 2; cell++) {
        put_field(at, 0, 16, cell ? PCI : 77);
        p[at + 4] = (uint8_t)(cell + 1);
        p[at + 5] = cell && serving != 255 ? 3 : 255;
        at += 8;
        for (int b = 0; b <= cell; b++, at += beam) {
            const double rsrp = cell ? -80.5 - 5 * !b : -101;
            put_field(at, 0, 16, (uint32_t)(b ? 3 : 1));
            put_field(at, level * 8, 32, level_q7(rsrp));
            put_field(at, level * 8 + 32, 32, level_q7(-10.75));
            put_field(at, level * 8 + 64, 32, 65536 * 100);       /* 20 dB */
            put_field(at, rx * 8, 32, level_q7(rsrp));             /* receiver 0; 1 not measured */
            put_field(at, rx * 8 + 128, 32, 65536 * 10);
        }
    }
    return at;
}

/* The serving beam alone; [snr]: linear. */
static int serving_beam(int newer, uint32_t snr) {
    fresh_log(newer ? VER(1, 5) : VER(1, 3));
    put_field(0, 32, 10, PCI);
    put_field(0, 96, 32, level_q7(-92.25));
    put_field(0, 128, 32, level_q7(-11.5));
    put_field(0, 192, 32, snr);
    return newer ? 168 : 844;
}

static int downlink(int newer) {
    const int first = newer ? 24 : 16, size = newer ? 68 : 64;
    static const int CRC[4] = { 1, 1, 0, 2 };
    fresh_log(newer ? VER(1, 17) : VER(1, 11));
    p[15] = 2;
    int at = first;
    for (int r = 0; r < 2; r++) {
        p[at + 4] = 2;
        at += 8;
        for (int b = 0; b < 2; b++, at += size) {
            put_field(at, 33, 2, 3);                /* 256QAM */
            put_field(at, 35, 19, 10000);
            put_field(at, 54, 10, PCI);
            put_field(at, 64, 4, 1);
            put_field(at, 87, 5, 24);
            put_field(at, 113, 3, 3);
            put_field(at, 116, 3, (uint32_t)CRC[r * 2 + b]);
            put_field(at, 124, 1, 1);
            put_field(at, 212, 12, 273);
        }
    }
    return at;
}

/* Two records: a PUSCH with a second PUCCH, then an SRS alone. */
static int uplink(int newer) {
    fresh_log(newer ? VER(1, 5) : VER(1, 4));
    p[15] = 2;
    p[16 + 4] = 1;
    put_field(24, 6, 5, 1 | 4);
    put_field(32, 0, 32, 357);
    put_field(32, 64, 8, 0);
    put_field(32, 72, 8, 255);
    put_field(32, 97, 3, newer ? 3 : 7);            /* 1.5: 16QAM; 1.4 always has 7 */
    put_field(32, 100, 5, 12);
    put_field(32, 126, 2, 2);                       /* a bandwidth part, not to be relied on */
    put_field(32, 137, 9, 64);
    p[52] = 1;                                      /* the PUCCH: 4 + 12 bytes */
    p[68 + 4] = 1;
    put_field(76, 6, 5, 8);
    p[84] = 1;                                      /* the SRS: 4 + 16 bytes */
    return 104;
}

static int dcis(int newer) {
    static const int FORMAT[3] = { 1, 3, 3 }, LEVEL[3] = { 1, 1, 2 };
    const int first = newer ? 24 : 16;
    fresh_log(newer ? VER(1, 12) : VER(1, 10));
    p[15] = 1;
    p[first + 4] = 3;
    for (int k = 0; k < 3; k++) {
        const int at = first + 8 + 36 * k;
        put_field(at, 107, 3, (uint32_t)FORMAT[k]);
        put_field(at, 114, 4, (uint32_t)LEVEL[k]);
        put_field(at, 166, 2, 1);                   /* an uplink DCI's bandwidth part */
    }
    return first + 8 + 108;
}

static int csi(uint32_t version, int quantity, int ri, int cqi) {
    fresh_log(version);
    p[15] = 1;
    put_field(16, 97, 8, (uint32_t)quantity);
    put_field(16, 128, 2, (uint32_t)(ri - 1));
    put_field(16, 160, 4, (uint32_t)cqi);
    return 68;
}

static int configured(uint32_t version, int cells) {
    fresh_log(version);
    p[4] = 7;
    p[6] = 1;
    p[32] = (uint8_t)cells;
    put_field(33, 0, 16, PCI);
    put_field(33, 16, 32, SSB + 52);
    put_field(33, 48, 32, SSB + 52);
    put_field(33, 80, 16, 78);
    p[33 + 12] = 1;
    p[33 + 13] = p[33 + 14] = 11;                   /* 100 MHz: the list has no 70 MHz */
    return 33 + 8 * 15 + 26;
}

/* Every shorter log, each in memory of its own size: built with -fsanitize=address, a read past the end shows. */
static void cut_short(void (*read)(const uint8_t *, int), int n) {
    for (int cut = 1; cut < n; cut++) {
        uint8_t *own = malloc((size_t)cut);
        memcpy(own, p, (size_t)cut);
        read(own, cut);
        free(own);
    }
}

int main(void) {
    for (int newer = 0; newer < 2; newer++) {
        printf("%s\n", newer ? "B97F 1.2, B887 1.17, B883 1.5, B885 1.12" : "B97F 1.1, B887 1.11, B883 1.4, B885 1.10");
        reset();
        b97f(p, measured(newer, 1));
        b887(p, downlink(newer));
        b883(p, uplink(newer));
        b885(p, dcis(newer));
        b891(p, csi(newer ? VER(1, 3) : VER(1, 1), 23, 3, 13));
        b891(p, csi(newer ? VER(1, 3) : VER(1, 1), 96, 1, 2));
        stats();
        check(has("\"cc\":0,\"pcell\":null,\"pci\":41,\"arfcn\":641280"), "the serving cell is found by its place in the list");
        check(has("\"rsrp\":-80.50") && has("\"rsrq\":-10.75"), "its level is its serving beam's");
        check(has("\"sinr\":20.00") && has("\"rsrp_rx\":[-80.50,null,null,null]") && has("\"sinr_rx\":[10.00,null,null,null]"),
              "SNR by 65536, the receiver that measured alone");
        check(has("\"ssb\":3"), "the serving beam");
        check(has("\"tb\":4") && has("\"mbps\":0.320") && has("\"mbps_sched\":0.640"), "blocks not acknowledged (0, 2) did not pass");
        check(has("\"layers\":3.00") && has("\"mod\":\"256QAM\"") && has("\"rbs\":273.00") && has("\"mcs\":24.00") && has("\"scs\":30"),
              "layers as they stand, modulation, blocks, MCS, spacing");
        check(has("\"ul_layers\":1.00") && has("\"ul_rbs\":64.00") && has("\"ul_mcs\":12.00") && has("\"ul_tb\":1"), "PUSCH past a PUCCH and an SRS record");
        check(newer ? has("\"ul_mod\":\"16QAM\"") : !has("\"ul_mod\":"), "uplink modulation only where the version has it");
        check(has("\"bwp\":1"), "TDD: the uplink DCI's bandwidth part");
        check(has("\"al\":[0,2,1,0,0]") && has("\"dci\":[0,1,0,2]"), "DCI formats and aggregation levels");
        check(has("\"cqi\":13,\"ri\":3"), "CQI and rank, a beam report left out");

        b975(p, serving_beam(newer, 65536));
        stats();
        check(has("\"beam_rsrp\":-92.25") && has("\"rsrp\":-80.50"), "B975 beside a listed serving beam: the beam's RSRP alone");
        reset();
        const int whole = measured(newer, 1);
        p[16 + 8 + (newer ? 56 : 48) + 5] = 6;       /* the serving SSB is not among the beams */
        b97f(p, whole);
        b975(p, serving_beam(newer, 65536 * 4));
        stats();
        check(has("\"rsrp\":-92.25,") && has("\"rsrq\":-11.50") && has("\"sinr\":6.02") && has("\"ssb\":6"), "B975: the level of a serving beam B97F leaves out");
        b975(p, serving_beam(newer, 0x80000000u));
        check(S->nr[0].win.level[NR_SINR].n == 0, "its SNR \"none\"");

        reset();
        b97f(p, measured(newer, 255));
        stats();
        check(!has("\"rsrp\":-80.50,\"rsrq\"") || !has("\"cc\":0"), "a layer that serves nothing makes no carrier");
        reset();
        b97f(p, measured(newer, 2));
        stats();
        check(!has("\"cc\":0"), "a place past the list neither");
        reset();
        cut_short(b97f, measured(newer, 1));
        cut_short(b975, serving_beam(newer, 65536));
        cut_short(b887, downlink(newer));
        cut_short(b883, uplink(newer));
        cut_short(b885, dcis(newer));
        cut_short(b891, csi(newer ? VER(1, 3) : VER(1, 1), 23, 3, 13));
        check(1, "logs cut short are survived");
    }

    static const uint32_t OLD[2] = { VER(0, 2), VER(0, 3) };
    for (int k = 0; k < 2; k++) {
        reset();
        b825(p, configured(OLD[k], 1));
        b97f(p, measured(k, 1));
        stats();
        check(has("\"pci\":41,\"arfcn\":641280") && has("\"band\":78") && has("\"bw\":100"), "B825 0.2 / 0.3: band and width of the cell its SSB names");
        check(has("\"dl_arfcn\":641332") && has("\"ul_arfcn\":641332"), "and the carrier's channels, not the SSB's");
        cut_short(b825, configured(OLD[k], 3));
        b825(p, configured(OLD[k], 0));
        check(!S->nr_cfg[0].known, "no cell counted: none configured, whatever the places hold");
    }
    return failed;
}
