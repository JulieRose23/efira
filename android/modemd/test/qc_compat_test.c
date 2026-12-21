/*
 * qc_compat_test.c: checks Qualcomm DIAG log versions, passive fallbacks, 0x1FFB unwrapping, protected NAS,
 * vocoder speech stripping, IMS RTP loss, NAS state extraction, GSM/LTE/NR L1 decoders, LTE PDCP UL kept out of the layers,
 * the logs that are not read, and strict ordering of CODES[] and EVENT_IDS[].
 *
 * Build and run from android/modemd:
 *   cc -Wall -Wextra -fsanitize=address,undefined -I . -I test/host -o /tmp/qc_compat_test test/qc_compat_test.c -lm && /tmp/qc_compat_test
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
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) {
    (void)id;
    t->tv_sec = test_ms / 1000;
    t->tv_nsec = (test_ms % 1000) * 1000000;
    return 0;
}
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static int failures;

static void check(int cond, const char *name) {
    if (!cond) {
        fprintf(stderr, "FAIL: %s\n", name);
        failures++;
    }
}

static void put_u16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xFF);
    p[1] = (uint8_t)(v >> 8);
}

static void put_u32(uint8_t *p, uint32_t v) {
    for (int i = 0; i < 4; i++) p[i] = (uint8_t)(v >> (8 * i));
}

static void put_bits(uint8_t *p, int bit, int width, uint32_t val) {
    for (int i = 0; i < width; i++) {
        int pos = bit + i;
        uint8_t mask = (uint8_t)(1u << (pos & 7));
        if ((val >> i) & 1u) p[pos >> 3] |= mask;
        else p[pos >> 3] &= (uint8_t)~mask;
    }
}

static void feed_log(uint16_t code, int sub, const uint8_t *payload, int n) {
    uint8_t *f = calloc((size_t)n + 12, 1);
    assert(f != NULL);
    put_u16(f, (uint16_t)(n + 12));
    put_u16(f + 2, code);
    if (n > 0) memcpy(f + 12, payload, (size_t)n);
    pthread_mutex_lock(&lock);
    decode_locked(sub, 1, f, n + 12);
    pthread_mutex_unlock(&lock);
    free(f);
}

/* Entries one log adds to the signalling ring. */
static int ring_added(uint16_t code, int sub, const uint8_t *payload, int n) {
    const uint32_t before = l3_seq;
    feed_log(code, sub, payload, n);
    return (int)(l3_seq - before);
}

static void reset_state(void) {
    memset(sims, 0, sizeof sims);
    memset(gsm_s, 0, sizeof gsm_s);
    memset(gprs_s, 0, sizeof gprs_s);
    memset(wcdma_s, 0, sizeof wcdma_s);
    memset(vocoder_s, 0, sizeof vocoder_s);
    memset(rtp_loss_s, 0, sizeof rtp_loss_s);
    memset(l3_ring, 0, sizeof l3_ring);
    l3_seq = 0;
    sim_select(0);
    test_ms += 20000;
    sims[0].window_start = (long)test_ms;
    sims[0].last_log = (long)test_ms;
}

static void test_tables_sorted(void) {
    for (int i = 1; i < NCODES; i++) {
        check(CODES[i - 1] < CODES[i], "CODES strictly ascending");
    }
    for (int i = 1; i < NEVENTS; i++) {
        check(EVENT_IDS[i - 1] < EVENT_IDS[i], "EVENT_IDS strictly ascending");
    }
    static const uint16_t PASSIVE[] = { 0x184E, 0x1FFB, 0x5071, 0x513C, 0x5A71, 0x5B3C, 0xB180, 0xB19E, 0xB89B };
    for (size_t k = 0; k < sizeof PASSIVE / sizeof PASSIVE[0]; k++) {
        check(code_index(PASSIVE[k]) < 0, "passive code absent from CODES[]");
    }
    static const int BASE_EVENTS[] = { 564, 1105, 1129, 1611, 1612, 1638, 1995, 2141, 2201, 2568, 2569, 2572, 2883, 3475 };
    check(NEVENTS == (int)(sizeof BASE_EVENTS / sizeof BASE_EVENTS[0]), "EVENT_IDS: the 14 events the app reads");
    for (int i = 0; i < NEVENTS && i < (int)(sizeof BASE_EVENTS / sizeof BASE_EVENTS[0]); i++)
        check(EVENT_IDS[i] == BASE_EVENTS[i], "EVENT_IDS: the 14 events the app reads");
    static const int DROPPED[] = { 430, 431, 1424, 1613, 1756, 1854, 2570, 3184, 3188, 3189, 3190, 3308, 3315, 3471, 3472 };
    for (size_t k = 0; k < sizeof DROPPED / sizeof DROPPED[0]; k++) check(!event_wanted((uint16_t)DROPPED[k]), "events no page names are not wanted");
    static const uint16_t GONE[] = { 0xB808, 0xB809, 0xB822 };
    for (size_t k = 0; k < sizeof GONE / sizeof GONE[0]; k++) check(code_index(GONE[k]) < 0 && !l3_code(GONE[k]), "NR protected NAS and the MIB log not subscribed");
}

static void test_layouts_present(void) {
    const int demapper[] = { 21, 24, 25, 26, 27, 28, 101, 102, 121, 141, 142, 143 };
    const int ic[] = { 25, 26, 32, 33, 34, 35, 56 };
    for (unsigned i = 0; i < sizeof demapper / sizeof *demapper; ++i)
        check(!LAYOUT(B126, demapper[i]), "B126 unconfirmed layout");
    for (unsigned i = 0; i < sizeof ic / sizeof *ic; ++i)
        check(!LAYOUT(B18F, ic[i]), "B18F unconfirmed padding");
    for (int v = 1; v <= 7; v++) check(!LAYOUT(B16D, v), "B16D unconfirmed early record");
    check(!LAYOUT(B16D, 50), "B16D unconfirmed CA length");
    check(!LAYOUT(B195, 2) && !LAYOUT(B195, 3), "B195 unconfirmed early cells");
    check(LAYOUT(B193, 67) != NULL && LAYOUT(B193, 69) != NULL, "B193 v67/v69 present");
    check(LAYOUT(B883, VER(2, 3)) != NULL && LAYOUT(B883, VER(2, 6)) != NULL && LAYOUT(B883, VER(2, 8)) != NULL, "B883 2.3/2.6/2.8 present");
    check(LAYOUT(B887, VER(3, 11)) != NULL && LAYOUT(B887, VER(4, 3)) != NULL, "B887 3.11/4.3 present");
    check(LAYOUT(B8A7, VER(5, 3)) != NULL, "B8A7 5.3 present");
    check(LAYOUT(B883, VER(3, 28)) != NULL && LAYOUT(B883, VER(4, 2)) != NULL, "B883 3.28/4.2 present");
    check(LAYOUT(B88A, VER(0, 0)) != NULL && LAYOUT(B88A, VER(2, 6)) != NULL && LAYOUT(B88A, VER(3, 6)) != NULL, "B88A 0.0/2.6/3.6 present");
}

static int ls_count;
static int ls_last_rb;
static uint32_t ls_last_val;
static void ls_sink(int layer, int rb, uint32_t value) {
    (void)layer;
    ls_count++;
    ls_last_rb = rb;
    ls_last_val = value;
}

static void test_layer_stats_v40(void) {
    /* 0xB0A4 v1 subpacket 0xC4 v40: 107B (flag 0) vs 163B (flag 1, sums +11 and +43), rejects flag > 1. */
    uint8_t p107[4 + 29 + 107];
    memset(p107, 0, sizeof p107);
    p107[0] = 1; p107[1] = 1;
    p107[4] = 0xC4; p107[5] = 40; put_u16(p107 + 6, 29 + 107); p107[8] = 1;
    p107[4 + 29] = 3;
    p107[4 + 29 + 6] = 0;
    put_u32(p107 + 4 + 29 + 11, 500);
    ls_count = 0; ls_last_val = 0;
    check(layer_read(0xB0A4, p107, (int)sizeof p107, ls_sink) == 1 && ls_last_rb == 3 && ls_last_val == 500, "0xB0A4:0xC4 v40 107B");

    uint8_t p163[4 + 29 + 163];
    memset(p163, 0, sizeof p163);
    p163[0] = 1; p163[1] = 1;
    p163[4] = 0xC4; p163[5] = 40; put_u16(p163 + 6, 29 + 163); p163[8] = 1;
    p163[4 + 29] = 4;
    p163[4 + 29 + 6] = 1;
    put_u32(p163 + 4 + 29 + 11, 500);
    put_u32(p163 + 4 + 29 + 43, 250);
    ls_count = 0; ls_last_val = 0;
    check(layer_read(0xB0A4, p163, (int)sizeof p163, ls_sink) == 1 && ls_last_rb == 4 && ls_last_val == 750, "0xB0A4:0xC4 v40 163B sums both counters");

    p163[4 + 29 + 6] = 2;
    ls_count = 0;
    check(layer_read(0xB0A4, p163, (int)sizeof p163, ls_sink) == 0, "0xB0A4:0xC4 v40 rejects flag > 1");
}

