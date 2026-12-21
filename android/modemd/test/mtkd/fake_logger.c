/* A fake MediaTek logger (emdlogger) with a fake Dimensity behind it, for running efira-mtkd on any rooted phone. It
 * serves the logger's socket, opens the port the helper replaced with its terminal, answers the modem agent's requests
 * and sends records: an NR L1 record per second plus two OTA messages (LTE and NR). test/mtkd/run.sh builds and runs
 * both. GPL-3.0.
 *
 *   fake_logger <abstract socket> <port> <seconds deep_start takes> <0: mute | 1: answers>  [deep_start's result] [classic] */
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

static const char *port_path;
static volatile int port = -1, running = 0;
static pthread_mutex_t out = PTHREAD_MUTEX_INITIALIZER;

static void w16(uint8_t *p, unsigned v) { p[0] = v; p[1] = v >> 8; }
static void w32(uint8_t *p, uint32_t v) { w16(p, v); w16(p + 2, v >> 16); }
static uint32_t r32(const uint8_t *p) { return p[0] | p[1] << 8 | p[2] << 16 | (uint32_t)p[3] << 24; }

/* Sends one record in its own frame. */
static void send_record(uint8_t *rec, int n) {
    uint8_t f[4096 + 16];
    rec[1] = n; rec[2] = n >> 8; rec[3] = n >> 16;
    w32(f, 0x10EFCAAC); w32(f + 4, (uint32_t)n); w32(f + 8, 0x10); w32(f + 12, (uint32_t)n ^ 0x10 ^ 0x10EFCAAC);
    memcpy(f + 16, rec, (size_t)n);
    pthread_mutex_lock(&out);
    int at = 0;
    while (port >= 0 && at < n + 16) {
        ssize_t k = write(port, f + at, (size_t)(n + 16 - at));
        if (k > 0) at += (int)k;
        else if (errno == EAGAIN) usleep(1000);
        else break;
    }
    pthread_mutex_unlock(&out);
}

/* Sends a frame of [n] payload bytes on stream [kind], retrying while the port is full. */
static void send_frame(uint32_t kind, const uint8_t *payload, uint32_t n) {
    uint8_t head[16];
    w32(head, 0x10EFCAAC); w32(head + 4, n); w32(head + 8, kind); w32(head + 12, n ^ kind ^ 0x10EFCAAC);
    pthread_mutex_lock(&out);
    for (int part = 0; part < 2; part++) {
        const uint8_t *p = part ? payload : head;
        uint32_t left = part ? n : 16;
        while (port >= 0 && left > 0) {
            ssize_t k = write(port, p, left);
            if (k > 0) { p += k; left -= (uint32_t)k; }
            else if (errno == EAGAIN) usleep(1000);
            else break;
        }
    }
    pthread_mutex_unlock(&out);
}

/* What a busy modem sends: ~600 KB of records in one frame ending with an ICD record (0x9003), 1 MB of another stream
 * (with fake frame magics scattered in), then an ICD record (0x9007) in its own frame. */
static void send_busy(void) {
    enum { BIG = 600000, TRACE = 100, OTHER = 1000000 };
    uint8_t *big = calloc(1, OTHER);
    uint32_t at = 0;
    while (at + TRACE + 60 <= BIG) { big[at] = 0x15; big[at + 1] = TRACE; big[at + 5] = 1; at += TRACE; }
    big[at] = 0x11; big[at + 1] = 60; w16(big + at + 6, 0x9003); big[at + 20] = 14; at += 60;
    send_frame(0x00450010, big, at);
    memset(big, 0x5A, OTHER);
    for (uint32_t k = 1000; k + 16 < OTHER; k += 77777) w32(big + k, 0x10EFCAAC);
    send_frame(0x000DA910, big, OTHER);
    free(big);
    uint8_t icd[60] = {0x11};
    w16(icd + 6, 0x9007); icd[20] = 12;
    send_record(icd, sizeof icd);
    /* A frame whose end was lost (part of an 8 KB record), then a whole one. */
    uint8_t half[24] = {0x15, 0x00, 0x20, 0x00};
    send_frame(0x00460010, half, sizeof half);
    w16(icd + 6, 0x9028); icd[20] = 5;
    send_record(icd, sizeof icd);
}

