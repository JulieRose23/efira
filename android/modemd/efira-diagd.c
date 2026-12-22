/*
 * efira-diagd — reads a Qualcomm modem's diagnostic logs for the app. It runs as root, started by the app, and exits
 * when nobody has asked it anything for a while.
 *
 *   efira-diagd -uid <app uid> [-name <socket name>] [-md <processor>|off]
 *
 * Logs come from the vendor's libdiag.so over its Diag Consumer Interface: the helper registers as one more consumer
 * and subscribes to the log codes it reads. It takes no logging session and changes nobody else's masks, so other
 * diagnostic tools and the USB port keep working. (Exception: an external modem, whose logs name their SIM, and whose
 * events arrive at all, only in memory-device mode: diag_md.h.)
 *
 * Where the library gives no DCI client (no library, one that does not open, or one that cannot reach the modem),
 * the helper takes the modem's memory-device session itself, over the kernel's /dev/diag or the vendor's diag-router
 * socket where the kernel has no DIAG driver (diag_md.h); logs, events and commands all go through it. Without
 * either, while the modem serves DIAG over QRTR it carries on with commands alone (diag_qrtr.h), reads no log, and
 * says so in its "stats".
 *
 * Logs are handled by kind:
 *   - physical-layer logs are decoded here into per-carrier sums (diag_lte.h, diag_nr.h, diag_wcdma.h, diag_gsm.h,
 *     diag_nbiot.h; per-version layouts in diag_layouts.h), a call's RTP packets into its streams, RTCP into the round
 *     trip and RoHC packets into the header rate (diag_ims.h), all handed over as one JSON line per "stats"
 *     (diag_stats.h); the window is the time since the SIM's last "stats";
 *   - signalling, random access and capability logs are kept as they came (diag_keep.h) and handed over raw: the app
 *     names and decodes them without root;
 *   - while the app requests it, every log and event also goes into the raw stream as it came, with the modem asked
 *     for more of them (diag_raw.h).
 *
 * The app talks to it over an abstract Unix socket, one JSON object per line each way; only the app's uid and root
 * may connect, and a new connection replaces the last. Commands are matched by their quoted name anywhere in the
 * line: stats, l3, combos, raw, raws, diag, subscribe, the modem's files and modes (diag_modem.h), stop; any other
 * line is answered with the version.
 *
 * libdiag pitfalls: its calls return 1001 for success, and a client must be unsubscribed and its callbacks drained
 * before it is released.
 */
#include <android/dlext.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/system_properties.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <time.h>

#include "efira_socket.h"

/* The app checks the version and replaces a helper of another build with its own. */
#define HELPER_VERSION "efira-135"
/* The socket name; "-name <abstract name>" overrides it, so two helper builds can run on one phone. */
static const char *socket_name = "efira_diag";
#define WATCHDOG_MS 15000             /* the app asks about once a second; after this much silence the helper exits */

/* ── libdiag ───────────────────────────────────────────────────────────────────────────────────────────────── */

/* Its constants: the processors a modem may be on, the modem among a processor's peripherals, and "done". */
#define DIAG_PROC_MSM 0               /* the SoC itself */
#define DIAG_PROC_MDM 1               /* an external modem: the X55 beside a Snapdragon 865 */
#define DIAG_CON_MPSS (1 << 1)
#define DCI_NO_ERROR 1001

/* What the kernel's DCI side counts for a client (libdiag's diag_dci_health_stats). */
struct dci_health { int dropped_logs, dropped_events, received_logs, received_events, reset_status; };

/* The library's calls. The first six are required; the rest are used where the library has them. */
static struct {
    int (*init)(void *);
    int (*deinit)(void);
    int (*client_open)(int *client, uint16_t *peripherals, int processor, void *signal_number);
    int (*client_close)(int *client);
    int (*callbacks)(int client, void (*log)(unsigned char *, int), void (*event)(unsigned char *, int));
    int (*logs)(int client, int on, uint16_t *codes, int count);
    int (*header)(int client, int version);                  /* 1: every log names its SIM */
    int (*events)(int client, int on, int *ids, int count);
    int (*peripherals)(int processor, uint16_t *mask);       /* which of them support DCI */
    int (*remote)(uint16_t *mask);                           /* whether there is a remote processor */
    int (*health)(int client, struct dci_health *into, int processor);
} diag;

/* A modem whose logs are read, through its own DCI client. A phone has one or the other, and briefly at the start may
 * have both open (diag_start); beside an X50 both stay (diag_second.h). */
struct source {
    int processor;          /* where libdiag says it is */
    int client;             /* the client's handle, while [open] */
    int open;
    int events;             /* its event reports are requested along with its logs */
};
enum { SOC, EXTERNAL, SOURCES };
static struct source sources[SOURCES] = { [SOC] = { .processor = DIAG_PROC_MSM }, [EXTERNAL] = { .processor = DIAG_PROC_MDM } };

/* Requested log codes, ascending ("raws" lists them in this order). Physical-layer logs are decoded here; signalling,
 * random access, capability and combination logs are kept as they came for the app (diag_keep.h); the layer counters
 * give throughput by layer. */
static uint16_t CODES[] = {
    /* CDMA2000 1xRTT and 1xEV-DO: OTA signalling, FER, power control, EV-DO air link / power / state / pilots / debug,
     * 1x active set and Srch TNG searcher/demod subpackets */
    0x1004, 0x1005, 0x1006, 0x1007, 0x1008, 0x100E, 0x102C, 0x1068, 0x1069, 0x1076,
    0x1077, 0x1078, 0x1079, 0x107C, 0x107E, 0x108B, 0x1093, 0x1183, 0x119B, 0x119D,
    /* IMS: RoHC compressed and decompressed packets, every RTP and RTCP packet of a call (diag_ims.h), SIP messages,
     * CGPS positioning TX/RX (LPP / SUPL ULP), RTP loss and voice service headers (speech bytes stripped in raw_keep). */
    0x1361, 0x1362, 0x1386, 0x1387,
    /* GNSS RF hardware status: names the transceiver (the app reads it from "raw") */
    0x147E,
    0x1568, 0x1569, 0x156A, 0x156E, 0x1914, 0x1915,
    /* WCDMA: cell reselection, power control, PRACH, BLER, RRC state and cell id, RRC signalling, RLC AM, RACH,
     * AGC, PN search, active set, HSDPA, HSUPA */
    0x4005, 0x4023, 0x410D, 0x4116, 0x4125, 0x4127, 0x412F, 0x4138, 0x414A, 0x4160, 0x4176, 0x4179, 0x41AC,
    0x421C, 0x4222, 0x4342, 0x4344, 0x4345,
    /* GSM: burst metrics, TxLev and TA, speech frames, TX burst metrics, RR signalling/cell info/DSC, the dedicated channel, RLT, SACCH, C1/C2 */
    0x506C, 0x5076, 0x5079, 0x5088, 0x512F, 0x5134, 0x5135, 0x5138, 0x5139, 0x513A, 0x51FC,
    /* GPRS: MAC and SM/GMM signalling, the air interface, power control, TBFs, bursts and blocks by timeslot */
    0x5202, 0x520A, 0x5226, 0x5228, 0x5229, 0x522A, 0x522B, 0x5230, 0x5231, 0x5234, 0x5245, 0x5246,
    0x5247, 0x5248, 0x5249, 0x524D, 0x524E, 0x524F, 0x5250, 0x5251, 0x5252, 0x5253,
    /* the same for a dual-SIM modem's second GSM stack, 0xA00 higher (dsds_twin) */
    0x5A6C, 0x5A76, 0x5A79, 0x5A88, 0x5B2F, 0x5B34, 0x5B35, 0x5B38, 0x5B39, 0x5B3A, 0x5BFC, 0x5C26, 0x5C28,
    0x5C29, 0x5C2A, 0x5C2B, 0x5C30, 0x5C31, 0x5C34, 0x5C45, 0x5C46, 0x5C47, 0x5C48,
    0x5C49, 0x5C4D, 0x5C4E, 0x5C4F, 0x5C50, 0x5C51, 0x5C52, 0x5C53,
    /* UMTS: signalling and vocoder frame headers (speech stripped in raw_keep) */
    0x713A, 0x7143, 0x7144,
    /* its second-stack twin */
    0x7B3A,
    /* LTE above the physical layer: MAC random access, RLC and PDCP counters, RRC, combinations, NAS */
    0xB061, 0xB062, 0xB087, 0xB097, 0xB0A4, 0xB0B4, 0xB0C0, 0xB0C1, 0xB0CD, 0xB0E0,
    0xB0E1, 0xB0E2, 0xB0E3, 0xB0EA, 0xB0EB, 0xB0EC, 0xB0ED, 0xB0EE,
    /* LTE physical layer: cell search, demapper, PDSCH, PUSCH and its power, the uplink's common configuration, random
     * access, CSF, measurements, carriers */
    0xB115, 0xB126, 0xB139, 0xB14D, 0xB14E, 0xB164, 0xB167, 0xB168, 0xB169, 0xB16A,
    0xB16D, 0xB16E, 0xB173, 0xB179, 0xB184, 0xB193,
    /* NB-IoT (Cat-NB1/NB2): random access, NPDCCH DCI, NPUSCH TX, NPDSCH stat, system info, reselection, measurements, NPBCH */
    0xB240, 0xB241, 0xB242, 0xB243, 0xB244, 0xB245, 0xB246, 0xB24B, 0xB24C, 0xB24D,
    0xB24E, 0xB250,
    /* NR: NAS, RRC, combinations, PDCP and RLC counters, MAC, random access, the physical layer */
    0xB800, 0xB801, 0xB80A, 0xB80B, 0xB821, 0xB823, 0xB825, 0xB826, 0xB842, 0xB84D,
    0xB860, 0xB868, 0xB883, 0xB884, 0xB885, 0xB887, 0xB889, 0xB88A, 0xB890, 0xB891,
    0xB8A7, 0xB8D2, 0xB8D8, 0xB8DD,
    /* NR measurements */
    0xB96A, 0xB975, 0xB97F,
};
#define NCODES ((int)(sizeof CODES / sizeof CODES[0]))