static void test_unwrap_1ffb(void) {
    reset_state();
    events_own = 0;
    /* Record 1: unwanted event 1605 (full 8B ts, 1B payload).
     * Record 2: wanted event 1995 (full 8B ts, 1B payload = 0x07).
     * Record 3: wanted event 2568 (bit-15 truncated 2B ts, 1B payload = 0x03).
     * Record 4: unwanted event 432 (truncated ts, 1B payload).
     * Record 5: wanted event 3475 (bit-15 truncated 2B ts, sz_code=3 len=2 payload = 0x05 0x01). */
    uint8_t p[2 + (2 + 8 + 1) + (2 + 8 + 1) + (2 + 2 + 1) + (2 + 2 + 1) + (2 + 2 + 1 + 2)];
    int at = 2;
    put_u16(p + at, (uint16_t)(1605 | (1u << 13))); at += 2;
    put_u32(p + at, 0x11223344u); put_u32(p + at + 4, 0x55667788u); at += 8;
    p[at++] = 0xAA;
    put_u16(p + at, (uint16_t)(1995 | (1u << 13))); at += 2;
    put_u32(p + at, 0x11220000u); put_u32(p + at + 4, 0x01020304u); at += 8;
    p[at++] = 0x07;
    put_u16(p + at, (uint16_t)(2568 | (1u << 13) | 0x8000u)); at += 2;
    put_u16(p + at, 0x5566u); at += 2;
    p[at++] = 0x03;
    put_u16(p + at, (uint16_t)(432 | (1u << 13) | 0x8000u)); at += 2;
    put_u16(p + at, 0x5567u); at += 2;
    p[at++] = 0x09;
    put_u16(p + at, (uint16_t)(3475 | (3u << 13) | 0x8000u)); at += 2;
    put_u16(p + at, 0x5577u); at += 2;
    p[at++] = 2; p[at++] = 0x05; p[at++] = 0x01;
    put_u16(p, (uint16_t)(at - 2));

    check(ring_on(1), "raw stream on");
    uint32_t streamed = stream_seq;
    feed_log(0x1FFB, 1, p, at);
    check(l3_seq == 3, "0x1FFB keeps the 3 wanted events, not 1605 or 432");
    check(le16(l3_ring[0].data) == 1995 && l3_ring[0].len == 3 && l3_ring[0].data[2] == 0x07, "0x1FFB event 1995");
    check(le16(l3_ring[1].data) == 2568 && l3_ring[1].len == 3 && l3_ring[1].data[2] == 0x03, "0x1FFB event 2568, 2-byte stamp");
    check(le16(l3_ring[2].data) == 3475 && l3_ring[2].len == 4 && l3_ring[2].data[2] == 0x05 && l3_ring[2].data[3] == 0x01, "0x1FFB event 3475 len-prefixed");
    check(stream_seq == streamed + 1, "0x1FFB: the log in the raw stream once, no event packets beside it");

    /* Truncated length field rejected cleanly. */
    uint8_t bad[6];
    put_u16(bad, 20);
    memset(bad + 2, 0, 4);
    feed_log(0x1FFB, 1, bad, (int)sizeof bad);
    check(l3_seq == 3, "0x1FFB truncated rejected");

    /* Once the modem's own event reports come, 0x1FFB repeats them: not unwrapped. */
    uint8_t own[2 + 8 + 1] = { 0 };
    put_u16(own, (uint16_t)(1995 | (1u << 13)));
    own[10] = 0x04;
    pthread_mutex_lock(&lock);
    event_md_locked(1, own, (int)sizeof own);
    pthread_mutex_unlock(&lock);
    check(l3_seq == 4 && le16(l3_ring[3].data) == 1995 && stream_seq == streamed + 3, "the modem's own event kept, in the raw stream too");
    feed_log(0x1FFB, 1, p, at);
    check(l3_seq == 4, "0x1FFB ignored after an event report of the modem's own");
    ring_on(0);
    events_own = 0;
}

