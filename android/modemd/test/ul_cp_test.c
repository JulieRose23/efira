/*
 * ul_cp_test.c: the uplink cyclic prefix from B164 (b164() in diag_lte.h), only on the PCell it came for
 * (put_lte_carrier() in diag_stats.h). The B164 is from an X52 (Telekom.de B3): version 40, normal
 * prefix; the B193s are an SM8250's (scell_index_test.c). Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/ul_cp_test test/ul_cp_test.c -lm && /tmp/ul_cp_test
 */
#include <sys/socket.h>
/* Bionic-only names (for the unused socket server); <android/dlext.h> and <sys/prctl.h> come from test/host. */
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

/* As logged at connection setup: the prefix's presence bit is bit 4 of byte 18, the prefix bit 5
 * (normal). Byte 17's bits 1 and 2 are SRS's presence and on bits. */
static const char *B164 = "28000000433291871180849ce73404c00702d000";
/* The same with the extended prefix, the same with SRS on (the prefix still normal), and as a version the helper does
 * not read. */
static const char *B164_EXTENDED = "28000000433291871180849ce73404c00702f000";
static const char *B164_SRS_ON = "28000000433291871180849ce73404c00706d000";
static const char *B164_OTHER_VERSION = "27000000433291871180849ce73404c00702f000";
/* An MSM8998's (version 2, SRS on): the prefix's bits are 137 and 138. */
static const char *B164_V2 = "02000000932d91870980849c671404c0991a0000";
/* Truncated before the prefix. */
static const char *B164_SHORT = "28000000433291871180849ce73404c007";

/* B193 v1, serving cell subpacket v48: PCell B3 1700/113, then PCell B8 3676/309 (scell_index_test.c). */
#define B193_HEAD "0101000019309c00"
#define B193_B8_CELL "000000008f01000068690100b4b4780c8fd915007ad55a00b00500006009960000d03200ad055b002bad94133901000039e53416ab9a160000000000d3020000fafff6ff000000002a002d0000000000000020ed9e725d000b9abb008e590300000000006c9d0000d9240100a47f0300000000000000000039010000f2150000ab1800000000000000000000"
#define B193_B3_CELL "00009001000068690100b4b4800c9089150066b546006d0400000555450000202e00626556007ae94517740100007ae99517a8b20d0000000000a8020000f5ff0500000000002c002c00000000000000f0da4cb47b022eca1c00e1b50200000000001803030053160000e99f020000000000000000007a010000df1c00007d0d00000000000000000000"
static const char *B193_B3 = B193_HEAD "a4060000010003000001ffff" "7110" B193_B3_CELL;
static const char *B193_B8 = B193_HEAD "5c0e0000010003000001ffff" "3511" B193_B8_CELL;

static void feed(uint16_t code, const char *hex) {
    uint8_t f[2048];
    int n = (int)strlen(hex) / 2;
    for (int i = 0; i < n; i++) sscanf(hex + 2 * i, "%2hhx", &f[12 + i]);
    f[0] = (uint8_t)(n + 12); f[1] = (uint8_t)((n + 12) >> 8);
    f[2] = (uint8_t)code; f[3] = (uint8_t)(code >> 8);
    memset(f + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(1, 1, f, n + 12);
    pthread_mutex_unlock(&lock);
}

static char out[65536];
static int failed;

static void stats(void) { write_stats(out, sizeof out, 1); }

/* Checks the PCell entry's "ul_ecp": "true", "false" or "none". */
static void check(const char *what, const char *pci, const char *wanted) {
    char said[16] = "none", key[32];
    const char *at = strstr(out, "{\"slot\":0,");
    const char *end = at ? strstr(at + 1, "{\"slot\":") : NULL;
    const char *ecp = at ? strstr(at, "\"ul_ecp\":") : NULL;
    if (ecp && (!end || ecp < end)) sscanf(ecp + 9, "%15[a-z]", said);
    snprintf(key, sizeof key, "\"pci\":%s,", pci);
    int on_cell = at && strstr(at, key) && (!end || strstr(at, key) < end);
    int ok = on_cell && !strcmp(said, wanted);
    printf("%s %s: ul_ecp %s%s%s%s\n", ok ? "ok  " : "FAIL", what, said, on_cell ? "" : " (not on that PCell)", ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    feed(0xB193, B193_B3);
    stats();
    check("before B164", "113", "none");
    feed(0xB164, B164);
    feed(0xB193, B193_B3);
    stats();
    check("B164 of the Mi", "113", "false");
    feed(0xB164, B164_SRS_ON);
    feed(0xB193, B193_B3);
    stats();
    check("with SRS on", "113", "false");
    feed(0xB164, B164_V2);
    feed(0xB193, B193_B3);
    stats();
    check("version 2", "113", "false");
    feed(0xB193, B193_B3);
    stats();
    check("the same cell later", "113", "false");
    /* Another PCell without its own B164: none (the prefix stays with 113). */
    feed(0xB193, B193_B8);
    stats();
    check("another PCell", "309", "none");
    feed(0xB164, B164_EXTENDED);
    feed(0xB193, B193_B8);
    stats();
    check("its own B164, extended", "309", "true");
    /* An unreadable B164 leaves the previous value. */
    feed(0xB164, B164_OTHER_VERSION);
    feed(0xB164, B164_SHORT);
    feed(0xB193, B193_B8);
    stats();
    check("another version and a cut one", "309", "true");
    return failed;
}