/* Everything the callbacks and the answers share is behind this one lock. */
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static int sim_tags = 0;                /* libdiag granted the header naming each log's SIM */
static long n_logs = 0;                 /* logs given to the readers since start */
static long heard_ms;                   /* when the last log or event of any SIM came; initially the start time */
static int tags_seen;                   /* a log came with the header naming its SIM: from then on only such logs and
                                         * events count for heard_ms (decode_locked) */
static const char *lib_route = "default";   /* how libdiag was opened: "default" or "sphal" */
static volatile int draining;           /* the helper is exiting: callbacks do nothing */
static char logs_off[200];              /* why no log is read, when none is: the first obstacle in libdiag */
static int logs_never;                  /* ...and another helper start could not change it */
static volatile sig_atomic_t ending;    /* a signal or the app's "stop" asked the helper to exit */

/* Clock for all ages and windows: monotonic, unaffected by setting the phone's time. */
static long now_ms(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (long)now.tv_sec * 1000 + (long)(now.tv_nsec / 1000000);
}

static int write_all(int fd, const char *s, size_t n);
static void decode_locked(int sub, int tagged, const uint8_t *ptr, int len);
static void unwrap_1ffb(int sub, const uint8_t *p, int n);
static void stream_keep(int kind, int sim_number, const uint8_t *p, int n);   /* diag_raw.h */
static void stream_resubscribe(const struct source *s, int on);

/* Reports an obstacle to reading the modem's logs, like everything a helper that cannot start prints for the app, and
 * keeps the first one (logs_off): what follows stems from it. */
__attribute__((format(printf, 1, 2)))
static void logs_failed(const char *format, ...) {
    char said[sizeof logs_off];
    va_list args;
    va_start(args, format);
    vsnprintf(said, sizeof said, format, args);
    va_end(args);
    fprintf(stderr, "%s\n", said);
    if (logs_off[0]) return;
    /* It goes into "stats" inside quotes. */
    for (char *c = said; *c; c++) if (*c == '"' || *c == '\\' || (unsigned char)*c < 0x20) *c = '\'';
    memcpy(logs_off, said, sizeof said);
}

#include "diag_read.h"
#include "diag_layouts.h"
#include "layer_stats.h"   /* the RLC and PDCP statistics logs, version by version */
#include "diag_model.h"
#include "diag_ims.h"     /* a call's RTP, RTCP and RoHC */

static long dci_logs[2][2];          /* per DCI client: logs without, with the subscription header */
static long n_events, n_events_unread;  /* event reports received; of them, ones of unknown shape */
static long n_events_over;              /* DCI's skipped: the memory-device session brings them (diag_md.h) */

/* First bytes of the newest DCI packets per client, of the MD stream's first packet of each kind (diag_md.h) and of
 * the newest events, for the debug archive. */
#define HEADS 4
#define MD_HEADS 16
#define HEAD_BYTES 32
struct head { int len, kept; uint8_t b[HEAD_BYTES]; };
static struct head dci_heads[2][HEADS], md_heads[MD_HEADS], ev_heads[HEADS];
static uint32_t dci_heads_n[2], md_heads_n, ev_heads_n;

static void head_keep(struct head *ring, int size, uint32_t *count, const uint8_t *p, int n) {
    struct head *h = &ring[(*count)++ % (uint32_t)size];
    h->len = n;
    h->kept = n < HEAD_BYTES ? n : HEAD_BYTES;
    memcpy(h->b, p, (size_t)h->kept);
}

/* Whether the modem has joined the kernel's DIAG driver at all (modem_probe, below). [probe_said]: libdiag's answer to
 * the probe command per file system subsystem (0x13, 0x3E; 0 not sent); [probe_dci]: modem_on for the SoC's and the
 * external processor (1 listed, 0 not, -1 unknown). Written and read on the main thread only. */
enum { MODEM_UNKNOWN, MODEM_JOINED, MODEM_ABSENT };
static int modem_diag = MODEM_UNKNOWN;
static int probe_said[2], probe_dci[2] = { -1, -1 };
static long probe_ms, n_probes;      /* when the last probe went (0: none yet), and how many */

/* "joined" once any log came, whatever the probe said. Called with the lock held (n_logs). */
static const char *modem_diag_word(void) {
    return n_logs > 0 || modem_diag == MODEM_JOINED ? "joined" : modem_diag == MODEM_ABSENT ? "absent" : "unknown";
}

/* The DIAG servers on QRTR (service 4097) at the last debug archive: instance, node, port each; -1 when the name
 * service could not be asked. Filled by "raws" (say_raws) for write_raws. */
#define LISTED_MOST 48
static uint32_t raws_listed[LISTED_MOST][3];
static int raws_listed_n = -1;

static size_t sip_cap_raws_json(char *out, size_t cap);
static int sip_cap_is_active(void);

#include "diag_md.h"       /* an external modem, read in memory-device mode */
#include "diag_keep.h"     /* the logs handed over as they came */
#include "sip_cap.h"       /* userspace IMS SIP capture (AF_PACKET + NETLINK_XFRM) */
#include "diag_lte.h"
#include "diag_nr.h"

static struct sip_cap sip_cap;
static pthread_mutex_t sip_lock = PTHREAD_MUTEX_INITIALIZER;
static int modem_sip_seen;          /* 0x156E came from the modem itself: drop packet-captured SIP */
static int sip_only;                /* no DIAG or QRTR, staying alive for userspace SIP capture alone */
static int sip_wake[2] = { -1, -1 };
static pthread_t sip_tid;
static int sip_thread_on;

static int sip_cap_is_active(void) {
    pthread_mutex_lock(&sip_lock);
    int on = sip_cap.active;
    pthread_mutex_unlock(&sip_lock);
    return on;
}

static size_t sip_cap_raws_json(char *out, size_t cap) {
    pthread_mutex_lock(&sip_lock);
    size_t n = sip_cap_put_json(&sip_cap, out, cap);
    pthread_mutex_unlock(&sip_lock);
    return n;
}

static void sip_on_msg(int uplink, const uint8_t *msg, int len) {
    uint8_t pkt[L3_MAX];
    int kept = len > L3_MAX - 16 ? L3_MAX - 16 : len;
    memset(pkt, 0, 16);
    pkt[0] = 1;
    pkt[1] = (uint8_t)(uplink ? 1 : 0);
    pkt[4] = pkt[6] = (uint8_t)(kept & 0xff);
    pkt[5] = pkt[7] = (uint8_t)((kept >> 8) & 0xff);
    memcpy(pkt + 16, msg, (size_t)kept);
    pthread_mutex_lock(&lock);
    if (!draining && !modem_sip_seen) l3_keep(0x156E, 1, pkt, 16 + kept);
    pthread_mutex_unlock(&lock);
}

#ifdef __linux__
static void *sip_cap_loop(void *arg) {
    (void)arg;
    prctl(PR_SET_NAME, "efira-diagd-sip", 0, 0, 0);
    for (;;) {
        struct pollfd pf[3];
        int np = 0, pkt_i = -1, xfrm_i = -1;
        pf[np++] = (struct pollfd){ .fd = sip_wake[0], .events = POLLIN };
        if (sip_cap.pkt_fd >= 0) { pkt_i = np; pf[np++] = (struct pollfd){ .fd = sip_cap.pkt_fd, .events = POLLIN }; }
        if (sip_cap.xfrm_fd >= 0) { xfrm_i = np; pf[np++] = (struct pollfd){ .fd = sip_cap.xfrm_fd, .events = POLLIN }; }
        if (poll(pf, (nfds_t)np, -1) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pf[0].revents & (POLLIN | POLLHUP | POLLERR)) break;
        pthread_mutex_lock(&sip_lock);
        sip_cap_ready(&sip_cap, pkt_i >= 0 ? pf[pkt_i].revents : 0, xfrm_i >= 0 ? pf[xfrm_i].revents : 0);
        pthread_mutex_unlock(&sip_lock);
    }
    return NULL;
}

static int sip_cap_start(void) {
    pthread_mutex_lock(&sip_lock);
    int ok = sip_cap_open(&sip_cap, sip_on_msg);
    pthread_mutex_unlock(&sip_lock);
    if (!ok) return 0;
    if (pipe2(sip_wake, O_NONBLOCK | O_CLOEXEC) < 0) {
        pthread_mutex_lock(&sip_lock);
        sip_cap_close(&sip_cap);
        pthread_mutex_unlock(&sip_lock);
        return 0;
    }
    if (pthread_create(&sip_tid, NULL, sip_cap_loop, NULL) != 0) {
        close(sip_wake[0]); close(sip_wake[1]);
        sip_wake[0] = sip_wake[1] = -1;
        pthread_mutex_lock(&sip_lock);
        sip_cap_close(&sip_cap);
        pthread_mutex_unlock(&sip_lock);
        return 0;
    }
    sip_thread_on = 1;
    return 1;
}

static void sip_cap_stop(void) {
    if (sip_thread_on) {
        char b = 1;
        if (write(sip_wake[1], &b, 1) < 0) { /* wake */ }
        pthread_join(sip_tid, NULL);
        close(sip_wake[0]);
        close(sip_wake[1]);
        sip_wake[0] = sip_wake[1] = -1;
        sip_thread_on = 0;
    }
    pthread_mutex_lock(&sip_lock);
    sip_cap_close(&sip_cap);
    pthread_mutex_unlock(&sip_lock);
}
#else
static int sip_cap_start(void) { return 0; }
static void sip_cap_stop(void) {}
#endif

/* ── Throughput by layer ─────────────────────────────────────────
 * RLC and PDCP statistics logs count each radio bearer's bytes since setup; a bearer's growth between two logs is its
 * traffic. Kept per SIM and per (log, bearer): a counter that went back (bearer set up again) just restarts. Where each
 * version keeps the counters is layer_stats.h's table; an unknown version is skipped: no rate rather than one read
 * from the wrong bytes. */
