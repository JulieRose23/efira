/*
 * qdss_clock_test.c: the raw-log reader efira-qdss (read/efira-qdss.c) on built DIAG streams whose logs leave the
 * modem's clock: logs sent late, a block of another base that returns, a burst ahead, a dense late flush, lasting steps
 * ahead and behind (with logs of the old base sent late before, during and after them), a window that starts on
 * another base (with and without the recorder's time, [0xEE], or the log's span, --span), stray first logs, a lasting
 * step or a returning block soon after a window's start, sparse signalling, two lead bases, [0xED] after a step, a few
 * bad stamps far ahead (after a late log, in a row, within a step). Checks
 * what reaches the readings (S), the signalling (L) and the LTE serving cell lines (C): nothing of an event lost, no
 * second outside the log's own time, no second's transport blocks piled. Runs the reader as a program on stdin. On the
 * computer, in android/modemd:
 *   cc -O2 -w -I . -I test/host -o /tmp/efira-qdss \
 *     "$(test -f read/efira-qdss.c && echo read/efira-qdss.c || awk '$1=="efira-qdss.c" {print $2}' read.paths)" -lm -lpthread && \
 *   cc -Wall -Wextra -Werror -fsanitize=address,undefined -o /tmp/qdss_clock_test test/qdss_clock_test.c && \
 *   /tmp/qdss_clock_test /tmp/efira-qdss
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define GPS_EPOCH_MS 315964800000LL
#define T0 1760000000000LL               /* the scenarios' true start: an arbitrary 2025 time */
#define HOUR 3600000LL
#define DAY (24 * HOUR)

static const char *reader;
static int failures;

static void check(int ok, const char *what) {
    printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    if (!ok) failures++;
}

/* A stream: "EFIRADG1", an empty meta, then [u32 length][packet]… */
static uint8_t *bytes;
static size_t have, room;

static void put(const void *p, size_t n) {
    if (have + n > room) {
        room = room ? room * 2 : 1 << 20;
        while (room < have + n) room *= 2;
        bytes = realloc(bytes, room);
        if (!bytes) exit(3);
    }
    memcpy(bytes + have, p, n);
    have += n;
}

static void put32(uint32_t v) {
    uint8_t b[4] = { (uint8_t)v, (uint8_t)(v >> 8), (uint8_t)(v >> 16), (uint8_t)(v >> 24) };
    put(b, 4);
}

static void begin(void) {
    have = 0;
    put("EFIRADG1", 8);
    put32(0);
}

/* A log packet [10 00 len len][u16 len][u16 code][u64 DIAG time][payload] stamped [ms] (ms since 1970). */
static void log_at(uint16_t code, const uint8_t *payload, int n, long long ms) {
    uint8_t p[16 + 64];
    int len = 12 + n;
    uint64_t ts = (uint64_t)((ms - GPS_EPOCH_MS) * 4 / 5) << 16;
    p[0] = 0x10;
    p[1] = 0;
    p[2] = (uint8_t)len;
    p[3] = (uint8_t)(len >> 8);
    p[4] = (uint8_t)len;
    p[5] = (uint8_t)(len >> 8);
    p[6] = (uint8_t)code;
    p[7] = (uint8_t)(code >> 8);
    for (int b = 0; b < 8; b++) p[8 + b] = (uint8_t)(ts >> 8 * b);
    memcpy(p + 16, payload, (size_t)n);
    put32((uint32_t)(4 + len));
    put(p, (size_t)(4 + len));
}

static void window_end(void) {
    uint8_t ed = 0xED;
    put32(1);
    put(&ed, 1);
}

/* [0xEE][u64 ms]: the recorder's time of the packets that follow. */
static void recorder(long long ms) {
    uint8_t p[9] = { 0xEE };
    for (int b = 0; b < 8; b++) p[1 + b] = (uint8_t)((unsigned long long)ms >> 8 * b);
    put32(9);
    put(p, 9);
}

