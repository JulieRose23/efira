/*
 * b18f_width_test.c: an LTE carrier's width from B18F where no B184 is logged (b18f() in diag_lte.h, put_lte_carrier() in
 * diag_stats.h). Logs of an X55 with four carriers: B3 1651 (20 MHz), B7 2850 (20), B1 100 (20) and
 * B3 1795 (10), all PCI 22; B18F 48 cut to its first 32 bytes. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/b18f_width_test test/b18f_width_test.c -lm && /tmp/b18f_width_test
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
#define main helper_main
#include "../efira-diagd.c"
#undef main

static int failed;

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

/* B193 v1, subpacket 0x19 v50: each carrier's serving cell. */
static const char *B193[] = {
    "010100001932b00073060000010000000f000000010002031610000090000000062a03000395810490e01600a2b5640061365a00b3855800"
    "73b53c004b166600208134122369f411238d741358431f0049a31800e8030000f0ffe7fff1fff4ff2d00230021002f000000000089370f00"
    "478a1a001f9b0900f17e0e003faf02002b7b0200d80a0000191900007b080000ac0c000030a90200256f0200b1000000230100005a0a0000"
    "ff0d000049090000070b0000",
    "010100001932b000220b000001000000030000000001ffff1612000090000000082a03000495810490941400256562002606000060099600"
    "00603a0026666200dd74f3122f0100002fbdf41208bb1d0000000000b7030000f0ffe6ff000000002b002400000000000000000023a34400"
    "028c7b01000000000000000080950300000000008b5100000d5b01000000000000000000888f030000000000b10000002f01000027130000"
    "5b1900000000000000000000",
    "010100001932b0006400000001000000030000000001ffff1614000090000000022a030001958104903c15004f9564004906000060099600"
    "00903c0049966400461945155401000054514515cab21d0000000000b6030000f5ffe7ff000000002d002300000000000000000095702100"
    "cd608c000000000000000000613f0300000000007027000081b0000000000000000000006853030000000000b10000005401000001100000"
    "7e1600000000000000000000",
    "010100001932b0000307000001000000030000000100ffff1616000090000000082a03000495810490141700c59563003906000060099600"
    "00903b00399663001659341113010000165964113ebb1d0000000000b7030000f5ffeeff000000002d00230000000000000000003de12100"
    "33dc1600000000000000000061a1020000000000161f00009818000000000000000000005ea9020000000000b100000016010000f50e0000"
    "ef0d00000000000000000000",
};

/* B18F 48, carriers 0-3: channel, PCI and width in resource blocks (100, 100, 100, 50). */
static const char *B18F[] = {
    "300000000000f80000000000b003000073060000010063050000000016006400",
    "300100000000000000000000b0000800220b0000010064050000000016006400",
    "300200000000000000000000b000080064000000010064050000000016006400",
    "300300000000000000000000b000080003070000010064050000000016003200",
};

static char out[65536];

/* The LTE carrier on [earfcn] in the last "stats": its "bw", or "none". */
static void check(const char *what, unsigned earfcn, const char *wanted) {
    char find[32], said[32] = "none";
    snprintf(find, sizeof find, "\"earfcn\":%u,", earfcn);
    const char *at = strstr(out, find), *end = at ? strchr(at, '}') : NULL, *bw = at ? strstr(at, "\"bw\":") : NULL;
    if (bw && bw < end) sscanf(bw + 5, "%31[-0-9.]", said);
    int ok = !strcmp(said, wanted);
    printf("%s %s: %u bw %s%s%s\n", ok ? "ok  " : "FAIL", what, earfcn, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

static void all(const char *what, const char *const wanted[4]) {
    static const unsigned EARFCN[4] = { 1651, 2850, 100, 1795 };
    write_stats(out, sizeof out, 1);
    for (int i = 0; i < 4; i++) check(what, EARFCN[i], wanted[i]);
}

int main(void) {
    for (int i = 0; i < 4; i++) feed(0xB193, 1, B193[i]);
    all("measured only", (const char *[]){ "none", "none", "none", "none" });
    /* B18F one byte short of its fields is not read. */
    for (int i = 0; i < 4; i++) {
        char cut[128];
        snprintf(cut, sizeof cut, "%.*s", 62, B18F[i]);
        feed(0xB193, 1, B193[i]);
        feed(0xB18F, 1, cut);
    }
    all("B18F cut short", (const char *[]){ "none", "none", "none", "none" });
    for (int i = 0; i < 4; i++) feed(0xB193, 1, B193[i]);
    for (int i = 0; i < 4; i++) feed(0xB18F, 1, B18F[i]);
    all("with B18F", (const char *[]){ "20.0", "20.0", "20.0", "10.0" });
    puts(failed ? "FAILED" : "b18f_width_test: ok");
    return failed;
}
