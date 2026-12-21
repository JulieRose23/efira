/*
 * Host unit tests for UNISOC / Spreadtrum wire protocols (unisoc_proto.h), the helper's start and its log session
 * (unisoc_start.h). The SMP headers are made with an independent implementation of the checksum (one carry fold), not
 * with the code under test.
 * Build & run from modemd: cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I test/host -I .
 *   -o /tmp/unisoc_test test/unisoc_test.c -lm && /tmp/unisoc_test
 */
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "unisoc_proto.h"
#include "unisoc_start.h"

static void test_hdlc_roundtrip_and_escaping(void) {
    const uint8_t payload[] = { 0x00, 0x7E, 0x7D, 0x01, 0x7E, 0x7E, 0x7D, 0xFF };
    uint8_t encoded[64];
    int elen = unisoc_hdlc_encode(payload, sizeof payload, encoded, sizeof encoded);
    assert(elen == (int)(2 + sizeof payload + 5)); /* 3x 0x7E + 2x 0x7D escaped */
    assert(encoded[0] == 0x7E);
    assert(encoded[elen - 1] == 0x7E);

    /* Ensure no unescaped 0x7E appears inside the frame body. */
    for (int i = 1; i < elen - 1; i++) assert(encoded[i] != 0x7E);

    /* Prefix with junk bytes and multiple leading 0x7E flags. */
    uint8_t stream[128];
    stream[0] = 0xAA; stream[1] = 0xBB; stream[2] = 0x7E;
    memcpy(stream + 3, encoded, (size_t)elen);
    size_t consumed = 0;
    uint8_t decoded[64];
    int dlen = unisoc_hdlc_extract(stream, (size_t)(3 + elen), &consumed, decoded, sizeof decoded);
    assert(dlen == (int)sizeof payload);
    assert(consumed == (size_t)(3 + elen));
    assert(memcmp(decoded, payload, sizeof payload) == 0);

    /* Trailing bare 0x7D escape must fail cleanly. */
    const uint8_t bad[] = { 0x7E, 0x01, 0x7D, 0x7E };
    assert(unisoc_hdlc_extract(bad, sizeof bad, &consumed, decoded, sizeof decoded) == -1);
}

static void test_diag_commands_and_version_rsp(void) {
    uint8_t buf[128], raw[128];
    size_t consumed = 0;

    /* Version query: 00 00 00 00 08 00 00 00 */
    int n = unisoc_build_ver_cmd(buf, sizeof buf);
    assert(n == 10);
    assert(unisoc_hdlc_extract(buf, (size_t)n, &consumed, raw, sizeof raw) == 8);
    unisoc_msg_head_t h;
    assert(unisoc_parse_msg_head(raw, 8, &h) == 0);
    assert(h.seq == 0 && h.len == 8 && h.type == 0x00 && h.subtype == 0x00);

    /* AT over DIAG: type=0x68, subtype=0x00 -> matches 0x9C/0x00 */
    n = unisoc_build_at_diag_cmd(7, "AT+SPENGMD=0,6,0", buf, sizeof buf);
    assert(n > 10);
    int rlen = unisoc_hdlc_extract(buf, (size_t)n, &consumed, raw, sizeof raw);
    assert(rlen == 8 + 17);
    assert(unisoc_parse_msg_head(raw, (size_t)rlen, &h) == 0);
    assert(h.seq == 7 && h.type == 0x68 && h.subtype == 0x00);
    assert(memcmp(raw + 8, "AT+SPENGMD=0,6,0\r", 17) == 0);

    uint8_t at_rsp[16] = { 0 };
    unisoc_write_msg_head(at_rsp, 7, 12, 0x9C, 0x00);
    assert(unisoc_diag_matches(UNISOC_DIAG_AT_REQ_TYPE, at_rsp, 12) == 1);
    at_rsp[7] = 0x01;
    assert(unisoc_diag_matches(UNISOC_DIAG_AT_REQ_TYPE, at_rsp, 12) == 0);

    /* Version response parsing */
    uint8_t ver_rsp[64] = { 0 };
    const char *fw = "FM_BASE_21C_W22.15.2|sharkl5Pro_modem";
    size_t fw_len = strlen(fw);
    unisoc_write_msg_head(ver_rsp, 0, (uint16_t)(8 + fw_len), 0x00, 0x00);
    memcpy(ver_rsp + 8, fw, fw_len);
    char parsed[64];
    int plen = unisoc_parse_ver_rsp(ver_rsp, 8 + fw_len, parsed, sizeof parsed);
    assert(plen == (int)fw_len);
    assert(strcmp(parsed, fw) == 0);

    /* A header length larger than the frame: the text still runs to the frame's end. */
    unisoc_write_msg_head(ver_rsp, 0, 0x0400, 0x00, 0x00);
    assert(unisoc_parse_ver_rsp(ver_rsp, 8 + fw_len, parsed, sizeof parsed) == (int)fw_len);
    assert(strcmp(parsed, fw) == 0);
    /* And a smaller one. */
    unisoc_write_msg_head(ver_rsp, 0, 8, 0x00, 0x00);
    assert(unisoc_parse_ver_rsp(ver_rsp, 8 + fw_len, parsed, sizeof parsed) == (int)fw_len);
}