/* LTE PDSCH Stat Indication (B173 v5), one transport block addressed to the phone. */
static const uint8_t B173[] = { 0x05, 0x01, 0x00, 0x00, 0x85, 0x16, 0x0c, 0x02, 0x01, 0x00, 0x80, 0x00,
                                0x58, 0x01, 0x1f, 0x0c, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00 };
/* LTE Random Access Response (B168 v1): timing advance 2, included. */
static const uint8_t B168[] = { 0x01, 0, 0, 0, 0, 0, 0x02, 0x00, 0x01, 0, 0 };
/* An RRC message (B0C0), made up: the reader keeps it whatever it says. */
static const uint8_t B0C0[] = { 0x1A, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08 };
/* LTE serving cell info (B0C2), made up: the reader hands it on as a C line. */
static const uint8_t B0C2[] = { 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00 };
/* LTE NAS EMM state (B0EE v1): registered (2), substate 1. */
static const uint8_t B0EE[] = { 0x01, 0x02, 0x01, 0x00 };

/* [seconds] of B173 every 10 ms, stamped from [stamp] (ms since 1970). */
static void blocks(long long stamp, double seconds) {
    for (long i = 0; i < (long)(seconds * 100); i++) log_at(0xB173, B173, sizeof B173, stamp + i * 10);
}

/* As blocks, the recorder's time [heard] (ms since 1970) given before each second of them. */
static void blocks_heard(long long stamp, double seconds, long long heard) {
    for (long i = 0; i < (long)(seconds * 100); i++) {
        if (i % 100 == 0) recorder(heard + i * 10);
        log_at(0xB173, B173, sizeof B173, stamp + i * 10);
    }
}

/* What the reader made of the stream. */
#define MOST 4096
static struct {
    int seconds, messages, cells;
    long long at[MOST];               /* SIM 1's readings: their times, transport blocks, EMM state */
    long tb[MOST];
    int emm[MOST];
    long long t[MOST];                /* the signalling: times and codes */
    int code[MOST];
    long long cell_at[64];
} got;

static long long number_after(const char *s, const char *key) {
    const char *k = strstr(s, key);
    return k ? strtoll(k + strlen(key), NULL, 10) : -1;
}

static void run_with(const char *args) {
    char path[] = "/tmp/qdss_clock_test.XXXXXX";
    int fd = mkstemp(path);
    if (fd < 0 || write(fd, bytes, have) != (ssize_t)have) exit(3);
    close(fd);
    char cmd[1024];
    snprintf(cmd, sizeof cmd, "'%s' %s < '%s'", reader, args, path);
    FILE *out = popen(cmd, "r");
    if (!out) exit(3);
    memset(&got, 0, sizeof got);
    char *line = NULL;
    size_t cap = 0;
    while (getline(&line, &cap, out) > 0) {
        if (line[0] == 'S' && line[1] == ' ' && line[2] == '1' && line[3] == ' ' && got.seconds < MOST) {
            int i = got.seconds++;
            got.at[i] = strtoll(line + 4, NULL, 10);
            for (const char *s = strstr(line, "\"tb\":"); s; s = strstr(s + 5, "\"tb\":")) got.tb[i] += strtol(s + 5, NULL, 10);
            got.emm[i] = (int)number_after(line, "\"emm\":");
        } else if (line[0] == 'L' && line[1] == ' ') {
            for (const char *s = strstr(line, "{\"n\":"); s && got.messages < MOST; s = strstr(s + 5, "{\"n\":")) {
                got.t[got.messages] = number_after(s, "\"t\":");
                got.code[got.messages++] = (int)number_after(s, "\"code\":");
            }
        } else if (line[0] == 'C' && line[1] == ' ' && got.cells < 64) {
            got.cell_at[got.cells++] = strtoll(line + 4, NULL, 10);
        }
    }
    free(line);
    pclose(out);
    unlink(path);
}

static void run(void) { run_with(""); }

