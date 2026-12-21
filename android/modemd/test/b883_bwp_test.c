/*
 * b883_bwp_test.c: the active bandwidth part where B887 does not name it (before 3.11): in TDD it is the uplink's, from
 * the last PUSCH block of B883; in FDD it stays unknown. Logs from an X65 (B883 3.15, B887 3.3, B825 3.3, B97F 2.9) and
 * an X55 (B883 2.11, BWP Idx at 74:2) on n78.
 * Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/b883_bwp_test test/b883_bwp_test.c -lm && /tmp/b883_bwp_test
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

/* The "bwp" of the carrier measured as [pci] in SIM 1's "stats"; -1: the carrier has none, -2: no such carrier. */
static int shown(int pci) {
    static char out[65536];
    char name[32];
    write_stats(out, sizeof out, 1);
    snprintf(name, sizeof name, "\"pci\":%d,", pci);
    char *carrier = strstr(out, name);
    if (!carrier) return -2;
    char *end = strchr(carrier, '}'), *bwp = strstr(carrier, "\"bwp\":");
    return bwp && bwp < end ? atoi(bwp + 6) : -1;
}

static void check(const char *what, int got, int wanted) {
    printf("%s %s: %d", got == wanted ? "ok  " : "FAIL", what, got);
    if (got != wanted) printf(", wanted %d", wanted);
    printf("\n");
    failed |= got != wanted;
}

/* B825: one cell, PCI 820, the band in the middle (4e: n78; 03: n3, made from it); its global identity is zeroed */
#define CONFIG(band) "030003000000000000000000040102000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" \
    "00000001000100004e000101003403e8a4090000000000a0a40900" band "00010311010200"
/* B97F: carrier 0 serves on PCI 820 (ARFCN 631968, n78 >= 600000); the same with another PCI or ARFCN. */
#define SERVING_AT(arfcn, pci) "090002000000b12f01140000310b000000000000" arfcn "0001" pci "0002000060d7ffff40d0ffffffffffffffff0000ffffffff" pci \
    "f6010400000064daffffd2faffff02000000000000000000000078472d0d298dd904d3d9ffff69daffff64daffffd2faffff0000000000000000" \
    "0300000000000000000000008849e311d9a6d9042dd9ffff71d9ffff6cd9ffffd6faffff00000000000000000000000000000000000000007853" \
    "2c022951d90466d4ffff5dd3ffff63d4ffffe5faffff0000000000000000050000000000000000000000f8061850dce2d90423d2ffffa7cfffff" \
    "75d2ffffdbfaffff0000000000000000"
#define SERVING(pci) SERVING_AT("a0a40900", pci)
/* Real B883 2.11 PUSCH from an X55 (n78): BWP Idx = 1 at bit 74:2 of the PUSCH block. */
static const char *B883_V211 =
    "0b000200000000000000000000000001120158020100000080000000c097a311032a0a000084760000000000380a3c010408500a0200c0070f6071e2e10b770100000000";
/* Real B883 2.17 PUSCH from an X53 (n78): DMRS Ports[0] = 0 at bit 204:4 (byte 25 high nibble), Ports[1] = 15
 * at bit 224:4 (byte 28 low nibble). The unrelated bits at 220:4 (byte 27 high nibble) are set to 0xF: Ports[0] is
 * still read at 204:4, as used (1 layer, not 0). */
static const char *B883_V217_P0_AT_204 =
    "110002000000000000000000000000010e011c000100000080000000c0a9a47802ca010000402f2006280000d8011e0104085802c60700f00f40884c0100000000000000";
/* Real B883 3.10 PUSCH from an X65 (n41 SA): 16-byte carrier header, TB 2112 B, MCS 10,
 * 46 RBs, 16QAM (mod 2), 1 layer (ports 0 and 15), NEW_TX, BWP 0. */
static const char *B883_V310 =
    "0a000300cccccc010fc1c20600c1cccc280c2b5ec601c701010000000140a1672ec0852040081020005e66563f00010600000000480a80312016900300000000";

