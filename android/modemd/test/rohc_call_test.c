/*
 * rohc_call_test.c: a call on a phone whose modem writes no 0x1568 (its IMS stack runs outside the modem): "rtp_down",
 * "rtp_up" and "speech" from the RoHC logs 0x1361 / 0x1362 and the vocoder frames 0x1914 / 0x1915 (diag_ims.h). The
 * heads are a Samsung SM8850's in an EVS call and an SM8850's in an AMR-WB one, without speech. Runs on the computer
 * (in android/modemd):
 *   cc -w -I test/host -o /tmp/rohc_call_test test/rohc_call_test.c -lm && /tmp/rohc_call_test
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
/* The helper runs on the test's clock. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static int failed = 0;
static void put16(uint8_t *p, int at, uint32_t v) { p[at] = (uint8_t)v; p[at + 1] = (uint8_t)(v >> 8); }
static void put32(uint8_t *p, int at, uint32_t v) { for (int i = 0; i < 4; i++) p[at + i] = (uint8_t)(v >> 8 * i); }
static uint64_t stamp_of(uint64_t us) { return (us / 1250) << 16 | (us % 1250) * 49152 / 1250; }

static void feed(int sub, uint16_t code, uint64_t us, const uint8_t *body, int n) {
    uint8_t log[256];
    put16(log, 0, (uint32_t)(LOG_HEADER + n));
    put16(log, 2, code);
    uint64_t t = stamp_of(us);
    for (int i = 0; i < 8; i++) log[4 + i] = (uint8_t)(t >> 8 * i);
    memcpy(log + LOG_HEADER, body, (size_t)n);
    decode_locked(sub, 1, log, LOG_HEADER + n);
}

/* A packet through RoHC: [profile] 1 RTP, 2 UDP; [error] of the decompressor. */
static void rohc(int sent, uint64_t us, uint32_t instance, uint32_t profile, uint32_t error, uint32_t small, uint32_t sn, uint32_t ts) {
    uint8_t p[76] = { 0 };
    put32(p, 0, (uint32_t)(us / 1000));
    put32(p, 4, instance);
    put32(p, 12, profile);
    put32(p, 24, error);
    put32(p, 32, small);
    put32(p, 36, 40);
    put32(p, 40, sn);
    put32(p, 56, ts);
    feed(1, sent ? 0x1361 : 0x1362, us, p, sizeof p);
}

/* A vocoder frame: [head] the frame header, [speech] bytes after it. */
static void vocoder(int sent, uint64_t us, uint32_t media, int head, int speech) {
    uint8_t p[200] = { 0 };
    put16(p, 0, (uint32_t)(55 + speech));
    put32(p, 2, 0x131E0);
    p[6] = 1; p[8] = 38;
    put32(p, 10, 0x131E1);
    p[14] = 1;
    put32(p, 16, 0x11C05000);
    p[22] = 7;
    put32(p, 28, 0x131E4);
    p[32] = 4; p[33] = 0x14;
    put32(p, 42, 0x131E7);
    p[46] = (uint8_t)(9 + speech);
    put32(p, 48, media);
    p[52] = 1; p[54] = (uint8_t)head;
    feed(1, sent ? 0x1914 : 0x1915, us, p, 55 + speech);
}

/* An IMS call's packet from the modem's own IMS stack (v11). */
static void rtp(uint64_t us, uint16_t seq) {
    uint8_t p[RTP_HEAD + 8] = { 11, 1 << 3 };
    put16(p, 2, seq);
    put32(p, 4, 0xA1B2C3D4);
    put32(p, 8, 320u * seq);
    p[12] = 1;
    put16(p, 14, 73);               /* with the RTP header */
    put16(p, 16, 61);
    feed(1, 0x1568, us, p, sizeof p);
}

static char line[65536];
static void stats(void) { memset(line, 0, sizeof line); write_stats(line, sizeof line, 1); test_ms += 1000; }

static void check(const char *what, const char *key, const char *want) {
    char mark[40], got[400];
    snprintf(mark, sizeof mark, "\"%s\":", key);
    const char *at = strstr(line, mark);
    if (!at) snprintf(got, sizeof got, "none");
    else {
        at += strlen(mark);
        const char *end = *at == '[' ? strchr(at, ']') + 1 : at + strcspn(at, ",}");
        snprintf(got, sizeof got, "%.*s", (int)(end - at), at);
    }
    const int ok = !strcmp(got, want);
    printf("%s %s: %s %s%s%s\n", ok ? "ok  " : "FAIL", what, key, got, ok ? "" : ", wanted ", ok ? "" : want);
    failed |= !ok;
}