/* Protected LTE NAS logs: kept when the message after the security header starts as a plain one. */
static void test_protected_nas(void) {
    reset_state();
    /* 0xB0EB: version, release, then header 2 (MAC, SQN) and a deciphered Attach Complete. */
    const uint8_t readable[] = { 1, 9, 5, 0, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0x07, 0x43, 0x00, 0x03, 0x52, 0x00, 0xC2 };
    const uint8_t esm[] = { 1, 9, 5, 0, 0x27, 0x11, 0x22, 0x33, 0x44, 0x06, 0x52, 0x01, 0xD9 };
    const uint8_t cipher[] = { 1, 9, 5, 0, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0x70, 0x01, 0xD5, 0xD6, 0x7C, 0x89 };
    const uint8_t zeros[] = { 1, 9, 5, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
    const uint8_t plain[] = { 1, 9, 5, 0, 0x07, 0x43, 0x00, 0x03, 0x52, 0x00, 0xC2 };
    feed_log(0xB0EB, 1, readable, (int)sizeof readable);
    check(l3_seq == 1 && l3_ring[0].code == 0xB0EB && l3_ring[0].len == (int)sizeof readable, "0xB0EB with a deciphered EMM body kept");
    feed_log(0xB0EA, 1, esm, (int)sizeof esm);
    check(l3_seq == 2 && l3_ring[1].code == 0xB0EA, "0xB0EA with a deciphered ESM body kept");
    feed_log(0xB0EA, 1, cipher, (int)sizeof cipher);
    feed_log(0xB0EB, 1, zeros, (int)sizeof zeros);
    check(l3_seq == 2, "ciphertext and zeros not kept");
    feed_log(0xB0ED, 1, plain, (int)sizeof plain);
    feed_log(0xB0ED, 1, zeros, (int)sizeof zeros);
    check(l3_seq == 4, "plain logs always kept");
    const uint8_t mib[] = { 3, 0, 0, 0, 1, 0, 0x50, 0xC3, 0, 0, 0, 0, 0, 0 };
    feed_log(0xB822, 1, mib, (int)sizeof mib);
    check(l3_seq == 4, "0xB822 not in the signalling ring");
    /* Uplink: an Attach Complete plain (0xB0ED), then the same under header 2 (0xB0EB): the copy is not kept, once.
     * Each check counts what one feed adds, so a failure does not shift the next. */
    test_ms += 2000;
    check(ring_added(0xB0ED, 1, plain, (int)sizeof plain) == 1, "uplink plain message kept");
    test_ms += 2;
    check(ring_added(0xB0EB, 1, readable, (int)sizeof readable) == 0 && l3_ring[(l3_seq - 1) % L3_RING].code == 0xB0ED,
          "uplink protected copy of the plain message just kept not kept");
    check(ring_added(0xB0EB, 1, readable, (int)sizeof readable) == 1, "a plain uplink message pairs once");
    /* Another SIM's, a different body, or later than a second: kept. */
    test_ms += 2000;
    ring_added(0xB0ED, 1, plain, (int)sizeof plain);
    check(ring_added(0xB0EB, 2, readable, (int)sizeof readable) == 1, "another SIM's protected log kept");
    const uint8_t other[] = { 1, 9, 5, 0, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0x07, 0x43, 0x00, 0x03, 0x52, 0x00, 0xC3 };
    check(ring_added(0xB0EB, 1, other, (int)sizeof other) == 1, "a protected log with another body kept");
    test_ms += 2000;
    ring_added(0xB0ED, 1, plain, (int)sizeof plain);
    test_ms += 1500;
    check(ring_added(0xB0EB, 1, readable, (int)sizeof readable) == 1, "a protected log long after the plain one kept");
    /* Downlink is the app's to pair: a plain 0xB0EC and its protected 0xB0EA are both kept. */
    test_ms += 2000;
    check(ring_added(0xB0EC, 1, plain, (int)sizeof plain) == 1, "downlink plain kept");
    check(ring_added(0xB0EA, 1, readable, (int)sizeof readable) == 1, "downlink protected after its plain copy kept");
}

static void test_vocoder_and_rtp_loss(void) {
    reset_state();
    /* 0x1914 with speech tail: raw_keep strips to 55 bytes, stats JSON has no VSID. */
    uint8_t mvs[86];
    memset(mvs, 0xEE, sizeof mvs);
    put_u16(mvs, 86);
    put_u32(mvs + 10, 0x131E1u);
    put_u32(mvs + 16, 0x11C05000u); /* VSID sentinel */
    put_u32(mvs + 28, 0x131E4u);    /* net_id */
    put_u16(mvs + 32, 2);           /* drop_cnt */
    put_u32(mvs + 48, 0x0FC6u);     /* media_id */
    mvs[54] = 0x77;                 /* frame_hdr */
    feed_log(0x1914, 1, mvs, (int)sizeof mvs);
    int k1914 = code_index(0x1914);
    check(k1914 >= 0 && raw_ring[k1914][0].kept == 55 && raw_ring[k1914][0].len == 86, "0x1914 speech stripped to 55B");

    /* 0x7144 RX vocoder frame v2: raw_keep strips to 3 bytes, counts BFI when b0==4 and bit 1 set. */
    uint8_t uv[12];
    memset(uv, 0xAA, sizeof uv);
    uv[0] = 4; uv[1] = 0x02; uv[2] = 0;
    feed_log(0x7144, 1, uv, (int)sizeof uv);
    int k7144 = code_index(0x7144);
    check(k7144 >= 0 && raw_ring[k7144][0].kept == 3 && raw_ring[k7144][0].len == 12, "0x7144 speech stripped to 3B");

    /* 0x1569 v13 RTP loss (SSRC ignored). */
    uint8_t loss[20];
    memset(loss, 0, sizeof loss);
    loss[0] = 13; put_u16(loss + 1, 5); put_u32(loss + 5, 0xDEADBEEFu);
    loss[9] = 7; loss[10] = 1; loss[11] = 3; put_u32(loss + 12, 12); put_u32(loss + 16, 100);
    feed_log(0x1569, 1, loss, (int)sizeof loss);

    char out[16384];
    check(write_stats(out, sizeof out, 1) > 0, "write_stats vocoder");
    check(strstr(out, "\"vocoder\":{\"frames\":1,\"drops\":2,\"dir\":1,\"net_id\":78308,\"media_id\":4038,\"drop_cnt\":2,\"frame_hdr\":119,\"umts_frames\":1,\"umts_bfi\":1}") != NULL, "vocoder JSON");
    check(strstr(out, "297816064") == NULL && strstr(out, "vsid") == NULL, "VSID never emitted");
    check(strstr(out, "\"rtp_loss\":{\"lost\":5,\"codec\":7,\"type\":1,\"frames\":3,\"total_lost\":12,\"total_pkts\":100}") != NULL, "rtp_loss JSON");
    check(strstr(out, "3735928559") == NULL && strstr(out, "ssrc") == NULL, "SSRC never emitted");
}

static void test_version_boundaries(void) {
    reset_state();
    uint8_t nb[92] = { 1, 1, 0, 0, 0x1B, 1, 88, 0, 100, 0, 2 };
    nb[12] = 11;
    nb[52] = 12;
    put_u16(nb + 20, 640);
    put_u16(nb + 60, 800);
    put_u16(nb + 64, 320);
    feed_log(0xB192, 1, nb, sizeof nb);
    const struct lte_nb *second = ENTRY_OF(S->lte_nb, ((struct cell){ 100, 12 }));
    check(second && second->rsrp == -90 && second->rsrq == -10, "B192 v1 second cell at +40");
    reset_state();
    nb[6] = 84;
    feed_log(0xB192, 1, nb, sizeof nb - 4);
    check(!ENTRY_OF(S->lte_nb, ((struct cell){ 100, 11 })), "B192 v1 partial last cell");
    nb[4] = 0x1F;
    nb[6] = 88;
    reset_state();
    feed_log(0xB195, 1, nb, sizeof nb);
    check(!ENTRY_OF(S->lte_nb, ((struct cell){ 100, 11 })), "B195 v1 has no idle fallback");

    reset_state();
    uint8_t dpcch[24] = { 5, 2, 0, 0, 20, 0, [15] = 0x10 };
    feed_log(0x421C, 1, dpcch, sizeof dpcch);
    check(wc.hs_ack == 1 && wc.hs_nack == 1, "421C v5 ACK and NACK ten bytes apart");
    dpcch[0] = 1;
    feed_log(0x421C, 1, dpcch, sizeof dpcch);
    check(!wc.dpcch_cqi[0].n, "421C v1/v5 combined feedback is not a CQI index");

    uint8_t power[40] = { 1, 0, 5, 0, [7] = 1, [12] = 1, [20] = 1, [24] = 0x40 };
    put_bits(power + 24, 10, 10, 210);
    put_bits(power + 24, 20, 12, 0xFE2);
    put_bits(power + 24, 44, 12, 15);
    feed_log(0xB884, 1, power, sizeof power);
    struct mean *tx = &S->nr[0].win.sent[BY_B884][NR_PUSCH];
    check(tx->n == 1 && tx->sum == -3, "B884 5.1 signed transmit power, distinct TPC");
    put_bits(power + 24, 20, 12, 250);
    feed_log(0xB884, 1, power, sizeof power);
    check(tx->n == 2 && tx->sum == 18, "B884 5.1 clipped at MTPL");

    for (int v = 1; v <= 7; v++) {
        reset_state();
        uint8_t p[20] = { v, 3, 1, 0, 0, 0, 0, 0, 7, 8, 2, 4, 9, 0, 99, 0 };
        int n = v <= 4 ? 11 : v <= 6 ? 12 : 16;
        struct rtp_loss_state *l = &rtp_loss_s[0];
        feed_log(0x1569, 1, p, n - 1);
        check(!l->seen, "1569 short or unknown version");
        feed_log(0x1569, 1, p, n);
        if (v <= 3) check(!l->seen, "1569 v1-v3 have no layout");
        else if (v == 4) check(l->lost == 3 && l->codec == 7 && l->loss_type == 8 && l->frames == 2 && !l->has_totals, "1569 v4");
        else if (v < 7) check(l->lost == 259 && l->codec == 8 && l->loss_type == 2 && l->frames == 4 && !l->has_totals, "1569 v5/v6");
        else check(l->has_totals && l->total_lost == 9 && l->total_pkts == 99, "1569 v7 16-bit totals");
    }
}

static void test_nas_gsm(void) {
    reset_state();
    /* NAS: 0xB0EE v2, passive 0x184E. */
    uint8_t b0ee[19] = { 2, 6, 0, 0, 0x42, 0xF4, 0x50, 1, 6, 0x42, 0xF4, 0x50, 9, 0x80, 0x50, 0x7B, 0x37, 0x2D, 0xCE };
    uint8_t cm[48];
    memset(cm, 0, sizeof cm);
    cm[0] = 2; /* version */
    cm[9] = 1; /* num_stacks */
    put_u32(cm + 35, 2); /* srv_status */
    put_u32(cm + 43, 3); /* srv_domain */
    feed_log(0xB0EE, 1, b0ee, (int)sizeof b0ee);
    feed_log(0x184E, 1, cm, (int)sizeof cm);

    /* GSM: 0x5134, 0x5088 fallback, 0x5138, passive 0x5071 and 0x513C. */
    uint8_t c5134[13] = { 0x3D, 0x80, 0x04, 0x03, 0x34, 0x12, 0x35, 0xF0, 0x10, 0x56, 0x78, 0x00, 0xFF };
    uint8_t c5088[35];
    memset(c5088, 0, sizeof c5088);
    c5088[2] = 7; /* ta */
    put_u16(c5088 + 9, 12); /* tx */
    uint8_t c5138[4]; put_u32(c5138, 33);
    uint8_t c5071[1 + 2 * 12]; memset(c5071, 0, sizeof c5071); c5071[0] = 2;
    uint8_t c513c[1 + 3 * 2]; memset(c513c, 0, sizeof c513c); c513c[0] = 3;
    feed_log(0x5134, 1, c5134, (int)sizeof c5134);
    feed_log(0x5088, 1, c5088, (int)sizeof c5088);
    feed_log(0x5138, 1, c5138, (int)sizeof c5138);
    feed_log(0x5071, 1, c5071, (int)sizeof c5071);
    feed_log(0x513C, 1, c513c, (int)sizeof c513c);

    char out[16384];
    check(write_stats(out, sizeof out, 1) > 0, "write_stats nas/gsm");
    check(strstr(out, "\"nas\":{\"emm\":6,\"emm_sub\":0,\"cm_srv\":2,\"cm_dom\":3}") != NULL, "NAS JSON");
    check(strstr(out, "tmsi") == NULL && strstr(out, "guti") == NULL, "no TMSI/GUTI in NAS JSON");
    check(strstr(out, "\"bcch_arfcn\":61,\"bsic\":35,\"cid\":4660,\"lac\":22136,\"dsc\":33,\"ba\":3,\"surround\":2") != NULL, "GSM JSON");
    check(strstr(out, "\"txlev\":12,\"ta\":7") != NULL, "GSM 0x5088 fallback txlev/ta");
}

static void test_cm_184e_versions(void) {
    static const struct { uint8_t ver; int off; int srv; int dom; } CASES[] = {
        { 1,  35, 2, 3 },
        { 2,  35, 1, 4 },
        { 4, 400, 2, 2 },
        { 5, 412, 2, 3 },
        { 6, 412, 3, 1 },
        { 7, 412, 2, 2 },
        { 8, 391, 2, 3 },
    };
    for (size_t i = 0; i < sizeof CASES / sizeof CASES[0]; i++) {
        reset_state();
        uint8_t buf[512];
        memset(buf, 0, sizeof buf);
        buf[0] = CASES[i].ver;
        buf[9] = 1;
        /* Poison v1/v2 offsets on v4+ to ensure versioned offsets are used. */
        if (CASES[i].ver >= 4) {
            put_u32(buf + 35, 0xDEADBEEFu);
            put_u32(buf + 43, 255);
        }
        put_u32(buf + CASES[i].off, (uint32_t)CASES[i].srv);
        put_u32(buf + CASES[i].off + 8, (uint32_t)CASES[i].dom);
        feed_log(0x184E, 1, buf, CASES[i].off + 12);
        check(sims[0].nas.has_cm && sims[0].nas.cm_srv_status == CASES[i].srv && sims[0].nas.cm_srv_domain == CASES[i].dom,
              "0x184E versioned offsets");

        /* Truncated by 1 byte must be ignored. */
        reset_state();
        feed_log(0x184E, 1, buf, CASES[i].off + 11);
        check(!sims[0].nas.has_cm, "0x184E truncated ignored");

        /* Zero stacks (p[9] == 0) must be ignored. */
        reset_state();
        buf[9] = 0;
        feed_log(0x184E, 1, buf, CASES[i].off + 12);
        check(!sims[0].nas.has_cm, "0x184E num_stacks==0 ignored");
    }

    /* Unknown versions (0, 3, 9) must be ignored. */
    static const uint8_t BAD_VERS[] = { 0, 3, 9 };
    for (size_t i = 0; i < sizeof BAD_VERS / sizeof BAD_VERS[0]; i++) {
        reset_state();
        uint8_t buf[512];
        memset(buf, 0, sizeof buf);
        buf[0] = BAD_VERS[i];
        buf[9] = 1;
        put_u32(buf + 35, 2);
        put_u32(buf + 43, 3);
        feed_log(0x184E, 1, buf, (int)sizeof buf);
        check(!sims[0].nas.has_cm, "0x184E unknown version ignored");
    }
}

static void test_section3_decoders(void) {
    reset_state();

    /* 0xB8C9 v2.0 (major >= 1 -> head=12) container 0xFC -> subpacket 0x04 with 2 RX chains (mask 0x3, stride 32). */
    uint8_t b8c9_pkt[12 + 4 + 4 + 12 + 2 * 32];
    memset(b8c9_pkt, 0, sizeof b8c9_pkt);
    put_u32(b8c9_pkt + 0, (2u << 16) | 0u);
    int inner_len = 4 + 12 + 2 * 32;
    put_u32(b8c9_pkt + 12, 0xFCu | ((uint32_t)(inner_len + 4) << 8));
    put_u32(b8c9_pkt + 16, 0x04u | ((uint32_t)inner_len << 8));
    put_u32(b8c9_pkt + 20 + 4, 0u << 20); /* cc=0 */
    put_u32(b8c9_pkt + 20 + 8, 0x3u << 28); /* rx0 & rx1 */
    /* RX0 = -45.5 dBm (-364 in s12), RX1 = -52.25 dBm (-418 in s12) */
    put_bits(b8c9_pkt + 20 + 12 + 4, 0, 12, (uint32_t)(-364) & 0xFFFu);
    put_bits(b8c9_pkt + 20 + 12 + 32 + 4, 0, 12, (uint32_t)(-418) & 0xFFFu);
    /* Give NR carrier 0 a seen cell so write_stats emits it. */
    sims[0].nr[0].seen = (struct seen){ { 632000, 101 }, (long)test_ms };
    feed_log(0xB8C9, 1, b8c9_pkt, (int)sizeof b8c9_pkt);
    check(sims[0].nr[0].win.level[NR_RSSI].n == 1 && fabs(sims[0].nr[0].win.level[NR_RSSI].sum - (-45.5)) < 0.01, "0xB8C9 NR best inband RSSI");
    check(sims[0].nr[0].win.level_rx[NR_RX_RSSI][1].n == 1 && fabs(sims[0].nr[0].win.level_rx[NR_RX_RSSI][1].sum - (-52.25)) < 0.01, "0xB8C9 NR RX1 inband RSSI");

    /* 0xB0E5 ESM Bearer */
    uint8_t b0e5[20];
    memset(b0e5, 0, sizeof b0e5);
    b0e5[0] = 1; b0e5[1] = 0; b0e5[2] = 5; b0e5[3] = 1; b0e5[9] = 3; b0e5[10] = 1; b0e5[11] = 8;
    feed_log(0xB0E5, 1, b0e5, (int)sizeof b0e5);
    check(sims[0].esm_bearer.has && sims[0].esm_bearer.bid == 5 && sims[0].esm_bearer.has_qci && sims[0].esm_bearer.qci == 8, "0xB0E5 ESM bearer");

    /* 0xB19E v2, 0xB180 v5, 0xB181 v1 sub 0x0B v58 (real packet bytes!) */
    uint8_t b19e_v2[28 + 12];
    memset(b19e_v2, 0, sizeof b19e_v2);
    b19e_v2[0] = 2; put_u32(b19e_v2 + 20, 1850); b19e_v2[24] = 1;
    put_u16(b19e_v2 + 28, 211);
    put_u16(b19e_v2 + 32, 1440); /* 1440/16 - 180 = -90.0 */
    put_u16(b19e_v2 + 36, 304);  /* 304/16 - 30 = -11.0 */
    feed_log(0xB19E, 1, b19e_v2, (int)sizeof b19e_v2);

    uint8_t b180_v5[12 + 32];
    memset(b180_v5, 0, sizeof b180_v5);
    b180_v5[0] = 5; put_u32(b180_v5 + 4, 323); put_bits(b180_v5, 70, 5, 1);
    put_bits(b180_v5 + 12, 0, 9, 143);
    put_bits(b180_v5 + 12, 20, 12, 1592); /* 1592/16 - 180 = -80.5 */
    put_bits(b180_v5 + 12, 76, 10, 270);  /* 270/16 - 30 = -13.125 */
    feed_log(0xB180, 1, b180_v5, (int)sizeof b180_v5);

    /* Real 0xB181 v1 subpacket 0x0B v58: EARFCN 1300, PCI 322, RSRP -70.125, RSRQ -12.875 */
    static const uint8_t b181_real[] = {
        0x01,0x02,0x00,0x00, 0x0a,0x38,0x0c,0x00, 0x14,0x05,0x00,0x00, 0x42,0x03,0x00,0x00,
        0x0b,0x3a,0x4c,0x00, 0x01,0x00,0x00,0x00, 0x03,0x00,0x00,0x00, 0x14,0x05,0x00,0x00,
        0x7a,0x01,0x00,0x08, 0x05,0x00,0x00,0x00, 0x42,0xaf,0x00,0x7e, 0x5d,0xf4,0xe2,0x45,
        0x12,0x01,0xff,0xff, 0x00,0x00,0x61,0x6c, 0x26,0x02,0x00,0x00, 0x7a,0x00,0x0e,0x0c,
        0x00,0x00,0x00,0x00, 0x00,0x00,0x00,0x00, 0x00,0x00,0x00,0x00, 0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00, 0x00,0x00,0x00,0x00, 0x00,0x00,0x00,0x00
    };
    feed_log(0xB181, 1, b181_real, (int)sizeof b181_real);
    const struct lte_nb *nb1 = ENTRY_OF(sims[0].lte_nb, ((struct cell){ 1850, 211 }));
    const struct lte_nb *nb2 = ENTRY_OF(sims[0].lte_nb, ((struct cell){ 323, 143 }));
    const struct lte_nb *nb3 = ENTRY_OF(sims[0].lte_nb, ((struct cell){ 1300, 322 }));
    check(nb1 && fabs(nb1->rsrp - (-90.0)) < 0.01, "0xB19E v2 neighbor");
    check(nb2 && fabs(nb2->rsrp - (-80.5)) < 0.01, "0xB180 v5 neighbor");
    check(nb3 && fabs(nb3->rsrp - (-70.125)) < 0.01 && nb3->have_rsrq && fabs(nb3->rsrq - (-12.875)) < 0.01, "0xB181 v58 neighbor");

    /* WCDMA: 0x410C (PCA + TPC step), 0x4110 (active set), 0x4111 (neighbor set), 0x421C v4, 0x4344 v6 */
    uint8_t w410c[17];
    memset(w410c, 0, sizeof w410c);
    w410c[0] = 24; w410c[4] = 0; w410c[5] = 2; /* PCA 1, TPC step 2 dB */
    feed_log(0x410C, 1, w410c, (int)sizeof w410c);
    check(wcdma_s[0].has_dpch && wcdma_s[0].pca == 1 && wcdma_s[0].tpc_step == 2, "0x410C PCA and TPC step");

    uint8_t w4110[3 + 12];
    memset(w4110, 0, sizeof w4110);
    w4110[0] = 1; put_u16(w4110 + 1, 10687); w4110[3] = 1; put_u16(w4110 + 4, 215);
    feed_log(0x4110, 1, w4110, (int)sizeof w4110);
    check(wcdma_s[0].aset_dl[0] == 10687 && wcdma_s[0].aset_ref_psc == 215, "0x4110 active set");

    uint8_t w4111[1 + 3 + 7];
    memset(w4111, 0, sizeof w4111);
    w4111[0] = 1; put_u16(w4111 + 1, 3065); w4111[3] = 1; put_u16(w4111 + 4, 283);
    feed_log(0x4111, 1, w4111, (int)sizeof w4111);

    uint8_t w421c_v4[5 + 20];
    memset(w421c_v4, 0, sizeof w421c_v4);
    w421c_v4[0] = 4; w421c_v4[1] = 1;
    /* shift +2B for Sub Fr#, then valid_mask bit 0 -> bit 1 of r[0], cqi0=22 at bits 5..9, ack0=2 (ACK) at r[4]&7 */
    put_bits(w421c_v4 + 7, 1, 4, 1);
    put_bits(w421c_v4 + 7, 5, 5, 22);
    w421c_v4[7 + 4] = 2;
    feed_log(0x421C, 1, w421c_v4, (int)sizeof w421c_v4);
    check(wcdma_s[0].dpcch_cqi[0].n == 1 && fabs(wcdma_s[0].dpcch_cqi[0].sum - 22.0) < 0.01 && wcdma_s[0].hs_ack == 1, "0x421C v4");

    uint8_t w4344_v6[6 + 12];
    memset(w4344_v6, 0, sizeof w4344_v6);
    w4344_v6[0] = 6; w4344_v6[2] = 1 | (1 << 6); /* ns=1, 10ms TTI */
    w4344_v6[6] = 1 | (1 << 6); /* HICH ACK + happy */
    w4344_v6[12] = 18; /* sg */
    w4344_v6[14] = 45; /* etfci */
    feed_log(0x4344, 1, w4344_v6, (int)sizeof w4344_v6);
    check(wcdma_s[0].ul_hich_ack == 1 && wcdma_s[0].ul_etfci_n == 1 && fabs(wcdma_s[0].ul_etfci_sum - 45.0) < 0.01, "0x4344 v6");

    /* GPRS/GSM: 0x5072, 0x5211 */
    uint8_t g5072[7];
    memset(g5072, 0, sizeof g5072);
    put_u16(g5072, 62 | (8 << 12));
    put_u16(g5072 + 2, (uint16_t)(int16_t)(-1280)); /* -80.0 dBm */
    g5072[4] = 11; g5072[5] = 3;
    feed_log(0x5072, 1, g5072, (int)sizeof g5072);
    check(gsm_s[0].txlev == 11 && gsm_s[0].ta == 3 && gsm_s[0].burst_arfcn == 62, "0x5072 GSM serving");

    uint8_t g5231[50];
    memset(g5231, 0, sizeof g5231);
    g5231[5] = 4; g5231[6] = 2; put_u16(g5231 + 7, (uint16_t)(int16_t)-78);
    feed_log(0x5231, 1, g5231, (int)sizeof g5231);
    uint8_t g5211[45];
    memset(g5211, 0, sizeof g5211);
    g5211[1] = 0xC0; g5211[42] = 19; g5211[43] = 24; g5211[44] = 42;
    feed_log(0x5211, 1, g5211, (int)sizeof g5211);

    char out[16384];
    int len = write_stats(out, sizeof out, 1);
    check(len > 0, "section3 stats JSON produced");
    check(strstr(out, "\"rssi\":-45.50") != NULL && strstr(out, "\"rssi_rx\":[-45.50,-52.25,null,null]") != NULL, "NR RSSI JSON");
    check(strstr(out, "\"esm\":{\"type\":0,\"bid\":5,\"st\":1,\"rbid\":3,\"qci\":8}") != NULL, "ESM bearer JSON");
    check(strstr(out, "\"pca\":1,\"tpc_step\":2") != NULL, "WCDMA PCA/TPC step JSON");
    check(strstr(out, "\"egprs_c\":42,\"gmsk_bep\":19,\"psk8_bep\":24") != NULL, "EGPRS 5211 quality JSON");
}

/* 0xB0B4 v57 (LTE PDCP UL): a bearer's count that grows by 125 000 bytes in a one-second window leaves the PDCP UL
 * place of "layers" empty; LTE's PDCP UL rate is not taken. */
static void test_lte_pdcp_ul_not_in_layers(void) {
    reset_state();
    test_ms += 1000;
    uint8_t b0b4[12 + 100];
    memset(b0b4, 0, sizeof b0b4);
    b0b4[0] = 57; b0b4[5] = 1; b0b4[16] = 3; put_u32(b0b4 + 28, 10000);
    feed_log(0xB0B4, 1, b0b4, (int)sizeof b0b4);
    put_u32(b0b4 + 28, 135000);
    feed_log(0xB0B4, 1, b0b4, (int)sizeof b0b4);
    char out[16384];
    check(write_stats(out, sizeof out, 1) > 0, "write_stats LTE PDCP UL");
    check(strstr(out, "\"layers\":{\"lte\":[null,null,null,null,null,null]") != NULL, "LTE PDCP UL not in layers");
}

/* Logs whose readers are gone: none is requested, and none adds anything to the answer. The NAS and ESM states that
 * stay are still written beside them. */
static void test_removed_logs_unread(void) {
    static const uint16_t GONE[] = { 0x156B, 0x156C, 0x156D, 0x7130, 0x7131, 0x7132, 0x7B30, 0x7B31, 0x7B32, 0xB063,
                                     0xB064, 0xB16C, 0xB80C, 0xB881, 0xB885, 0xB888, 0xB959, 0xBA09, 0xBA0A };
    for (size_t k = 0; k < sizeof GONE / sizeof GONE[0]; k++) check(code_index(GONE[k]) < 0, "removed code absent from CODES[]");
    reset_state();
    test_ms += 1000;
    /* B173 v3: one record on the first carrier, one passed block for the phone (2 000 bytes, MCS 20, 50 RBs). */
    uint8_t b173[4 + 12];
    memset(b173, 0, sizeof b173);
    b173[0] = 3; b173[1] = 1;
    b173[4 + 2] = 50; b173[4 + 3] = 1; b173[4 + 4] = 1;
    b173[4 + 6] = 0x80; put_u16(b173 + 4 + 8, 2000); b173[4 + 10] = 20;
    feed_log(0xB173, 1, b173, (int)sizeof b173);
    uint8_t rlm[24];
    memset(rlm, 0, sizeof rlm);
    put_u32(rlm, VER(1, 2)); put_bits(rlm, 77, 1, 1); put_bits(rlm, 96, 1, 1); put_bits(rlm, 97, 13, 1000);
    feed_log(0xB959, 1, rlm, (int)sizeof rlm);
    uint8_t b80c[26] = { 1, 0, 0, 0, 1, 2, 0 };
    feed_log(0xB80C, 1, b80c, (int)sizeof b80c);
    uint8_t gmm[3] = { 1, 5, 0 };
    feed_log(0x7130, 1, gmm, (int)sizeof gmm);
    uint8_t deq[49];
    memset(deq, 0, sizeof deq);
    deq[0] = 3; put_u16(deq + 18, 40); put_u16(deq + 20, 4); put_u16(deq + 26, 60); put_u16(deq + 28, 2);
    feed_log(0x156C, 1, deq, (int)sizeof deq);
    uint8_t call[21];
    memset(call, 0, sizeof call);
    call[0] = 3; put_u32(call + 1, 94); put_u32(call + 13, 2); put_u32(call + 17, 1);
    feed_log(0x12C1, 1, call, (int)sizeof call);
    uint8_t afc[28];
    memset(afc, 0, sizeof afc);
    put_u32(afc, VER(3, 1)); afc[16] = 2; put_u32(afc + 24, (uint32_t)-150);
    feed_log(0xB992, 1, afc, (int)sizeof afc);
    uint8_t txagc[48];
    memset(txagc, 0, sizeof txagc);
    put_u32(txagc, 8); txagc[8] = 1; txagc[11] = 1; put_u16(txagc + 36, (uint16_t)(int16_t)-245);
    feed_log(0x1C07, 1, txagc, (int)sizeof txagc);
    uint8_t ntn[148];
    memset(ntn, 0, sizeof ntn);
    put_u32(ntn + 8, 400000); put_u32(ntn + 12, 999);
    feed_log(0xBA09, 1, ntn, (int)sizeof ntn);
    uint8_t dci[4 + 12];
    memset(dci, 0, sizeof dci);
    dci[0] = 1; dci[3] = 1; put_bits(dci + 4, 14, 1, 1); put_bits(dci + 4, 72, 1, 1);
    feed_log(0xB16C, 1, dci, (int)sizeof dci);
    uint8_t mac[16];
    memset(mac, 0, sizeof mac);
    put_u32(mac, VER(3, 1)); mac[4] = 1;
    feed_log(0xB881, 1, mac, (int)sizeof mac);
    uint8_t b0ee[19] = { 2, 6, 0, 0 };
    feed_log(0xB0EE, 1, b0ee, (int)sizeof b0ee);
    uint8_t cm[48];
    memset(cm, 0, sizeof cm);
    cm[0] = 2; cm[9] = 1; put_u32(cm + 35, 2); put_u32(cm + 43, 3);
    feed_log(0x184E, 1, cm, (int)sizeof cm);
    uint8_t b0e5[20];
    memset(b0e5, 0, sizeof b0e5);
    b0e5[0] = 1; b0e5[2] = 5; b0e5[3] = 1; b0e5[9] = 3; b0e5[10] = 1; b0e5[11] = 8;
    feed_log(0xB0E5, 1, b0e5, (int)sizeof b0e5);
    char out[16384];
    check(write_stats(out, sizeof out, 1) > 0, "write_stats removed logs");
    static const char *const KEYS[] = { "\"l2\"", "\"nr_rlm\"", "\"nr_ntn\"", "\"nr_afc\"", "\"cm_call\"", "\"qdj\"", "\"mm5g\"", "\"gmm\"" };
    for (size_t k = 0; k < sizeof KEYS / sizeof KEYS[0]; k++) check(strstr(out, KEYS[k]) == NULL, "removed section not written");
    check(strstr(out, "\"tb\":1,\"mbps\":0.016") != NULL && strstr(out, "\"mcs\":20.00") != NULL && strstr(out, "\"rbs\":50.00") != NULL, "B173 v3 still read");
    check(strstr(out, "\"nas\":{\"emm\":6,\"emm_sub\":0,\"cm_srv\":2,\"cm_dom\":3}") != NULL, "NAS states kept");
    check(strstr(out, "\"esm\":{\"type\":0,\"bid\":5,\"st\":1,\"rbid\":3,\"qci\":8}") != NULL, "ESM bearer kept");
}

static int unhex(const char *h, uint8_t *out, int cap) {
    int n = 0;
    for (; h[0] && h[1] && n < cap; h += 2) {
        unsigned v;
        if (sscanf(h, "%2x", &v) != 1) break;
        out[n++] = (uint8_t)v;
    }
    return n;
}

/* 0x5202 / 0x520A: u32 state fields, octets at +12/+20 (UL) and +8/+20 (DL). Real payloads (state and counters
 * only), fed 4085 ms apart: the gap of the 0x5202 pair; the 0x520A pair was 5159 ms apart, so its rate checks the
 * layout. */
static void test_gprs_rlc_octets(void) {
    reset_state();
    uint8_t g5231[50], b[64];
    memset(g5231, 0, sizeof g5231);
    g5231[5] = 1; g5231[6] = 1;
    feed_log(0x5231, 1, g5231, (int)sizeof g5231);
    int n = unhex("01000000000000000100000058000000000000000000000000000000000000000400000000000000000000000000", b, (int)sizeof b);
    check(n == 46, "0x5202 record is 46 B");
    feed_log(0x5202, 1, b, n); /* ack: 1 LL PDU, 88 octets */
    n = unhex("0100000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000", b, (int)sizeof b);
    check(n == 47, "0x520A record is 47 B");
    feed_log(0x520A, 1, b, n);
    test_ms += 4085;
    feed_log(0x5231, 1, g5231, (int)sizeof g5231);
    n = unhex("00000000000000004800000028440000000000000000000000000000000000000400000000000000000000000000", b, (int)sizeof b);
    feed_log(0x5202, 1, b, n); /* 72 LL PDUs, 17448 octets */
    n = unhex("0000000048000000f43000000000000000000000000000000000000027000000000000000000000000000000000000", b, (int)sizeof b);
    feed_log(0x520A, 1, b, n); /* 72 LL PDUs, 12532 octets */
    char out[16384];
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"ul_rlc_kbps\":34.00") != NULL, "0x5202 17360 octets in 4085 ms");
    check(strstr(out, "\"dl_rlc_kbps\":24.54") != NULL, "0x520A 12532 octets in 4085 ms");

    /* A shorter record (40 B) is not read: no rate. */
    reset_state();
    uint8_t g5202[40];
    memset(g5202, 0, sizeof g5202);
    feed_log(0x5231, 1, g5231, (int)sizeof g5231);
    put_u32(g5202 + 6, 1000); feed_log(0x5202, 1, g5202, (int)sizeof g5202);
    test_ms += 1000;
    feed_log(0x5231, 1, g5231, (int)sizeof g5231);
    put_u32(g5202 + 6, 6000); feed_log(0x5202, 1, g5202, (int)sizeof g5202);
    write_stats(out, sizeof out, 1);
    check(!gprs_s[0].have_ul_rlc && strstr(out, "\"ul_rlc_kbps\"") == NULL, "0x5202 40 B not read");
}