struct layer_ctr { int used, layer, rb; uint32_t last; };
#define LAYER_CTRS 96
static struct layer_ctr layer_ctr_s[SIMS][LAYER_CTRS];
static double layer_bytes_s[SIMS][LAYERS];
static int layer_seen_s[SIMS][LAYERS];

/* A bearer's current counter: its growth since the last log goes to the layer's bytes for the window. */
static void layer_add(int layer, int rb, uint32_t value) {
    struct layer_ctr *counters = layer_ctr_s[sim], *spare = NULL;
    /* A split bearer has an RLC in each NR-DC group under one number: the secondary group's counters are its own. */
    if (nr_scg_log) rb += 1 << 16;
    layer_seen_s[sim][layer] = 1;
    for (struct layer_ctr *c = counters; c < counters + LAYER_CTRS; c++) {
        if (!c->used) {
            if (!spare) spare = c;
        } else if (c->layer == layer && c->rb == rb) {
            /* A counter that went back, or leapt, means the bearer was set up again: it just restarts. */
            if (value >= c->last && value - c->last < (1u << 30)) layer_bytes_s[sim][layer] += value - c->last;
            c->last = value;
            return;
        }
    }
    if (spare) *spare = (struct layer_ctr){ .used = 1, .layer = layer, .rb = rb, .last = value };
}

static void layer_log(uint16_t code, const uint8_t *p, int n) { layer_read(code, p, n, layer_add); }

#include "diag_gsm.h"
#include "diag_wcdma.h"
#include "diag_nbiot.h"
#include "diag_cdma.h"

/* ── A log, to its reader ──────────────────────────────────────────────────────────────────────────────────── */

/* GSM, GPRS and UMTS NAS can log under a DSDS twin code, 0xA00 higher ("GSM DSDS RR Signaling Message" 0x5B2F,
 * "GPRS DSDS Air Interface Summary" 0x5C31, "UMTS DSDS NAS Signaling Messages" 0x7B3A …): a dual-SIM modem's GSM stack
 * other than the first. The payload is one byte longer: a code in 0x5A00–0x5FFF or 0x7B00–0x7EFF starts with an 8-bit
 * "Subscription" (1 SIM 1, 2 SIM 2), then the log of the code 0xA00 lower. A single-SIM Snapdragon 750G logs only the
 * base codes. */
#define DSDS_SHIFT 0xA00
static int dsds_twin(uint16_t c) { return (c >= 0x5A00 && c < 0x6000) || (c >= 0x7B00 && c < 0x7F00); }
static uint32_t dsds_logs;              /* count, for the stats */

/* Whether the phone is on an LTE cell, by its EMM state and substate (TS 24.301, 5.1.3.2). "No cell available" and
 * "PLMN search" (deregistered also "attach needed") begin a loss; a procedure with the network or normal service ends
 * it. A PLMN search alternates with "limited service" and "update needed", so these leave it as it was. */
static void lte_service(int state, int substate) {
    enum { DEREGISTERED = 1, REGISTERING, REGISTERED, UPDATING, REQUESTING };
    if (state == DEREGISTERED) {
        if (substate >= 1 && substate <= 3) S->nas.lte_lost = 1;
        else if (substate == 4 || substate == 5) S->nas.lte_lost = 0;
    } else if (state == REGISTERED) {
        if (substate == 3 || substate == 4) S->nas.lte_lost = 1;
        else if (substate == 0) S->nas.lte_lost = 0;
    } else if (state == REGISTERING || state == UPDATING || state == REQUESTING) {
        S->nas.lte_lost = 0;
    }
}

/* Compact non-identifying NAS/CM state logs (no TMSI, GUTI, PLMN, TAC or LAC). */
static void nas_log(uint16_t code, const uint8_t *p, int n) {
    if (code == 0xB0EE && n >= 4 && (p[0] == 1 || p[0] == 2)) {
        S->nas.has_emm = 1;
        S->nas.emm_state = p[1];
        S->nas.emm_substate = (int)le16(p + 2);
        lte_service(S->nas.emm_state, S->nas.emm_substate);
    } else if (code == 0x184E && n >= 10 && p[9] >= 1) {
        /* Stack 0 srv_status and srv_domain (+8): v1/v2 at 35/43, v4 at 400/408, v5–v7 at 412/420, v8 at 391/399. */
        int off = 0;
        switch (p[0]) {
        case 1: case 2: off = 35; break;
        case 4: off = 400; break;
        case 5: case 6: case 7: off = 412; break;
        case 8: off = 391; break;
        }
        if (off && n >= off + 12) {
            S->nas.has_cm = 1;
            S->nas.cm_srv_status = (int)le32(p + off);
            S->nas.cm_srv_domain = (int)le32(p + off + 8);
        }
    } else if (code == 0xB0E5 && n >= 12 && p[0] == 1) {
        /* Passive LTE NAS ESM Bearer Context Info (v1). */
        S->esm_bearer.has = 1;
        S->esm_bearer.ctx_type = p[1];
        S->esm_bearer.bid = p[2];
        S->esm_bearer.state = p[3];
        S->esm_bearer.rbid = p[9];
        S->esm_bearer.has_qci = p[10] == 1;
        S->esm_bearer.qci = p[11];
        S->esm_bearer.at = now_ms();
    }
}

/* Logs with their own reader (diag_lte.h, diag_nr.h); the others are dispatched in decode_locked.
 * 0xB17F (serving cell measurement and S-criterion evaluation) is not read: the modem also writes it for each cell a
 * cell selection or PLMN search evaluates (TS 36.304 5.2.3), so it cannot name the serving cell; when camped it repeats
 * 0xB193. */
static const struct { uint16_t code; void (*read)(const uint8_t *payload, int n); } READERS[] = {
    { 0xB173, b173 }, { 0xB139, b139 }, { 0xB16E, b16e }, { 0xB16D, b16d }, { 0xB126, b126 }, { 0xB14D, b14d },
    { 0xB14E, b14e }, { 0xB115, b115 }, { 0xB164, b164 }, { 0xB180, b180 }, { 0xB181, b181 },
    { 0xB184, b184 }, { 0xB193, b193 }, { 0xB168, b168 }, { 0xB179, b179 },
    { 0xB192, b192 }, { 0xB195, b195 }, { 0xB19E, b19e }, { 0xB18F, b18f }, { 0xB197, b197 },   /* not subscribed: in raw logs only */
    { 0xB067, b067 },   /* the same; read where [modem_up] is on */
    { 0xB883, b883 }, { 0xB884, b884 }, { 0xB8C9, b8c9 }, { 0xB8D2, b8d2 }, { 0xB887, b887 }, { 0xB825, b825 }, { 0xB823, b823 },
    { 0xB97F, b97f }, { 0xB975, b975 }, { 0xB8D8, b8d8 }, { 0xB8DD, b8dd }, { 0xB96A, b96a }, { 0xB8A7, b8a7 }, { 0xB891, b891 }, { 0xB88A, b88a },
    { 0xB885, b885 }, { 0xB890, b890 },
};

/* A log as libdiag hands it over: [u16 length][u16 code][u64 time], then the payload; the length counts all of it. */
#define LOG_HEADER 12
/* What a client granted it gets before every log: [u8 0x98][u8 1][u16][u32 subscription], then four bytes that depend
 * on who hands out the logs: the kernel's DCI gives i32 -1 (seen on an X52); a diag-router gives the log's own DIAG
 * command, [u8 0x10][u8 0][u16 the log's length] (seen on an SM8975). The log starts at byte 12
 * either way. */
#define SIM_HEADER 12

/* Logs per subscription their header named (none, 1, 2, other) since start, and which logs came under a subscription
 * that is no SIM's or, for NR's own (0xB800–0xB9FF), under the second: a single-SIM SM8850 in NR-DC logs its
 * secondary group under another subscription. The answer carries both ("subs", "sub_logs"); the app
 * keeps them in its log. */
#define SUB_LOGS 16
static long sub_counts[4];
static struct { int sub; uint16_t code; long n; } sub_logs[SUB_LOGS];

static void sub_seen(int tagged, int sub, uint16_t code) {
    sub_counts[!tagged ? 0 : sub == 1 ? 1 : sub == 2 ? 2 : 3]++;
    if (!tagged || sub == 1 || (sub == 2 && (code < 0xB800 || code > 0xB9FF))) return;
    for (int i = 0; i < SUB_LOGS; i++) {
        if (sub_logs[i].n && (sub_logs[i].sub != sub || sub_logs[i].code != code)) continue;
        sub_logs[i].sub = sub;
        sub_logs[i].code = code;
        sub_logs[i].n++;
        return;
    }
}

/* NR-DC's secondary cell group logs its own layers (measurements B97F, data channels B887, B883, B884, SNR B8D8, CSI
 * B8A7, its RLC and PDCP, its access B889, B88A) under the SIM's subscription plus this (seen on an SM8850 with Verizon
 * SA: the secondary group's logs under 17, the master group's under 1). They are the SIM's, read as the secondary
 * group's (nr_scg_log). */
#define SCG_SUB 0x10