int main(void) {
    const uint64_t t0 = 1000000000000ull;
    uint64_t t = t0;
    uint32_t sn = 1, ts = 5000;

    /* EVS 24.4 both ways, a second each. The first is not reported yet. */
    static const uint8_t swb[11] = { 0, 0x50, 0xC0, 0x11, 2, 2, 2, 0x0F, 0xFF, 0xFF, 0xFF };
    event_ring_locked(1, 2883, swb, sizeof swb);
    for (int second = 0; second < 2; second++) {
        for (int i = 0; i < 50; i++, t += 20000, sn++, ts += 320) {
            vocoder(1, t, 0x10FD8, 0x16, 61); vocoder(0, t, 0x10FD8, 0x16, 61);
            rohc(1, t, 1, 1, 0, 3, sn, ts); rohc(0, t, 2, 1, 0, 1, sn + 7, ts + 9);
        }
        stats();
        if (!second) { check("first second", "speech", "none"); check("first second", "rtp_down", "none"); }
    }
    check("EVS", "speech", "[\"EVS-SWB 24.4\",\"EVS-SWB 24.4\"]");
    check("EVS", "rtp_down", "[1000,50,3050,0,61,-1,0.00,16000,100,0,null,null,0]");
    check("EVS", "rtp_up", "[1000,50,3050,0,61,-1,0.00,16000,100,0,null,null,0]");
    check("EVS", "vocoder", "{\"frames\":100");

    /* Received: silence, a SID each eighth frame. Two packets lost, one more failed in the decompressor; RTCP beside
     * them is no RTP packet. */
    uint32_t down = sn + 7;
    for (int i = 0; i < 48; i++, t += 20000, ts += 320) {
        vocoder(0, t, 0x10FD8, i % 8 ? 0x0F : 0x1C, i % 8 ? 0 : 6);
        if (i % 8) continue;
        if (i == 16) { down += 2; rohc(0, t, 2, 1, 4, 4, down++, ts + 9); }
        else rohc(0, t, 2, 1, 0, 4, down++, ts + 9);
        rohc(0, t, 2, 2, 0, 28, 0, 0);
    }
    stats();
    check("silence", "speech", "[\"EVS-SWB 24.4\",\"EVS-SWB 24.4\"]");
    check("silence and losses", "rtp_down", "[1000,5,36,3,6,-1,0.00,16000,105,3,null,null,0]");

    /* A stream of another instance beside it (video) is not the call's speech. */
    for (int i = 0; i < 20; i++, t += 20000, ts += 320) {
        vocoder(0, t, 0x10FD8, 0x16, 61);
        rohc(0, t, 2, 1, 0, 1, down++, ts + 9);
        rohc(0, t + 5000, 9, 1, 0, 1, 40000 + (uint32_t)i, 3000u * (uint32_t)(i / 3));
    }
    stats();
    check("video beside", "rtp_down", "[1000,20,1220,0,61,-1,0.00,16000,125,3,null,null,0]");

    /* The call ends (the last frame's header 0x20 is no speech); the bandwidth goes with it. */
    vocoder(0, t, 0x10FD8, 0x20, 0);
    for (int i = 0; i < 6; i++) stats();
    check("after the call", "speech", "none");
    check("after the call", "rtp_down", "none");

    /* The next call, AMR-WB with its numbers from 1 again: 23.85 sent, 12.65 received; AMR's payload size is not known. */
    t += 20000000; ts = 77;
    for (int second = 0; second < 2; second++) {
        for (int i = 0; i < 50; i++, t += 20000, ts += 320) {
            const uint32_t n = 1 + (uint32_t)(50 * second + i);
            vocoder(1, t, 0x10FC7, 0x08, 60); vocoder(0, t, 0x10FC7, 0x02, 32);
            rohc(1, t, 1, 1, 0, i || second ? 3 : 41, n, ts); rohc(0, t, 2, 1, 0, 1, n, ts);
        }
        stats();
    }
    check("AMR-WB", "speech", "[\"AMR-WB 12.65\",\"AMR-WB 23.85\"]");
    check("AMR-WB", "rtp_down", "[1000,50,1600,0,0,-1,0.00,16000,100,0,null,null,0]");
    check("AMR-WB", "rtp_up", "[1000,50,3000,0,0,-1,0.00,16000,100,0,null,null,0]");

    /* Where 0x1568 comes, it is what counts. */
    for (int i = 0; i < 50; i++, t += 20000, ts += 320) {
        vocoder(0, t, 0x10FC7, 0x02, 32);
        rohc(0, t, 2, 1, 0, 1, 101 + (uint32_t)i, ts);
        rtp(t, (uint16_t)(101 + i));
    }
    stats();
    check("with 0x1568", "rtp_down", "[1000,50,3050,0,61,-1,0.00,16000,50,0,null,null,2712847316]");

    /* A 3G call: the vocoder alone names the codec, no packets. */
    for (int i = 0; i < 6; i++) stats();
    for (int second = 0; second < 2; second++) {
        for (int i = 0; i < 50; i++, t += 20000) vocoder(0, t, 0x10FC6, 0x07, 31);
        stats();
    }
    check("no packets", "speech", "[\"AMR 12.20\",null]");
    check("no packets", "rtp_down", "none");
    return failed;
}
