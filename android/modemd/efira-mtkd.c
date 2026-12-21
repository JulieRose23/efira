/*
 * efira-mtkd — the Efira app's root helper for a MediaTek modem (Dimensity, Helio). GPL-3.0, like the app.
 *
 *   efira-mtkd -uid <app uid> [-name <abstract socket name>]
 *
 * On a Helio the vendor's md_monitor service is the more useful path: this helper creates a narrowly scoped monitor
 * session, subscribes to EM_EL1_STATUS_IND and receives its traps over a private abstract socket. The message body is
 * the same md1_mdmlayout-described primitive the classic
 * trace carries, so both paths feed the same decoder. If md_monitor is absent or refuses the session, the helper falls
 * back to the logger below.
 *
 * The modem's log. A MediaTek phone's own logger (init service emdlogger1) writes the modem log to the USB serial port
 * /dev/ttyGS3 in its "deep" (PC tool) mode. This helper puts a pseudo terminal in place of that port (/dev/ttyGS3
 * renamed to /dev/ttyGS3.bak, a symlink to the terminal's slave in its place, with the port's owner and mode) and
 * tells the logger over its socket @com.mediatek.mdlogger.socket1 to start: commands are NUL-terminated strings, the
 * answer is "<command>,<result>". The logger's output then comes out of the terminal's master. Newer modems behind the
 * wwan driver expose the log as a device of their own (/dev/wwanD0MDLog, read while the vendor's collector mdl_coll
 * is stopped). On exit the logger is paused, the port restored, the collector restarted.
 * Once the log flows, the helper talks to the modem's logging agent. Both ways the bytes are frames: u32 0x10EFCAAC,
 * u32 payload length, u32 kind (0x10 = data; this helper writes 0xA010), u32 the XOR of the three; a data frame's
 * payload is records, each u8 type + u24 length (header included). A request is record 0x17 (8 bytes: 17 08 00 00
 * AC DB CF E5) followed by record 0x12: 12 bytes (0x12, u24 length, 0, sequence, request type, 0, u32 the sum of the
 * first two words) and its payload; the answer is a record 0x12 with a 20-byte header.
 * Start sequence: the phone's own log filter (md1_filter from its partition, via the vendor's libccci_util_sys.so) is
 * sent as is; request 1 (version: hardware and software names); for filter kind 3 (the trace) request 5 (the ID
 * ranges) and request 7 (a range's bitmap) with every bit off; for kinds 4 (OTA), 0 (event) and 1 (record) the same
 * with the ID tables of efira-mtkd-ids.h on; request 3 (flush).
 * What comes is split into records and kept: an ICD record (type 0x11, body from byte 20; type 0x20, from byte 16;
 * u16 logcode at byte 6) the last of each logcode, and event / OTA records (and unknown record types) in a ring as
 * they pass. The app does not decode them yet: they go to its debug archive. The last RING_BYTES of the raw log are
 * kept too. From v18 over-the-air messages (trace records, type 0x15) are extracted from the log and handed on like
 * the classic trace's ({"cmd":"ota"}, with the channel the record names).
 * A 5G modem (Dimensity) is read by its log first, md_monitor only where no agent answers; a Helio the other way round.
 *
 * The modem's AT channel (for forcing: +ERAT, +EPBSE / +EPBSEH, +EMMCHLCK): the ATCI daemon's socket
 * /dev/socket/adb_atci_socket (its service atcid-daemon-u is started meanwhile if it was not running), else the RIL's
 * /dev/radio/pttynwcmd, else /dev/ttyC0. A command goes as the app wrote it, with CR; the answer is everything up to
 * the final result (OK, ERROR, +CME ERROR …).
 * A Pixel with a MediaTek modem (Pixel 11) has none of these daemons: there the RIL's own ATCI socket
 * /dev/socket/rild-atci takes the command behind its length (u32, big endian, CR included) and answers with bare
 * text. Untested; on other phones it is tried last.
 *
 * The app asks over an abstract socket, one JSON line each way, only from its own uid (SO_PEERCRED):
 *
 *   {"cmd":"version"}                 → {"ok":true,"version":"29","mode":"monitor|pty|wwan|none","at":"<path>",
 *                                        "atsim":"<the slot rild-atci is set to, empty: the first>","error":"…"}
 *   {"cmd":"state"}                   → {"ok":true,"mode":…,"bytes":<log bytes so far>,"age":<ms since the last>,
 *                                        "rate":<bytes/s>,"emd":[{"cmd":"…","reply":"…"},…],"error":"…"}
 *   {"cmd":"raw","since":N,"max":M}   → {"ok":true,"from":F,"next":G,"hex":"…"} (the log from byte N, or the oldest kept)
 *   {"cmd":"at","line":"AT+ERAT?"}    → {"ok":true,"reply":"…","final":"OK"}  /  {"ok":false,"error":"…"}
 *   {"cmd":"at","line":"…","sim":1}   → the same for the other SIM's side of the modem (v28; see "The other SIM" below)
 *   {"cmd":"rtp"}                     → {"ok":true,"seen":<IMS packets>,"rtp":<RTP among them>,"streams":[{"stack":…,"ssrc":…,"pt":…,
 *                                        "kind":…,"n":<packets>,"bytes":<their payload>,"first":<seq>,"last":<seq>,"cycles":…,
 *                                        "ts":<RTP time of the last>,"span":<ms first to last>,"age":<ms since the last>},…],
 *                                        "sample":"<the last RTP record, hex>"}  (v29; see "A call's packets" below)
 *   {"cmd":"records"[,"codes":[…]]}   → {"ok":true,"records":[{"c":<logcode>,"t":<type>,"n":<count>,"age":ms,"hex":"…"},…]}
 *                                        (v17: only these logcodes; LTE and NR (0x7xxx, 0x9xxx) each of its last sixteen records,
 *                                        v21: the scheduler's (0x9009, 0x700A) last forty-eight, v24: 0x900C's as well)
 *   {"cmd":"recent","since":N[,"codes":[…]]} → {"ok":true,"last":M,"msgs":[{"n":…,"t":<ms>,"hex":"…"},…]}
 *                                        (v23: the SIP messages among them, records 0x13 by their message's number; v24: the IMS
 *                                        registration's, which "records" has the last of as well)
 * The messages over the air (an agent's log; without an agent a Helio's classic trace, read by the modem's own
 * md1_mdmlayout — see "The classic trace" below — whose engineering messages come too):
 *   {"cmd":"ota","since":N}           → {"ok":true,"last":M,"msgs":[{"n":…,"t":<wall ms>,"id":<trace>,"mod":…,"ch":<OTA id>,
 *                                        "pre":"<its parameters>","hex":"…"},…]}  (ch, pre: an agent's log, v18;
 *                                        ch also of a Helio's, v39)
 *   {"cmd":"em","ids":[16370,…]}      → {"ok":true,"em":[{"m":<message id>,"mod":<source module>,"age":ms,"hex":"…"},…]}
 *   {"cmd":"emlog","since":N}         → {"ok":true,"last":M,"msgs":[{"n":…,"t":<wall ms>,"m":…,"mod":…,"hex":"…"},…]}
 *                                        (engineering messages of up to 512 bytes, each as it came)
 * "state" also says what the modem answered at the start: "hw", "sw", "ups", "start" (the filters, in words), and
 * "frames", "records", "codes" (distinct logcodes), "types" ({"<record type>":count}).
 *
 * The raw stream (v27), as in the Qualcomm and Shannon helpers (stream_ring.h):
 *   {"cmd":"diag","since":N[,"all":true]} → {"ok":true,"level":L,"last":M,"more":bool,"lost":K,"dropped":-1,"bytes":B} and
 *                                        right after the line B bytes of entries [u8 kind][u8 0][i64 wall ms][u32 length][bytes]:
 *     0x70  a data frame record as it came (u8 type, u24 length …): ICD 0x11 / 0x20, engineering 0x13, 0x14, the
 *           over-the-air ones among 0x15; not the text traces (most of 0x15), the agent's answers 0x12 or the request
 *           marks 0x17 (level 1: about 40 KB/s on a Dimensity 8400);
 *     0x71  the log's bytes as read, every frame of every kind, L1's too (nine tenths of it) (level 2: about 6 MB/s
 *           there);
 *     0x72  an md_monitor trap as it came (its records [u8 kind][u32 length][data]), at both levels: that path gives
 *           no more;
 *     0x73  a record found in the classic trace (its head 20 <0|1> <u16 length> <4 bytes>, then its body) (level 1).
 *   {"cmd":"diag","on":false}         → {"ok":true,"level":0}. Off, or no "diag" for STREAM_IDLE_MS: the ring is freed.
 *   The modem's filters stay those set at the start: level 2 is everything they let through.
 *
 * The modem's NVRAM (v32; v33 writes as well), read and written through the modem's own NVRAM task: the app composes
 * the request from the modem's database and the helper only carries it; a write carries the record (up to 64 KB).
 *   {"cmd":"mddb"}                    → {"ok":true,"path":…,"size":N,"images":…}: the database, beside the helper (see
 *                                        restore_database)
 *   {"cmd":"nvram","dhl":C,"hex":"…","cnf":M,"module":D,"access":A[,"modfilter":F,"sapfilter":G,"sap":S]}
 *                                     → {"ok":true,"hex":"<the confirm's record>"} or {"ok":false,"error":…}: DHL
 *                                        command C (the database's DHL_CMD_INJECT_ILM) with the message "hex"; the
 *                                        confirm is message M passing from module D to module D (a request sent from
 *                                        the NVRAM module to itself is answered to it, so only the log sees the
 *                                        answer) whose local parameters carry access byte A after their 4-byte header.
 *                                        Waits up to 6 s (the app gives up on an answer after 8). F and G: the partial
 *                                        filter commands that let module D and SAP S into the log, sent once per log.
 *
 * With nobody asking for IDLE_MS, the logger is paused, everything restored, and the helper exits.
 */
#include <dirent.h>
#include <dlfcn.h>
#include <pthread.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <sys/system_properties.h>
#include <sys/un.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#include "efira-mtkd-ids.h"
#include "stream_ring.h"
#define STREAM_IDLE_MS 20000

#define VERSION "39"
/* (Names can be overridden at build time: test/mtkd runs the helper against a fake logger.) */
#ifndef GS_PORT
#define GS_PORT "/dev/ttyGS3"
#define EMD_SOCKET "com.mediatek.mdlogger.socket1"
#define LOCK_FILE "/dev/efira-mtkd.lock"
#define MDM_SOCKET "com.mediatek.mdmonitor.command"
#endif
#ifndef RIL_ATCI
#define RIL_ATCI "/dev/socket/rild-atci"
#endif
/* Which SIM side of the modem rild-atci speaks for: a slot from 0, unset for the first. */
#define RIL_ATCI_SIM "persist.vendor.service.atci.sim"
#define GS_BACKUP GS_PORT ".bak"
#define EMD_SERVICE "emdlogger1"
#define WWAN_LOG "/dev/wwanD0MDLog"
#define WWAN_SERVICE "mdl_coll"
#define ATCI_SOCKET "/dev/socket/adb_atci_socket"
#define ATCI_SERVICE "atcid-daemon-u"
#define MDM_SERVICE "md_monitor"
#define MDM_SECRET "GnoOEMrMmamimToNKdTReA"
#define IDLE_MS 20000
#define LINE_BYTES (160 * 1024)
#define NVRAM_MESSAGE_BYTES (0xFFFF + 1024)
#define RING_BYTES (4 << 20)
#define MAX_CLIENTS 4
#define MAX_EMD 24
/* Shorter than the app's 8 s wait for an answer, so the app learns why none came. */
#define AT_TIMEOUT_MS 7000
/* A logger answer without its own terminator is complete after this long without more. */
#define EMD_QUIET_MS 150
/* Time each stop command may take, and how long to wait for the previous helper. */
#define STOP_MS 1500
#define PREVIOUS_MS 60000
/* An agent-answered modem's log never pauses this long: the logger is restarted, at most this often. */
#define STALL_MS 30000
#define RESTART_MS 60000
#define MAX_RESTARTS 5

static volatile sig_atomic_t quit = 0;

/* Told to exit: anything waiting on the logger, the modem or md_monitor stops waiting at once (on a Dimensity 8400 a
 * start cut short after 4 s ran on for a minute holding its socket, so the next helper could not start).
 * [stopping]: the restore steps do wait, briefly. */
static volatile int stopping = 0;
static int aborted(void) { return quit && !stopping; }

/* The filter image sent (-filter: another of the modem's, e.g. md1_filter_PLS_PS_ONLY, the protocol stack without
 * L1), whether the engineering-message filter md1_emfilter follows it (-em), whether a log without an agent continues
 * (-keep), and a file the log is also written to (-dump; for working out formats, unused by the app). */
static const char *filter_name = "md1_filter";
static int em_filter = 0, keep_log = 0, dump_fd = -1;

static int64_t mono_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

/* Wall-clock ms: signalling timestamps, as the other helpers give theirs. */
static int64_t wall_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static int prop_is(const char *name, const char *value) {
    char v[PROP_VALUE_MAX] = "";
    __system_property_get(name, v);
    return strcmp(v, value) == 0;
}

static int service_running(const char *service) {
    char name[96];
    snprintf(name, sizeof name, "init.svc.%s", service);
    return prop_is(name, "running");
}

static void service(const char *verb, const char *name) {
    char command[128];
    snprintf(command, sizeof command, "%s %s >/dev/null 2>&1", verb, name);
    if (system(command) != 0) { /* the next step finds out */ }
}

/* ── What the app is told about the start ─────────────────────────────── */

static const char *mode = "none";
static char error_text[256] = "";
static char at_path[64] = "";

typedef struct { char cmd[48]; char reply[128]; } Emd;
static Emd emd_log[MAX_EMD];
static int emd_count = 0;

static void fail(const char *what) {
    /* Written only by the start thread. */
    if (!error_text[0]) snprintf(error_text, sizeof error_text, "%s", what);
    fprintf(stderr, "%s\n", what);
}

static void note(const char *fmt, const char *what, int a, int b);
static void note_text(const char *what, const char *text);

/* ── The log as it came ──────────────────────────────────────────────── */

static uint8_t *ring;
static int64_t total = 0;
static int64_t last_data = -1;
static int64_t rate_mark_at = 0, rate_mark_bytes = 0;
static double rate = 0;

/* The raw stream: 0 off, 1 the records, 2 every byte; and the app's last "diag". */
static int stream_level;
static int64_t stream_asked;

static void keep(const uint8_t *p, ssize_t n) {
    for (ssize_t i = 0; i < n;) {
        int64_t at = total % RING_BYTES;
        ssize_t room = (ssize_t)(RING_BYTES - at);
        ssize_t take = n - i < room ? n - i : room;
        memcpy(ring + at, p + i, (size_t)take);
        total += take;
        i += take;
    }
    last_data = mono_ms();
}


/* ── Frames and records ─────────────────────────────────────────────────
 * Everything the app reads is accessed under [lock]: the start (its own thread) parses the log while it waits for the
 * modem's answers, the main loop after that. */

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

#define FRAME_MAGIC 0x10EFCAACu
#define MAX_CODES 512
#define REC_MAX 4096
#define RECENT 1024
#define RECENT_MAX 16384

static uint32_t rd32le(const uint8_t *p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }
static uint16_t rd16le(const uint8_t *p) { return (uint16_t)(p[0] | (p[1] << 8)); }
static void wr16le(uint8_t *p, uint16_t v) { p[0] = v; p[1] = v >> 8; }
static void wr32le(uint8_t *p, uint32_t v) { p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24; }

/* How many of a logcode's last records are kept. The scheduler's (NL1 / EL1 DCI Info, and their PDCCHs) arrive about
 * seventy a second under load: sixteen covered only a quarter of a second. */
#define HIST_MAX 48
static int hist_of(uint16_t code) { return code == 0x9009 || code == 0x900C || code == 0x700A ? HIST_MAX : 16; }

typedef struct { uint16_t code; uint8_t type; uint32_t count; int64_t at; uint16_t len; uint8_t *data;
                 /* v17: NR L1's (0x9000…0x9FFF) last few too (v18: LTE's, 0x7000…0x7FFF, as well), oldest first from
                  * hist_next: one record per carrier, so with carrier aggregation the carriers do not crowd each
                  * other out (the app keeps the freshest of each). */
                 uint8_t *hist[HIST_MAX]; uint16_t hist_len[HIST_MAX], hist_cap[HIST_MAX]; int64_t hist_at[HIST_MAX]; int hist_next; } Rec;
static int by_carrier(uint16_t code) { return (code >> 12) == 0x9 || (code >> 12) == 0x7; }
static Rec recs[MAX_CODES];
static int rec_count = 0;

/* Each as long as it came (a SIP message is several KB), in wall time; the app builds logs from them. */
typedef struct { int64_t n; int64_t at; uint16_t len, cap; uint8_t *data; } Recent;
static Recent *recent;
static int64_t recent_next = 1;

static int64_t frames_total = 0, frames_bad = 0, records_total = 0;
static uint32_t type_counts[256];

/* The answer a request waits for: a record 0x12 of the expected answer type (or with its sequence number). */
static struct { int active, done, len; uint8_t seq, expect; uint8_t data[4096]; } waiting;

static int listed(uint16_t code, const uint16_t *ids, int n) {
    int lo = 0, hi = n - 1;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        if (ids[mid] == code) return 1;
        if (ids[mid] < code) lo = mid + 1; else hi = mid - 1;
    }
    return 0;
}

static void keep_recent(const uint8_t *p, int n) {
    Recent *r = &recent[recent_next % RECENT];
    if (n > RECENT_MAX) n = RECENT_MAX;
    if (r->cap < n) {
        uint8_t *grown = realloc(r->data, (size_t)n);
        if (!grown) return;
        r->data = grown;
        r->cap = (uint16_t)n;
    }
    r->n = recent_next++;
    r->at = wall_ms();
    r->len = (uint16_t)n;
    memcpy(r->data, p, (size_t)n);
}

/* Records where each one counts, not only the last: SIP, random access as the physical layer saw it and how long it took
 * (LTE's once a second, NR's per access), aggregated carriers. They pass like events. */
static int streamed(uint16_t code) {
    return code == 0x2000 || code == 0x7006 || code == 0x9006 || code == 0x7082 || code == 0x9082 || code == 0x7105;
}

static void keep_record(uint8_t type, uint16_t code, const uint8_t *p, int n) {
    Rec *r = NULL;
    for (int i = 0; i < rec_count; i++) if (recs[i].code == code && recs[i].type == type) { r = &recs[i]; break; }
    if (!r) {
        if (rec_count == MAX_CODES) return;
        r = &recs[rec_count++];
        r->code = code;
        r->type = type;
        r->data = malloc(REC_MAX);
        if (!r->data) { rec_count--; return; }
    }
    r->count++;
    r->at = mono_ms();
    r->len = (uint16_t)(n < REC_MAX ? n : REC_MAX);
    memcpy(r->data, p, r->len);
    if (by_carrier(code)) {
        int k = r->hist_next % hist_of(code);
        if (r->hist_cap[k] < r->len) {
            uint8_t *grown = realloc(r->hist[k], r->len);
            if (grown) { r->hist[k] = grown; r->hist_cap[k] = r->len; }
        }
        if (r->hist_cap[k] >= r->len) {
            r->hist_len[k] = r->len;
            r->hist_at[k] = r->at;
            memcpy(r->hist[k], p, r->len);
            r->hist_next++;
        }
    }
}

/* Agent engineering messages where each one counts: whole SIP messages (records 0x2000 have only their first lines)
 * and the IMS registration state. */
static const char *const AGENT_EM_NAMES[] = {"MSG_ID_EM_IMC_SIP_INFO_IND", "MSG_ID_EM_IMC_REG_INFO_IND", "MSG_ID_EM_IMC_PCSCF_INFO_IND"};
#define AGENT_EM_COUNT ((int)(sizeof AGENT_EM_NAMES / sizeof AGENT_EM_NAMES[0]))
/* Decoded for the app, the last of each kept like every message ("records"), not streamed: the speech codec's (about
 * fifty a second in a call), the network and cell the SIM is registered on, GSM's measurement report, radio link
 * counter, LAI, cell selection parameters, GPRS block/TBF stats and L1 Rx info, and 3G's camped cell, idle neighbours, connected pilot set, HS-DSCH serving cell, RRC state, mean transmit power,
 * HSPA stats and RLC throughput (Dimensity names FDD ones MSG_ID_FDD_EM_…, older modems may omit FDD_).
 * Also subscribed via md_monitor on Helio alongside MDM_EM_NAMES. */