/* An independent SMP header writer: one carry fold. */
static void vendor_smp_head(uint8_t *b, unsigned len, unsigned lcn, unsigned type) {
    memset(b, 0x7e, 4);
    b[4] = (uint8_t)len; b[5] = (uint8_t)(len >> 8); b[6] = (uint8_t)lcn; b[7] = (uint8_t)type; b[8] = 0x5a; b[9] = 0x5a;
    uint32_t cs = (type << 8) | lcn;
    cs += len + 0x5a5a;
    cs = (cs & 0xffff) + (cs >> 16);
    cs = ~cs;
    b[10] = (uint8_t)cs; b[11] = (uint8_t)(cs >> 8);
}

static void test_smp_vendor_headers(void) {
    uint8_t b[12];
    unisoc_smp_head_t h;
    /* lcn 1 / 0x9D (the version frame's type) past 2 212 bytes, and lcn 0 / 0xF8 (the CP log) of any length: all
     * overflow 16 bits before the fold. */
    vendor_smp_head(b, 0x0A00, 1, 0x9d);
    assert(b[10] == 0xA3 && b[11] == 0xFE);
    assert(unisoc_smp_parse_head(b, sizeof b, &h) == 0 && h.len == 0x0A00 && h.lcn == 1 && h.type == 0x9d && h.payload_len == 0x0A00 - 8);
    const unsigned lens[] = { 0x40, 0x800, 0x8A4, 0x8A5, 0xA00, 0x3FF8 };
    for (size_t i = 0; i < sizeof lens / sizeof lens[0]; i++) {
        vendor_smp_head(b, lens[i], 1, 0x9d);
        assert(unisoc_smp_parse_head(b, sizeof b, &h) == 0);
        vendor_smp_head(b, lens[i], 0, 0xf8);
        assert(unisoc_smp_parse_head(b, sizeof b, &h) == 0 && h.lcn == 0 && h.type == 0xf8);
    }
    /* The checksum without the carry fold (one less) is wrong. */
    vendor_smp_head(b, 0x0A00, 1, 0x9d);
    unisoc_put_u16(b + 10, 0xFEA4);
    assert(unisoc_smp_parse_head(b, sizeof b, &h) == -1);
    /* The builder agrees with the independent writer. */
    uint8_t frame[16 * 1024 + 12], payload[16 * 1024];
    memset(payload, 0x5c, sizeof payload);
    const size_t sizes[] = { 64, sizeof payload };
    for (size_t i = 0; i < 2; i++) {
        int n = unisoc_smp_build(0, 0xf8, 0x5a5a, payload, sizes[i], frame, sizeof frame);
        assert(n == (int)(12 + sizes[i]));
        vendor_smp_head(b, (unsigned)(sizes[i] + 8), 0, 0xf8);
        assert(memcmp(frame, b, 12) == 0);
        size_t consumed = 0, fs = 0, fl = 0;
        assert(unisoc_smp_next(frame, (size_t)n, &consumed, &fs, &fl, &h) == 1 && fl == (size_t)n && h.payload_len == sizes[i]);
    }
}

static void test_smp_framing_checksum_and_resync(void) {
    const uint8_t p1[] = { 0x01, 0x02, 0x03, 0x04, 0x05 };
    const uint8_t p2[] = { 0xDE, 0xAD, 0xBE, 0xEF };
    uint8_t f1[64], f2[64];
    int l1 = unisoc_smp_build(0x01, 0x9C, 0x0000, p1, sizeof p1, f1, sizeof f1);
    int l2 = unisoc_smp_build(0x02, 0x9D, 0x1234, p2, sizeof p2, f2, sizeof f2);
    assert(l1 == (int)(12 + sizeof p1));
    assert(l2 == (int)(12 + sizeof p2));

    /* Corrupt checksum must fail header validation. */
    uint8_t bad[64];
    memcpy(bad, f1, (size_t)l1);
    bad[10] ^= 0x01;
    unisoc_smp_head_t h;
    assert(unisoc_smp_parse_head(bad, (size_t)l1, &h) == -1);

    /* Stream with leading garbage + false 0x7E bytes + f1 + junk + f2. */
    uint8_t stream[256];
    size_t slen = 0;
    stream[slen++] = 0x7E; stream[slen++] = 0x11; stream[slen++] = 0x7E; stream[slen++] = 0x7E;
    memcpy(stream + slen, f1, (size_t)l1); slen += (size_t)l1;
    stream[slen++] = 0xFF; stream[slen++] = 0x7E;
    memcpy(stream + slen, f2, (size_t)l2); slen += (size_t)l2;

    size_t pos = 0, consumed = 0, fs = 0, fl = 0;
    assert(unisoc_smp_next(stream + pos, slen - pos, &consumed, &fs, &fl, &h) == 1);
    assert(fl == (size_t)l1);
    assert(h.lcn == 0x01 && h.type == 0x9C && h.payload_len == sizeof p1);
    assert(memcmp(stream + pos + fs + 12, p1, sizeof p1) == 0);
    pos += consumed;

    assert(unisoc_smp_next(stream + pos, slen - pos, &consumed, &fs, &fl, &h) == 1);
    assert(fl == (size_t)l2);
    assert(h.lcn == 0x02 && h.type == 0x9D && h.reserved == 0x1234 && h.payload_len == sizeof p2);
    assert(memcmp(stream + pos + fs + 12, p2, sizeof p2) == 0);
    pos += consumed;
    assert(pos == slen);

    /* Partial frame at tail must return 0 without discarding the sync header. */
    assert(unisoc_smp_next(f1, (size_t)(l1 - 2), &consumed, &fs, &fl, &h) == 0);
    assert(consumed == 0);
}

