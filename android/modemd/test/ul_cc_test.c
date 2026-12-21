/*
 * ul_cc_test.c: the Shannon helper's uplink per carrier (0x83 13;
 * sched_record(), sched_turn() in efira-sdmd.c). With uplink CA each carrier sends its own PUSCH: the first carrier's
 * counts as the PCell's, the others' as SCells'. PCell records from an Exynos 5400 in SA on Telekom.de n28; the SCell's
 * are the same records moved to physical-layer carrier 2 (byte 4) with other blocks, since no Shannon NR uplink
 * CA sample exists. Carriers 2 and 3 (NR-DC's n79 SCell and n257 PSCell) are told apart. Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/ul_cc_test android/modemd/test/ul_cc_test.c && /tmp/ul_cc_test
 */
#include <sys/socket.h>
/* Bionic-only names (for the unused socket server); <sys/system_properties.h> comes from test/host. */
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#define main helper_main
#include "../efira-sdmd.c"
#undef main

static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

static int unhex(const char *s, uint8_t *out) {
    int n = 0;
    for (; s[0] && s[1]; s += 2) { unsigned v; sscanf(s, "%2x", &v); out[n++] = (uint8_t)v; }
    return n;
}

static void feed(const char *hex, int cc, void (*change)(uint8_t *)) {
    uint8_t b[64];
    int n = unhex(hex, b);
    b[4] = (uint8_t)((b[4] & 0xf0) | cc);
    if (change) change(b);
    uint32_t id = rd32(b);
    if (id == 1) nr_power_record(0, b, n); else sched_record(0, id, b, n);
}

static const Item *item(int number) {
    for (int i = 0; i < item_count; i++) if (items[i].key == ((0 << 16) | (0x83 << 8) | number)) return &items[i];
    return NULL;
}

/* The u32 at [at] in an item; words the helper dropped as trailing zeros read as 0. */
static uint32_t word(const Item *it, int at) {
    uint8_t w[4] = {0};
    for (int i = 0; i < 4; i++) if (at + i < it->len) w[i] = it->data[at + i];
    return rd32(w);
}

static uint32_t half(const Item *it, int at) { return word(it, at) & 0xffff; }

/* The SCell's grant: MCS 20, HARQ process 3. */
static void scell_grant(uint8_t *b) { b[20] = (uint8_t)((b[20] & 0xe0) | 20); b[21] = (uint8_t)((b[21] & 0xf0) | 3); }

/* The SCell's transmission: 50 RBs, 64QAM, a retransmission (no new data), 30000 bits, 15.0 dBm, two layers. */
static void scell_sent(uint8_t *b) {
    uint32_t w8 = rd32(b + 8);
    w8 &= ~((0x1ffu << 23) | (0x1fu << 9) | (1u << 1));
    w8 |= (50u << 23) | (6u << 9);
    wr32(b + 8, w8);
    uint32_t w12 = rd32(b + 12);
    wr32(b + 12, (w12 & ~(7u << 25)) | (2u << 25));
    wr32(b + 28, 30000);
    wr32(b + 32, 150);
}

/* The SCell's debug statistics: PUSCH 18 dBm, no PUCCH or SRS. */
static void scell_power(uint8_t *b) { wr32(b + 28, 18); wr32(b + 32, 0); wr32(b + 36, 0); }

