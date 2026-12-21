/*
 * gsm_cell_test.c: the GSM cell the modem selected (0x5134) and the cells around it (0x5071) in the "gsm" stats
 * (diag_gsm.h). Made-up values in the logs' layouts: CI little-endian, LAC big-endian as in the LAI.
 * Runs on the computer (in android/modemd):
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I test/host -o /tmp/gsm_cell_test test/gsm_cell_test.c -lm && /tmp/gsm_cell_test
 */
#include <sys/socket.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#include <time.h>
static long long test_ms = 2000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static int failed;
static char out[65536];

static void feed(uint16_t code, const uint8_t *body, int n) {
    uint8_t f[512];
    memcpy(f + 12, body, (size_t)n);
    f[0] = (uint8_t)(n + 12); f[1] = (uint8_t)((n + 12) >> 8);
    f[2] = (uint8_t)code; f[3] = (uint8_t)(code >> 8);
    memset(f + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(1, 1, f, n + 12);
    pthread_mutex_unlock(&lock);
}

static void expect(const char *what, const char *needle, int wanted) {
    int ok = (strstr(out, needle) != NULL) == wanted;
    printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    if (!ok) fprintf(stderr, "  %s '%s' in:\n%s\n", wanted ? "expected" : "did not expect", needle, out);
    failed |= !ok;
}

int main(void) {
    test_ms += 1000;
    write_stats(out, sizeof out, 1);

    /* ARFCN 17 (band 8), NCC 3, BCC 5, CI 0x5678, MCC 262, MNC 01, LAC 0x1234. */
    const uint8_t cell[13] = { 0x11, 0x80, 3, 5, 0x78, 0x56, 0x62, 0xF2, 0x10, 0x12, 0x34, 0, 0xFF };
    feed(0x5134, cell, sizeof cell);
    /* The cell alone, with nothing measured lately, is not GSM service. */
    test_ms += 1000;
    write_stats(out, sizeof out, 1);
    expect("0x5134 alone", "\"gsm\"", 0);

    /* Two cells around: ARFCN 20 (GSM 900) at -80.5 dBm, BSIC 0x2C decoded; ARFCN 700 (DCS 1800) at -101 dBm, BSIC unknown. */
    uint8_t around[25] = { 2 };
    uint8_t *a = around + 1;
    a[0] = 20; a[1] = 0x80; a[2] = (uint8_t)(-1288 & 0xFF); a[3] = (uint8_t)((-1288 >> 8) & 0xFF); a[4] = 1; a[5] = 0x2C;
    a += 12;
    a[0] = 700 & 0xFF; a[1] = (uint8_t)(0x90 | 700 >> 8); a[2] = (uint8_t)(-1616 & 0xFF); a[3] = (uint8_t)((-1616 >> 8) & 0xFF);
    feed(0x5071, around, sizeof around);
    test_ms += 1000;
    write_stats(out, sizeof out, 1);
    expect("0x5134 cell", "\"cell\":[17,29,\"262\",\"01\",4660,22136,900]", 1);
    expect("0x5071 cells around", "\"around\":[[20,-80.5,44,900],[700,-101.0,-1,1800]]", 1);

    /* A three-digit MNC (310 260) on GSM 850, and a length that is not 1 + 12 per cell: the list is kept as it was. */
    const uint8_t three[13] = { 190, 0xB0, 7, 7, 0x01, 0x00, 0x13, 0x00, 0x62, 0x00, 0x2A, 0, 0xFF };
    feed(0x5134, three, sizeof three);
    feed(0x5071, around, sizeof around - 1);
    test_ms += 1000;
    write_stats(out, sizeof out, 1);
    expect("three-digit MNC", "\"cell\":[190,63,\"310\",\"260\",42,1,850]", 1);
    expect("cells around kept", "\"around\":[[20,-80.5,44,900],", 1);

    /* Ten seconds without 0x5071: the list goes, and with it the GSM object (nothing else was measured). */
    test_ms += 11000;
    write_stats(out, sizeof out, 1);
    expect("cells around held 10 s", "\"around\"", 0);

    puts(failed ? "FAILED" : "gsm_cell_test: ok");
    return failed;
}