static void test_at_final_and_armlog(void) {
    char fin[64];
    const char *ok_rsp = "\r\n+SPENGMD: 41,0-39990,0-408\r\n\r\nOK\r\n";
    assert(unisoc_at_is_final(ok_rsp, strlen(ok_rsp), fin, sizeof fin) == 1);
    assert(strcmp(fin, "OK") == 0);

    const char *cme_rsp = "\r\n+CME ERROR: 100\r\n";
    assert(unisoc_at_is_final(cme_rsp, strlen(cme_rsp), fin, sizeof fin) == 1);
    assert(strcmp(fin, "+CME ERROR: 100") == 0);

    const char *partial = "\r\n+SPENGMD: 41,0-39990\r\nO";
    assert(unisoc_at_is_final(partial, strlen(partial), fin, sizeof fin) == 0);

    assert(unisoc_armlog_state("\r\n+ARMLOG: 1\r\nOK\r\n") == 1);
    assert(unisoc_armlog_state("+ARMLOG:0") == 0);
    assert(unisoc_armlog_state("AT+ARMLOG?\r\r\n+ARMLOG: 0\r\nOK\r\n") == 0);
    assert(unisoc_armlog_state("+ARMLOG: 1,0\r\nOK") == 1);
    assert(unisoc_armlog_state("+ARMLOG: 2") == -1);
    assert(unisoc_armlog_state("OK") == -1);
    assert(unisoc_armlog_state("") == -1);
}

static void test_declared_names_and_rings(void) {
    assert(unisoc_declared_ok("/dev/sdiag_lte", UNISOC_NODE_DIAG));
    assert(unisoc_declared_ok("/dev/sdiag_nr", UNISOC_NODE_DIAG));
    assert(unisoc_declared_ok("/dev/slog_nr", UNISOC_NODE_LOG));
    assert(unisoc_declared_ok("/dev/stty_lte", UNISOC_NODE_TTY));
    assert(!unisoc_declared_ok("/dev/slog_lte", UNISOC_NODE_DIAG));
    assert(!unisoc_declared_ok("/dev/spipe_lte0", UNISOC_NODE_DIAG));
    assert(!unisoc_declared_ok("/dev/ttyGS0", UNISOC_NODE_TTY));
    assert(!unisoc_declared_ok("/dev/sdiag_lte;x", UNISOC_NODE_DIAG));
    assert(!unisoc_declared_ok("/dev/sdiag_", UNISOC_NODE_DIAG));
    assert(!unisoc_declared_ok("/dev/../x", UNISOC_NODE_DIAG));
    assert(!unisoc_declared_ok("/dev/sdiag_../../x", UNISOC_NODE_DIAG));
    assert(!unisoc_declared_ok("/dev/sdiag_aaaaaaaaaaaaaaaaaaaaaaaaaaaaa", UNISOC_NODE_DIAG));
    assert(!unisoc_declared_ok(NULL, UNISOC_NODE_DIAG));

    int rings[8];
    assert(unisoc_at_candidates(rings, 8) == 4);
    assert(rings[0] == 29 && rings[1] == 28 && rings[2] == 27 && rings[3] == 26);
}

static void test_cgmr_version_with_echo(void) {
    char fw[64];
    assert(unisoc_cgmr_version("AT+CGMR\r\r\nFM_BASE_22A_W23.10.3\r\n\r\nOK\r\n", "AT+CGMR", fw, sizeof fw) > 0);
    assert(strcmp(fw, "FM_BASE_22A_W23.10.3") == 0);
    assert(unisoc_cgmr_version("\r\nFM_BASE_22A_W23.10.3\r\nOK\r\n", "AT+CGMR", fw, sizeof fw) > 0);
    assert(strcmp(fw, "FM_BASE_22A_W23.10.3") == 0);
    assert(unisoc_cgmr_version("AT+CGMR\r\nOK\r\n", "AT+CGMR", fw, sizeof fw) == 0 && fw[0] == '\0');
}