/* 0x4222 v4, v5/v7, v6/v8 and v9/v10: built records (v4 and v6/v8 samples of varying length; 16-B samples from +4;
 * 51-B samples with DC blocks and MIMO TB2). */
static void test_hs_decode_status_versions(void) {
    struct wcdma_hs_cc *c0 = &wcdma_s[0].hs[0], *c1 = &wcdma_s[0].hs[1];
    char what[64];
    {
        /* v4: 5-B header; samples of 32 B, 36 with a CRC pass, 30 with an HS-SCCH order. Status +8, order +10.2,
         * TBS +14, TB2 size +16. */
        uint8_t v[5 + 36 + 30 + 32];
        memset(v, 0, sizeof v);
        v[0] = 4; v[1] = 3;
        uint8_t *r = v + 5;
        r[8] = 0x02 | (1 << 3); put_u16(r + 14, 1000);
        r += 36; r[8] = 0x02; r[10] = 1 << 2; put_u16(r + 12, 5000);
        r += 30; r[8] = 0x02; put_u16(r + 14, 2000);
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        check(wcdma_s[0].hs_seen && c0->tb_pass == 1 && c0->tb_fail == 1 && c0->bits_pass == 1000 &&
              c0->bits_sched == 3000, "0x4222 v4 samples of 36, 30 and 32 B");

        /* One DTX sample (status 2): seen, nothing counted. */
        uint8_t d[5 + 32];
        memset(d, 0, sizeof d);
        d[0] = 4; d[1] = 1;
        d[5 + 8] = 0x02 | (2 << 3); put_u16(d + 5 + 14, 1500);
        reset_state();
        feed_log(0x4222, 1, d, (int)sizeof d);
        check(wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0 && c0->bits_sched == 0, "0x4222 v4 DTX");
        /* A CRC pass in a 32-B sample: the record ends 4 B early, so it is not read. */
        d[5 + 8] = 0x02 | (1 << 3);
        reset_state();
        feed_log(0x4222, 1, d, (int)sizeof d);
        check(!wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0, "0x4222 v4 pass in 32 B not read");

        /* MIMO (header bit 33), two blocks: TB1 pass 4000, TB2 CRC fail 2500. */
        uint8_t m[5 + 36];
        memset(m, 0, sizeof m);
        m[0] = 4; m[1] = 1; m[4] = 1 << 1;
        m[5 + 8] = 0x02 | (1 << 2) | (1 << 3); put_u16(m + 5 + 14, 4000); put_u16(m + 5 + 16, 2500);
        reset_state();
        feed_log(0x4222, 1, m, (int)sizeof m);
        check(c0->tb_pass == 1 && c0->tb_fail == 1 && c0->bits_pass == 4000 && c0->bits_sched == 6500,
              "0x4222 v4 MIMO two blocks");
        /* TB1 CRC fail 3000, TB2 pass 2000: TB2's status alone makes the sample 36 B. */
        m[5 + 8] = 0x02 | (1 << 2) | (1 << 5); put_u16(m + 5 + 14, 3000); put_u16(m + 5 + 16, 2000);
        reset_state();
        feed_log(0x4222, 1, m, (int)sizeof m);
        check(c0->tb_pass == 1 && c0->tb_fail == 1 && c0->bits_pass == 2000 && c0->bits_sched == 5000,
              "0x4222 v4 MIMO TB2 pass in 36 B");
        /* MIMO, one block (bit 2 of +8 clear): TB2's status 0 and size 2500 are not a block. */
        m[5 + 8] = 0x02 | (1 << 3); put_u16(m + 5 + 14, 4000); put_u16(m + 5 + 16, 2500);
        reset_state();
        feed_log(0x4222, 1, m, (int)sizeof m);
        check(c0->tb_pass == 1 && c0->tb_fail == 0 && c0->bits_sched == 4000, "0x4222 v4 MIMO one block");
        /* Without the MIMO header bit the two-block flag and TB2 size are not counted. */
        m[4] = 0;
        m[5 + 8] = 0x02 | (1 << 2) | (1 << 3); put_u16(m + 5 + 14, 4000); put_u16(m + 5 + 16, 2500);
        reset_state();
        feed_log(0x4222, 1, m, (int)sizeof m);
        check(c0->tb_pass == 1 && c0->tb_fail == 0 && c0->bits_sched == 4000, "0x4222 v4 TB2 without MIMO");
        /* One failed sample is 32 B: 4 B are left over, so the record is not read. */
        m[5 + 8] = 0x02;
        reset_state();
        feed_log(0x4222, 1, m, (int)sizeof m);
        check(!wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0, "0x4222 v4 bytes past the samples not read");

        /* Two samples, the second cut before its status byte (4 B) or its order byte (9 B): not read, and nothing
         * is read past the record's end. */
        for (int cut = 4; cut <= 9; cut += 5) {
            uint8_t t[5 + 36 + 9];
            memset(t, 0, sizeof t);
            t[0] = 4; t[1] = 2;
            t[5 + 8] = 0x02 | (1 << 3); put_u16(t + 5 + 14, 1000);
            if (cut > 8) t[5 + 36 + 8] = 0x02;
            reset_state();
            feed_log(0x4222, 1, t, 5 + 36 + cut);
            snprintf(what, sizeof what, "0x4222 v4 second sample cut to %d B not read", cut);
            check(!wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0, what);
        }
    }
    for (int ver = 6; ver <= 8; ver += 2) {
        /* v6/v8: 6-B header; samples of 19 B, 23 with a CRC pass, 17 with an HS-SCCH order. Status +4, order +6.2,
         * TBS +10. */
        uint8_t v[6 + 23 + 17 + 19];
        memset(v, 0, sizeof v);
        v[0] = (uint8_t)ver; v[1] = 3;
        uint8_t *r = v + 6;
        r[4] = 0x02 | (1 << 3); put_u16(r + 10, 1000);
        r += 23; r[4] = 0x02; r[6] = 1 << 2; put_u16(r + 8, 5000);
        r += 17; r[4] = 0x02; put_u16(r + 10, 2000);
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d samples of 23, 17 and 19 B", ver);
        check(wcdma_s[0].hs_seen && c0->tb_pass == 1 && c0->tb_fail == 1 && c0->bits_pass == 1000 &&
              c0->bits_sched == 3000, what);

        uint8_t d[6 + 19];
        memset(d, 0, sizeof d);
        d[0] = (uint8_t)ver; d[1] = 1;
        d[6 + 4] = 0x02 | (2 << 3); put_u16(d + 6 + 10, 1500);
        reset_state();
        feed_log(0x4222, 1, d, (int)sizeof d);
        snprintf(what, sizeof what, "0x4222 v%d DTX", ver);
        check(wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0 && c0->bits_sched == 0, what);
        d[6 + 4] = 0x02 | (1 << 3);
        reset_state();
        feed_log(0x4222, 1, d, (int)sizeof d);
        snprintf(what, sizeof what, "0x4222 v%d pass in 19 B not read", ver);
        check(!wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0, what);

        /* A failed 19-B sample with the MIMO (header bit 33) or DC (bit 40) flag: another layout, not read. */
        d[6 + 4] = 0x02;
        for (int k = 0; k < 2; k++) {
            d[4] = k ? 0 : 1 << 1;
            d[5] = k ? 1 : 0;
            reset_state();
            feed_log(0x4222, 1, d, (int)sizeof d);
            snprintf(what, sizeof what, "0x4222 v%d %s not read", ver, k ? "DC" : "MIMO");
            check(!wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0, what);
        }
        d[4] = d[5] = 0;
        reset_state();
        feed_log(0x4222, 1, d, (int)sizeof d);
        snprintf(what, sizeof what, "0x4222 v%d fail in 19 B", ver);
        check(wcdma_s[0].hs_seen && c0->tb_fail == 1 && c0->bits_sched == 1500, what);
    }
    for (int ver = 5; ver <= 7; ver += 2) {
        /* 4 samples of 16 B: pass QPSK 1000, pass 16QAM 2000, an HS-SCCH order, a DTX. */
        uint8_t v[4 + 4 * 16];
        memset(v, 0, sizeof v);
        v[0] = (uint8_t)ver; v[1] = 4;
        uint8_t *r = v + 4;
        r[4] = 0x02 | (1 << 2); put_u16(r + 7, 1000);
        r += 16; r[4] = 0x02 | (1 << 2); r[5] = 1 << 6; put_u16(r + 7, 2000);
        r += 16; r[1] = 1 << 4; r[4] = 0x02 | (1 << 2); put_u16(r + 7, 5000);
        r += 16; r[4] = 0x02 | (2 << 2); put_u16(r + 7, 7000);
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d 16-B samples", ver);
        check(wcdma_s[0].hs_seen && c0->tb_pass == 2 && c0->tb_fail == 0 && c0->bits_pass == 3000 &&
              c0->bits_sched == 3000 && c0->mods[0] == 1 && c0->mods[1] == 1, what);
    }
    for (int ver = 9; ver <= 10; ver++) {
        uint8_t v[6 + 51];
        uint8_t *r = v + 6;
        /* DC, both carriers present: C0 CRC pass 3000 (status +5), C1 CRC fail 2000 (status +30). */
        memset(v, 0, sizeof v);
        v[0] = (uint8_t)ver; v[1] = 1; v[4] = 1 << 3; v[5] = (uint8_t)(1 | (24 << 3));
        r[0] = 3;
        r[5] = 0x02 | (1 << 3); put_u16(r + 11, 3000);
        r[30] = 0x02; put_u16(r + 36, 2000);
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d DC", ver);
        check(wcdma_s[0].hs_nc == 2 && wcdma_s[0].hs_cat == 24 && c0->tb_pass == 1 && c0->tb_fail == 0 &&
              c0->bits_pass == 3000 && c1->tb_pass == 0 && c1->tb_fail == 1 && c1->bits_sched == 2000, what);
        /* Carrier 0 absent: its block is not read even when it looks valid. */
        r[0] = 2;
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d DC carrier 0 absent", ver);
        check(c0->tb_pass + c0->tb_fail == 0 && c1->tb_fail == 1, what);
        /* Carrier 1 absent, its block looking valid: only carrier 0 counts. */
        r[0] = 1;
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d DC carrier 1 absent", ver);
        check(c0->tb_pass == 1 && c0->bits_pass == 3000 && c1->tb_pass + c1->tb_fail == 0, what);
        /* DC with MIMO CQI reporting does not fit 51 B: nothing is read. */
        r[0] = 3; v[4] |= 1 << 1;
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d DC+MIMO not read", ver);
        check(!wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail + c1->tb_pass + c1->tb_fail == 0, what);

        /* One carrier, MIMO: status +8, TBS primary +14, secondary +16; two blocks, TB1 pass, TB2 CRC fail. */
        memset(v, 0, sizeof v);
        v[0] = (uint8_t)ver; v[1] = 1; v[4] = 1 << 1; v[5] = 16 << 3;
        r[8] = 0x0F; put_u16(r + 14, 4000); put_u16(r + 16, 2500);
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d MIMO two blocks", ver);
        check(wcdma_s[0].hs_nc == 1 && c0->tb_pass == 1 && c0->tb_fail == 1 && c0->bits_pass == 4000 &&
              c0->bits_sched == 6500, what);
        /* One block: TB2 bits and size are ignored. */
        r[8] = 0x0B | (1 << 5);
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d MIMO one block", ver);
        check(c0->tb_pass == 1 && c0->tb_fail == 0 && c0->bits_sched == 4000, what);
        /* HS-SCCH order (status +2 bit 2): neither block counts. */
        r[8] = 0x0F; r[10] = 1 << 2;
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d MIMO order", ver);
        check(wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0, what);

        /* Two samples, 51 B apart: one block, pass 1000; then two blocks, TB1 pass 4000, TB2 CRC fail 2500. */
        uint8_t two[6 + 2 * 51];
        memset(two, 0, sizeof two);
        two[0] = (uint8_t)ver; two[1] = 2; two[4] = 1 << 1;
        two[6 + 8] = 0x02 | (1 << 3); put_u16(two + 6 + 14, 1000);
        two[6 + 51 + 8] = 0x02 | (1 << 2) | (1 << 3); put_u16(two + 6 + 51 + 14, 4000); put_u16(two + 6 + 51 + 16, 2500);
        reset_state();
        feed_log(0x4222, 1, two, (int)sizeof two);
        snprintf(what, sizeof what, "0x4222 v%d MIMO two samples", ver);
        check(c0->tb_pass == 2 && c0->tb_fail == 1 && c0->bits_pass == 5000 && c0->bits_sched == 7500, what);

        /* One carrier without MIMO: status +4, TBS +10; DSCH status 2 is DTX, not a CRC failure. */
        memset(v, 0, sizeof v);
        v[0] = (uint8_t)ver; v[1] = 1;
        r[4] = 0x02 | (2 << 3); put_u16(r + 10, 1500);
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d DTX", ver);
        check(wcdma_s[0].hs_seen && c0->tb_pass + c0->tb_fail == 0 && c0->bits_sched == 0, what);
        r[4] = 0x02 | (1 << 3);
        reset_state();
        feed_log(0x4222, 1, v, (int)sizeof v);
        snprintf(what, sizeof what, "0x4222 v%d one carrier", ver);
        check(c0->tb_pass == 1 && c0->bits_pass == 1500, what);
    }
}