#define WCDMA_EM(name) "MSG_ID_FDD_EM_" name, "MSG_ID_EM_" name
static const char *const AGENT_EM_KEPT[] = {
    "MSG_ID_EM_SPEECH_INFO_SPH_CODEC_IND", "MSG_ID_EM_RRM_MEASUREMENT_REPORT_INFO_IND", "MSG_ID_EM_RRM_RADIO_LINK_COUNTER_INFO_IND",
    "MSG_ID_EM_RAC_INFO_IND", "MSG_ID_EM_RRM_CELL_SELECT_PARA_INFO_IND",
    "MSG_ID_EM_RRM_LAI_INFO_IND", "MSG_ID_EM_MAC_BLK_INFO_IND", "MSG_ID_EM_MAC_TBF_INFO_IND", "MSG_ID_EM_GSM_RXD_INFO_IND",
    WCDMA_EM("CSCE_SERV_CELL_S_STATUS_IND"), WCDMA_EM("CSCE_NEIGH_CELL_S_STATUS_IND"),
    WCDMA_EM("MEME_DCH_UMTS_CELL_INFO_IND"), WCDMA_EM("MEME_DCH_H_SERVING_CELL_INFO_IND"),
    WCDMA_EM("URR_3G_GENERAL_STATUS_IND"), WCDMA_EM("UL1_RFPD_AVG_INFO_IND"),
    WCDMA_EM("UL1_HSPA_INFO_GROUP_IND"), WCDMA_EM("URLC_LAYER_TPUT_IND"),
};
#define AGENT_EM_KEPT_COUNT ((int)(sizeof AGENT_EM_KEPT / sizeof AGENT_EM_KEPT[0]))
static uint16_t agent_kept_ids[AGENT_EM_KEPT_COUNT];
static uint16_t agent_em_ids[AGENT_EM_COUNT];
static int agent_streamed(uint16_t msg) {
    for (int k = 0; k < AGENT_EM_COUNT; k++) if (agent_em_ids[k] && agent_em_ids[k] == msg) return 1;
    return 0;
}

static void keep_ota(uint32_t id, uint16_t module, uint32_t channel, const uint8_t *before, int before_len, const uint8_t *p, int n);

/* A trace record (type 0x15): u8 flag, u8 type (1 = an indexed trace), two bytes, then the trace as the classic log
 * has it (u32 id, u8 kind (0x0F: an over-the-air message), u8, u16 source module, its parameters, including the cell's
 * channel and PCI) and, after the four bytes 8F 9A 9A 8D ("peer" with its bits inverted), u16, the channel u32 (703
 * LTE RRC DL-DCCH, 1301 NR RRC DL-DCCH, 801 EPS NAS…: the OTA filter's ids), the length u16 and the message itself. */
static const uint8_t PEER[4] = {0x8F, 0x9A, 0x9A, 0x8D};
static int64_t dhl_total = 0, dhl_odd = 0;

/* 1 when the trace record holds an over-the-air message (kept), 0 for the rest (text traces). */
/* An awaited protocol-stack message (an NVRAM confirm to a request the app had injected): its number, the module it
 * passes between (source and destination both), the access byte its local parameters start with after their 4-byte
 * header. [data] gets the whole record. */
static struct { int active, done, len; uint16_t msg, module; uint8_t access; uint8_t *data; } prim_wait;

/* A protocol-stack message as it passed (record 0x15, kind 0): after the record's 8-byte head and, with flag 4, a
 * 4-byte caller address: u16 source module, u16 destination, u16 SAP (bit 15: inline, no buffers), u16 message,
 * u32 local parameters' length, u32 peer buffer's, two addresses; then the local parameters and the peer buffer. Under
 * [lock] (the log is fed under it). */
static void on_primitive(const uint8_t *p, int n) {
    int at = 8 + ((p[4] & 4) ? 4 : 0);
    if (n < at + 24) return;
    const uint8_t *h = p + at;
    if (prim_wait.active && !prim_wait.done && rd16le(h + 6) == prim_wait.msg && rd16le(h) == prim_wait.module &&
        rd16le(h + 2) == prim_wait.module && !(rd16le(h + 4) & 0x8000)) {
        uint32_t local = rd32le(h + 8), peer = rd32le(h + 12);
        if (local >= 5 && (int64_t)at + 24 + local + peer <= n && h[24 + 4] == prim_wait.access) {
            uint8_t *copy = malloc((size_t)n);
            if (copy) {
                memcpy(copy, p, (size_t)n);
                prim_wait.data = copy;
                prim_wait.len = n;
                prim_wait.done = 1;
            }
        }
    }
}

static int on_dhl(const uint8_t *p, int n) {
    dhl_total++;
    if (n >= 8 + 24 && p[5] == 0 && p[7] == (uint8_t)(p[4] ^ p[5] ^ p[6])) { on_primitive(p, n); return 0; }
    if (n < 8 + 8 + 12 || p[5] != 1) return 0;
    const uint8_t *b = p + 8;
    int len = n - 8;
    if (b[4] != 0x0F) return 0;
    for (int s = 8; s + 12 <= len; s++) {
        if (memcmp(b + s, PEER, 4) != 0) continue;
        int size = b[s + 10] | (b[s + 11] << 8);
        if (size == 0 || s + 12 + size > len) { dhl_odd++; return 0; }
        keep_ota(rd32le(b), rd16le(b + 6), rd32le(b + s + 6), b + 8, s - 8, b + s + 12, size);
        return 1;
    }
    return 0;
}

static void on_record_kept(const uint8_t *p, int n);

/* ── A call's packets ──
 * Record 0x2300 is an IMS bearer IP packet as it passes: u32 version (1), u32 kind (3 in the one record seen), u32
 * packet length, the packet. Record counts on a Dimensity 8400 (MT6899) suggest a call's RTP comes in them, though no
 * RTP-bearing record has been seen yet. The modem reports a call's bytes only when it ends; counted here, each stream
 * has them while it runs. Parsed strictly (IPv4 or IPv6 straight into UDP, RTP version 2, not RTCP), lengths from the
 * headers themselves (a record may hold only the packet's start). "rtp" returns the last such record whole, to verify
 * this. */
#define RTP_STREAMS 8
typedef struct {
    uint32_t ssrc, packets, cycles, ts;
    uint64_t bytes;
    int64_t first_ms, last_ms;
    uint16_t first_seq, last_seq;
    uint8_t used, stack, pt, kind;
} RtpStream;
static RtpStream rtp_streams[RTP_STREAMS];
static uint32_t ims_seen, ims_rtp;
static uint8_t rtp_sample[200];
static int rtp_sample_len;

static void ims_packet(const uint8_t *p, int n) {
    ims_seen++;
    if (n < 20 + 12 + 20 + 8 + 12) return;
    const uint8_t *b = p + 20 + 12;
    int left = n - 32, head;
    if ((b[0] >> 4) == 6) {
        if (left < 40 || b[6] != 17) return;
        head = 40;
    } else if ((b[0] >> 4) == 4) {
        head = (b[0] & 15) * 4;
        /* UDP, and not a later fragment of one. */
        if (head < 20 || left < head || b[9] != 17 || (b[6] & 0x1F) || b[7]) return;
    } else {
        return;
    }
    const uint8_t *u = b + head;
    left -= head;
    if (left < 8 + 12) return;
    int ulen = (u[4] << 8) | u[5];
    const uint8_t *r = u + 8;
    int pt = r[1] & 0x7F;
    if (ulen < 8 + 12 || (r[0] >> 6) != 2 || (pt >= 72 && pt <= 76)) return;
    int rtp_head = 12 + 4 * (r[0] & 15);
    if (r[0] & 0x10) {
        if (left - 8 < rtp_head + 4) return;
        rtp_head += 4 + 4 * ((r[rtp_head + 2] << 8) | r[rtp_head + 3]);
    }
    int payload = ulen - 8 - rtp_head;
    if (payload < 0) return;
    uint16_t seq = (uint16_t)((r[2] << 8) | r[3]);
    uint32_t ts = ((uint32_t)r[4] << 24) | (r[5] << 16) | (r[6] << 8) | r[7];
    uint32_t ssrc = ((uint32_t)r[8] << 24) | (r[9] << 16) | (r[10] << 8) | r[11];
    uint8_t stack = p[4] >> 4;
    int64_t now = mono_ms();
    RtpStream *s = NULL, *oldest = &rtp_streams[0];
    for (int i = 0; i < RTP_STREAMS; i++) {
        RtpStream *x = &rtp_streams[i];
        if (x->used && x->ssrc == ssrc && x->stack == stack) { s = x; break; }
        if (!x->used || (oldest->used && x->last_ms < oldest->last_ms)) oldest = x;
    }
    if (!s) {
        s = oldest;
        memset(s, 0, sizeof *s);
        s->used = 1;
        s->ssrc = ssrc;
        s->stack = stack;
        s->first_seq = s->last_seq = seq;
        s->first_ms = now;
    } else if ((uint16_t)(seq - s->last_seq) < 0x8000) {
        /* Forward (an out-of-order packet changes nothing here): past 65535 the numbers wrap. */
        if (seq < s->last_seq) s->cycles++;
        s->last_seq = seq;
    }
    s->pt = (uint8_t)pt;
    s->kind = p[20 + 4];
    s->ts = ts;
    s->packets++;
    s->bytes += (uint64_t)payload;
    s->last_ms = now;
    ims_rtp++;
    rtp_sample_len = n < (int)sizeof rtp_sample ? n : (int)sizeof rtp_sample;
    memcpy(rtp_sample, p, (size_t)rtp_sample_len);
}

/* A record for raw stream level 1: everything but text traces, agent answers and request marks. */
static void on_record(const uint8_t *p, int n) {
    uint8_t type = p[0];
    if (stream_level == 1) {
        int trace = type == 0x15 || (type == 0x14 && n >= 28 + 8 && p[24] == 0x15 && (int)(p[25] | (p[26] << 8) | (p[27] << 16)) == n - 24);
        if (trace) {
            records_total++;
            type_counts[type]++;
            if (type == 0x15 ? on_dhl(p, n) : on_dhl(p + 24, n - 24)) stream_keep(0x70, 0, p, n);
            return;
        }
        if (type != 0x12 && type != 0x17) stream_keep(0x70, 0, p, n);
    }
    on_record_kept(p, n);
}

static void on_record_kept(const uint8_t *p, int n) {
    uint8_t type = p[0];
    records_total++;
    type_counts[type]++;
    if (type == 0x12) {
        if (waiting.active && !waiting.done && n >= 12 &&
            ((waiting.expect && p[6] == waiting.expect) || (!waiting.expect && p[5] == waiting.seq))) {
            waiting.len = n < (int)sizeof waiting.data ? n : (int)sizeof waiting.data;
            memcpy(waiting.data, p, (size_t)waiting.len);
            waiting.done = 1;
        }
        return;
    }
    if (type == 0x17) return; /* the request marker */
    if (type == 0x15) { on_dhl(p, n); return; }
    /* An engineering message (type 0x13): source module is the u32 at 16, its number the one at 20, the lengths of
     * its parameters and of what follows them the two after; fields as md1_mdmlayout says. The last of each is kept
     * for the debug archive (2G and 3G measurements come this way), apart from the passing ones they would crowd out;
     * those that count each also pass. */
    if (type == 0x13 && n >= 28) {
        uint32_t msg = rd32le(p + 20);
        if (msg > 0xFFFF) return;
        keep_record(type, (uint16_t)msg, p, n);
        /* Also stream whole SIP (em_info == 107) without md1_mdmlayout. */
        if (agent_streamed((uint16_t)msg) || (n >= 60 && rd32le(p + 56) == 107)) keep_recent(p, n);
        return;
    }
    /* A trace record wrapped in an ICD one: 24 bytes on, its own type and length saying it fills the rest. */
    if (type == 0x14 && n >= 28 + 8 && p[24] == 0x15 && (int)(p[25] | (p[26] << 8) | (p[27] << 16)) == n - 24) { on_dhl(p + 24, n - 24); return; }
    if ((type == 0x11 || type == 0x20) && n >= 8) {
        uint16_t code = (uint16_t)(p[6] | (p[7] << 8));
        if (code == 0x2300 && type == 0x11) ims_packet(p, n);
        if (listed(code, RECORD_IDS, (int)(sizeof RECORD_IDS / sizeof RECORD_IDS[0]))) {
            keep_record(type, code, p, n);
            if (streamed(code)) keep_recent(p, n);
        } else {
            keep_recent(p, n);
        }
        return;
    }
    keep_recent(p, n);
}


/* ── The classic trace (a modem without the agent: Helio) ─────────────────
 * The modem's partition holds its own description of the trace, md1_mdmlayout (restored like the filter): which trace
 * records carry an over-the-air message and from which byte (#OTA_INFO: "NAME(id), OTA_MSG_OFFSET, n"), which
 * primitives are engineering messages (#MSG_INFO: "MSG_ID_NAME(id), field, offset, size"). In the log such a record
 * is 20 <kind> <u16 length> <4 bytes> and its body: kind 1 a trace (its id the first u32; at OTA_MSG_OFFSET u16 ×3
 * and the message's u16 length, then the message; the body padded to 4 bytes), kind 0 a primitive (source module u16
 * at 0, SIM 2's being SIM 1's + 1; message id u16 at 6; 20 bytes when it came without data). The log mixes these
 * records with L1's compact trace, so they are found by their expected shape rather than walked in sequence. Seen on
 * a Helio A22 (MT6761, LR12A) with the PS-only filter and the EM filter from its own partition. */

typedef struct { uint32_t id; uint16_t off; } OtaKind;
static OtaKind *ota_kinds;
static int ota_kind_count = 0;
static uint16_t *em_ids;
static int em_id_count = 0;
static volatile int classic = 0;

typedef struct { uint16_t msg, module; int64_t at; uint16_t len, cap; uint8_t *data; } EmRec;
#define MAX_EM 256
#define EM_MAX_BYTES 16384
#define EM_RING 512
#define EM_RING_BYTES 512
static EmRec ems[MAX_EM];
static int em_count = 0;
static int64_t em_total = 0;

/* Small engineering messages also go into a ring as they come (random access steps come several at once, and the app
 * must see each, not only the last): {"cmd":"emlog","since":N}. */
typedef struct { int64_t n, at; uint16_t msg, module, len; uint8_t data[EM_RING_BYTES]; } EmEvent;
static EmEvent *em_ring;
static int64_t em_next = 1;


/* Each message as long as it came (a capability is several KB). [channel]: the OTA id an agent's record names (0 in
 * the classic trace, whose trace id implies it); [before]: its parameters. */
#define OTA_MAX 32768
#define OTA_BEFORE 32
typedef struct { int64_t n, at; uint32_t id, channel; uint16_t module, len, cap, before_len; uint8_t before[OTA_BEFORE]; uint8_t *data; } OtaRec;
#define OTA_RING 512
static OtaRec *otas;
static int64_t ota_next = 1;

static uint8_t *cbuf;
static int clen = 0;
#define CBUF (1 << 17)
#define MAX_RECORD 4096

static int cmp_ota(const void *a, const void *b) {
    uint32_t x = ((const OtaKind *)a)->id, y = ((const OtaKind *)b)->id;
    return x < y ? -1 : x > y;
}

static int cmp_u16(const void *a, const void *b) { return (int)*(const uint16_t *)a - (int)*(const uint16_t *)b; }

static const OtaKind *ota_kind(uint32_t id) {
    int lo = 0, hi = ota_kind_count - 1;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        if (ota_kinds[mid].id == id) return &ota_kinds[mid];
        if (ota_kinds[mid].id < id) lo = mid + 1; else hi = mid - 1;
    }
    return NULL;
}

static void keep_em(uint16_t msg, uint16_t module, const uint8_t *p, int n) {
    if (n > EM_MAX_BYTES) n = EM_MAX_BYTES;
    if (em_ring && n <= EM_RING_BYTES) {
        EmEvent *e = &em_ring[em_next % EM_RING];
        e->n = em_next++;
        e->at = wall_ms();
        e->msg = msg;
        e->module = module;
        e->len = (uint16_t)n;
        memcpy(e->data, p, (size_t)n);
    }
    EmRec *r = NULL;
    for (int i = 0; i < em_count; i++) if (ems[i].msg == msg && ems[i].module == module) { r = &ems[i]; break; }
    if (!r) {
        if (em_count == MAX_EM) return;
        r = &ems[em_count];
        memset(r, 0, sizeof *r);
        r->msg = msg;
        r->module = module;
        em_count++;
    }
    if (r->cap < n) {
        /* Each message as long as it comes (EL1 status 920 bytes, L2's 11 KB). */
        uint8_t *grown = realloc(r->data, (size_t)n);
        if (!grown) return;
        r->data = grown;
        r->cap = (uint16_t)n;
    }
    r->at = mono_ms();
    r->len = (uint16_t)n;
    memcpy(r->data, p, (size_t)n);
    em_total++;
}

static void keep_ota(uint32_t id, uint16_t module, uint32_t channel, const uint8_t *before, int before_len, const uint8_t *p, int n) {
    OtaRec *r = &otas[ota_next % OTA_RING];
    if (n > OTA_MAX) n = OTA_MAX;
    if (r->cap < n) {
        uint8_t *grown = realloc(r->data, (size_t)n);
        if (!grown) return;
        r->data = grown;
        r->cap = (uint16_t)n;
    }
    r->n = ota_next++;
    r->at = wall_ms();
    r->id = id;
    r->channel = channel;
    r->module = module;
    r->before_len = (uint16_t)(before_len < OTA_BEFORE ? before_len : OTA_BEFORE);
    if (r->before_len) memcpy(r->before, before, r->before_len);
    r->len = (uint16_t)n;
    memcpy(r->data, p, (size_t)n);
}

static void classic_scan(const uint8_t *p, ssize_t n) {
    if (n > CBUF) { p += n - CBUF; n = CBUF; }
    if (clen + n > CBUF) { int drop = clen + (int)n - CBUF; memmove(cbuf, cbuf + drop, (size_t)(clen - drop)); clen -= drop; }
    memcpy(cbuf + clen, p, (size_t)n);
    clen += (int)n;
    int i = 0;
    while (i + 8 <= clen) {
        if (cbuf[i] != 0x20 || cbuf[i + 1] > 1) { i++; continue; }
        int len = cbuf[i + 2] | (cbuf[i + 3] << 8);
        if (len < 8 || len > MAX_RECORD) { i++; continue; }
        if (i + 8 + len > clen) {
            if (clen - i < 8 + MAX_RECORD) break; /* the rest comes with the next read */
            i++;
            continue;
        }
        const uint8_t *r = cbuf + i + 8;
        if (cbuf[i + 1] == 1) {
            const OtaKind *k = ota_kind(rd32le(r));
            if (k && k->off + 8 <= len) {
                int pdu = r[k->off + 6] | (r[k->off + 7] << 8);
                if (pdu > 0 && k->off + 8 + pdu <= len && len - (k->off + 8 + pdu) < 4) {
                    keep_ota(k->id, (uint16_t)(r[6] | (r[7] << 8)), rd16le(r + k->off + 2), NULL, 0, r + k->off + 8, pdu);
                    if (stream_level == 1) stream_keep(0x73, 0, cbuf + i, 8 + len);
                    i += 8 + len;
                    continue;
                }
            }
        } else if (len > 20) {
            uint16_t msg = (uint16_t)(r[6] | (r[7] << 8));
            if (listed(msg, em_ids, em_id_count)) {
                keep_em(msg, (uint16_t)(r[0] | (r[1] << 8)), r, len);
                if (stream_level == 1) stream_keep(0x73, 0, cbuf + i, 8 + len);
                i += 8 + len;
                continue;
            }
        }
        i++;
    }
    if (i > 0) { memmove(cbuf, cbuf + i, (size_t)(clen - i)); clen -= i; }
}

static int parse_layout(const char *path);

/* Loads the layout from the partition (stored beside the helper, readable by the app: it names what is passed on). */
static int load_layout(void) {
    if (ota_kinds && em_ids && (ota_kind_count || em_id_count)) return 0;
    char path[200] = "/data/local/tmp/efira-md1_mdmlayout.bin", self[160];
    ssize_t l = readlink("/proc/self/exe", self, sizeof self - 1);
    if (l > 0) { self[l] = 0; char *slash = strrchr(self, '/'); if (slash) { *slash = 0; snprintf(path, sizeof path, "%s/md1_mdmlayout.bin", self); } }
    void *lib = dlopen("libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/system/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/vendor/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/system/lib/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/vendor/lib/libccci_util_sys.so", RTLD_NOW);
    int (*restore)(const char *, const char *) = lib ? (int (*)(const char *, const char *))dlsym(lib, "restore_image_from_pt") : NULL;
    if (restore) restore("md1_mdmlayout", path);
    if (lib) dlclose(lib);
    chmod(path, 0644);
    return parse_layout(path);
}

/* ── The modem's database (its NVRAM records, structures and message numbers, for the app) ──
 * The modem's partition (md1img) holds its images one after another, each behind a header: u32 0x58881688, u32 data
 * length, char name[32], u32 load address, u32 mode; an extended header (u32 0x58891689 at 48) gives the header's own
 * length at 52 and the alignment of the data at 68 (16 without it). The database is the image whose data starts with
 * "CATD": restore_image_from_pt gives it by name where the name is known, else the partition is read for it. */
static int is_database(const char *path) {
    uint8_t head[4];
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    int ok = read(fd, head, 4) == 4 && !memcmp(head, "CATD", 4);
    close(fd);
    return ok;
}

