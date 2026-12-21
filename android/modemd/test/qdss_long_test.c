/*
 * qdss_long_test.c: the raw-log reader's clock (read/efira-qdss.c) fits the helper's long where that is 32 bits
 * (armeabi-v7a): above 0, which stands for "never", and below 2^31, whatever the log's date, over hundreds of windows with
 * months between them or going back in time; within a window it runs as the trace's. On the computer, in android/modemd:
 *   cc -O2 -w -I . -I test/host -DREADER="\"$(test -f read/efira-qdss.c && echo read/efira-qdss.c || awk '$1=="efira-qdss.c" {print $2}' read.paths)\"" \
 *     -o /tmp/qdss_long_test test/qdss_long_test.c -lm -lpthread && /tmp/qdss_long_test
 */
#include READER

#define DAY_MS 86400000LL

static int failed;
static void check(int ok, const char *what) {
    fprintf(stderr, "%s %s\n", ok ? "ok  " : "FAIL", what);
    failed |= !ok;
}

/* A log without a reader, at [at]. */
static void log_at(long long at) {
    static const uint8_t packet[20] = { 0x10, 0, 16, 0, 16, 0, 0xFF, 0xB1 };
    feed(packet, sizeof packet, at);
}

static int fits(void) { return now_ms() > 0 && now_ms() < 0x7FFFFFFF; }

/* Runs before the reader's own main, which is never reached. */
__attribute__((constructor)) static void test(void) {
    freopen("/dev/null", "w", stdout);              /* the reader's own lines */
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, handed)) _exit(3);
    const long long start = 1756593122000LL;        /* its low 32 bits are negative as an int32_t */
    log_at(start);
    long first = now_ms();
    check(fits(), "a log's first second");
    log_at(start + 5000);
    check(fits() && now_ms() - first == 5000, "5 s later");

    clock_ends();
    long before = window_end_clock;
    log_at(start + 7000);
    check(now_ms() - before == 2000, "a window 2 s after the last: 2 s");
    int all = 1;
    long last = now_ms();
    for (int i = 1; i <= 256; i++) {
        clock_ends();
        log_at(start + (i % 5 ? i : -i) * 40 * DAY_MS);
        all &= fits() && now_ms() - last > MD_WAIT_MOST_MS;
        last = now_ms();
    }
    check(all, "256 windows weeks apart, some back in time: each past every age, all within 31 bits");
    fprintf(stderr, failed ? "qdss_long_test: FAILED\n" : "qdss_long_test: ok\n");
    _exit(failed);
}
