/*
 * efira-sdmread: a Shannon (Exynos) modem's raw log through the phone's own Shannon helper (android/modemd/efira-sdmd.c:
 * its packet(), sched_turn() and answer(), unchanged), on a computer — as efira-qdss does for Qualcomm DIAG. The Mac's
 * raw log converter (shared/engine/raw, efira.raw.Open) reads what it prints and writes the modem log with the app's code.
 *
 *   efira-sdmread [--anchor <ms> | --idx <file> | --end <ms>] [--rate <ms>] <raw|sdm>:<file>…
 *
 * In, the parts in order:
 *   raw:  DM port frames one after another — 7F [u16 len1] 00 [u16 len2 = len1 − 3] [u16 stamp] [direction A0/A1]
 *         [radio << 5 | group] [command] [u32 time] [payload] 7E — a .sdmraw (Efira's «Save raw DIAG», or a capture of
 *         the port). The u32 time counts 1/32768 s of the modem's clock (measured against the helper's wall
 *         clock) and wraps every 36.4 h; there is no wall time in such a file. The first frame's wall time
 *         is --anchor; else the .idx beside it (lines «<unix s.ms> <byte offset>»: when the reader had the bytes from that
 *         offset on) gives it — the latest it can be with every frame read at or after it came; else --end is the last
 *         frame's; else the log starts at 0 and says so.
 *   sdm:  Samsung's own log: records [u16 length][u16 0x7F39][u16 ms low][u32 ms high][u16 seq][direction][group]
 *         [command][u32 time][payload] (the record's wall time, 48-bit ms since 1970), each made the frame above again.
 *         A head before the first record is skipped.
 *
 * Out, a line each, as the app asks the helper live (ShannonSource): once every --rate ms (1000) of the log's time
 *   S <ms> <the helper's "state" reply>     the last packet of every item, by radio
 *   L <the helper's "l3" reply>             the signalling since the last one (asked as soon as 192 wait: its ring holds 256)
 * then
 *   V <the helper's "version" reply>        the firmware and interface version, if the log holds the modem's start answer
 *   O <older> <newer>                       slot records of the older interface (ICD 7.00) and the newer one
 *   E <frames> <bad bytes> <rounds> <time: 0 known, 1 from the .idx, 2 from --end, 3 none> <first ms> <last ms>
 *     <segments: the modem's clock started again within the log this many times, plus one>
 * and on the error stream «P <0..1>» as it reads. More than MAX_PARTS parts: refused (exit 2), none read.
 *
 * Build: engine/build-sdmread.sh (cc -O2 -w -I android/modemd/test/host: what bionic has and a computer lacks).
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
#include <stdio.h>
#include <limits.h>
#include <sys/stat.h>
/* The helper's clock is the log's: ms since 1970 of the frame being read, for its ages (CLOCK_MONOTONIC) and for the
 * times it stamps the signalling with (CLOCK_REALTIME). */
static long long trace_ms;
static int trace_clock(int id, struct timespec *t) { (void)id; t->tv_sec = trace_ms / 1000; t->tv_nsec = trace_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) trace_clock(id, t)
#define main helper_main
#include "../../../android/modemd/efira-sdmd.c"
#undef main
#undef clock_gettime

#define TICKS 32768LL
#define WRAP 4294967296LL
#define ROUND_GAP_MS 3600000LL
#define MAX_PARTS 256

typedef struct { int sdm; const char *path; long long size; } Part;
static Part parts[MAX_PARTS];
static int nparts;
static long long total_bytes, done_bytes;

static void progress(double base, double span) {
    static double told = -1;
    double f = base + span * (total_bytes ? (double)done_bytes / total_bytes : 1);
    if (f - told < 0.005 && f < 1) return;
    told = f;
    fprintf(stderr, "P %.3f\n", f);
}

/* ── The modem's clock ─────────────────────────────────────────────────── */

/* The u32 time unwrapped. A frame stamped far behind or far ahead keeps the time where it is (the modem's own
 * housekeeping keeps another clock; a stray stamp): unless 32 frames in a row agree on the new time — then the clock
 * started again (the DM session was started anew: the phone's helper restarted, the modem did) and a segment begins.
 * The time returned goes on across segments without a gap (none is known); [seg] counts them, [rel] is the time within
 * the segment. */