static int modem_partition(char *out, size_t size) {
    char slot[PROP_VALUE_MAX] = "";
    __system_property_get("ro.boot.slot_suffix", slot);
    static const char *const dirs[] = {"/dev/block/by-name/", "/dev/block/platform/bootdevice/by-name/"};
    for (int i = 0; i < 2; i++) {
        snprintf(out, size, "%smd1img%s", dirs[i], slot);
        if (access(out, R_OK) == 0) return 0;
        snprintf(out, size, "%smd1img", dirs[i]);
        if (access(out, R_OK) == 0) return 0;
    }
    return -1;
}

/* Writes the database to [path]; [names] gets the partition's image names ("name:length,…") when it was read. 0 or −1. */
static int restore_database(const char *path, char *names, size_t names_size) {
    names[0] = 0;
    void *lib = dlopen("libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/system/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/vendor/lib64/libccci_util_sys.so", RTLD_NOW);
    int (*restore)(const char *, const char *) = lib ? (int (*)(const char *, const char *))dlsym(lib, "restore_image_from_pt") : NULL;
    unlink(path);
    if (restore) restore("md1_mddb", path);
    if (lib) dlclose(lib);
    if (is_database(path)) { chmod(path, 0644); return 0; }
    unlink(path);
    char part[96];
    if (modem_partition(part, sizeof part) != 0) return -1;
    int fd = open(part, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    int64_t at = 0, best_at = -1;
    uint32_t best_len = 0;
    size_t used = 0;
    for (int images = 0; images < 64; images++) {
        uint8_t head[512];
        if (pread(fd, head, sizeof head, at) != (ssize_t)sizeof head || rd32le(head) != 0x58881688u) break;
        uint32_t length = rd32le(head + 4), header = 512, align = 16;
        if (rd32le(head + 48) == 0x58891689u) {
            if (rd32le(head + 52) >= 64 && rd32le(head + 52) <= 4096) header = rd32le(head + 52);
            if (rd32le(head + 68) >= 1 && rd32le(head + 68) <= 65536) align = rd32le(head + 68);
        }
        char name[33];
        memcpy(name, head + 8, 32);
        name[32] = 0;
        for (char *c = name; *c; c++) if ((unsigned char)*c < 0x20 || *c == '"' || *c == '\\') *c = '?';
        int wrote = snprintf(names + used, names_size - used, "%s%s:%u", used ? "," : "", name, length);
        if (wrote > 0 && (size_t)wrote < names_size - used) used += (size_t)wrote;
        uint8_t magic[4];
        if (pread(fd, magic, 4, at + header) == 4 && !memcmp(magic, "CATD", 4) && !strstr(name, "meta") && length > best_len) {
            best_at = at + header;
            best_len = length;
        }
        at += header + ((int64_t)length + align - 1) / align * align;
    }
    int ok = -1;
    if (best_at >= 0) {
        int out = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
        if (out >= 0) {
            uint8_t chunk[65536];
            uint32_t left = best_len;
            int64_t from = best_at;
            while (left > 0) {
                ssize_t n = pread(fd, chunk, left < sizeof chunk ? left : sizeof chunk, from);
                if (n <= 0 || write(out, chunk, (size_t)n) != n) break;
                left -= (uint32_t)n;
                from += n;
            }
            close(out);
            if (left == 0) { chmod(path, 0644); ok = 0; } else unlink(path);
        }
    }
    close(fd);
    return ok;
}

/* What md_monitor is asked for (its traps): the engineering messages the app reads, by name (their ids differ between
 * modem builds; the layout names them), and the signalling of the over-the-air channels below (#GLOBAL_ID). */
static const char *const MDM_EM_NAMES[] = {
    "MSG_ID_EM_EL1_STATUS_IND",                     /* each LTE carrier: levels per RX, CQI, rank, MCS, rates, uplink */
    "MSG_ID_EM_ERRC_MOB_MEAS_INTRARAT_INFO_IND",    /* the serving cell as RRC measures it and the LTE neighbours */
    "MSG_ID_EM_ERRC_SERVING_INFO_IND",              /* cell identity, tracking area, uplink EARFCN */
    "MSG_ID_EM_EMAC_RACH_TRIGGER_IND",              /* the random access, step by step */
    "MSG_ID_EM_EMAC_MSG2_REPORT_IND",
    "MSG_ID_EM_EMAC_MSG4_REPORT_IND",
    "MSG_ID_EM_EMAC_RACH_FINISH_IND",
    "MSG_ID_EM_EMAC_RACH_SUCCESS_IND",
    "MSG_ID_EM_EMAC_RACH_FAILURE_IND",
    "MSG_ID_EM_EMAC_OV_STATUS_500_IND",             /* MAC: bits each way, CRC and HARQ counts, SCells' states */
    "MSG_ID_EM_UPCM_PS_TPUT_INFO_IND",              /* the data's own rate each way */
    "MSG_ID_EM_EMAC_DL_TBS_REPORT_IND",             /* the MAC's last 400 downlink blocks, their sizes (12.8 KB) */
};
#define MDM_EM_COUNT ((int)(sizeof MDM_EM_NAMES / sizeof MDM_EM_NAMES[0]))
static uint16_t mdm_em_ids[MDM_EM_COUNT];

/* LTE RRC (BCCH-BCH … MCCH) and EPS NAS (protected and plain); of 2G, RR, GPRS RLC/MAC control and the NAS of both domains
 * (MM, CC and supplementary services, GMM, SM; no SMS), as the app's signalling decoder reads them. */
static const char *const MDM_OTA_PREFIXES[] = {
    "PROTOCOL_SECTION__LTE_RRC_", "PROTOCOL_SECTION__NAS_EPS", "PROTOCOL_SECTION__RR(", "PROTOCOL_SECTION__RR_",
    "PROTOCOL_SECTION__GSM_RLCMAC_", "PROTOCOL_SECTION__NAS(", "PROTOCOL_SECTION__NAS_MM_", "PROTOCOL_SECTION__NAS_CC_",
    "PROTOCOL_SECTION__NAS_CISS_", "PROTOCOL_SECTION__NAS_GMM_", "PROTOCOL_SECTION__NAS_SM(",
};
#define MDM_OTA_MAX 48
static uint32_t mdm_ota_ids[MDM_OTA_MAX];
static int mdm_ota_count = 0;

/* L1 messages md_monitor omits for one SIM (on a Helio A22 SIM 1's EL1 status never reaches it, under load either) go
 * to the RIL instead when requested as MediaTek's engineering mode does: `AT+EINFO=<flag|8>,<EM index>,0` on that SIM's channel,
 * after which the modem sends `+ENWINFO: <EM index>,<hex of the message from byte 28>` to rild. rild writes the line
 * to the radio log ("[<slot>] AT< +ENWINFO: …", tag AT, cut at 1023 characters: an EL1 status keeps its carriers and
 * downlink, not its uplink), where the helper reads it. A message's EM index comes from #MSG_EM_ID_MAPPING. */
static const char *const EINFO_NAMES[] = {
    "MSG_ID_EM_EL1_STATUS_IND",          /* carriers, downlink: CQI, rank, MCS, RBs, modulation, BLER, rate */
    "MSG_ID_EM_EL1_CIQ_PUSCH_IND",       /* PUSCH power, transmissions, the CSI reports' rank and CQI */
    "MSG_ID_EM_EL1_STATUS_UL_TPUT_IND",  /* the uplink's rate */
    "MSG_ID_EM_EL1_STATUS_PUSCH_RPT_IND", /* PUSCH transmissions one by one: RBs, modulation, TB, power (some 11 fit) */
};
#define EINFO_COUNT ((int)(sizeof EINFO_NAMES / sizeof EINFO_NAMES[0]))
static uint16_t einfo_msgs[EINFO_COUNT];
static int einfo_types[EINFO_COUNT];
static uint16_t sim2_module = 0;   /* a module #SIM2_INFO lists: what the app reads as SIM 2 */
static void start_einfo(void);

/* Whether a #MSG_INFO line is one of the messages the helper passes on (its name before the bracket). */
static int wanted_message(const char *line, size_t n) {
    for (int k = 0; k < MDM_EM_COUNT; k++) if (strlen(MDM_EM_NAMES[k]) == n && !strncmp(line, MDM_EM_NAMES[k], n)) return 1;
    for (int k = 0; k < EINFO_COUNT; k++) if (strlen(EINFO_NAMES[k]) == n && !strncmp(line, EINFO_NAMES[k], n)) return 1;
    /* For an agent's messages, only the strings' first characters (the registration's run to about 1400 lines). */
    const char *element = strchr(line, '[');
    if (element && strncmp(element, "[0]", 3)) return 0;
    for (int k = 0; k < AGENT_EM_COUNT; k++) if (strlen(AGENT_EM_NAMES[k]) == n && !strncmp(line, AGENT_EM_NAMES[k], n)) return 1;
    for (int k = 0; k < AGENT_EM_KEPT_COUNT; k++) if (strlen(AGENT_EM_KEPT[k]) == n && !strncmp(line, AGENT_EM_KEPT[k], n)) return 1;
    return 0;
}

/* The layout is parsed here anyway in a fraction of a second, while the app takes 64–122 s for all 7.4 MB on a Helio
 * A22. So the lines the app reads (section heads, OTA kinds, channel names, the fields of passed-on messages, SIM 2's
 * modules: about 0.9 MB) are also written beside it as "<name>.app.txt", whole or not at all (written aside, then
 * renamed). */
static int parse_layout(const char *path) {
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    char line[512], app_path[220], app_tmp[230];
    snprintf(app_path, sizeof app_path, "%s", path);
    char *dot = strrchr(app_path, '.');
    if (dot && !strcmp(dot, ".bin")) *dot = 0;
    strncat(app_path, ".app.txt", sizeof app_path - strlen(app_path) - 1);
    snprintf(app_tmp, sizeof app_tmp, "%s.new", app_path);
    FILE *app = fopen(app_tmp, "w");
    if (app) fputs("###### VER 2.0 ######\n", app);
    int capacity_ota = 1024, capacity_em = 1024, section = 0;
    ota_kinds = malloc(sizeof(OtaKind) * (size_t)capacity_ota);
    em_ids = malloc(sizeof(uint16_t) * (size_t)capacity_em);
    if (!ota_kinds || !em_ids) { fclose(f); if (app) { fclose(app); unlink(app_tmp); } return -1; }
    while (fgets(line, sizeof line, f)) {
        if (line[0] == '#') {
            section = !strncmp(line, "#OTA_INFO", 9) ? 1 : !strncmp(line, "#MSG_INFO", 9) ? 2 : !strncmp(line, "#GLOBAL_ID", 10) ? 3
                : !strncmp(line, "#MSG_EM_ID_MAPPING", 18) ? 4 : !strncmp(line, "#SIM2_INFO", 10) ? 5
                /* (and not "#PEER_INFO_WITHOUT_HEADER") */
                : !strncmp(line, "#PEER_INFO", 10) && line[10] != '_' ? 6 : 0;
            if (app && (section == 1 || section == 2 || section == 3 || section == 5 || section == 6)) fputs(line, app);
            continue;
        }
        if (section == 6) {
            /* Where what follows a message's parameters begins, per message, in a section of its own. */
            char *bracket = strchr(line, '(');
            if (app && bracket && wanted_message(line, (size_t)(bracket - line))) fputs(line, app);
            continue;
        }
        if (app && (section == 3 || section == 5)) fputs(line, app);
        if (app && section == 1 && strstr(line, ", OTA_MSG_OFFSET, ")) fputs(line, app);
        if (app && section == 2) {
            char *bracket = strchr(line, '(');
            if (bracket && wanted_message(line, (size_t)(bracket - line))) fputs(line, app);
        }
        if (section == 4) {
            /* "16370, 249": a message and its EM index */
            unsigned long msg = strtoul(line, NULL, 10);
            char *comma = strchr(line, ',');
            for (int k = 0; comma && k < EINFO_COUNT; k++) if (einfo_msgs[k] && einfo_msgs[k] == msg) einfo_types[k] = (int)strtol(comma + 1, NULL, 10);
            continue;
        }
        if (section == 5) {
            unsigned long module = strtoul(line, NULL, 10);
            if (!sim2_module && module > 0 && module <= 0xFFFF) sim2_module = (uint16_t)module;
            continue;
        }
        char *open_ = strchr(line, '('), *close_ = open_ ? strchr(open_, ')') : NULL;
        if (!open_ || !close_) continue;
        unsigned long id = strtoul(open_ + 1, NULL, 10);
        if (section == 3) {
            for (size_t k = 0; k < sizeof MDM_OTA_PREFIXES / sizeof MDM_OTA_PREFIXES[0]; k++) {
                size_t n = strlen(MDM_OTA_PREFIXES[k]);
                if (strncmp(line, MDM_OTA_PREFIXES[k], n) || mdm_ota_count == MDM_OTA_MAX) continue;
                int seen = 0;
                for (int i = 0; i < mdm_ota_count; i++) if (mdm_ota_ids[i] == id) seen = 1;
                if (!seen) mdm_ota_ids[mdm_ota_count++] = (uint32_t)id;
            }
            continue;
        }
        if (section == 2 && id <= 0xFFFF) {
            size_t n = (size_t)(open_ - line);
            for (int k = 0; k < MDM_EM_COUNT; k++)
                if (strlen(MDM_EM_NAMES[k]) == n && !strncmp(line, MDM_EM_NAMES[k], n)) mdm_em_ids[k] = (uint16_t)id;
            for (int k = 0; k < EINFO_COUNT; k++)
                if (strlen(EINFO_NAMES[k]) == n && !strncmp(line, EINFO_NAMES[k], n)) einfo_msgs[k] = (uint16_t)id;
            for (int k = 0; k < AGENT_EM_COUNT; k++)
                if (strlen(AGENT_EM_NAMES[k]) == n && !strncmp(line, AGENT_EM_NAMES[k], n)) agent_em_ids[k] = (uint16_t)id;
            for (int k = 0; k < AGENT_EM_KEPT_COUNT; k++)
                if (strlen(AGENT_EM_KEPT[k]) == n && !strncmp(line, AGENT_EM_KEPT[k], n)) agent_kept_ids[k] = (uint16_t)id;
        }
        if (section == 1) {
            char *at = strstr(close_, ", OTA_MSG_OFFSET, ");
            if (!at || ota_kind_count == capacity_ota) continue;
            ota_kinds[ota_kind_count].id = (uint32_t)id;
            ota_kinds[ota_kind_count].off = (uint16_t)strtoul(at + 18, NULL, 10);
            ota_kind_count++;
        } else if (section == 2 && id <= 0xFFFF) {
            if (em_id_count && em_ids[em_id_count - 1] == (uint16_t)id) continue; /* a message's fields come together */
            if (em_id_count == capacity_em) continue;
            em_ids[em_id_count++] = (uint16_t)id;
        }
    }
    fclose(f);
    if (app) {
        int ok = !ferror(app);
        ok &= fclose(app) == 0;
        if (ok && !rename(app_tmp, app_path)) chmod(app_path, 0644);
        else unlink(app_tmp);
    }
    qsort(ota_kinds, (size_t)ota_kind_count, sizeof(OtaKind), cmp_ota);
    qsort(em_ids, (size_t)em_id_count, sizeof(uint16_t), cmp_u16);
    int k = 0;
    for (int i = 0; i < em_id_count; i++) if (!k || em_ids[k - 1] != em_ids[i]) em_ids[k++] = em_ids[i];
    em_id_count = k;
    return ota_kind_count > 0 || em_id_count > 0 ? 0 : -1;
}

/* ── The vendor's modem monitor (Helio) ──────────────────────────────────────────────
 *
 * md_monitor's command socket uses MCP frames: AE CD E8 F4, a little-endian u16 kind, a little-endian u32 length,
 * then the data. Commands are NUL-terminated JSON (0x5775); replies are 0x5875. Trap frames delivered to the client
 * use kind 0xCAAC. Their body is one or more [u8 trap kind, u32 length, raw data] records. EM is kind 3, and its raw
 * data is the complete primitive: source module at 0, message id at 6, md1_mdmlayout fields at their named offsets.
 *
 * Subscriptions name a trap kind and an id: "EM" (kind 3) a message id of #MSG_INFO, "OTA" (kind 2) a channel of
 * #GLOBAL_ID (703 = LTE RRC DL-DCCH, 801 = plain EPS NAS…); a trace id is refused (ret 12), as are "IP" and "ALL". An
 * OTA trap's raw data is the classic trace's record body: the trace id at 0, the source module at 6, at the trace's
 * OTA_MSG_OFFSET four u16 (4, the channel, 0, the message's length) and the message, the body padded past it. Each
 * subscription enables its message in the modem's EM filter (md_monitor's Filter_EnableEM), so messages the phone's
 * own logging leaves off arrive too. Seen on a Helio A22 (MT6761): EL1 status about once a second on the SIM whose
 * radio is on, neighbours every 5 s, random access step by step, RRC and NAS as they pass.
 *
 * The server accepts sessions only from a short built-in MediaTek client allowlist. This root-only helper has no
 * Android package identity, so it uses the engineering mode's client identity and vendor protocol secret solely for the fixed list of
 * read-only subscriptions above (MDM_EM_NAMES, MDM_OTA_PREFIXES). Neither value is accepted from the app or exposed as
 * a general command.
 */
#define MCP_MAGIC 0xF4E8CDAEu
#define MCP_REQUEST 0x5775u
#define MCP_RESPONSE 0x5875u
#define MCP_TRAPS 0xCAACu
#define MDM_STREAM_BYTES (1 << 17)

static int mdm_command_fd = -1, mdm_listener = -1;
static volatile int mdm_data_fd = -1;
static unsigned long long mdm_session = 0;
static int mdm_started = 0;
static uint8_t mdm_stream[MDM_STREAM_BYTES];
static int mdm_stream_len = 0;

static int abstract_socket(const char *name, int server) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t n = strlen(name);
    if (n > sizeof a.sun_path - 2) { close(fd); errno = ENAMETOOLONG; return -1; }
    memcpy(a.sun_path + 1, name, n);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
    int r = server ? bind(fd, (struct sockaddr *)&a, alen) : connect(fd, (struct sockaddr *)&a, alen);
    if (r < 0 || (server && listen(fd, 1) < 0)) { int e = errno; close(fd); errno = e; return -1; }
    return fd;
}

static int mdm_all(int fd, void *data, size_t n, int writing, int timeout_ms) {
    uint8_t *p = data;
    int64_t until = mono_ms() + timeout_ms;
    while (n) {
        ssize_t k = writing ? write(fd, p, n) : read(fd, p, n);
        if (k > 0) { p += k; n -= (size_t)k; continue; }
        if (k == 0) return -1;
        if (errno == EINTR) continue;
        if (errno != EAGAIN && errno != EWOULDBLOCK) return -1;
        int left = (int)(until - mono_ms());
        if (left <= 0 || aborted()) return -1;
        struct pollfd pf = {fd, writing ? POLLOUT : POLLIN, 0};
        if (poll(&pf, 1, left < 200 ? left : 200) < 0 && errno != EINTR) return -1;
    }
    return 0;
}

static int mdm_exchange(const char *json, char *reply, size_t reply_size) {
    uint8_t h[10] = {0xAE, 0xCD, 0xE8, 0xF4};
    size_t json_len = strlen(json) + 1; /* the NUL is part of MCP's payload */
    int wait = stopping ? STOP_MS : 5000;
    if (mdm_command_fd < 0 || json_len > 65535 || reply_size < 2) return -1;
    wr16le(h + 4, MCP_REQUEST);
    wr32le(h + 6, (uint32_t)json_len);
    if (mdm_all(mdm_command_fd, h, sizeof h, 1, wait) || mdm_all(mdm_command_fd, (void *)json, json_len, 1, wait) ||
        mdm_all(mdm_command_fd, h, sizeof h, 0, wait)) return -1;
    uint32_t n = rd32le(h + 6);
    if (rd32le(h) != MCP_MAGIC || rd16le(h + 4) != MCP_RESPONSE || n >= reply_size) return -1;
    if (mdm_all(mdm_command_fd, reply, n, 0, wait)) return -1;
    reply[n] = 0;
    return strstr(reply, "\"ret\":0") ? 0 : -1;
}

static int mdm_call(const char *api, const char *method, unsigned long long doer, const char *arg,
                    char *reply, size_t reply_size) {
    char json[1024];
    int n = snprintf(json, sizeof json,
                     "{\"api\":\"%s\",\"method\":\"%s\",\"version\":1,\"secret\":\"%s\",\"doerId\":%llu,\"arg\":%s}",
                     api, method, MDM_SECRET, doer, arg);
    return n > 0 && n < (int)sizeof json ? mdm_exchange(json, reply, reply_size) : -1;
}

