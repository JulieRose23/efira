/*
 * b17f_search_test.c: 0xB17F records of a PLMN search do not become the serving LTE cell, do not move its timing
 * advance and do not turn NR SA into NSA. The modem writes 0xB17F for each cell it evaluates, so it is neither read nor
 * subscribed. Real records of the second SIM of a dual-SIM X65: its PCell 6400/423 (B193 v1, subpacket 0x19 v57), the
 * random access response with its timing advance (B168), then, with B193 silent for 3.5 s, the B17F v5 records of two
 * cells the search read; and a real B17F v5 of another phone's search fed while a made-up NR SA cell serves. Runs on
 * the computer (in android/modemd):
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I test/host -o /tmp/b17f_search_test test/b17f_search_test.c -lm && /tmp/b17f_search_test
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
/* The helper's clock, moved by hand: the hold windows (LIVE_MS, REBIND_MS) count in it. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = (test_ms % 1000) * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static int failed;
static char out[1 << 16];

/* Feeds one log as libdiag hands it over: [u16 length][u16 code][u64 time], then [hex] as the payload. */
static void feed(unsigned code, int sim, const char *hex) {
    int n = (int)strlen(hex) / 2;
    uint8_t *p = malloc((size_t)n + LOG_HEADER);
    for (int i = 0; i < n; i++) { unsigned v = 0; sscanf(hex + 2 * i, "%2x", &v); p[LOG_HEADER + i] = (uint8_t)v; }
    p[0] = (uint8_t)(n + LOG_HEADER); p[1] = (uint8_t)((n + LOG_HEADER) >> 8);
    p[2] = (uint8_t)code; p[3] = (uint8_t)(code >> 8);
    memset(p + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(sim, 1, p, n + LOG_HEADER);
    pthread_mutex_unlock(&lock);
    free(p);
}

static void check(int ok, const char *what) { printf("%s %s\n", ok ? "ok  " : "FAIL", what); failed |= !ok; }

/* The value of a JSON key in [out] as text, or "none". */
static void value_of(const char *key, char *v, int size) {
    char pat[40];
    snprintf(pat, sizeof pat, "\"%s\":", key);
    snprintf(v, (size_t)size, "none");
    char *at = strstr(out, pat);
    if (!at) return;
    at += strlen(pat);
    if (*at == '"') at++;
    int i = 0;
    while (i < size - 1 && at[i] && at[i] != '"' && at[i] != ',' && at[i] != '}') { v[i] = at[i]; i++; }
    v[i] = 0;
}

/* B193 v1, serving cell subpacket 0x19 v57: PCell 6400/423. */
static const char *B193 = "010130751939b0000019000001000000030000000001ffffa78100008a15000054930100aac9500c8a8d0e007d633b00a30300006009960000601300b6633b00ecb0730ff7000000f7dc730f47790a00000000004f0100000f000e0000000000350036000000000000000000cc63000020e801000000000000000000b8f5070000000000ae000000a30100000000000000000000f06451000000000000000000f70000006cfeffff210200000000000000000000";
/* B168 random access response: timing advance 7. */
static const char *RAR = "1800dcaa08e950ef88510700";
/* B17F v5 of cells a PLMN search evaluated, each read right after that cell's system information. */
static const char *SEARCH[] = {
    "0501000038180000c50e00007bb227007bb227003ef8e0033e3403004aadf60000000000900d0000",   /* 6200/197 */
    "050100009c1800009e0e0000c6622c00c6622c00a8a0820aa8b402004aad16010000000089140000",   /* 6300/158 */
};

static void lte_search(void) {
    char ta[32], ta2[32];
    feed(0xB193, 2, B193);
    feed(0xB168, 2, RAR);
    write_stats(out, sizeof out, 2);
    check(strstr(out, "\"earfcn\":6400,\"pci\":423") != NULL, "PCell 6400/423 from B193");
    value_of("lte_ta", ta, sizeof ta);
    check(!strcmp(ta, "7"), "timing advance 7");
    for (int s = 1; s <= 10; s++) { test_ms += 1000; feed(0xB193, 2, B193); }
    test_ms += 3500;                                   /* B193 silent past LIVE_MS, as when a search starts */
    for (int i = 0; i < 2; i++) {
        feed(0xB17F, 2, SEARCH[i]);
        test_ms += 700;
        write_stats(out, sizeof out, 2);
        check(strstr(out, "\"earfcn\":6200") == NULL && strstr(out, "\"earfcn\":6300") == NULL, "a searched cell is not the PCell");
    }
    check(sims[1].lte[0].seen.cell.channel == 6400 && sims[1].lte[0].seen.cell.pci == 423, "the measured PCell stays 6400/423");
    test_ms += 6000;                                   /* past REBIND_MS: a moved PCell would drop the timing advance */
    feed(0xB193, 2, B193);
    write_stats(out, sizeof out, 2);
    value_of("lte_ta", ta2, sizeof ta2);
    printf("     TA before %s, after %s\n", ta, ta2);
    check(!strcmp(ta2, "7"), "timing advance still tied to the PCell");
}

/* B825: connected, one cell, PCI 820 on n78; its connectivity mode in the middle (2 SA), its global identity zeroed. */
#define CONFIG(mode) "0300030000000000000000000201" mode "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" \
    "00000001000100004e000101003403e8a4090000000000a0a409004e00010311010200"
/* B97F: carrier 0 serves on PCI 820. */
#define SERVING(pci) "090002000000b12f01140000310b000000000000a0a409000001" pci "0002000060d7ffff40d0ffffffffffffffff0000ffffffff" pci \
    "f6010400000064daffffd2faffff02000000000000000000000078472d0d298dd904d3d9ffff69daffff64daffffd2faffff0000000000000000" \
    "0300000000000000000000008849e311d9a6d9042dd9ffff71d9ffff6cd9ffffd6faffff00000000000000000000000000000000000000007853" \
    "2c022951d90466d4ffff5dd3ffff63d4ffffe5faffff0000000000000000050000000000000000000000f8061850dce2d90423d2ffffa7cfffff" \
    "75d2ffffdbfaffff0000000000000000"
/* B17F v5 of an LTE cell 3048/38 a PLMN search evaluated. */
static const char *SEARCH_SA = "05010000e80b0000260e00006bb336006bb33600cd34d30ccd9405004aad6e010000000010120000";

static void sa_search(void) {
    char mode[16];
    test_ms += 60000;
    feed(0xB825, 1, CONFIG("02"));
    feed(0xB97F, 1, SERVING("3403"));
    write_stats(out, sizeof out, 1);
    value_of("nr_mode", mode, sizeof mode);
    check(!strcmp(mode, "SA"), "SA before");
    test_ms += 500;
    feed(0xB17F, 1, SEARCH_SA);
    write_stats(out, sizeof out, 1);
    value_of("nr_mode", mode, sizeof mode);
    printf("     nr_mode right after B17F: %s\n", mode);
    check(!strcmp(mode, "SA"), "SA right after the searched cell");
    test_ms += 200;
    feed(0xB97F, 1, SERVING("3403"));
    test_ms += 300;
    write_stats(out, sizeof out, 1);
    value_of("nr_mode", mode, sizeof mode);
    check(!strcmp(mode, "SA") && strstr(out, "\"earfcn\":3048") == NULL, "a searched LTE cell leaves SA as it is");
}

int main(void) {
    lte_search();
    sa_search();
    check(code_index(0xB17F) < 0, "0xB17F not subscribed");
    puts(failed ? "FAILED" : "b17f_search_test: ok");
    return failed;
}