static void test_serving_width(void) {
    static const struct { int major, minor, pci, arfcn, bw, mhz; } cases[] = {
        {0, 3, 4, 6, 14, 40}, {0, 4, 4, 6, 14, 60}, {3, 0, 4, 14, 22, 15}, {3, 2, 7, 17, 25, 20}, {3, 3, 7, 17, 25, 10}
    };
    for (size_t j = 0; j < sizeof cases / sizeof cases[0]; j++) {
        reset_state();
        uint8_t b[49] = {0};
        b[0] = cases[j].minor; b[2] = cases[j].major;
        put_u16(b + cases[j].pci, 31);
        put_u32(b + cases[j].arfcn, 520350);
        put_u16(b + cases[j].bw, cases[j].mhz);
        S->nr[0].seen = (struct seen){.cell = {520350, 31}, .at = now_ms()};
        char out[16384], key[32];
        snprintf(key, sizeof key, "\"bw\":%d", cases[j].mhz);
        feed_log(0xB823, 1, b, sizeof b);
        write_stats(out, sizeof out, 1);
        check(strstr(out, key) != NULL, "B823 serving DL MHz");
        S->nr[0].seen.cell.pci++;
        write_stats(out, sizeof out, 1);
        check(!strstr(out, "\"bw\":"), "B823 other PCI");
        S->nr[0].seen.cell.pci--;
        S->nr[0].seen.cell.channel++;
        write_stats(out, sizeof out, 1);
        check(!strstr(out, "\"bw\":"), "B823 other channel");
        S->nr[0].seen.cell.channel--;
        S->nr[0].tb.cell = S->nr[0].seen.cell;
        S->nr[0].tb.mhz = 80;
        write_stats(out, sizeof out, 1);
        check(strstr(out, "\"bw\":80") != NULL, "B887 width takes precedence");
        S->nr[0].tb.mhz = 0;
        feed_log(0xB823, 1, b, cases[j].bw + 1);
        write_stats(out, sizeof out, 1);
        check(!strstr(out, "\"bw\":"), "B823 truncated width");
        b[cases[j].bw] = 63;
        feed_log(0xB823, 1, b, sizeof b);
        write_stats(out, sizeof out, 1);
        check(!strstr(out, "\"bw\":"), "B823 invalid width");
    }
}

