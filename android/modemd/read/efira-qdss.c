/*
 * efira-qdss: an iPhone's baseband trace (from a sysdiagnose) through the DIAG helper's own readers, for efira.app/mlog.
 *
 * An iPhone with a Qualcomm modem and Apple's «Baseband» logging profile keeps the modem's DIAG trace in the
 * sysdiagnose under logs/Baseband/log-bb-…-qdss/ (1 MB chunks of CoreSight frames). The page takes the DIAG packets out
 * of it in the browser (view.js, `iphoneTrace`) and sends only them:
 *
 *   "EFIRADG1" [u32 meta length][meta: JSON] then [u32 length][one DIAG packet as the modem wrote it]…
 *
 * (the meta is the service's to read; skipped here). Each packet goes through md_packet() of diag_md.h — the same
 * path a memory-device session takes on a phone: the 0x98 header names the SIM, 0x10 logs and 0x60 events are handed
 * on, an enciphered 0x9E log is not. The helper's clock is the modem's: the time of the last log, where the logs' own
 * times put it (the clock, below).
 *
 * Out, one line each, as the app would have asked the helper live once a second of the modem's time:
 *   S <sim> <ms> <the helper's "stats" reply for that SIM>
 *   L <the helper's "l3" reply: the signalling kept since the last one>
 *   C <sim> <ms> <payload of an LTE serving cell info log, 0xB0C2, in hex>  (the helper does not read it; ms: where the
 *     log was placed)
 *   Q <sim> <ms> <a QMI packet out of the iPhone's system log, in hex>  (a record [0xEF][u8 SIM][u64 ms][QMUX packet])
 *   T <sim> <ms> <from the phone> <a SIP message of iOS's IMS, its text in hex>  (a record [0xEC][SIM][u64 ms][dir][text])
 *   E <packets> <logs handed on> <of them behind the clock> <QMI packets> <logs with the clock unset> <windows ended> <SIP>
 * A record [0xED] alone ends a window: one sysdiagnose's trace before the next (several archives go in one after
 * another), or a gap the reader before knows of (a recorder's pause, the next file of a chain).
 *
 * Build (Linux or macOS; build.sh does it beside the jar), with <modemd> the repository's android/modemd:
 *   cc -O2 -w -I <modemd> -I <modemd>/test/host -o efira-qdss efira-qdss.c -lm -lpthread
 * The helper's sources come from <modemd>; test/host gives what bionic has and a computer lacks.
 * glibc gives accept4, pipe2 and struct ucred only with _GNU_SOURCE (bionic always does): the server is Debian.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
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
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
/* The helper's clock is the trace's: the time of the modem's last log, since 1970 for the times it stamps the signalling
 * with (CLOCK_REALTIME) and from an own zero for its ages and windows (CLOCK_MONOTONIC). The helper keeps those in a long,
 * 32 bits on a 32-bit phone: milliseconds since 1970 do not fit it, and half the time come out negative, below the 0 that
 * stands for "never". */
static long long trace_ms;
static long long clock_zero;       /* the trace's time where CLOCK_MONOTONIC is 0 */
static int trace_clock(int id, struct timespec *t) {
    const long long ms = id == CLOCK_MONOTONIC ? trace_ms - clock_zero : trace_ms;
    t->tv_sec = ms / 1000;
    t->tv_nsec = ms % 1000 * 1000000;
    return 0;
}
#define clock_gettime(id, t) trace_clock(id, t)
/* md_packet hands on what it passes by writing to a socket that take_handed reads (diag_md.h, md_put): here the pair
 * is a buffer in memory with two descriptor numbers no file has, as in the Windows build (windows/raw-import), which
 * gives its own. Through a socket pair a packet cost five system calls, most of the time a log took. */
#ifndef EFIRA_PAIR_WRITE
#define EFIRA_QDSS_PAIR
#define EFIRA_PAIR_READ (-3)
#define EFIRA_PAIR_WRITE (-2)
static uint8_t *pair_bytes;
static size_t pair_have, pair_taken, pair_room;
static int pair_of(int fds[2]) {
    fds[0] = EFIRA_PAIR_READ;
    fds[1] = EFIRA_PAIR_WRITE;
    return 0;
}
/* Into the pair; anything else (the helper's answers, on descriptor 1) as it was. */
static ssize_t pair_write(int fd, const void *s, size_t n) {
    if (fd != EFIRA_PAIR_WRITE) return write(fd, s, n);
    if (pair_have + n > pair_room) {
        size_t room = pair_room ? pair_room : 1 << 16;
        while (room < pair_have + n) room *= 2;
        uint8_t *grown = realloc(pair_bytes, room);
        if (!grown) { errno = ENOMEM; return -1; }
        pair_bytes = grown;
        pair_room = room;
    }
    memcpy(pair_bytes + pair_have, s, n);
    pair_have += n;
    return (ssize_t)n;
}
/* Out of the pair as out of a non-blocking socket: what is there, up to [n] bytes; -1 when nothing is. */
static ssize_t pair_read(int fd, void *into, size_t n) {
    if (fd != EFIRA_PAIR_READ) return read(fd, into, n);
    if (pair_taken == pair_have) return -1;
    size_t take = n < pair_have - pair_taken ? n : pair_have - pair_taken;
    memcpy(into, pair_bytes + pair_taken, take);
    pair_taken += take;
    if (pair_taken == pair_have) pair_taken = pair_have = 0;
    return (ssize_t)take;
}
#define write(fd, s, n) pair_write(fd, s, n)
#endif
#define main helper_main
#include "efira-diagd.c"
#undef main
#undef clock_gettime
#ifdef EFIRA_QDSS_PAIR
#undef write
#define socketpair(domain, type, protocol, fds) pair_of(fds)
#define setsockopt(fd, level, name, value, size) ((void)(fd), (void)(value), (void)(size))
#define fcntl(fd, command, flags) ((void)(fd))
#define read(fd, into, n) pair_read(fd, into, n)
#endif