/* Dispatches a log to its reader by kind. */
static void read_log(uint16_t code, int sub, const uint8_t *ptr, const uint8_t *payload, int size) {
    if (code == 0x156E) modem_sip_seen = 1;
    if (l3_code(code)) {
        if (nas_keep(code, sub, payload, size)) l3_keep(code, sub, payload, size);
    } else if (cb_code(code)) cb_keep(code, sub, payload, size);
    for (size_t i = 0; i < sizeof READERS / sizeof READERS[0]; i++)
        if (READERS[i].code == code) { READERS[i].read(payload, size); return; }
    if (code == 0xB087 || code == 0xB097 || code == 0xB0A4 || code == 0xB842 || code == 0xB84D || code == 0xB860 || code == 0xB868)
        layer_log(code, payload, size);
    else if (code == RTP_LOG) rtp_log(le_bytes(ptr + 4, 8), payload, size);
    else if (code == RTCP_LOG) rtcp_log(payload, size);
    else if (code == ROHC_UP_LOG || code == ROHC_DOWN_LOG) rohc_log(le_bytes(ptr + 4, 8), code == ROHC_UP_LOG, payload, size);
    else if (code == VOC_UP_LOG || code == VOC_DOWN_LOG) vocoder_log(code == VOC_UP_LOG, payload, size);
    else if (code == 0x7143 || code == 0x7144) umts_vocoder_log(code == 0x7144, payload, size);
    else if (code == 0x1569) rtp_loss_log(payload, size);
    else if (code == 0x1FFB) unwrap_1ffb(sub, payload, size);
    else if (code == 0xB0E5 || code == 0xB0EE || code == 0x184E)
        nas_log(code, payload, size);
    else if (code == 0x5202 || code == 0x520A || code == 0x5211 || code == 0x5231 || code == 0x5234 || (code >= 0x5228 && code <= 0x522B) || (code >= 0x524D && code <= 0x5253)) gprs_log(code, payload, size);
    else if (code == 0x506C || code == 0x5071 || code == 0x5072 || code == 0x5076 || code == 0x5079 || code == 0x5088 ||
             code == 0x5134 || code == 0x5135 || code == 0x5138 || code == 0x5139 || code == 0x513A ||
             code == 0x513C || code == 0x51FC || (code >= 0x5245 && code <= 0x5249)) gsm_log(code, payload, size);
    else if (code == 0x4005 || code == 0x4023 || code == 0x410C || code == 0x410D || code == 0x4110 || code == 0x4111 ||
             code == 0x4116 || code == 0x4125 || code == 0x4127 || code == 0x4138 || code == 0x414A || code == 0x4160 ||
             code == 0x4176 || code == 0x4179 || code == 0x41AC || code == 0x421C || code == 0x4222 || code == 0x4342 ||
             code == 0x4344 || code == 0x4345) wcdma_log(code, payload, size);
    else if ((code >= 0xB240 && code <= 0xB246) || (code >= 0xB24B && code <= 0xB24E) || code == 0xB250)
        nbiot_log(code, payload, size);
    else if (code == 0x100E || code == 0x102C || code == 0x1068 || code == 0x1069 || code == 0x107E ||
             code == 0x108B || code == 0x1093 || code == 0x1183 || code == 0x119B || code == 0x119D)
        cdma_log(code, payload, size);
}

#include "diag_second.h"   /* an X50 beside the chip's modem */

/* Passes a log of SIM [sub] to the readers; [tagged]: the SIM came from the modem (the header in front), not the
 * default. Called with the lock held. */
static void decode_locked(int sub, int tagged, const uint8_t *ptr, int len) {
    if (len < LOG_HEADER) return;
    uint16_t code = le16(ptr + 2);
    const uint8_t *payload = ptr + LOG_HEADER;
    int size = len - LOG_HEADER;
    second_beside(code, ptr);
    const int twin = dsds_twin(code);
    /* A twin names its SIM in its first byte, which counts where the modem gave nothing better. */
    if (twin && size < 2) return;
    if (twin && !tagged && payload[0] >= 1 && payload[0] <= SIMS) sub = payload[0];
    sub_seen(tagged, sub, code);
    const int given = sub, scg = tagged && sub > SCG_SUB && sub <= SCG_SUB + SIMS;
    if (scg) sub -= SCG_SUB;
    if (sub < 1 || sub > SIMS) {
        /* No SIM's: no reader takes it, but the raw stream keeps it with its original subscription. */
        stream_keep(0x10, sub, ptr, len);
        return;
    }
    sim_select(sub - 1);
    /* Once the modem names logs' SIMs, a log without the header is not taken as a sign of the modem: the raw stream's
     * ranges also bring other processors' logs (0x19DA at 400/s on a Snapdragon 750G), which go on while
     * the modem restarts and has forgotten the subscription. */
    if (tagged) tags_seen = 1;
    if (tagged || !tags_seen) S->last_log = heard_ms = now_ms();
    n_logs++;
    /* The raw stream and the samples keep the original subscription, so a secondary group's log stays distinct. */
    stream_keep(0x10, given, ptr, len);               /* the raw stream, while the app asks for it */
    raw_keep(code, given, payload, size);             /* as it came, subscription byte included */
    if (twin) {                                       /* from here on, the base log */
        dsds_logs++;
        code = (uint16_t)(code - DSDS_SHIFT);
        payload++;
        size--;
    }
    nr_scg_log = scg;
    read_log(code, sub, ptr, payload, size);
    nr_scg_log = 0;
}

/* The source feeding the readers when two are open: the first to bring a log. */
static int decode_src = -1;

/* The source whose client carries modem commands: the external modem's when it is the one read (the only one open,
 * or the one feeding the readers). */
static const struct source *commanded(void) {
    int external = sources[EXTERNAL].open && (!sources[SOC].open || decode_src == EXTERNAL);
    return &sources[external ? EXTERNAL : SOC];
}

/* Whether a packet opens with the SIM-naming header: recognised by the -1 ending it, or by its leading 0x98 and a log
 * command whose length covers the rest; and by the log behind it accounting, in its own length, for all the rest. */
static int names_its_sim(const uint8_t *packet, int len) {
    if (len < SIM_HEADER + LOG_HEADER || (int)le16(packet + SIM_HEADER) != len - SIM_HEADER) return 0;
    return le32(packet + 8) == 0xFFFFFFFFu ||
           (packet[0] == 0x98 && packet[8] == 0x10 && (int)le16(packet + 10) == len - SIM_HEADER);
}

/* One log from a source. Without the SIM-naming header, every log is SIM 1's. */
static void log_from(int source, const uint8_t *packet, int len) {
    if (draining || len < LOG_HEADER) return;
    const int tagged = names_its_sim(packet, len);
    pthread_mutex_lock(&lock);
    dci_logs[source][tagged]++;
    head_keep(dci_heads[source], HEADS, &dci_heads_n[source], packet, len);
    if (source == EXTERNAL && second_modem.on) {   /* beside the chip's modem, for NR alone */
        if (tagged) second_from_dci((int)le32(packet + 4), packet + SIM_HEADER, len - SIM_HEADER);
        else second_from_dci(0, packet, len);
        pthread_mutex_unlock(&lock);
        return;
    }
    md_watch(source);
    /* One modem feeds the readers: never one also read in memory-device mode, and of two the first heard. */
    if (!md_live(source) && (decode_src < 0 || decode_src == source)) {
        decode_src = source;
        if (tagged) decode_locked((int)le32(packet + 4), 1, packet + SIM_HEADER, len - SIM_HEADER);
        else decode_locked(1, 0, packet, len);
    }
    pthread_mutex_unlock(&lock);
}

/* ── DIAG event reports ─────────────────────────────────────────────
 * Event reports the app derives events from (LTE cell selection, reselection, redirection and reselection failures,
 * technology changes, 3G cell and HS serving cell, EVS, ESM timers), the LTE radio link failure cause (1995
 * RADIO_LINK_FAILURE_STAT, 3475 its _V2 with the cell) and the IMS codec setup (EVS bandwidth, diag_ims.h), subscribed
 * by number over DCI (diag_event_stream_config) and kept in the signalling ring under DIAG_EVENT_CODE as [u16 event
 * id][payload] for the app (modem/qc/DiagEvents.kt). The kernel hands a DCI client each event separately with its
 * full timestamp: [u16 id and flags][8-byte timestamp][payload of (flags >> 13) & 3 bytes, or with 3 a length byte
 * and that many]; libdiag may prepend the event's length, and a multi-SIM modem wraps it in a 12-byte header like the
 * logs' (subscription at byte 4, −2 at byte 8 where a log has −1). An X52 sent [u32 0x198][u32 SIM][i32 −2][u16
 * length][the event]; a diag-router (SM8975) puts the event report command in that header's
 * first eight bytes: [u32 0x198][u32 SIM][u8 0x60][u16 length][the event]. The first bytes of the newest events go to
 * "raws" (heads "events") for phones that send them differently, with counts of received and unreadable ones
 * ("events"). */
static int EVENT_IDS[] = { 564, 1105, 1129, 1611, 1612, 1638, 1995, 2141, 2201, 2568, 2569, 2572, 2883, 3475 };
#define NEVENTS ((int)(sizeof EVENT_IDS / sizeof EVENT_IDS[0]))
#define DIAG_EVENT_CODE 0x9300

static int event_wanted(uint16_t id) {
    int lo = 0, hi = NEVENTS - 1;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        if (EVENT_IDS[mid] == (int)id) return 1;
        if (EVENT_IDS[mid] < (int)id) lo = mid + 1;
        else hi = mid - 1;
    }
    return 0;
}

/* Whether an event starts at [at] and fills the packet to its end; sets where its payload is. */
static int event_fits(const uint8_t *p, int len, int at, int *pa, int *pn) {
    if (at + 10 > len) return 0;
    int size = (le16(p + at) >> 13) & 3, from = at + 10;
    if (size == 3) {
        if (from >= len) return 0;
        size = p[from++];
    }
    if (from + size != len) return 0;
    *pa = from;
    *pn = size;
    return 1;
}

/* Puts event [id] of SIM [sub] (payload [pn] bytes at [pl]) in the signalling ring and the call's codec state. Called
 * with the lock held. */
static void event_ring_locked(int sub, uint16_t id, const uint8_t *pl, int pn) {
    uint8_t buf[2 + 256];
    buf[0] = (uint8_t)(id & 0xFF);
    buf[1] = (uint8_t)(id >> 8);
    memcpy(buf + 2, pl, (size_t)pn);
    l3_keep(DIAG_EVENT_CODE, sub, buf, 2 + pn);
    ims_event(sub - 1, id, pl, pn);
}

/* An event report of the modem's own came (DCI or the memory-device session): 0x1FFB logs then repeat them. */
static int events_own;

