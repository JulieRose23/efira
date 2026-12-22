/*
 * efira-qmid — the Efira app's root helper for a Qualcomm modem's QMI services. GPL-3.0, like the app.
 *
 *   efira-qmid -uid <app uid> [-name <abstract socket name>]
 *   efira-qmid -ask '<request>' [-ask '<request>' …]     from a root shell: the answers go to the terminal
 *
 * A Qualcomm modem answers QMI requests on QRTR sockets (AF_QIPCRTR; on kernels without QRTR, the older IPC router's
 * AF_MSM_IPC), which only root and the phone's radio processes may open. This helper is only a gateway: it finds a
 * service, keeps clients of it open, passes on the app's messages and returns the modem's answers byte for byte.
 * Meaning (which values request what, how an answer reads) is the app's business (modem/qc): the helper builds no
 * message and reads nothing beyond the header and the outcome every answer starts with.
 *
 * The app asks over an abstract socket, one JSON line each way, only from its own uid (SO_PEERCRED):
 *
 *   {"cmd":"version"}  → {"ok":true,"version":"1"}
 *
 *   {"cmd":"qmi","svc":3,"chan":1,"open":["0045:01010000"],"send":["004d","0043:…"],"ms":3000,"ind":2000,"write":true}
 *     svc    the service number (3 is NAS, the network service).
 *     chan   which of the helper's clients of that service, 0 to 7 (default 0). A client is opened the first time
 *            its service and number are named and kept from then on; "open" messages are sent on it then, once,
 *            before anything else (binding the client to a SIM, or registering for indications). Each must be
 *            accepted by the modem, or refused as a no-op; otherwise the client is closed again and the request
 *            fails: a client that only seems bound would answer for the wrong SIM.
 *     send   the messages, in order: four hex digits of the message number, then optionally a colon and its values
 *            (TLVs) in hex.
 *     renew  the opening messages are resent when last accepted this many ms ago or more: a restarted modem forgets
 *            its clients' bindings and need not show it otherwise.
 *     ms     how long each answer is waited for (default 3000), opening messages' too.
 *     ind    after each answer, how long to wait for an indication of the same message; the modem's long jobs
 *            answer at once and send their results that way.
 *     close  the client is closed after the request (one used for this request alone).
 *     write  the request may hold messages that change something in the modem. Without it only messages this file
 *            lists as reads go out, so a read can never write, whatever it is handed; a message in neither list
 *            never goes out. UIM's APDU message goes out only with a command that reads (may_send).
 *   → {"ok":true,"got":[{"rx":"02…","ms":12},{"rx":"02…","ind":"04…","ms":140},{"err":"timeout"},…]}
 *     one entry per message, in send order: the answer as it came ("rx", the whole message with its header), or why
 *     there is none: "timeout", "send" (the socket would not take it), "refused" (not in the helper's lists).
 *     A client that answers nothing is closed and a fresh one opened for the next message (after a modem restart its
 *     services are at other ports).
 *   → {"ok":false,"error":"…"} when nothing was sent: no such service, or a client that could not be opened or bound.
 *
 *   {"cmd":"close","svc":36,"chan":0}  → {"ok":true}   closes that client, if any.
 *
 *   {"cmd":"later","svc":3,"open":[…],"send":"0021:…","ms":300000,"write":true}  → {"ok":true,"id":7}
 *     One message whose answer takes minutes (a network scan), sent on a client of its own; the helper keeps
 *     answering other requests meanwhile.
 *   {"cmd":"taken","id":7}  → {"ok":true,"state":"waiting","ms":4100}
 *                           → {"ok":true,"state":"done","ms":61250,"rx":"02…"}   (also "timeout", and "gone" for
 *                              an id the helper does not hold)
 *   {"cmd":"drop","id":7}   → {"ok":true}   closes that client; the modem abandons what it was doing for it.
 *
 * A phone whose modem has no QMI network service is not a Qualcomm one: the helper says so and does not start, which
 * is how the app finds out (it then reads the modem another way). With nobody connected for 15 minutes the helper
 * exits.
 */
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#ifdef EFIRA_HOST_TEST
/* Host build (modemd/test): the test supplies the modem behind these. */
struct sockaddr_qrtr { unsigned short sq_family; uint32_t sq_node; uint32_t sq_port; };
struct qrtr_ctrl_pkt { uint32_t cmd; struct { uint32_t service, instance, node, port; } server; };
#define AF_QIPCRTR 42
#define QRTR_PORT_CTRL 0xfffffffeu
#define QRTR_TYPE_NEW_SERVER 4
#define QRTR_TYPE_NEW_LOOKUP 10
int modem_socket(void);
int modem_close(int fd);
int modem_self(int fd, struct sockaddr_qrtr *self);
ssize_t modem_send(int fd, const void *p, size_t n, const struct sockaddr_qrtr *to);
ssize_t modem_recv(int fd, void *p, size_t n, int wait_ms);
int64_t modem_clock(void);
#define legacy 0
#define legacy_lookup(fd, service, where) 0
#else
#include <linux/qrtr.h>
#endif

#define VERSION "7"

/* Longest message either way: the most a QRTR datagram holds. */
#define MESSAGE_MAX 65536
#define LINE_MAX_IN (MESSAGE_MAX * 2 + 4096)
#define CHANNELS 8
#define CLIENTS 32
#define LATER 4
#define SENDS 64
#define DEFAULT_WAIT_MS 3000
#define LONGEST_WAIT_MS 600000
#define IDLE_EXIT_MS (15 * 60000)
#define STARTUP_WAIT_MS 6000