/* DIAG time: the upper 48 bits count 1.25 ms from the GPS epoch (1980-01-06), shown as UTC. */
#define GPS_EPOCH_MS 315964800000LL
#define UNSET_BEFORE_MS 1262304000000LL   /* 2010-01-01: a log stamped before it is from a clock not set (1980 GPS epoch) */
static long long diag_ms(uint64_t ts) { return GPS_EPOCH_MS + (long long)((ts >> 16) * 5 / 4); }

static int handed[2];   /* md_packet writes what it hands on here, take_handed reads it */

/* What md_packet handed on, read back as the helper's own reader does (diag_md.h, md_reader). */
static void take_handed(void) {
    static uint8_t body[65536];
    uint8_t h[4];
    for (;;) {
        ssize_t got = read(handed[0], h, 4);
        if (got != 4) return;
        int n = h[2] | h[3] << 8, at = 0;
        while (at < n) {
            ssize_t r = read(handed[0], body + at, (size_t)(n - at));
            if (r <= 0) return;
            at += (int)r;
        }
        int sub = h[1] == 0 || h[1] == 3 ? 1 : h[1];
        if (sub > SIMS) continue;
        pthread_mutex_lock(&lock);
        if (h[0] == 1) decode_locked(sub, h[1] == 1 || h[1] == 2, body, n);
        else if (h[0] == 6) event_md_locked(sub, body, n);
        pthread_mutex_unlock(&lock);
    }
}

/* The signalling as it came, told in replies of L3_REPLY. Asked as soon as that many are waiting, not once a second:
 * the helper keeps L3_RING of them, and an attach can write more than that in a second of the modem's time (RRC, NAS
 * and
 * the modem's events). Asked once a second, the oldest were written over before they were read, and the replies from a
 * place written over gave the same oldest ones again. */
static uint32_t l3_since;
static void round_signalling(void) {
    while (l3_since < l3_seq) {
        fputs("L ", stdout);
        fflush(stdout);
        write_l3(1, l3_since);
        uint32_t next = l3_since + L3_REPLY;
        l3_since = next < l3_seq ? next : l3_seq;
    }
}

static void round_stats(void) {
    static char text[262144];
    pthread_mutex_lock(&lock);
    lte_up_settle();
    pthread_mutex_unlock(&lock);
    for (int sim = 1; sim <= SIMS; sim++) {
        int n = write_stats(text, sizeof text, sim);
        if (n <= 0) continue;
        while (n > 0 && (text[n - 1] == '\n' || text[n - 1] == '\r')) n--;
        printf("S %d %lld %.*s\n", sim, trace_ms, n, text);
    }
    fflush(stdout);
}

/* The clock. A log's DIAG time is the modem's. Around a modem restart the modem may stamp its logs from another base for
 * a while, seconds to hours behind or ahead, in real time, and then return to its clock or stay on the new base; a few
 * logs of a slow task may come seconds late. Each log is seen as it comes:
 *  - less than CLOCK_BEHIND behind the clock or CLOCK_AHEAD ahead of it: decoded in the second the clock is at (the
 *    layers' own clocks differ by up to 2 s);
 *  - further: that log and every packet after it are held, in order, as a run, until the logs show what it was. A run
 *    behind holds every log that is still CLOCK_BEHIND behind the clock it began at; of those, a log nearer that clock
 *    than the run's latest log is one sent late, not of the run (a run of under STRAY_LOGS such logs gives way to a log
 *    further behind). A run ahead holds the logs that follow its latest one. The run is then let go as one of:
 *    END   another base that returned: the run fits in the time between its start and the log that returns to the
 *          clock (CLOCK_FIT), and is moved to end 1 ms before that log;
 *    LATE  logs sent late: a run behind whose logs reach the clock on their own in a burst of the recorder's time, or
 *          that returns without fitting, is decoded in the current second; of a long one (HELD_DENSE) the per-second
 *          counts are left out (late_counted);
 *    SAME  a pause: a run ahead by less than CLOCK_FOLLOW that does not return, at its own times;
 *    STEP  a run ahead by CLOCK_FOLLOW or more that never returns, or a lasting run behind (HELD_MS and HELD_LOGS).
 *          A run behind still held at the window or buffer limit needs HELD_DENSE logs or, for fewer logs,
 *          ran_along with a recorder (at least CLOCK_BEHIND and half that span elapsed on the recorder) or
 *          CLOCK_FIRST of its own time without one. If it catches up on its own, ran_along decides.
 *          The new base continues from the clock (clock_off). Late logs among it stay in the current second.
 *          A return to the previous base restores the previous offset.
 *  - a log that neither goes on with the run nor returns to the clock (a return is ahead of where the clock stood by the
 *    run's span and less than CLOCK_FOLLOW; after a run of under STRAY_LOGS, less than CLOCK_FIRST) moves nothing: it is
 *    held as sent late, a bad stamp. STRAY_LOGS of them one after another that agree with each other are a base: the run
 *    is let go before them (one of under STRAY_LOGS that is CLOCK_FOLLOW or more ahead as bad stamps, in the current
 *    second) and they go through these rules. So no log carries the clock CLOCK_FOLLOW ahead by itself.
 *  - a window's first logs are held, by base, until a base is decided: the one the recorder's time agrees with
 *    ([0xEE]); without it the first base to last, or, at HELD_BYTES, a base past FIRST_BASES or the window's end, the
 *    base with the most logs if it has HELD_LOGS, else the first (first_decide). A base CLOCK_FOLLOW or more from the
 *    first one is judged by the recorder's time when each base began, else by --span. If both are outside the span's
 *    margin the nearer one wins. On a tie the first base wins if solid. Logs before the decided base's first
 *    one, on other bases, are laid end to end before it, and the rest go through the rules above from that log on.
 * A jump ahead by CLOCK_FOLLOW or more that does not return is taken for a step, not for a gap: a reader that knows a
 * gap (a recorder's own time, a file boundary) ends the window with [0xED] before it.
 * Limits without a recorder:
 *  - For bases CLOCK_FOLLOW or more apart with no deciding evidence, a solid false start can keep the whole window
 *    on the wrong base. A sparse true start followed by a lasting step can put the whole window on the new base.
 *  - A lasting step under CLOCK_FOLLOW early in a window can move the opening logs onto the new base.
 *    A real pause of CLOCK_FIRST or more there can look like a change of base.
 *  - A step back under about HELD_MS + CLOCK_BEHIND, or a sparse tail under CLOCK_FIRST, can look like late logs.
 * With or without a recorder, after a step back by D a pause from D - CLOCK_BEHIND to D + CLOCK_FOLLOW can restore
 * the previous offset. */