static void stop_md_monitor(void) {
    char reply[1024], arg[128];
    if (mdm_command_fd >= 0 && mdm_session) {
        snprintf(arg, sizeof arg, "{\"sessionId\":%llu}", mdm_session);
        mdm_call("MDMonitor.Trap", "disable", mdm_session, arg, reply, sizeof reply);
        mdm_call("MDMonitor.Session", "close", mdm_session, arg, reply, sizeof reply);
    }
    int data = mdm_data_fd;
    mdm_data_fd = -1;
    if (data >= 0) close(data);
    if (mdm_listener >= 0) close(mdm_listener);
    if (mdm_command_fd >= 0) close(mdm_command_fd);
    mdm_listener = mdm_command_fd = -1;
    mdm_session = 0;
    mdm_stream_len = 0;
    if (mdm_started) { service("stop", MDM_SERVICE); mdm_started = 0; }
}

static int start_md_monitor(void) {
    mdm_command_fd = abstract_socket(MDM_SOCKET, 0);
    if (mdm_command_fd < 0 && !service_running(MDM_SERVICE)) {
        service("start", MDM_SERVICE);
        mdm_started = 1;
        for (int i = 0; i < 25 && mdm_command_fd < 0 && !aborted(); i++) {
            usleep(200000);
            mdm_command_fd = abstract_socket(MDM_SOCKET, 0);
        }
    }
    if (mdm_command_fd < 0) { note("%s: no command socket", "md_monitor", 0, 0); stop_md_monitor(); return -1; }
    if (load_layout() != 0) { note("%s: no layout", "md_monitor", 0, 0); stop_md_monitor(); return -1; }
    fcntl(mdm_command_fd, F_SETFL, fcntl(mdm_command_fd, F_GETFL) | O_NONBLOCK);

    char reply[2048] = "";
    if (mdm_call("MDMonitor.Session", "create", 0,
                 "{\"client_package\":\"com.mediatek.engineermode\"}", reply, sizeof reply)) {
        /* Note the reply, so the archive tells a refusal from a service speaking another protocol. */
        note_text("md_monitor refused the session", reply);
        stop_md_monitor();
        return -1;
    }
    const char *id = strstr(reply, "\"sessionId\":");
    mdm_session = id ? strtoull(id + 12, NULL, 10) : 0;
    if (!mdm_session) { stop_md_monitor(); return -1; }

    char receiver[64], arg[512];
    snprintf(receiver, sizeof receiver, "efira_mdm_%ld", (long)getpid());
    mdm_listener = abstract_socket(receiver, 1);
    if (mdm_listener < 0) { stop_md_monitor(); return -1; }
    snprintf(arg, sizeof arg, "{\"sessionId\":%llu,\"server_name\":\"%s\"}", mdm_session, receiver);
    if (mdm_call("MDMonitor.Trap.Receiver", "set", mdm_session, arg, reply, sizeof reply)) {
        stop_md_monitor();
        return -1;
    }
    /* One at a time: a build lacking one of the messages still gives the others. */
    int em_ok = 0, ota_ok = 0;
    for (int k = 0; k < MDM_EM_COUNT; k++) {
        if (!mdm_em_ids[k] || aborted()) continue;
        snprintf(arg, sizeof arg, "{\"sessionId\":%llu,\"type\":\"EM\",\"msgId\":%u}", mdm_session, mdm_em_ids[k]);
        if (!mdm_call("MDMonitor.Trap", "subscribe", mdm_session, arg, reply, sizeof reply)) em_ok++;
    }
    for (int k = 0; k < AGENT_EM_KEPT_COUNT; k++) {
        if (!agent_kept_ids[k] || aborted()) continue;
        snprintf(arg, sizeof arg, "{\"sessionId\":%llu,\"type\":\"EM\",\"msgId\":%u}", mdm_session, agent_kept_ids[k]);
        if (!mdm_call("MDMonitor.Trap", "subscribe", mdm_session, arg, reply, sizeof reply)) em_ok++;
    }
    for (int k = 0; k < mdm_ota_count && !aborted(); k++) {
        snprintf(arg, sizeof arg, "{\"sessionId\":%llu,\"type\":\"OTA\",\"msgId\":%u}", mdm_session, mdm_ota_ids[k]);
        if (!mdm_call("MDMonitor.Trap", "subscribe", mdm_session, arg, reply, sizeof reply)) ota_ok++;
    }
    if (!em_ok && !ota_ok) {
        note("%s: no subscription taken", "md_monitor", 0, 0);
        stop_md_monitor();
        return -1;
    }
    snprintf(arg, sizeof arg, "{\"sessionId\":%llu}", mdm_session);
    if (mdm_call("MDMonitor.Trap", "enable", mdm_session, arg, reply, sizeof reply)) {
        stop_md_monitor();
        return -1;
    }
    struct pollfd pf = {mdm_listener, POLLIN, 0};
    int came = 0;
    for (int i = 0; i < 25 && !came && !aborted(); i++) came = poll(&pf, 1, 200) > 0;
    if (!came || (mdm_data_fd = accept4(mdm_listener, NULL, NULL, SOCK_CLOEXEC)) < 0) {
        stop_md_monitor();
        return -1;
    }
    fcntl(mdm_data_fd, F_SETFL, fcntl(mdm_data_fd, F_GETFL) | O_NONBLOCK);
    pthread_mutex_lock(&lock);
    classic = 1; /* layout-backed messages, whether they came from the trace or md_monitor */
    pthread_mutex_unlock(&lock);
    mode = "monitor";
    note("%s: %d engineering messages, %d signalling channels", "md_monitor", em_ok, ota_ok);
    return 0;
}

static void process_mdm_traps(const uint8_t *p, uint32_t n) {
    pthread_mutex_lock(&lock);
    keep(p, n);
    if (stream_level) stream_keep(0x72, 0, p, (int)n);
    frames_total++;
    uint32_t at = 0;
    while (at + 5 <= n) {
        uint8_t type = p[at];
        uint32_t len = rd32le(p + at + 1);
        if (len > n - at - 5) break;
        type_counts[type]++;
        records_total++;
        const uint8_t *raw = p + at + 5;
        if (type == 3 && len >= 8) {
            uint16_t msg = rd16le(raw + 6);
            if (listed(msg, em_ids, em_id_count)) keep_em(msg, rd16le(raw), raw, (int)len);
        } else if (type == 2 && len >= 8) {
            /* The message itself, from the trace's body (its padding is not part of the message). */
            const OtaKind *k = ota_kind(rd32le(raw));
            if (k && k->off + 8u <= len) {
                uint32_t pdu = rd16le(raw + k->off + 6);
                if (pdu > 0 && k->off + 8u + pdu <= len) keep_ota(k->id, rd16le(raw + 6), rd16le(raw + k->off + 2), NULL, 0, raw + k->off + 8, (int)pdu);
            }
        }
        at += 5 + len;
    }
    pthread_mutex_unlock(&lock);
}

static int drain_md_monitor(void) {
    int fd = mdm_data_fd;
    if (fd < 0) return -1;
    for (int round = 0; round < 16; round++) {
        if (mdm_stream_len == MDM_STREAM_BYTES) mdm_stream_len = 0;
        ssize_t got = read(fd, mdm_stream + mdm_stream_len, (size_t)(MDM_STREAM_BYTES - mdm_stream_len));
        if (got > 0) mdm_stream_len += (int)got;
        else if (got < 0 && (errno == EAGAIN || errno == EINTR)) break;
        else return -1;
        int pos = 0;
        while (mdm_stream_len - pos >= 10) {
            if (rd32le(mdm_stream + pos) != MCP_MAGIC) { pos++; continue; }
            uint32_t len = rd32le(mdm_stream + pos + 6);
            if (len > MDM_STREAM_BYTES - 10) { pos++; continue; }
            if ((int)(10 + len) > mdm_stream_len - pos) break;
            if (rd16le(mdm_stream + pos + 4) == MCP_TRAPS) process_mdm_traps(mdm_stream + pos + 10, len);
            pos += 10 + (int)len;
        }
        if (pos > 0) {
            memmove(mdm_stream, mdm_stream + pos, (size_t)(mdm_stream_len - pos));
            mdm_stream_len -= pos;
        }
    }
    return 0;
}

/* Parses the log as it comes: frames from the bytes, data frame payloads joined, records from those. A frame's payload
 * is consumed as it passes, however long the frame: under load the logger makes them half a megabyte (other streams
 * up to 1.4 MB, per a Dimensity 8400's own muxz log). */
static uint8_t *rbuf;
static int rlen = 0;
#define RBUF (1 << 18)
/* Longest plausible frame: a header naming more is not one. */
#define FRAME_MAX (4u << 20)
static uint8_t head[16];
static int head_len = 0;
/* How much of the frame's payload is still to come, and whether it is records. */
static uint32_t payload_left = 0;
static int payload_records = 0;
/* Start of the frame's records in rbuf, until it is settled whether what preceded continues in it (-1: settled). */
static int frame_at = -1;

/* A record head: a type the agent uses, with a plausible record length. */
static int record_head(const uint8_t *p) {
    int n = p[1] | p[2] << 8 | p[3] << 16;
    return ((p[0] >= 0x11 && p[0] <= 0x17) || p[0] == 0x20) && n >= 8 && n < 65536;
}

static void parse_records(void) {
    int pos = 0;
    while (rlen - pos >= 4) {
        uint8_t type = rbuf[pos];
        uint32_t len = rbuf[pos + 1] | (rbuf[pos + 2] << 8) | ((uint32_t)rbuf[pos + 3] << 16);
        if ((type & 0xf0) == 0 || len < 4 || len > RBUF / 2) { pos++; continue; }
        if ((int)len > rlen - pos) break;
        on_record(rbuf + pos, (int)len);
        pos += (int)len;
    }
    if (pos > 0) { memmove(rbuf, rbuf + pos, (size_t)(rlen - pos)); rlen -= pos; }
}

/* Whether a log that flowed is restarted when it stops (the agent answered once). */
static volatile int agent = 0;

/* Whether the NVRAM module's messages were let into the log since the log began ({"cmd":"nvram"}). */
static int nvram_filtered = 0;

/* Another log begins (the logger was restarted): a half-read record is not its start. */
static void feed_anew(void) { head_len = 0; payload_left = 0; rlen = 0; frame_at = -1; nvram_filtered = 0; }

static void feed(const uint8_t *p, ssize_t n) {
    pthread_mutex_lock(&lock);
    keep(p, n);
    if (stream_level == 2) stream_keep(0x71, 0, p, (int)n);
    if (dump_fd >= 0 && write(dump_fd, p, (size_t)n) != n) { close(dump_fd); dump_fd = -1; }
    if (classic) classic_scan(p, n);
    while (n > 0) {
        if (payload_left > 0) {
            int take = (int)(n < (ssize_t)payload_left ? n : (ssize_t)payload_left);
            if (payload_records) {
                if (take > RBUF / 2) take = RBUF / 2;
                if (rlen + take > RBUF) { rlen = 0; frame_at = -1; } /* records lost sync: start over */
                memcpy(rbuf + rlen, p, (size_t)take);
                rlen += take;
                /* A frame starts with a record (all 1532 of a Dimensity 8400's log do, and end with one): a half record
                 * before it is left over from a lost part of the log. */
                if (frame_at > 0 && rlen - frame_at >= 4) {
                    if (record_head(rbuf + frame_at)) { memmove(rbuf, rbuf + frame_at, (size_t)(rlen - frame_at)); rlen -= frame_at; }
                    frame_at = -1;
                }
                if (frame_at <= 0) { frame_at = -1; parse_records(); }
            }
            payload_left -= (uint32_t)take;
            p += take;
            n -= take;
            continue;
        }
        head[head_len++] = *p++;
        n--;
        /* Bytes holding no frame start are dropped, except a possible magic's first ones. */
        static const uint8_t magic[4] = {FRAME_MAGIC & 0xff, FRAME_MAGIC >> 8 & 0xff, FRAME_MAGIC >> 16 & 0xff, FRAME_MAGIC >> 24};
        while (head_len > 0 && memcmp(head, magic, (size_t)(head_len < 4 ? head_len : 4)) != 0) memmove(head, head + 1, (size_t)--head_len);
        if (head_len < (int)sizeof head) continue;
        uint32_t len = rd32le(head + 4), kind = rd32le(head + 8), check = rd32le(head + 12);
        if ((len ^ kind ^ FRAME_MAGIC) != check || len > FRAME_MAX) {
            frames_bad++;
            memmove(head, head + 1, (size_t)--head_len);
            while (head_len > 0 && memcmp(head, magic, (size_t)(head_len < 4 ? head_len : 4)) != 0) memmove(head, head + 1, (size_t)--head_len);
            continue;
        }
        frames_total++;
        head_len = 0;
        payload_left = len;
        payload_records = (kind & 0xffff) == 0x10;
        if (payload_records) frame_at = rlen;
    }
    pthread_mutex_unlock(&lock);
}

static int log_fd = -1;
/* The main loop reads the log only after the start (its own thread) finishes. */
static volatile int log_ready = 0;

static void drain_log(void) {
    if (log_fd < 0) return;
    uint8_t buf[65536];
    for (int round = 0; round < 16; round++) {
        ssize_t got = read(log_fd, buf, sizeof buf);
        if (got > 0) { feed(buf, got); continue; }
        if (got < 0 && (errno == EAGAIN || errno == EINTR)) return;
        if (got < 0 && errno == EIO) return; /* a pty master reads EIO until the logger opens the slave */
        return;
    }
}

/* ── The logger (emdlogger) and the pseudo terminal ───────────────────── */

static int emd = -1;
static int pty_ready = 0;