/* A QMI message header: kind, transaction, message number, length of the values. */
#define HEADER 7
#define KIND_REQUEST 0
#define KIND_ANSWER 2
#define KIND_INDICATION 4

/* The outcome TLV every answer carries: type 0x02, a result (0 done) and an error. */
#define OUTCOME 0x02
#define ERROR_NO_EFFECT 26

/*
 * What may go out. A read queries the modem and changes at most the client it comes on (which SIM it speaks for, what
 * it is notified of); a write changes what the modem does. A message in neither list is never sent. The numbers are
 * the services' own; modem/qc in the app says what each is for.
 */
typedef struct {
    uint8_t service;
    uint16_t message;
} Message;

#define NAS 0x03
#define DMS 0x02
#define UIM 0x0B
#define SAR 0x11
#define IMSA 0x21
#define PDC 0x24

static const Message READS[] = {
    /* NAS: which SIM the client speaks for; the periodic queries of a SIM's cells. */
    { NAS, 0x0045 }, { NAS, 0x004D }, { NAS, 0x004F }, { NAS, 0x0043 }, { NAS, 0x0031 }, { NAS, 0x00D2 }, { NAS, 0x00AC },
    /* NAS: what the modem is restricted to (selection preference, cell locks), and its switch settings. */
    { NAS, 0x0034 }, { NAS, 0x00D7 }, { NAS, 0x010F }, { NAS, 0x00B5 }, { NAS, 0x00E8 }, { NAS, 0x0119 }, { NAS, 0x010C },
    { NAS, 0x014C }, { NAS, 0x0159 }, { NAS, 0x0139 },
    /* DMS: the modem itself: capabilities, maker, model, revision, operating mode, bands, software. */
    { DMS, 0x0020 }, { DMS, 0x0021 }, { DMS, 0x0022 }, { DMS, 0x0023 }, { DMS, 0x002D }, { DMS, 0x0045 }, { DMS, 0x0051 },
    /* UIM: a SIM file, a record of one, the card's answer to reset; a logical channel to a card application opened
     * (0x0042, older modems 0x003F) and closed (0x003F), for the APDU below. */
    { UIM, 0x0020 }, { UIM, 0x0021 }, { UIM, 0x0041 }, { UIM, 0x0042 }, { UIM, 0x003F },
    /* SAR: the state the phone set. */
    { SAR, 0x0002 },
    /* IMSA: which SIM the client speaks for, the IMS registration and its services. */
    { IMSA, 0x0033 }, { IMSA, 0x0020 }, { IMSA, 0x0021 },
    /* PDC: indications; the carrier configurations available, the one in use, each one's details, the default. */
    { PDC, 0x0020 }, { PDC, 0x0022 }, { PDC, 0x0024 }, { PDC, 0x0028 }, { PDC, 0x0029 }, { PDC, 0x002A },
};

static const Message WRITES[] = {
    /* NAS: selection preference (technologies, bands, network), cell locks, network scan, attach. */
    { NAS, 0x0033 }, { NAS, 0x00D8 }, { NAS, 0x010E }, { NAS, 0x0021 }, { NAS, 0x0023 },
    /* NAS: a GSM cell barred for a time. */
    { NAS, 0x00BE },
    /* NAS: NR barred on a network for a while, LTE detach, lifting the bar. */
    { NAS, 0x00DE }, { NAS, 0x005D }, { NAS, 0x00E0 },
    /* NAS: the modem's switches, and the LTE carrier combination filter. */
    { NAS, 0x00B0 }, { NAS, 0x00B4 }, { NAS, 0x00E7 }, { NAS, 0x0118 }, { NAS, 0x010B }, { NAS, 0x014B }, { NAS, 0x0158 }, { NAS, 0x0138 },
    /* PDC: releasing a carrier configuration, selecting one, activating it. */
    { PDC, 0x0023 }, { PDC, 0x0027 }, { PDC, 0x002B },
    /* DMS: operating mode: low power briefly, for a cell lock an older modem refuses with the radio on. */
    { DMS, 0x002E },
};

static int listed(const Message *list, size_t count, uint32_t service, uint16_t message) {
    for (size_t i = 0; i < count; i++) {
        if (list[i].service == service && list[i].message == message) return 1;
    }
    return 0;
}

static int is_read(uint32_t service, uint16_t message) { return listed(READS, sizeof READS / sizeof *READS, service, message); }
static int is_write(uint32_t service, uint16_t message) { return listed(WRITES, sizeof WRITES / sizeof *WRITES, service, message); }

/* ── time ─────────────────────────────────────────────────────────────────────────────────────────────────────────── */

static int64_t mono_ms(void) {
#ifdef EFIRA_HOST_TEST
    return modem_clock();
#else
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
#endif
}

/* ── the modem's side: QRTR, or the older IPC router ──────────────────────────────────────────────────────────────── */

#ifndef EFIRA_HOST_TEST
/* Where the kernel has no QRTR (mainline before 4.7; Qualcomm's 4.4 and 4.9 trees), QMI goes through Qualcomm's older
 * IPC router: the same datagrams, with its own addresses and a lookup ioctl (the kernel's linux/msm_ipc.h). */