/* Keeps an event of SIM [sub] ([len] bytes at [event], as DCI gives one; payload [pn] bytes at [pa]) in the raw
 * stream, the signalling ring and the call's codec state. Called with the lock held. */
static void event_keep_locked(int sub, const uint8_t *event, int len, int pa, int pn) {
    stream_keep(0x60, sub, event, len);
    events_own = 1;
    event_ring_locked(sub, (uint16_t)(le16(event) & 0x0FFF), event + pa, pn);
}

/* Unwraps 0x1FFB, event reports packed in a log: [u16 length][records]. A record: [u16 word: id in bits 0..11,
 * payload size in bits 13..14 (3: a length byte follows the time stamp), bit 15 set when the time stamp is 2 bytes,
 * else 8][time stamp][payload]. Wanted ids go to the signalling ring; neither it nor the codec state reads the stamp,
 * and the log itself is already in the raw stream. Skipped once the modem's own event reports come. */
static void unwrap_1ffb(int sub, const uint8_t *p, int n) {
    if (n < 4 || events_own) return;
    int end = 2 + (int)le16(p);
    if (end > n) return;
    for (int at = 2; at + 2 <= end;) {
        unsigned word = le16(p + at);
        int sz_code = (word >> 13) & 3;
        int from = at + 2 + ((word >> 15) & 1 ? 2 : 8), lead = 0, pn = sz_code;
        if (from > end) break;
        if (sz_code == 3) {
            if (from >= end) break;
            pn = p[from];
            lead = 1;
        }
        if (from + lead + pn > end) break;
        uint16_t id = (uint16_t)(word & 0x0FFF);
        if (event_wanted(id)) event_ring_locked(sub, id, p + from + lead, pn);
        at = from + lead + pn;
    }
}

static void event_from(int src, const uint8_t *ptr, int len) {
    if (len < 10 || draining || (src == EXTERNAL && second_modem.on)) return;
    int sub = 1, at = -1, pa = 0, pn = 0;
    int tagged = len >= 22 && ((int32_t)le32(ptr + 8) == -1 || (int32_t)le32(ptr + 8) == -2);
    /* A diag-router's: the event report command after the 0x98 header, its length the rest. */
    if (len >= 21 && ptr[0] == 0x98 && ptr[8] == 0x60 && le16(ptr + 9) == len - 11 && event_fits(ptr, len, 11, &pa, &pn)) at = 11;
    const int starts[4] = { 0, 2, 12, 14 };
    for (int k = 0; k < 4 && at < 0; k++) {
        int s0 = starts[k];
        if (s0 >= 12 && !tagged) continue;
        if ((s0 == 2 || s0 == 14) && le16(ptr + s0 - 2) != len - s0) continue;
        if (event_fits(ptr, len, s0, &pa, &pn)) at = s0;
    }
    pthread_mutex_lock(&lock);
    head_keep(ev_heads, HEADS, &ev_heads_n, ptr, len);
    n_events++;
    if (at < 0) n_events_unread++;
    if (tagged || at == 11 || !tags_seen) heard_ms = now_ms();
    if (at < 0 || (decode_src >= 0 && src != decode_src)) { pthread_mutex_unlock(&lock); return; }
    /* The same modem's events come through its memory-device session with their SIM; these would be duplicates. */
    if (md_events_on && md_live(src)) {
        n_events_over++;
        pthread_mutex_unlock(&lock);
        return;
    }
    if (at >= 11) {                        /* behind a SIM-naming header */
        sub = (int)le32(ptr + 4);
        if (sub < 1 || sub > SIMS) sub = 1;
    }
    event_keep_locked(sub, ptr + at, len - at, pa - at, pn);
    pthread_mutex_unlock(&lock);
}

/* An event the MD child handed over (diag_md.h), already as DCI gives one. Called with the lock held. */
static void event_md_locked(int sub, const uint8_t *event, int n) {
    int pa = 0, pn = 0;
    head_keep(ev_heads, HEADS, &ev_heads_n, event, n);
    n_events++;
    heard_ms = now_ms();
    if (!event_fits(event, n, 0, &pa, &pn)) {
        n_events_unread++;
        return;
    }
    event_keep_locked(sub, event, n, pa, pn);
}

/* ── Resubscribing while nothing comes ─────────────────────────────
 * A restarted modem forgets which logs it was asked for. A Snapdragon 750G's kernel (4.19, /dev/diag) re-sent the
 * subscription after one restart, but not after its modem failed an assertion under heavy DCI logging; an SM8550's
 * diag-router (kernel 5.15) does not: the modem is back after two seconds and
 * takes commands over the same DCI client, but no log comes on either SIM. So after QUIET_MS without a log or event (an
 * idle phone has some every paging cycle) the subscription is sent again, off then on, since an unchanged mask may
 * not be sent at all. Silence may be genuine (radio off), so the interval grows, up to QUIET_MOST_MS. The app also
 * requests it once the modem is back ({"cmd":"subscribe"}) and restarts the helper when that brings nothing
 * (modem/qc/DiagWatch.kt). */
#define QUIET_MS 8000
#define QUIET_MOST_MS 120000
static long asked_ms, quiet_wait = QUIET_MS, n_asked;   /* when the subscription was last resent, and how often */

/* Whether a resend is due. Called with the lock held. */
static int quiet_due(long now) {
    if (heard_ms > asked_ms) quiet_wait = QUIET_MS;
    long since = heard_ms > asked_ms ? heard_ms : asked_ms;
    if (now - since < quiet_wait) return 0;
    asked_ms = now;
    quiet_wait = quiet_wait * 2 > QUIET_MOST_MS ? QUIET_MOST_MS : quiet_wait * 2;
    return 1;
}

/* Turns a source's logs on or off; returns the library's answer. */
static int logs_asked(const struct source *s, int on) { return diag.logs(s->client, on, CODES, NCODES); }

/* Turns its event reports on or off, where they are requested at all. */
static void events_asked(const struct source *s, int on) {
    if (s->events) diag.events(s->client, on, EVENT_IDS, NEVENTS);
}

static int subscribe_again(void) {
    if (md_only) {                         /* the session's masks, resent by its child (diag_md.h) */
        pthread_mutex_lock(&lock);
        n_asked++;
        asked_ms = now_ms();
        pid_t child = md_pid;
        int on = child > 0 && !strncmp(md_state, "on", 2);
        pthread_mutex_unlock(&lock);
        if (on) kill(child, SIGUSR1);
        return on;
    }
    if (!diag.logs) return 0;
    pthread_mutex_lock(&lock);
    n_asked++;
    asked_ms = now_ms();
    pthread_mutex_unlock(&lock);
    int taken = 1;
    for (const struct source *s = sources; s < sources + SOURCES; s++) {
        if (!s->open) continue;
        logs_asked(s, 0);
        events_asked(s, 0);
        stream_resubscribe(s, 0);
        usleep(100 * 1000);
        if (logs_asked(s, 1) != DCI_NO_ERROR) taken = 0;
        events_asked(s, 1);
        stream_resubscribe(s, 1);
    }
    return taken;
}

/* libdiag's callbacks do not say which client's logs they bring, so each source has its own callbacks. */
static void soc_log(unsigned char *packet, int len) { log_from(SOC, packet, len); }
static void soc_event(unsigned char *packet, int len) { event_from(SOC, packet, len); }
static void external_log(unsigned char *packet, int len) { log_from(EXTERNAL, packet, len); }
static void external_event(unsigned char *packet, int len) { event_from(EXTERNAL, packet, len); }

#include "diag_stats.h"

/* Writes everything to any descriptor (the app's socket, a pipe), in as many pieces as it takes. */
static int write_all(int fd, const char *s, size_t n) {
    for (size_t done = 0; done < n;) {
        ssize_t k = write(fd, s + done, n - done);
        if (k >= 0) done += (size_t)k;
        else if (errno != EINTR) return -1;
    }
    return 0;
}

/* ── Opening libdiag ───────────────────────────────────────────────────────────────────────────────────────── */

#ifndef LIBDIAG          /* a test build may name another vendor library */
#define LIBDIAG "/vendor/lib64/libdiag.so"
#endif

/* A way to open the library: returns the handle, or NULL with [why] set. */
typedef void *(*route_t)(char *why, size_t size);

/* The plain way. A program started from /data lives in the linker's default namespace, which may load from
 * /vendor/lib64 on older Android but not on newer. */
static void *open_plainly(char *why, size_t size) {
    void *lib = dlopen(LIBDIAG, RTLD_NOW);
    if (!lib) snprintf(why, size, "%s", dlerror());
    return lib;
}

/* Calls into the linker's own library, which knows its namespaces: under the runtime apex, or wherever the linker
 * finds it by name. NULL, with [why] set, when this Android has none. */
static void *linker_call(const char *name, char *why, size_t size) {
    static const char *const LINKER[] = { "/apex/com.android.runtime/lib64/bionic/libdl_android.so", "libdl_android.so" };
    void *linker = NULL, *found;
    for (size_t i = 0; i < sizeof LINKER / sizeof LINKER[0] && !linker; i++) linker = dlopen(LINKER[i], RTLD_NOW);
    if (!linker) {
        snprintf(why, size, "not available (no libdl_android)");
        return NULL;
    }
    found = dlsym(linker, name);
    if (!found) snprintf(why, size, "not available (no %s)", name);
    return found;
}

/* In "sphal", the namespace the platform exports for vendor libraries loaded into its own processes: its paths include
 * /vendor/lib64 and it links to what libdiag needs from the system, as long as that is among the few platform
 * libraries sphal gets. */
static void *open_in_sphal(char *why, size_t size) {
    struct android_namespace_t *(*exported)(const char *name);
    void *found = linker_call("android_get_exported_namespace", why, size);
    if (!found) return NULL;
    memcpy(&exported, &found, sizeof found);
    android_dlextinfo in;
    memset(&in, 0, sizeof in);
    in.library_namespace = exported("sphal");
    if (!in.library_namespace) {
        snprintf(why, size, "not available (not exported)");
        return NULL;
    }
    in.flags = ANDROID_DLEXT_USE_NAMESPACE;
    void *lib = android_dlopen_ext(LIBDIAG, RTLD_NOW, &in);
    if (!lib) snprintf(why, size, "%s", dlerror());
    return lib;
}