static int emd_connect(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t n = strlen(EMD_SOCKET);
    memcpy(a.sun_path + 1, EMD_SOCKET, n);
    if (connect(fd, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

/* Sends one command to the logger; its result (what follows "<command>,") goes into [result]. -1: no answer. */
static int emd_command(const char *command, int timeout_ms, char *result, size_t result_size) {
    if (result_size) result[0] = 0;
    if (emd < 0) return -1;
    /* A late answer to the previous command is not this one's. */
    char late[128];
    struct pollfd pl = {emd, POLLIN, 0};
    while (poll(&pl, 1, 0) > 0 && (pl.revents & POLLIN) && read(emd, late, sizeof late) > 0) {}
    int64_t asked = mono_ms();
    size_t n = strlen(command) + 1;
    if (write(emd, command, n) != (ssize_t)n) return -1;
    char reply[128];
    int got = 0;
    size_t cl = strlen(command);
    int64_t until = asked + timeout_ms, heard = 0;
    while (got < (int)sizeof reply - 1) {
        int64_t now = mono_ms();
        int left = (int)(until - now);
        if (left <= 0 || aborted()) break;
        if (got > 0 && now - heard >= EMD_QUIET_MS) {
            /* Some loggers end an answer with a NUL, an older one (a Helio's on Android 8) writes it bare, in one
             * piece: waiting for the NUL made every command take its full timeout. An answer naming another command
             * is not this one's. */
            if ((size_t)got > cl + 1 && strncmp(reply, command, cl) == 0 && reply[cl] == ',') break;
            got = 0;
        }
        int wait = got > 0 ? (int)(heard + EMD_QUIET_MS - now) : 200;
        struct pollfd pf[2] = {{emd, POLLIN, 0}, {log_fd, POLLIN, 0}};
        int ready = poll(pf, log_fd >= 0 ? 2 : 1, left < wait ? left : wait);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0) break;
        if (ready == 0) continue;
        if (log_fd >= 0 && (pf[1].revents & POLLIN)) drain_log();
        if (!(pf[0].revents & POLLIN)) continue;
        ssize_t r = read(emd, reply + got, sizeof reply - 1 - got);
        if (r <= 0) break;
        got += (int)r;
        heard = mono_ms();
        if (memchr(reply, 0, got)) break;
    }
    reply[got] = 0;
    pthread_mutex_lock(&lock);
    if (emd_count < MAX_EMD) {
        snprintf(emd_log[emd_count].cmd, sizeof emd_log[0].cmd, "%s", command);
        snprintf(emd_log[emd_count].reply, sizeof emd_log[0].reply, "%.90s (%lld ms)", got ? reply : "(no answer)", (long long)(mono_ms() - asked));
        emd_count++;
    }
    pthread_mutex_unlock(&lock);
    if (got == 0) return -1;
    if (strncmp(reply, command, cl) == 0 && reply[cl] == ',') {
        if (result_size) snprintf(result, result_size, "%s", reply + cl + 1);
        return 1;
    }
    return 0;
}

/* The logger's SELinux domain may open the terminal's slave and follow the symlink to it. */
static void allow_logger(const char *slave) {
    /* The terminal's own type (devpts, unless the root domain's terminals have one of theirs). */
    char label[128] = "", type[64] = "devpts";
    ssize_t ln = getxattr(slave, "security.selinux", label, sizeof label - 1);
    if (ln > 0) {
        label[ln] = 0;
        char *a = strchr(label, ':');
        a = a ? strchr(a + 1, ':') : NULL;
        char *b = a ? strchr(a + 1, ':') : NULL;
        if (a && b && b - a - 1 < (int)sizeof type) { memcpy(type, a + 1, (size_t)(b - a - 1)); type[b - a - 1] = 0; }
        for (unsigned i = 0; type[i]; i++) if (!((type[i] >= 'a' && type[i] <= 'z') || (type[i] >= '0' && type[i] <= '9') || type[i] == '_')) { snprintf(type, sizeof type, "devpts"); break; }
    }
    DIR *proc = opendir("/proc");
    if (!proc) return;
    char domain[96] = "";
    struct dirent *e;
    while ((e = readdir(proc)) && !domain[0]) {
        if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
        char path[64], line[256];
        snprintf(path, sizeof path, "/proc/%s/cmdline", e->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t n = read(fd, line, sizeof line - 1);
        close(fd);
        if (n <= 0) continue;
        line[n] = 0;
        if (!strstr(line, "emdlogger")) continue;
        snprintf(path, sizeof path, "/proc/%s/attr/current", e->d_name);
        fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        n = read(fd, line, sizeof line - 1);
        close(fd);
        if (n <= 0) continue;
        line[n] = 0;
        /* u:r:<domain>:s0 */
        char *a = strchr(line, ':');
        a = a ? strchr(a + 1, ':') : NULL;
        char *b = a ? strchr(a + 1, ':') : NULL;
        if (a && b && b - a - 1 < (int)sizeof domain) { memcpy(domain, a + 1, (size_t)(b - a - 1)); domain[b - a - 1] = 0; }
    }
    closedir(proc);
    if (!domain[0]) return;
    for (unsigned i = 0; domain[i]; i++) if (!((domain[i] >= 'a' && domain[i] <= 'z') || (domain[i] >= '0' && domain[i] <= '9') || domain[i] == '_')) return;
    /* Magisk's tool takes the rules in one go (APatch carries a copy of it), KernelSU's one at a time. */
    char command[1536];
    snprintf(command, sizeof command,
             "a='allow %1$s %2$s chr_file { open read write ioctl getattr }'; b='allow %1$s device lnk_file { read getattr }'; "
             "for t in magiskpolicy /data/adb/magisk/magiskpolicy /data/adb/ap/bin/magiskpolicy; do "
             "$t --live \"$a\" \"$b\" >/dev/null 2>&1 && exit 0; done; "
             "for t in ksud /data/adb/ksud /data/adb/ksu/bin/ksud; do "
             "$t sepolicy patch \"$a\" >/dev/null 2>&1 && { $t sepolicy patch \"$b\" >/dev/null 2>&1; exit 0; }; done; exit 1",
             domain, type);
    /* Without a tool to add them, the logger may already be allowed. */
    note(system(command) == 0 ? "%s: SELinux rules added" : "%s: no SELinux rules added", domain, 0, 0);
}

/* Restores the port: the symlink goes, the port comes back from its backup. */
static void put_port_back(void) {
    struct stat st;
    if (access(GS_BACKUP, F_OK) != 0) return;
    if (lstat(GS_PORT, &st) == 0) {
        if (!S_ISLNK(st.st_mode)) return; /* a real port is there again: the backup is someone else's business */
        unlink(GS_PORT);
    }
    if (rename(GS_BACKUP, GS_PORT) != 0) fprintf(stderr, "rename %s back: %s\n", GS_BACKUP, strerror(errno));
}

/* The terminal's slave end is kept open, so the logger may open and close the port freely without the terminal
 * hanging up (with no slave open, the start's first request meets a hang-up and is mistaken for a modem without an
 * agent). */
static int pty_slave = -1;

static void stop_pty(void) {
    char result[96];
    if (emd >= 0) {
        emd_command("setauto,0", STOP_MS, result, sizeof result);
        emd_command("getstatus", STOP_MS, result, sizeof result);
        emd_command("deep_pause", 2 * STOP_MS, result, sizeof result);
        close(emd);
        emd = -1;
    }
    if (pty_ready) put_port_back();
    pty_ready = 0;
    if (pty_slave >= 0) close(pty_slave);
    pty_slave = -1;
}

/* Starts the log to the port. The logger answers a number, 1 or more for a started log; if refused, it is paused and
 * asked once more. */
static int deep_start(void) {
    char result[96];
    int started = 0;
    for (int attempt = 0; attempt < 2 && !aborted(); attempt++) {
        int said = emd_command("deep_start,1", 30000, result, sizeof result);
        started = said < 0 ? -1 : said == 1 ? atoi(result) : 0;
        if (started != 0) break;
        emd_command("deep_pause", 5000, result, sizeof result);
        usleep(500000);
    }
    if (aborted()) return -1;
    if (started < 0) fail("the logger did not answer deep_start");
    else if (started == 0) fail("the logger refused deep_start");
    return started > 0 ? 0 : -1;
}

static int start_pty(void) {
    struct stat port;
    /* A backup left by an unfinished earlier run: restore the port first. */
    put_port_back();
    if (lstat(GS_PORT, &port) != 0) { fail("no " GS_PORT); return -1; }
    emd = emd_connect();
    if (emd < 0) { fail("the logger's socket @" EMD_SOCKET " cannot be reached"); return -1; }

    int master = -1, slave = -1;
    char name[64];
    if (openpty(&master, &slave, name, NULL, NULL) < 0) { fail("openpty failed"); close(emd); emd = -1; return -1; }
    struct termios t;
    if (tcgetattr(master, &t) == 0) {
        cfmakeraw(&t);
        t.c_cc[VMIN] = 1;
        t.c_cc[VTIME] = 0;
        tcsetattr(master, TCSANOW, &t);
    }
    fcntl(master, F_SETFL, fcntl(master, F_GETFL) | O_NONBLOCK);
    fcntl(master, F_SETFD, FD_CLOEXEC);
    fcntl(slave, F_SETFD, FD_CLOEXEC);
    if (chown(name, port.st_uid, port.st_gid) != 0 || chmod(name, port.st_mode & 07777) != 0) fprintf(stderr, "chown/chmod %s: %s\n", name, strerror(errno));
    if (rename(GS_PORT, GS_BACKUP) != 0) { fail("cannot move " GS_PORT " aside"); close(master); close(slave); close(emd); emd = -1; return -1; }
    if (symlink(name, GS_PORT) != 0) { fail("cannot put the terminal in place of " GS_PORT); put_port_back(); close(master); close(slave); close(emd); emd = -1; return -1; }
    pty_ready = 1;
    pty_slave = slave;
    log_fd = master;
    mode = "pty";
    allow_logger(name);

    char result[96];
    /* A logger still busy with the previous helper (it may serve one client at a time, a start taking up to half a
     * minute) answers when done; one left running by a killed helper is paused first, or it keeps writing to that
     * helper's terminal, gone with it. */
    if (emd_command("getstatus", 20000, result, sizeof result) == 1 && atoi(result) > 0) emd_command("deep_pause", 5000, result, sizeof result);
    emd_command("disable_gps_location", 3000, result, sizeof result);
    emd_command("setlogsize,1000", 3000, result, sizeof result);
    emd_command("setauto,1", 3000, result, sizeof result);
    emd_command("set_storage_path,/data", 3000, result, sizeof result);
    deep_start();
    /* Whatever it answered, ask the modem's agent: the log may flow anyway. */
    return aborted() ? -1 : 0;
}

static int wwan_stopped = 0;

/* Tells the modem how much to log via the vendor's MIPC library: message 43 the log level, 119 the flush interval in
 * ms, the value in TLV 0x100; the answer's TLV 0 is the result. 1 when the modem accepted it. */
#define WWAN_MIPC "/dev/wwanD0MIPC0"
#define WWAN_LEVEL 2
#define WWAN_FLUSH_MS 250
static void *mipc = NULL;
static void *(*mipc_msg_init_)(uint32_t, uint32_t);
static int (*mipc_add_tlv_)(void *, uint32_t, uint32_t, const void *);
static void (*mipc_msg_deinit_)(void *);
static void (*mipc_timeout_)(uint32_t);
static int (*mipc_sync_)(void *, void **);
static void *(*mipc_val_)(void *, uint32_t, uint32_t *);

static int mipc_set(uint32_t type, uint32_t value) {
    void *msg = mipc_msg_init_(type, 16), *said = NULL;
    if (!msg) return 0;
    mipc_add_tlv_(msg, 0x100, 4, &value);
    mipc_timeout_(3000);
    int ok = 0;
    if (mipc_sync_(msg, &said) == 0 && said) {
        uint32_t *result = mipc_val_(said, 0, NULL);
        ok = result && *result == 0;
    }
    mipc_msg_deinit_(msg);
    if (said) mipc_msg_deinit_(said);
    return ok;
}

static int mipc_open(void) {
    if (mipc) return 1;
    void *lib = dlopen("libmipc.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) lib = dlopen("/vendor/lib64/libmipc.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) lib = dlopen("/system/lib64/libmipc.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return 0;
    int (*init)(const char *) = (int (*)(const char *))dlsym(lib, "mipc_init");
    void (*deinit)(const char *) = (void (*)(const char *))dlsym(lib, "mipc_deinit");
    mipc_msg_init_ = (void *(*)(uint32_t, uint32_t))dlsym(lib, "mipc_msg_init");
    mipc_add_tlv_ = (int (*)(void *, uint32_t, uint32_t, const void *))dlsym(lib, "mipc_msg_add_tlv");
    mipc_msg_deinit_ = (void (*)(void *))dlsym(lib, "mipc_msg_deinit");
    mipc_timeout_ = (void (*)(uint32_t))dlsym(lib, "mipc_msg_set_timeout_once");
    mipc_sync_ = (int (*)(void *, void **))dlsym(lib, "mipc_msg_sync_timeout_with_cause");
    mipc_val_ = (void *(*)(void *, uint32_t, uint32_t *))dlsym(lib, "mipc_msg_get_val_ptr");
    if (!init || !deinit || !mipc_msg_init_ || !mipc_add_tlv_ || !mipc_msg_deinit_ || !mipc_timeout_ || !mipc_sync_ || !mipc_val_) { dlclose(lib); return 0; }
    deinit(WWAN_MIPC);
    if (init(WWAN_MIPC) != 0) { dlclose(lib); return 0; }
    mipc = lib;
    return 1;
}

/* The logger's hello and goodbye to the log: the marker, then a frame with the records 0x17 and 0x16. */
static const uint8_t WWAN_SYNC[4] = {0xAC, 0xDB, 0xCF, 0xE5};
static const uint8_t WWAN_HELLO[40] = {
    0xAC, 0xCA, 0xEF, 0x10, 0x18, 0, 0, 0, 0x10, 0xA0, 0, 0, 0xA4, 0x6A, 0xEF, 0x10, 0x17, 0x08, 0, 0, 0xAC, 0xDB, 0xCF, 0xE5,
    0x16, 0x10, 0, 0, 0, 0x2E, 0, 0x2E, 0, 0x02, 0, 0, 0xBD, 0xDB, 0x5E, 0,
};
static const uint8_t WWAN_BYE[40] = {
    0xAC, 0xCA, 0xEF, 0x10, 0x18, 0, 0, 0, 0x10, 0xA0, 0, 0, 0xA4, 0x6A, 0xEF, 0x10, 0x17, 0x08, 0, 0, 0xAC, 0xDB, 0xCF, 0xE5,
    0x16, 0x10, 0, 0, 0, 0x2F, 0, 0x2F, 0x01, 0, 0, 0, 0xBD, 0xDB, 0x5F, 0,
};
static int wwan_open = 0;

static int start_wwan(void) {
    if (service_running(WWAN_SERVICE)) { service("stop", WWAN_SERVICE); wwan_stopped = 1; usleep(500000); }
    int told = mipc_open();
    log_fd = open(WWAN_LOG, O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (log_fd < 0) { fail("cannot open " WWAN_LOG); return -1; }
    mode = "wwan";
    wwan_open = 1;
    if (write(log_fd, WWAN_SYNC, sizeof WWAN_SYNC) < 0 || write(log_fd, WWAN_HELLO, sizeof WWAN_HELLO) < 0) note("%s: the hello was not taken (%d)", "wwan", errno, 0);
    usleep(500000);
    if (told) note("%s: log level %d, flush %d", "wwan", mipc_set(43, WWAN_LEVEL), mipc_set(119, WWAN_FLUSH_MS));
    else note("%s: no libmipc.so", "wwan", 0, 0);
    return 0;
}

static void stop_wwan(void) {
    if (!wwan_open) return;
    wwan_open = 0;
    if (log_fd >= 0 && (write(log_fd, WWAN_SYNC, sizeof WWAN_SYNC) < 0 || write(log_fd, WWAN_BYE, sizeof WWAN_BYE) < 0)) { /* it is being closed anyway */ }
}


/* ── The logging agent ────────────────────────────────────────────────────────────── */

static char hw_name[72] = "", sw_name[72] = "";
static int ups = -1;
static char start_note[1536] = "";
static uint8_t sequence = 0;

static void note(const char *fmt, const char *what, int a, int b) {
    char line[128];
    snprintf(line, sizeof line, fmt, what, a, b);
    pthread_mutex_lock(&lock);
    size_t used = strlen(start_note);
    snprintf(start_note + used, sizeof start_note - used, "%s%s", used ? "; " : "", line);
    pthread_mutex_unlock(&lock);
}

/* [what] and, after a colon, what the other side said (truncated; line ends and quotes kept, the JSON escapes them). */
static void note_text(const char *what, const char *text) {
    char line[360];
    snprintf(line, sizeof line, "%s: %.260s", what, text[0] ? text : "no answer");
    pthread_mutex_lock(&lock);
    size_t used = strlen(start_note);
    snprintf(start_note + used, sizeof start_note - used, "%s%s", used ? "; " : "", line);
    pthread_mutex_unlock(&lock);
}

/* Sends bytes to the modem through the logger. While the terminal's input is full the log is read meanwhile: the
 * logger cannot take our bytes while it waits to write its own (a 9.6 KB filter sent after another hangs the start
 * for good on a Helio A22). */
static int send_bytes(const uint8_t *p, size_t n) {
    int64_t until = mono_ms() + 5000;
    while (n > 0) {
        ssize_t w = write(log_fd, p, n);
        if (w < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN) {
                if (mono_ms() > until || aborted()) return -1;
                struct pollfd pf = {log_fd, POLLOUT | POLLIN, 0};
                if (poll(&pf, 1, 200) > 0 && (pf.revents & POLLIN)) drain_log();
                continue;
            }
            return -1;
        }
        p += w;
        n -= (size_t)w;
    }
    return 0;
}

/* Request [type] with [payload]; its answer into [out]. The answer's length, or −1 when none came in [timeout_ms]. */
static int transact(uint8_t type, const uint8_t *payload, int n, int timeout_ms, uint8_t *out, int out_size) {
    uint8_t frame[2200];
    int total = 12 + n;
    if (24 + total > (int)sizeof frame) return -1;
    uint8_t seq = sequence++;
    uint32_t w0 = 0x12u | ((uint32_t)total << 8), w1 = ((uint32_t)type << 16) | ((uint32_t)seq << 8);
    wr32le(frame, FRAME_MAGIC);
    wr32le(frame + 4, (uint32_t)total + 8);
    wr32le(frame + 8, 0xA010);
    wr32le(frame + 12, ((uint32_t)total + 8) ^ 0xA010 ^ FRAME_MAGIC);
    wr32le(frame + 16, 0x817);
    wr32le(frame + 20, 0xE5CFDBACu);
    wr32le(frame + 24, w0);
    wr32le(frame + 28, w1);
    wr32le(frame + 32, w0 + w1);
    if (n) memcpy(frame + 36, payload, (size_t)n);
    static const uint8_t answers[8] = {0, 2, 0, 4, 0, 9, 0, 8};
    pthread_mutex_lock(&lock);
    waiting.active = 1;
    waiting.done = 0;
    waiting.seq = seq;
    waiting.expect = type < 8 ? answers[type] : 0;
    pthread_mutex_unlock(&lock);
    int got = -1;
    if (send_bytes(frame, (size_t)(24 + total)) == 0) {
        int64_t until = mono_ms() + timeout_ms;
        while (!quit) {
            pthread_mutex_lock(&lock);
            int done = waiting.done;
            if (done) { got = waiting.len < out_size ? waiting.len : out_size; memcpy(out, waiting.data, (size_t)got); }
            pthread_mutex_unlock(&lock);
            if (done) break;
            int left = (int)(until - mono_ms());
            if (left <= 0) break;
            struct pollfd pf = {log_fd, POLLIN, 0};
            if (poll(&pf, 1, left < 100 ? left : 100) > 0) {
                if (pf.revents & (POLLERR | POLLHUP | POLLNVAL)) break; /* the logger let go of the terminal */
                drain_log();
            }
        }
    }
    pthread_mutex_lock(&lock);
    waiting.active = 0;
    pthread_mutex_unlock(&lock);
    return got;
}

/* A command to the modem's DHL (the hello above is one): after the marker, record 0x16 —
 * u8 0x16, u24 length (all of it), 0, the command, 0, the command again (the XOR of the two bytes before it), the
 * payload, then BD DB and the u16 sum of every byte after the record's 4-byte header. */
static int send_dhl(uint8_t command, const uint8_t *payload, int n) {
    if (n < 0 || n > 0xFFF0) return -1;
    int record = 8 + n + 4;
    uint8_t *frame = malloc((size_t)(24 + record));
    if (!frame) return -1;
    wr32le(frame, FRAME_MAGIC);
    wr32le(frame + 4, (uint32_t)(8 + record));
    wr32le(frame + 8, 0xA010);
    wr32le(frame + 12, (uint32_t)(8 + record) ^ 0xA010 ^ FRAME_MAGIC);
    wr32le(frame + 16, 0x817);
    wr32le(frame + 20, 0xE5CFDBACu);
    uint8_t *r = frame + 24;
    wr32le(r, 0x16u | ((uint32_t)record << 8));
    r[4] = 0;
    r[5] = command;
    r[6] = 0;
    r[7] = command;
    if (n) memcpy(r + 8, payload, (size_t)n);
    uint32_t sum = 0;
    for (int i = 4; i < 8 + n; i++) sum += r[i];
    r[8 + n] = 0xBD;
    r[9 + n] = 0xDB;
    r[10 + n] = (uint8_t)sum;
    r[11 + n] = (uint8_t)(sum >> 8);
    int rc = send_bytes(frame, (size_t)(24 + record));
    free(frame);
    return rc;
}

/* The bytes of the hex string under [key] in [line] into [out]; their count, or −1 when there is no such string or it is
 * longer than [max] bytes. */
static int hex_after(const char *line, const char *key, uint8_t *out, int max) {
    const char *s = strstr(line, key);
    if (!s || !(s = strchr(s + strlen(key), '"'))) return -1;
    int n = 0;
    for (s++; *s && *s != '"'; s += 2) {
        int hi = s[0] >= 'a' ? s[0] - 'a' + 10 : s[0] >= 'A' ? s[0] - 'A' + 10 : s[0] - '0';
        int lo = s[1] >= 'a' ? s[1] - 'a' + 10 : s[1] >= 'A' ? s[1] - 'A' + 10 : s[1] - '0';
        if (!s[1] || hi < 0 || hi > 15 || lo < 0 || lo > 15 || n >= max) return -1;
        out[n++] = (uint8_t)(hi << 4 | lo);
    }
    return *s == '"' ? n : -1;
}

/* One message into the modem's protocol stack and its confirm out of the log ({"cmd":"nvram"}, see the top): 0 and the
 * confirm's record in [*record] (the caller frees it), or −1 with [why]. The first time in a log the NVRAM module and
 * SAP are let into it: the partial filter commands change only them ([module_filter] the command for a module, payload
 * u32 count, u16 module ids, a bit each; [sap_filter] for a SAP, u32 count, u16 SAP ids, a level byte each, 7 = with
 * the message's parameters and peer buffer). */
static int inject_wait(uint8_t command, const uint8_t *message, int n, uint16_t confirm, uint16_t module, uint8_t access,
                       int module_filter, int sap_filter, int sap, int timeout_ms, uint8_t **record, int *record_len, const char **why) {
    *record = NULL;
    *record_len = 0;
    if (!log_ready || log_fd < 0) { *why = "the modem log is not running"; return -1; }
    if (!agent) { *why = "this modem's log carries no messages back (no logging agent)"; return -1; }
    if (!nvram_filtered && module_filter > 0 && sap_filter > 0 && sap >= 0) {
        const uint8_t on_module[7] = {1, 0, 0, 0, (uint8_t)module, (uint8_t)(module >> 8), 1};
        const uint8_t on_sap[7] = {1, 0, 0, 0, (uint8_t)sap, (uint8_t)(sap >> 8), 7};
        if (send_dhl((uint8_t)module_filter, on_module, 7) != 0 || send_dhl((uint8_t)sap_filter, on_sap, 7) != 0) { *why = "the filter could not be sent"; return -1; }
        nvram_filtered = 1;
        usleep(100000);
        drain_log();
    }
    pthread_mutex_lock(&lock);
    free(prim_wait.data);
    prim_wait.data = NULL;
    prim_wait.len = 0;
    prim_wait.msg = confirm;
    prim_wait.module = module;
    prim_wait.access = access;
    prim_wait.done = 0;
    prim_wait.active = 1;
    pthread_mutex_unlock(&lock);
    int rc = -1;
    *why = "no answer from the modem";
    if (send_dhl(command, message, n) != 0) {
        *why = "the message could not be sent";
    } else {
        int64_t until = mono_ms() + timeout_ms;
        while (!quit) {
            pthread_mutex_lock(&lock);
            int done = prim_wait.done;
            if (done) { *record = prim_wait.data; *record_len = prim_wait.len; prim_wait.data = NULL; }
            pthread_mutex_unlock(&lock);
            if (done) { rc = 0; break; }
            int left = (int)(until - mono_ms());
            if (left <= 0) break;
            struct pollfd pf = {log_fd, POLLIN, 0};
            if (poll(&pf, 1, left < 100 ? left : 100) > 0) {
                if (pf.revents & (POLLERR | POLLHUP | POLLNVAL)) { *why = "the log closed"; break; }
                drain_log();
            }
        }
    }
    pthread_mutex_lock(&lock);
    prim_wait.active = 0;
    free(prim_wait.data);
    prim_wait.data = NULL;
    pthread_mutex_unlock(&lock);
    return rc;
}

/* The ID ranges the modem has for a filter kind (request 5). */
static int filter_ranges(uint8_t kind, uint16_t ranges[][2], int max) {
    uint8_t ask[3] = {1, kind, 0}, answer_[2048];
    for (int attempt = 0; attempt < 3; attempt++) {
        int n = transact(5, ask, 3, 500, answer_, sizeof answer_);
        if (n < 24) continue;
        const uint8_t *p = answer_ + 20;
        int at = p[0] == 2 ? 2 : 1; /* format 2 has a byte more before the count */
        int count = p[at], k = 0;
        for (int i = 0; i < count && k < max && 20 + at + 2 + 4 * i + 4 <= n; i++) {
            const uint8_t *r = p + at + 2 + 4 * i;
            ranges[k][0] = (uint16_t)(r[0] | (r[1] << 8));
            ranges[k][1] = (uint16_t)(r[2] | (r[3] << 8));
            if (ranges[k][1] >= ranges[k][0]) k++;
        }
        return k;
    }
    return -1;
}

/* Sets a kind's IDs on as listed (all off without a list), range by range (request 7). */
static void set_filter(uint8_t kind, const char *name, const uint16_t *ids, int count) {
    uint16_t ranges[64][2];
    int n = filter_ranges(kind, ranges, 64);
    if (n < 0) { note("%s: no ranges", name, 0, 0); return; }
    int ok = 0, failed = 0, on = 0;
    for (int i = 0; i < n && !aborted(); i++) {
        int start = ranges[i][0], end = ranges[i][1], bytes = (end - start + 8) / 8;
        if (bytes > 1024) { failed++; continue; }
        uint8_t ask[8 + 1024], answer_[256];
        memset(ask, 0, sizeof ask);
        ask[0] = 15;
        ask[2] = kind;
        ask[3] = (uint8_t)start; ask[4] = (uint8_t)(start >> 8);
        ask[5] = (uint8_t)end; ask[6] = (uint8_t)(end >> 8);
        for (int k = 0; k < count; k++) if (ids[k] >= start && ids[k] <= end) { ask[7 + (ids[k] - start) / 8] |= (uint8_t)(1 << ((ids[k] - start) % 8)); on++; }
        int got = transact(7, ask, 7 + bytes, 500, answer_, sizeof answer_);
        /* Any answer counts as done (the byte after the header is not checked). */
        if (got >= 0) ok++; else failed++;
    }
    char line[64];
    snprintf(line, sizeof line, "%%s: %d ranges, %%d set, %%d unanswered, %d on", n, on);
    note(line, name, ok, failed);
}

/* A filter image from the modem's partition, sent first, as the vendor's logger sends it: [header] says it starts with
 * CD AB 54 24, version 2 (the md1_filter* images; md1_emfilter is the commands themselves). */
static void send_phone_filter_named(const char *image, int header) {
    char path[160] = "/data/local/tmp/efira-md1_filter.bin";
    char self[160];
    ssize_t l = readlink("/proc/self/exe", self, sizeof self - 1);
    if (l > 0) { self[l] = 0; char *slash = strrchr(self, '/'); if (slash) { *slash = 0; snprintf(path, sizeof path, "%s/%s.bin", self, image); } }
    void *lib = dlopen("libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/system/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/vendor/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) { note("%s: no libccci_util_sys.so", "filter", 0, 0); return; }
    int (*restore)(const char *, const char *) = (int (*)(const char *, const char *))dlsym(lib, "restore_image_from_pt");
    int r = restore ? restore(image, path) : -4;
    dlclose(lib);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { note("%s: not restored (%d)", "filter", r, 0); return; }
    int sent = 0;
    if (header) {
        uint8_t head[8];
        if (read(fd, head, 8) != 8 || rd32le(head) != 0x2454ABCDu || rd32le(head + 4) != 2) {
            close(fd);
            note("%s: not a filter file (%d)", image, r, 0);
            return;
        }
        static const uint8_t sync[4] = {0xAC, 0xDB, 0xCF, 0xE5};
        sent = send_bytes(sync, 4) == 0 ? 4 : 0;
    }
    uint8_t chunk[1024];
    ssize_t got;
    while (!aborted() && (got = read(fd, chunk, sizeof chunk)) > 0) {
        if (send_bytes(chunk, (size_t)got) != 0) break;
        sent += (int)got;
        drain_log();
        usleep(20000);
    }
    close(fd);
    note("%s: %d bytes sent", image, sent, 0);
}

static void send_phone_filter(void) {
    send_phone_filter_named(filter_name, 1);
    if (em_filter) send_phone_filter_named("md1_emfilter", 0);
}

/* No agent answered (an older modem: a Helio A22's LR12A writes the classic trace, which needs the firmware's trace
 * database to read): the first LEGACY_BYTES or LEGACY_MS of the log are kept for the archive, then the logger pauses. */
#define LEGACY_BYTES (4 << 20)
#define LEGACY_MS 30000
static volatile int legacy = 0;
static int64_t legacy_since = 0;

/* Whether the agent answered: 1; 0 when it did not (no agent, or no log at all). */
static int handshake(void) {
    send_phone_filter();
    uint8_t answer_[512];
    int known = 0;
    for (int attempt = 0; attempt < 3 && !known && !aborted(); attempt++) {
        int n = transact(1, NULL, 0, 1000, answer_, sizeof answer_);
        if (n < 0x96) continue;
        pthread_mutex_lock(&lock);
        memcpy(hw_name, answer_ + 20, 64); hw_name[64] = 0;
        memcpy(sw_name, answer_ + 84, 64); sw_name[64] = 0;
        ups = (answer_[148] << 8) | answer_[149];
        pthread_mutex_unlock(&lock);
        known = 1;
    }
    if (!known) {
        if (!aborted()) note("%s: no answer (%d KB of the log, %d frames)", "version", (int)(total >> 10), (int)frames_total);
        return 0;
    }
    set_filter(3, "trace", NULL, 0);
    set_filter(4, "ota", OTA_IDS, (int)(sizeof OTA_IDS / sizeof OTA_IDS[0]));
    set_filter(0, "event", EVENT_IDS, (int)(sizeof EVENT_IDS / sizeof EVENT_IDS[0]));
    set_filter(1, "record", RECORD_IDS, (int)(sizeof RECORD_IDS / sizeof RECORD_IDS[0]));
    uint8_t zero = 0;
    if (!aborted() && transact(3, &zero, 1, 500, answer_, sizeof answer_) < 0) note("%s: no answer", "flush", 0, 0);
    return 1;
}

/* A modem without the agent: the classic trace, read via its own layout (or its start kept for the archive). */
static void classic_trace(void) {
    note("%s", "no agent, the classic trace", 0, 0);
    if (load_layout() == 0) {
        /* The protocol stack only (the L1 trace is most of the bytes and none of what is read) and the engineering
         * messages, both from the modem's own filters. */
        send_phone_filter_named("md1_filter_PLS_PS_ONLY", 1);
        send_phone_filter_named("md1_emfilter", 0);
        pthread_mutex_lock(&lock);
        classic = 1;
        pthread_mutex_unlock(&lock);
        note("%s: %d OTA kinds, %d engineering messages", "layout", ota_kind_count, em_id_count);
    } else {
        legacy_since = mono_ms();
        legacy = 1;
    }
}

/* Whether the modem is 5G: a Dimensity, whose physical layer and 5G signalling come through the logging agent
 * (md_monitor's engineering messages the app knows are LTE's). Decided by the first protocol stack's RAT list
 * ("N/Lf/Lt/W/G"), else the modem's version ("MOLY.NR17…"). */
static int nr_modem(void) {
#ifdef NR_MODEM
    return NR_MODEM;
#endif
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("ro.vendor.mtk_protocol1_rat_config", v);
    for (const char *t = v; *t; ) {
        size_t n = strcspn(t, "/");
        if (n == 1 && t[0] == 'N') return 1;
        t += n + (t[n] == '/');
    }
    __system_property_get("gsm.version.baseband", v);
    return strstr(v, "MOLY.NR") != NULL;
}

static int lock_fd = -1;

/* One helper at a time: a stopping one restores the port and pauses the logger, which takes seconds; the next one's
 * log waits for it (a start meanwhile would have its terminal swapped back under it), while the app is answered
 * throughout. */
static void wait_previous(void) {
    if (lock_fd < 0 || flock(lock_fd, LOCK_EX | LOCK_NB) == 0) return;
    note("%s", "waiting for the helper before this one", 0, 0);
    int64_t until = mono_ms() + PREVIOUS_MS;
    while (!quit && mono_ms() < until) {
        usleep(100000);
        if (flock(lock_fd, LOCK_EX | LOCK_NB) == 0) return;
    }
    if (!quit) note("%s", "the helper before this one has not left", 0, 0);
}

static void close_log(void) {
    stop_pty();
    stop_wwan();
    if (log_fd >= 0) close(log_fd);
    log_fd = -1;
    if (wwan_stopped) { service("start", WWAN_SERVICE); wwan_stopped = 0; }
}

/* Starts the log and tells the agent what to send, in a thread of its own: the logger takes up to half a minute. */
static void *start_log(void *unused) {
    (void)unused;
    wait_previous();
    if (quit) { log_ready = 1; return NULL; }
    /* A Helio's own monitor first; for a 5G modem the log first, the monitor only where no agent answers. */
    int nr = nr_modem();
    if (!nr) {
        if (start_md_monitor() == 0) { start_einfo(); log_ready = 1; return NULL; }
        note("%s: unavailable, using the modem log", "md_monitor", 0, 0);
    }
    if (!aborted()) {
        if (access(WWAN_LOG, F_OK) == 0) start_wwan();
        else if (service_running(EMD_SERVICE) || access(GS_PORT, F_OK) == 0 || access(GS_BACKUP, F_OK) == 0) start_pty();
        else fail("no modem log on this phone (neither " WWAN_LOG " nor the logger " EMD_SERVICE ")");
    }
    if (log_fd >= 0 && !aborted()) {
        int answered = handshake();
        if (!answered && total == 0 && emd >= 0 && !aborted()) {
            /* Not a byte of log: pause the logger and start it once more (it considered the start done already). */
            char result[96];
            emd_command("deep_pause", 5000, result, sizeof result);
            if (deep_start() == 0 && !aborted()) answered = handshake();
        }
        if (answered) {
            agent = 1;
            /* The log is read from now on; the layout only says which modules are SIM 2's (and goes to the archive). */
            log_ready = 1;
            if (!aborted() && load_layout() != 0) note("%s: not restored", "layout", 0, 0);
            return NULL;
        }
        if (!aborted()) {
            if (nr && start_md_monitor() == 0) { close_log(); mode = "monitor"; start_einfo(); }
            else if (!aborted()) classic_trace();
        }
    } else if (nr && !aborted()) {
        if (start_md_monitor() == 0) start_einfo();
    }
    log_ready = 1;
    return NULL;
}

/* ── The AT channel ──────────────────────────────────────────────────── */

static int atci_started = 0;

/* Google's own chip: whatever else exists, the RIL's socket is the one known to answer. */
static int tensor(void) {
#ifdef TENSOR
    return TENSOR;
#endif
    return prop_is("ro.soc.manufacturer", "Google");
}

static void find_at(void) {
    if (tensor() && access(RIL_ATCI, F_OK) == 0) {
        snprintf(at_path, sizeof at_path, "%s", RIL_ATCI);
    } else if (access(ATCI_SOCKET, F_OK) == 0) {
        if (!service_running(ATCI_SERVICE)) { service("start", ATCI_SERVICE); atci_started = 1; usleep(300000); }
        snprintf(at_path, sizeof at_path, "%s", ATCI_SOCKET);
    } else if (access("/dev/radio/pttynwcmd", F_OK) == 0) {
        snprintf(at_path, sizeof at_path, "%s", "/dev/radio/pttynwcmd");
    } else if (access("/dev/ttyC0", F_OK) == 0) {
        snprintf(at_path, sizeof at_path, "%s", "/dev/ttyC0");
    } else if (access(RIL_ATCI, F_OK) == 0) {
        snprintf(at_path, sizeof at_path, "%s", RIL_ATCI);
    }
}

static int at_open(void) {
    if (!strcmp(at_path, ATCI_SOCKET) || !strcmp(at_path, RIL_ATCI)) {
        int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) return -1;
        struct sockaddr_un a;
        memset(&a, 0, sizeof a);
        a.sun_family = AF_UNIX;
        snprintf(a.sun_path, sizeof a.sun_path, "%s", at_path);
        if (connect(fd, (struct sockaddr *)&a, sizeof a) < 0) { close(fd); return -1; }
        return fd;
    }
    int fd = open(at_path, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -1;
    struct termios t;
    if (tcgetattr(fd, &t) == 0) { cfmakeraw(&t); tcsetattr(fd, TCSANOW, &t); }
    return fd;
}

/* Whether [line] (one line of the answer) is the command's final result. */
static int final_line(const char *line) {
    return !strcmp(line, "OK") || !strcmp(line, "ERROR") || !strncmp(line, "+CME ERROR", 10) || !strncmp(line, "+CMS ERROR", 10) ||
           !strcmp(line, "NO CARRIER") || !strcmp(line, "COMMAND NOT SUPPORT");
}

/* The command's answer into [reply] (lines joined by \n), its final line into [final]. 0 when it came. */
static int at_command_locked(const char *command, char *reply, size_t reply_size, char *final, size_t final_size, char *why, size_t why_size);

/* One command at a time on the channel: the app's and the helper's own (EINFO, from the start thread). */
static pthread_mutex_t at_lock = PTHREAD_MUTEX_INITIALIZER;

/* ── The other SIM ──
 * A modem's AT channel speaks for one protocol stack (the first: the phone's main SIM) until switched: `AT+ESUO=5` to
 * the second stack, `=4` back to the first. The channel is switched only
 * when a command targets another stack, under the channel's lock, so the
 * helper's own commands (EINFO, first stack) switch it back themselves; the app ends its commands for the other SIM
 * with one for the first. Not around every command: on a Helio A22, switching back and forth per command leaves a
 * command unanswered for 7 s and loses a cell lock release. The RIL's sockets choose the SIM themselves (a property),
 * so they are not switched. A helper stopped while switched leaves the channel so: the first command of each start
 * checks. */
#define AT_HOME 4
#define AT_TURN_MS 3000
static int at_stack = -1; /* the stack the channel is on (0 the first); -1: not checked yet */
static int at_wait_ms = 0; /* how long this command's answer is waited for; 0: AT_TIMEOUT_MS */

static int at_turnable(void) { return at_path[0] && strcmp(at_path, ATCI_SOCKET) && strcmp(at_path, RIL_ATCI); }

/* Switches the channel to [stack]. 0 when it is there (or cannot switch and [stack] is the first). Under [at_lock]. */
static int at_turn_locked(int stack, char *why, size_t why_size) {
    if (!at_turnable()) {
        if (stack == 0) return 0;
        snprintf(why, why_size, "%s speaks for one SIM only", at_path[0] ? at_path : "no AT channel: it");
        return -1;
    }
    char reply[256], final[64], turn[32];
    if (at_stack < 0) {
        /* At start: wherever an earlier helper left the channel; a modem without the command has one stack only. */
        at_wait_ms = AT_TURN_MS;
        int r = at_command_locked("AT+ESUO?", reply, sizeof reply, final, sizeof final, why, why_size);
        at_wait_ms = 0;
        if (r) return stack == 0 ? 0 : -1;
        const char *said = strcmp(final, "OK") ? NULL : strstr(reply, "+ESUO:");
        if (!said) {
            if (stack == 0) { at_stack = 0; return 0; }
            snprintf(why, why_size, "this modem's AT channel is not turned to another SIM (AT+ESUO?: %s)", final);
            return -1;
        }
        at_stack = atoi(said + 6) - AT_HOME;
        if (at_stack != 0) note("%s: the AT channel was found on stack %d (asked for %d)", "ESUO", at_stack + 1, stack + 1);
    }
    if (at_stack == stack) return 0;
    snprintf(turn, sizeof turn, "AT+ESUO=%d", AT_HOME + stack);
    at_wait_ms = AT_TURN_MS;
    int r = at_command_locked(turn, reply, sizeof reply, final, sizeof final, why, why_size);
    at_wait_ms = 0;
    if (r) { at_stack = -1; return -1; } /* no answer: the channel's stack is unknown now */
    if (strcmp(final, "OK")) {
        snprintf(why, why_size, "the modem did not turn its AT channel to SIM stack %d: %s", stack + 1, final);
        return -1;
    }
    at_stack = stack;
    return 0;
}

/* Runs [command] on protocol stack [stack]: 0 the first (the helper's and the main SIM's commands), 1 the second… */
static int at_command_on(int stack, const char *command, char *reply, size_t reply_size, char *final, size_t final_size, char *why, size_t why_size) {
    reply[0] = 0;
    final[0] = 0;
    pthread_mutex_lock(&at_lock);
    int r = at_turn_locked(stack, why, why_size);
    /* A failed switch keeps a first-stack command of the helper's own from going out at all: none is better than one
     * on the other SIM's side. */
    if (r == 0) r = at_command_locked(command, reply, reply_size, final, final_size, why, why_size);
    pthread_mutex_unlock(&at_lock);
    return r;
}

static int at_command(const char *command, char *reply, size_t reply_size, char *final, size_t final_size, char *why, size_t why_size) {
    return at_command_on(0, command, reply, reply_size, final, final_size, why, why_size);
}


static int at_command_locked(const char *command, char *reply, size_t reply_size, char *final, size_t final_size, char *why, size_t why_size) {
    reply[0] = 0;
    final[0] = 0;
    if (!at_path[0]) { snprintf(why, why_size, "no AT channel on this phone"); return -1; }
    int fd = at_open();
    if (fd < 0) { snprintf(why, why_size, "%s: %s", at_path, strerror(errno)); return -1; }
    /* Anything the channel said before (unsolicited lines) is not this command's. */
    char junk[512];
    struct pollfd pj = {fd, POLLIN, 0};
    while (poll(&pj, 1, 30) > 0 && read(fd, junk, sizeof junk) > 0) {}
    char out[600];
    /* The RIL's socket gets the command's length first; both go out together. */
    int head = strcmp(at_path, RIL_ATCI) ? 0 : 4;
    int n = snprintf(out + head, sizeof out - 4, "%s\r", command);
    if (head) { out[0] = out[1] = 0; out[2] = (char)(n >> 8); out[3] = (char)n; }
    if (n <= 0 || n >= (int)sizeof out - 4 || write(fd, out, (size_t)(head + n)) != head + n) { close(fd); snprintf(why, why_size, "write to %s failed", at_path); return -1; }
    char line[1024];
    int line_len = 0;
    size_t used = 0;
    int64_t until = mono_ms() + (stopping ? STOP_MS : at_wait_ms ? at_wait_ms : AT_TIMEOUT_MS);
    int done = 0;
    while (!done) {
        int left = (int)(until - mono_ms());
        if (left <= 0 || aborted()) break;
        struct pollfd pa = {fd, POLLIN, 0};
        int ready = poll(&pa, 1, left < 200 ? left : 200);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0) break;
        char buf[512];
        ssize_t got = pa.revents & (POLLIN | POLLHUP) ? read(fd, buf, sizeof buf) : -1;
        if (head && got <= 0 && line_len > 0) {
            /* The RIL's socket writes bare text: a result with no line end after it, and nothing more comes. */
            line[line_len] = 0;
            if (final_line(line)) { snprintf(final, final_size, "%s", line); done = 1; break; }
        }
        if (!(pa.revents & (POLLIN | POLLHUP))) continue;
        if (got <= 0) { if (got < 0 && errno == EAGAIN) continue; break; }
        for (ssize_t i = 0; i < got && !done; i++) {
            char c = buf[i];
            if (c == 0) continue; /* the RIL's socket may end its strings with one */
            if (c == '\r' || c == '\n') {
                if (line_len == 0) continue;
                line[line_len] = 0;
                line_len = 0;
                if (!strcmp(line, command)) continue; /* the channel's echo */
                if (final_line(line)) { snprintf(final, final_size, "%s", line); done = 1; break; }
                size_t l = strlen(line);
                if (used + l + 2 < reply_size) {
                    if (used) reply[used++] = '\n';
                    memcpy(reply + used, line, l);
                    used += l;
                    reply[used] = 0;
                }
            } else if (line_len < (int)sizeof line - 1) {
                line[line_len++] = c;
            }
        }
    }
    close(fd);
    if (!done) { snprintf(why, why_size, "no final answer from %s in %d s", at_path, (at_wait_ms ? at_wait_ms : AT_TIMEOUT_MS) / 1000); return -1; }
    return 0;
}

/* ── EINFO: the L1 md_monitor leaves out, through the RIL's log (see EINFO_NAMES) ─────────────────── */

static int einfo_flag = -1, einfo_was = -1;
static int einfo_on[EINFO_COUNT];
static pid_t einfo_logcat = -1;
static volatile int einfo_fd = -1;
static char einfo_line[4096];
static int einfo_len = 0;
static int64_t einfo_total = 0;

/* Messages switched on. A handover can leave some stuck: on a Helio A22, after one under load only the EL1 status
 * keeps coming while PUSCH, CIQ and the uplink rate stop for good, and `,0` again changes nothing (the modem keeps
 * counting them on); switched off (`,1`) and on again half a second later, they come back at once. */
static int64_t einfo_seen[EINFO_COUNT], einfo_kicked[EINFO_COUNT];

/* The PUSCH report is the heaviest (1.3 KB per message, 2.5 KB of hex in rild's URC) and comes up to 9 times a second
 * on a Helio A22 with only background uplink (30–47 kbit/s): about 23 KB/s through the RIL's mux, whose 4 KB buffer
 * overflows during re-attaches (`Internal re-assembly buffer partly flushed`; lost bytes, AT answers among them, end
 * in a modem reset). So it is on only while the uplink rate (its own message) shows real traffic, and off again after
 * EINFO_PUSCH_QUIET_MS of quiet. */
#define EINFO_UL_BUSY_BPS 256000
#define EINFO_PUSCH_QUIET_MS 5000
static int einfo_pusch = -1, einfo_ul = -1;
static int64_t einfo_ul_busy = 0;

static int einfo_set(int k, int off) {
    char reply[256], final[64], why[160], command[64];
    snprintf(command, sizeof command, "AT+EINFO=%d,%d,%d", einfo_flag, einfo_types[k], off);
    return !at_command(command, reply, sizeof reply, final, sizeof final, why, sizeof why) && !strcmp(final, "OK");
}

static int einfo_arm(void) {
    int on = 0;
    int64_t now = mono_ms();
    for (int k = 0; k < EINFO_COUNT; k++) {
        if (!strcmp(EINFO_NAMES[k], "MSG_ID_EM_EL1_STATUS_PUSCH_RPT_IND")) einfo_pusch = k;
        if (!strcmp(EINFO_NAMES[k], "MSG_ID_EM_EL1_STATUS_UL_TPUT_IND")) einfo_ul = k;
    }
    for (int k = 0; k < EINFO_COUNT; k++) {
        if (einfo_types[k] <= 0 || k == einfo_pusch) continue;
        int ok = einfo_set(k, 0);
        einfo_on[k] |= ok;
        on += ok;
        einfo_seen[k] = einfo_kicked[k] = now;
    }
    return on;
}

#define EINFO_SILENT_MS 6000
#define EINFO_KICK_MS 10000
static volatile int einfo_running = 0;

/* A message silent for EINFO_SILENT_MS while the EL1 status keeps coming (radio on, SIM measured) is switched off and
 * on, at most every EINFO_KICK_MS; the status itself when it is silent. In idle the CIQ and uplink rate come every
 * second on a Helio A22, the PUSCH report whenever anything goes up. */
static void *einfo_watch(void *unused) {
    (void)unused;
    while (einfo_running) {
        usleep(1000000);
        int64_t now = mono_ms();
        pthread_mutex_lock(&lock);
        int64_t status = einfo_types[0] > 0 ? einfo_seen[0] : 0;
        int64_t busy = einfo_ul_busy;
        pthread_mutex_unlock(&lock);
        /* The PUSCH report while something goes up (see EINFO_UL_BUSY_BPS). */
        if (einfo_pusch >= 0 && einfo_types[einfo_pusch] > 0) {
            int want = busy && now - busy < EINFO_PUSCH_QUIET_MS;
            if (want && !einfo_on[einfo_pusch] && einfo_set(einfo_pusch, 0)) {
                einfo_on[einfo_pusch] = 1;
                pthread_mutex_lock(&lock);
                einfo_seen[einfo_pusch] = now;
                pthread_mutex_unlock(&lock);
                einfo_kicked[einfo_pusch] = now;
            } else if (!want && einfo_on[einfo_pusch] && einfo_set(einfo_pusch, 1)) {
                einfo_on[einfo_pusch] = 0;
            }
        }
        for (int k = 0; k < EINFO_COUNT && einfo_running; k++) {
            if (einfo_types[k] <= 0 || !einfo_on[k]) continue;
            pthread_mutex_lock(&lock);
            int64_t seen = einfo_seen[k];
            pthread_mutex_unlock(&lock);
            int alive = k == 0 || now - status < 3000;
            if (!alive || now - seen < EINFO_SILENT_MS || now - einfo_kicked[k] < EINFO_KICK_MS) continue;
            einfo_kicked[k] = now;
            einfo_set(k, 1);
            /* Switched on right after off, it stays off on a Helio A22 (the modem applies the off a moment later): so
             * on again after a pause, like two manual commands. */
            usleep(500000);
            einfo_set(k, 0);
        }
    }
    return NULL;
}

/* Requests SIM 1's EL1 status, PUSCH and uplink rate via rild (the helper's AT channel is SIM 1's) and follows rild's
 * log of them; a message that stops is restarted (einfo_watch). Only where md_monitor runs: it shows which SIM the L1
 * omits. */
static pthread_t einfo_thread;

/* Follows rild's log from its last line on, in a child; -1 when it could not start. */
static int einfo_follow(void) {
    int fds[2];
    if (pipe(fds)) return -1;
    pid_t pid = fork();
    if (pid == 0) {
        dup2(fds[1], 1);
        int null = open("/dev/null", O_WRONLY);
        if (null >= 0) dup2(null, 2);
        close(fds[0]);
        execl("/system/bin/logcat", "logcat", "-b", "radio", "-v", "raw", "-s", "AT:I", "-T", "1", (char *)NULL);
        _exit(127);
    }
    close(fds[1]);
    if (pid < 0) { close(fds[0]); return -1; }
    fcntl(fds[0], F_SETFL, fcntl(fds[0], F_GETFL) | O_NONBLOCK | O_CLOEXEC);
    einfo_logcat = pid;
    einfo_len = 0;
    einfo_fd = fds[0];
    return 0;
}

/* The child ends when logd restarts (seen on a Helio A22 7 minutes after the phone started): reaped, and rild's log
 * followed anew after EINFO_AGAIN_MS, since the modem goes on telling the RIL. */
#define EINFO_AGAIN_MS 5000
static int64_t einfo_again = 0;
static int einfo_closes = 0;

static void einfo_closed(int64_t now) {
    if (einfo_fd >= 0) close(einfo_fd);
    einfo_fd = -1;
    if (einfo_logcat > 0) { kill(einfo_logcat, SIGKILL); waitpid(einfo_logcat, NULL, 0); }
    einfo_logcat = -1;
    einfo_again = now + EINFO_AGAIN_MS;
}

static void start_einfo(void) {
    char reply[256], final[64], why[160];
    int any = 0;
    for (int k = 0; k < EINFO_COUNT; k++) any |= einfo_types[k] > 0;
    if (!any || at_command("AT+EINFO?", reply, sizeof reply, final, sizeof final, why, sizeof why) || strcmp(final, "OK")) return;
    const char *at = strstr(reply, "+EINFO:");
    if (!at) return;
    einfo_was = (int)strtol(at + 7, NULL, 10);
    einfo_flag = einfo_was | 8; /* the engineering mode's bit: EM indications on */
    int on = einfo_arm();
    if (!on || einfo_follow()) return;
    einfo_running = 1;
    if (pthread_create(&einfo_thread, NULL, einfo_watch, NULL)) einfo_running = 0;
    note("%s: %d messages of SIM 1 through the RIL (flag %d)", "einfo", on, einfo_flag);
}

/* Switches off what was switched on, as the engineering mode does (`,1` per message; the flag reset if it lacked the bit). */
static void stop_einfo(void) {
    char reply[256], final[64], why[160], command[64];
    if (einfo_running) { einfo_running = 0; pthread_join(einfo_thread, NULL); }
    if (einfo_logcat > 0) { kill(einfo_logcat, SIGTERM); waitpid(einfo_logcat, NULL, 0); einfo_logcat = -1; }
    int fd = einfo_fd;
    einfo_fd = -1;
    if (fd >= 0) close(fd);
    for (int k = 0; k < EINFO_COUNT; k++) {
        if (!einfo_on[k]) continue;
        snprintf(command, sizeof command, "AT+EINFO=%d,%d,1", einfo_flag, einfo_types[k]);
        at_command(command, reply, sizeof reply, final, sizeof final, why, sizeof why);
        einfo_on[k] = 0;
    }
    if (einfo_was >= 0 && einfo_was != einfo_flag) {
        snprintf(command, sizeof command, "AT+EINFO=%d", einfo_was);
        at_command(command, reply, sizeof reply, final, sizeof final, why, sizeof why);
    }
}

static int hex_value(char c) {
    return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
}

/* "[0] AT< +ENWINFO: 249,0101…": kept as the message itself (with a synthesized 28-byte header: the source module,
 * SIM 1's as 0 or one of SIM 2's, the id at 6, the EM index at 24), beside md_monitor's. */
static void einfo_line_in(const char *line) {
    const char *at = strstr(line, "AT< +ENWINFO: ");
    if (line[0] != '[' || !at) return;
    int slot = (int)strtol(line + 1, NULL, 10);
    char *end;
    long type = strtol(at + 14, &end, 10);
    if (*end != ',') return;
    int k;
    for (k = 0; k < EINFO_COUNT; k++) if (einfo_types[k] == type && einfo_msgs[k]) break;
    if (k == EINFO_COUNT) return;
    uint8_t message[28 + 1024];
    memset(message, 0, 28);
    uint16_t module = slot == 1 ? sim2_module : 0;
    message[0] = (uint8_t)module;
    message[1] = (uint8_t)(module >> 8);
    message[6] = (uint8_t)einfo_msgs[k];
    message[7] = (uint8_t)(einfo_msgs[k] >> 8);
    wr32le(message + 24, (uint32_t)type);
    int n = 28;
    for (const char *h = end + 1; n < (int)sizeof message; h += 2) {
        int hi = hex_value(h[0]), lo = hi >= 0 ? hex_value(h[1]) : -1;
        if (hi < 0 || lo < 0) break;
        message[n++] = (uint8_t)(hi << 4 | lo);
    }
    if (n == 28) return;
    pthread_mutex_lock(&lock);
    keep_em(einfo_msgs[k], module, message, n);
    einfo_total++;
    if (slot == 0) einfo_seen[k] = mono_ms();
    /* The uplink rate (ulTputVal, bit/s, at 32): what switches the PUSCH report on. */
    if (slot == 0 && k == einfo_ul && n >= 36 && rd32le(message + 32) >= EINFO_UL_BUSY_BPS) einfo_ul_busy = mono_ms();
    pthread_mutex_unlock(&lock);
}

static int drain_einfo(void) {
    int fd = einfo_fd;
    if (fd < 0) return -1;
    char buf[4096];
    for (;;) {
        ssize_t got = read(fd, buf, sizeof buf);
        if (got == 0) return -1;
        if (got < 0) return errno == EAGAIN || errno == EINTR ? 0 : -1;
        for (ssize_t i = 0; i < got; i++) {
            if (buf[i] == '\n') {
                einfo_line[einfo_len] = 0;
                einfo_line_in(einfo_line);
                einfo_len = 0;
            } else if (einfo_len < (int)sizeof einfo_line - 1) {
                einfo_line[einfo_len++] = buf[i];
            }
        }
    }
}

/* ── The app's requests ───────────────────────────────────────────────── */

typedef struct { char *p; size_t len, cap; } Out;

static void out_add(Out *o, const char *s, size_t n) {
    if (o->len + n + 1 > o->cap) {
        size_t cap = o->cap ? o->cap * 2 : 65536;
        while (cap < o->len + n + 1) cap *= 2;
        char *grown = realloc(o->p, cap);
        if (!grown) return;
        o->p = grown;
        o->cap = cap;
    }
    memcpy(o->p + o->len, s, n);
    o->len += n;
    o->p[o->len] = 0;
}

static void out_str(Out *o, const char *s) { out_add(o, s, strlen(s)); }

/* A JSON string, quotes included. */
static void out_json(Out *o, const char *s) {
    out_add(o, "\"", 1);
    for (; *s; s++) {
        unsigned char c = (unsigned char)*s;
        char tmp[8];
        if (c == '"' || c == '\\') { tmp[0] = '\\'; tmp[1] = (char)c; out_add(o, tmp, 2); }
        else if (c < 0x20 || c == 0x7f) { snprintf(tmp, sizeof tmp, "\\u%04x", c); out_add(o, tmp, 6); }
        /* UTF-8 passes as is (valid JSON); the modem's own names are ASCII anyway. */
        else out_add(o, (const char *)&c, 1);
    }
    out_add(o, "\"", 1);
}

static void out_ring(Out *o, int64_t from, int64_t count) {
    static const char digits[] = "0123456789abcdef";
    char chunk[1024];
    int k = 0;
    for (int64_t i = 0; i < count; i++) {
        uint8_t b = ring[(from + i) % RING_BYTES];
        chunk[k++] = digits[b >> 4];
        chunk[k++] = digits[b & 15];
        if (k == (int)sizeof chunk) { out_add(o, chunk, (size_t)k); k = 0; }
    }
    out_add(o, chunk, (size_t)k);
}

static void out_hex(Out *o, const uint8_t *p, int n) {
    static const char digits[] = "0123456789abcdef";
    char chunk[1024];
    int k = 0;
    for (int i = 0; i < n; i++) {
        chunk[k++] = digits[p[i] >> 4];
        chunk[k++] = digits[p[i] & 15];
        if (k == (int)sizeof chunk) { out_add(o, chunk, (size_t)k); k = 0; }
    }
    out_add(o, chunk, (size_t)k);
}

static int64_t number_after(const char *line, const char *key, int64_t fallback) {
    const char *s = strstr(line, key);
    if (!s) return fallback;
    s = strchr(s + strlen(key), ':');
    return s ? strtoll(s + 1, NULL, 10) : fallback;
}

/* The string value of "line" (JSON escapes \" \\ \/ undone); 0 when there is none. */
static int line_value(const char *line, char *value, size_t size) {
    const char *s = strstr(line, "\"line\"");
    if (!s) return 0;
    s = strchr(s + 6, ':');
    if (!s) return 0;
    while (*++s == ' ') {}
    if (*s != '"') return 0;
    size_t n = 0;
    for (s++; *s && *s != '"'; s++) {
        char c = *s;
        if (c == '\\' && s[1]) c = *++s;
        if (n + 1 < size) value[n++] = c;
    }
    value[n] = 0;
    return *s == '"';
}

static int write_all(int fd, const char *p, size_t n) {
    while (n > 0) {
        ssize_t w = write(fd, p, n);
        if (w < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN) { struct pollfd pf = {fd, POLLOUT, 0}; poll(&pf, 1, 1000); continue; }
            return -1;
        }
        p += w;
        n -= (size_t)w;
    }
    return 0;
}

/* Numbers in a JSON array field (e.g. "codes":[…], "em":[…]); 0 when absent. */
static int u16s_of(const char *line, const char *key, uint16_t *want, int max) {
    int wanted = 0;
    const char *p = strstr(line, key);
    if (!p) return 0;
    p += strlen(key);
    while (*p == ' ') p++;
    if (*p != ':') return 0;
    p++;
    while (*p == ' ') p++;
    if (*p != '[') return 0;
    char *end;
    for (p++; wanted < max; p = end) {
        while (*p == ' ' || *p == ',') p++;
        long v = strtol(p, &end, 10);
        if (end == p) break;
        want[wanted++] = (uint16_t)v;
    }
    return wanted;
}

/* How often the log was restarted, and the thread that starts it. */
static int restarts = 0;

/* An AT command runs aside, its answer written by its own thread (up to AT_TIMEOUT_MS), so the helper keeps serving
 * the app's other connections; a blocked one was taken for gone. The descriptor is the thread's own copy. */
typedef struct { int fd; int stack; char command[512]; } AtJob;

static void *at_job(void *arg) {
    AtJob *job = arg;
    char reply[8192], final[96], why[160];
    Out o = {0};
    if (at_command_on(job->stack, job->command, reply, sizeof reply, final, sizeof final, why, sizeof why) == 0) {
        out_str(&o, "{\"ok\":true,\"reply\":");
        out_json(&o, reply);
        out_str(&o, ",\"final\":");
        out_json(&o, final);
    } else {
        out_str(&o, "{\"ok\":false,\"reply\":");
        out_json(&o, reply);
        out_str(&o, ",\"error\":");
        out_json(&o, why);
    }
    out_str(&o, "}\n");
    if (o.p) write_all(job->fd, o.p, o.len);
    free(o.p);
    close(job->fd);
    free(job);
    return NULL;
}

/* Turns the raw stream on (1 the records, 2 every byte) or off: its ring. Under [lock]. */
static void stream_set(int level) {
    if (level == stream_level) return;
    if (!ring_on(level > 0)) level = 0;
    stream_level = level;
}

/* {"cmd":"diag","since":N[,"all":true]} and {"cmd":"diag","on":false}: see the top. */
static int write_stream(int fd, const char *line) {
    stream_asked = mono_ms();
    if (strstr(line, "\"on\":false")) {
        pthread_mutex_lock(&lock);
        stream_set(0);
        pthread_mutex_unlock(&lock);
        return write_all(fd, "{\"ok\":true,\"level\":0}\n", 23);
    }
    const char *number = strstr(line, "\"since\":");
    uint32_t since = number ? (uint32_t)strtoul(number + 8, NULL, 10) : 0;
    char head[256];
    int hn = 0, r;
    uint8_t *out = NULL;
    size_t bytes = 0;
    pthread_mutex_lock(&lock);
    stream_set(strstr(line, "\"all\":true") ? 2 : 1);
    r = stream_answer(since, stream_level, -1, head, sizeof head, &hn, &out, &bytes);
    pthread_mutex_unlock(&lock);
    if (r < 0) {
        const char *no = "{\"ok\":false,\"error\":\"no memory for the stream\"}\n";
        return write_all(fd, no, strlen(no));
    }
    r = write_all(fd, head, (size_t)hn);
    if (r == 0 && bytes) r = write_all(fd, (const char *)out, bytes);
    free(out);
    return r;
}

static int answer(int fd, const char *line) {
    Out o = {0};
    char tmp[256];
    /* Before "raw" and the rest: command names are matched anywhere in the line. */
    if (strstr(line, "\"diag\"")) return write_stream(fd, line);
    if (strstr(line, "\"version\"")) {
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"version\":\"%s\",\"mode\":\"%s\",\"at\":", VERSION, mode);
        out_str(&o, tmp);
        out_json(&o, at_path);
        char sim[PROP_VALUE_MAX] = "";
        if (!strcmp(at_path, RIL_ATCI)) __system_property_get(RIL_ATCI_SIM, sim);
        out_str(&o, ",\"atsim\":");
        out_json(&o, sim);
        out_str(&o, ",\"error\":");
        out_json(&o, error_text);
        out_str(&o, "}\n");
    } else if (strstr(line, "\"state\"")) {
        int64_t mono = mono_ms();
        pthread_mutex_lock(&lock);
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"mode\":\"%s\",\"bytes\":%lld,\"age\":%lld,\"rate\":%.0f,\"started\":%s,\"ups\":%d,\"frames\":%lld,\"bad\":%lld,\"records\":%lld,\"codes\":%d,\"hw\":",
                 mode, (long long)total, (long long)(last_data < 0 ? -1 : mono - last_data), rate, log_ready ? "true" : "false", ups,
                 (long long)frames_total, (long long)frames_bad, (long long)records_total, rec_count);
        out_str(&o, tmp);
        out_json(&o, hw_name);
        out_str(&o, ",\"sw\":");
        out_json(&o, sw_name);
        out_str(&o, ",\"start\":");
        out_json(&o, start_note);
        snprintf(tmp, sizeof tmp, ",\"classic\":%s,\"em\":%lld,\"ota\":%lld,\"einfo\":%lld,\"einfo_closes\":%d,\"agent\":%s,\"dhl\":%lld,\"dhl_odd\":%lld,\"restarts\":%d", classic ? "true" : "false",
                 (long long)em_total, (long long)(ota_next - 1), (long long)einfo_total, einfo_closes, agent ? "true" : "false", (long long)dhl_total, (long long)dhl_odd, restarts);
        out_str(&o, tmp);
        out_str(&o, ",\"types\":{");
        for (int t = 0, any = 0; t < 256; t++) if (type_counts[t]) { snprintf(tmp, sizeof tmp, "%s\"%d\":%u", any++ ? "," : "", t, type_counts[t]); out_str(&o, tmp); }
        out_str(&o, "},\"emd\":[");
        for (int i = 0; i < emd_count; i++) {
            out_str(&o, i ? ",{\"cmd\":" : "{\"cmd\":");
            out_json(&o, emd_log[i].cmd);
            out_str(&o, ",\"reply\":");
            out_json(&o, emd_log[i].reply);
            out_str(&o, "}");
        }
        pthread_mutex_unlock(&lock);
        out_str(&o, "],\"error\":");
        out_json(&o, error_text);
        out_str(&o, "}\n");
    } else if (strstr(line, "\"raw\"")) {
        int64_t since = number_after(line, "\"since\"", 0);
        int64_t max = number_after(line, "\"max\"", 65536);
        if (max <= 0 || max > (1 << 20)) max = 1 << 20;
        int64_t oldest = total > RING_BYTES ? total - RING_BYTES : 0;
        int64_t from = since < oldest ? oldest : since > total ? total : since;
        int64_t count = total - from < max ? total - from : max;
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"from\":%lld,\"next\":%lld,\"hex\":\"", (long long)from, (long long)(from + count));
        out_str(&o, tmp);
        pthread_mutex_lock(&lock);
        out_ring(&o, from, count);
        pthread_mutex_unlock(&lock);
        out_str(&o, "\"}\n");
    } else if (strstr(line, "\"cmd\":\"em\"")) {
        /* {"cmd":"em","ids":[16370,…]}: the last of each of these engineering messages, by source module. */
        uint16_t want[128];
        int wanted = u16s_of(line, "\"ids\"", want, 128);
        int64_t mono = mono_ms();
        out_str(&o, "{\"ok\":true,\"em\":[");
        pthread_mutex_lock(&lock);
        int any = 0;
        for (int i = 0; i < em_count; i++) {
            EmRec *r = &ems[i];
            int hit = 0;
            for (int k = 0; k < wanted; k++) if (want[k] == r->msg) hit = 1;
            if (!hit) continue;
            snprintf(tmp, sizeof tmp, "%s{\"m\":%u,\"mod\":%u,\"age\":%lld,\"hex\":\"", any++ ? "," : "", r->msg, r->module, (long long)(mono - r->at));
            out_str(&o, tmp);
            out_hex(&o, r->data, r->len);
            out_str(&o, "\"}");
        }
        pthread_mutex_unlock(&lock);
        out_str(&o, "]}\n");
    } else if (strstr(line, "\"cmd\":\"nvram\"")) {
        uint8_t *message = malloc(NVRAM_MESSAGE_BYTES);
        int n = message ? hex_after(line, "\"hex\"", message, NVRAM_MESSAGE_BYTES) : -1;
        int64_t command = number_after(line, "\"dhl\"", -1), confirm = number_after(line, "\"cnf\"", -1);
        int64_t module = number_after(line, "\"module\"", -1), access = number_after(line, "\"access\"", -1);
        uint8_t *record = NULL;
        int record_len = 0;
        const char *why = "a malformed request";
        int r = -1;
        if (n > 0 && command > 0 && command < 256 && confirm > 0 && confirm < 65536 && module >= 0 && module < 65536 && access >= 0 && access < 256) {
            r = inject_wait((uint8_t)command, message, n, (uint16_t)confirm, (uint16_t)module, (uint8_t)access,
                            (int)number_after(line, "\"modfilter\"", -1), (int)number_after(line, "\"sapfilter\"", -1),
                            (int)number_after(line, "\"sap\"", -1), 6000, &record, &record_len, &why);
        }
        if (r == 0) {
            out_str(&o, "{\"ok\":true,\"hex\":\"");
            out_hex(&o, record, record_len);
            out_str(&o, "\"}\n");
        } else {
            out_str(&o, "{\"ok\":false,\"error\":");
            out_json(&o, why);
            out_str(&o, "}\n");
        }
        free(record);
        free(message);
    } else if (strstr(line, "\"cmd\":\"mddb\"")) {
        /* {"cmd":"mddb"} → {"ok":true,"path":…,"size":N,"images":"name:length,…"}: the modem's database, beside the
         * helper and readable by the app; "images" only when the partition had to be read for it. */
        char path[200] = "/data/local/tmp/efira-md1_mddb.edb", self[160], images[1536];
        ssize_t l = readlink("/proc/self/exe", self, sizeof self - 1);
        if (l > 0) { self[l] = 0; char *slash = strrchr(self, '/'); if (slash) { *slash = 0; snprintf(path, sizeof path, "%s/md1_mddb.edb", self); } }
        int r = restore_database(path, images, sizeof images);
        struct stat st;
        if (r == 0 && stat(path, &st) == 0) {
            snprintf(tmp, sizeof tmp, "{\"ok\":true,\"size\":%lld,\"path\":", (long long)st.st_size);
            out_str(&o, tmp);
            out_json(&o, path);
        } else {
            out_str(&o, "{\"ok\":false,\"error\":\"no database in the modem partition\"");
        }
        out_str(&o, ",\"images\":");
        out_json(&o, images);
        out_str(&o, "}\n");
    } else if (strstr(line, "\"cmd\":\"filter\"")) {
        /* {"cmd":"filter","name":"md1_emfilter"}: resends one of the modem's own filter images (md1_filter* carry the
         * CD AB 54 24 header, md1_emfilter is the commands themselves). */
        char image[64] = "";
        const char *at = strstr(line, "\"name\"");
        if (at && (at = strchr(at + 6, '"'))) {
            const char *end = strchr(at + 1, '"');
            if (end && end - at - 1 < (int)sizeof image) { memcpy(image, at + 1, (size_t)(end - at - 1)); image[end - at - 1] = 0; }
        }
        int valid = !strncmp(image, "md1_", 4) && !strpbrk(image, "/.");
        if (valid && log_ready && log_fd >= 0) send_phone_filter_named(image, strcmp(image, "md1_emfilter") != 0);
        out_str(&o, valid && log_ready && log_fd >= 0 ? "{\"ok\":true}\n" : "{\"ok\":false,\"error\":\"no such filter or no log\"}\n");
    } else if (strstr(line, "\"cmd\":\"emlog\"")) {
        /* {"cmd":"emlog","since":N}: the small engineering messages since N, in the order they came. */
        int64_t since = number_after(line, "\"since\"", 0);
        out_str(&o, "{\"ok\":true,\"msgs\":[");
        pthread_mutex_lock(&lock);
        int64_t first = em_next - EM_RING;
        if (since + 1 > first) first = since + 1;
        if (first < 1) first = 1;
        int any = 0;
        for (int64_t k = first; k < em_next; k++) {
            EmEvent *e = &em_ring[k % EM_RING];
            if (e->n != k) continue;
            snprintf(tmp, sizeof tmp, "%s{\"n\":%lld,\"t\":%lld,\"m\":%u,\"mod\":%u,\"hex\":\"", any++ ? "," : "", (long long)e->n, (long long)e->at, e->msg, e->module);
            out_str(&o, tmp);
            out_hex(&o, e->data, e->len);
            out_str(&o, "\"}");
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld}\n", (long long)(em_next - 1));
        pthread_mutex_unlock(&lock);
        out_str(&o, tmp);
    } else if (strstr(line, "\"cmd\":\"ota\"")) {
        int64_t since = number_after(line, "\"since\"", 0);
        out_str(&o, "{\"ok\":true,\"msgs\":[");
        pthread_mutex_lock(&lock);
        int64_t first = ota_next - OTA_RING;
        if (since + 1 > first) first = since + 1;
        if (first < 1) first = 1;
        int any = 0;
        for (int64_t k = first; k < ota_next; k++) {
            OtaRec *r = &otas[k % OTA_RING];
            if (r->n != k) continue;
            snprintf(tmp, sizeof tmp, "%s{\"n\":%lld,\"t\":%lld,\"id\":%u,\"mod\":%u,\"ch\":%u,\"pre\":\"", any++ ? "," : "", (long long)r->n, (long long)r->at, r->id, r->module, r->channel);
            out_str(&o, tmp);
            out_hex(&o, r->before, r->before_len);
            out_str(&o, "\",\"hex\":\"");
            out_hex(&o, r->data, r->len);
            out_str(&o, "\"}");
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld}\n", (long long)(ota_next - 1));
        pthread_mutex_unlock(&lock);
        out_str(&o, tmp);
    } else if (strstr(line, "\"cmd\":\"recent\"")) {
        /* {"cmd":"recent","since":N[,"codes":[…]][,"em":[…]]}: v19 logcodes, v34 0x13 em_info fallback (all without). */
        uint16_t want[64], em_want[32];
        int wanted = u16s_of(line, "\"codes\"", want, 64);
        int em_wanted = u16s_of(line, "\"em\"", em_want, 32);
        int64_t since = number_after(line, "\"since\"", 0);
        out_str(&o, "{\"ok\":true,\"msgs\":[");
        pthread_mutex_lock(&lock);
        int64_t first = recent_next - RECENT;
        if (since + 1 > first) first = since + 1;
        if (first < 1) first = 1;
        int any = 0;
        for (int64_t k = first; k < recent_next; k++) {
            Recent *r = &recent[k % RECENT];
            if (r->n != k) continue;
            if (wanted || em_wanted) {
                int hit = 0;
                if (wanted) {
                    uint16_t code = r->len >= 8 && (r->data[0] == 0x11 || r->data[0] == 0x20) ? rd16le(r->data + 6)
                        : r->len >= 28 && r->data[0] == 0x13 ? rd16le(r->data + 20) : 0;
                    for (int c = 0; c < wanted; c++) if (want[c] == code) { hit = 1; break; }
                }
                if (!hit && em_wanted && r->len >= 60 && r->data[0] == 0x13) {
                    uint32_t em = rd32le(r->data + 56);
                    for (int c = 0; c < em_wanted; c++) if (em_want[c] == em) { hit = 1; break; }
                }
                if (!hit) continue;
            }
            snprintf(tmp, sizeof tmp, "%s{\"n\":%lld,\"t\":%lld,\"hex\":\"", any++ ? "," : "", (long long)r->n, (long long)r->at);
            out_str(&o, tmp);
            out_hex(&o, r->data, r->len);
            out_str(&o, "\"}");
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld}\n", (long long)(recent_next - 1));
        pthread_mutex_unlock(&lock);
        out_str(&o, tmp);
    } else if (strstr(line, "\"records\"")) {
        /* {"cmd":"records"}: all of them, for the debug archive; {"cmd":"records","codes":[…],"em":[…]} (v17/v34): only
         * these logcodes or 0x13 em_info values, the app's poll every second. */
        uint16_t want[128], em_want[32];
        int wanted = u16s_of(line, "\"codes\"", want, 128);
        int em_wanted = u16s_of(line, "\"em\"", em_want, 32);
        int64_t mono = mono_ms();
        out_str(&o, "{\"ok\":true,\"records\":[");
        pthread_mutex_lock(&lock);
        int any = 0;
        for (int i = 0; i < rec_count; i++) {
            Rec *r = &recs[i];
            if (wanted || em_wanted) {
                int hit = 0;
                if (wanted) {
                    for (int k = 0; k < wanted; k++) if (want[k] == r->code) { hit = 1; break; }
                }
                if (!hit && em_wanted && r->type == 0x13 && r->len >= 60) {
                    uint32_t em = rd32le(r->data + 56);
                    for (int k = 0; k < em_wanted; k++) if (em_want[k] == em) { hit = 1; break; }
                }
                if (!hit) continue;
            }
            if (by_carrier(r->code) && r->hist_next > 0) {
                /* The last few, oldest first (the newest is the one the others name too). */
                int depth = hist_of(r->code);
                int first = r->hist_next > depth ? r->hist_next - depth : 0;
                for (int h = first; h < r->hist_next; h++) {
                    int k = h % depth;
                    snprintf(tmp, sizeof tmp, "%s{\"c\":%u,\"t\":%u,\"n\":%u,\"age\":%lld,\"hex\":\"", any++ ? "," : "", r->code, r->type, r->count, (long long)(mono - r->hist_at[k]));
                    out_str(&o, tmp);
                    out_hex(&o, r->hist[k], r->hist_len[k]);
                    out_str(&o, "\"}");
                }
                continue;
            }
            snprintf(tmp, sizeof tmp, "%s{\"c\":%u,\"t\":%u,\"n\":%u,\"age\":%lld,\"hex\":\"", any++ ? "," : "", r->code, r->type, r->count, (long long)(mono - r->at));
            out_str(&o, tmp);
            out_hex(&o, r->data, r->len);
            out_str(&o, "\"}");
        }
        pthread_mutex_unlock(&lock);
        out_str(&o, "]}\n");
    } else if (strstr(line, "\"cmd\":\"rtp\"")) {
        char tmp[256];
        pthread_mutex_lock(&lock);
        int64_t now = mono_ms();
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"seen\":%u,\"rtp\":%u,\"streams\":[", ims_seen, ims_rtp);
        out_str(&o, tmp);
        int first = 1;
        for (int i = 0; i < RTP_STREAMS; i++) {
            RtpStream *x = &rtp_streams[i];
            if (!x->used) continue;
            snprintf(tmp, sizeof tmp, "%s{\"stack\":%d,\"ssrc\":%u,\"pt\":%d,\"kind\":%d,\"n\":%u,\"bytes\":%llu,\"first\":%d,\"last\":%d,\"cycles\":%u,"
                     "\"ts\":%u,\"span\":%lld,\"age\":%lld}", first ? "" : ",", x->stack, x->ssrc, x->pt, x->kind, x->packets,
                     (unsigned long long)x->bytes, x->first_seq, x->last_seq, x->cycles, x->ts, (long long)(x->last_ms - x->first_ms), (long long)(now - x->last_ms));
            out_str(&o, tmp);
            first = 0;
        }
        out_str(&o, "],\"sample\":\"");
        for (int i = 0; i < rtp_sample_len; i++) { snprintf(tmp, sizeof tmp, "%02x", rtp_sample[i]); out_str(&o, tmp); }
        pthread_mutex_unlock(&lock);
        out_str(&o, "\"}\n");
    } else if (strstr(line, "\"at\"")) {
        char command[512];
        int valid = line_value(line, command, sizeof command) && (command[0] == 'A' || command[0] == 'a') &&
                    (command[1] == 'T' || command[1] == 't') && !strpbrk(command, "\r\n");
        if (!valid) {
            out_str(&o, "{\"ok\":false,\"error\":\"not an AT command\"}\n");
        } else {
            AtJob *job = calloc(1, sizeof *job);
            pthread_t thread;
            pthread_attr_t attr;
            pthread_attr_init(&attr);
            pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
            int copy = job ? fcntl(fd, F_DUPFD_CLOEXEC, 0) : -1;
            if (copy >= 0) {
                job->fd = copy;
                int stack = (int)number_after(line, "\"sim\"", 0);
                job->stack = stack < 0 || stack > 3 ? 0 : stack;
                snprintf(job->command, sizeof job->command, "%s", command);
            }
            int started = copy >= 0 && pthread_create(&thread, &attr, at_job, job) == 0;
            pthread_attr_destroy(&attr);
            if (started) return 0; /* the thread answers */
            if (copy >= 0) close(copy);
            free(job);
            out_str(&o, "{\"ok\":false,\"error\":\"no thread for the command\"}\n");
        }
    } else {
        out_str(&o, "{\"ok\":false,\"error\":\"unknown command\"}\n");
    }
    int r = o.p ? write_all(fd, o.p, o.len) : -1;
    free(o.p);
    return r;
}