#define CLOCK_BEHIND 3000LL
#define CLOCK_AHEAD 3000LL
#define CLOCK_FOLLOW 600000LL      /* a run ahead by less than this that does not return is a pause; by more, a step */
#define CLOCK_FIRST 60000LL        /* among a window's first logs, a jump ahead by this or more is another base */
#define CLOCK_FIT 1000LL           /* a run's own span may exceed the time from its start to its return by this */
#define STRAY_LOGS 8               /* a base that fewer logs one after another agree on is a few bad stamps */
#define HELD_MS 20000LL            /* held logs of one base spanning this ... */
#define HELD_LOGS 2000             /* ... and this many: a base that lasts */
#define HELD_DENSE 256             /* of this many logs sent late, the per-second counts are left out */
#define HELD_BYTES (16u << 20)     /* held packets never take more: the run is let go first */
#define FIRST_BASES 8              /* bases told apart among a window's first logs; one more decides */

/* Held packets, each [u32 length][u32 base][i64 ms, 0: no time of its own][the packet]. */
#define HELD_HEAD 16
struct waiting { uint8_t *bytes; size_t have, room; };

static int waiting_put(struct waiting *h, const uint8_t *packet, uint32_t n, long long ms, uint32_t base) {
    size_t need = h->have + HELD_HEAD + n;
    if (need > HELD_BYTES) return -1;
    if (need > h->room) {
        size_t room = h->room ? h->room : 1 << 16;
        while (room < need) room *= 2;
        if (room > HELD_BYTES) room = HELD_BYTES;
        uint8_t *grown = realloc(h->bytes, room);
        if (!grown) return -1;
        h->bytes = grown;
        h->room = room;
    }
    uint8_t *at = h->bytes + h->have;
    for (int b = 0; b < 4; b++) at[b] = (uint8_t)(n >> 8 * b);
    for (int b = 0; b < 4; b++) at[4 + b] = (uint8_t)(base >> 8 * b);
    for (int b = 0; b < 8; b++) at[8 + b] = (uint8_t)((unsigned long long)ms >> 8 * b);
    memcpy(at + HELD_HEAD, packet, n);
    h->have = need;
    return 0;
}

/* The held packet at [*at] (then past it): its bytes, length, base and time. */
static const uint8_t *waiting_next(const struct waiting *h, size_t *at, uint32_t *n, uint32_t *base, long long *ms) {
    const uint8_t *r = h->bytes + *at;
    *n = le32(r);
    *base = le32(r + 4);
    unsigned long long t = 0;
    for (int b = 7; b >= 0; b--) t = t << 8 | r[8 + b];
    *ms = (long long)t;
    *at += HELD_HEAD + *n;
    return r + HELD_HEAD;
}

/* Every held log with a time of its own on [base]. */
static void waiting_tag(struct waiting *h, uint32_t base) {
    for (size_t at = 0; at < h->have; ) {
        uint8_t *r = h->bytes + at;
        uint32_t n = le32(r);
        int timed = 0;
        for (int b = 0; b < 8; b++) timed |= r[8 + b];
        if (timed) for (int b = 0; b < 4; b++) r[4 + b] = (uint8_t)(base >> 8 * b);
        at += HELD_HEAD + n;
    }
}

/* Empty again; a large buffer is given back. */
static void waiting_clear(struct waiting *h) {
    if (h->room > 1u << 20) {
        free(h->bytes);
        h->bytes = NULL;
        h->room = 0;
    }
    h->have = 0;
}

enum { RUN_NONE, RUN_BEHIND, RUN_AHEAD };
static struct {
    int kind;
    long long t0;                  /* the clock when the run began */
    long long first, lo, hi;       /* the run's own logs' times (ms), before clock_off */
    long long rec0;                /* the recorder's time when the run began (0: not known) */
    long logs;
    struct waiting waits;
} held;
/* A held log's base field in a run: of the run, or sent late (decoded in the second it comes to). */
enum { HELD_RUN, HELD_LATE };
/* The latest held logs, one after another, that neither go on with the run nor return to the clock but agree with each
 * other: held as sent late, unless STRAY_LOGS of them make a base (other_base). */