int main(void) {
    int64_t second = 1000;
    sched_turn(second);   /* the first call only starts the window */
    const char *grant = "0300000000000000000000004941f537a0ae00002f00010002000004";                     /* MCS 15, process 0 */
    const char *sent = "0b000000b0fa0100c2880402e002080200000000000000000000000488050000df000000";    /* 4 RB, 16QAM, new, 1416 bits, 22.3 dBm */
    const char *debug = "01000000d0390200000000000907e2e2000000000c0000000000000016000000140000001800000017000000000000000000000001000000";
    feed(grant, 0, NULL);
    feed(grant, 0, NULL);
    feed(sent, 0, NULL);
    feed(sent, 0, NULL);
    feed(debug, 0, NULL);
    feed(grant, 2, scell_grant);
    feed(sent, 2, scell_sent);
    feed(debug, 2, scell_power);
    feed(sent, 3, NULL);
    second += 1000;
    sched_turn(second);

    const Item *up = item(2), *cc = item(13);
    CHECK(up != NULL, "no uplink item");
    CHECK(cc != NULL, "no uplink-by-carrier item");
    if (!up || !cc) return 1;
    /* The totals of all carriers: three grants, four transmissions. */
    CHECK(word(up, 4) == 3 && word(up, 20) == 4, "group grants %u sent %u", word(up, 4), word(up, 20));

    /* The PCell's words, the SCell's, each after the carrier's number. */
    const int P = 12, S = P + 4 * CC_UP, T = S + 4 * CC_UP;
    CHECK(word(cc, 4) == 3 && word(cc, P - 4) == 0 && word(cc, S - 4) == 2 && word(cc, T - 4) == 3, "carriers %u: %u %u %u", word(cc, 4), word(cc, P - 4),
          word(cc, S - 4), word(cc, T - 4));
    CHECK(word(cc, T) == 0 && word(cc, T + 4) == 1 && word(cc, T + 12) == 4, "the PSCell sent %u, %u RB", word(cc, T + 4), word(cc, T + 12));
    CHECK(word(cc, 0) >= 1000, "span %u", word(cc, 0));
    CHECK(word(cc, P) == 2, "PCell grants %u", word(cc, P));
    CHECK(word(cc, P + 4) == 2 && word(cc, P + 8) == 2, "PCell sent %u new %u", word(cc, P + 4), word(cc, P + 8));
    CHECK(word(cc, P + 12) == 8, "PCell RB sum %u", word(cc, P + 12));
    CHECK(word(cc, P + 16) == 2 && word(cc, P + 20) == 2, "PCell kbit %u new %u", word(cc, P + 16), word(cc, P + 20));
    CHECK(word(cc, P + 24) == 2 && word(cc, P + 28) == 446, "PCell power %u / %u", word(cc, P + 24), word(cc, P + 28));
    CHECK(word(cc, P + 32) == 1, "PCell layers %u", word(cc, P + 32));
    CHECK(word(cc, P + 36) == 0 && word(cc, P + 40) == 0 && word(cc, P + 44) == 2 && word(cc, P + 48) == 0 && word(cc, P + 52) == 0,
          "PCell modulations %u %u %u %u %u", word(cc, P + 36), word(cc, P + 40), word(cc, P + 44), word(cc, P + 48), word(cc, P + 52));
    CHECK(word(cc, P + 56) == 1 && word(cc, P + 60) == 22, "PCell PUSCH %u / %u", word(cc, P + 56), word(cc, P + 60));
    CHECK(word(cc, P + 64) == 1 && word(cc, P + 68) == 20, "PCell PUCCH %u / %u", word(cc, P + 64), word(cc, P + 68));
    CHECK(word(cc, P + 72) == 1 && word(cc, P + 76) == 24, "PCell SRS %u / %u", word(cc, P + 72), word(cc, P + 76));
    CHECK(half(cc, P + 80 + 2 * 15) == 2 && half(cc, P + 80 + 2 * 20) == 0, "PCell grants by MCS");

    CHECK(word(cc, S) == 1, "SCell grants %u", word(cc, S));
    CHECK(word(cc, S + 4) == 1 && word(cc, S + 8) == 0, "SCell sent %u new %u", word(cc, S + 4), word(cc, S + 8));
    CHECK(word(cc, S + 12) == 50, "SCell RB sum %u", word(cc, S + 12));
    CHECK(word(cc, S + 16) == 30 && word(cc, S + 20) == 0, "SCell kbit %u new %u", word(cc, S + 16), word(cc, S + 20));
    CHECK(word(cc, S + 24) == 1 && word(cc, S + 28) == 150, "SCell power %u / %u", word(cc, S + 24), word(cc, S + 28));
    CHECK(word(cc, S + 32) == 2, "SCell layers %u", word(cc, S + 32));
    CHECK(word(cc, S + 48) == 1 && word(cc, S + 44) == 0, "SCell 64QAM %u", word(cc, S + 48));
    CHECK(word(cc, S + 56) == 1 && word(cc, S + 60) == 18 && word(cc, S + 64) == 0 && word(cc, S + 72) == 0,
          "SCell PUSCH %u / %u, PUCCH %u, SRS %u", word(cc, S + 56), word(cc, S + 60), word(cc, S + 64), word(cc, S + 72));
    CHECK(half(cc, S + 80 + 2 * 20) == 1 && half(cc, S + 80 + 2 * 15) == 0, "SCell grants by MCS");
    /* The exact bytes after a carrier's words: the PCell's 2 × 1416 bits are 2.832 kbit, cut to 2 in the kbit word. */
    const int B = 4 * 36;
    CHECK(word(cc, P + B) == 354 && word(cc, P + B + 4) == 354, "PCell bytes %u new %u", word(cc, P + B), word(cc, P + B + 4));
    CHECK(word(cc, S + B) == 3750 && word(cc, S + B + 4) == 0, "SCell bytes %u new %u", word(cc, S + B), word(cc, S + B + 4));

    /* A second with nothing sent: no carrier listed, the sums restarted. */
    second += 1000;
    sched_turn(second);
    cc = item(13);
    CHECK(cc && word(cc, 0) >= 1000 && word(cc, 4) == 0 && word(cc, P) == 0, "a quiet second still counts");

    if (failures) { printf("%d failed\n", failures); return 1; }
    printf("ul_cc_test: all passed\n");
    return 0;
}