typedef struct {
    int64_t first, last, wraps, base, rel;
    int started, seg, cand_n;
    int64_t cand_first, cand_last;
} Clock;
static int64_t clock_step(Clock *c, uint32_t tick) {
    if (!c->started) {
        c->started = 1;
        c->first = c->last = tick;
        return 0;
    }
    int64_t un = (int64_t)tick + c->wraps * WRAP;
    int wrapped = 0;
    if (un + WRAP / 2 < c->last) { un += WRAP; wrapped = 1; }
    int64_t d = un - c->last;
    if ((d >= 0 && d < TICKS * 3600) || (d < 0 && -d < TICKS * 5)) {
        if (wrapped) c->wraps++;
        if (d > 0) c->last = un;
        c->cand_n = 0;
    } else {
        int64_t t = tick;
        if (c->cand_n && t >= c->cand_last - TICKS * 5 && t - c->cand_last < TICKS * 5) {
            c->cand_n++;
            if (t > c->cand_last) c->cand_last = t;
        } else {
            c->cand_n = 1;
            c->cand_first = c->cand_last = t;
        }
        if (c->cand_n >= 32) {
            c->base += (c->last - c->first) * 1000 / TICKS;
            c->first = c->cand_first;
            c->last = c->cand_last;
            c->wraps = 0;
            c->seg++;
            c->cand_n = 0;
        }
    }
    c->rel = (c->last - c->first) * 1000 / TICKS;
    return c->base + c->rel;
}

/* ── Reading the parts ─────────────────────────────────────────────────── */

typedef void (*on_frame)(const uint8_t *frame, int n, long long wall, long long offset);
static long frames, bad;

/* A .sdm record made a DM frame again. */
static uint8_t rebuilt[70000];
static int rebuild(const uint8_t *pkt, int len) {
    int payload = len - 17;
    if (payload < 0 || payload + 16 > (int)sizeof rebuilt) return -1;
    int len1 = payload + 14, len2 = payload + 11;
    uint8_t *f = rebuilt;
    f[0] = 0x7f; f[1] = len1 & 0xff; f[2] = len1 >> 8; f[3] = 0; f[4] = len2 & 0xff; f[5] = len2 >> 8;
    f[6] = 0; f[7] = 0;
    f[8] = pkt[10]; f[9] = pkt[11]; f[10] = pkt[12];
    memcpy(f + 11, pkt + 13, 4);
    memcpy(f + 15, pkt + 17, (size_t)payload);
    f[15 + payload] = 0x7e;
    return payload + 16;
}

/* Where the first of three .sdm records in a row starts in [b, b + n); −1 when none. */
static long sdm_start(const uint8_t *b, long n) {
    for (long p = 0; p + 4 <= n && p < 65536; p++) {
        long at = p;
        int good = 0;
        while (good < 3 && at + 4 <= n) {
            int len = b[at] | b[at + 1] << 8;
            if (len < 17 || (b[at + 2] | b[at + 3] << 8) != 0x7f39) break;
            at += 2 + len;
            good++;
        }
        if (good >= 3 || (good >= 1 && at == n)) return p;
    }
    return -1;
}

static int read_parts(on_frame each) {
    static uint8_t buf[1 << 21];
    long long base = 0;
    for (int k = 0; k < nparts; k++) {
        FILE *in = fopen(parts[k].path, "rb");
        if (!in) { fprintf(stderr, "cannot read %s\n", parts[k].path); return -1; }
        size_t have = 0, pos = 0;
        long long consumed = 0;   /* bytes of the file before buf[0] */
        int started = !parts[k].sdm;
        for (;;) {
            size_t got = fread(buf + have, 1, sizeof buf - have, in);
            have += got;
            done_bytes += (long long)got;
            pos = 0;
            if (!started) {
                long s = sdm_start(buf, (long)have);
                if (s < 0 && got > 0 && have < sizeof buf) continue;
                if (s < 0) { bad += (long)have; pos = have; } else { bad += s; pos = (size_t)s; started = 1; }
            }
            while (started && pos < have) {
                if (parts[k].sdm) {
                    if (have - pos < 2) break;
                    int len = buf[pos] | buf[pos + 1] << 8;
                    if (len < 17 || (have - pos >= 4 && (buf[pos + 2] | buf[pos + 3] << 8) != 0x7f39)) {
                        /* lost step: look for the next record */
                        long s = sdm_start(buf + pos + 1, (long)(have - pos - 1));
                        if (s < 0) { if (got == 0) { bad += (long)(have - pos); pos = have; } break; }
                        bad += s + 1;
                        pos += (size_t)s + 1;
                        continue;
                    }
                    if (have - pos < (size_t)len + 2) break;
                    const uint8_t *pkt = buf + pos + 2;
                    long long wall = (long long)((uint64_t)(pkt[4] | pkt[5] << 8 | pkt[6] << 16 | (uint64_t)pkt[7] << 24) << 16 | (pkt[2] | pkt[3] << 8));
                    int n = rebuild(pkt, len);
                    if (n > 0) { frames++; each(rebuilt, n, wall, base + consumed + (long long)pos); }
                    pos += (size_t)len + 2;
                    continue;
                }
                if (buf[pos] != 0x7f) { pos++; bad++; continue; }
                if (have - pos < 15) break;
                int len1 = buf[pos + 1] | (buf[pos + 2] << 8), len2 = buf[pos + 4] | (buf[pos + 5] << 8);
                if (len1 < 13 || len2 + 3 != len1) { pos++; bad++; continue; }
                if (have - pos < (size_t)len1 + 2) break;
                if (buf[pos + 1 + len1] != 0x7e) { pos++; bad++; continue; }
                frames++;
                each(buf + pos, len1 + 2, -1, base + consumed + (long long)pos);
                pos += (size_t)len1 + 2;
            }
            memmove(buf, buf + pos, have - pos);
            consumed += (long long)pos;
            have -= pos;
            if (got == 0) { bad += (long)have; break; }
        }
        fclose(in);
        base += parts[k].size;
    }
    return 0;
}