/*
 * A fake /proc: process 123 holds ring 29 of a fake node tree; this process holds ring 28; process 1 exists; process 125
 * holds a file outside the device tree that is the same file as ring 27 (a hard link), which must not be stat'ed.
 */
static void test_held_by_fake_proc(void) {
    char root[] = "/tmp/unisoc_proc_XXXXXX";
    assert(mkdtemp(root) != NULL);
    char path[512], target[512];
    const char *dirs[] = { "dev", "fuse", "proc", "proc/1", "proc/1/fd", "proc/123", "proc/123/fd", "proc/125", "proc/125/fd", "proc/self_pid" };
    for (size_t i = 0; i < sizeof dirs / sizeof dirs[0]; i++) {
        snprintf(path, sizeof path, "%s/%s", root, dirs[i]);
        assert(mkdir(path, 0700) == 0);
    }
    const char *nodes[] = { "stty_lte29", "stty_lte28", "stty_lte27" };
    for (size_t i = 0; i < 3; i++) {
        snprintf(path, sizeof path, "%s/dev/%s", root, nodes[i]);
        FILE *f = fopen(path, "w");
        assert(f);
        fclose(f);
    }
    snprintf(target, sizeof target, "%s/dev/stty_lte29", root);
    snprintf(path, sizeof path, "%s/proc/123/fd/5", root);
    assert(symlink(target, path) == 0);
    snprintf(path, sizeof path, "%s/proc/123/fd/6", root);
    assert(symlink("socket:[4242]", path) == 0);
    snprintf(target, sizeof target, "%s/dev/stty_lte27", root);
    snprintf(path, sizeof path, "%s/fuse/x", root);
    assert(link(target, path) == 0);
    snprintf(target, sizeof target, "%s/fuse/x", root);
    snprintf(path, sizeof path, "%s/proc/125/fd/4", root);
    assert(symlink(target, path) == 0);
    snprintf(path, sizeof path, "%s/proc/123/comm", root);
    FILE *comm_file = fopen(path, "w");
    assert(comm_file);
    fputs("engpcclientlte\n", comm_file);
    fclose(comm_file);
    long self = (long)getpid();
    char self_dir[512];
    snprintf(self_dir, sizeof self_dir, "%s/proc/%ld", root, self);
    snprintf(path, sizeof path, "%s/proc/self_pid", root);
    assert(rename(path, self_dir) == 0);
    snprintf(path, sizeof path, "%s/fd", self_dir);
    assert(mkdir(path, 0700) == 0);
    snprintf(target, sizeof target, "%s/dev/stty_lte28", root);
    snprintf(path, sizeof path, "%s/fd/3", self_dir);
    assert(symlink(target, path) == 0);

    char p29[512], p28[512], p27[512], p26[512], proc[512], dev[512];
    snprintf(p29, sizeof p29, "%s/dev/stty_lte29", root);
    snprintf(p28, sizeof p28, "%s/dev/stty_lte28", root);
    snprintf(p27, sizeof p27, "%s/dev/stty_lte27", root);
    snprintf(p26, sizeof p26, "%s/dev/stty_lte26", root);
    snprintf(proc, sizeof proc, "%s/proc", root);
    snprintf(dev, sizeof dev, "%s/dev/", root);
    const char *paths[] = { p29, p28, p27, p26 };
    char comm[4][UNISOC_COMM_CAP];
    int held[4];
    assert(unisoc_held_by(proc, dev, self, paths, 4, comm, held) == 0);
    assert(held[0] == 1 && strcmp(comm[0], "engpcclientlte") == 0);
    assert(held[1] == 0); /* our own */
    assert(held[2] == 0); /* only through a file outside the device tree */
    assert(held[3] == 0); /* absent */

    /* Process 1's files hidden: everything counts as held. */
    snprintf(path, sizeof path, "%s/proc/1/fd", root);
    assert(rmdir(path) == 0);
    assert(unisoc_held_by(proc, dev, self, paths, 4, comm, held) == -1);
    assert(held[0] == 1 && held[1] == 1 && held[2] == 1 && held[3] == 1);

    char cmd[600];
    snprintf(cmd, sizeof cmd, "rm -rf '%s'", root);
    assert(system(cmd) == 0);
}

/* ── unisoc_discover against a recorded phone ── */

typedef struct {
    const char *present[8];
    const char *held[8];
    int diag_answers;        /* the DIAG node answers the version query */
    const char *rings_ok[4]; /* rings that answer AT with OK */
    int diag_at_ok;
    int marked;              /* a killed helper's marker is there */
    int log_off_ok;          /* AT+ARMLOG=0 answers OK */
    char opened[8][40];
    int open_count;
    char log[64][64];
    int log_count;
} fake_t;

