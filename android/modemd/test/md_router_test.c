/*
 * md_router_test.c: the helper's own memory-device session over a fake diag-router (diag_md.h), as on a phone where
 * libdiag gives no DCI client: masks, logs and events of two SIMs, commands, teardown, sessions held or taken by
 * others, refusing or silent modems, an external modem beside DCI, and a refused switch (fallback to QRTR). The
 * router is a datagram socket pair (no SOCK_SEQPACKET on macOS; the helper reads one packet per call either way).
 * Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/md_router_test test/md_router_test.c -lm -lpthread && /tmp/md_router_test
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
/* The child's end of the router pair, kept open when the child closes the helper's descriptors. */
static int test_router_fd = -1;
static int test_router_connect(void) { return test_router_fd; }
#define md_router_connect test_router_connect

/* Fake QRTR behind the transport's system calls (a small qrtr_test.c): the name service lists the modem's DIAG command
 * server (instance 1, node 0, port 42), which echoes each command followed by "QR". */
#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <string.h>
#include <linux/qrtr.h>         /* test/host's */
struct fake_dgram { struct sockaddr_qrtr from; int n; unsigned char b[600]; };
static struct fake_dgram fake_q[8];
static int fake_qn, fake_fds = 5000;
static volatile int qrtr_asked;
static void fake_push(uint32_t node, uint32_t port, const void *p, int n) {
    struct fake_dgram *d = &fake_q[fake_qn++];
    memset(&d->from, 0, sizeof d->from);
    d->from.sq_family = AF_QIPCRTR;
    d->from.sq_node = node;
    d->from.sq_port = port;
    d->n = n;
    memcpy(d->b, p, (size_t)n);
}
static int made_up_socket(int family, int type, int protocol) { (void)family; (void)type; (void)protocol; return fake_fds++; }
static int made_up_getsockname(int fd, struct sockaddr *at, socklen_t *size) {
    (void)fd;
    struct sockaddr_qrtr *q = (struct sockaddr_qrtr *)at;
    memset(q, 0, sizeof *q);
    q->sq_family = AF_QIPCRTR;
    q->sq_node = 1;
    q->sq_port = 77;
    *size = sizeof *q;
    return 0;
}
static ssize_t made_up_sendto(int fd, const void *bytes, size_t n, int flags, const struct sockaddr *to, socklen_t size) {
    (void)fd; (void)flags; (void)size;
    const struct sockaddr_qrtr *q = (const struct sockaddr_qrtr *)to;
    if (q->sq_port == QRTR_PORT_CTRL) {
        struct qrtr_ctrl_pkt told;
        memset(&told, 0, sizeof told);
        told.cmd = QRTR_TYPE_NEW_SERVER;
        told.server.service = 4097;
        told.server.instance = 1;
        told.server.node = 0;
        told.server.port = 42;
        fake_push(1, QRTR_PORT_CTRL, &told, sizeof told);
        memset(&told.server, 0, sizeof told.server);
        fake_push(1, QRTR_PORT_CTRL, &told, sizeof told);
    } else if (q->sq_node == 0 && q->sq_port == 42) {
        unsigned char a[600];
        int len = (int)n + 2;
        a[0] = 0x7E; a[1] = 1; a[2] = (unsigned char)len; a[3] = (unsigned char)(len >> 8);
        memcpy(a + 4, bytes, n);
        a[4 + n] = 'Q'; a[5 + n] = 'R';
        a[4 + len] = 0x7E;
        fake_push(0, 42, a, 4 + len + 1);
        qrtr_asked++;
    }
    return (ssize_t)n;
}
static ssize_t made_up_recvfrom(int fd, void *into, size_t room, int flags, struct sockaddr *from, socklen_t *size) {
    (void)fd; (void)flags;
    if (!fake_qn) { errno = EAGAIN; return -1; }
    struct fake_dgram d = fake_q[0];
    memmove(fake_q, fake_q + 1, sizeof fake_q[0] * (size_t)--fake_qn);
    int n = d.n < (int)room ? d.n : (int)room;
    memcpy(into, d.b, (size_t)n);
    memcpy(from, &d.from, sizeof d.from);
    *size = sizeof d.from;
    return n;
}
static int made_up_poll(struct pollfd *waits, nfds_t count, int ms) {
    (void)count; (void)ms;
    waits[0].revents = fake_qn ? POLLIN : 0;
    return fake_qn ? 1 : 0;
}
static int made_up_close(int fd) { (void)fd; return 0; }
#define qrtr_socket made_up_socket
#define qrtr_getsockname made_up_getsockname
#define qrtr_sendto made_up_sendto
#define qrtr_recvfrom made_up_recvfrom
#define qrtr_poll made_up_poll
#define qrtr_close made_up_close