/* Messages of [code] with a time in [from, to). */
static int messages(int code, long long from, long long to) {
    int n = 0;
    for (int i = 0; i < got.messages; i++) n += got.code[i] == code && got.t[i] >= from && got.t[i] < to;
    return n;
}

static long long first_second(void) { return got.seconds ? got.at[0] : 0; }
static long long last_second(void) { return got.seconds ? got.at[got.seconds - 1] : 0; }

static long all_blocks(void) {
    long sum = 0;
    for (int i = 0; i < got.seconds; i++) sum += got.tb[i];
    return sum;
}

static long most_blocks(void) {
    long most = 0;
    for (int i = 0; i < got.seconds; i++) if (got.tb[i] > most) most = got.tb[i];
    return most;
}

/* Readings one second apart, never back. */
static int seconds_even(void) {
    for (int i = 1; i < got.seconds; i++) if (got.at[i] - got.at[i - 1] != 1000 && i != got.seconds - 1) return 0;
    for (int i = 1; i < got.seconds; i++) if (got.at[i] <= got.at[i - 1]) return 0;
    return 1;
}

/* Blocks of the readings in [from, to): each second between [least] and [most]. */
static int blocks_each(long long from, long long to, long least, long most) {
    int n = 0;
    for (int i = 0; i < got.seconds; i++) {
        if (got.at[i] < from || got.at[i] >= to) continue;
        if (got.tb[i] < least || got.tb[i] > most) return 0;
        n++;
    }
    return n > 0;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s <efira-qdss>\n", argv[0]);
        return 2;
    }
    reader = argv[1];

    /* Seven signalling logs stamped 30 to 9 s behind, handed over together at 25 s: kept, in the current second. */
    begin();
    blocks(T0, 25);
    for (int k = 0; k < 7; k++) log_at(0xB0C0, B0C0, sizeof B0C0, T0 - 5000 + k * 3500);
    blocks(T0 + 25000, 15);
    run();
    check(messages(0xB0C0, T0 + 24000, T0 + 26000) == 7, "late events: all 7 messages, in the second they came");
    check(seconds_even() && first_second() == T0 + 1000 && last_second() <= T0 + 41000, "late events: readings 1 s apart over the log");

    /* A sparse flush spans 25 s but arrives at the very end. No recorder or later log to show it was late. */
    begin();
    blocks(T0, 60);
    for (int k = 0; k < 30; k++) log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 30000 + k * 860);
    run();
    check(got.seconds == 60 && last_second() == T0 + 59990 && messages(0xB0C0, T0 + 59990, T0 + 60000) == 30,
          "late signalling at the end: all 30 messages in the last second");

    /* 20 s; 12 s silent; 7 s stamped from a base 4 h behind, in real time, with signalling and a random access; then
     * the clock again: the block before the return, its messages kept, no second piled. */
    begin();
    blocks(T0, 20);
    for (int s = 0; s < 7; s++) {
        long long base = T0 + 32000 - 4 * HOUR + s * 1000;
        blocks(base, 1);
        log_at(0xB0C0, B0C0, sizeof B0C0, base + 500);
    }
    log_at(0xB168, B168, sizeof B168, T0 + 38900 - 4 * HOUR);
    blocks(T0 + 39000, 21);
    run();
    check(messages(0xB0C0, T0 + 31000, T0 + 39000) == 7 && messages(0xB168, T0 + 38000, T0 + 39000) == 1,
          "block behind: its signalling and random access in the 7 s before the return");
    check(most_blocks() <= 101 && blocks_each(T0 + 33000, T0 + 39000, 99, 101), "block behind: no second piled, none dropped");
    check(seconds_even() && last_second() <= T0 + 61000, "block behind: readings 1 s apart");

    /* 20 s; 13 s silent; 0.3 s stamped 28 s ahead; then the clock goes on for 17 s: those seconds kept at their times. */
    begin();
    blocks(T0, 20);
    blocks(T0 + 33000 + 28000, 0.3);
    blocks(T0 + 33300, 16.7);
    run();
    check(last_second() <= T0 + 51000, "burst ahead: no reading 28 s ahead");
    check(most_blocks() <= 101 && blocks_each(T0 + 35000, T0 + 50000, 99, 101), "burst ahead: the seconds after it kept, none piled");

    /* 30 s; then 700 logs stamped 10 to 3 s behind in one go — blocks with a message, a random access, a serving cell
     * info and an EMM state among them —; then the clock: those kept in the current second, the blocks left out. */
    begin();
    blocks(T0, 30);
    blocks(T0 + 20000, 3.5);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 23500);
    log_at(0xB168, B168, sizeof B168, T0 + 23600);
    log_at(0xB0C2, B0C2, sizeof B0C2, T0 + 23700);
    log_at(0xB0EE, B0EE, sizeof B0EE, T0 + 23800);
    blocks(T0 + 23500, 3.5);
    blocks(T0 + 30000, 15);
    run();
    check(messages(0xB0C0, T0 + 29000, T0 + 30001) == 1 && messages(0xB168, T0 + 29000, T0 + 30001) == 1,
          "dense late: message and random access in the current second");
    int cell = 0;
    long long emm_from = 0;
    for (int i = 0; i < got.cells; i++) cell += got.cell_at[i] >= T0 + 29000 && got.cell_at[i] <= T0 + 30000;
    for (int i = 0; i < got.seconds && !emm_from; i++) if (got.emm[i] == 2) emm_from = got.at[i];
    check(cell == 1 && emm_from == T0 + 30000, "dense late: serving cell info and EMM state kept");
    check(most_blocks() <= 101, "dense late: no second piled");

    /* 25 s; 13 s silent; then the modem's clock 3 days ahead for good: it goes on from the clock. */
    begin();
    blocks(T0, 25);
    blocks(T0 + 38000 + 3 * DAY, 30);
    run();
    check(seconds_even() && last_second() <= T0 + 57000 && last_second() >= T0 + 53000, "step +3 d: readings go on from the clock");

    /* 25 s; then the clock 150 s behind for 30 s: readings never go back, nothing dropped. */
    begin();
    blocks(T0, 25);
    blocks(T0 + 25000 - 150000, 30);
    run();
    check(seconds_even() && last_second() >= T0 + 54000 && last_second() <= T0 + 57000, "step -150 s: readings never back, none dropped");

    /* The window starts with 2 s on a base 157 s behind, a message among them; then the clock. */
    begin();
    blocks(T0 - 157000, 1);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 - 156000);
    blocks(T0 - 156000, 1);
    blocks(T0 + 2000, 40);
    run();
    check(first_second() >= T0 - 3000 && seconds_even(), "start behind: no reading before the log");
    check(messages(0xB0C0, T0 - 3000, T0 + 2000) == 1, "start behind: its message just before the clock");

    /* The window starts with 7 s on a base 4 h behind, then the clock lasts; the recorder's time says which is the
     * clock. */
    begin();
    blocks_heard(T0 - 4 * HOUR, 7, T0);
    blocks_heard(T0 + 7000, 48, T0 + 7000);
    run();
    check(first_second() >= T0 - 1000 && last_second() <= T0 + 56000 && seconds_even(), "start 4 h behind, recorder: readings in the log's time");

    /* 15 s on the clock, then the modem's clock 3 days ahead for good; no recorder: the start is not moved to the new
     * base, the step goes on from it. */
    begin();
    blocks(T0, 15);
    blocks(T0 + 15000 + 3 * DAY, 40);
    run();
    check(first_second() == T0 + 1000 && last_second() <= T0 + 56000 && seconds_even(), "right 15 s, then +3 d for good: readings in the log's time");

    /* 20 s on the clock, 25 s on a base 15 min ahead, then the clock again: the block before the return. */
    begin();
    blocks(T0, 20);
    blocks(T0 + 20000 + 15 * 60000, 25);
    blocks(T0 + 45000, 25);
    run();
    check(first_second() == T0 + 1000 && last_second() <= T0 + 71000 && seconds_even() && most_blocks() <= 101,
          "right 20 s, then a 25-s block at +15 min that returns: readings in the log's time");

    /* 10 s, the recorder paused 2 min, then 70 s, its time given: the start stays at its time, the pause stays one. */
    begin();
    blocks_heard(T0, 10, T0);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 9995);
    blocks_heard(T0 + 130000, 70, T0 + 130000);
    run();
    check(first_second() == T0 + 1000 && messages(0xB0C0, T0 + 9000, T0 + 10000) == 1 && last_second() <= T0 + 201000,
          "recorder pause 2 min at the start: the first 10 s at their time");

    /* Signalling only, idle: 1, 1, 1, 1 and 30 messages, 120 s apart: each at its own time. */
    begin();
    for (int k = 0; k < 5; k++) for (int j = 0; j < (k == 4 ? 30 : 1); j++) log_at(0xB0C0, B0C0, sizeof B0C0, T0 + k * 120000 + j * 100);
    run();
    int own = 0;
    for (int k = 0; k < 4; k++) own += messages(0xB0C0, T0 + k * 120000, T0 + k * 120000 + 1) == 1;
    check(own == 4 && messages(0xB0C0, T0 + 480000, T0 + 483000) == 30 && first_second() == T0 + 1000,
          "sparse signalling: messages at their own times");

    /* 5 s on a base 4 min behind, 5 s on one 2 min behind, then the clock: the two laid end to end before it. */
    begin();
    blocks(T0 - 240000, 5);
    blocks(T0 - 120000 + 5000, 5);
    blocks(T0 + 10000, 60);
    run();
    check(most_blocks() <= 101 && first_second() >= T0 && last_second() <= T0 + 71000 && seconds_even(),
          "two lead bases: laid end to end, no second piled");

    /* The window starts right; 5 s, then 0.3 s stamped 2 min ahead, then the clock: the block is moved, not the start. */
    begin();
    blocks(T0, 5);
    blocks(T0 + 5000 + 120000, 0.3);
    blocks(T0 + 5300, 45);
    run();
    check(first_second() == T0 + 1000 && last_second() <= T0 + 51000, "start then 2 min ahead: readings in the log's time");

    /* 30 s; 12 s silent; 25 s on a base 4 h behind (a step while held), a message among them; then the earlier base:
     * the readings after it are at their own time again. */
    begin();
    blocks(T0, 30);
    blocks(T0 + 42000 - 4 * HOUR, 12);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 54000 - 4 * HOUR);
    blocks(T0 + 54000 - 4 * HOUR, 13);
    blocks(T0 + 67000, 13);
    run();
    check(last_second() >= T0 + 79000 && last_second() <= T0 + 81000 && seconds_even(), "step back to the earlier base: the rest at its time");
    check(messages(0xB0C0, T0 + 30000, T0 + 68000) == 1, "step back to the earlier base: the block's message kept");

    /* A step 3 days ahead, then [0xED] and a window on its own clock: the step ends with its window. */
    begin();
    blocks(T0, 25);
    blocks(T0 + 38000 + 3 * DAY, 25);
    window_end();
    blocks(T0 + 3 * DAY + 600000, 25);
    run();
    int before = 0, after = 0;
    for (int i = 0; i < got.seconds; i++) {
        before += got.at[i] <= T0 + 55000;
        after += got.at[i] > T0 + 3 * DAY + 600000 && got.at[i] <= T0 + 3 * DAY + 626000;
    }
    check(before + after == got.seconds && after >= 24, "[0xED] after a step: the next window on its own clock");

    /* 25 s; then the modem's clock 1 h behind for good, and 1 s into it a message of the old base 6 s late: the step
     * goes on from the clock, the message in the second it came to. */
    begin();
    blocks(T0, 25);
    blocks(T0 + 25000 - HOUR, 1);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 26000 - 6000);
    blocks(T0 + 26000 - HOUR, 29);
    run();
    check(seconds_even() && last_second() >= T0 + 54000 && last_second() <= T0 + 56000 && most_blocks() <= 101 &&
          messages(0xB0C0, T0 + 25000, T0 + 28000) == 1, "step -1 h, an old log 6 s late in it: readings in the log's time");

    /* The same with the late message just before a step 150 s behind. */
    begin();
    blocks(T0, 25);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 25000 - 5000);
    blocks(T0 + 25000 - 150000, 30);
    run();
    check(seconds_even() && last_second() >= T0 + 54000 && last_second() <= T0 + 56000 && most_blocks() <= 101 &&
          messages(0xB0C0, T0 + 24000, T0 + 27000) == 1, "step -150 s, an old log 5 s late before it: readings in the log's time");

    /* A step 150 s behind taken; 20 s after it two logs of the old base, 26 and 23 s late, 3 s apart: no jump. */
    begin();
    blocks(T0, 25);
    blocks(T0 + 25000 - 150000, 45);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 19000);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 22000);
    blocks(T0 + 70000 - 150000, 20);
    run();
    check(seconds_even() && last_second() >= T0 + 89000 && last_second() <= T0 + 91000 && most_blocks() <= 101 &&
          messages(0xB0C0, T0 + 69000, T0 + 72000) == 2, "step -150 s, old logs 26 s late after it: no jump, kept");

    /* No recorder: one stray log at -2 h or +24 h first, then the clock 60 s: readings in the log's time. */
    for (int k = 0; k < 2; k++) {
        begin();
        log_at(0xB0C0, B0C0, sizeof B0C0, T0 + (k ? 24 * HOUR : -2 * HOUR));
        blocks(T0, 60);
        run();
        check(first_second() >= T0 - 1000 && last_second() <= T0 + 61000 && seconds_even() && messages(0xB0C0, T0 - 1000, T0 + 1000) == 1,
              k ? "a stray first log at +24 h: readings in the log's time" : "a stray first log at -2 h: readings in the log's time");
    }

    /* No recorder: the log starts 3 s into a 10-s block 4 h behind, which returns; the log's span (its track) tells
     * which is the clock. */
    begin();
    blocks(T0 - 4 * HOUR + 3000, 7);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 - 4 * HOUR + 9000);
    blocks(T0 + 10000, 50);
    {
        char span[64];
        snprintf(span, sizeof span, "--span %lld %lld", T0 + 15000, T0 + 58000);
        run_with(span);
    }
    check(first_second() >= T0 && last_second() <= T0 + 61000 && seconds_even() && most_blocks() <= 101 &&
          messages(0xB0C0, T0, T0 + 10000) == 1, "start 3 s into a -4 h block, the track's span: readings in the log's time");

    /* Same stream, but even the clock is outside the track's ten-minute margin. */
    {
        char span[64];
        snprintf(span, sizeof span, "--span %lld %lld", T0 + 900000, T0 + 2400000);
        run_with(span);
    }
    check(first_second() >= T0 && last_second() == T0 + 59990 && all_blocks() == 5700 && most_blocks() <= 101 &&
          messages(0xB0C0, T0, T0 + 10000) == 1, "track starts 15 min late: the nearer clock wins over a -4 h block");

    /* The recorder's time 61 s behind the modem's; the window starts with 7 s on a base 4 h behind: the recorder still
     * tells the clock. */
    begin();
    blocks_heard(T0 - 4 * HOUR, 7, T0 - 61000);
    blocks_heard(T0 + 7000, 48, T0 + 7000 - 61000);
    run();
    check(first_second() >= T0 - 1000 && last_second() <= T0 + 56000 && seconds_even(), "start 4 h behind, recorder 61 s off: readings in the log's time");

    /* The recorder's time given; 25 s, then the modem's clock 10 s behind for good: a step, not logs sent late. */
    begin();
    blocks_heard(T0, 25, T0);
    blocks_heard(T0 + 25000 - 10000, 30, T0 + 25000);
    run();
    check(all_blocks() == 5500 && most_blocks() <= 101 && last_second() >= T0 + 54000 && last_second() <= T0 + 57000,
          "step -10 s, recorder: no block left out, none piled");

    /* The recorder's time given; 25 s, then a message every 2 s on a base 1 h behind to the end: at their own spacing. */
    begin();
    blocks_heard(T0, 25, T0);
    for (int k = 0; k < 150; k++) {
        recorder(T0 + 25000 + k * 2000);
        log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 25000 - HOUR + k * 2000);
    }
    run();
    check(messages(0xB0C0, T0 + 24000, T0 + 330000) == 150 && messages(0xB0C0, T0 + 24000, T0 + 30000) <= 3 && last_second() <= T0 + 330000,
          "sparse step -1 h to the end, recorder: messages at their own spacing");

    /* A log 5 s late, then one with a bad stamp 2 days ahead, then the clock: the bad stamp is no return to the clock. */
    begin();
    blocks(T0, 20);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 15000);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 2 * DAY);
    blocks(T0 + 20000, 20);
    run();
    check(first_second() == T0 + 1000 && last_second() == T0 + 39990 && seconds_even() && all_blocks() == 4000 &&
          most_blocks() <= 101 && messages(0xB0C0, T0 + 19000, T0 + 21000) == 2,
          "a late log, then a bad stamp 2 days ahead: readings in the log's time, both kept");

    /* Two bad stamps in a row, 3 and 2 days ahead: the second is no return from the first. */
    begin();
    blocks(T0, 20);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 3 * DAY);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 2 * DAY);
    blocks(T0 + 20000, 20);
    run();
    check(first_second() == T0 + 1000 && last_second() == T0 + 39990 && seconds_even() && all_blocks() == 4000 &&
          most_blocks() <= 101 && messages(0xB0C0, T0 + 19000, T0 + 21000) == 2,
          "two bad stamps in a row, 3 and 2 days ahead: readings in the log's time, both kept");

    /* A log 5 s late, a bad stamp 5 min ahead, the clock: less than CLOCK_FOLLOW is no return either. */
    begin();
    blocks(T0, 20);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 15000);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 320000);
    blocks(T0 + 20000, 20);
    run();
    check(last_second() == T0 + 39990 && seconds_even() && all_blocks() == 4000 && most_blocks() <= 101,
          "a late log, then a bad stamp 5 min ahead: readings in the log's time");

    /* The clock 1 day behind for good; 2 s into it bad stamps 2 days ahead, half a day and 9 days behind the clock: the
     * step goes on, no block of it piled or left out. */
    begin();
    blocks(T0, 25);
    blocks(T0 + 25000 - DAY, 2);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 2 * DAY);
    blocks(T0 + 27000 - DAY, 1);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 - DAY / 2);
    blocks(T0 + 28000 - DAY, 1);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 - 9 * DAY);
    blocks(T0 + 29000 - DAY, 26);
    run();
    check(seconds_even() && last_second() >= T0 + 54000 && last_second() <= T0 + 56000 && all_blocks() == 5500 &&
          most_blocks() <= 101 && messages(0xB0C0, T0 + 25000, T0 + 31000) == 3,
          "step -1 d with bad stamps in it: goes on from the clock, no block lost");

    /* A log 5 s late just before the clock steps 2 days ahead for good: a step, not a gap of 2 days. */
    begin();
    blocks(T0, 25);
    log_at(0xB0C0, B0C0, sizeof B0C0, T0 + 20000);
    blocks(T0 + 25000 + 2 * DAY, 30);
    run();
    check(seconds_even() && last_second() >= T0 + 54000 && last_second() <= T0 + 56000 && all_blocks() == 5500 &&
          most_blocks() <= 101 && messages(0xB0C0, T0 + 24000, T0 + 26000) == 1,
          "a late log, then a step +2 d for good: readings go on from the clock");

    printf("%s\n", failures ? "FAILED" : "all passed");
    free(bytes);
    return failures ? 1 : 0;
}