/* ── Pass one (a .sdmraw's anchor from its .idx, or its end) ──────────── */

typedef struct { long long ms, offset; } Mark;
static Mark *marks;
static int nmarks, mark_at;
static Clock scan_clock;
static long long scan_last;
/* Each segment's anchor (its first frame's wall time) from the .idx: the latest it can be with every frame of it read at
 * or after it came. LLONG_MAX: no mark fell in it. */
static long long *seg_anchor;
static int seg_cap;

static void seg_room(int seg) {
    if (seg < seg_cap) return;
    int cap = seg_cap ? seg_cap : 16;
    while (cap <= seg) cap *= 2;
    seg_anchor = realloc(seg_anchor, sizeof *seg_anchor * cap);
    for (int i = seg_cap; i < cap; i++) seg_anchor[i] = LLONG_MAX;
    seg_cap = cap;
}

static void scan_frame(const uint8_t *f, int n, long long wall, long long offset) {
    (void)n; (void)wall;
    if (f[8] != 0xa1) return;
    scan_last = clock_step(&scan_clock, rd32(f + 11));
    while (mark_at + 1 < nmarks && marks[mark_at + 1].offset <= offset) mark_at++;
    seg_room(scan_clock.seg);
    if (nmarks && marks[mark_at].offset <= offset) {
        long long can = marks[mark_at].ms - scan_clock.rel;
        if (can < seg_anchor[scan_clock.seg]) seg_anchor[scan_clock.seg] = can;
    }
}

static int load_idx(const char *path) {
    FILE *in = fopen(path, "r");
    if (!in) return -1;
    int cap = 4096;
    marks = malloc(sizeof *marks * cap);
    double s;
    long long off;
    while (fscanf(in, "%lf %lld", &s, &off) == 2) {
        if (nmarks == cap) { cap *= 2; marks = realloc(marks, sizeof *marks * cap); }
        marks[nmarks++] = (Mark){ (long long)(s * 1000 + 0.5), off };
    }
    fclose(in);
    return nmarks > 0 ? 0 : -1;
}

/* ── Pass two ──────────────────────────────────────────────────────────── */

static long long anchor, rate = 1000, next_round, first_ms, last_ms;
static long rounds, older, newer;
static int segments = 1;
static int anchor_from_end;
static int64_t l3_last;
static Clock run_clock;

static void ask(const char *prefix, const char *question) {
    fputs(prefix, stdout);
    fflush(stdout);
    answer(1, question);
}

static void ask_l3(void) {
    char q[96];
    snprintf(q, sizeof q, "{\"cmd\":\"l3\",\"since\":%lld}", (long long)l3_last);
    ask("L ", q);
    l3_last = next_number - 1;
}

static void round_out(void) {
    ask_l3();
    char head[48];
    snprintf(head, sizeof head, "S %lld ", trace_ms);
    ask(head, "{\"cmd\":\"state\"}");
    rounds++;
}