static int listed(const char *const *list, size_t n, const char *path) {
    for (size_t i = 0; i < n; i++)
        if (list[i] && strcmp(list[i], path) == 0) return 1;
    return 0;
}

static void note(fake_t *f, const char *what, const char *path) {
    assert(f->log_count < 64);
    snprintf(f->log[f->log_count++], sizeof f->log[0], "%s %s", what, path);
}

static const char *fd_path(fake_t *f, int fd) {
    assert(fd >= 100 && fd - 100 < f->open_count);
    return f->opened[fd - 100];
}

static int f_exists(void *ctx, const char *path) {
    fake_t *f = ctx;
    return listed(f->present, 8, path);
}

static int f_held(void *ctx, const char *const *paths, size_t n, char (*comm)[UNISOC_COMM_CAP], int *held) {
    fake_t *f = ctx;
    for (size_t i = 0; i < n; i++) {
        held[i] = listed(f->held, 8, paths[i]);
        snprintf(comm[i], UNISOC_COMM_CAP, "%s", held[i] ? "vendor" : "");
    }
    return 0;
}

static int f_open(fake_t *f, const char *path, const char *how) {
    /* Never anything undeclared, absent or held. */
    assert(listed(f->present, 8, path));
    assert(!listed(f->held, 8, path));
    note(f, how, path);
    snprintf(f->opened[f->open_count], sizeof f->opened[0], "%s", path);
    return 100 + f->open_count++;
}

static int f_open_rw(void *ctx, const char *path) { return f_open(ctx, path, "open-rw"); }

static void f_close(void *ctx, int fd) {
    fake_t *f = ctx;
    note(f, "close", fd_path(f, fd));
}

static int f_diag_version(void *ctx, int fd, char *fw, size_t cap) {
    fake_t *f = ctx;
    note(f, "write-version", fd_path(f, fd));
    if (!f->diag_answers) return 0;
    snprintf(fw, cap, "%s", "FM_BASE_22A_W23.10.3");
    return 1;
}

static int f_tty_at(void *ctx, int fd) {
    fake_t *f = ctx;
    const char *path = fd_path(f, fd);
    note(f, "write-AT", path);
    return listed(f->rings_ok, 4, path);
}

static int f_diag_at(void *ctx, int fd) {
    fake_t *f = ctx;
    note(f, "write-diag-AT", fd_path(f, fd));
    return f->diag_at_ok;
}

static void f_cgmr(void *ctx, int fd, int via_diag, char *fw, size_t cap) {
    fake_t *f = ctx;
    note(f, via_diag ? "write-diag-CGMR" : "write-CGMR", fd_path(f, fd));
    snprintf(fw, cap, "%s", "W23.10.3");
}

static int f_marked(void *ctx) {
    fake_t *f = ctx;
    return f->marked;
}

static void f_unmark(void *ctx) {
    fake_t *f = ctx;
    note(f, "unmark", "");
    f->marked = 0;
}

static int f_log_off(void *ctx, int fd, int via_diag) {
    fake_t *f = ctx;
    note(f, via_diag ? "write-diag-ARMLOG=0" : "write-ARMLOG=0", fd_path(f, fd));
    return f->log_off_ok;
}

static int run_discover(fake_t *f, const unisoc_declared_t *d, unisoc_found_t *out) {
    unisoc_ops_t ops = { f, f_exists, f_held, f_open_rw, f_close, f_diag_version, f_tty_at, f_diag_at, f_cgmr, f_marked, f_unmark, f_log_off };
    return unisoc_discover(&ops, d, out);
}

/* Rules every start keeps, whatever the phone. */
static void check_rules(const fake_t *f) {
    int confirmed = 0;
    for (int i = 0; i < f->log_count; i++) {
        const char *line = f->log[i];
        assert(strstr(line, "ATE0") == NULL);
        /* The log node is never opened at start. */
        assert(strstr(line, "slog_") == NULL);
        if (strncmp(line, "write-AT ", 9) == 0) {
            const char *ring = strstr(line, "stty_");
            assert(ring);
            const char *digits = ring + 5;
            while (*digits && (*digits < '0' || *digits > '9')) digits++;
            int n = atoi(digits);
            assert(n >= 26 && n <= 29);
        }
        if (strncmp(line, "write-version ", 14) == 0 && f->diag_answers) confirmed = 1;
        /* Before the version reply nothing but the query reaches DIAG. */
        if (strncmp(line, "write-diag-", 11) == 0) assert(confirmed);
    }
}

static int logged(const fake_t *f, const char *line) {
    for (int i = 0; i < f->log_count; i++)
        if (strcmp(f->log[i], line) == 0) return 1;
    return 0;
}