/* With a vendor program's own search path: vendor libraries first, then the copies of platform libraries the vendor
 * was built against (VNDK: under the apex of ro.vndk.version, or /system/lib64/vndk-<version> on Android 10). sphal
 * gets only a few of those: a Xiaomi SM8550 libdiag needs libcrypto.so and libssl.so, which are in the VNDK apex,
 * not /vendor/lib64. The helper's own namespace searches these directories first (a namespace may load whatever is on
 * its search path); libraries already loaded (libc, libm, libdl, and libc++ via libc) stay as they are. If the
 * library still does not open, the search path is restored. */
static void *open_with_vndk(char *why, size_t size) {
    void (*search)(const char *path);
    void *found = linker_call("android_update_LD_LIBRARY_PATH", why, size);
    if (!found) return NULL;
    memcpy(&search, &found, sizeof found);
    char version[PROP_VALUE_MAX] = "", path[1024];
    __system_property_get("ro.vndk.version", version);
    size_t n = (size_t)snprintf(path, sizeof path,
                                "/odm/lib64:/vendor/lib64:/odm/lib64/vndk:/odm/lib64/vndk-sp:/vendor/lib64/vndk:/vendor/lib64/vndk-sp");
    if (version[0] && !strchr(version, '/'))
        n += (size_t)snprintf(path + n, sizeof path - n, ":/apex/com.android.vndk.v%s/lib64:/system/lib64/vndk-%s:/system/lib64/vndk-sp-%s",
                              version, version, version);
    const char *before = getenv("LD_LIBRARY_PATH");
    if (before && before[0] && n < sizeof path) snprintf(path + n, sizeof path - n, ":%s", before);
    search(path);
    void *lib = dlopen(LIBDIAG, RTLD_NOW);
    if (!lib) {
        snprintf(why, size, "%s", dlerror());
        search(before ? before : "");
    }
    return lib;
}

/* Opens the vendor library the first way that works and records which (lib_route). EFIRA_DIAG_ROUTE=<name> tries only
 * that way, for testing it on a phone where earlier ways already work. NULL, with each way's reason printed, when none
 * works. */
static void *open_libdiag(void) {
    static const struct { const char *name, *said_as; route_t open; } ROUTES[] = {
        { "default", "dlopen libdiag", open_plainly },
        { "sphal", "sphal namespace", open_in_sphal },
        { "vndk", "vendor search path", open_with_vndk },
    };
    enum { N = sizeof ROUTES / sizeof ROUTES[0] };
    char why[N][512];
    const char *only = getenv("EFIRA_DIAG_ROUTE");
    size_t last = N - 1;
    for (size_t i = 0; i < N; i++) snprintf(why[i], sizeof why[i], "skipped");
    for (size_t i = 0; i < N; i++) {
        if (only && only[0] && strcmp(only, ROUTES[i].name)) continue;
        last = i;
        void *lib = ROUTES[i].open(why[i], sizeof why[i]);
        if (!lib) continue;
        lib_route = ROUTES[i].name;
        return lib;
    }
    for (size_t i = 0; i < N; i++) fprintf(stderr, "%s: %s\n", ROUTES[i].said_as, why[i]);
    /* In short, for the app: the last way searches the most, so what still blocks it is what the phone lacks. */
    logs_never = access(LIBDIAG, F_OK) != 0;
    if (logs_never) logs_failed("this phone has no libdiag.so");
    else logs_failed("libdiag.so did not open: %s", why[last]);
    return NULL;
}

#include "diag_qrtr.h"    /* command packets without libdiag */
#include "diag_modem.h"
#include "diag_efs.h"     /* the modem's file system and its NV items by number */
#include "diag_raw.h"     /* the raw stream */

/* Looks up the library's functions (the table is diag's, in order: the first six are required). */
static int find_libdiag(void *lib) {
    const struct { const char *name; void *into; } wanted[] = {
        { "Diag_LSM_Init", &diag.init },
        { "Diag_LSM_DeInit", &diag.deinit },
        { "diag_register_dci_client", &diag.client_open },
        { "diag_release_dci_client", &diag.client_close },
        { "diag_register_dci_stream_proc", &diag.callbacks },
        { "diag_log_stream_config", &diag.logs },
        { "diag_dci_set_version", &diag.header },
        { "diag_event_stream_config", &diag.events },
        { "diag_get_dci_support_list_proc", &diag.peripherals },
        { "diag_has_remote_device", &diag.remote },
        { "diag_get_health_stats_proc", &diag.health },
        { "diag_send_dci_async_req", &dci_send },
    };
    for (size_t i = 0; i < sizeof wanted / sizeof wanted[0]; i++) {
        void *found = dlsym(lib, wanted[i].name);
        memcpy(wanted[i].into, &found, sizeof found);       /* each is a pointer to a function */
        if (!found && i < 6) {
            logs_failed("libdiag: missing %s", wanted[i].name);
            return 0;
        }
    }
    return 1;
}

/* Whether a processor's modem supports DCI: 1 yes, 0 no, -1 unknown (the library cannot or will not say). The library
 * knows its processors only once a client is registered; before that it reports every one out of range. */
static int modem_on(int processor) {
    uint16_t mask = 0;
    if (!diag.peripherals || diag.peripherals(processor, &mask) != DCI_NO_ERROR) return -1;
    return (mask & DIAG_CON_MPSS) != 0;
}

/* Opens a source: a DCI client on its processor's modem, the SIM-naming header where the library grants it ([tags]),
 * the callbacks, the logs, then the events (which may be refused, leaving the logs as they are). 0 when the client
 * could not be registered or was refused the logs (it is closed again); the reason is printed, [what] naming whose. */
static int source_open(struct source *s, void (*log)(unsigned char *, int), void (*event)(unsigned char *, int), int *tags, const char *what) {
    int wake = SIGCONT;                     /* the signal the library has the kernel wake it with */
    uint16_t of = DIAG_CON_MPSS;
    s->open = s->events = *tags = 0;
    int said = diag.client_open(&s->client, &of, s->processor, &wake);
    if (said != DCI_NO_ERROR) {
        logs_failed("DCI register %s failed: %d", what, said);
        return 0;
    }
    *tags = diag.header && diag.header(s->client, 1) == DCI_NO_ERROR;
    diag.callbacks(s->client, log, event);
    said = logs_asked(s, 1);
    if (said != DCI_NO_ERROR) {
        logs_failed("DCI subscribe %s failed: %d", what, said);
        diag.client_close(&s->client);
        return 0;
    }
    s->open = 1;
    s->events = diag.events && diag.events(s->client, 1, EVENT_IDS, NEVENTS) == DCI_NO_ERROR;
    return 1;
}

/* Closes a source: subscriptions off, a pause for work in progress, then the client released. */
static void source_close(struct source *s) {
    logs_asked(s, 0);
    events_asked(s, 0);
    s->events = 0;
    usleep(200 * 1000);
    diag.client_close(&s->client);
    s->open = 0;
}

/* Whether the modem is external, to be read instead of the SoC's: [soc] and [external] are the library's answers per
 * processor (modem_on), [remote] whether the driver reports a remote device. */
static int external_modem(int soc, int external, int remote) {
    if (soc == 1) return 0;                             /* the modem is the SoC's own */
    if (external == 1) return 1;                        /* the library names it */
    return (soc < 0 || external < 0) && remote;         /* the library cannot say, and there is a remote device */
}

/* Starts reading the modem. Returns 0 when it cannot (the reason printed, the library left as found).
 *
 * The modem may be external. On a Snapdragon 865/870 it is an X55 on PCIe: its DCI reaches the phone as a remote
 * processor, and the SoC side has no modem, so a client there gets nothing. The library can locate the modem only once
 * a client is registered, so the SoC's source is opened first, and then:
 *   an X50 is beside the SoC's modem (listed by the kernel, or the library names a modem on both): the SoC's source
 *   stays, and where the library has the X50 it is opened too (diag_second.h);
 *   the modem is on the SoC side: that source stays alone;
 *   it is not, and is on processor 1: the external source is opened and the SoC's closed;
 *   the library cannot say, and the driver reports a remote device: both stay open, and whichever brings a log
 *   first feeds the readers (decode_src). */
static int diag_start(void) {
    int external_tags;
    uint16_t remote = 0;
    if (!diag.init(NULL)) {
        /* The library reaches the modem via the kernel's DIAG device, or on newer phones the vendor's router. */
        logs_failed(access("/dev/diag", F_OK) != 0 ? "Diag_LSM_Init failed, and there is no /dev/diag" : "Diag_LSM_Init failed");
        return 0;
    }
    if (!source_open(&sources[SOC], soc_log, soc_event, &sim_tags, "on the SoC's modem")) {
        diag.deinit();
        return 0;
    }
    int soc = modem_on(DIAG_PROC_MSM), external = modem_on(DIAG_PROC_MDM);
    if (diag.remote) diag.remote(&remote);
    if (second_modem.on || (soc == 1 && external == 1)) {
        second_modem.on = 1;
        if (external == 1) source_open(&sources[EXTERNAL], external_log, external_event, &external_tags, "on the 5G modem");
        return 1;
    }
    if (!external_modem(soc, external, remote != 0)) return 1;
    if (!source_open(&sources[EXTERNAL], external_log, external_event, &external_tags, "on the external modem")) return 1;
    /* An external modem's events are requested again with its logs every time, whatever it answered first. */
    sources[EXTERNAL].events = diag.events != NULL;
    if (soc == 0 && external == 1) {
        source_close(&sources[SOC]);
        sim_tags = external_tags;
    }
    return 1;
}

/* Unsubscribes, lets running callbacks finish, and only then releases the clients: released under load without the
 * pause, the library crashed in its own shutdown. */