#define main helper_main
#include "../efira-diagd.c"
#undef main

#include <assert.h>

static int failed;
static void check(int ok, const char *what) {
    printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    failed |= !ok;
}

/* ── The fake router ── */
static int router = -1;                       /* its end of the pair */
static volatile int holder_pid;               /* the pid it reports as session holder (0: nobody) */
static volatile int switch_result;            /* its answer to the switch (0 or -errno) */
static volatile int asked_con_all, asked_md_pid, asked_deinit, switched_pid, switch_size, switch_mode, switch_devices;
static volatile int remote_mask = 1;          /* the remote processors it lists: one, the external modem (processor 1) */
static volatile int mask_equips;              /* the equipments of the log masks set, a bit each */
static volatile int mask_items, ranges_asked; /* the last such mask's length in codes; operation 1, answered 0x9E1 for 0xB */
static volatile int masks_on, masks_off, events_on, events_off, event_bits_asked, event_mask_bits;
static volatile int mask_has_2568, mask_has_2567, efs_seen, refused_seen, unanswered_seen;
static uint8_t event_mask[512];

static void send_raw(const void *p, size_t n) {
    ssize_t k = send(router, p, n, 0);
    assert(k == (ssize_t)n);
}

/* Sends a packet to the child as router data: [u32 0x20][u32 1][u32 length][HDLC frame]. */
static void send_packet(const uint8_t *p, int n) {
    static uint8_t m[12 + 2 * 1024 + 8];
    uint32_t h[3] = { 0x20, 1, 0 };
    int o = 12;
    uint16_t crc = hdlc_crc(p, n);
    for (int i = 0; i < n + 2; i++) {
        uint8_t b = i < n ? p[i] : (uint8_t)(i == n ? crc & 0xFF : crc >> 8);
        if (b == 0x7E || b == 0x7D) { m[o++] = 0x7D; m[o++] = b ^ 0x20; }
        else m[o++] = b;
    }
    m[o++] = 0x7E;
    h[2] = (uint32_t)(o - 12);
    memcpy(m, h, 12);
    send_raw(m, (size_t)o);
}

static void router_answer(uint32_t kind, const void *p, int n) {
    uint8_t m[64];
    memcpy(m, &kind, 4);
    memcpy(m + 4, p, (size_t)n);
    send_raw(m, (size_t)(4 + n));
}

/* Answers one unframed command from the child as a modem would. */
static volatile int refuse_masks;            /* refuse the log masks: [0x13][the request's first bytes] */
static volatile int silent;                  /* answer nothing */
static volatile int refuse_events;           /* refuse the event mask (0x82) */
static volatile int silent_events;           /* ignore event commands (0x60, 0x81, 0x82) */
static void command(const uint8_t *c, int n) {
    if (silent) return;
    if (silent_events && n >= 2 && c[0] == 0x60) { if (c[1]) events_on++; else events_off++; }
    if (silent_events && n >= 1 && (c[0] == 0x60 || c[0] == 0x81 || c[0] == 0x82)) return;
    if (refuse_events && n >= 6 && c[0] == 0x82) {
        uint8_t a[7] = { 0x13 };
        memcpy(a + 1, c, 6);
        send_packet(a, 7);
        return;
    }
    if (n >= 8 && c[0] == 0x73) {
        uint32_t op = le32(c + 4);
        if (op == 3) mask_equips |= 1 << (le32(c + 8) & 15);
        if (op == 3) mask_items = (int)le32(c + 12);
#ifdef MD_ROUTER_PARTS
        if (op == 1) {
            uint8_t r[12 + 64] = { 0x73, 0, 0, 0, 1 };
            r[12 + 4 * 0xB] = 0xE1; r[12 + 4 * 0xB + 1] = 9;
            ranges_asked++;
            send_packet(r, sizeof r);
            return;
        }
#endif
        if (op == 3) masks_on++;
        if (op == 0) masks_off++;
        uint8_t a[16] = { 0x73, 0, 0, 0 };
        memcpy(a + 4, c + 4, 4);
        if (refuse_masks && op == 3) {
            a[0] = 0x13;
            memcpy(a + 1, c, 8);
            send_packet(a, 9);
            return;
        }
        send_packet(a, 12);
    } else if (n >= 2 && c[0] == 0x60) {
        if (c[1]) events_on++; else events_off++;
        uint8_t a[3] = { 0x60, 0, 0 };
        send_packet(a, 3);
    } else if (n >= 1 && c[0] == 0x81) {
        event_bits_asked++;
        uint8_t a[6] = { 0x81, 0, 0, 0, 3000 & 0xFF, 3000 >> 8 };
        send_packet(a, 6);
    } else if (n >= 6 && c[0] == 0x82) {
        event_mask_bits = c[4] | c[5] << 8;
        memcpy(event_mask, c + 6, (size_t)(n - 6) < sizeof event_mask ? (size_t)(n - 6) : sizeof event_mask);
        mask_has_2568 = (event_mask[2568 / 8] >> (2568 % 8)) & 1;
        mask_has_2567 = (event_mask[2567 / 8] >> (2567 % 8)) & 1;
        send_packet(c, n);
    } else if (n >= 4 && c[0] == 0x4B && c[1] == 0x13) {
        efs_seen++;
        uint8_t a[12] = { 0x4B, 0x13, c[2], c[3], 0x11, 0x22, 0x33, 0x44 };
        send_packet(a, 8);
    } else if (n >= 1 && c[0] == 0x29) {
        refused_seen++;
        uint8_t a[4] = { 0x14, c[0], c[1], c[2] };
        send_packet(a, 4);
    } else if (n >= 1 && c[0] == 0x7C) {
        unanswered_seen++;                     /* no answer at all */
    }
}