static int field_in(const char *json, int pci, const char *key) {
    char name[32];
    snprintf(name, sizeof name, "\"pci\":%d,", pci);
    const char *carrier = strstr(json, name);
    if (!carrier) return -2;
    const char *end = strchr(carrier, '}'), *at = strstr(carrier, key);
    return at && at < end ? atoi(at + strlen(key)) : -1;
}

static int shown_ul_layers(int pci) {
    static char out[65536];
    write_stats(out, sizeof out, 1);
    return field_in(out, pci, "\"ul_layers\":");
}

int main(void) {
    feed(0xB825, 1, CONFIG("4e"));
    feed(0xB97F, 1, SERVING("3403"));
    check("no block yet", shown(820), -1);
    feed(0xB883, 1, "0f000300000035011301f505100100004a9be865360136010100000000c007000102000a04004e000f0084100a5eca233f0005000000002ae001e00188000c0100000000");
    check("RRC Setup: the initial part", shown(820), 0);
    feed(0xB883, 1, "0f0003000000350109013d0600010000ee876137220122010100000000c0070031060f2804023e04a10084100a5eca233f0001001100004aa009400b1805480100000000");
    check("a block on BWP 1", shown(820), 1);
    feed(0xB887, 1, "030003000000000110013a0201000000013a421434839226005e8020247000020300c100");
    check("a downlink block, which names none", shown(820), 1);
    check("no blocks since", shown(820), 1);
    feed(0xB825, 1, CONFIG("03"));
    check("a paired band", shown(820), -1);
    feed(0xB825, 1, CONFIG("4e"));
    feed(0xB97F, 1, SERVING("3302"));
    check("another cell", shown(563), -1);

    /* Real B883 2.11 (X55) on n78: BWP 1 from bit 74:2. Also mid-session without B825 (band 0): >= 3 GHz (ARFCN >=
     * 600000) is always TDD so BWP 1 still appears; below 3 GHz (ARFCN 525000, n7/n41 overlap) it stays unknown. */
    feed(0xB883, 1, B883_V211);
    check("B883 2.11 on n78", shown(563), 1);
    memset(&sims[0], 0, sizeof sims[0]);
    feed(0xB97F, 1, SERVING_AT("a0a40900", "3302"));   /* ARFCN 631968 >= 600000, no B825 */
    feed(0xB883, 1, B883_V211);
    check("B883 2.11 mid-session >= 3 GHz", shown(563), 1);
    memset(&sims[0], 0, sizeof sims[0]);
    feed(0xB97F, 1, SERVING_AT("c8020800", "3302"));   /* ARFCN 525000 < 600000, no B825 */
    feed(0xB883, 1, B883_V211);
    check("B883 2.11 mid-session < 3 GHz", shown(563), -1);

    /* Real B883 2.17 (X53): DMRS Ports[0] at bit 204:4 gives 1 layer even when unrelated bits 220:4 are 0xF. */
    memset(&sims[0], 0, sizeof sims[0]);
    feed(0xB97F, 1, SERVING("3302"));
    feed(0xB883, 1, B883_V217_P0_AT_204);
    check("B883 2.17 DMRS Ports[0] at 204:4", shown_ul_layers(563), 1);

    /* Real B883 3.10 (X65): 16-byte carrier header, TB 2112 B, MCS 10, 46 RBs, 1 layer, BWP 0. */
    memset(&sims[0], 0, sizeof sims[0]);
    feed(0xB825, 1, CONFIG("4e"));
    feed(0xB97F, 1, SERVING("3403"));
    feed(0xB883, 1, B883_V310);
    {
        static char snap[65536];
        write_stats(snap, sizeof snap, 1);
        check("B883 3.10 ul_layers", field_in(snap, 820, "\"ul_layers\":"), 1);
        check("B883 3.10 ul_mcs", field_in(snap, 820, "\"ul_mcs\":"), 10);
        check("B883 3.10 ul_rbs", field_in(snap, 820, "\"ul_rbs\":"), 46);
        check("B883 3.10 bwp", field_in(snap, 820, "\"bwp\":"), 0);
    }
    puts(failed ? "FAILED" : "b883_bwp_test: ok");
    return failed;
}