static void run_frame(const uint8_t *f, int n, long long wall, long long offset) {
    (void)offset;
    long long ms;
    if (wall >= 0) {
        /* A .sdm record's own wall time; one stamped before the last keeps the time where it is. */
        ms = wall > trace_ms || trace_ms == 0 ? wall : trace_ms;
    } else if (f[8] == 0xa1) {
        long long chained = anchor + clock_step(&run_clock, rd32(f + 11));
        /* A segment the .idx anchors starts at its own time; others go on from the one before. */
        if (run_clock.seg < seg_cap && seg_anchor[run_clock.seg] != LLONG_MAX) {
            long long at = seg_anchor[run_clock.seg] + run_clock.rel;
            ms = at > trace_ms || !trace_ms ? at : trace_ms;
        } else {
            ms = chained > trace_ms || !trace_ms ? chained : trace_ms;
        }
    } else {
        ms = trace_ms ? trace_ms : anchor;
    }
    if (!first_ms) first_ms = ms;
    if (next_round == 0) next_round = ms - ms % rate + rate;
    /* A leap of over an hour (a damaged stamp, a log resumed later) gets one round, not one for every step between. */
    if (ms - next_round > ROUND_GAP_MS) next_round = ms - ms % rate;
    while (ms >= next_round) {
        long long now = ms;
        trace_ms = next_round;
        sched_turn(trace_ms);
        round_out();
        trace_ms = now;
        next_round += rate;
    }
    trace_ms = ms;
    last_ms = ms;
    /* The slot records' length tells the interface (efira-sdmd.c, older_slot_record). */
    if (n >= 20 && f[8] == 0xa1 && (f[9] & 0x1f) == 0x01 && f[10] == 0xf1) {
        uint32_t id = rd32(f + 15);
        int len = n - 16;
        if (older_slot_record(id, len)) older++;
        else if ((id == 5 && len == 32) || (id == 6 && len == 52) || (id == 3 && len == 28)) newer++;
    }
    sched_turn(trace_ms);
    packet(f, n);
    if (next_number - 1 - l3_last > 192) ask_l3();
    progress(nmarks || anchor_from_end ? 0.3 : 0, nmarks || anchor_from_end ? 0.7 : 1);
}

int main(int argc, char **argv) {
    const char *idx = NULL;
    long long end = 0;
    int have_anchor = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--anchor") && i + 1 < argc) { anchor = atoll(argv[++i]); have_anchor = 1; }
        else if (!strcmp(argv[i], "--idx") && i + 1 < argc) idx = argv[++i];
        else if (!strcmp(argv[i], "--end") && i + 1 < argc) end = atoll(argv[++i]);
        else if (!strcmp(argv[i], "--rate") && i + 1 < argc) { rate = atoll(argv[++i]); if (rate < 100) rate = 100; }
        else if (!strncmp(argv[i], "raw:", 4) || !strncmp(argv[i], "sdm:", 4)) {
            if (nparts == MAX_PARTS) { fprintf(stderr, "too many log parts (at most %d)\n", MAX_PARTS); return 2; }
            struct stat st;
            const char *path = argv[i] + 4;
            if (stat(path, &st)) { fprintf(stderr, "cannot read %s\n", path); return 2; }
            parts[nparts++] = (Part){ argv[i][0] == 's', path, (long long)st.st_size };
            total_bytes += (long long)st.st_size;
        } else {
            fprintf(stderr, "usage: efira-sdmread [--anchor ms | --idx file | --end ms] [--rate ms] raw:<file>|sdm:<file>…\n");
            return 2;
        }
    }
    if (!nparts) { fprintf(stderr, "no input\n"); return 2; }
    int raw = 0;
    for (int k = 0; k < nparts; k++) if (!parts[k].sdm) raw = 1;
    int timing = 0;
    if (raw && !have_anchor) {
        if (idx && load_idx(idx) == 0) timing = 1;
        else if (end > 0) { timing = 2; anchor_from_end = 1; }
        else timing = 3;
        if (timing == 1 || timing == 2) {
            if (read_parts(scan_frame)) return 2;
            if (timing == 1) {
                /* The first segment's anchor, or the first anchored one's less the time before it. */
                int k = 0;
                while (k < seg_cap && seg_anchor[k] == LLONG_MAX) k++;
                if (k < seg_cap) anchor = seg_anchor[k];
                else timing = 3;
                segments = scan_clock.seg + 1;
            }
            if (timing == 2) { anchor = end - scan_last; segments = scan_clock.seg + 1; seg_cap = 0; }
            done_bytes = 0;
            frames = bad = 0;
            fprintf(stderr, "P 0.300\n");
        }
    }
    if (read_parts(run_frame)) return 2;
    if (trace_ms) {
        trace_ms += rate;
        sched_turn(trace_ms);
        round_out();
    }
    ask("V ", "{\"cmd\":\"version\"}");
    printf("O %ld %ld\n", older, newer);
    printf("E %ld %ld %ld %d %lld %lld %d\n", frames, bad, rounds, timing, first_ms, last_ms, run_clock.seg + 1);
    fflush(stdout);
    fprintf(stderr, "P 1.000\n");
    return 0;
}