/* Reads what the child writes: ioctl stand-ins and data (HDLC frames, possibly several per write). */
static void *router_main(void *arg) {
    (void)arg;
    static uint8_t m[8192], frame[4096];
    for (;;) {
        ssize_t k = recv(router, m, sizeof m, 0);
        if (k <= 0) return NULL;
        if (k < 4) continue;
        uint32_t word = le32(m);
        if (word == 40) {
            asked_con_all++;
            struct md_con_all all = { 0x7F, 1, 0 };
            router_answer(0x16000, &all, sizeof all);
        } else if (word == 41) {
            asked_md_pid++;
            struct md_query_pid q;
            memcpy(&q, m + 4, sizeof q);
            q.pid = holder_pid;
            router_answer(0x32000, &q, sizeof q);
        } else if (word == 7) {
            struct md_switch s;
            memcpy(&s, m + 4, sizeof s);
            switch_size = (int)k;
            switch_mode = (int)s.req_mode;
            switch_devices = (int)s.device_mask;
            switched_pid = (int)le32(m + 4 + 24);
            int32_t r = switch_result;
            router_answer(0x160000, &r, 4);
        } else if (word == 9) {
            asked_deinit++;
        } else if (word == 0x33) {
            uint16_t remote = (uint16_t)remote_mask;
            router_answer(0x10000, &remote, 2);
        } else if (word == 0x20) {
            int n = 0, esc = 0;
            /* A remote processor's session prefixes its frames with [i32 -processor]. */
            for (ssize_t i = switch_devices & 2 ? 8 : 4; i < k; i++) {
                uint8_t b = m[i];
                if (b == 0x7E) {
                    if (n >= 3 && hdlc_crc(frame, n - 2) == le16(frame + n - 2)) command(frame, n - 2);
                    n = 0;
                    continue;
                }
                if (esc) { b ^= 0x20; esc = 0; }
                else if (b == 0x7D) { esc = 1; continue; }
                if (n < (int)sizeof frame) frame[n++] = b;
            }
        }
    }
}

static int wait_until(volatile int *v, int at_least, int ms) {
    for (int t = 0; t < ms && *v < at_least; t += 10) usleep(10 * 1000);
    return *v >= at_least;
}

static int state_is(const char *prefix, int ms) {
    for (int t = 0; t <= ms; t += 10) {
        pthread_mutex_lock(&lock);
        int yes = !strncmp(md_state, prefix, strlen(prefix));
        pthread_mutex_unlock(&lock);
        if (yes) return 1;
        usleep(10 * 1000);
    }
    return 0;
}

/* Sends an event report of one event [id] with a 2-byte payload behind [sim]'s multi-SIM header:
 * [0x98 1 0 0][u32 sim][0x60][u16 length][u16 id and flags][u64 time][payload]. */
static void send_event(int sim, uint16_t id, uint8_t a, uint8_t b) {
    uint8_t ev[8 + 3 + 12];
    memset(ev, 0, sizeof ev);
    ev[0] = 0x98; ev[1] = 1;
    ev[4] = (uint8_t)sim;
    ev[8] = 0x60; ev[9] = 12;
    uint16_t w = (uint16_t)(id | 2 << 13);
    ev[11] = (uint8_t)w; ev[12] = (uint8_t)(w >> 8);
    ev[13] = 0x21;
    ev[21] = a; ev[22] = b;
    send_packet(ev, sizeof ev);
}