static void test_gprs_quality(void) {
    reset_state();
    check(code_index(0x5202) >= 0 && code_index(0x520A) >= 0 && code_index(0x5211) < 0, "RLC counters live, Ack/Nack passive");
    uint8_t summary[50] = {0};
    feed_log(0x5231, 1, summary, sizeof summary);
    uint8_t q[45] = {[1] = 0x5e, [42] = 0x8c, [44] = 11};
    char out[16384];
    feed_log(0x5211, 1, q, sizeof q);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"gmsk_bep\":12,\"gmsk_cv_bep\":4") && !strstr(out, "psk8_cv_bep"), "GMSK mean and CV only");
    q[1] = 0x8e; q[42] = 0; q[43] = 0x6d; q[44] = 19;
    feed_log(0x5211, 1, q, sizeof q);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"psk8_bep\":13,\"psk8_cv_bep\":3") && !strstr(out, "gmsk_cv_bep"), "8PSK mean and CV only");
    q[1] = 0x1e;
    feed_log(0x5211, 1, q, sizeof q);
    write_stats(out, sizeof out, 1);
    check(!strstr(out, "_bep\""), "invalid BEP clears both modulations");
}

/* One second of an X60: a block for the phone that failed, then a paging block that passed (B173 v48). */
static void test_lte_bler_of_all_blocks(void) {
    static const uint8_t OWN[44] = { 0x30, 1, 0x8d, 8, 0x25, 0x21, 0x2b, 4, 1, 0, 1, 0, 1, 0, 0, 0, 0x77, 0, 0, 0, 0xf7, 5, 0x0f, 0x2b, 4, 1 };
    static const uint8_t PAGING[44] = { 0x30, 1, 0x40, 0x2c, 0x49, 0x24, 0x0b, 4, 1, 0, 1, 0, 1, 0, 0, 0, 0x82, 2, 0, 0, 0x20, 0, 6, 0x0b, 2, 1 };
    /* System information of a Snapdragon 435 (v5), and the same block made to fail. */
    uint8_t si[24] = { 5, 1, 0xad, 0x72, 0x40, 0x38, 0x15, 2, 1, 0, 0x81, 5, 0x48, 0, 0x0e, 0x15 };
    char out[16384];
    reset_state();
    S->lte[0].listed = (struct ca_cell){ .known = 1, .cell = { 1300, 7 }, .state = 2 };
    write_stats(out, sizeof out, 1);
    check(!strstr(out, "\"bler\""), "no block, no BLER");
    feed_log(0xB173, 1, PAGING, sizeof PAGING);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"tb\":0,\"mbps\":0.000,\"mbps_sched\":0.000,\"bler\":0.00") != NULL, "paging gives a BLER and no traffic");
    check(!strstr(out, "\"mcs") && !strstr(out, "\"rbs\"") && !strstr(out, "\"layers\":1"), "paging gives no MCS, RBs or layers");
    feed_log(0xB173, 1, OWN, sizeof OWN);
    feed_log(0xB173, 1, PAGING, sizeof PAGING);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"tb\":1,") && strstr(out, "\"bler\":50.00") && strstr(out, "\"mcs\":15.00") && strstr(out, "\"rbs\":43.00"),
          "one of two failed, MCS and RBs of the phone's own");
    feed_log(0xB173, 1, si, sizeof si);
    si[10] &= 0x7F;
    feed_log(0xB173, 1, si, sizeof si);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"tb\":0,") && strstr(out, "\"bler\":50.00"), "system information counts too");
    /* v3, made up: one paging block, failed. */
    const uint8_t early[16] = { 3, 1, 0, 0, 0, 0, 6, 1, 1, 0, 0x02, 2, 0x20, 0, 6, 0 };
    feed_log(0xB173, 1, early, sizeof early);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"tb\":0,") && strstr(out, "\"bler\":100.00"), "early versions");
}

