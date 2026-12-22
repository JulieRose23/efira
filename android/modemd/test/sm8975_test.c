/*
 * sm8975_test.c: NR logs of a Snapdragon SM8975 (Android 17, Telekom.de SA n78 + n28 + n1) in
 * the versions it writes (B887 5.0, B883 5.2, B884 5.0, B825 3.11; layouts/diag_layouts.txt), through the helper's
 * readers. test/sm8975_logs.txt is 40 ms of a download test from the phone's log (replay format, see
 * test/diag_replay.c; B825's cell global identity zeroed, nothing reads it). Expected values were derived from the
 * layouts apart from the readers: per carrier the configured band, bandwidth, SCS and layers; downlink BLER, MCS, RBs,
 * layers, modulation and receivers; uplink MCS, RBs and powers. Then LTE (test/sm8975_lte_logs.txt: a quarter second
 * from the phone's modem log, B16D 53 and B115 128 among them) and the RTP of a VoLTE call (0x1568 version 22).
 * Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/sm8975_test test/sm8975_test.c -lm && /tmp/sm8975_test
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
/* The helper runs on the test's clock: each reading advances 1 ms, "tick" lines advance it more. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; test_ms += 1; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static char out[262144];
static int failed;

/* Checks that carrier [cc]'s object contains [text]. */
static void has(int cc, const char *text) {
    char carrier[32];
    snprintf(carrier, sizeof carrier, "{\"cc\":%d,", cc);
    const char *from = strstr(out, carrier), *to = from ? strstr(from + 1, "{\"cc\":") : NULL, *at = from ? strstr(from, text) : NULL;
    int ok = at && (!to || at < to);
    printf("%s carrier %d: %s\n", ok ? "ok  " : "FAIL", cc, text);
    failed |= !ok;
}