static struct {
    size_t at;                     /* where the first of them is held */
    long long hi;                  /* the latest one's time (ms), before clock_off */
    long long rec;                 /* the recorder's time when they began (0: not known) */
    int logs;
} other;
/* A window's first logs, by base: a log is on a base when it is less than CLOCK_BEHIND before its earliest log and
 * less than CLOCK_FIRST after its latest (on_base). */
static struct {
    int open, bases, last;
    struct { long long first, lo, hi, rec; long logs; } base[FIRST_BASES];
    struct waiting waits;
} win = { .open = 1 };
/* The recorder's time of the packets that follow ([0xEE], ms since 1970; 0: not known). The modem's clock and the
 * recorder's differ by seconds, and logs reach the recorder up to a minute late: a log within CLOCK_FIRST of it is on
 * the recorder's time. */
static long long recorder_ms;
/* The time the log lies in (--span, ms since 1970; 0: open): its track's, or the file's time as its latest end. */
static long long span_lo, span_hi;
static long long clock_off;        /* added to every log's own time: the lasting step in force */
static long long step_from;        /* the offset before the last step, while [stepped] */
static long long step_at;          /* the clock when that step began */
static int stepped;
static long long next_round;
static long back;

/* A window's clock goes on from the last one's end by the time between them, at most CLOCK_GAP: longer than any age the
 * helper compares, so all it kept is old, and small enough for a long after hundreds of windows. */
#define CLOCK_GAP 3600000
static long long window_end, window_end_clock;     /* the last window's end: the trace's time and CLOCK_MONOTONIC */
static void clock_starts(void) {
    long long gap = trace_ms - window_end;
    if (gap < 0 || gap > CLOCK_GAP) gap = CLOCK_GAP;
    clock_zero = trace_ms - window_end_clock - gap;
}
static void clock_ends(void) {
    window_end = trace_ms;
    window_end_clock = trace_ms - clock_zero;
    trace_ms = 0;
    next_round = 0;
}

/* One packet to the helper at [at] (ms, the clock's; 0: the second the clock is at). */
static void feed(const uint8_t *packet, uint32_t n, long long at) {
    if (at > trace_ms) trace_ms = at;
    if (trace_ms == 0) return;
    if (next_round == 0) {
        next_round = trace_ms - trace_ms % 1000 + 1000;
        clock_starts();
        for (int i = 0; i < SIMS; i++) sims[i].window_start = now_ms();
    }
    /* A round once a second of the modem's time, before the log that is past it. */
    while (trace_ms >= next_round) {
        long long now = trace_ms;
        trace_ms = next_round;
        round_signalling();
        round_stats();
        trace_ms = now;
        next_round += 1000;
    }
    const uint8_t *p = packet;
    uint32_t left = n;
    if (left >= 8 && p[0] == 0x98) { p += 8; left -= 8; }
    /* LTE's serving cell info (B0C2): the cell's identity, network, tracking area and width, which the helper does not
     * read — on an iPhone nothing else names them while connected (no QMI; a SIB1 only when read). */
    if (left > 16 && p[0] == 0x10 && le16(p + 6) == 0xB0C2) {
        int sim = p != packet ? (int)le32(packet + 4) : 1;
        printf("C %d %lld ", sim, at > 0 ? at : trace_ms);
        for (uint32_t i = 16; i < left; i++) printf("%02x", p[i]);
        putchar('\n');
    }
    md_packet(handed[1], packet, (int)n);
    take_handed();
    if (l3_seq - l3_since >= L3_REPLY) round_signalling();
}

/* Of many logs sent late, those left out: logs whose readers count what passed in the window (transport blocks,
 * grants, bytes, frames, packets, slots), per record or as the growth of a cumulative counter (a late one sets the
 * counter's base back, and the next log's growth counts the late span again). Signalling, random access, states,
 * identities, configurations, call records and levels (means) go on. */
static int late_counted(const uint8_t *packet, uint32_t n) {
    const uint8_t *p = packet;
    if (n >= 8 && p[0] == 0x98) { p += 8; n -= 8; }
    if (n < 16 || p[0] != 0x10) return 0;
    uint16_t c = le16(p + 6);
    if (dsds_twin(c)) c = (uint16_t)(c - DSDS_SHIFT);
    if (c >= 0x524D && c <= 0x5253) return 1;      /* EGPRS DL blocks */
    switch (c) {
    /* LTE: MAC blocks and uplink statistics, DCI, PDSCH, PUSCH, transmit report, demapper; RLC and PDCP counters */
    case 0xB067: case 0xB063: case 0xB064: case 0xB16B: case 0xB16C: case 0xB173: case 0xB139: case 0xB16D: case 0xB126:
    case 0xB087: case 0xB097: case 0xB0A4: case 0xB0B4:
    /* NR: MAC statistics, DCI, PDSCH, PUSCH; RLC and PDCP counters */
    case 0xB881: case 0xB888: case 0xB885: case 0xB887: case 0xB883:
    case 0xB842: case 0xB84D: case 0xB860: case 0xB868:
    /* WCDMA: transport channel blocks, power control slots, HSDPA decodes and acknowledgements, EUL */
    case 0x4116: case 0x4023: case 0x4222: case 0x421C: case 0x4342: case 0x4344: case 0x4345:
    /* GPRS coding schemes, GSM speech frames */
    case 0x5234: case 0x5079:
    /* CDMA frames, TD-SCDMA blocks, NB-IoT DCI, PDSCH and transmit reports */
    case 0x100E: case 0x119B: case 0x119D: case 0xD016: case 0xB244: case 0xB245: case 0xB246:
    /* IMS: RTP and its losses, RoHC, vocoder frames */
    case 0x1568: case 0x1569: case 0x1361: case 0x1362: case 0x1914: case 0x1915: case 0x7143: case 0x7144:
        return 1;
    }
    return 0;
}

