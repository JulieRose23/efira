/*
 * old_lte_test.c: LTE logs of a Snapdragon 435, a Snapdragon 820 / MSM8996 and a
 * Snapdragon 835 / MSM8998 in their old versions: channel state reports B14D 24 and B14E 23, the
 * uplink's B16D 26 (32-byte records), B16D 33 (48-byte records) and B16E 25, the downlink's B173 5 (which names no
 * modulation) and B126 104 (56-byte single-record PDSCH demapper config, identical to 103). The records are the phones' own.
 * Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/old_lte_test test/old_lte_test.c -lm && /tmp/old_lte_test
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


#define PUSCH  "9132a6010000000000000000f20001005f14184047808e020000000098170000"          /* MCS 20 */
#define REPEAT "41bda5010000000000000000f2000100041528404780ce0300000000b2170000"          /* MCS 30: sent again */
#define PUCCH  "3a8e7c0000000000f20000000000000000000000000000019317000000000000"          /* -7 dBm */
/* CQI 7 and 4, matrix 1; rank 2; a subband's report. */
#define WIDE    "1869ae040d1c051000000000"
#define RANK    "18e7af068d00001000000000"
#define SUBBAND "18e485630a35001000000000"
/* Asked for with a grant: mode 3-1, rank 2, CQI 9 and 8, matrix 1. */
#define ASKED "17c71c032d111140766677aaaaac09849799a97999080000000000000000000000000000"

/* Real B16D v33 logs from an MSM8998: 48-byte records with PUSCH (carrier 0, retx 0 / MCS 0, ant 1) +
 * PUCCH (-8 dBm), and a second log with two repeats (retx 1 / MCS 1, retx 3 / MCS 0) + PUCCH (23 dBm). */
#define B16D_V33_NEW "210000025ab2cf00e15a1c00000000000000000000000000000000000000c3160668d0e0803e033a0000000017170000a1010000d7b6d3005e23fc20000000000000000000000000c3160a0000000000000000000000000017170000a401000000000000"
#define B16D_V33_RETX "21000003fc776900f14e2d00000000000000000000000000000000000000c3161780d8e04172013a0100000017170000b4f3ffff12206c00e0a10b00000000000000000000000000c316000000000000000000001400000117170000b2f3ffff0000000048676c00014f1d00000000000000000000000000000000000000c3161780d8204372013a0000000017170000b2f3ffff"

/* Real B126 v104 logs from an MSM8996: 56-byte single-record PDSCH demapper configuration (same layout as
 * v103). TM3 rank-2 (own C-RNTI, 2x2), TM2 rank-1 (own C-RNTI, 2x2), and an SI-RNTI (5) broadcast record to ignore. */
#define B126_V104_TM3 "6887890120473045300000000000000000000000000000003000000000000000000000000000000000030000380000103800800000000000"
#define B126_V104_TM2 "6887713a734b3005300000000000000000000000000000003000000000000000000000000000000001020000200000100000800000000000"
#define B126_V104_SI  "68b50a51ffff35053f0000000000000000000000000000003f00000000000000000000000000000001020000900000100000000000000000"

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

/* The PCell's [keys] in a new "stats" answer, their values one after another. */
static void check(const char *what, const char *keys, const char *wanted) {
    static char out[65536];
    char said[256] = "", names[128], *rest = names;
    feed(0xB193, B193);
    write_stats(out, sizeof out, 1);
    const char *at = strstr(out, "{\"slot\":0,"), *end = at ? strstr(at, "{\"slot\":1,") : NULL;
    snprintf(names, sizeof names, "%s", keys);
    for (char *name; (name = strsep(&rest, " "));) {
        char key[24], value[48] = "none";
        snprintf(key, sizeof key, "\"%s\":", name);
        const char *v = at ? strstr(at, key) : NULL;
        if (v && (!end || v < end)) {
            v += strlen(key);
            if (*v == '[') sscanf(v, "%40[^]]", value);
            else sscanf(v, "%40[^,}]", value);
        }
        snprintf(said + strlen(said), sizeof said - strlen(said), "%s%s", said[0] ? " " : "", value);
    }
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    feed(0xB16D, "1a3c0003" PUSCH PUCCH REPEAT);
    feed(0xB16E, "19000002888506200300c018fa83810b8887042002120019fa03810b");
    check("B16D v26, B16E v25", "ul_mcs ul_bler ul_pucch ul_pwr", "20.00 50.00 -7.00 2.50");

    /* B16D v33 (MSM8998): truncated log ignored; two full logs give 3 PUSCH (2 repeats, MCS 0, 1, 0), PUCCH -8 & 23, 1 ant. */
    feed(0xB16D, B16D_V33_NEW "00");
    check("B16D v33 wrong length", "ul_mcs ul_bler ul_pucch", "none none none");
    feed(0xB16D, B16D_V33_NEW);
    feed(0xB16D, B16D_V33_RETX);
    check("B16D v33 PUSCH+PUCCH", "ul_mcs ul_bler ul_pucch ul_ant", "0.33 66.67 7.50 1");

    feed(0xB14D, WIDE);
    feed(0xB14D, RANK);
    feed(0xB14D, SUBBAND);
    check("B14D v24", "cqi0 cqi1 pmi ri", "7.0 4.0 1 2");
    feed(0xB14E, ASKED);
    check("B14E v23", "cqi0 cqi1 pmi ri", "9.0 8.0 1 2");
    /* The oldest B14D counts its types from 0 in two bits: the same wideband report, 2 written as 1. */
    feed(0xB14D, "0269ae080d1c051000000000");
    check("B14D v2", "cqi0 cqi1 pmi ri", "7.0 4.0 1 2");

    /* Two blocks, MCS 13 and 0: 16QAM and QPSK; then a repeat's MCS 31, 64QAM. */
    feed(0xB173, "0502000085160c020100800058010d0c0000000000000000a8160402010081000e0000040000000000000000");
    feed(0xB173, "0501000085160c020100800058011f0c0000000000000000");
    check("B173 v5", "mods", "[1,1,1,0,0");

    /* B126 v104 (MSM8996): two TM3 rank-2 + one TM2 rank-1 own records, plus one SI-RNTI record ignored. */
    feed(0xB126, B126_V104_TM3);
    feed(0xB126, B126_V104_TM3);
    feed(0xB126, B126_V104_TM2);
    feed(0xB126, B126_V104_SI);
    check("B126 v104", "tx rx tm rank ranks", "2 2 3 2 [1,2,0,0");
    /* The same records under the versions that keep these fields at the same bits. */
    static const int same_places[] = { 24, 25, 26, 27, 28, 101, 102, 103 };
    for (unsigned i = 0; i < sizeof same_places / sizeof *same_places; i++) {
        static const char *const records[] = { B126_V104_TM3, B126_V104_TM3, B126_V104_TM2, B126_V104_SI };
        char name[16], log[256];
        for (unsigned k = 0; k < sizeof records / sizeof *records; k++) {
            snprintf(log, sizeof log, "%02x%s", same_places[i], records[k] + 2);
            feed(0xB126, log);
        }
        snprintf(name, sizeof name, "B126 v%d", same_places[i]);
        check(name, "tx rx tm rank ranks", "2 2 3 2 [1,2,0,0");
    }
    puts(failed ? "FAILED" : "old_lte_test: ok");
    return failed;
}
