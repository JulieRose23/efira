/*
 * service_loss_test.c: a lost LTE cell is not kept from B184's list, nor the NR leg beside it. The list outlives its cell:
 * the modem repeated it, unchanged, 0.7 ms before EMM said "no cell available". A PCell still measured keeps its SCells:
 * where logs name no SIM, the loss may be the other SIM's. Real B193 and B184 records of a dual-SIM X65's second SIM;
 * the EMM states (0xB0EE) carry no identity. Runs on the computer (in android/modemd):
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I test/host -o /tmp/service_loss_test test/service_loss_test.c -lm && /tmp/service_loss_test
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
/* The helper's clock, moved by hand: how long a measured cell holds counts in it. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = (test_ms % 1000) * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static int failed;
static int named = 1;                 /* whether logs name their SIM; without it every log is SIM 1's */
static char out[1 << 16];

static void feed(unsigned code, int sub, const char *hex, int size) {
    int n = (int)strlen(hex) / 2;
    if (size < n) size = n;
    uint8_t *p = calloc(1, (size_t)size + LOG_HEADER);
    for (int i = 0; i < n; i++) { unsigned v = 0; sscanf(hex + 2 * i, "%2x", &v); p[LOG_HEADER + i] = (uint8_t)v; }
    p[0] = (uint8_t)(size + LOG_HEADER); p[1] = (uint8_t)((size + LOG_HEADER) >> 8);
    p[2] = (uint8_t)code; p[3] = (uint8_t)(code >> 8);
    pthread_mutex_lock(&lock);
    decode_locked(named ? sub : 1, named, p, size + LOG_HEADER);
    pthread_mutex_unlock(&lock);
    free(p);
}

/* B193: the serving cell 6400/423, measured */
static const char *B193 =
    "010100001939b0000019000001000000030000000001ffffa78100006c1900004e930100a7c9600b6ccd090083022d00d702000060099600"
    "00000500d0822d0030c0e0099e0000009e787209d210060000000000d2000000160017000000000035003600000000000000000001000000"
    "b528000000000000000000001845060000000000010000001700000000000000000000003884490000000000000000009e000000eeeaffff"
    "e6f5ffff0000000000000000";
/* B184 v50 of the same cell without SCells; the rest of its 328 bytes is zero */
static const char *B184 =
    "320600068a01000000190000a701143295000000ba05000099010000000000004b2700000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000000000000000000000000000000095000000ba05000099010000000000004b27000000000000"
    "0428";
/* B184 v48 (synthetic): the same PCell with one SCell, 3676/309 on band 8, activated */
static const char *B184_CA = "300001000000000000190000a7011405000000005c0e00003501080202000001";

/* B825 of another X65: connected, one cell, PCI 820 on n78; its connectivity mode in the middle (2 SA, 1 NSA, made from
 * it), its global identity zeroed */
#define CONFIG(mode) "0300030000000000000000000201" mode "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" \
    "00000001000100004e000101003403e8a4090000000000a0a409004e00010311010200"
/* B97F: carrier 0 serves on PCI 820 */
#define SERVING "090002000000b12f01140000310b000000000000a0a40900000134030002000060d7ffff40d0ffffffffffffffff0000ffffffff3403" \
    "f6010400000064daffffd2faffff02000000000000000000000078472d0d298dd904d3d9ffff69daffff64daffffd2faffff0000000000000000" \
    "0300000000000000000000008849e311d9a6d9042dd9ffff71d9ffff6cd9ffffd6faffff00000000000000000000000000000000000000007853" \
    "2c022951d90466d4ffff5dd3ffff63d4ffffe5faffff0000000000000000050000000000000000000000f8061850dce2d90423d2ffffa7cfffff" \
    "75d2ffffdbfaffff0000000000000000"
/* An EMM state log of a SIM: state 1 deregistered, 2 registering, 3 registered, 4 updating, 5 requesting. */
static void emm(int sub, int state, int substate) {
    char hex[16];
    snprintf(hex, sizeof hex, "02%02x%02x00", (unsigned)state, (unsigned)substate);
    feed(0xB0EE, sub, hex, 19);
}

