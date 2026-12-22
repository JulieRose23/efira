/*
 * nr_pcell_test.c: "pcell" of the NR carriers where B823 and the configuration disagree. An X85 writes B823 on SA cells
 * only: beside LTE the last one still names the SA cell, which the leg may have as an SCell without an uplink. Logs of an
 * X85 (B823 3.3, B825 3.10) on n78, their global identities and network codes zeroed. Runs on the computer (in
 * android/modemd):
 *   cc -w -I test/host -o /tmp/nr_pcell_test test/nr_pcell_test.c -lm && /tmp/nr_pcell_test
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

/* Feeds one log as libdiag hands it over: [u16 length][u16 code][u64 time], then the payload; 10 ms after the last. */
static void feed(unsigned code, const uint8_t *payload, int n) {
    uint8_t p[512] = { (uint8_t)(n + LOG_HEADER), (uint8_t)((n + LOG_HEADER) >> 8), (uint8_t)code, (uint8_t)(code >> 8) };
    memcpy(p + LOG_HEADER, payload, (size_t)n);
    test_ms += 10;
    pthread_mutex_lock(&lock);
    decode_locked(1, 1, p, n + LOG_HEADER);
    pthread_mutex_unlock(&lock);
}

static int bytes(uint8_t *p, const char *hex) {
    int n = (int)strlen(hex) / 2;
    for (int i = 0; i < n; i++) { unsigned v = 0; sscanf(hex + 2 * i, "%2x", &v); p[i] = (uint8_t)v; }
    return n;
}

static void put_word(uint8_t *p, uint32_t v) { for (int i = 0; i < 4; i++) p[i] = (uint8_t)(v >> 8 * i); }

/* The two n78 carriers of the site, 100 MHz each. */
enum { LOW = 630624, LOW_CENTRE = 630666, HIGH = 650688, HIGH_CENTRE = 650000 };

/* B823: SA on PCI [pci] of [ssb]. */
static void serving(int pci, uint32_t ssb) {
    uint8_t p[64];
    int n = bytes(p, "03000300010100db000000000000000000c0ed090044de090064006400000000000000000000000000000000004e000000");
    p[7] = (uint8_t)pci;
    put_word(p + 17, ssb);
    feed(0xB823, p, n);
}

/* A configured cell: its uplink channel is 0 where RRC gave it none. */
struct configured { int pci; uint32_t ssb; int up; };

/* B825 with [n] cells in connectivity [mode] (1 beside LTE, 2 SA): the head and a cell of the X85's own. */
static void config(int mode, const struct configured *cells, int n) {
    uint8_t p[512];
    int at = bytes(p, "0a0003000000000000000000020101010001000000000000000000000000000000000000000010000000011400000000000000000000000000000000"
                      "0000000000000002000200014e0001014e000100");
    p[14] = (uint8_t)mode;
    p[69] = (uint8_t)n;
    for (int k = 0; k < n; k++, at += 29) {
        const uint32_t centre = cells[k].ssb == LOW ? LOW_CENTRE : HIGH_CENTRE;
        bytes(p + at, "08dc008a9f09008a9f0900609f09004e00010e0e01040104010100ff00");
        p[at] = (uint8_t)((mode == 1 ? 8 : 0) + k);
        p[at + 1] = (uint8_t)cells[k].pci;
        put_word(p + at + 3, centre);
        put_word(p + at + 7, cells[k].up ? centre : 0);
        put_word(p + at + 11, cells[k].ssb);
    }
    feed(0xB825, p, at);
}

/* "pcell" of every carrier as "PCI@SSB=true|false|null", comma-separated, in the order reported. */
static void check(const char *what, const char *wanted) {
    static char out[65536];
    char said[256] = "";
    write_stats(out, sizeof out, 1);
    const char *at = strstr(out, "\"nr\":[");
    while (at && (at = strstr(at, "\"pcell\":"))) {
        char word[8] = "";
        int pci = 0;
        unsigned channel = 0;
        sscanf(at, "\"pcell\":%7[a-z],\"pci\":%d,\"arfcn\":%u", word, &pci, &channel);
        snprintf(said + strlen(said), sizeof said - strlen(said), "%s%d@%u=%s", *said ? "," : "", pci, channel, word);
        at++;
    }
    const int ok = !strcmp(said, wanted);
    printf("%s %s: %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

#define CONFIG(mode, ...) config(mode, (struct configured[]){ __VA_ARGS__ }, (int)(sizeof((struct configured[]){ __VA_ARGS__ }) / sizeof(struct configured)))

int main(void) {
    CONFIG(2, { 219, HIGH, 1 });
    serving(219, HIGH);
    check("SA", "219@650688=true");
    CONFIG(1, { 219, HIGH, 1 }, { 219, LOW, 0 });
    check("a leg on the same cell", "219@650688=true,219@630624=false");
    CONFIG(1, { 219, LOW, 1 }, { 219, HIGH, 0 });
    check("the carriers swapped: the SA cell is an SCell", "219@630624=true,219@650688=false");
    CONFIG(1, { 220, LOW, 1 }, { 220, HIGH, 0 });
    check("another cell, which B823 never named", "220@630624=true,220@650688=false");
    CONFIG(1, { 219, LOW, 1 }, { 219, HIGH, 1 });
    check("a leg with uplink CA: neither tells", "219@630624=null,219@650688=null");
    CONFIG(2, { 219, LOW, 1 }, { 219, HIGH, 1 });
    serving(219, LOW);
    check("SA with uplink CA: B823's", "219@630624=true,219@650688=false");
    CONFIG(2, { 219, LOW, 1 }, { 219, HIGH, 1 });
    check("reconfigured since", "219@630624=true,219@650688=false");
    CONFIG(2, { 219, LOW, 1 }, { 220, HIGH, 0 });
    serving(220, HIGH);
    check("B823 after the configuration: the newer word", "219@630624=false,220@650688=true");
    puts(failed ? "FAILED" : "nr_pcell_test: ok");
    return failed;
}