/* Feeds one log as libdiag hands it over: [u16 length][u16 code][u64 time], then [hex] as the payload. */
static void feed(unsigned code, int sim, const char *hex) {
    int n = 0;
    while (hex[2 * n] && hex[2 * n + 1] && hex[2 * n] != '\n') n++;
    uint8_t *p = malloc((size_t)n + LOG_HEADER);          /* exactly header + payload */
    for (int i = 0; i < n; i++) { unsigned v = 0; sscanf(hex + 2 * i, "%2x", &v); p[LOG_HEADER + i] = (uint8_t)v; }
    p[0] = (uint8_t)(n + LOG_HEADER); p[1] = (uint8_t)((n + LOG_HEADER) >> 8);
    p[2] = (uint8_t)code; p[3] = (uint8_t)(code >> 8);
    memset(p + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(sim, 1, p, n + LOG_HEADER);
    pthread_mutex_unlock(&lock);
    free(p);
}

/* The phone's B884 5.0 with a PRACH block, 80 ms after the access trigger: 32.0 dBm requested, 24.7 dBm the
 * phone's maximum. */
static const char PRACH_B884[] = "00000500000000010100bc030100000059250000010000001040815200700f40000080640100180c";

/* The phone's B97F 3.3 with two layers, n78 (PCI 651) and n28 (PCI 412), each with its serving cell's receivers in
 * the block (two of six measured: SNR 8.0 and 11.5, 3.0 and −1.0 dB); cell SNR 12.5 and 3.0 dB. */
static const char TWO_LAYER_B97F[] = "030003000084013e021400003ffcffff01000000e0ca090000038b0200000600eec7ffff00040000070000003acaffffc005000005000000000000000080ffff04000000000000000080ffff08000000000000000080ffff09000000000000000080ffff0e000000ffffffffffff0000ffffffff8b02c003070000000ecaffffa7faffff400600000000010000000000000000009bfcd97ee0660f07eec7ffff3acaffff4efaffffa8faffff00000000000000000000000000000000000000000000000000000000000000000ecaffffa7faffff00000000000000000600010000000000000000009b486c73e01a10077fc2ffffe3c5ffffd2f8ffff14faffff0000000000000000000000000000000000000000000000000000000000000000b5c5ffff09faffff0000000000000000010001000000000000000000eb76387d90800f07adc3ffffa5c5ffffe6f8fffff9f9ffff000000000000000000000000000000000000000000000000000000000000000082c5ffffe1f9ffff0000000000000000050001000000000000000000ebfe997590f80f0735c2ffffd4c3ffff0af8ffff70f8ffff0000000000000000000000000000000000000000000000000000000000000000bdc3ffff7df8ffff00000000000000000200010000000000000000009bc00a7be0a20f07d7c0ffffa9c3ffff94f6ffffbff8ffff000000000000000000000000000000000000000000000000000000000000000087c3ffffbaf8ffff0000000000000000030001000000000000000000eb3a697990bc0f075dc1ffffbdc2ffff0ff7ffff67f8ffff0000000000000000000000000000000000000000000000000000000000000000c3c2ffff6bf8ffff00000000000000000400010000000000000000009b843b77e0de0f0700b2ffff4ec3ffff80eaffffcbf7ffff00000000000000000000000000000000000000000000000000000000000000000fc2ffffbef7ffff0000000000000000c502c803020000009cc3ffffc5f8ffff40ffffff0400010000000000000000008b736aaa23df0f077ec3ffff37c3ffffb8f8ffffc8f7ffff00000000000000000000000000000000000000000000000000000000000000009cc3ffffc5f8ffff0000000000000000030001000000000000000000db2998acd3bc0f07e1c2ffffa9c0ffffb0f8ffff49f6ffff0000000000000000000000000000000000000000000000000000000000000000c3c2ffff8ef8ffff0000000000000000d6029c010100000016c2ffffc6f7ffffc0fdffff0500010000000000000000003faf7731aaf9e30527c2ffff6ec1ffffeef7ffff00f6ffff000000000000000000000000000000000000000000000000000000000000000016c2ffffc6f7ffff0000000000000000ca5b020001019c0100ff0600edcaffff8001000001000000b1c5ffff80ffffff00000000000000000080ffffff000000000000000080ffffff000000000000000080ffffff000000000000000080ffffff000000ffffffffffff0000ffffffff9c01c00301000000eecafffffdf9ffff80010000030001000000000000000000837be607e37ace06edcaffffb1c5fffffdf9ffffa7f7ffff0000000000000000000000000000000000000000000000000000000000000000eecafffffdf9ffff0000000000000000";

/* The phone's B825 3.11 at an RRC Release: state 4, idle. */
static const char IDLE_B825[] = "0b0003000000000000000000040102010000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000";

/* B823 3.4 (X105, CGI/CellID/PLMN/TAC zeroed): PCI 412, SSB ARFCN 154570, band n28. */
static const char PCELL_B823_V34[] = "04000300010001009c010000000000000000ca5b0200482d02000a000a000000000000000000000000000000000000001c00";

/* B8A7 5.2 (X105, 84 bytes): carrier 0, CRI:RI:PMI:CQI, raw RI=1 (rank 2), WB CQI=4. */
static const char CSF_B8A7_V52[] = "02000500000000010901110301000000000000000000000000c01744000000008b700000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000012108100";

/* B8D8 5.0 (X105, 44 bytes): carrier 0, SSB with 6Rx active ([8.37, 8.06, 3.54, 6.11, 8.95, 8.87] dB; RX[4] best),
 * and TRS/CSI-SINR ([12.58, 8.90, 9.31, 9.38] dB). */
static const char SNR_B8D8_V50_6RX[] = "00000500fe028b0200000000761b0000951900000809000052100000641f0000d81e00000000000000000000";
static const char SNR_B8D8_V50_TRS[] = "00000500200f8b02010000006e4800000f1f000018220000ab22000000000000000000000000000000000000";

/* Checks [key] in the stats object starting with [opening] ("{\"cc\":0," for NR, "{\"slot\":0," for LTE) and
 * ending at [next]; "none" if absent. */
static void check_in(const char *opening, const char *next, const char *key, const char *wanted) {
    char find[32], said[32] = "none";
    const char *from = strstr(out, opening);
    const char *to = from ? strstr(from + 1, next) : NULL;
    snprintf(find, sizeof find, "\"%s\":", key);
    const char *at = from ? strstr(from, find) : NULL;
    if (at && (!to || at < to)) {
        const char *value = at + strlen(find);
        /* a whole array up to its bracket, else a number, word or string */
        if (*value == '[') { const char *end = strchr(value, ']'); if (end && end - value < 30) snprintf(said, sizeof said, "%.*s", (int)(end - value + 1), value); }
        else sscanf(value, "%31[-0-9.A-Za-z\"]", said);
    }
    int ok = !strcmp(said, wanted);
    printf("%s %s %s %s%s%s\n", ok ? "ok  " : "FAIL", opening, key, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

static void check(int cc, const char *key, const char *wanted) {
    char carrier[32];
    snprintf(carrier, sizeof carrier, "{\"cc\":%d,", cc);
    check_in(carrier, "{\"cc\":", key, wanted);
}

static void check_lte(int slot, const char *key, const char *wanted) {
    char carrier[32];
    snprintf(carrier, sizeof carrier, "{\"slot\":%d,", slot);
    check_in(carrier, "{\"slot\":", key, wanted);
}

/* Checks that the stats contain [text]. */
static void found(const char *text) {
    int ok = strstr(out, text) != NULL;
    printf("%s %s\n", ok ? "ok  " : "FAIL", text);
    failed |= !ok;
}

/* Feeds a file in test/diag_replay.c's format; returns the log count, -1 if the file is missing. */
static int replay(const char *path) {
    FILE *f = fopen(path, "r");
    if (!f) { printf("FAIL %s not found (run in android/modemd)\n", path); return -1; }
    static char line[140000];
    int logs = 0;
    while (fgets(line, sizeof line, f)) {
        if (!strncmp(line, "stats ", 6)) { write_stats(out, sizeof out, atoi(line + 6)); continue; }
        if (!strncmp(line, "tick ", 5)) { test_ms += atoll(line + 5); continue; }
        unsigned code; int sim, used = 0;
        if (sscanf(line, "%x %d %n", &code, &sim, &used) < 2 || !used) continue;
        feed(code, sim, line + used);
        logs++;
    }
    fclose(f);
    return logs;
}

/* The phone's VoLTE call (AMR-WB both ways): six RTP packets received (the fifth a SID) and three sent, in arrival
 * order, each its first 24 bytes as kept in "raws" (no speech). 0x1568 version 22: the first real packets for this
 * layout. */
static const char *const RTP_V22[] = {
    "160856b0c16b44b145656662010049003d00000800080100", "160857b0c16b44b185666662010049003d00000800080100",
    "160858b0c16b44b1c5676662010049003d00000800080100", "160859b0c16b44b105696662010049003d00000800080100",
    "16085ab0c16b44b1456a6662010013000700000800090100", "16085bb0c16b44b1c56c6662010049003d00010800080100",
    "16092500ab86f4ecc02f0100010013000700000f00090100", "16092600ab86f4ec40320100010049003d00010f00080100",
    "16092700ab86f4ec80330100010049003d00000f00080100",
};

int main(void) {
    int logs = replay("test/sm8975_logs.txt");
    if (logs < 0) return 1;
    printf("%d logs\n", logs);

    /* B825 3.11: the three carriers as the network configured them */
    check(0, "band", "78"); check(0, "bw", "90"); check(0, "scs", "30"); check(0, "max_layers", "4");
    check(1, "band", "28"); check(1, "bw", "10"); check(1, "scs", "15"); check(1, "max_layers", "2");
    check(2, "band", "1");  check(2, "bw", "20"); check(2, "scs", "15"); check(2, "max_layers", "4");
    /* B887 5.0: the downlink blocks of each carrier (69, 43 and 43 of them); the BLER is the failed ones' share of bytes */
    check(0, "bler", "6.96");  check(0, "mcs", "14.16"); check(0, "rbs", "232.41"); check(0, "layers", "2.00");
    check(0, "mod", "\"64QAM\""); check(0, "rx", "4");
    check(1, "bler", "4.13");  check(1, "mcs", "9.32");  check(1, "rbs", "49.12");  check(1, "layers", "2.00");
    check(1, "mod", "\"16QAM\""); check(1, "rx", "2");
    check(2, "bler", "13.82"); check(2, "mcs", "9.89");  check(2, "rbs", "103.77"); check(2, "layers", "2.00");
    check(2, "mod", "\"16QAM\""); check(2, "rx", "4");
    /* B883 5.2 (PUSCH) and B884 5.0 (powers): the uplink is the PCell's; n1 sends SRS only, n28 nothing */
    check(0, "ul_mcs", "18.00"); check(0, "ul_rbs", "8.00");
    check(0, "ul_pwr", "26.25"); check(0, "ul_pucch", "27.00"); check(0, "ul_srs", "26.25");
    check(2, "ul_srs", "24.50"); check(2, "ul_mcs", "none");
    check(1, "ul_pwr", "none");
    /* every block counted (the rates follow the test clock, not the log's) */
    check(0, "tb", "69"); check(1, "tb", "43"); check(2, "tb", "43");
    /* B825 RRC state: connected during the download, then idle after the phone's RRC Release B825 (cell global
     * identity zeroed) */
    int ok = strstr(out, "\"nr_rrc\":\"CONNECTED\"") != NULL;
    printf("%s nr_rrc CONNECTED during the download\n", ok ? "ok  " : "FAIL");
    failed |= !ok;
    feed(0xB825, 2, IDLE_B825);
    write_stats(out, sizeof out, 2);
    ok = strstr(out, "\"nr_rrc\":\"IDLE\"") != NULL;
    printf("%s nr_rrc IDLE after the release\n", ok ? "ok  " : "FAIL");
    failed |= !ok;
    /* No preamble during the download; then a B884 with one: its power (the lower of the two) is held afterwards */
    ok = strstr(out, "\"nr_prach\"") == NULL;
    printf("%s nr_prach none before a preamble\n", ok ? "ok  " : "FAIL");
    failed |= !ok;
    feed(0xB884, 2, PRACH_B884);
    write_stats(out, sizeof out, 2);
    ok = strstr(out, "\"nr_prach\":24.7") != NULL;
    printf("%s nr_prach 24.7 from the PRACH block\n", ok ? "ok  " : "FAIL");
    failed |= !ok;
    test_ms += 5000;
    feed(0xB825, 2, IDLE_B825);
    write_stats(out, sizeof out, 2);
    ok = strstr(out, "\"nr_prach\":24.7") != NULL;
    printf("%s nr_prach still 24.7 later\n", ok ? "ok  " : "FAIL");
    failed |= !ok;
    /* B97F 3.3: no separate SS-SINR log arrives (encrypted on the X105), so per-receiver RSRP and SNR come from the
     * layer's block; the carrier's SS-SINR is the best receiver's */
    feed(0xB97F, 2, TWO_LAYER_B97F);
    write_stats(out, sizeof out, 2);
    check(0, "sinr", "11.50"); check(1, "sinr", "3.00");
    check(0, "rsrp", "-107.89"); check(1, "rsrp", "-106.14");
    has(0, "\"rsrp_rx\":[-112.14,-107.55,null,null]"); has(0, "\"sinr_rx\":[8.00,11.50,null,null]");
    has(1, "\"rsrp_rx\":[-106.15,-116.62,null,null]"); has(1, "\"sinr_rx\":[3.00,-1.00,null,null]");
    /* With an SS-SINR log (B8D8 2.1, synthetic: carrier 0 on its SSB, receiver 0 at 20 dB, linear 1024 = 0 dB), that
     * one wins: B97F's SNR stays out of carrier 0; carrier 1 (no such log) still takes its cell's. */
    feed(0xB8D8, 2, "01000200" "00000000" "00000000" "00900100" "00000000" "00000000" "00000000" "00000000" "00000000" "00000000");
    feed(0xB97F, 2, TWO_LAYER_B97F);
    write_stats(out, sizeof out, 2);
    check(0, "sinr", "20.00"); check(1, "sinr", "3.00");
    has(0, "\"sinr_rx\":[20.00,11.50,null,null]");      /* receiver 1: held from the previous window, like any level */

    /* B823 3.4 (PCell n28), B8A7 5.2 (CQI/RI), and B8D8 5.0 (6Rx SSB + TRS/CSI-SINR) from the X105. */
    feed(0xB823, 2, PCELL_B823_V34);
    feed(0xB8A7, 2, CSF_B8A7_V52);
    feed(0xB8D8, 2, SNR_B8D8_V50_6RX);
    feed(0xB8D8, 2, SNR_B8D8_V50_TRS);
    write_stats(out, sizeof out, 2);
    check(1, "pcell", "true"); check(0, "pcell", "false");
    check(0, "cqi", "4"); check(0, "ri", "2");
    check(0, "sinr", "8.95");                          /* RX[4] (8.95 dB) beats RX[0..3] */
    has(0, "\"sinr_rx\":[8.37,8.06,3.54,6.11,8.95,8.87]");
    check(0, "csinr", "12.58");
    has(0, "\"csinr_rx\":[12.58,8.90,9.31,9.38]");

    /* LTE on the same phone after a handover to EARFCN 1300, PCI 467: a quarter second of B193, B139, B16D 53 and
     * B115 128 (test/sm8975_lte_logs.txt). Expected values derived apart from the readers: 190 PCell PUCCH records at
     * 5.26 dBm on average; 35 PUSCH records, 4 of them retransmissions, mean MCS 5.19 over the 27 with MCS up to 28;
     * one search that found the PCell with the normal prefix. */
    logs = replay("test/sm8975_lte_logs.txt");
    if (logs < 0) return 1;
    printf("%d LTE logs\n", logs);
    check_lte(0, "earfcn", "1300"); check_lte(0, "pci", "467");
    check_lte(0, "ul_pucch", "5.26"); check_lte(0, "ul_mcs", "5.19"); check_lte(0, "ul_bler", "11.43"); check_lte(0, "cp", "[1,0]");

    /* The VoLTE call's RTP (version 22): both streams counted with no loss, codec and rate named; five packets of 73
     * bytes and one of 19 received, two of 73 and one of 19 sent, each 12 of them the header. */
    for (size_t i = 0; i < sizeof RTP_V22 / sizeof *RTP_V22; i++) feed(0x1568, 2, RTP_V22[i]);
    write_stats(out, sizeof out, 2);
    found(",6,312,0,61,-1,0.00,16000,6,0,null,null,2974051265]");      /* received: 6 packets, 312 bytes, last 61, 16 kHz, SSRC */
    found(",3,129,0,61,-1,0.00,16000,3,0,null,null,3975448235]");      /* sent */
    found("\"speech\":[\"AMR-WB 23.85\",\"AMR-WB 23.85\"]");
    found("\"rtp_logs\":[9,0,0]");
    puts(failed ? "FAILED" : "all ok");
    return failed;
}