static void send_ota(uint32_t trace, unsigned module, uint32_t channel, uint32_t arfcn, unsigned pci, const uint8_t *pdu, int n) {
    uint8_t r[4096] = {0x15};
    r[4] = 0; r[5] = 1;
    uint8_t *b = r + 8;
    w32(b, trace); b[4] = 0x0F; w16(b + 6, module);
    w32(b + 8, arfcn); w16(b + 12, pci);
    static const uint8_t peer[4] = {0x8F, 0x9A, 0x9A, 0x8D};
    memcpy(b + 14, peer, 4); w16(b + 18, 4); w32(b + 20, channel); w16(b + 24, (unsigned)n);
    memcpy(b + 26, pdu, (size_t)n);
    send_record(r, 8 + 26 + n);
}

/* Sends an engineering message (record 0x13): source module at 16, message id at 20, text from 228. */
static void send_em(uint32_t msg, const char *text) {
    uint8_t r[512] = {0x13};
    w32(r + 16, 668); w32(r + 20, msg); w32(r + 24, 168);
    r[198] = 1;
    strcpy((char *)r + 228, text);
    send_record(r, 228 + (int)strlen(text) + 4);
}

/* Sends an IMS bearer packet (record 0x2300: version, kind, length, packet): IPv6 carrying either a 61-byte RTP speech
 * frame (payload type 104) or signalling ESP. */
static void send_ims(int rtp, uint16_t seq) {
    uint8_t r[256] = {0x11};
    w16(r + 6, 0x2300);
    uint8_t *b = r + 20, *ip = b + 12;
    int payload = rtp ? 8 + 12 + 61 : 56;
    w32(b, 1); w32(b + 4, 3); w32(b + 8, 40 + (uint32_t)payload);
    ip[0] = 0x60; ip[4] = (uint8_t)(payload >> 8); ip[5] = (uint8_t)payload; ip[6] = rtp ? 17 : 50; ip[7] = 59;
    if (rtp) {
        uint8_t *u = ip + 40, *t = u + 8;
        u[0] = 0x30; u[1] = 0x39; u[2] = 0x30; u[3] = 0x3a; u[4] = (uint8_t)(payload >> 8); u[5] = (uint8_t)payload;
        t[0] = 0x80; t[1] = 104; t[2] = (uint8_t)(seq >> 8); t[3] = (uint8_t)seq;
        t[8] = 0x94; t[9] = 0x6a; t[10] = 0x86; t[11] = 0xf6;
    }
    send_record(r, 20 + 12 + 40 + payload);
}

/* A tool command (record [q], 0x16): logged by its number; an injected NVRAM request (from and to module 7, SAP 4) is
 * confirmed as the modem does, by a protocol-stack message in the log: a read (7759) by 7760 with the record, a write
 * (7761, the record in the peer buffer) by 7762. LID 0xEF1D has two records of 23 bytes, byte 6 = 8, until written; any
 * other LID is refused with code 9. */
static struct { unsigned record; int written; uint8_t data[23]; } kept[2] = {{1, 0, {0}}, {2, 0, {0}}};

static void confirm(unsigned msg, uint8_t access, uint32_t lid, unsigned record, int result, const uint8_t *data, int len) {
    uint8_t r[256] = {0x15};
    int local = msg == 7760 ? 20 : 16;
    r[4] = 4; r[5] = 0; r[6] = 0xF8; r[7] = 4 ^ 0 ^ 0xF8;
    w32(r + 8, 0x900B4F04);
    w16(r + 12, 7); w16(r + 14, 7); w16(r + 16, 4); w16(r + 18, msg);
    w32(r + 20, (uint32_t)local); w32(r + 24, data ? 8 + (uint32_t)len : 0);
    uint8_t *l = r + 36;
    l[0] = 1; w16(l + 2, (unsigned)local); l[4] = access; w32(l + 8, lid); w16(l + 12, record);
    if (msg == 7760) { w16(l + 14, data ? (unsigned)len : 0); l[16] = (uint8_t)result; } else l[14] = (uint8_t)result;
    int n = 36 + local;
    if (data) {
        uint8_t *p = r + n;
        w16(p, (unsigned)len); p[2] = 1;
        memcpy(p + 8, data, (size_t)len);
        n += 8 + len;
    }
    send_record(r, n);
}

