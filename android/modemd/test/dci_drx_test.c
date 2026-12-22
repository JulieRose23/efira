/*
 * dci_drx_test.c: the PDCCH shares ("al", "dci") from B885 and connected-mode DRX ("drx") from B890, on logs from an X55
 * (B885 2.6), X53 (2.12, B890 2.2), X60 (3.6), X65 (3.9) and X85 (3.23, 3.12). Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/dci_drx_test test/dci_drx_test.c -lm && /tmp/dci_drx_test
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

static int failed;
static char out[65536];

/* Feeds one log as libdiag hands it over: [u16 length][u16 code][u64 time], then [n] bytes of [hex] as the payload; each
 * gets a buffer of its own size, so a sanitizer catches reads past its end. */
static void feed_part(unsigned code, int sub, const char *hex, int n) {
    uint8_t *p = malloc((size_t)n + LOG_HEADER);
    for (int i = 0; i < n; i++) { unsigned v = 0; sscanf(hex + 2 * i, "%2x", &v); p[LOG_HEADER + i] = (uint8_t)v; }
    p[0] = (uint8_t)(n + LOG_HEADER); p[1] = (uint8_t)((n + LOG_HEADER) >> 8);
    p[2] = (uint8_t)code; p[3] = (uint8_t)(code >> 8);
    memset(p + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(sub, 1, p, n + LOG_HEADER);
    pthread_mutex_unlock(&lock);
    free(p);
}
static void feed(unsigned code, const char *hex) { feed_part(code, 1, hex, (int)strlen(hex) / 2); }

static void check(const char *what, int right) {
    printf("%s %s\n", right ? "ok  " : "FAIL", what);
    if (!right) printf("     %s\n", strstr(out, "\"nr\":") ? strstr(out, "\"nr\":") : out);
    failed |= !right;
}
static const char *told(void) { write_stats(out, sizeof out, 1); return out; }

/* What a B885 alone adds: the first carrier's counts, read from the window (no cell is measured here). */
static int counted(const char *hex, const long *level, const long *format) {
    told();
    feed(0xB885, hex);
    const struct nr_win *w = &sims[0].nr[0].win;
    return !memcmp(w->dci_level, level, sizeof w->dci_level) && !memcmp(w->dci_format, format, sizeof w->dci_format);
}
#define L(...) ((const long[DCI_LEVELS]){ __VA_ARGS__ })
#define F(...) ((const long[DCI_FORMATS]){ __VA_ARGS__ })

/* B97F: carrier 0 serves on PCI 625 (n78). */
static const char ON_625[] =
    "01000300008080320114000050ffffff0000000040980900000171020000000038c2ffff38c3ffff0000000000000000ffffffffffff00"
    "00ffffffff710250020100000076c7ffffb1faffff00060000000001000000000000000000be88eed545f53c0b40c1ffff31c7fffff5f7"
    "ffffa6faffff000000000000000000000000000000000000000000000000000000000000000076c7ffffb1faffff0000000000000000";
static const char V26[] =
    "060002000000000000000000000000020201e703010000008009000001006100003400010681e74b018e0a0280281cfc00000000000010"
    "682307d840410e0b02b0011cfc0000808000000000";
static const char V212[] =
    "0c0002000000000000000000000001021001560301000000802400000000000000001068e483cf40c1070c029f011cfc00008080000000"
    "000381570301011cfc80058080010859000010c000049d0000";
static const char V36[] =
    "060003000000000101010000000000000c01ed0500410000000000000000000000004090489d1b0a811a2c00371410fc01000001000000"
    "000c01ed050003000000044200341410fc01200000800003000a800c0800000000";
static const char V39[] =
    "09000300000000010000010000000000050079048032000000010020c030120040020000000000000300000000000000";
static const char V323[] =
    "1700030000000003010200000000000000008d0400410000000000000000000000000000000000065a99764281092d304e0018fe021000"
    "000a0000000000000000008d040003000000010224a0960011c3ff00008901000000000000000000080000000001008d04000302240001"
    "002400df1100038000008a010004000000000000000800000000";
static const char ODD[] =
    "10000300cfe851011e95c0ed0300000008002e06803200000001002000b8010050040000000000000300000000000000";

/* B890: 5 logs of one connection in a row (X80), and one with DRX taken off; an X53's, of 24-byte records. */
static const char DRX1[] =
    "0b0003000000000101000a00c8000303080010004900000050000000000010000000000041db200203000000d0e50c40671f0000ffff01"
    "00680f00000065622e";
static const char DRX2[] =
    "0b0003000000000101000a00c80003030800100049000000500000000000100000000000e17b20010400000004ec0c407f1f0000ffff01"
    "00ffff01000065622e";
static const char DRX3[] =
    "0b0003000000000501000a00c80003030800100049000000500000000000100000000000f9fb10020100000004ed0c407f1f0000ffff01"
    "00ffff01000065622e01dc2064626f6e6550ed0c40871f0000ffff0100ffff01000000000001fc40010900000054ed0c40871f0000ffff"
    "0100ffff01000000000039fc10020100000084ef0c40871f0000ffff0100ffff01000000000041dc200203000000d0ef0c40871f0000ff"
    "ff0100880f000000000000";
static const char DRX4[] =
    "0b0003000000000301000a00c80003030800100049000000500000000000100000000000e17c20010400000004f60c409f1f0000ffff01"
    "00ffff01000065622ef9fc1062616f6e6504f70c409f1f0000ffff0100ffff01000000000001dd20020300000050f70c409f1f0000ffff"
    "0100a00f000000000000";
static const char DRX5[] =
    "0b0003000000000201000a00c80003030800100049000000500000000000100000000000a17d20010400000084fd0c40b71f0000ffff01"
    "00ffff01000065622eb9fd1062616f6e6584fe0c40b71f0000ffff0100ffff010000000000";
static const char DRXOFF[] =
    "0c0003004217000900000000000000000000000000000000000000000000000000000000798420020800000008e8da7a8e280000ffff01"
    "008f0800000000000079a42002030000000ce8da7a8e280000ffff01008f0800000000000079242102080000001ce8da7a8e280000ffff"
    "01008f08000001000000818420020800000058e8da7a96280000ffff0100900800000000000081a42002030000005ce8da7a96280000ff"
    "ff0100900800000000000089242002080000009ce8da7a96280000ffff010090080000010000008924220208000000dce8da7a96280000"
    "ffff010091200000000000008944220203000000e0e8da7a96280000ffff0100914800000000000091e423001b00000004e9da7aff7f00"
    "00ffff0100ffff010000000000";
static const char OLD[] =
    "0200020000000000000000000000012001000a0050000000000000005b000000a000000000000000d9f4200dfcd4817fa90a0000ffff01"
    "009a4200000000000009cba010d8b2827f69090000ffff0100ffff010000000000494b100548b5827f69090000ffff0100ffff01000000"
    "0000514ba00898b5827f79090000ffff0100ffff010000000000c94b100548ba827f79090000ffff0100ffff010000000000d14ba00898"
    "ba827f89090000ffff0100ffff010000000000494c100548bf827f89090000ffff0100ffff010000000000514c200d98bf827f89090000"
    "ffff0100891900000000000089cca010d8c1827f99090000ffff0100ffff010000000000c94c100548c4827f99090000ffff0100ffff01"
    "0000000000d14ca00898c4827fa9090000ffff0100ffff010000000000494d100548c9827fa9090000ffff0100ffff010000000000514d"
    "a00898c9827fb9090000ffff0100ffff010000000000c94d100548ce827fb9090000ffff0100ffff010000000000d14d200d98ce827fb9"
    "090000ffff0100b91900000000000009cea010d8d0827fc9090000ffff0100ffff010000000000494e100548d3827fc9090000ffff0100"
    "ffff010000000000514ea00898d3827fd9090000ffff0100ffff010000000000c94e100548d8827fd9090000ffff0100ffff0100000000"
    "00d14ea00898d8827fe9090000ffff0100ffff010000000000494f100548dd827fe9090000ffff0100ffff010000000000514f200d98dd"
    "827fe9090000ffff0100e91900000000000089cfa010d8df827ff9090000ffff0100ffff010000000000c94f100548e2827ff9090000ff"
    "ff0100ffff010000000000d14fa00898e2827f090a0000ffff0100ffff0100000000004950100548e7827f090a0000ffff0100ffff0100"
    "000000005150a00898e7827f190a0000ffff0100ffff010000000000c950100548ec827f190a0000ffff0100ffff010000000000d150a0"
    "0898ec827f290a0000ffff0100ffff0100000000004951100548f1827f290a0000ffff0100ffff0100000000005151a00898f1827f390a"
    "0000ffff0100ffff010000000000c951100548f6827f390a0000ffff0100ffff010000000000";

int main(void) {
    feed(0xB97F, ON_625);
    check("no DCI log yet: no counts", !strstr(told(), "\"al\""));
    check("2.6", counted(V26, L(0, 0, 2, 0, 0), F(0, 1, 0, 1)));
    check("2.12", counted(V212, L(0, 2, 0, 0, 0), F(0, 1, 0, 1)));
    check("3.6: a slot with DCIs of both kinds", counted(V36, L(2, 0, 0, 0, 0), F(0, 1, 0, 1)));
    check("3.9: a broadcast DCI is not the phone's", counted(V39, L(0), F(0)));
    check("3.23", counted(V323, L(3, 0, 0, 0, 0), F(0, 1, 0, 2)));
    check("a log of other content", counted(ODD, L(0), F(0)));
    told();
    for (int n = 0; n < (int)strlen(V323) / 2; n++) feed_part(0xB885, 1, V323, n);
    for (int n = 0; n < (int)strlen(V26) / 2; n++) feed_part(0xB885, 1, V26, n);
    check("cut logs count nothing", !memcmp(sims[0].nr[0].win.dci_level, L(0), sizeof(long[DCI_LEVELS])));
    feed(0xB885, V323);
    check("in the answer", strstr(told(), "\"al\":[3,0,0,0,0],\"dci\":[0,1,0,2]") != NULL);
    check("a second without a DCI", strstr(told(), "\"al\":[0,0,0,0,0],\"dci\":[0,0,0,0]") != NULL);

    check("no DRX log yet", !strstr(out, "\"drx\""));
    for (int n = 0; n < (int)strlen(DRX1) / 2; n++) feed_part(0xB890, 1, DRX1, n);
    check("cut DRX logs are not read", !strstr(told(), "\"drx\""));
    feed(0xB890, DRX1);
    test_ms += 243;
    feed(0xB890, DRX2);
    test_ms += 41;
    feed(0xB890, DRX3);
    test_ms += 211;
    feed(0xB890, DRX4);
    test_ms += 292;
    feed(0xB890, DRX5);
    check("the timers", strstr(told(), "\"t\":{\"on\":10,\"idle\":200,\"long\":80,\"rtx_dl\":8,\"rtx_ul\":16}}") != NULL);
    check("asleep half a second back, though the last event says awake", sims[0].drx.state != 1 && strstr(out, "\"drx\":{\"active\":false,") != NULL);
    check("the awake share by the events' own time", strstr(out, "\"awake\":79.0,") != NULL);
    test_ms += 4000;
    feed(0xB890, DRXOFF);
    check("taken off a moment ago", strstr(told(), "\"drx\"") != NULL);
    test_ms += 6000;
    feed(0xB97F, ON_625);
    feed(0xB890, DRXOFF);
    check("off", !strstr(told(), "\"drx\""));
    feed(0xB890, OLD);
    check("2.2", strstr(told(), "\"t\":{\"on\":10,\"idle\":80,\"long\":160,\"rtx_dl\":0,\"rtx_ul\":0}}") != NULL);
    test_ms += 21000;
    feed(0xB97F, ON_625);
    check("silent for long", !strstr(told(), "\"drx\""));
    printf(failed ? "FAILED\n" : "all passed\n");
    return failed;
}