static void test_discover_full_phone(void) {
    fake_t f = { 0 };
    const char *present[] = { "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte29", "/dev/stty_lte28", "/dev/stty_lte27", "/dev/stty_lte26" };
    memcpy(f.present, present, sizeof present);
    f.diag_answers = 1;
    f.rings_ok[0] = "/dev/stty_lte28";
    unisoc_declared_t d = { "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte" };
    unisoc_found_t out;
    assert(run_discover(&f, &d, &out) == 1);
    check_rules(&f);
    /* DIAG gave the version and is closed again: a ring is the AT path. */
    assert(out.diag_fd < 0 && out.at_fd >= 0 && !out.at_via_diag);
    assert(strcmp(out.at_path, "/dev/stty_lte28") == 0);
    assert(strcmp(out.diag_path, "/dev/sdiag_lte") == 0);
    assert(strcmp(out.fw, "FM_BASE_22A_W23.10.3") == 0);
    const char *want[] = {
        "open-rw /dev/sdiag_lte", "write-version /dev/sdiag_lte",
        "open-rw /dev/stty_lte29", "write-AT /dev/stty_lte29", "close /dev/stty_lte29", "open-rw /dev/stty_lte28", "write-AT /dev/stty_lte28",
        "close /dev/sdiag_lte",
    };
    assert(f.log_count == (int)(sizeof want / sizeof want[0]));
    for (int i = 0; i < f.log_count; i++) assert(strcmp(f.log[i], want[i]) == 0);
}

static void test_discover_restores_log_output(void) {
    /* A killed helper left the log output on: switched off over the AT path, the marker cleared. */
    fake_t f = { 0 };
    const char *present[] = { "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte29" };
    memcpy(f.present, present, sizeof present);
    f.diag_answers = 1;
    f.rings_ok[0] = "/dev/stty_lte29";
    f.marked = 1;
    f.log_off_ok = 1;
    unisoc_declared_t d = { "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte" };
    unisoc_found_t out;
    assert(run_discover(&f, &d, &out) == 1);
    check_rules(&f);
    assert(logged(&f, "write-ARMLOG=0 /dev/stty_lte29") && logged(&f, "unmark ") && !f.marked);

    /* The modem did not confirm: the marker stays for the next start. */
    fake_t g = { 0 };
    memcpy(g.present, present, sizeof present);
    g.rings_ok[0] = "/dev/stty_lte29";
    g.marked = 1;
    assert(run_discover(&g, &d, &out) == 1);
    assert(logged(&g, "write-ARMLOG=0 /dev/stty_lte29") && !logged(&g, "unmark ") && g.marked);

    /* The vendor's logger holds the log node by now: no AT line, only the marker goes. */
    fake_t h = { 0 };
    memcpy(h.present, present, sizeof present);
    h.held[0] = "/dev/slog_lte";
    h.rings_ok[0] = "/dev/stty_lte29";
    h.marked = 1;
    h.log_off_ok = 1;
    assert(run_discover(&h, &d, &out) == 1);
    check_rules(&h);
    assert(!logged(&h, "write-ARMLOG=0 /dev/stty_lte29") && logged(&h, "unmark ") && !h.marked);

    /* Over AT over DIAG when that is the AT path. */
    fake_t k = { 0 };
    k.present[0] = "/dev/sdiag_lte";
    k.diag_answers = 1;
    k.diag_at_ok = 1;
    k.marked = 1;
    k.log_off_ok = 1;
    unisoc_declared_t only_diag = { "/dev/sdiag_lte", NULL, NULL };
    assert(run_discover(&k, &only_diag, &out) == 1);
    assert(logged(&k, "write-diag-ARMLOG=0 /dev/sdiag_lte") && !k.marked);

    /* No marker: nothing about the log output is sent. */
    fake_t m = { 0 };
    memcpy(m.present, present, sizeof present);
    m.rings_ok[0] = "/dev/stty_lte29";
    assert(run_discover(&m, &d, &out) == 1);
    for (int i = 0; i < m.log_count; i++) assert(strstr(m.log[i], "ARMLOG") == NULL && strstr(m.log[i], "unmark") == NULL);
}

static void test_discover_silent_diag_and_held_nodes(void) {
    /* DIAG gives no version: no AT over DIAG; ring 29 is the vendor's. */
    fake_t f = { 0 };
    const char *present[] = { "/dev/sdiag_nr", "/dev/slog_nr", "/dev/stty_nr29", "/dev/stty_nr28" };
    memcpy(f.present, present, sizeof present);
    f.held[0] = "/dev/stty_nr29";
    f.rings_ok[0] = "/dev/stty_nr28";
    unisoc_declared_t d = { "/dev/sdiag_nr", "/dev/slog_nr", "/dev/stty_nr" };
    unisoc_found_t out;
    assert(run_discover(&f, &d, &out) == 1);
    check_rules(&f);
    for (int i = 0; i < f.log_count; i++) {
        assert(strncmp(f.log[i], "write-diag-", 11) != 0);
        assert(strstr(f.log[i], "stty_nr29") == NULL);
    }
    assert(out.diag_fd < 0 && out.at_fd >= 0);
    assert(strcmp(out.at_path, "/dev/stty_nr28") == 0);
    assert(strcmp(out.fw, "W23.10.3") == 0); /* from AT+CGMR */
}