static void dhl_command(const uint8_t *q, int n) {
    uint8_t command = q[5];
    fprintf(stderr, "dhl %d\n", command);
    if (command != 0x0E || n < 8 + 5 + 32 + 1 + 16 + 4) return;
    const uint8_t *message = q + 8, *ilm = message + 5, *local = ilm + 32 + 1;
    unsigned src = ilm[0] | ilm[1] << 8, dst = ilm[2] | ilm[3] << 8, sap = ilm[4] | ilm[5] << 8, msg = ilm[6] | ilm[7] << 8;
    if (message[0] != 2 || src != 7 || dst != 7 || sap != 4 || (msg != 7759 && msg != 7761)) return;
    uint32_t lid = r32(local + 8);
    unsigned record = local[12] | local[13] << 8;
    int slot = lid == 0xEF1D && record >= 1 && record <= 2 ? (int)record - 1 : -1;
    if (slot >= 0 && !kept[slot].written) { memset(kept[slot].data, 0, sizeof kept[slot].data); kept[slot].data[6] = 8; kept[slot].written = 1; }
    if (msg == 7759) {
        confirm(7760, local[4], lid, record, slot >= 0 ? 0 : 9, slot >= 0 ? kept[slot].data : NULL, (int)sizeof kept[0].data);
        return;
    }
    /* The record follows the local parameters as the peer buffer's block: u8 0, then its bytes (length at ILM 24). */
    uint32_t len = r32(ilm + 24);
    const uint8_t *data = local + 16 + 1;
    int fits = slot >= 0 && len == sizeof kept[0].data && (int)(data - q) + (int)len <= n && r32(ilm + 20) == len && ilm[28] == 1;
    if (fits) memcpy(kept[slot].data, data, len);
    fprintf(stderr, "nvram write %x.%u %u bytes: %s\n", (unsigned)lid, record, (unsigned)len, fits ? "kept" : "refused");
    confirm(7762, local[4], lid, record, fits ? 0 : 9, NULL, 0);
}

static void answer(uint8_t type, uint8_t seq, const uint8_t *body, int n) {
    uint8_t r[2048] = {0x12};
    r[5] = seq; r[6] = type;
    memcpy(r + 20, body, (size_t)n);
    send_record(r, 20 + n);
}

/* A Helio's classic trace: no agent, the trace records written raw. */
static int classic = 0;

static void *helio(void *unused) {
    (void)unused;
    uint8_t in[512];
    while (running) {
        /* [0x20 kind length][4 bytes], then the trace: id, module at 6, four u16 at 12 (4, channel, 0, length) and the
         * message, padded to 4 bytes. */
        uint8_t r[8 + 24] = {0x20, 1, 24, 0};
        w32(r + 8, 0x01000123); w16(r + 8 + 6, 664);
        w16(r + 8 + 12, 4); w16(r + 8 + 14, 701); w16(r + 8 + 18, 4);
        static const uint8_t sib[4] = {0x60, 0x00, 0xAA, 0xBB};
        memcpy(r + 8 + 20, sib, 4);
        if (port >= 0 && write(port, r, sizeof r) < 0) { /* full: skip this one */ }
        while (read(port, in, sizeof in) > 0) {}
        usleep(300000);
    }
    return NULL;
}