static int events_on_now(void) {
    pthread_mutex_lock(&lock);
    int on = md_events_on;
    pthread_mutex_unlock(&lock);
    return on;
}

/* Returns the signalling ring's newest entry if it is event [id] of [sim], else NULL; [seq] gets the ring count. */
static const struct l3 *kept_event(uint32_t *seq, int sim, uint16_t id) {
    pthread_mutex_lock(&lock);
    *seq = l3_seq;
    const struct l3 *e = l3_seq ? &l3_ring[(l3_seq - 1) % L3_RING] : NULL;
    int yes = e && e->code == DIAG_EVENT_CODE && e->sim == sim && e->len >= 2 && le16(e->data) == id;
    pthread_mutex_unlock(&lock);
    return yes ? e : NULL;
}

/* Sends a log of [code] behind [sim]'s multi-SIM header: [0x98 1 0 0][u32 sim][0x10 0][u16][log]. */
static void send_log(int sim, uint16_t code) {
    uint8_t p[8 + 4 + 12 + 8];
    int log = 12 + 8;
    memset(p, 0, sizeof p);
    p[0] = 0x98; p[1] = 1;
    p[4] = (uint8_t)sim;
    p[8] = 0x10;
    p[10] = (uint8_t)log;                  /* the command's length field */
    p[12] = (uint8_t)log;                  /* the log's: [u16 length][u16 code][u64 time][payload] */
    p[14] = (uint8_t)code;
    p[15] = (uint8_t)(code >> 8);
    send_packet(p, 12 + log);
}