#define AF_MSM_IPC 27
#define MSM_IPC_ADDR_ID 2 /* an address made of a node and a port */
struct sockaddr_msm { unsigned short family; struct { unsigned char type; uint32_t node, port; } id; unsigned char pad; };
/* The kernel sizes this ioctl by its socket address (20 bytes), not by the lookup arguments it takes. */
#define IPC_ROUTER_IOCTL_LOOKUP_SERVER _IOWR(0xC3, 2, struct sockaddr_msm)
static int legacy;

static int modem_socket(void) {
    int fd = legacy ? -1 : socket(AF_QIPCRTR, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0 && (legacy || errno == EAFNOSUPPORT)) {
        legacy = 1;
        fd = socket(AF_MSM_IPC, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    }
    return fd;
}

/* The same choice as find_service's, from the router's list (the kernel's server_lookup_args). Instance and mask 0
 * match every instance of the service. */
static int legacy_lookup(int fd, uint32_t service, struct sockaddr_qrtr *where) {
    struct { uint32_t service, instance; int room, found; uint32_t mask; struct { uint32_t node, port, service, instance; } srv[8]; } a;
    memset(&a, 0, sizeof a);
    a.service = service;
    a.room = 8;
    if (ioctl(fd, IPC_ROUTER_IOCTL_LOOKUP_SERVER, &a) < 0) return 0;
    int found = 0;
    for (int i = 0; i < a.found && i < 8; i++) {
        int own = (a.srv[i].instance >> 8) == 0;
        if (!a.srv[i].port || found == 2 || (found && !own)) continue;
        memset(where, 0, sizeof *where);
        where->sq_family = AF_QIPCRTR;
        where->sq_node = a.srv[i].node;
        where->sq_port = a.srv[i].port;
        found = own ? 2 : 1;
    }
    return found;
}

static int modem_close(int fd) { return close(fd); }

static int modem_self(int fd, struct sockaddr_qrtr *self) {
    socklen_t n = sizeof *self;
    if (legacy) return memset(self, 0, sizeof *self), 0;
    return getsockname(fd, (struct sockaddr *)self, &n);
}

static ssize_t modem_send(int fd, const void *p, size_t n, const struct sockaddr_qrtr *to) {
    struct sockaddr_msm m = { AF_MSM_IPC, { MSM_IPC_ADDR_ID, to->sq_node, to->sq_port }, 0 };
    if (legacy) return sendto(fd, p, n, 0, (const struct sockaddr *)&m, sizeof m);
    /* No flags: a QRTR socket takes none but MSG_DONTWAIT and refuses the send otherwise. */
    return sendto(fd, p, n, 0, (const struct sockaddr *)to, sizeof *to);
}

/* One datagram, waited for at most wait_ms; 0 when none came, -1 when the socket is unusable. */
static ssize_t modem_recv(int fd, void *p, size_t n, int wait_ms) {
    struct pollfd pf = { fd, POLLIN, 0 };
    int ready = poll(&pf, 1, wait_ms < 0 ? 0 : wait_ms);
    if (ready == 0 || (ready < 0 && errno == EINTR)) return 0;
    if (ready < 0) return -1;
    ssize_t got = recv(fd, p, n, MSG_DONTWAIT);
    if (got < 0) return errno == EAGAIN || errno == EINTR ? 0 : -1;
    return got == 0 ? -1 : got;
}
#endif

/* QMI numbers are little-endian, whatever their width. */
static uint32_t le(const uint8_t *p, int bytes) {
    uint32_t value = 0;
    while (bytes-- > 0) value = value << 8 | p[bytes];
    return value;
}

static void put_le(uint8_t *p, uint32_t value, int bytes) {
    for (int i = 0; i < bytes; i++, value >>= 8) p[i] = (uint8_t)value;
}

static uint16_t le16(const uint8_t *p) { return (uint16_t)le(p, 2); }
static void put16(uint8_t *p, uint16_t v) { put_le(p, v, 2); }

/*
 * Finds a service: the phone's QRTR name service is asked for all its servers and answers one packet each, then an
 * empty one; the IPC router lists them in answer to an ioctl (legacy_lookup). A server's instance holds the service
 * version in its low byte and, above it, which of several it is: a phone with two modems has two of each service,
 * and instance 0 (the phone's own modem) is taken whatever its version; without one, the first listed. 0 when there
 * is none.
 */
static int find_service(uint32_t service, struct sockaddr_qrtr *where) {
    int fd = modem_socket();
    if (fd < 0) return 0;
    struct sockaddr_qrtr self;
    memset(&self, 0, sizeof self);
    int found = 0;
    if (legacy) found = legacy_lookup(fd, service, where);
    else if (modem_self(fd, &self) == 0) {
        struct sockaddr_qrtr names = self;
        names.sq_port = QRTR_PORT_CTRL;
        struct qrtr_ctrl_pkt ask;
        memset(&ask, 0, sizeof ask);
        ask.cmd = QRTR_TYPE_NEW_LOOKUP;
        ask.server.service = service;
        if (modem_send(fd, &ask, sizeof ask, &names) == (ssize_t)sizeof ask) {
            int64_t until = mono_ms() + 1000;
            for (;;) {
                struct qrtr_ctrl_pkt told;
                int64_t left = until - mono_ms();
                if (left <= 0) break;
                ssize_t got = modem_recv(fd, &told, sizeof told, (int)left);
                if (got < 0) break;
                if (got < (ssize_t)sizeof told || told.cmd != QRTR_TYPE_NEW_SERVER) continue;
                if (!told.server.service && !told.server.instance && !told.server.node && !told.server.port) break;
                int first_of_its_kind = (told.server.instance >> 8) == 0;
                if (told.server.service != service || !told.server.port || found == 2 || (found && !first_of_its_kind)) continue;
                memset(where, 0, sizeof *where);
                where->sq_family = AF_QIPCRTR;
                where->sq_node = told.server.node;
                where->sq_port = told.server.port;
                found = first_of_its_kind ? 2 : 1;
            }
        }
    }
    modem_close(fd);
    return found != 0;
}

/* A client of a service: its own socket, which the modem tells apart by its address. */
typedef struct {
    int fd; /* -1: not open */
    uint32_t service;
    int chan; /* 0…CHANNELS-1; -1 for a client that waits for one late answer */
    struct sockaddr_qrtr where;
    uint16_t transaction;
    int64_t opened_at; /* when its opening messages were last accepted */
} Client;

static Client clients[CLIENTS];

static void client_close(Client *c) {
    if (c->fd >= 0) modem_close(c->fd);
    c->fd = -1;
}

static Client *client_slot(void) {
    for (int i = 0; i < CLIENTS; i++) {
        if (clients[i].fd < 0) return &clients[i];
    }
    return NULL;
}

static Client *client_find(uint32_t service, int chan) {
    for (int i = 0; i < CLIENTS; i++) {
        if (clients[i].fd >= 0 && clients[i].service == service && clients[i].chan == chan) return &clients[i];
    }
    return NULL;
}

static Client *client_open(uint32_t service, int chan, const char **why) {
    Client *c = client_slot();
    if (!c) {
        *why = "too many clients";
        return NULL;
    }
    if (!find_service(service, &c->where)) {
        *why = "the modem has no such service";
        return NULL;
    }
    c->fd = modem_socket();
    if (c->fd < 0) {
        *why = "no socket to the modem";
        return NULL;
    }
    c->service = service;
    c->chan = chan;
    c->transaction = 0;
    return c;
}

/* Sends a message; 0 when the socket would not take it. */
static int client_send(Client *c, uint16_t message, const uint8_t *values, int n) {
    static uint8_t out[MESSAGE_MAX];
    if (n < 0 || n > MESSAGE_MAX - HEADER) return 0;
    if (++c->transaction == 0) c->transaction = 1;
    out[0] = KIND_REQUEST;
    put16(out + 1, c->transaction);
    put16(out + 3, message);
    put16(out + 5, (uint16_t)n);
    if (n) memcpy(out + HEADER, values, (size_t)n);
    return modem_send(c->fd, out, (size_t)(HEADER + n), &c->where) == HEADER + n;
}

/* An answer's outcome: 0 done, else the modem's error; -1 for an answer without one. */
static int outcome(const uint8_t *answer, int n) {
    int at = HEADER;
    while (at + 3 <= n) {
        int length = le16(answer + at + 1);
        if (at + 3 + length > n) break;
        if (answer[at] == OUTCOME && length == 4) return le16(answer + at + 3) == 0 ? 0 : le16(answer + at + 5);
        at += 3 + length;
    }
    return -1;
}

/*
 * Discards anything unread in the client's socket (an answer to an abandoned message, an indication nobody waited
 * for), so what follows the next send belongs to it.
 */
static void client_drain(Client *c) {
    static uint8_t in[MESSAGE_MAX];
    while (modem_recv(c->fd, in, sizeof in, 0) > 0) {
    }
}

/* What came for a message: its answer, and an indication of the same message when requested. */
typedef struct {
    uint8_t answer[MESSAGE_MAX];
    int answer_n;
    uint8_t indication[MESSAGE_MAX];
    int indication_n;
} Got;

/*
 * Reads the client's socket until the answer to its last message arrives (and, with ind_ms, an indication of that
 * message, which may come before or after the answer). Anything else (an answer to an abandoned earlier message,
 * indications of other messages) is skipped. 1 with the answer, 0 without (timed out), -1 when the socket broke.
 */
static int client_await(Client *c, uint16_t message, int wait_ms, int ind_ms, Got *got) {
    static uint8_t in[MESSAGE_MAX];
    int64_t until = mono_ms() + wait_ms;
    got->answer_n = 0;
    got->indication_n = 0;
    for (;;) {
        if (got->answer_n && (!ind_ms || got->indication_n)) return 1;
        int64_t left = until - mono_ms();
        if (left <= 0) return got->answer_n ? 1 : 0;
        ssize_t n = modem_recv(c->fd, in, sizeof in, (int)left);
        if (n < 0) return got->answer_n ? 1 : -1;
        if (n < HEADER || le16(in + 5) != n - HEADER || le16(in + 3) != message) continue;
        if (in[0] == KIND_ANSWER && le16(in + 1) == c->transaction && !got->answer_n) {
            memcpy(got->answer, in, (size_t)n);
            got->answer_n = (int)n;
            /* A refused request reports nothing more. */
            if (outcome(in, (int)n) != 0) return 1;
            /* The indication's wait counts from the answer. */
            if (ind_ms) until = mono_ms() + ind_ms;
        } else if (in[0] == KIND_INDICATION && ind_ms) {
            memcpy(got->indication, in, (size_t)n);
            got->indication_n = (int)n;
        }
    }
}

/* ── the app's side: lines of JSON ────────────────────────────────────────────────────────────────────────────────── */

typedef struct {
    char *text;
    size_t len, cap;
} Out;

static void out_add(Out *o, const char *s, size_t n) {
    if (o->len + n + 1 > o->cap) {
        size_t cap = o->cap ? o->cap * 2 : 4096;
        while (cap < o->len + n + 1) cap *= 2;
        char *grown = realloc(o->text, cap);
        if (!grown) return;
        o->text = grown;
        o->cap = cap;
    }
    memcpy(o->text + o->len, s, n);
    o->len += n;
    o->text[o->len] = 0;
}

static void out_str(Out *o, const char *s) { out_add(o, s, strlen(s)); }

static void out_num(Out *o, long long v) {
    char b[32];
    out_add(o, b, (size_t)snprintf(b, sizeof b, "%lld", v));
}

static void out_hex(Out *o, const uint8_t *p, int n) {
    static const char digits[] = "0123456789abcdef";
    char b[512];
    int k = 0;
    for (int i = 0; i < n; i++) {
        b[k++] = digits[p[i] >> 4];
        b[k++] = digits[p[i] & 15];
        if (k == sizeof b) {
            out_add(o, b, (size_t)k);
            k = 0;
        }
    }
    out_add(o, b, (size_t)k);
}

/* Where a key's value starts in a request (past the colon); NULL when the key is absent. */
static const char *value_of(const char *line, const char *key) {
    char quoted[40];
    snprintf(quoted, sizeof quoted, "\"%s\"", key);
    const char *at = line;
    while ((at = strstr(at, quoted))) {
        const char *p = at + strlen(quoted);
        while (*p == ' ') p++;
        if (*p == ':') {
            p++;
            while (*p == ' ') p++;
            return p;
        }
        at = p;
    }
    return NULL;
}

static long number_of(const char *line, const char *key, long otherwise) {
    const char *p = value_of(line, key);
    if (!p || ((*p < '0' || *p > '9') && *p != '-')) return otherwise;
    return strtol(p, NULL, 10);
}

static int flag_of(const char *line, const char *key) {
    const char *p = value_of(line, key);
    return p && !strncmp(p, "true", 4);
}

static int word_is(const char *line, const char *key, const char *word) {
    const char *p = value_of(line, key);
    size_t n = strlen(word);
    return p && *p == '"' && !strncmp(p + 1, word, n) && p[1 + n] == '"';
}

/* A hex digit's value, either case; -1 for anything else. */
static int hex_digit(char ch) {
    static const char digits[] = "0123456789abcdef";
    if (ch >= 'A' && ch <= 'F') ch = (char)(ch - 'A' + 'a');
    const char *at = ch ? strchr(digits, ch) : NULL;
    return at ? (int)(at - digits) : -1;
}

/* A message as the app writes it: "MMMM" or "MMMM:<hex>". */
typedef struct {
    uint16_t message;
    const char *hex; /* the values' digits, not terminated */
    int bytes;
} Send;

/* Parses one "MMMM[:hex]" string at the quote p points to; returns its end past the closing quote, or NULL. */
static const char *send_read(const char *p, Send *s) {
    if (*p != '"') return NULL;
    p++;
    int message = 0;
    for (int i = 0; i < 4; i++) {
        int d = hex_digit(p[i]);
        if (d < 0) return NULL;
        message = message * 16 + d;
    }
    p += 4;
    s->message = (uint16_t)message;
    s->hex = p;
    s->bytes = 0;
    if (*p == ':') {
        s->hex = ++p;
        int digits = 0;
        while (hex_digit(p[digits]) >= 0) digits++;
        if (digits % 2) return NULL;
        s->bytes = digits / 2;
        p += digits;
    }
    return *p == '"' ? p + 1 : NULL;
}

/* Parses an array of strings: their count (at most max), -1 when the value is not such an array; 0 without the key. */
static int sends_of(const char *line, const char *key, Send *list, int max) {
    const char *p = value_of(line, key);
    if (!p) return 0;
    if (*p != '[') return -1;
    p++;
    int count = 0;
    for (;;) {
        while (*p == ' ' || *p == ',') p++;
        if (*p == ']') return count;
        if (count == max) return -1;
        p = send_read(p, &list[count]);
        if (!p) return -1;
        count++;
    }
}

static int send_values(const Send *s, uint8_t *out) {
    for (int i = 0; i < s->bytes; i++) out[i] = (uint8_t)(hex_digit(s->hex[2 * i]) << 4 | hex_digit(s->hex[2 * i + 1]));
    return s->bytes;
}

static void fail(Out *o, const char *why) {
    out_str(o, "{\"ok\":false,\"error\":\"");
    out_str(o, why);
    out_str(o, "\"}\n");
}

/*
 * Sends a client's opening messages, each of which must be accepted, or refused as a no-op (the modem still knows the
 * client, bound as asked). 0 when one was not; the client is then closed.
 */
static int client_ready(Client *c, const Send *open, int opens, int wait_ms) {
    static uint8_t values[MESSAGE_MAX];
    static Got got;
    for (int i = 0; i < opens; i++) {
        int n = send_values(&open[i], values);
        int result = -1;
        if (client_send(c, open[i].message, values, n) && client_await(c, open[i].message, wait_ms, 0, &got) == 1) {
            result = outcome(got.answer, got.answer_n);
        }
        if (result != 0 && result != ERROR_NO_EFFECT) {
            client_close(c);
            return 0;
        }
    }
    c->opened_at = mono_ms();
    return 1;
}

/*
 * The client a request names, opened and readied if new, and readied again when that was renew_ms ago or more: a
 * restarted modem may come back on the same port with every client forgotten, and nothing tells the client; one bound
 * to SIM 2 would keep answering, for SIM 1.
 */
static Client *client_for(uint32_t service, int chan, const Send *open, int opens, int renew_ms, int wait_ms, const char **why) {
    Client *c = chan >= 0 ? client_find(service, chan) : NULL;
    if (c && (renew_ms <= 0 || !opens || mono_ms() - c->opened_at < renew_ms)) return c;
    if (!c) c = client_open(service, chan, why);
    if (!c) return NULL;
    if (!client_ready(c, open, opens, wait_ms)) {
        *why = "the modem did not take the client's opening message";
        return NULL;
    }
    return c;
}

/*
 * UIM's APDU message (0x003B) hands a command to the card itself, so it is in neither list: it goes out, with or without
 * «write», only carrying one of the two commands that read: GET IDENTITY (TS 31.102 §7.5.2: INS 78, P1 00, P2 01 SUCI or
 * 02 SUCI 5G NSWO, no data, Le) and GET RESPONSE (ISO 7816-4: INS C0, P1 P2 00, Le) for the rest of its answer. The
 * command is TLV 0x02: a 16-bit length, then the APDU.
 */
#define UIM_APDU 0x003B

static int apdu_reads(const uint8_t *v, int n) {
    for (int o = 0; o + 3 <= n;) {
        int length = v[o + 1] | v[o + 2] << 8;
        if (o + 3 + length > n) return 0;
        if (v[o] == 0x02) {
            const uint8_t *a = v + o + 3;
            if (length != 2 + 5 || (a[0] | a[1] << 8) != 5) return 0;
            int ins = a[3], p1 = a[4], p2 = a[5];
            return (ins == 0x78 && p1 == 0 && (p2 == 1 || p2 == 2)) || (ins == 0xC0 && p1 == 0 && p2 == 0);
        }
        o += 3 + length;
    }
    return 0;
}

/* Whether a request may send this message; opening messages are reads by nature and checked against the reads list. */
static int may_send(uint32_t service, const Send *s, int write) {
    if (service == UIM && s->message == UIM_APDU) {
        static uint8_t values[MESSAGE_MAX];
        return apdu_reads(values, send_values(s, values));
    }
    return is_read(service, s->message) || (write && is_write(service, s->message));
}

static int wait_of(const char *line, const char *key, int otherwise) {
    long ms = number_of(line, key, otherwise);
    if (ms < 0) ms = 0;
    if (ms > LONGEST_WAIT_MS) ms = LONGEST_WAIT_MS;
    return (int)ms;
}

static void qmi(const char *line, Out *o) {
    static Send open[SENDS], send[SENDS];
    static uint8_t values[MESSAGE_MAX];
    static Got got;
    long service = number_of(line, "svc", -1);
    long chan = number_of(line, "chan", 0);
    int write = flag_of(line, "write");
    int opens = sends_of(line, "open", open, SENDS);
    int sends = sends_of(line, "send", send, SENDS);
    int wait_ms = wait_of(line, "ms", DEFAULT_WAIT_MS);
    int ind_ms = wait_of(line, "ind", 0);
    int renew_ms = wait_of(line, "renew", 0);
    if (service < 0 || service > 0xFFFF || chan < 0 || chan >= CHANNELS || opens < 0 || sends < 0) return fail(o, "bad request");
    for (int i = 0; i < opens; i++) {
        if (!is_read((uint32_t)service, open[i].message)) return fail(o, "an opening message that is not a read");
    }
    const char *why = "";
    Client *c = client_for((uint32_t)service, (int)chan, open, opens, renew_ms, wait_ms, &why);
    if (!c) return fail(o, why);
    int answered = 0;
    out_str(o, "{\"ok\":true,\"got\":[");
    for (int i = 0; i < sends; i++) {
        if (i) out_str(o, ",");
        if (!may_send((uint32_t)service, &send[i], write)) {
            out_str(o, "{\"err\":\"refused\"}");
            continue;
        }
        /* A client lost midway (the modem restarted under it) is reopened for the remaining messages. */
        if (!c) c = client_for((uint32_t)service, (int)chan, open, opens, 0, wait_ms, &why);
        if (!c) {
            out_str(o, "{\"err\":\"send\"}");
            continue;
        }
        int64_t began = mono_ms();
        int n = send_values(&send[i], values);
        client_drain(c);
        int came = client_send(c, send[i].message, values, n) ? client_await(c, send[i].message, wait_ms, ind_ms, &got) : -2;
        if (came != 1) {
            out_str(o, came == 0 ? "{\"err\":\"timeout\"}" : "{\"err\":\"send\"}");
            /*
             * A socket that takes nothing, or broke, is useless. So is a client that has answered nothing in this
             * request: after a restart the modem's services are at other ports, and nothing else says so; the next
             * message opens a fresh one. One that did answer and is now merely slow is kept.
             */
            if (came != 0 || !answered) {
                client_close(c);
                c = NULL;
            }
            continue;
        }
        answered++;
        out_str(o, "{\"rx\":\"");
        out_hex(o, got.answer, got.answer_n);
        if (got.indication_n) {
            out_str(o, "\",\"ind\":\"");
            out_hex(o, got.indication, got.indication_n);
        }
        out_str(o, "\",\"ms\":");
        out_num(o, mono_ms() - began);
        out_str(o, "}");
    }
    out_str(o, "]}\n");
    if (c && flag_of(line, "close")) client_close(c);
}

/* A message with a late answer: its client, when it was sent, its time limit, and the answer once it arrives. */
typedef struct {
    int id; /* 0: free */
    Client *client;
    uint16_t message;
    int64_t began, until, ended;
    uint8_t *answer;
    int answer_n;
} Later;

static Later later[LATER];
static int later_ids;

static Later *later_find(int id) {
    for (int i = 0; i < LATER; i++) {
        if (id > 0 && later[i].id == id) return &later[i];
    }
    return NULL;
}

static void later_drop(Later *l) {
    if (l->client) client_close(l->client);
    free(l->answer);
    memset(l, 0, sizeof *l);
}

/* Collects what arrived for the late messages; called whenever the helper is not busy with a request. */
static void later_turn(void) {
    static uint8_t in[MESSAGE_MAX];
    for (int i = 0; i < LATER; i++) {
        Later *l = &later[i];
        if (!l->id || !l->client) continue;
        for (;;) {
            ssize_t n = modem_recv(l->client->fd, in, sizeof in, 0);
            if (n == 0) break;
            int answer = n >= HEADER && in[0] == KIND_ANSWER && le16(in + 3) == l->message && le16(in + 1) == l->client->transaction && le16(in + 5) == n - HEADER;
            if (n > 0 && !answer) continue;
            if (answer && (l->answer = malloc((size_t)n))) {
                memcpy(l->answer, in, (size_t)n);
                l->answer_n = (int)n;
            }
            l->ended = mono_ms();
            client_close(l->client);
            l->client = NULL;
            break;
        }
        if (l->client && mono_ms() >= l->until) {
            l->ended = mono_ms();
            client_close(l->client);
            l->client = NULL;
        }
    }
}

static void later_start(const char *line, Out *o) {
    static Send open[SENDS];
    static uint8_t values[MESSAGE_MAX];
    Send send;
    long service = number_of(line, "svc", -1);
    int opens = sends_of(line, "open", open, SENDS);
    const char *p = value_of(line, "send");
    if (service < 0 || service > 0xFFFF || opens < 0 || !p || !send_read(p, &send)) return fail(o, "bad request");
    for (int i = 0; i < opens; i++) {
        if (!is_read((uint32_t)service, open[i].message)) return fail(o, "an opening message that is not a read");
    }
    if (!may_send((uint32_t)service, &send, flag_of(line, "write"))) return fail(o, "refused");
    Later *l = NULL;
    for (int i = 0; i < LATER && !l; i++) {
        if (!later[i].id) l = &later[i];
    }
    if (!l) return fail(o, "too many late answers waited for");
    const char *why = "";
    Client *c = client_for((uint32_t)service, -1, open, opens, 0, DEFAULT_WAIT_MS, &why);
    if (!c) return fail(o, why);
    if (!client_send(c, send.message, values, send_values(&send, values))) {
        client_close(c);
        return fail(o, "send");
    }
    l->id = ++later_ids;
    l->client = c;
    l->message = send.message;
    l->began = mono_ms();
    l->until = l->began + wait_of(line, "ms", LONGEST_WAIT_MS);
    out_str(o, "{\"ok\":true,\"id\":");
    out_num(o, l->id);
    out_str(o, "}\n");
}

static void later_taken(const char *line, Out *o) {
    later_turn();
    Later *l = later_find((int)number_of(line, "id", 0));
    if (!l) {
        out_str(o, "{\"ok\":true,\"state\":\"gone\"}\n");
        return;
    }
    out_str(o, "{\"ok\":true,\"state\":\"");
    out_str(o, l->client ? "waiting" : l->answer ? "done" : "timeout");
    out_str(o, "\",\"ms\":");
    out_num(o, (l->client ? mono_ms() : l->ended) - l->began);
    if (!l->client && l->answer) {
        out_str(o, ",\"rx\":\"");
        out_hex(o, l->answer, l->answer_n);
        out_str(o, "\"");
    }
    out_str(o, "}\n");
    /* Once an answer, or the word that there is none, is handed over, the entry is done. */
    if (!l->client) later_drop(l);
}

static void answer(const char *line, Out *o) {
    if (word_is(line, "cmd", "version")) {
        out_str(o, "{\"ok\":true,\"version\":\"" VERSION "\"}\n");
    } else if (word_is(line, "cmd", "qmi")) {
        qmi(line, o);
    } else if (word_is(line, "cmd", "close")) {
        long service = number_of(line, "svc", -1);
        Client *c = service >= 0 ? client_find((uint32_t)service, (int)number_of(line, "chan", 0)) : NULL;
        if (c) client_close(c);
        out_str(o, "{\"ok\":true}\n");
    } else if (word_is(line, "cmd", "later")) {
        later_start(line, o);
    } else if (word_is(line, "cmd", "taken")) {
        later_taken(line, o);
    } else if (word_is(line, "cmd", "drop")) {
        Later *l = later_find((int)number_of(line, "id", 0));
        if (l) later_drop(l);
        out_str(o, "{\"ok\":true}\n");
    } else {
        fail(o, "unknown command");
    }
}

#ifndef EFIRA_HOST_TEST

#include "efira_socket.h"

/* One app connection: its partial next line. */
typedef struct {
    int fd; /* -1: free */
    char *line;
    size_t len;
} Caller;

#define CALLERS 4
static Caller callers[CALLERS];
static volatile sig_atomic_t quit;

static void on_signal(int number) {
    (void)number;
    quit = 1;
}

static void caller_close(Caller *c) {
    close(c->fd);
    free(c->line);
    c->fd = -1;
    c->line = NULL;
    c->len = 0;
}

int main(int argc, char **argv) {
    const char *uid = helper_option(argc, argv, "-uid"), *named = helper_option(argc, argv, "-name");
    long app_uid = uid ? strtol(uid, NULL, 10) : -1;
    const char *name = named ? named : "efira_qmi";
    for (int i = 0; i < CLIENTS; i++) clients[i].fd = -1;
    /* From a root shell: each "-ask" request is answered on the terminal, then the helper exits. */
    for (int i = 1; i + 1 < argc; i++) {
        if (strcmp(argv[i], "-ask")) continue;
        Out said = { NULL, 0, 0 };
        answer(argv[++i], &said);
        if (said.text) fputs(said.text, stdout);
        free(said.text);
        app_uid = -2;
    }
    if (app_uid == -2) return 0;
    if (app_uid < 0) {
        fprintf(stderr, "usage: efira-qmid -uid <app uid> [-name <socket>]\n       efira-qmid -ask '<request>' …\n");
        return 2;
    }
    /* A modem that is just starting registers its services a moment later: retry for a few seconds before giving up. */
    struct sockaddr_qrtr network;
    int there = 0;
    for (int64_t until = mono_ms() + STARTUP_WAIT_MS; !(there = find_service(NAS, &network)) && mono_ms() < until;) usleep(300000);
    if (!there) {
        fprintf(stderr, "no QMI network service: not a Qualcomm modem, or neither QRTR nor the IPC router is within reach\n");
        return 3;
    }
    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, SIG_IGN);

    int server = helper_listen(name, 4);
    if (server < 0) {
        fprintf(stderr, "socket @%s: %s\n", name, strerror(errno));
        return 1;
    }
    for (int i = 0; i < CALLERS; i++) callers[i].fd = -1;

    Out out = { NULL, 0, 0 };
    int64_t alone_since = mono_ms();
    while (!quit) {
        struct pollfd pf[1 + CALLERS + LATER];
        Caller *who[1 + CALLERS];
        int np = 0, callers_now = 0;
        pf[np].fd = server;
        pf[np++].events = POLLIN;
        for (int i = 0; i < CALLERS; i++) {
            if (callers[i].fd < 0) continue;
            who[np] = &callers[i];
            pf[np].fd = callers[i].fd;
            pf[np++].events = POLLIN;
            callers_now++;
        }
        int first_later = np;
        for (int i = 0; i < LATER; i++) {
            if (!later[i].id || !later[i].client) continue;
            pf[np].fd = later[i].client->fd;
            pf[np++].events = POLLIN;
        }
        if (callers_now) alone_since = mono_ms();
        else if (mono_ms() - alone_since > IDLE_EXIT_MS) break;
        if (poll(pf, (nfds_t)np, 1000) < 0 && errno != EINTR) break;
        later_turn();

        if (pf[0].revents & POLLIN) {
            /* The app's or root's; one more than there is room for is turned away. */
            int fd = helper_accept(server, app_uid);
            Caller *seat = NULL;
            for (Caller *c = callers; c < callers + CALLERS && !seat; c++) if (c->fd < 0) seat = c;
            if (fd >= 0 && seat) *seat = (Caller){ .fd = fd };
            else if (fd >= 0) close(fd);
        }
        for (int k = 1; k < first_later; k++) {
            if (!(pf[k].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            Caller *c = who[k];
            char buf[16384];
            ssize_t got = recv(c->fd, buf, sizeof buf, MSG_DONTWAIT);
            if (got == 0 || (got < 0 && errno != EAGAIN && errno != EINTR)) {
                caller_close(c);
                continue;
            }
            if (got < 0) continue;
            if (c->len + (size_t)got > LINE_MAX_IN) {
                caller_close(c);
                continue;
            }
            char *grown = realloc(c->line, c->len + (size_t)got + 1);
            if (!grown) {
                caller_close(c);
                continue;
            }
            c->line = grown;
            memcpy(c->line + c->len, buf, (size_t)got);
            c->len += (size_t)got;
            c->line[c->len] = 0;
            char *end;
            while (c->fd >= 0 && (end = memchr(c->line, '\n', c->len))) {
                *end = 0;
                out.len = 0;
                answer(c->line, &out);
                size_t used = (size_t)(end - c->line) + 1;
                memmove(c->line, end + 1, c->len - used + 1);
                c->len -= used;
                if (helper_send(c->fd, out.text, out.len) < 0) caller_close(c);
            }
        }
    }
    for (int i = 0; i < CLIENTS; i++) client_close(&clients[i]);
    return 0;
}
#endif