enum { LET_SAME, LET_END, LET_LATE, LET_STEP };
/* The held run goes on as [how] says ([to]: the time of the log that returned, for LET_END). */
static void let_go(int how, long long to) {
    long long shift = 0;
    int dense = held.logs >= HELD_DENSE;
    if (how == LET_END) {
        shift = to - 1 - (held.hi + clock_off);
    } else if (how == LET_STEP) {
        step_from = clock_off;
        step_at = held.t0;
        stepped = 1;
        clock_off = held.t0 + 1 - held.first;
    }
    held.kind = RUN_NONE;
    for (size_t at = 0; at < held.waits.have; ) {
        uint32_t n, base;
        long long ms;
        const uint8_t *p = waiting_next(&held.waits, &at, &n, &base, &ms);
        if (how == LET_LATE && dense && ms > 0 && late_counted(p, n)) continue;
        feed(p, n, how == LET_LATE || ms <= 0 || base == HELD_LATE ? 0 : ms + clock_off + shift);
    }
    waiting_clear(&held.waits);
    held.logs = 0;
    other.logs = 0;
}

/* Whether the run's own time ran on as the recorder's did (a step), not in a burst of it (logs sent late): the
 * recorder's time while it was held is at least half the run's span. Logs reach the recorder in bursts of a second or
 * two; a few late ones of a slow task come within one. */
static int ran_along(void) {
    long long span = held.hi - held.lo;
    return held.rec0 && span >= CLOCK_BEHIND && recorder_ms - held.rec0 >= span / 2;
}

/* Without a recorder a sparse flush can span tens of seconds. Require a minute before extending the window. */
static void let_go_unreturned(void) {
    if (held.kind == RUN_BEHIND) {
        int lasted = held.logs >= HELD_DENSE || (held.rec0 ? ran_along() : held.hi - held.lo >= CLOCK_FIRST);
        let_go(lasted ? LET_STEP : LET_LATE, 0);
    }
    else if (held.kind == RUN_AHEAD) let_go(held.first + clock_off - held.t0 < CLOCK_FOLLOW ? LET_SAME : LET_STEP, 0);
}

static void timed(const uint8_t *packet, uint32_t n, long long ms);
static void placed(const uint8_t *packet, uint32_t n, long long ms);
static void untimed(const uint8_t *packet, uint32_t n);

/* A log off the held run and off the clock: held as sent late, and counted among [other]. 0: no room for it. */
static int put_other(const uint8_t *packet, uint32_t n, long long ms) {
    size_t at = held.waits.have;
    if (waiting_put(&held.waits, packet, n, ms, HELD_LATE)) return 0;
    if (other.logs == 0 || ms <= other.hi - CLOCK_BEHIND || ms >= other.hi + CLOCK_FOLLOW) {
        other.at = at;
        other.hi = ms;
        other.rec = recorder_ms;
        other.logs = 0;
    }
    if (ms > other.hi) other.hi = ms;
    other.logs++;
    return 1;
}

/* [other] is a base: the run ends where it begins (a few logs CLOCK_FOLLOW or more ahead were bad stamps, no step), and
 * its logs go through the rules again. */
static void other_base(void) {
    struct waiting tail = { .have = held.waits.have - other.at };
    tail.bytes = malloc(tail.have);
    if (!tail.bytes) {
        let_go_unreturned();
        return;
    }
    memcpy(tail.bytes, held.waits.bytes + other.at, tail.have);
    held.waits.have = other.at;
    long long heard = recorder_ms;
    recorder_ms = other.rec;
    int far_ahead = held.kind == RUN_AHEAD && held.first + clock_off - held.t0 >= CLOCK_FOLLOW;
    if (far_ahead && held.logs < STRAY_LOGS) let_go(LET_LATE, 0);
    else let_go_unreturned();
    for (size_t at = 0; at < tail.have; ) {
        uint32_t n, base;
        long long ms;
        const uint8_t *p = waiting_next(&tail, &at, &n, &base, &ms);
        if (ms > 0) placed(p, n, ms);
        else untimed(p, n);
    }
    recorder_ms = heard;
    free(tail.bytes);
}

/* How far base [a] is from base [b]'s first log (ms; 0 when that log is within [a]'s span). */
static long long apart(int a, int b) {
    long long t = win.base[b].first;
    return t > win.base[a].hi ? t - win.base[a].hi : t < win.base[a].lo ? win.base[a].lo - t : 0;
}

/* Distance in ms to the nearest boundary of --span, zero inside the interval. */
static long long outside_span(int b) {
    if (span_hi > 0 && win.base[b].lo > span_hi) return win.base[b].lo - span_hi;
    if (span_lo > 0 && win.base[b].hi < span_lo) return span_lo - win.base[b].hi;
    return 0;
}

/* Whether base [b]'s time agrees with the evidence of the log's time: the recorder's time when its first log came
 * (within CLOCK_FOLLOW), else the log's span (with CLOCK_FOLLOW to spare: a track may begin or end a few minutes off
 * the log). 1: for it, -1: against it, 0: no evidence. */
