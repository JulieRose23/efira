/*
 * x75_uplink_test.c: the LTE uplink logs of an X75, B16D version 51 (records of 44 bytes, 56 with carrier aggregation's
 * flag) and B16E version 49 (16 bytes), b16d() and b16e() in diag_lte.h. The records are the phone's own. Runs on the
 * computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/x75_uplink_test test/x75_uplink_test.c -lm && /tmp/x75_uplink_test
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
#define main helper_main
#include "../efira-diagd.c"
#undef main

/* A PCell measured, so that the answer has its carrier. */
static const char *B193 = "0101000019309c00" "a4060000010003000001ffff" "7110"
    "00009001000068690100b4b4800c9089150066b546006d0400000555450000202e00626556007ae94517740100007ae99517a8b20d0000000000a8020000f5ff0500000000002c002c00000000000000f0da4cb47b022eca1c00e1b50200000000001803030053160000e99f020000000000000000007a010000df1c00007d0d00000000000000000000";


#define PUSCH  "51b74900c103010000004000120040102d81000000c0b045a0fa0c0e181818004a0900003f00000055150000"          /* MCS 2 */
#define REPEAT "d7419400115002000000c03d1200b0100481000000c0b045a0aa090e19191919441400003f00000055150000"          /* MCS 2, sent again */
#define LONGER "b416b100f19301020000000000000000000000000000000062004010b307000000c0b045a6aa490e19191900af1400003f00000055150000"   /* MCS 0, 56 bytes */
#define PUCCH  "6444ef00d01c04000000403e316c810000000000000000000000000018181800090900003f00000055150000"          /* -7 dBm */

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

static int failed;

/* The PCell's figures in a new "stats" answer, as "mcs repeats-% PUCCH-dBm PUSCH-dBm". */
static void check(const char *what, const char *wanted) {
    static const char *KEYS[] = { "ul_mcs", "ul_bler", "ul_pucch", "ul_pwr" };
    static char out[65536];
    char said[128] = "";
    feed(0xB193, B193);
    write_stats(out, sizeof out, 1);
    const char *at = strstr(out, "{\"slot\":0,"), *end = at ? strchr(at, '}') : NULL;
    for (int i = 0; i < 4; i++) {
        char key[16], value[16] = "none";
        snprintf(key, sizeof key, "\"%s\":", KEYS[i]);
        const char *v = at ? strstr(at, key) : NULL;
        if (v && v < end) sscanf(v + strlen(key), "%15[-0-9.]", value);
        snprintf(said + strlen(said), sizeof said - strlen(said), "%s%s", i ? " " : "", value);
    }
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    feed(0xB16D, "333c0204" PUSCH PUCCH REPEAT LONGER);
    feed(0xB16E, "310a0002182da101ad0058008600810b00000000a80e2001b90058000100800b00000000");
    check("B16D v51, B16E v49", "1.33 33.33 -7.00 1.00");
    feed(0xB16D, "333c0202" PUSCH PUCCH "00");
    feed(0xB16E, "310a0002182da101ad0058008600810b00000000a80e2001b90058000100800b000000");
    check("logs that do not end with their records", "none none none none");
    puts(failed ? "FAILED" : "x75_uplink_test: ok");
    return failed;
}