#ifndef MD_ROUTER_PARTS          /* second_modem_test.c takes the fake router alone */
int main(void) {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, pair) == 0);
    router = pair[0];
    test_router_fd = md_keep_fd = pair[1];
    setenv("EFIRA_DIAG_MD_DEVICE", "router", 1);
    pthread_t t;
    assert(pthread_create(&t, NULL, router_main, NULL) == 0);
    signal(SIGPIPE, SIG_IGN);

    /* The helper as main() sets it up without a DCI client. */
    check(session_alone(NULL), "no DCI client: the session of its own is had (the router)");
    check(md_only && !qrtr.on, "md_only, not QRTR");
    md_want = DIAG_PROC_MSM;
    md_start(md_want);
    check(state_is("on", 3000), "the session is on");
    printf("     state: %s\n", md_state);
    check(!strcmp(md_dev, "router"), "md_dev says the router");
    check(asked_con_all == 1 && asked_md_pid == 1, "peripherals and the session's holder asked as requests 40 and 41");
    check(switch_size == 4 + 24 + 4 && switch_mode == MD_MEMORY_DEVICE_MODE && switch_devices == 1,
          "the switch: [7][the 24-byte struct][pid], memory-device mode, processor 0's bit");
    check(switched_pid == md_pid, "the switch carries the child's pid");
    check(masks_on > 0, "the log masks sent (0x73 operation 3)");
    check(wait_until(&event_mask_bits, 1, 2000) && events_on == 1 && event_bits_asked == 1, "the events: reporting on (0x60 1), their count asked (0x81)");
    check(event_mask_bits == 3000 && mask_has_2568 && !mask_has_2567, "the event mask: the modem's 3000 bits, EVENT_IDS' on, others off");

    /* Logs of both SIMs, a bare log, and an event report of two events, the second with its time cut to 2 bytes. */
    send_log(2, 0xB0C0);
    send_log(1, 0xB0C0);
    {
        uint8_t bare[4 + 12];
        memset(bare, 0, sizeof bare);
        bare[0] = 0x10; bare[2] = 12; bare[4] = 12; bare[6] = 0xC0; bare[7] = 0xB0;
        send_packet(bare, sizeof bare);
    }
    {
        /* [0x98 1 0 0][SIM 1][0x60][u16 length][2568 + 2 bytes, whole time][2569 + 1 byte, time cut] */
        uint8_t ev[8 + 3 + (2 + 8 + 2) + (2 + 2 + 1)];
        int o = 0;
        ev[o++] = 0x98; ev[o++] = 1; ev[o++] = 0; ev[o++] = 0;
        ev[o++] = 1; ev[o++] = 0; ev[o++] = 0; ev[o++] = 0;
        ev[o++] = 0x60; ev[o++] = (2 + 8 + 2) + (2 + 2 + 1); ev[o++] = 0;
        uint16_t w = 2568 | 2 << 13;
        ev[o++] = (uint8_t)w; ev[o++] = (uint8_t)(w >> 8);
        for (int b = 0; b < 8; b++) ev[o++] = (uint8_t)(0x11 * (b + 1));
        ev[o++] = 0xAB; ev[o++] = 0xCD;
        w = 2569 | 1 << 13 | 0x8000;
        ev[o++] = (uint8_t)w; ev[o++] = (uint8_t)(w >> 8);
        ev[o++] = 0x99; ev[o++] = 0x77;
        ev[o++] = 0x42;
        send_packet(ev, o);
    }
    usleep(300 * 1000);
    pthread_mutex_lock(&lock);
    long sim1 = md_subs[1], sim2 = md_subs[2], bare_logs = md_subs[0], events = md_events_in, unread = n_events_unread;
    pthread_mutex_unlock(&lock);
    check(sim1 == 1 && sim2 == 1 && bare_logs == 1, "logs: one of SIM 1, one of SIM 2, one bare");
    check(events == 2 && unread == 0, "the event report's two events handed over and read");
    printf("     md_subs %ld %ld %ld, events %ld, unread %ld\n", bare_logs, sim1, sim2, events, unread);
    {
        /* As DCI gives them: [u16 id and flags, cut bit cleared][u64 time][payload]; a cut time takes its upper
         * bytes from the previous full one. */
        pthread_mutex_lock(&lock);
        const struct head *first = &ev_heads[(ev_heads_n - 2) % HEADS], *second = &ev_heads[(ev_heads_n - 1) % HEADS];
        static const uint8_t one[12] = { 0x08, 0x4A, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0xAB, 0xCD };
        static const uint8_t two[11] = { 0x09, 0x2A, 0x99, 0x77, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x42 };
        int same = first->len == 12 && !memcmp(first->b, one, 12) && second->len == 11 && !memcmp(second->b, two, 11);
        pthread_mutex_unlock(&lock);
        check(same, "the events as DCI gives them: ids 2568 and 2569, the cut time made whole, their payloads");
    }

    /* A 0x98 header 4 bytes longer than v1's; a whole async log (0x9E) with a version word (SM8975); an encrypted one
     * (no version word, X105); a cut one. The first two decode as SIM 2, the others are only counted. */
    {
        uint8_t longer[8 + 4 + 4 + 20];
        memset(longer, 0, sizeof longer);
        longer[0] = 0x98; longer[1] = 2; longer[4] = 2;
        longer[8] = 0xA5; longer[9] = 0x5A; longer[10] = 1; longer[11] = 2;
        longer[12] = 0x10; longer[14] = 20; longer[16] = 20; longer[18] = 0x87; longer[19] = 0xB8;
        send_packet(longer, sizeof longer);
        static const uint8_t async_head[20] = { 0x9E, 1, 0xC8, 0, 2, 0, 0, 0, 1, 2, 0, 0, 0x46, 0x3D, 0x32, 0, 0, 0, 0, 0 };
        uint8_t async[20 + 12 + 8];
        memset(async, 0, sizeof async);
        memcpy(async, async_head, 20);
        async[20] = 20; async[22] = 0xDD; async[23] = 0xB8;      /* the log: 20 bytes, B8DD, version 2.3 */
        async[32] = 3; async[34] = 2;
        send_packet(async, sizeof async);
        uint8_t enc[20 + 12 + 8];
        memset(enc, 0, sizeof enc);
        memcpy(enc, async_head, 20);
        enc[20] = 20; enc[22] = 0xD8; enc[23] = 0xB8;            /* B8D8, payload start from an X105 */
        static const uint8_t cipher[8] = { 0x77, 0xAB, 0xB9, 0xE4, 0xEC, 0x63, 0x6E, 0xC5 };
        memcpy(enc + 32, cipher, 8);
        send_packet(enc, sizeof enc);
        uint8_t cut[20 + 20];
        memset(cut, 0, sizeof cut);
        memcpy(cut, async_head, 20);
        cut[20] = 0x76; cut[21] = 0x02; cut[22] = 0x42; cut[23] = 0xB8;   /* claims 630 bytes of B842, has 20 */
        send_packet(cut, sizeof cut);
    }
    usleep(300 * 1000);
    {
        pthread_mutex_lock(&lock);
        long sim2_now = md_subs[2];
        int b8dd = code_index(0xB8DD) >= 0 ? (int)raw_count[code_index(0xB8DD)] : -1;
        int b842 = code_index(0xB842) >= 0 ? (int)raw_count[code_index(0xB842)] : -1;
        int b8d8 = code_index(0xB8D8) >= 0 ? (int)raw_count[code_index(0xB8D8)] : -1;
        int shown = 0;
        for (uint32_t q = md_heads_n > MD_HEADS ? md_heads_n - MD_HEADS : 0; q < md_heads_n; q++)
            if (md_heads[q % MD_HEADS].len == 40 && md_heads[q % MD_HEADS].kept == 32 &&
                !memcmp(md_heads[q % MD_HEADS].b, "\x9e\x01\xc8\0\x02\0\0\0", 8)) shown = 1;
        pthread_mutex_unlock(&lock);
        check(sim2_now == 3, "a log behind a longer 0x98 header and an async log: both handed over, SIM 2");
        check(b8dd == 1 && b842 == 0 && b8d8 == 0, "the async log reached the readers as B8DD; the cut and the enciphered ones did not");
        check(shown, "the cut async log's head kept for the archive, with its length");
    }

    static const unsigned char efs[8] = { 0x4B, 0x13, 0x0C, 0x00, 1, 2, 3, 4 };
    int n = efs_cmd(efs, sizeof efs);
    check(n == 8 && !memcmp(efs_rsp, "\x4B\x13\x0C\x00\x11\x22\x33\x44", 8), "an EFS command answered through the session");
    static const unsigned char mode[3] = { 0x29, 5, 0 };
    n = efs_cmd(mode, sizeof mode);
    check(n == 4 && efs_rsp[0] == 0x14 && efs_rsp[1] == 0x29, "a refused command gives the refusal back");
    static const unsigned char nothing[1] = { 0x7C };
    long before = now_ms();
    n = efs_cmd(nothing, sizeof nothing);
    long took = now_ms() - before;
    check(n == -1 && took >= 1900 && took < 3500, "a command with no answer: -1 after the child's 2 s");
    printf("     no answer after %ld ms\n", took);
    n = efs_cmd(efs, sizeof efs);
    check(n == 8 && efs_seen == 2, "the next command still answered");

    /* Resubscribing: the child sends its masks again. */
    int masks_then = masks_on, events_then = events_on;
    check(subscribe_again() == 1, "subscribe_again: the session is told");
    check(wait_until(&events_on, events_then + 1, 2000) && masks_on > masks_then, "... and sends the log and event masks again");
    check(event_bits_asked == 1, "the event count is asked once a session");

    static char out[65536];
    write_stats(out, sizeof out, 1);
    check(strstr(out, "\"route\":\"md\",\"md_dev\":\"router\",") != NULL && strstr(out, "\"md_events\":2,\"md_cmds\":[4,3]") != NULL,
          "stats: route md, the router, 2 events, 4 commands of which 3 answered");
    printf("     %.200s\n", strstr(out, "\"route\""));

    /* Teardown: log masks off, event reports off, then request 9. */
    int off_then = masks_off;
    md_finish();
    check(state_is("off: stopped", 3000), "the session ended");
    check(masks_off > off_then && events_off == 1 && asked_deinit == 1, "on the way out: log masks off, events off, then 9");
    {
        /* Packet kinds seen in the session, counted as the archive lists them. */
        int longer = 0, whole = 0, cut = 0, enciphered = 0;
        pthread_mutex_lock(&lock);
        for (int i = 0; i < md_kinds_heard_n; i++) {
            const struct md_kind *k = &md_kinds_heard[i];
            if (k->wrapped && k->ext == 2 && k->more == 4 && k->command == 0x10) longer = (int)k->count;
            if (!k->wrapped && k->command == 0x9E && k->version == 1 && k->code == 0xB8DD && !k->cut) whole = (int)k->count;
            if (!k->wrapped && k->command == 0x9E && k->code == 0xB842 && k->cut == 1) cut = (int)k->count;
            if (!k->wrapped && k->command == 0x9E && k->code == 0xB8D8 && k->cut == 2) enciphered = (int)k->count;
        }
        pthread_mutex_unlock(&lock);
        check(longer == 1 && whole == 1 && cut == 1 && enciphered == 1,
              "the kinds counted at the end: the longer header, the async log, the cut one, the enciphered one");
        FILE *f = tmpfile();
        write_raws(fileno(f));
        static char raws[1 << 20];
        rewind(f);
        size_t got = fread(raws, 1, sizeof raws - 1, f);
        raws[got] = 0;
        fclose(f);
        const char *kinds = strstr(raws, "\"md_kinds\":{");
        check(kinds && strstr(kinds, "\"98.2+4 10\":1") && strstr(kinds, "\"- 9e.1 B8DD\":1") && strstr(kinds, "\"- 9e.1 B842 cut\":1") &&
              strstr(kinds, "\"- 9e.1 B8D8 enc\":1") &&
              strstr(kinds, "\"98.1 10\":"), "the raws list the kinds");
        if (kinds) printf("     %.160s\n", kinds);
    }
    check(md_cmd(efs, sizeof efs, efs_rsp, (int)sizeof efs_rsp) == -1, "no command without a session");

    /* Another process takes over the running session: the next resubscription gives it up without sending masks. */
    holder_pid = 0;
    md_start(md_want);
    check(state_is("on: processor 0", 3000), "a new session is on");
    usleep(100 * 1000);
    holder_pid = 777;
    int masks_then2 = masks_on, events_then2 = events_on, asked_then = asked_md_pid;
    subscribe_again();
    check(state_is("off: pid 777 took the session", 3000), "taken by another process: given up at the next telling");
    usleep(200 * 1000);
    check(asked_md_pid == asked_then + 1 && masks_on == masks_then2 && events_on == events_then2 && masks_off == off_then + 1,
          "... asked who holds it, and sent no masks, not even off");
    printf("     state: %s\n", md_state);
    usleep(200 * 1000);

    /* Another process holds the session: busy, no switch; commands go over QRTR meanwhile. */
    holder_pid = 4242;
    int switched_before = switch_size;
    switch_size = 0;
    md_start(md_want);
    check(state_is("busy: pid 4242", 3000), "a session held by another process: busy");
    check(switch_size == 0, "... and no switch asked");
    (void)switched_before;
    int efs_then = efs_seen;
    n = efs_cmd(efs, sizeof efs);
    check(n == 10 && !memcmp(efs_rsp, "\x4B\x13\x0C\x00\x01\x02\x03\x04QR", 10) && qrtr_asked == 1 && efs_seen == efs_then,
          "busy: a command goes over QRTR instead, not to the session");
    usleep(200 * 1000);

    /* The modem refuses the log masks: the session stays on and the state says so. */
    holder_pid = 0;
    refuse_masks = 1;
    md_start(md_want);
    check(state_is("on, the modem did not take the masks over the router", 3000), "refused log masks: said");
    printf("     state: %s\n", md_state);
    md_finish();
    check(state_is("off: stopped", 3000), "... and the session ends as any");
    refuse_masks = 0;

    /* No command answered: the session is useless and the helper is told. */
    pthread_mutex_lock(&lock);
    md_refused = 0;
    pthread_mutex_unlock(&lock);
    silent = 1;
    int deinit_then = asked_deinit;
    md_start(md_want);
    check(state_is("off: the session answered no command over the router", 5000), "a session that answers nothing: said");
    for (int t = 0; t < 100 && (!md_refused || asked_deinit == deinit_then); t++) usleep(10 * 1000);
    check(md_refused && asked_deinit == deinit_then + 1, "... the helper told (7), the session left with 9");
    silent = 0;
    pthread_mutex_lock(&lock);
    md_refused = 0;
    pthread_mutex_unlock(&lock);
    usleep(200 * 1000);

    /* An external modem beside DCI (X55 with a Snapdragon 865, whose DCI gives no events):
     * the session's events are kept with their SIM, the same modem's DCI ones dropped until the session goes silent. */
    pthread_mutex_lock(&lock);
    md_only = 0;
    pthread_mutex_unlock(&lock);
    {
        int on_then = events_on, off_then2 = events_off;
        event_mask_bits = 0;
        md_start(DIAG_PROC_MDM);
        check(state_is("on: processor 1", 3000), "beside DCI: an external modem's session on");
        check(switch_devices == 2 && md_ask_fd < 0, "... processor 1's bit switched, no pipe for commands");
        check(wait_until(&event_mask_bits, 1, 2000) && events_on == on_then + 1 && mask_has_2568,
              "... reporting on (0x60 1) and the event mask (0x82) sent there too");
        for (int t = 0; t < 100 && !events_on_now(); t++) usleep(10 * 1000);
        check(events_on_now(), "... the helper told the modem took the mask (9)");
        send_log(2, 0xB0C0);
        send_event(2, 2568, 0xAB, 0xCD);
        usleep(300 * 1000);
        uint32_t seq;
        const struct l3 *e = kept_event(&seq, 2, 2568);
        check(e && e->len == 4 && e->data[2] == 0xAB && e->data[3] == 0xCD, "the session's event kept, SIM 2 as its header says");
        /* The same event as the X55's DCI client gives it: no header, SIM 1. */
        uint8_t dci[12] = { (uint8_t)2568, (uint8_t)((2568 | 2 << 13) >> 8), 0x21, 0, 0, 0, 0, 0, 0, 0, 0xAB, 0xCD };
        long over_then = n_events_over;
        uint32_t before = seq;
        event_from(EXTERNAL, dci, sizeof dci);
        kept_event(&seq, 2, 2568);
        check(seq == before && n_events_over == over_then + 1, "the same modem's DCI event passed over while the session brings logs");
        event_from(SOC, dci, sizeof dci);
        check(kept_event(&seq, 1, 2568) && seq == before + 1, "... the SoC's DCI events kept: the session is not theirs");
        pthread_mutex_lock(&lock);
        md_last_ms = now_ms() - MD_LIVE_MS - 1;   /* the session goes silent */
        md_hold_until = 0;
        pthread_mutex_unlock(&lock);
        event_from(EXTERNAL, dci, sizeof dci);
        check(kept_event(&seq, 1, 2568) && seq == before + 2, "the session silent: the DCI event kept");
        {
            FILE *f = tmpfile();
            write_raws(fileno(f));
            static char raws[1 << 20];
            rewind(f);
            size_t got = fread(raws, 1, sizeof raws - 1, f);
            raws[got] = 0;
            fclose(f);
            const char *counts = strstr(raws, "\"counts\":{");
            check(counts && strstr(counts, "\"md_events_on\":true,\"events_over\":1}"), "the raws: the event mask taken, one DCI event passed over");
            if (counts) printf("     %.190s\n", counts);
        }
        md_finish();
        check(state_is("off: stopped", 3000), "the session ended");
        check(events_off == off_then2 + 1 && !events_on_now(), "... event reports off on the way out, the helper's mark gone");
    }
    /* A modem that refuses the event mask: the session keeps its logs, events come from DCI. */
    refuse_events = 1;
    {
        md_start(DIAG_PROC_MDM);
        check(state_is("on: processor 1", 3000), "beside DCI, event mask refused: the session is on");
        usleep(200 * 1000);
        check(!events_on_now(), "... the helper told the mask was not taken");
        uint32_t seq, before;
        send_log(2, 0xB0C0);               /* a signalling log: also kept in the ring */
        usleep(200 * 1000);
        kept_event(&before, 0, 0);
        send_event(2, 2569, 1, 2);
        usleep(300 * 1000);
        uint8_t dci[12] = { (uint8_t)2569, (uint8_t)((2569 | 2 << 13) >> 8), 0x21, 0, 0, 0, 0, 0, 0, 0, 1, 2 };
        event_from(EXTERNAL, dci, sizeof dci);
        check(kept_event(&seq, 1, 2569) && seq == before + 1, "... the session's event not kept, the DCI one kept: once");
        md_finish();
        check(state_is("off: stopped", 3000), "... and the session ends as any");
    }
    refuse_events = 0;
    /* A modem that ignores event commands: beside DCI the session stays, and no event command is sent at teardown. */
    silent_events = 1;
    {
        int off_then3 = events_off, deinit_then2 = asked_deinit;
        md_start(DIAG_PROC_MDM);
        check(state_is("on: processor 1", 5000), "beside DCI, events unanswered: the session is on all the same");
        check(!events_on_now() && !md_refused, "... no event mask taken, nothing refused");
        md_finish();
        check(state_is("off: stopped", 3000) && events_off == off_then3 && asked_deinit == deinit_then2 + 1,
              "... and on the way out no event reports switched off, 9 sent");
    }
    silent_events = 0;
    pthread_mutex_lock(&lock);
    md_only = 1;
    pthread_mutex_unlock(&lock);

    /* The router refuses the switch: the errno is reported and the helper falls back to commands over QRTR. */
    holder_pid = 0;
    switch_result = -13;
    md_start(md_want);
    check(state_is("off: switch to MD mode over the router: Permission denied", 3000), "a refused switch: its errno said");
    printf("     state: %s\n", md_state);
    usleep(100 * 1000);
    check(md_refused, "... the helper told (7)");
    session_refused();
    check(!md_only && qrtr.on && md_want == -1 && !md_refused, "... commands alone over QRTR from then on, no session tried");
    {
        int pair2[2];
        assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair2) == 0);
        say_stats(pair2[0], "{\"cmd\":\"stats\",\"sim\":1}");
        char line[2048];
        ssize_t got = read(pair2[1], line, sizeof line - 1);
        line[got > 0 ? got : 0] = 0;
        check(strstr(line, "\"no_logs\":\"the modem's own session: off: switch to MD mode over the router: Permission denied\",\"retry\":true") != NULL,
              "stats: no logs, the session's refusal said, a fresh helper may try again");
        printf("     %.170s\n", line);
        close(pair2[0]);
        close(pair2[1]);
    }
    int qrtr_then = qrtr_asked;
    n = efs_cmd(efs, sizeof efs);
    check(n == 10 && qrtr_asked == qrtr_then + 1, "... and a command goes over QRTR");

    printf(failed ? "FAILED\n" : "all passed\n");
    return failed;
}
#endif