static int agrees(int b) {
    long long r = win.base[b].rec;
    if (r) return win.base[b].first > r - CLOCK_FOLLOW && win.base[b].first < r + CLOCK_FOLLOW ? 1 : -1;
    if (!span_lo && !span_hi) return 0;
    return outside_span(b) < CLOCK_FOLLOW ? 1 : -1;
}

/* Whether base [b] has the logs of a clock (HELD_DENSE over a second or more), not a few stray ones. */
static int solid(int b) {
    return win.base[b].logs >= HELD_DENSE && win.base[b].hi - win.base[b].lo >= 1000;
}

/* The window's first logs, decided for base [d] (-1: none held); [sure]: the recorder's time agrees with it.
 * Earlier bases are laid end to end in arrival order, ending 1 ms before [d]'s first log.
 * From that log on all packets go through timed and untimed. */
static void first_decide_on(int d, int sure) {
    if (d > 0 && !sure && apart(0, d) >= CLOCK_FOLLOW) {
        int first = agrees(0), other = agrees(d);
        int keep_first = first > other || (first == other && solid(0));
        if (first < 0 && other < 0 && !win.base[0].rec && !win.base[d].rec) {
            long long a = outside_span(0), b = outside_span(d);
            if (a != b) keep_first = a < b;
        }
        if (keep_first) d = 0;
    }
    long long lead_lo[FIRST_BASES], lead_hi[FIRST_BASES], shift[FIRST_BASES];
    int seen[FIRST_BASES], order[FIRST_BASES], leads = 0;
    for (int i = 0; i < FIRST_BASES; i++) seen[i] = 0, shift[i] = 0;
    size_t from = 0;
    for (size_t at = 0; d >= 0 && at < win.waits.have; ) {
        uint32_t n, base;
        long long ms;
        size_t here = at;
        waiting_next(&win.waits, &at, &n, &base, &ms);
        if (ms <= 0) continue;
        if ((int)base == d) { from = here; break; }
        if (!seen[base]) {
            seen[base] = 1;
            order[leads++] = (int)base;
            lead_lo[base] = lead_hi[base] = ms;
        }
        if (ms < lead_lo[base]) lead_lo[base] = ms;
        if (ms > lead_hi[base]) lead_hi[base] = ms;
    }
    long long end = d >= 0 ? win.base[d].first - 1 : 0;
    for (int k = leads - 1; k >= 0; k--) {
        int b = order[k];
        shift[b] = end - lead_hi[b];
        end = lead_lo[b] + shift[b] - 1;
    }
    win.open = 0;
    for (size_t at = 0; at < win.waits.have; ) {
        uint32_t n, base;
        long long ms;
        int lead = at < from;
        const uint8_t *p = waiting_next(&win.waits, &at, &n, &base, &ms);
        if (lead) feed(p, n, ms > 0 ? ms + shift[base] : 0);
        else if (ms > 0) timed(p, n, ms);
        else untimed(p, n);
    }
    waiting_clear(&win.waits);
    win.bases = 0;
}

/* The window's first logs when no base has lasted (at HELD_BYTES, a base past FIRST_BASES or the window's end):
 * decided for the base with the most logs if it has HELD_LOGS of them, else for the first; sparse logs, which never
 * last, so keep their own times through the rules after the window (a gap ahead under CLOCK_FOLLOW is a pause). A base
 * the evidence is against gives way to the one with the most logs that it is for. */
static void first_decide(void) {
    if (win.bases == 0) {
        first_decide_on(-1, 0);
        return;
    }
    int most = 0, most_for = -1;
    for (int i = 0; i < win.bases; i++) {
        if (win.base[i].logs > win.base[most].logs) most = i;
        if (agrees(i) > 0 && (most_for < 0 || win.base[i].logs > win.base[most_for].logs)) most_for = i;
    }
    int d = win.base[most].logs >= HELD_LOGS ? most : 0;
    if (agrees(d) < 0 && most_for >= 0) d = most_for;
    first_decide_on(d, 0);
}

/* Whether [ms] goes on base [i]: along its latest log ([along]), or anywhere on it. */
static int on_base(int i, long long ms, int along) {
    if (along) return ms > win.base[i].hi - CLOCK_BEHIND && ms < win.base[i].hi + CLOCK_AHEAD;
    return ms > win.base[i].lo - CLOCK_BEHIND && ms < win.base[i].hi + CLOCK_FIRST;
}

/* A log among the window's first: held on its base, the last one's first, a base it goes along before one it is on.
 * The base the recorder's time agrees with is decided at once; without it, the first base to last. */
static void first_timed(const uint8_t *packet, uint32_t n, long long ms) {
    int b = -1;
    for (int along = 1; along >= 0 && b < 0; along--) {
        if (win.bases && on_base(win.last, ms, along)) b = win.last;
        for (int i = win.bases - 1; b < 0 && i >= 0; i--) if (on_base(i, ms, along)) b = i;
    }
    if ((b < 0 && win.bases == FIRST_BASES) || waiting_put(&win.waits, packet, n, ms, (uint32_t)(b < 0 ? win.bases : b))) {
        first_decide();
        timed(packet, n, ms);
        return;
    }
    if (b < 0) {
        b = win.bases++;
        win.base[b].first = win.base[b].lo = win.base[b].hi = ms;
        win.base[b].rec = recorder_ms;
        win.base[b].logs = 0;
    }
    if (ms < win.base[b].lo) win.base[b].lo = ms;
    if (ms > win.base[b].hi) win.base[b].hi = ms;
    win.base[b].logs++;
    win.last = b;
    if (recorder_ms && ms > recorder_ms - CLOCK_FIRST && ms < recorder_ms + CLOCK_FIRST) first_decide_on(b, 1);
    else if (win.base[b].hi - win.base[b].lo >= HELD_MS && win.base[b].logs >= HELD_LOGS) first_decide_on(b, 0);
}