static void *modem(void *unused) {
    (void)unused;
    uint8_t buf[8192];
    int len = 0, tick = 0;
    time_t last = 0;
    while (running) {
        struct pollfd pf = {port, POLLIN, 0};
        if (poll(&pf, 1, 100) > 0 && (pf.revents & POLLIN)) {
            ssize_t k = read(port, buf + len, sizeof buf - (size_t)len);
            if (k > 0) len += (int)k;
        }
        int pos = 0;
        while (len - pos >= 16) {
            if (r32(buf + pos) != 0x10EFCAAC) { pos++; continue; }
            int n = (int)r32(buf + pos + 4);
            if (len - pos < 16 + n) break;
            const uint8_t *q = buf + pos + 16 + 8;  /* past the 0x17 marker */
            if (q[0] == 0x16) { dhl_command(q, n - 8); pos += 16 + n; continue; }
            uint8_t seq = q[5], type = q[6];
            uint8_t body[256] = {0};
            if (type == 1) { strcpy((char *)body, "MT6899 (made up)"); strcpy((char *)body + 64, "MOLY.NR17.TEST"); answer(2, seq, body, 0x96 - 20 + 4); }
            else if (type == 5) { body[0] = 1; body[1] = 1; w16(body + 3, q[12 + 1] == 4 ? 0x64 : 0x7000); w16(body + 5, q[12 + 1] == 4 ? 0x7dd : 0x9fff); answer(9, seq, body, 16); }
            else if (type == 7) answer(8, seq, body, 4);
            else if (type == 3) answer(4, seq, body, 4);
            fprintf(stderr, "request %d seq %d\n", type, seq);
            pos += 16 + n;
        }
        if (pos) { memmove(buf, buf + pos, (size_t)(len - pos)); len -= pos; }
        if (len == sizeof buf) len = 0;
        if (time(NULL) != last) {
            last = time(NULL);
            uint8_t icd[200] = {0x11};
            w16(icd + 6, 0x9001); icd[20] = 6; icd[21] = (uint8_t)tick++;
            send_record(icd, sizeof icd);
            if (tick == 2) send_busy();
            send_em(17468, "SIP/2.0 200 OK\r\nCSeq: 1 REGISTER\r\n\r\n");
            send_em(17472, "registration");
            send_ims(1, (uint16_t)(2 * tick)); send_ims(0, 0); send_ims(1, (uint16_t)(2 * tick + 1));
            static const uint8_t paging[] = {0x40, 0x01, 0x23, 0x45, 0x67, 0x89};
            static const uint8_t release[] = {0x10, 0x04};
            send_ota(0x01000123, 664, 704, 1300, 429, paging, sizeof paging);
            send_ota(0x01000456, 911, 1301, 372750, 248, release, sizeof release);
        }
    }
    return NULL;
}

int main(int argc, char **argv) {
    if (argc < 5) return 2;
    signal(SIGPIPE, SIG_IGN);
    port_path = argv[2];
    int slow = atoi(argv[3]), speaks = atoi(argv[4]);
    const char *result = argc > 5 ? argv[5] : "1";
    classic = argc > 6 && !strcmp(argv[6], "classic");
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    memcpy(a.sun_path + 1, argv[1], strlen(argv[1]));
    if (bind(s, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(argv[1]))) < 0 || listen(s, 4) < 0) { perror("bind"); return 1; }
    for (;;) {
        int c = accept(s, NULL, NULL);
        if (c < 0) return 1;
        char line[256];
        int n = 0;
        pthread_t t;
        for (;;) {
            char ch;
            if (read(c, &ch, 1) <= 0) break;
            line[n++] = ch;
            if (ch != 0 && n < (int)sizeof line) continue;
            n = 0;
            fprintf(stderr, "command %s\n", line);
            if (!speaks) continue;
            char reply[300];
            const char *said = "1";
            if (!strcmp(line, "getstatus")) {
                said = running ? "1" : "0";
            } else if (!strcmp(line, "deep_start,1")) {
                sleep((unsigned)slow);
                said = result;
                if (atoi(result) > 0 && !running) {
                    port = open(port_path, O_RDWR | O_NONBLOCK | O_NOCTTY);
                    fprintf(stderr, "port %s: %s\n", port_path, port < 0 ? strerror(errno) : "open");
                    struct termios m;
                    if (port >= 0 && tcgetattr(port, &m) == 0) { cfmakeraw(&m); tcsetattr(port, TCSANOW, &m); }
                    if (port >= 0) { running = 1; pthread_create(&t, NULL, classic ? helio : modem, NULL); }
                }
            } else if (!strcmp(line, "deep_pause") && running) {
                running = 0;
                pthread_join(t, NULL);
                close(port);
                port = -1;
            }
            snprintf(reply, sizeof reply, "%s,%s", line, said);
            /* A Helio's logger (Android 8) sends answers without a terminating NUL. */
            if (write(c, reply, strlen(reply) + (classic ? 0 : 1)) < 0) break;
        }
        close(c);
    }
}
