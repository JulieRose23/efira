/*
 * router_header_test.c: logs and events behind the SIM header a diag-router adds (SM8975, Android 17):
 * [0x98 1 0 0][u32 SIM], then the log's DIAG command [0x10 0 u16 length] or the event report's
 * [0x60 u16 length]. Also the kernel's DCI ([0x98 1 0 0][u32 SIM][i32 -1]) and bare logs. Read as bare, the router's
 * logs all have code 0. The event is that modem's own. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/router_header_test test/router_header_test.c -lm && /tmp/router_header_test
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

static int failures;
static void check(int ok, const char *what) { printf("%s %s\n", ok ? "ok  " : "FAIL", what); if (!ok) failures++; }

static void put16(uint8_t *p, int at, uint32_t v) { p[at] = (uint8_t)v; p[at + 1] = (uint8_t)(v >> 8); }
static void put32(uint8_t *p, int at, uint32_t v) { for (int i = 0; i < 4; i++) p[at + i] = (uint8_t)(v >> 8 * i); }

/* Writes a log of [code] at [p]: [u16 length][u16 code][u64 time], then [size] payload bytes from [version] on. */
static int a_log(uint8_t *p, uint16_t code, int size, uint32_t version) {
    memset(p, 0, (size_t)(LOG_HEADER + size));
    put16(p, 0, (uint32_t)(LOG_HEADER + size));
    put16(p, 2, code);
    put32(p, 4, 0xD00AB913u);
    put32(p, LOG_HEADER, version);
    return LOG_HEADER + size;
}

/* Returns the newest raw payload kept of [code]; [count] gets how many came. */
static const struct raw_log *newest(uint16_t code, uint32_t *count) {
    int k = code_index(code);
    *count = k < 0 ? 0 : raw_count[k];
    return k < 0 || !raw_count[k] ? NULL : &raw_ring[k][(raw_count[k] - 1) % RAW_KEEP];
}

static int hex_byte(const char *s) {
    int v = 0;
    for (int i = 0; i < 2; i++) v = v * 16 + (s[i] <= '9' ? s[i] - '0' : s[i] - 'a' + 10);
    return v;
}

int main(void) {
    uint8_t p[600];
    uint32_t count;
    const struct raw_log *e;

    /* A router log: the 0x98 header, then the log's DIAG command. 0xB97F v3.3, 336 bytes, as the phone sent it. */
    memcpy(p, (const uint8_t[]){ 0x98, 0x01, 0, 0, 1, 0, 0, 0, 0x10, 0x00 }, 10);
    int n = a_log(p + 12, 0xB97F, 324, 0x00030003);
    put16(p, 10, (uint32_t)n);
    log_from(SOC, p, 12 + n);
    e = newest(0xB97F, &count);
    check(count == 1 && e && e->sim == 1 && e->len == 324 && le32(e->data) == 0x00030003,
          "a diag-router's log: read as 0xB97F of SIM 1, its payload from the version on");
    check(dci_logs[SOC][1] == 1 && dci_logs[SOC][0] == 0, "counted as one with the header");

    /* The same on SIM 2. */
    p[4] = 2;
    log_from(SOC, p, 12 + n);
    e = newest(0xB97F, &count);
    check(count == 2 && e && e->sim == 2, "a diag-router's log of SIM 2: SIM 2");

    /* A log command whose length does not match the rest: not this header. */
    put16(p, 10, (uint32_t)(n - 4));
    log_from(SOC, p, 12 + n);
    newest(0xB97F, &count);
    check(count == 2 && dci_logs[SOC][0] == 1, "a log command of another length: no header, nothing read as 0xB97F");

    /* The kernel's DCI: [0x98 header][i32 -1][the log]. */
    memcpy(p, (const uint8_t[]){ 0x98, 0x01, 0, 0, 2, 0, 0, 0, 0xFF, 0xFF, 0xFF, 0xFF }, 12);
    n = a_log(p + 12, 0xB193, 40, 0);
    log_from(SOC, p, 12 + n);
    e = newest(0xB193, &count);
    check(count == 1 && e && e->sim == 2 && e->len == 40, "the kernel's DCI: still read, SIM 2");

    /* A log without a header: SIM 1. */
    n = a_log(p, 0xB193, 40, 0);
    log_from(SOC, p, n);
    e = newest(0xB193, &count);
    check(count == 2 && e && e->sim == 1, "a bare log: SIM 1");

    /* The router's event report, byte for byte from the phone: id 2568, 7-byte payload. */
    static const uint8_t ev[] = { 0x98, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x60, 0x12, 0x00, 0x08, 0x6a, 0xe7, 0x65,
                                  0x7d, 0xd4, 0xcd, 0xb8, 0x13, 0x01, 0x07, 0x02, 0x64, 0x00, 0x00, 0x00, 0xae, 0x00 };
    uint32_t before = l3_seq;
    event_from(SOC, ev, sizeof ev);
    const struct l3 *got = &l3_ring[(l3_seq - 1) % L3_RING];
    check(l3_seq == before + 1 && got->code == DIAG_EVENT_CODE && got->sim == 1 && got->len == 2 + 7 &&
          le16(got->data) == 2568 && got->data[2] == 0x02 && got->data[3] == 0x64 && got->data[8] == 0x00,
          "a diag-router's event: id 2568 of SIM 1, its 7 bytes");
    check(n_events == 1 && n_events_unread == 0, "the event counted, none unread");

    /* An event of unknown shape is counted as unread. */
    uint8_t odd[24] = { 0x98, 0x01, 0, 0, 1, 0, 0, 0, 0x61 };
    event_from(SOC, odd, sizeof odd);
    check(n_events == 2 && n_events_unread == 1, "an unknown shape: counted unread");

    /* "raws" reports how many came and how many were read. */
    FILE *tmp = tmpfile();
    check(tmp != NULL, "tmpfile");
    int fd = fileno(tmp);
    write_raws(fd);
    lseek(fd, 0, SEEK_SET);
    static char line[1 << 17];
    size_t got_n = 0;
    ssize_t k;
    while ((k = read(fd, line + got_n, sizeof line - 1 - got_n)) > 0) got_n += (size_t)k;
    line[got_n] = 0;
    fclose(tmp);
    check(strstr(line, "\"counts\":{\"dci_logs\":[[2,3],[0,0]],\"logs_known\":4,\"events\":2,\"events_unread\":1,\"md_logs\":0,\"md_events\":0,\"md_events_on\":false,\"events_over\":0}") != NULL,
          "raws: the counts");
    const char *b97f = strstr(line, "{\"code\":\"B97F\",\"seen\":2,");
    const char *hex = b97f ? strstr(b97f, "\"hex\":\"") : NULL;
    check(hex && hex_byte(hex + 7) == 3 && hex_byte(hex + 9) == 0 && hex_byte(hex + 11) == 3, "raws: 0xB97F's payload begins with its version");

    printf(failures ? "%d FAILED\n" : "all passed\n", failures);
    return failures != 0;
}