static void check(const char *what, int sub, const char *text, int wanted) {
    write_stats(out, sizeof out, sub);
    int got = strstr(out, text) != NULL;
    printf("%s %s\n", got == wanted ? "ok  " : "FAIL", what);
    failed |= got != wanted;
}

#define PCELL "\"earfcn\":6400,\"pci\":423"
#define SCELL "\"earfcn\":3676,\"pci\":309"
#define LEG "\"pci\":820"

int main(void) {
    emm(2, 3, 0);
    feed(0xB193, 2, B193, 0);
    feed(0xB184, 2, B184, 328);
    check("a measured cell", 2, PCELL, 1);
    test_ms += HOLD_MS + 1000;
    emm(2, 3, 0);
    check("in service the list keeps the cell between measurements", 2, PCELL, 1);

    feed(0xB184, 2, B184, 328);
    emm(1, 3, 3);
    check("the other SIM's loss is its own", 2, PCELL, 1);
    emm(2, 3, 3);
    check("no cell available, the list just repeated", 2, PCELL, 0);
    /* A search alternates with these; neither is a cell. */
    static const int SEARCH[][2] = { { 3, 1 }, { 3, 4 }, { 3, 5 }, { 1, 1 }, { 1, 3 }, { 1, 2 }, { 1, 6 } };
    for (size_t i = 0; i < sizeof SEARCH / sizeof SEARCH[0]; i++) {
        emm(2, SEARCH[i][0], SEARCH[i][1]);
        check("still searching", 2, PCELL, 0);
    }
    feed(0xB193, 2, B193, 0);
    check("a cell measured during the search", 2, PCELL ",\"state\":2,\"band\":20,\"bw\":10.0", 1);
    test_ms += HOLD_MS + 1000;
    emm(2, 1, 3);
    check("and lost again", 2, PCELL, 0);

    static const int SERVED[][2] = { { 1, 4 }, { 1, 5 }, { 2, 0 }, { 3, 0 }, { 4, 0 }, { 5, 0 } };
    for (size_t i = 0; i < sizeof SERVED / sizeof SERVED[0]; i++) {
        emm(2, 3, 3);
        emm(2, SERVED[i][0], SERVED[i][1]);
        check("a cell again", 2, PCELL, 1);
    }

    feed(0xB825, 2, CONFIG("01"), 0);
    check("the leg beside LTE", 2, LEG, 1);
    emm(2, 3, 3);
    check("goes with its anchor", 2, LEG, 0);
    feed(0xB97F, 2, SERVING, 0);
    check("a carrier measured after the anchor went is NR on its own", 2, LEG, 1);
    test_ms += HOLD_MS + 1000;
    check("and goes when it is measured no more", 2, LEG, 0);
    feed(0xB825, 2, CONFIG("02"), 0);
    check("NR on its own needs no LTE cell", 2, LEG, 1);

    /* Logs that name no SIM: the second SIM's EMM comes as the first's. */
    named = tags_seen = 0;
    emm(1, 3, 0);
    feed(0xB193, 1, B193, 0);
    feed(0xB184, 1, B184_CA, 0);
    check("an SCell on the list", 1, SCELL, 1);
    emm(2, 3, 3);
    check("stays while its PCell is measured, whoever lost a cell", 1, SCELL, 1);
    test_ms += LIVE_MS - 1000;
    feed(0xB193, 1, B193, 0);
    test_ms += LIVE_MS - 1000;
    check("and stays with each measurement", 1, SCELL, 1);
    test_ms += HOLD_MS + 1000;
    check("goes once the PCell is measured no more", 1, SCELL, 0);
    check("and the PCell with it", 1, PCELL, 0);
    printf(failed ? "service_loss_test: FAILED\n" : "service_loss_test: ok\n");
    return failed;
}