/* A log of the modem's own time [ms] (its stamp, > 0). */
static void timed(const uint8_t *packet, uint32_t n, long long ms) {
    if (win.open) {
        first_timed(packet, n, ms);
        return;
    }
    if (trace_ms && ms + clock_off < trace_ms) back++;
    placed(packet, n, ms);
}

/* As timed, after a window's first logs. */
static void placed(const uint8_t *packet, uint32_t n, long long ms) {
    for (;;) {
        long long e = ms + clock_off;
        if (held.kind == RUN_NONE) {
            if (trace_ms == 0 || (e > trace_ms - CLOCK_BEHIND && e < trace_ms + CLOCK_AHEAD)) {
                feed(packet, n, e);
                return;
            }
            long long before = ms + step_from;
            /* With the offset from before the step, a log from before it that comes late. */
            if (stepped && before < trace_ms - CLOCK_BEHIND && before < step_at + CLOCK_AHEAD && before > step_at - CLOCK_FIRST) {
                feed(packet, n, 0);
                return;
            }
            if (stepped && before >= trace_ms - CLOCK_BEHIND && before < trace_ms + CLOCK_FOLLOW) {
                clock_off = step_from;
                stepped = 0;
                continue;
            }
            held.kind = e > trace_ms ? RUN_AHEAD : RUN_BEHIND;
            held.t0 = trace_ms;
            held.rec0 = recorder_ms;
            held.first = held.lo = held.hi = ms;
        } else {
            long long lo = held.lo + clock_off, hi = held.hi + clock_off, span = held.hi - held.lo;
            /* The clock's own logs are ahead of where it stood by the run's span and a pause, no further. */
            int in_reach = e - held.t0 < span + CLOCK_FOLLOW;
            /* After a run of a few logs a log CLOCK_FIRST or more ahead is no return yet: it is judged as one ahead. */
            int paused = held.logs < STRAY_LOGS && e - held.t0 >= span + CLOCK_FIRST;
            int nearer = 0, off = 0;
            if (held.kind == RUN_BEHIND && e >= held.t0 - CLOCK_BEHIND) {
                if (in_reach) {
                    if (e >= hi + CLOCK_AHEAD) let_go(span <= e - held.t0 + CLOCK_FIT && !paused ? LET_END : LET_LATE, e);
                    else let_go(ran_along() ? LET_STEP : LET_LATE, e);
                    continue;
                }
                off = 1;
            } else if (held.kind == RUN_BEHIND) {
                /* A log nearer the clock than the run's latest one was sent late; so were the run's few logs when logs
                 * come further behind them than they are from the clock, and those begin the run. */
                int further = ms <= held.lo - CLOCK_BEHIND && lo - e > held.t0 - hi && held.logs < HELD_DENSE;
                nearer = ms >= held.hi + CLOCK_AHEAD && e - hi > held.t0 - e;
                if (further && held.logs < STRAY_LOGS) {
                    waiting_tag(&held.waits, HELD_LATE);
                    held.first = held.lo = held.hi = ms;
                    held.logs = 0;
                } else {
                    off = nearer || further || ms >= held.hi + CLOCK_FOLLOW || ms <= held.lo - CLOCK_FIRST;
                }
            } else if (!(e > hi - CLOCK_BEHIND && e < hi + CLOCK_AHEAD)) {
                if (e <= lo - CLOCK_BEHIND && e >= held.t0 - CLOCK_BEHIND && span <= e - held.t0 + CLOCK_FIT && in_reach) {
                    let_go(paused ? LET_LATE : LET_END, e);
                    continue;
                }
                if (e > hi && e < hi + CLOCK_FOLLOW) {
                    let_go_unreturned();
                    continue;
                }
                off = 1;
            }
            if (off) {
                if (!put_other(packet, n, ms)) {
                    let_go_unreturned();
                    continue;
                }
                /* Late logs, however many, do not end a run that is a base itself. */
                if (other.logs >= STRAY_LOGS && !(nearer && held.logs >= STRAY_LOGS)) other_base();
                return;
            }
        }
        if (waiting_put(&held.waits, packet, n, ms, HELD_RUN)) {
            let_go_unreturned();
            continue;
        }
        if (ms < held.lo) held.lo = ms;
        if (ms > held.hi) held.hi = ms;
        held.logs++;
        other.logs = 0;
        if (held.hi - held.lo >= HELD_MS && held.logs >= HELD_LOGS) let_go_unreturned();
        return;
    }
}

/* A packet without a time of its own (an event, an answer, a log of a clock not set): in its place among held ones. */
static void untimed(const uint8_t *packet, uint32_t n) {
    if (win.open) {
        if (!waiting_put(&win.waits, packet, n, 0, 0)) return;
        first_decide();
    }
    if (held.kind != RUN_NONE) {
        if (!waiting_put(&held.waits, packet, n, 0, 0)) return;
        let_go_unreturned();
    }
    feed(packet, n, 0);
}

/* What a window holds still goes on: its first logs, then a run. */
static void let_go_all(void) {
    if (win.open) first_decide();
    let_go_unreturned();
}

static int read_full_stdin(uint8_t *p, size_t n) {
    size_t at = 0;
    while (at < n) {
        size_t r = fread(p + at, 1, n - at, stdin);
        if (r == 0) return -1;
        at += r;
    }
    return 0;
}