static void on_signal(int sig) { (void)sig; quit = 1; }

int main(int argc, char **argv) {
    long app_uid = -1;
    const char *name = "efira_mtk";
    for (int i = 1; i + 1 < argc; i++) {
        if (!strcmp(argv[i], "-uid")) app_uid = strtol(argv[i + 1], NULL, 10);
        else if (!strcmp(argv[i], "-name")) name = argv[i + 1];
        else if (!strcmp(argv[i], "-filter")) filter_name = argv[i + 1];
        else if (!strcmp(argv[i], "-dump")) dump_fd = open(argv[i + 1], O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    }
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "-em")) em_filter = 1;
        else if (!strcmp(argv[i], "-keep")) keep_log = 1;
    }
    if (app_uid < 0) { fprintf(stderr, "usage: %s -uid <app uid> [-name <socket>]\n", argv[0]); return 2; }
    /* One lock for every helper copy (the app's, one run by hand): /dev is the device's own tmpfs. The log's start
     * waits for it (wait_previous); the app's requests do not. */
    lock_fd = open(LOCK_FILE, O_RDWR | O_CREAT | O_CLOEXEC, 0600);

    ring = malloc(RING_BYTES);
    recent = calloc(RECENT, sizeof(Recent));
    rbuf = malloc(RBUF);
    otas = calloc(OTA_RING, sizeof(OtaRec));
    cbuf = malloc(CBUF);
    em_ring = calloc(EM_RING, sizeof(EmEvent));
    if (!ring || !recent || !rbuf || !otas || !cbuf || !em_ring) return 3;

    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t name_len = strlen(name);
    if (name_len > sizeof a.sun_path - 2) name_len = sizeof a.sun_path - 2;
    memcpy(a.sun_path + 1, name, name_len);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, on_signal);
    signal(SIGPIPE, SIG_IGN);

    /* A helper told to exit releases the name at once (an older build only after restoring everything). */
    int bound = -1;
    for (int i = 0; i < 170 && !quit; i++) {
        bound = bind(server, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len));
        if (bound == 0 || errno != EADDRINUSE) break;
        usleep(100000);
    }
    if (bound < 0 || listen(server, 4) < 0) {
        fprintf(stderr, "socket %s: %s\n", name, strerror(errno));
        return 4;
    }

    /* The log: the wwan device where there is one, else the logger through the terminal; started, and the agent told
     * what to send, in a thread while the app is answered. Without a log the helper still serves AT. */
    find_at();
    pthread_t starter;
    int starter_running = pthread_create(&starter, NULL, start_log, NULL) == 0;
    if (!starter_running) start_log(NULL);

    int clients[MAX_CLIENTS];
    /* A request is one line; an NVRAM record written is in it as hex (up to 64 KB of record, 128 KB of text). */
    static char lines[MAX_CLIENTS][LINE_BYTES];
    int line_len[MAX_CLIENTS];
    /* A line longer than that is refused whole: cut short, a write would carry part of its record. */
    int line_over[MAX_CLIENTS];
    for (int i = 0; i < MAX_CLIENTS; i++) clients[i] = -1;
    int64_t last_request = mono_ms(), last_start = last_request;
    rate_mark_at = mono_ms();

    while (!quit) {
        struct pollfd pf[4 + MAX_CLIENTS];
        int np = 0;
        pf[np++] = (struct pollfd){server, POLLIN, 0};
        pf[np++] = (struct pollfd){log_ready ? log_fd : -1, POLLIN, 0};
        pf[np++] = (struct pollfd){log_ready ? mdm_data_fd : -1, POLLIN, 0};
        pf[np++] = (struct pollfd){log_ready ? einfo_fd : -1, POLLIN, 0};
        for (int i = 0; i < MAX_CLIENTS; i++) if (clients[i] >= 0) pf[np++] = (struct pollfd){clients[i], POLLIN, 0};
        int ready = poll(pf, np, 500);
        int64_t mono = mono_ms();
        if (mono - last_request > IDLE_MS) break;
        if (stream_level && mono - stream_asked > STREAM_IDLE_MS) {   /* the app stopped asking for the stream */
            pthread_mutex_lock(&lock);
            stream_set(0);
            pthread_mutex_unlock(&lock);
        }
        if (ready < 0) { if (errno == EINTR) continue; break; }
        if (log_ready && log_fd >= 0 && (pf[1].revents & POLLIN)) drain_log();
        if (log_ready && log_fd >= 0 && (pf[1].revents & (POLLERR | POLLHUP | POLLNVAL)) && !(pf[1].revents & POLLIN)) {
            /* The logger let go of the terminal (it stopped, or another tool took the port): the log ends, AT stays. */
            close(log_fd);
            log_fd = -1;
            note("%s: the logger closed it (%d)", "log", (int)(total >> 10), 0);
        }
        int mdm_closed = log_ready && mdm_data_fd >= 0 && (pf[2].revents & POLLIN) && drain_md_monitor() < 0;
        if (log_ready && mdm_data_fd >= 0 && (mdm_closed || (pf[2].revents & (POLLERR | POLLHUP | POLLNVAL)))) {
            close(mdm_data_fd);
            mdm_data_fd = -1;
            note("%s: trap receiver closed (%d)", "md_monitor", (int)em_total, 0);
        }
        if (agent && log_ready && restarts < MAX_RESTARTS && mono - last_start > RESTART_MS && last_data >= 0 && mono - last_data > STALL_MS) {
            /* An agent-answered modem's log went quiet (the logger restarted, another tool took the port, the modem
             * came back up with its own filters): start everything over. */
            if (starter_running) pthread_join(starter, NULL);
            log_ready = 0;
            close_log();
            feed_anew();
            restarts++;
            last_start = mono;
            note("%s: quiet for %d s, started over", "log", (int)((mono - last_data) / 1000), 0);
            starter_running = pthread_create(&starter, NULL, start_log, NULL) == 0;
            if (!starter_running) log_ready = 1;
        }
        if (legacy && !keep_log && log_ready && log_fd >= 0 && (total >= LEGACY_BYTES || mono - legacy_since > LEGACY_MS)) {
            /* Enough of the classic trace for the archive: the logger pauses, the port comes back. */
            close_log();
            mode = "legacy";
            note("%s: %d KB kept, the logger paused", "trace", (int)(total >> 10), 0);
        }
        if (log_ready && einfo_running && einfo_fd < 0 && mono >= einfo_again && einfo_follow()) einfo_again = mono + EINFO_AGAIN_MS;
        if (mono - rate_mark_at >= 5000) {
            rate = (double)(total - rate_mark_bytes) * 1000.0 / (double)(mono - rate_mark_at);
            rate_mark_at = mono;
            rate_mark_bytes = total;
        }
        if (pf[0].revents & POLLIN) {
            int fd = accept4(server, NULL, NULL, SOCK_CLOEXEC);
            if (fd >= 0) {
                struct ucred cr;
                socklen_t cl = sizeof cr;
                int slot = -1;
                for (int i = 0; i < MAX_CLIENTS; i++) if (clients[i] < 0) { slot = i; break; }
                if (slot < 0 || getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cr, &cl) < 0 || ((long)cr.uid != app_uid && cr.uid != 0)) {
                    close(fd);
                } else {
                    clients[slot] = fd;
                    line_len[slot] = 0;
                    line_over[slot] = 0;
                }
            }
        }
        if (log_ready && einfo_fd >= 0 && (pf[3].revents & (POLLIN | POLLHUP | POLLERR)) && drain_einfo() < 0) {
            einfo_closed(mono);
            if (!einfo_closes++) note("%s: the radio log closed (%d), followed anew", "einfo", (int)einfo_total, 0);
        }
        for (int k = 4; k < np; k++) {
            if (!(pf[k].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            int i;
            for (i = 0; i < MAX_CLIENTS; i++) if (clients[i] == pf[k].fd) break;
            if (i == MAX_CLIENTS) continue;
            char buf[8192];
            ssize_t got = read(clients[i], buf, sizeof buf);
            if (got <= 0) { close(clients[i]); clients[i] = -1; continue; }
            for (ssize_t j = 0; j < got; j++) {
                if (buf[j] == '\n') {
                    lines[i][line_len[i]] = 0;
                    last_request = mono_ms();
                    static const char too_long[] = "{\"ok\":false,\"error\":\"request too long\"}\n";
                    int failed = line_over[i] ? write_all(clients[i], too_long, sizeof too_long - 1) < 0 : answer(clients[i], lines[i]) < 0;
                    line_len[i] = 0;
                    line_over[i] = 0;
                    if (failed) { close(clients[i]); clients[i] = -1; break; }
                } else if (line_len[i] < (int)sizeof lines[i] - 1) {
                    lines[i][line_len[i]++] = buf[j];
                } else {
                    line_over[i] = 1;
                }
            }
        }
    }

    /* The name is freed at once for the next helper; anything still waiting is cut short, then everything restored. */
    quit = 1;
    close(server);
    for (int i = 0; i < MAX_CLIENTS; i++) if (clients[i] >= 0) close(clients[i]);
    if (starter_running) pthread_join(starter, NULL);
    stopping = 1;
    stop_einfo();
    stop_md_monitor();
    close_log();
    if (atci_started) service("stop", ATCI_SERVICE);
    return 0;
}