static void diag_stop(void) {
    for (const struct source *s = sources; s < sources + SOURCES; s++) if (s->open) logs_asked(s, 0);
    for (const struct source *s = sources; s < sources + SOURCES; s++) if (s->open) events_asked(s, 0);
    usleep(500 * 1000);
    draining = 1;
    usleep(200 * 1000);
    for (int i = SOURCES - 1; i >= 0; i--) if (sources[i].open) diag.client_close(&sources[i].client);
    diag.deinit();
}

/* ── Has the modem joined the kernel's DIAG driver? ───────────────────────────────────────────────────────────
 * A modem that never registered with the driver gives no log, over DCI or in an MD session: the driver answers the
 * masks itself (0x73, 0x60, 0x81, 0x82 are its own) and passes nothing on, so the helper hears its own requests
 * answered and nothing else. Seen on an SM8150 (kernel 4.14): over DCI its file system
 * commands came back 1007, DIAG_DCI_TABLE_ERR, which the driver gives when no peripheral registered the command; a
 * modem registers its commands when its control channel to the driver opens. Two signs, both needed for "absent":
 *   - the driver's DCI list (modem_on) names no modem on either processor, and says so for one at least (a library
 *     that cannot tell is no sign): a peripheral's bit is set when its DCI channel opens;
 *   - the driver refuses a modem command instead of sending it: the file system's query (command 1, read-only) on
 *     subsystem 0x13, then on the alternate 0x3E. Accepted on either, the driver holds the modem's commands:
 *     "joined", the answer itself not needed.
 * Over DCI only (the other routes leave it "unknown"); probed PROBE_AFTER_MS after the start, and while absent again
 * with every resubscription, since a modem may join late (one restarting at boot). */
#define PROBE_AFTER_MS 1000
static void modem_probe(void) {
    if (!dci_send || md_only || qrtr.on || sip_only || modem_diag == MODEM_JOINED) return;
    n_probes++;
    probe_ms = now_ms();
    probe_dci[0] = modem_on(DIAG_PROC_MSM);
    probe_dci[1] = modem_on(DIAG_PROC_MDM);
    static const unsigned char subsystems[2] = { 0x13, 0x3E };
    int accepted = 0;
    for (int i = 0; i < 2; i++) probe_said[i] = 0;
    for (int i = 0; i < 2 && !accepted; i++) {
        const unsigned char query[4] = { 0x4B, subsystems[i], 0x01, 0x00 };
        efs_cmd(query, sizeof query);
        probe_said[i] = efs_said;
        accepted = efs_said == DCI_NO_ERROR;
    }
    const int unlisted = probe_dci[0] != 1 && probe_dci[1] != 1 && (probe_dci[0] == 0 || probe_dci[1] == 0);
    modem_diag = accepted ? MODEM_JOINED : unlisted ? MODEM_ABSENT : MODEM_UNKNOWN;
}

/* ── The requests ──────────────────────────────────────────────────────────────────────────────────────────── */

/* What follows a key in the request; NULL when the key is absent. Requests are searched, not parsed. */
static const char *after(const char *line, const char *key) {
    const char *at = strstr(line, key);
    return at ? at + strlen(key) : NULL;
}

static int say(int fd, const char *text) { return write_all(fd, text, strlen(text)); }

/* The "stats" of a helper that reads no log: its version, why it reads none, whether a fresh helper might ("retry"),
 * and where its commands go. "raws" answers the same, so the app's debug archive has it. */
static int say_commands_only(int fd) {
    char text[2560];
    size_t n = (size_t)snprintf(text, sizeof text, "{\"ok\":true,\"version\":\"" HELPER_VERSION "\",\"no_logs\":\"%s\",\"retry\":%s,\"md_mode\":\"%s\",",
                                logs_off[0] ? logs_off : "no DCI client", logs_never ? "false" : "true", md_mode);
    n += qrtr_put(text + n, sizeof text - n - 3);
    if (n + 256 < sizeof text) {
        text[n++] = ',';
        n += sip_cap_raws_json(text + n, sizeof text - n - 3);
    }
    n += (size_t)snprintf(text + n, sizeof text - n, "}\n");
    return write_all(fd, text, n);
}

static int say_stats(int fd, const char *line) {
    static char text[49152];
    if (qrtr.on || sip_only) return say_commands_only(fd);
    const char *data = after(line, "\"data\":");        /* the SIM with mobile data: a second modem's logs are its */
    if (data && (atoi(data) == 1 || atoi(data) == 2)) second_modem.sub = atoi(data);
    const char *which = after(line, "\"sim\":");
    int n = write_stats(text, sizeof text, which ? atoi(which) : 1);
    return n < 0 ? -1 : write_all(fd, text, (size_t)n);
}
static uint32_t since(const char *line) {
    const char *number = after(line, "\"since\":");
    return number ? (uint32_t)strtoul(number, NULL, 10) : 0;
}
static int say_l3(int fd, const char *line) { return write_l3(fd, since(line)); }
static int say_combos(int fd, const char *line) { return write_combos(fd, since(line)); }
static int say_modem_restart(int fd, const char *line) { (void)line; return write_modem_restart(fd); }
/* "raws" (the debug archive) also lists the DIAG servers on QRTR: the driver's own for each peripheral (control, data,
 * DCI) and the modem's (commands, DCI commands) show whether the two ever met. */
static int say_raws(int fd, const char *line) {
    (void)line;
    if (qrtr.on || sip_only) return say_commands_only(fd);
    struct qrtr_server listed[LISTED_MOST];
    int n = qrtr_lookup(QRTR_DIAG, QRTR_MODEM * QRTR_CHANNELS + QRTR_COMMANDS, listed, LISTED_MOST);
    pthread_mutex_lock(&lock);
    raws_listed_n = n;
    for (int i = 0; i < n; i++) {
        raws_listed[i][0] = listed[i].instance;
        raws_listed[i][1] = listed[i].node;
        raws_listed[i][2] = listed[i].port;
    }
    pthread_mutex_unlock(&lock);
    return write_raws(fd);
}
static int say_subscribe(int fd, const char *line) {
    (void)line;
    return say(fd, subscribe_again() ? "{\"ok\":true}\n" : "{\"ok\":false,\"error\":\"the subscription was refused\"}\n");
}

/* Commands that count as the app being alive, tried in this order: a command is matched by its quoted name anywhere
 * in the line, so the order decides for a line with two. */
static const struct { const char *name; int (*answer)(int fd, const char *line); } COMMANDS[] = {
    { "\"stats\"", say_stats }, { "\"l3\"", say_l3 }, { "\"combos\"", say_combos }, { "\"efs_ls\"", write_efs_ls },
    { "\"efs_write\"", write_efs_write }, { "\"modem_mode\"", write_modem_mode }, { "\"efs_commit\"", write_efs_commit },
    { "\"efs_delete\"", write_efs_delete }, { "\"subscribe\"", say_subscribe }, { "\"modem_restart\"", say_modem_restart },
    { "\"lte_lock\"", write_lte_lock }, { "\"raws\"", say_raws }, { "\"raw\"", write_raw }, { "\"efs_read\"", write_efs_read },
    { "\"diag_license\"", write_diag_license }, { "\"efs_stat\"", write_efs_stat }, { "\"efs_mkdir\"", write_efs_mkdir },
    { "\"nv_read\"", write_nv_read }, { "\"nv_write\"", write_nv_write }, { "\"spc\"", write_spc }, { "\"packet\"", write_packet },
    { "\"efs_synced\"", write_efs_synced }, { "\"efs_space\"", write_efs_space }, { "\"efs_chmod\"", write_efs_chmod },
    { "\"diag\"", write_stream },
};

/* Answers one line from the app. Below 0: the answer could not be written and the connection is finished. "stop" and
 * a non-command line (answered with the version) do not count as the app being alive. */
static int answer(int fd, const char *line, long *last_request) {
    for (size_t i = 0; i < sizeof COMMANDS / sizeof COMMANDS[0]; i++) {
        if (!strstr(line, COMMANDS[i].name)) continue;
        *last_request = now_ms();
        return COMMANDS[i].answer(fd, line);
    }
    if (strstr(line, "\"stop\"")) {
        say(fd, "{\"ok\":true,\"stopping\":true}\n");
        ending = 1;
    } else {
        say(fd, "{\"ok\":true,\"version\":\"" HELPER_VERSION "\"}\n");
    }
    return 0;
}

/* The app's connection (one at a time) and the partial line read so far. The line buffer starts small and grows to
 * REQUEST_MAX for the one long request: a file piece to write, in hex. */
struct client { int fd; size_t held, room; char *text; };
#define REQUEST_FIRST 512
#define REQUEST_MAX (64 * 1024)

/* Accepts the waiting connection if it is the app's or root's; it replaces the previous one. */
static void client_accept(struct client *c, int listener, long app_uid) {
    int fd = helper_accept(listener, app_uid);
    if (fd < 0) return;
    if (c->fd >= 0) close(c->fd);
    c->fd = fd;
    c->held = 0;
}

static void client_drop(struct client *c) {
    close(c->fd);
    c->fd = -1;
}

/* Reads what the app sent and answers each complete line. A line that fills the whole buffer without ending is
 * discarded. */
static void client_read(struct client *c, long *last_request) {
    if (c->held + 1 >= c->room) {
        size_t room = !c->room ? REQUEST_FIRST : c->room * 4 < REQUEST_MAX ? c->room * 4 : REQUEST_MAX;
        char *text = room > c->room ? realloc(c->text, room) : NULL;
        if (text) {
            c->text = text;
            c->room = room;
        } else if (c->room) {
            c->held = 0;
        } else {
            client_drop(c);
            return;
        }
    }
    ssize_t k = read(c->fd, c->text + c->held, c->room - 1 - c->held);
    if (k <= 0) { client_drop(c); return; }
    c->held += (size_t)k;
    c->text[c->held] = 0;
    for (char *end; (end = strchr(c->text, '\n')) != NULL;) {
        *end = 0;
        if (answer(c->fd, c->text, last_request) < 0) { client_drop(c); break; }
        size_t used = (size_t)(end - c->text) + 1;
        memmove(c->text, end + 1, c->held - used + 1);
        c->held -= used;
    }
}