int main(int argc, char **argv) {
    /* Optional shift (ms) applied to nonzero unset (< 2010-01-01) DIAG timestamps when the whole log has an unset
     * 1980 GPS-epoch uptime clock (passed by efira.raw.Open on its second pass). */
    long long shift_ms = 0;
    for (int i = 1; i + 1 < argc; i++) {
        if (!strcmp(argv[i], "--shift")) shift_ms = strtoll(argv[++i], NULL, 10);
        /* --span LO HI: the time the log lies in (ms since 1970; 0: open), for its first logs' base (agrees). */
        else if (!strcmp(argv[i], "--span") && i + 2 < argc) {
            span_lo = strtoll(argv[++i], NULL, 10);
            span_hi = strtoll(argv[++i], NULL, 10);
        }
    }
    /* Read in large pieces: stdio's own buffer is a page or less, a read of the pipe each. */
    setvbuf(stdin, NULL, _IOFBF, 1 << 20);
    uint8_t magic[8], len4[4];
    if (read_full_stdin(magic, 8) || memcmp(magic, "EFIRADG1", 8)) { fprintf(stderr, "not an Efira DIAG trace\n"); return 2; }
    if (read_full_stdin(len4, 4)) return 2;
    uint32_t meta = le32(len4);
    for (uint32_t i = 0; i < meta; i++) if (getchar() == EOF) return 2;
    modem_up.on = 1;
    /* A pair of sockets with room for the longest packet: md_packet writes before anything reads. */
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, handed)) return 3;
    int room = 4 << 20;
    setsockopt(handed[1], SOL_SOCKET, SO_SNDBUF, &room, sizeof room);
    setsockopt(handed[0], SOL_SOCKET, SO_RCVBUF, &room, sizeof room);
    fcntl(handed[0], F_SETFL, O_NONBLOCK);
    static uint8_t packet[1 << 20];
    long packets = 0, logs = 0, qmi = 0, unset = 0, windows = 0, sip = 0;
    while (read_full_stdin(len4, 4) == 0) {
        uint32_t n = le32(len4);
        if (n == 0 || n > sizeof packet || read_full_stdin(packet, n)) break;
        /* A QMI packet out of the iPhone's system log, not the modem's trace: [0xEF][u8 SIM][u64 ms since 1970][the QMUX
         * packet]. Handed on as it is, for the app's code (IphoneQmi.kt); the helper never sees it. */
        if (n >= 10 && packet[0] == 0xEF) {
            long long at = 0;
            for (int b = 7; b >= 0; b--) at = at << 8 | packet[2 + b];
            printf("Q %d %lld ", packet[1], at);
            for (uint32_t i = 10; i < n; i++) printf("%02x", packet[i]);
            putchar('\n');
            qmi++;
            continue;
        }
        /* A SIP message of iOS's own IMS out of the system log's SIP dump: [0xEC][u8 SIM][u64 ms since 1970][u8 from the
         * phone][the message as text]. Handed on as it is (IphoneTrace.kt makes it the modem's IMS SIP log, 0x156E). */
        if (n >= 11 && packet[0] == 0xEC) {
            long long at = 0;
            for (int b = 7; b >= 0; b--) at = at << 8 | packet[2 + b];
            printf("T %d %lld %d ", packet[1], at, packet[10]);
            for (uint32_t i = 11; i < n; i++) printf("%02x", packet[i]);
            putchar('\n');
            sip++;
            continue;
        }
        /* The recorder's time of the packets that follow: [0xEE][u64 ms since 1970]. A reader that has one per log (a
         * .log's records) gives it; the window's first logs take the base it agrees with. */
        if (n == 9 && packet[0] == 0xEE) {
            long long at = 0;
            for (int b = 7; b >= 0; b--) at = at << 8 | packet[1 + b];
            recorder_ms = at;
            continue;
        }
        /* The end of a window: one sysdiagnose's trace before the next one's (the page glues several archives into one
         * log), or a gap a reader knows of. What is held goes on, the last second is told, and the clock starts again
         * with the next window's first logs. */
        if (n == 1 && packet[0] == 0xED) {
            let_go_all();
            recorder_ms = 0;
            if (trace_ms) {
                round_signalling();
                round_stats();
                clock_ends();
            }
            clock_off = 0;
            stepped = 0;
            win.open = 1;
            windows++;
            continue;
        }
        packets++;
        const uint8_t *p = packet;
        uint32_t left = n;
        if (left >= 8 && p[0] == 0x98) { p += 8; left -= 8; }
        if (left >= 16 && p[0] == 0x10) {
            uint64_t ts = 0;
            for (int b = 0; b < 8; b++) ts |= (uint64_t)p[8 + b] << 8 * b;
            long long ms = diag_ms(ts);
            if (shift_ms != 0 && ts != 0 && ms < UNSET_BEFORE_MS) ms += shift_ms;
            logs++;
            /* A modem whose clock is not set yet stamps its logs from the GPS epoch (1980): an iPhone's trace can
             * start with such logs. Such a time is no time. */
            if (ms < UNSET_BEFORE_MS) {
                unset++;
                untimed(packet, n);
            } else {
                timed(packet, n, ms);
            }
        } else {
            untimed(packet, n);
        }
    }
    let_go_all();
    /* The last window's last second, unless a [0xED] has told it already (the clock is then not set). */
    if (trace_ms) {
        round_signalling();
        round_stats();
    }
    printf("E %ld %ld %ld %ld %ld %ld %ld\n", packets, logs, back, qmi, unset, windows, sip);
    return 0;
}