static void test_discover_nothing_usable(void) {
    /* Everything held: nothing opened or written, exit with the reasons. */
    fake_t f = { 0 };
    const char *present[] = { "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte29" };
    memcpy(f.present, present, sizeof present);
    memcpy(f.held, present, sizeof present);
    f.marked = 1;
    unisoc_declared_t d = { "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte" };
    unisoc_found_t out;
    assert(run_discover(&f, &d, &out) == 0);
    assert(f.log_count == 0);
    assert(strstr(out.why, "sdiag_lte in use by vendor") != NULL);
    assert(strstr(out.why, "stty_lte29 in use by vendor") != NULL);

    /* A log node alone is not usable, and is not opened. */
    fake_t g = { 0 };
    g.present[0] = "/dev/slog_lte";
    unisoc_declared_t only_log = { NULL, "/dev/slog_lte", NULL };
    assert(run_discover(&g, &only_log, &out) == 0);
    assert(g.log_count == 0);

    /* A confirmed DIAG without AT: nothing to read, DIAG closed again. */
    fake_t h = { 0 };
    h.present[0] = "/dev/sdiag_lte";
    h.diag_answers = 1;
    unisoc_declared_t only_diag = { "/dev/sdiag_lte", NULL, NULL };
    assert(run_discover(&h, &only_diag, &out) == 0);
    check_rules(&h);
    assert(strcmp(h.log[h.log_count - 1], "close /dev/sdiag_lte") == 0);
    assert(out.diag_fd < 0);

    /* Nothing declared at all. */
    fake_t e = { 0 };
    unisoc_declared_t none = { NULL, NULL, NULL };
    assert(run_discover(&e, &none, &out) == 0 && e.log_count == 0);
}

static void test_discover_at_over_diag(void) {
    fake_t f = { 0 };
    const char *present[] = { "/dev/sdiag_lte", "/dev/stty_lte29" };
    memcpy(f.present, present, sizeof present);
    f.diag_answers = 1;
    f.diag_at_ok = 1;
    unisoc_declared_t d = { "/dev/sdiag_lte", NULL, "/dev/stty_lte" };
    unisoc_found_t out;
    assert(run_discover(&f, &d, &out) == 1);
    check_rules(&f);
    assert(out.at_via_diag == 1 && out.at_fd < 0 && out.diag_fd >= 0 && strcmp(out.at_path, "diag:/dev/sdiag_lte") == 0);
    assert(!logged(&f, "close /dev/sdiag_lte"));
}

/* ── The log session against a recorded modem ── */

typedef struct {
    int held;               /* another process holds the log node */
    const char *armlog;     /* the answer to AT+ARMLOG? (NULL: no answer) */
    int on_ok;              /* AT+ARMLOG=1 answers OK */
    int off_ok;             /* AT+ARMLOG=0 answers OK */
    int marker;
    char log[32][48];
    int log_count;
} modem_t;

static void m_note(modem_t *m, const char *what) {
    assert(m->log_count < 32);
    snprintf(m->log[m->log_count++], sizeof m->log[0], "%s", what);
}

static int m_held(void *ctx, const char *path, char *comm, size_t cap) {
    modem_t *m = ctx;
    (void)path;
    if (m->held) snprintf(comm, cap, "%s", "vendorlog");
    return m->held;
}

static int m_open_read(void *ctx, const char *path) {
    modem_t *m = ctx;
    assert(strcmp(path, "/dev/slog_lte") == 0 && !m->held);
    m_note(m, "open-read");
    return 7;
}

static void m_close(void *ctx, int fd) {
    modem_t *m = ctx;
    assert(fd == 7);
    m_note(m, "close");
}

static int m_at(void *ctx, const char *line, char *reply, size_t cap) {
    modem_t *m = ctx;
    m_note(m, line);
    if (strcmp(line, "AT+ARMLOG?") == 0) {
        if (!m->armlog) return -1;
        snprintf(reply, cap, "%s", m->armlog);
        return 0;
    }
    snprintf(reply, cap, "\r\nOK\r\n");
    if (strcmp(line, "AT+ARMLOG=1") == 0) return m->on_ok ? 0 : -1;
    if (strcmp(line, "AT+ARMLOG=0") == 0) return m->off_ok ? 0 : -1;
    assert(0);
    return -1;
}

static void m_mark(void *ctx, int set) {
    modem_t *m = ctx;
    m_note(m, set ? "mark" : "unmark");
    m->marker = set;
}