/* An X55 on n78 (B887 2.5): 69 bytes that passed, 141 that failed in the same millisecond, and a block for no phone. */
static void test_nr_bler_of_bytes(void) {
    static const uint8_t PASSED[44] = { 5, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0x0d, 1, 0x71, 2, 1, 0, 0, 0,
        1, 0x71, 0x36, 0x18, 0x57, 0x28, 0x1c, 0x27, 0xa0, 8, 0x80, 0, 0x10, 0x78, 0x80, 1, 3, 0, 0xc1, 0 };
    static const uint8_t FAILED[44] = { 5, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0x0e, 1, 0x71, 2, 1, 0, 0, 0,
        1, 0x71, 0x3a, 0x18, 0x57, 0x28, 0x1c, 0x27, 0xa0, 0x11, 0x80, 0, 0x10, 0x70, 0x40, 0x21, 2, 0, 0xc1, 0 };
    static const uint8_t COMMON[44] = { 5, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1, 0x71, 2, 1, 0, 0, 0,
        1, 0x71, 2, 0x18, 0x57, 0x28, 0x1c, 0x27, 0x60, 2, 0x80, 0, 8, 0, 0x60, 0, 0x83, 0, 0xc1, 0 };
    char out[16384];
    reset_state();
    S->nr[0].seen = (struct seen){ .cell = { 640778, 87 }, .at = now_ms() };
    feed_log(0xB887, 1, PASSED, sizeof PASSED);
    feed_log(0xB887, 1, FAILED, sizeof FAILED);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"tb\":2,") && strstr(out, "\"bler\":67.14"), "NR BLER is the failed share of bytes");
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"tb\":0,") && !strstr(out, "\"bler\""), "no NR block, no BLER");
    feed_log(0xB887, 1, COMMON, sizeof COMMON);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"tb\":0,\"mbps\":0.000,\"mbps_sched\":0.000,\"bler\":0.00") && !strstr(out, "\"mcs"),
          "an NR block for no phone counts for the BLER alone");
    feed_log(0xB887, 1, FAILED, sizeof FAILED);
    feed_log(0xB887, 1, COMMON, sizeof COMMON);
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"tb\":1,") && strstr(out, "\"bler\":88.12"), "both kinds together");
}

int main(void) {
    test_lte_bler_of_all_blocks();
    test_nr_bler_of_bytes();
    test_serving_width();
    test_gprs_quality();
    test_tables_sorted();
    test_layouts_present();
    test_version_boundaries();
    test_layer_stats_v40();
    test_unwrap_1ffb();
    test_protected_nas();
    test_vocoder_and_rtp_loss();
    test_nas_gsm();
    test_lte_pdcp_ul_not_in_layers();
    test_removed_logs_unread();
    test_cm_184e_versions();
    test_section3_decoders();
    test_gprs_rlc_octets();
    test_hs_decode_status_versions();
    if (failures) {
        fprintf(stderr, "%d checks failed\n", failures);
        return 1;
    }
    puts("qc_compat_test: all checks passed");
    return 0;
}