/* Opens the library, finds its calls and subscribes to the modem's logs; 0 when any step fails (the reason printed).
 * EFIRA_DIAG_NO_LIBDIAG=1 skips the library, as on a phone without one, for testing. */
static int modem_open(void) {
    const char *without = getenv("EFIRA_DIAG_NO_LIBDIAG");
    if (without && !strcmp(without, "1")) {
        logs_failed("libdiag.so left out (EFIRA_DIAG_NO_LIBDIAG)");
        lib_route = "none";
        return 0;
    }
    void *lib = open_libdiag();
    if (!lib) lib_route = "none";
    return lib && find_libdiag(lib) && diag_start();
}

/* Without a DCI client: whether the helper can carry on with modem commands alone, straight over QRTR (the reason
 * printed when it cannot). The library's calls are dropped then: none is made any more, and anything asking for one
 * finds none. */
static int commands_only(void) {
    if (!qrtr_find()) {
        if (!qrtr.asked) fprintf(stderr, "QRTR is out of reach: %s\n", strerror(errno));
        else fprintf(stderr, "QRTR: no DIAG command server of the modem (service %d, instance %d) among the %d named\n",
                     QRTR_DIAG, QRTR_MODEM * QRTR_CHANNELS + QRTR_COMMANDS, qrtr.nlisted);
        for (int i = 0; i < qrtr.nlisted; i++)
            fprintf(stderr, "QRTR: instance %u at %u:%u\n", (unsigned)qrtr.listed[i].instance, (unsigned)qrtr.listed[i].node, (unsigned)qrtr.listed[i].port);
        return 0;
    }
    memset(&diag, 0, sizeof diag);
    dci_send = NULL;
    qrtr.on = 1;
    return 1;
}

/* The session the helper took for lack of a DCI client could not be had at all (diag_md.h: md_refused): fall back to
 * commands alone over QRTR, with "no_logs" saying why and "retry" true, so the app starts a fresh helper later to try
 * the session again. Where QRTR has no DIAG server either, the session keeps being retried. */
static void session_refused(void) {
    char said[sizeof md_state];
    pthread_mutex_lock(&lock);
    int refused = md_refused;
    md_refused = 0;
    snprintf(said, sizeof said, "%s", md_state);
    pthread_mutex_unlock(&lock);
    if (!refused || !md_only) return;
    if (!commands_only()) {
        if (!sip_cap_is_active()) return;
        sip_only = 1;
    }
    md_finish();
    md_only = 0;
    md_want = -1;
    logs_never = 0;
    size_t n = strlen(logs_off);
    if (n + 2 < sizeof logs_off) snprintf(logs_off + n, sizeof logs_off - n, "%sthe modem's own session: %s", n ? "; " : "", said);
}

/* Without a DCI client: whether the helper can read the modem through its own memory-device session (diag_md.h),
 * unless "-md off" asked for DCI only. The library's calls are dropped then, as for commands alone. */
static int session_alone(const char *md_arg) {
    char at[160];
    if ((md_arg && !strcmp(md_arg, "off")) || md_find(at, sizeof at) == MD_NOWHERE) return 0;
    memset(&diag, 0, sizeof diag);
    dci_send = NULL;
    md_only = 1;
    return 1;
}

/* Main loop period when nothing arrives: checks the MD reader, a due resubscription, the watchdog. */
#define TURN_MS 500

static void end_asked(int signal_number) {
    (void)signal_number;
    ending = 1;
}

int main(int argc, char **argv) {
    const char *uid = helper_option(argc, argv, "-uid"), *name = helper_option(argc, argv, "-name");
    /* "-md external" (or none): an external modem is read in MD mode, where its logs name the SIM (its DCI logs do
     * not), the SoC's own over DCI; "-md auto": whichever modem, the SoC's too; "-md <processor>": that processor
     * whatever the modem; "-md off": DCI only. */
    const char *md_arg = helper_option(argc, argv, "-md");
    long app_uid = uid ? strtol(uid, NULL, 10) : -1;
    sip_cap_init(&sip_cap, sip_on_msg);
    if (name) socket_name = name;
    if (app_uid < 0) {
        fprintf(stderr, "usage: %s -uid <app uid> [-name <socket name>] [-md external|auto|<processor>|off]\n", argv[0]);
        return 2;
    }
    /* Asked to exit, the helper shuts down in order (releasing the modem properly); a connection the app dropped
     * shows up as a failed write, not a signal. */
    struct sigaction on_end, ignore;
    memset(&on_end, 0, sizeof on_end);
    memset(&ignore, 0, sizeof ignore);
    on_end.sa_handler = end_asked;
    on_end.sa_flags = SA_RESTART;           /* a running read is not interrupted: the loop sees the flag next turn */
    ignore.sa_handler = SIG_IGN;
    sigaction(SIGTERM, &on_end, NULL);
    sigaction(SIGINT, &on_end, NULL);
    sigaction(SIGPIPE, &ignore, NULL);
    sigaction(SIGUSR2, &ignore, NULL);     /* the MD child's; ignored so a fork signalled before its handler survives */

    /* The socket before the modem: its name is taken while a helper runs, so a second one exits here, having touched
     * nothing. */
    int listener = helper_listen(socket_name, 2);
    if (listener < 0) {
        fprintf(stderr, "cannot listen as @%s: %s\n", socket_name, strerror(errno));
        return 1;
    }
    /* No DCI client: the helper's own memory-device session; where none can be had but the modem's DIAG service is on
     * QRTR, commands alone, no logs. On phones with userspace IMS (secims), keep running for SIP capture even when no
     * DIAG or QRTR path is open yet. */
    second_modem.on = second_listed();
    const int want_sip = sip_cap_wanted();
    if (!modem_open() && !session_alone(md_arg) && !commands_only()) {
        if (!want_sip || !sip_cap_start()) return 1;
        memset(&diag, 0, sizeof diag);
        dci_send = NULL;
        logs_never = 0;
        sip_only = 1;
    }

    for (int i = 0; i < SIMS; i++) sims[i].window_start = now_ms();
    /* Which modem is read in MD mode (see md_start); while another process holds that session, DCI only, with MD
     * retried later. The SoC's own modem names the SIM over DCI too (a Snapdragon 750G gives the same logs for both
     * SIMs either way), so it uses DCI by default and other diagnostic apps keep working. */
    const int remote_modem = sources[EXTERNAL].open && !second_modem.on;
    if (!md_arg || !strcmp(md_arg, "external")) md_want = remote_modem ? DIAG_PROC_MDM : -1;
    else if (!strcmp(md_arg, "auto")) md_want = remote_modem ? DIAG_PROC_MDM : DIAG_PROC_MSM;
    else if (!strcmp(md_arg, "off")) md_want = -1;
    else md_want = atoi(md_arg);
    if (md_arg && (!strcmp(md_arg, "auto") || !strcmp(md_arg, "off"))) snprintf(md_mode, sizeof md_mode, "%s", md_arg);
    else if (md_arg && strcmp(md_arg, "external")) snprintf(md_mode, sizeof md_mode, "%d", md_want);
    if (qrtr.on || sip_only) md_want = -1;      /* no log is read this way either */
    if (md_only && md_want < 0) md_want = DIAG_PROC_MSM;   /* the session is the only way: the SoC's modem */
    if (md_want >= 0) md_start(md_want);
    /* The X50's session runs beside whichever of these reads the chip's modem. */
    if (second_modem.on && !qrtr.on && !sip_only && strcmp(md_mode, "off")) second_start();
    /* Start packet SIP capture after the initial MD fork so the child never inherits its thread or sockets. */
    if (want_sip && !sip_only) sip_cap_start();

    long last_request = now_ms();
    const long started = last_request;
    pthread_mutex_lock(&lock);
    if (!heard_ms) heard_ms = last_request;
    pthread_mutex_unlock(&lock);
    struct client app = { .fd = -1 };
    for (;;) {
        /* Until told to exit, or the app has been silent too long. */
        if (ending || now_ms() - last_request >= WATCHDOG_MS) break;
        /* poll() skips a descriptor of -1, so the app's slot stays in the list while nobody is connected. */
        struct pollfd wait[] = { { .fd = listener, .events = POLLIN }, { .fd = app.fd, .events = POLLIN } };
        if (poll(wait, 2, TURN_MS) < 0 && errno != EINTR) break;
        if (md_only) session_refused();    /* the only session could not be had: commands alone, over QRTR */
        if (md_want >= 0) {                /* the MD child ended, was refused or lost its session */
            pthread_mutex_lock(&lock);
            int due = now_ms() - md_tried_ms > MD_RETRY_MS, running = md_pid > 0;
            if (due && running) md_tried_ms = now_ms();
            pthread_mutex_unlock(&lock);
            if (due && !running) md_start(md_want);
        }
        second_turn();
        pthread_mutex_lock(&lock);
        int quiet = quiet_due(now_ms());
        pthread_mutex_unlock(&lock);
        if (quiet) {
            stream_silent(now_ms());
            subscribe_again();
            if (modem_diag == MODEM_ABSENT) modem_probe();   /* a modem may join late */
        }
        if (!probe_ms && now_ms() - started >= PROBE_AFTER_MS) modem_probe();
        stream_idle(now_ms());
        stream_tick(now_ms());
        if (wait[0].revents & POLLIN) client_accept(&app, listener, app_uid);
        if (app.fd >= 0 && (wait[1].revents & (POLLIN | POLLHUP | POLLERR))) client_read(&app, &last_request);
    }

    sip_cap_stop();
    second_tell(SIGTERM);
    md_finish();   /* modem back to USB mode; first, so the stream going off sends its child no masks */
    second_finish();
    stream_set(0);
    if (qrtr.on) qrtr_lost();
    else if (!md_only && !sip_only) diag_stop();
    if (app.fd >= 0) close(app.fd);
    close(listener);
    return 0;
}