static void check_session(const modem_t *m, const char *const *want, int n) {
    assert(m->log_count == n);
    for (int i = 0; i < n; i++) assert(strcmp(m->log[i], want[i]) == 0);
}

static void test_log_session(void) {
    unisoc_log_ops_t ops = { NULL, m_held, m_open_read, m_close, m_at, m_mark };
    unisoc_log_t s;

    /* Off before: switched on, the marker set first; the stop puts it back and clears the marker. */
    modem_t a = { .armlog = "\r\n+ARMLOG: 0\r\nOK\r\n", .on_ok = 1, .off_ok = 1 };
    ops.ctx = &a;
    assert(unisoc_log_start(&ops, "/dev/slog_lte", &s) == 1 && s.fd == 7 && s.ours == 1 && a.marker == 1);
    unisoc_log_stop(&ops, &s);
    const char *want_a[] = { "open-read", "AT+ARMLOG?", "mark", "AT+ARMLOG=1", "AT+ARMLOG=0", "unmark", "close" };
    check_session(&a, want_a, 7);
    assert(a.marker == 0 && s.fd < 0);

    /* On before (the vendor's logger or the user switched it on): left on. */
    modem_t b = { .armlog = "+ARMLOG: 1\r\nOK", .on_ok = 1, .off_ok = 1 };
    ops.ctx = &b;
    assert(unisoc_log_start(&ops, "/dev/slog_lte", &s) == 1 && s.ours == 0);
    unisoc_log_stop(&ops, &s);
    const char *want_b[] = { "open-read", "AT+ARMLOG?", "close" };
    check_session(&b, want_b, 3);

    /* State unknown: the node closed again, nothing written. */
    modem_t c = { .armlog = NULL };
    ops.ctx = &c;
    assert(unisoc_log_start(&ops, "/dev/slog_lte", &s) == 0 && s.fd < 0 && strstr(s.why, "unknown") != NULL);
    const char *want_c[] = { "open-read", "AT+ARMLOG?", "close" };
    check_session(&c, want_c, 3);
    modem_t c2 = { .armlog = "\r\n+ARMLOG: 2\r\nOK\r\n" };
    ops.ctx = &c2;
    assert(unisoc_log_start(&ops, "/dev/slog_lte", &s) == 0);
    check_session(&c2, want_c, 3);

    /* The node held by another process: nothing opened or sent. */
    modem_t d = { .held = 1, .armlog = "+ARMLOG: 0" };
    ops.ctx = &d;
    assert(unisoc_log_start(&ops, "/dev/slog_lte", &s) == 0 && d.log_count == 0 && strstr(s.why, "slog_lte in use by vendorlog") != NULL);

    /* AT+ARMLOG=1 without OK (it may still have taken effect): =0 at once, the node closed, the marker kept either way. */
    modem_t e = { .armlog = "+ARMLOG: 0\r\nOK", .on_ok = 0, .off_ok = 1 };
    ops.ctx = &e;
    assert(unisoc_log_start(&ops, "/dev/slog_lte", &s) == 0 && e.marker == 1 && s.fd < 0 && s.ours == 0);
    assert(strstr(s.why, "AT+ARMLOG=1") != NULL);
    const char *want_e[] = { "open-read", "AT+ARMLOG?", "mark", "AT+ARMLOG=1", "AT+ARMLOG=0", "close" };
    check_session(&e, want_e, 6);
    modem_t e2 = { .armlog = "+ARMLOG: 0\r\nOK", .on_ok = 0, .off_ok = 0 };
    ops.ctx = &e2;
    assert(unisoc_log_start(&ops, "/dev/slog_lte", &s) == 0 && e2.marker == 1);
    check_session(&e2, want_e, 6);

    /* AT+ARMLOG=0 not confirmed at the stop: the marker stays for the next start. */
    modem_t f = { .armlog = "+ARMLOG: 0\r\nOK", .on_ok = 1, .off_ok = 0 };
    ops.ctx = &f;
    assert(unisoc_log_start(&ops, "/dev/slog_lte", &s) == 1);
    unisoc_log_stop(&ops, &s);
    assert(f.marker == 1 && strcmp(f.log[f.log_count - 1], "close") == 0);
}

int main(void) {
    test_hdlc_roundtrip_and_escaping();
    test_diag_commands_and_version_rsp();
    test_smp_vendor_headers();
    test_smp_framing_checksum_and_resync();
    test_at_final_and_armlog();
    test_declared_names_and_rings();
    test_cgmr_version_with_echo();
    test_held_by_fake_proc();
    test_discover_full_phone();
    test_discover_restores_log_output();
    test_discover_silent_diag_and_held_nodes();
    test_discover_nothing_usable();
    test_discover_at_over_diag();
    test_log_session();
    printf("unisoc_test: all tests passed\n");
    return 0;
}
