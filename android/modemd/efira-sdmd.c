/*
 * efira-sdmd — the Efira app's root helper for a Samsung Shannon (Exynos) modem: Google Pixel 6 and later with an
 * Exynos modem, Samsung phones with an Exynos chip. GPL-3.0, like the app.
 *
 *   efira-sdmd -uid <app uid> [-name <abstract socket name>]
 *
 * The modem's diagnostic monitor (DM) speaks Samsung's SDM framing over /dev/umts_dm0 (/dev/nr_dm0 where a phone has only
 * that, DM_PORTS): 0x7F, two lengths, a stamp, the direction (0xA0 to the modem, 0xA1 from it), a group (high three
 * bits: the radio, i.e. the SIM, from 1; low five: the group), a command, a timestamp, the payload, 0x7E. The vendor's
 * DM daemon (dmd, init service "DM-daemon") keeps the port open; this helper stops it while reading and restarts it on
 * exit.
 *
 * The helper decodes nothing. It starts a DM session, selects the items the app reads, and keeps what comes: the last
 * packet of every periodic item (by radio, group and command) and, in a ring, the signalling (LTE and NR RRC and NAS)
 * as it passes, with RRC fragments joined (NR, and LTE messages too long for one packet). The app asks over an
 * abstract socket, one JSON line each way, only from its own uid (SO_PEERCRED):
 *
 *   {"cmd":"version"}           → {"ok":true,"version":"1","fw":"<modem firmware>","icd":"9.0"}
 *   {"cmd":"state"}             → {"ok":true,"items":[{"r":1,"g":2,"c":25,"age":120,"hex":"…"},…]}
 *                                 (metrics, common 0xF1 / 0xF2 numbered by their first word, as g 0x81 / 0x82, c = number)
 *   {"cmd":"l3","since":N}      → {"ok":true,"last":M,"msgs":[{"n":…,"t":<ms>,"k":<tick>,"r":1,"g":2,"c":82,"hex":"…"},…]}
 *                                 (k, from v34: the modem's own packet time, the u32 of its SDM header in 1/32768 s;
 *                                 a fragmented RRC message has the last fragment's)
 *                                 (from v39 also "clock":{"t":<ms>,"k":<tick>}: the packet that arrived least after
 *                                 its tick, any kind, by which the app times messages the modem kept from before)
 *                                 (also the random access items and IMS SIP messages, common 0x03, those in parts
 *                                 (common 0x06, from v36) joined into one 0x03; each NR random access metric as it
 *                                 came, g 1, c 0xF1 / 0xF2, numbered as above)
 *   {"cmd":"diag","since":N}    → {"ok":true,"level":1,"last":M,"more":…,"lost":K,"dropped":-1,"bytes":B}, a newline and
 *                                 B bytes: the raw stream (stream_ring.h), every frame the modem sent, as it came,
 *                                 while the app requests it (off by default). Meanwhile the modem is asked for every
 *                                 item of every group (0xFF, as the common group always is);
 *                                 {"cmd":"diag","on":false}, or no "diag" for STREAM_IDLE_MS, restores the usual
 *                                 selection.
 *
 * From v38 also the modem's own service menu (band lists, NR mode, frequency locks), for phones without the vendor's
 * engineering interface (efira-engd's HAL); its screens come in efira-engd's shape, after the modem has drawn them
 * (each waits up to "wait" ms, default MENU_WAIT_MS; "quiet", "until" and "until_ms" as there):
 *
 *   {"cmd":"menu_open","part":1}  → the first screen (part 0 the main menu, 1 "Network Setting")
 *   {"cmd":"menu_select","line":N} / {"cmd":"menu_back"} / {"cmd":"menu_text","text":"1300"} → the next screen
 *   {"cmd":"menu_screen"}         → the last screen at once;   {"cmd":"menu_close"} → {"ok":true}
 *
 * Trailing zero bytes of a periodic item are dropped (the modem pads to a fixed size); a reader treats missing bytes
 * as zeros. The modem's start answer also names the phone's IMEIs: only the firmware name is kept. With nobody asking
 * for IDLE_MS, the session is stopped, dmd restarted, and the helper exits.
 */
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define VERSION "60"
#define DMD_SERVICE "DM-daemon"
#define IDLE_MS 20000
#define RING 256
#define MAX_MSG 16384
#define MAX_ITEMS 256
#define MAX_CLIENTS 4

#include "stream_ring.h"
#include "sip_cap.h"
#define STREAM_IDLE_MS 20000
#define MENU_WAIT_MS 4000
#define MENU_QUIET_MS 40
#define DM_ERROR_MS 100

static int dm = -1;
static struct sip_cap sip_cap;
static int sdm_sip_seen = 0;
static int stream_level;            /* the raw stream: 0 off, 1 on (every item selected) */
static int64_t stream_asked;        /* the app's last "diag" (monotonic) */
static int dmd_was_running = 0;
static volatile sig_atomic_t quit = 0;
static char firmware[96] = "";
static int icd_major = 0, icd_minor = 0;

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static int64_t mono_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

/* ── Talking to the modem ─────────────────────────────────────────────── */

static void send_frame(uint8_t group, uint8_t command, const uint8_t *payload, int n) {
    uint8_t b[128];
    if (n < 0 || n > (int)sizeof b - 16) return;
    int inner = 2 + 3 + 4 + n + 2, i = 0;
    b[i++] = 0x7f;
    b[i++] = (inner + 3) & 0xff; b[i++] = (inner + 3) >> 8;
    b[i++] = 0;
    b[i++] = inner & 0xff; b[i++] = inner >> 8;
    b[i++] = 0; b[i++] = 0;              /* stamp */
    b[i++] = 0xa0;                       /* to the modem */
    b[i++] = group;
    b[i++] = command;
    b[i++] = 0; b[i++] = 0; b[i++] = 0; b[i++] = 0;
    if (n > 0) memcpy(b + i, payload, n);
    i += n;
    b[i++] = 0x7e;
    for (int tries = 0; tries < 20; tries++) {
        if (write(dm, b, i) == i) break;
        if (errno != EAGAIN) break;
        usleep(5000);
    }
    usleep(5000);
}

static void send_control(uint8_t command, const uint8_t *payload, int n) { send_frame(0x00, command, payload, n); }

/* The start key of Shannon modems from the Exynos 5123 on. */
static const uint8_t KEY[8] = {0x34, 0xdc, 0x12, 0xfe, 0x00, 0x00, 0x00, 0xc0};

/* A select request: first none (the modem keeps an earlier session's choice), then the count and each item with 1. */
static void select_items(uint8_t command, const uint8_t *items, int n) {
    static const uint8_t none = 0;
    send_control(command, &none, 1);
    uint8_t p[1 + 2 * 40];
    p[0] = (uint8_t)n;
    for (int i = 0; i < n; i++) { p[1 + 2 * i] = items[i]; p[2 + 2 * i] = 1; }
    send_control(command, p, 1 + 2 * n);
}

/* Requests the current values at once, including those sent only on change (the serving cell). */
static void refresh(void) {
    static const uint8_t all = 0xff;
    send_control(0x12, &all, 1);
    send_control(0x22, &all, 1);
    send_control(0x32, &all, 1);
    send_control(0x42, &all, 1);
    send_control(0x46, &all, 1);
}

/* Selects what the modem sends: the items the app reads; with the raw stream on, every item of every group. */
static void select_groups(void) {
    /* Common: every item (0xFF): basic information (technology), NR RRC and NR NAS messages, and 0xF1 / 0xF2, which
     * carry the metrics chosen below (NR cells, NR throughput, NR downlink statistics). 0xF2 comes only this way
     * (listed by number it is not sent) and brings thousands of packets a second; all but the few the app reads are
     * dropped on arrival. */
    static const uint8_t all = 0xff;
    send_control(0x10, &all, 1);
    /* LTE: cell search measurements, cell and neighbour levels, channel quality, the cells' PHY parameters (widths,
     * eNB antennas), RF, sync, the downlink and uplink as scheduled (resource blocks, MCS, modulation, block errors
     * by carrier), the random access attempt, carrier aggregation, the primary cell's own downlink window (0x1B "L1
     * Downlink Info v2": TTIs, resource blocks, modulations, CRC; kept in the log, not read: the last 1000 TTIs as a
     * window or added to running counters, by firmware), the random access settings (preambles, power ramping,
     * supervision, Msg3 HARQ), RLC and PDCP bytes by bearer (0x4B, 0x4C, every 0.96 s), the serving cell, RRC state,
     * RRC messages (0x54: those too long for one packet, in fragments), RACH messages, NAS EMM and ESM, and the VoLTE
     * RTP packets sent and received (without a SIM, summed below). From v24 also 0x15 L1 events (random access: trigger
     * and failure point; kept as messages, each counts) and 0x75, the modem's own RTP receive statistics in a call.
     * 0x58 (the SIM's IMSI) is not requested: the app reads the IMSI from the card. */
    static const uint8_t lte[] = {0x01, 0x02, 0x05, 0x06, 0x10, 0x11, 0x12, 0x13, 0x15, 0x17, 0x19, 0x1b, 0x35, 0x36, 0x37,
                                  0x38, 0x4b, 0x4c, 0x50, 0x51, 0x52, 0x54, 0x55, 0x57, 0x5a, 0x5f, 0x70, 0x71, 0x75};
    if (stream_level) send_control(0x20, &all, 1);
    else select_items(0x20, lte, sizeof lte);
    /* EDGE (2G): the serving cell, the 2G neighbours (those identified with their BSIC, then the list's levels) and
     * the 3G ones; and the parts of a GPRS / EDGE transfer: RLC windows and DL coding (0x01), the quality the phone
     * reports (0x03), its channel (0x04), the state and timeslots each way (0x0a), levels and transmit power (0x0b),
     * and each second's RLC blocks and octets with the coding each way (0x12). The modem has no item for LLC rates
     * (0x0d - 0x0f never come). */
    static const uint8_t edge[] = {0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x0a, 0x0b, 0x12};
    if (stream_level) send_control(0x30, &all, 1);
    else select_items(0x30, edge, sizeof edge);
    /* HSPA (3G, v29), by item number: power control SIR (0x00), transport channel blocks and errors (0x0e), active set
     * radio links (0x0f), the serving carrier's PSC and levels (0x10, "UL1 UMTS RF Info"), power control: TPC commands
     * (0x13) and the outer loop's SIR and BLER (0x14); HSDPA statistics (0x15), the measured cell sets: active,
     * monitored, unlisted, detected (0x17), other carriers, 2G and LTE (0x18, 0x19, 0x1e), internal measurements
     * (0x1a), the serving cell (0x1b), intra- and inter-frequency reselection (0x1c, 0x1d), RRC state and network
     * (0x20, 0x22), RACH and DPCH settings and uplink powers (0x28, 0x29, 0x2a), RLC acknowledged channels' PDU
     * counters (0x31), HSUPA statistics (0x35), MM / GMM (0x3a: LAC, RAC), from v51 each bearer's RLC bytes over the
     * last second (0x3b: 0x31 has no byte counts) and from v54 a call's speech frames by codec mode, received and sent
     * (0x60, 0x61). The app reads all but 0x0f, 0x18, 0x19, 0x1a and 0x1e. */
    static const uint8_t hspa[] = {0x00, 0x0e, 0x0f, 0x10, 0x13, 0x14, 0x15, 0x17, 0x18, 0x19, 0x1a, 0x1b, 0x1c, 0x1d, 0x1e, 0x20,
                                   0x22, 0x28, 0x29, 0x2a, 0x31, 0x35, 0x3a, 0x3b, 0x60, 0x61};
    if (stream_level) send_control(0x40, &all, 1);
    else select_items(0x40, hspa, sizeof hspa);
    /* CDMA (group 0x0b, v54): 1xRTT's and 1xEV-DO's basic information (0x00, 0x01: state, levels, PN) and their layer 3
     * messages (0x30, 0x31). A modem without CDMA, or not on it, sends none of them. */
    static const uint8_t cdma[] = {0x00, 0x01, 0x30, 0x31};
    if (stream_level) send_control(0x44, &all, 1);
    else select_items(0x44, cdma, sizeof cdma);
    /* NR "metrics": every item the modem has (it reports the count with the selection). */
    static const uint8_t metrics[13] = {0x00, 0x3e, 0, 0, 0, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x3f};
    send_control(0xa0, metrics, sizeof metrics);
    refresh();
}

static void start_session(void) {
    static const uint8_t trace_off[4] = {1, 0, 0, 0};
    static const uint8_t period = 3;         /* the modem's update period, the value usually requested */
    send_control(0x52, trace_off, 4);        /* trace stop */
    send_control(0x02, KEY, 8);              /* close a session left open (another tool, a killed helper) first */
    send_control(0x00, KEY, 8);              /* start */
    send_control(0x72, NULL, 0);             /* ILM stop */
    send_control(0x06, &period, 1);
    select_groups();
    static const uint8_t tcpip_off[4] = {0, 0, 0, 0};
    send_control(0x90, tcpip_off, 4);
}

static void stop_session(void) {
    if (dm < 0) return;
    send_control(0x02, KEY, 8);
}

/* ── The vendor's DM daemon ───────────────────────────────────────────── */

/* The DM port by the kernel's name for the modem's link, in the order tried. nr_dm0 is not checked on a phone. */
static const char *const DM_PORTS[] = { "/dev/umts_dm0", "/dev/nr_dm0" };
#define DM_PORTS_N ((int)(sizeof DM_PORTS / sizeof DM_PORTS[0]))
static const char *dm_port;

/* The first of [paths] that is a character device; NULL when none is. */
static const char *first_port(const char *const *paths, int count) {
    struct stat st;
    for (int i = 0; i < count; i++) if (stat(paths[i], &st) == 0 && S_ISCHR(st.st_mode)) return paths[i];
    return NULL;
}

static int dmd_running(void) {
    char value[PROP_VALUE_MAX] = "";
    __system_property_get("init.svc." DMD_SERVICE, value);
    return !strcmp(value, "running");
}

static void dmd_stop(void) {
    dmd_was_running = dmd_running();
    if (!dmd_was_running) return;
    if (__system_property_set("ctl.stop", DMD_SERVICE) != 0) system("/system/bin/stop " DMD_SERVICE " >/dev/null 2>&1");
    for (int i = 0; i < 60 && dmd_running(); i++) usleep(50000);
}

/* Whether another process still has the DM port open: init reports the daemon stopped before the process has released
 * the port, and anything it still reads (the modem's answer to our start) is lost to us. */
static int port_held(void) {
    DIR *proc = opendir("/proc");
    if (!proc) return 0;
    int self = getpid(), held = 0;
    struct dirent *e;
    while (!held && (e = readdir(proc))) {
        int pid = atoi(e->d_name);
        if (pid <= 0 || pid == self) continue;
        char path[64];
        snprintf(path, sizeof path, "/proc/%d/fd", pid);
        DIR *fds = opendir(path);
        if (!fds) continue;
        struct dirent *f;
        while ((f = readdir(fds))) {
            char link[64], target[64];
            snprintf(link, sizeof link, "/proc/%d/fd/%s", pid, f->d_name);
            ssize_t n = readlink(link, target, sizeof target - 1);
            if (n <= 0) continue;
            target[n] = 0;
            if (!strcmp(target, dm_port)) { held = 1; break; }
        }
        closedir(fds);
    }
    closedir(proc);
    return held;
}

static void dmd_restore(void) {
    if (!dmd_was_running) return;
    if (__system_property_set("ctl.start", DMD_SERVICE) != 0) system("/system/bin/start " DMD_SERVICE " >/dev/null 2>&1");
}

/* ── What the modem sends ─────────────────────────────────────────────── */

typedef struct { int key; int64_t at; int len; uint8_t *data; } Item;
static Item items[MAX_ITEMS];
static int item_count = 0;

typedef struct { int64_t n; int64_t at; uint32_t tick; int key; int len; uint8_t *data; } Msg;
static Msg ring[RING];
static int64_t next_number = 1;
/* SDM header time of the packet being parsed (v34), stamped on messages kept from it. */
static uint32_t packet_tick;

/*
 * The modem clock against ours: the packet that arrived least after its tick says (the tick counts 32768 a second and
 * wraps every 36.4 h). At a session's start the modem hands over what it kept, minutes or hours of it at once, and
 * answers with its state, which is live; that answer then holds the least lag. A reading older than CLOCK_FRESH_MS
 * gives way to a packet on time within CLOCK_LIVE_MS, so the clock follows drift. A restarted modem counts from zero
 * again and its packets lag like kept ones, but by a count shorter than the time since the last packet on time: it began
 * after that one. A lag past CLOCK_OLD_MS is no kept packet's either. Handed to the app with the signalling, which
 * times what was kept by it.
 */
#define CLOCK_FRESH_MS 10000
#define CLOCK_LIVE_MS 500
#define CLOCK_LATE_MS 1000
#define CLOCK_OLD_MS (12LL * 3600 * 1000)
static int64_t clock_at;
static uint32_t clock_tick;
static int clock_set;
static int64_t clock_live;               /* when a packet last came on time */

static void clock_seen(uint32_t tick) {
    if (tick == 0) return;
    int64_t now = now_ms();
    if (clock_set) {
        int64_t lag = now - clock_at - (int64_t)(int32_t)(tick - clock_tick) * 1000 / 32768;
        int restarted = (lag > CLOCK_LATE_MS || lag < -CLOCK_LATE_MS) && now - (int64_t)tick * 1000 / 32768 > clock_live;
        if (lag < CLOCK_LATE_MS) clock_live = now;
        if (!restarted && lag > 0 && lag < CLOCK_OLD_MS && !(now - clock_at > CLOCK_FRESH_MS && lag < CLOCK_LIVE_MS)) return;
    }
    clock_live = now;
    clock_at = now;
    clock_tick = tick;
    clock_set = 1;
}

/* RRC fragments being joined, by radio and message id: NR's (common 0x08) and LTE's long messages (LTE 0x54). */
typedef struct { int radio, id, total, have; int len; uint8_t data[MAX_MSG]; } Frag;
static Frag nr_frag = {.id = -1}, lte_frag = {.id = -1}, sip_frag = {.id = -1};

static void keep_item(int key, const uint8_t *p, int n) {
    while (n > 1 && p[n - 1] == 0) n--;      /* the modem's padding */
    Item *slot = NULL;
    for (int i = 0; i < item_count; i++) if (items[i].key == key) { slot = &items[i]; break; }
    if (!slot) {
        if (item_count == MAX_ITEMS) return;
        slot = &items[item_count++];
        slot->key = key;
        slot->data = NULL;
    }
    free(slot->data);
    slot->data = malloc(n);
    if (!slot->data) { slot->len = 0; return; }
    memcpy(slot->data, p, n);
    slot->len = n;
    slot->at = mono_ms();
}

static void keep_msg(int key, const uint8_t *p, int n) {
    if (n > MAX_MSG) n = MAX_MSG;
    Msg *m = &ring[next_number % RING];
    free(m->data);
    m->data = malloc(n > 0 ? n : 1);
    if (!m->data) { m->len = 0; return; }
    memcpy(m->data, p, n);
    m->len = n;
    m->key = key;
    m->at = now_ms();
    m->tick = packet_tick;
    m->n = next_number++;
}

/*
 * An RRC message in fragments: total fragments, this one's number (from 1), message id, channel, direction, length
 * (u16), bytes. NR RRC (common 0x08) and likewise an LTE RRC message too long for one LTE 0x52 packet (LTE 0x54: the
 * phone's UE Capability Information; older modems send their RRC ASN.1 version under 0x54, a packet under 7 bytes).
 * Kept joined, as one fragment of one.
 */
static void rrc_fragment(Frag *frag, int key, int radio, const uint8_t *p, int n) {
    if (n < 7) return;
    int total = p[0], index = p[1], id = p[2];
    if (total <= 1) { keep_msg(key, p, n); return; }
    if (index == 1 || frag->radio != radio || frag->id != id) {
        frag->radio = radio; frag->id = id; frag->total = total; frag->have = 0; frag->len = 7;
        memcpy(frag->data, p, 7);
    }
    if (index != frag->have + 1) return;
    int add = n - 7;
    if (frag->len + add > MAX_MSG) add = MAX_MSG - frag->len;
    memcpy(frag->data + frag->len, p + 7, add);
    frag->len += add;
    frag->have = index;
    if (frag->have == frag->total) {
        int length = frag->len - 7;
        frag->data[0] = 1; frag->data[1] = 1;
        frag->data[5] = length & 0xff; frag->data[6] = (length >> 8) & 0xff;
        keep_msg(key, frag->data, frag->len);
        frag->id = -1;
    }
}

/*
 * A common signalling item in parts (common 0x06; an Exynos 5123 sends a SIP INVITE with its SDP so, in frames of at
 * most 2000 bytes): total parts, this one's number (from 1), message id, then the item as common 0x03 has it (kind, a
 * byte, direction, length u16, bytes), every part with its own header and the length of its own bytes. Kept joined,
 * as one 0x03 item.
 */
static void common_parts(Frag *frag, int radio, const uint8_t *p, int n) {
    if (n < 8) return;
    if (p[3] == 0x40 || p[3] == 0x41) sdm_sip_seen = 1;
    int total = p[0], index = p[1], id = p[2];
    int key = (radio << 16) | (0x01 << 8) | 0x03;
    int add = p[6] | (p[7] << 8);
    if (add > n - 8) add = n - 8;
    if (total <= 1) { keep_msg(key, p + 3, 5 + add); return; }
    if (index == 1 || frag->radio != radio || frag->id != id) {
        frag->radio = radio; frag->id = id; frag->total = total; frag->have = 0; frag->len = 5;
        memcpy(frag->data, p + 3, 5);
    }
    if (index != frag->have + 1) return;
    if (frag->len + add > MAX_MSG) add = MAX_MSG - frag->len;
    memcpy(frag->data + frag->len, p + 8, add);
    frag->len += add;
    frag->have = index;
    if (frag->have == frag->total) {
        int length = frag->len - 5;
        frag->data[3] = length & 0xff; frag->data[4] = (length >> 8) & 0xff;
        keep_msg(key, frag->data, frag->len);
        frag->id = -1;
    }
}

/* ── VoLTE: the RTP packets, a second at a time ────────────────────────── */

/*
 * LTE 0x70 (sent) and 0x71 (received) report every RTP packet of a call, 50 a second each way, without a SIM (radio
 * 0): size (u16, the whole RTP packet, header included), two bytes, the RTP header's first byte, marker and payload
 * type, sequence number (u16), timestamp and SSRC (u32, all little-endian). Summed here into one item per direction per
 * second (group 0x83: 3 received, 4 sent). Packet time is the SDM header's (1/32768 s); from it and the RTP timestamps
 * the RFC 3550 interarrival jitter is kept, at the clock rate the stream's own 20 ms steps reveal.
 *
 * The records carry no payload bytes, so the codec rate can only come from the size. A speech packet is one that
 * follows the one before by one frame (20 ms of timestamp) with the same size: silence descriptors come three or more
 * frames apart. Its size is kept through silence until the stream or its payload type changes.
 *
 * What the voice bearer adds to each packet (the PDCP header and the IP, UDP and RTP headers, compressed if RoHC is on)
 * comes from LTE 0x4C, the PDCP bytes per bearer over a window that ends at the record (voice_record). The window's RTP
 * packets are picked by the modem's clock. Sent, a window counts only where the bearer carried exactly as many PDUs, so
 * no RTCP; received, the bearer also carries RoHC feedback every second, told apart by size (voice_down).
 */
#define RTP_MARKS 128                /* over two seconds at 50 packets a second */
typedef struct {
    int seen, quiet;             /* had packets; windows without any since (reported for a few, then dropped) */
    uint32_t ssrc, last_ts, last_tick, clock, size, pt;
    uint32_t speech;             /* last speech packet's size (see above); 0: none yet */
    uint16_t last_seq;
    int have_last;
    double jitter_us;
    uint32_t packets, bytes, lost, total, total_lost;
    struct { uint32_t tick, size; } marks[RTP_MARKS];
    uint32_t marked;                              /* packets put into marks since the stream began */
    uint32_t voice_pdus, voice_bytes, voice_rtp;  /* last window counted: PDUs, PDCP bytes, RTP packets' bytes; 0: none */
    uint32_t voice_guess;                         /* received: size << 8 | header bytes of the window before; 0: none */
    int64_t voice_at;                             /* when the voice bearer last carried anything, ms */
} Rtp;
static Rtp rtp[2];

static void rtp_record(int sent, const uint8_t *p, const uint8_t *b, int len) {
    if (len < 16) return;
    Rtp *r = &rtp[sent];
    uint32_t tick = p[11] | (p[12] << 8) | (p[13] << 16) | ((uint32_t)p[14] << 24);
    uint32_t size = b[0] | (b[1] << 8), seq = b[6] | (b[7] << 8);
    uint32_t ts = b[8] | (b[9] << 8) | (b[10] << 16) | ((uint32_t)b[11] << 24);
    uint32_t ssrc = b[12] | (b[13] << 8) | (b[14] << 16) | ((uint32_t)b[15] << 24);
    if (!r->have_last || ssrc != r->ssrc) {
        r->have_last = 1; r->ssrc = ssrc; r->jitter_us = 0; r->clock = 16000; r->total = 0; r->total_lost = 0; r->speech = 0;
        r->marked = 0; r->voice_pdus = r->voice_bytes = r->voice_rtp = r->voice_guess = 0;
    } else {
        uint32_t steps = (seq - r->last_seq) & 0xffff;
        if (steps > 1 && steps < 3000) { r->lost += steps - 1; r->total_lost += steps - 1; }
        if (steps >= 1 && steps < 3000) {
            uint32_t dtick = tick - r->last_tick, dts = ts - r->last_ts;
            /* A 20 ms frame (655 ticks) gives the clock: 160 per frame at 8 kHz, 320 at 16 kHz, … */
            if (steps == 1 && dtick > 600 && dtick < 720 && (dts == 160 || dts == 320 || dts == 640 || dts == 960)) r->clock = dts * 50;
            if (steps == 1 && dts * 50 == r->clock && size == r->size) r->speech = size;
            double d = dtick * 1e6 / 32768.0 - (double)dts * 1e6 / r->clock;
            if (d < 0) d = -d;
            if (d < 2e6) r->jitter_us += (d - r->jitter_us) / 16.0;
        }
    }
    r->last_seq = (uint16_t)seq; r->last_ts = ts; r->last_tick = tick;
    if ((uint32_t)(b[5] & 0x7f) != r->pt) r->speech = 0;
    r->size = size; r->pt = b[5] & 0x7f;
    r->packets++; r->bytes += size; r->total++;
    r->seen = 1; r->quiet = 0;
    r->marks[r->marked % RTP_MARKS].tick = tick; r->marks[r->marked % RTP_MARKS].size = size;
    r->marked++;
}

/*
 * LTE 0x4C (layout in the app's SdmDecode.pdcpBytes): windows up and down (ms), data bearer counts up and down (u8),
 * two bytes, then 20 bytes a bearer, up then down: id, RLC mode (1 unacknowledged: voice), two bytes, PDUs, bytes, two
 * words.
 */
#define VOICE_MIN_PACKETS 10
#define VOICE_QUIET_PACKETS 4
#define VOICE_GONE_MS 5000

/*
 * Header bytes per received packet in a window of [pdus] PDUs and [bytes], where the clock gives about [count] packets
 * (they are reported a little after their PDUs) of [payload] bytes each; 0 if it does not add up. Up to three of the
 * PDUs are RoHC feedback, 3 to 8 bytes each (6 seen, about two a second); what is left must divide evenly, so a window
 * with RTCP or changing headers mostly fails.
 */
static uint32_t voice_down(uint32_t pdus, uint32_t bytes, uint32_t count, uint32_t payload) {
    for (uint32_t extra = 0; extra <= 3 && extra + VOICE_MIN_PACKETS <= pdus; extra++) {
        uint32_t n = pdus - extra;
        if (n > count + 3 || count > n + 3 || bytes <= n * payload) continue;
        uint32_t left = bytes - n * payload, rest = left % n;
        if (left >= n && rest >= 3 * extra && rest <= 8 * extra) return left / n;
    }
    return 0;
}

static uint32_t rd32(const uint8_t *p);
static uint32_t rd16(const uint8_t *p);

static void voice_record(const uint8_t *b, int len) {
    if (len < 12) return;
    int ul_cnt = 0, dl_cnt = 0, dl_win_off = 4;
    if (b[8] <= 8 && b[9] <= 8 && 12 + 20 * (b[8] + b[9]) <= len) {
        ul_cnt = b[8];
        dl_cnt = b[9];
    } else {
        /* ICD 7.03 (Exynos 5300): [u32 upMs][u32 0][u32 downMs] followed by N UL + N DL 20-byte DRB records. */
        uint32_t w0 = rd32(b), w1 = rd32(b + 4), w2 = rd32(b + 8);
        int entries = (len - 12) / 20;
        if (w1 != 0 || w0 < 100 || w0 > 5000 || w2 < 100 || w2 > 5000 || entries < 2 || (entries & 1) || entries > 16 || 12 + 20 * entries > len) return;
        ul_cnt = dl_cnt = entries / 2;
        dl_win_off = 8;
    }
    for (int sent = 0; sent < 2; sent++) {
        Rtp *r = &rtp[sent];
        const uint8_t *w = b + (sent ? 0 : dl_win_off);
        uint32_t ms = w[0] | (w[1] << 8) | (w[2] << 16) | ((uint32_t)w[3] << 24);
        if (ms < 100 || ms > 2000) ms = 960;      /* an Exynos 5400 leaves it out */
        uint32_t ticks = ms * 32768 / 1000, count = 0, sum = 0, first = 0;
        int same = 1;
        for (uint32_t i = 0; i < RTP_MARKS && i < r->marked; i++) {
            if (packet_tick - r->marks[i].tick >= ticks) continue;
            if (!count++) first = r->marks[i].size;
            else if (r->marks[i].size != first) same = 0;
            sum += r->marks[i].size;
        }
        const uint8_t *e = b + 12 + (sent ? 0 : 20 * ul_cnt);
        int n_drb = sent ? ul_cnt : dl_cnt;
        for (int i = 0; i < n_drb; i++, e += 20) {
            if (e[1] != 1) continue;
            uint32_t pdus = e[4] | (e[5] << 8) | (e[6] << 16) | ((uint32_t)e[7] << 24);
            uint32_t bytes = e[8] | (e[9] << 8) | (e[10] << 16) | ((uint32_t)e[11] << 24);
            if (pdus == 0) continue;
            r->voice_at = mono_ms();
            if (!sent) {
                /* Two windows in a row must agree: one alone may add up by chance. */
                int fits = same && count >= VOICE_MIN_PACKETS && first > 12;
                uint32_t each = fits ? voice_down(pdus, bytes, count, first - 12) : 0;
                uint32_t guess = each ? first << 8 | each : 0, before = r->voice_guess;
                r->voice_guess = guess;
                if (!guess || each > 0xff || guess != before) continue;
                r->voice_pdus = count; r->voice_bytes = count * (first - 12 + each); r->voice_rtp = count * first;
                continue;
            }
            if (pdus != count || count < VOICE_QUIET_PACKETS || bytes + 12 * count <= sum) continue;
            /* A call starts with whole headers: through silence the count may only go down from there. */
            if (count < VOICE_MIN_PACKETS && (!r->voice_pdus ||
                (uint64_t)(bytes + 12 * count - sum) * r->voice_pdus >= (uint64_t)(r->voice_bytes + 12 * r->voice_pdus - r->voice_rtp) * count)) continue;
            r->voice_pdus = pdus; r->voice_bytes = bytes; r->voice_rtp = sum;
        }
    }
}

/* ── LTE downlink modulation, a second at a time ─────────────────────── */

/*
 * LTE 0x12 reports every 200 ms or every second (the modem's choice), per carrier, how many transport blocks arrived
 * since the previous record and a one-TTI snapshot of RBs, MCS and modulation order (layout in SdmDecode.dlBlock).
 * Blocks are counted here by order per carrier and reported once a second as group 0x83, 5: the span, then for each of
 * 8 carriers the blocks by QPSK, 16QAM, 64QAM, 256QAM, 1024QAM (u32). Snapshot fields count only when the RB byte is
 * in 1…110; block counts (u16 ACK and u16 NACK) are summed whenever they are valid and within physical per-TTI bounds
 * (at most 2 blocks per ms, with a 1000 ms floor matching the longest report period).
 *
 * Group 0x83, 7 carries the span, then for each of 8 carriers 18 words: scheduled records, their RBs summed, blocks
 * received and failed, then for codewords 0 and 1 the MCS (0…28) summed and its count, then for codewords 0 and 1 how
 * many scheduled records used QPSK, 16QAM, 64QAM, 256QAM, 1024QAM. After the 8 carriers, a word per carrier gives the
 * ms its block counts cover (0 if unknown), followed at offset 612 by a tally word: bit 0 set when emitted by this
 * format, bits 1…31 holding the number of 0x12 records received for the radio during the second. The time is the
 * modem's packet clock (32768 Hz): arrival times bunch up when packets are read in batches.
 */
#define LTE_DOWN_WORDS 18
enum { LTE_DL_BLOCKS_PER_TTI = 2, LTE_DL_RECORD_MS = 1000 };
typedef struct {
    int seen; uint32_t mods[8][5]; uint32_t down[8][LTE_DOWN_WORDS];
    int ticking; uint32_t last_tick; uint32_t covered[8]; int unknown[8];
    uint32_t records;
} LteMods;
static LteMods lte_mods[3];

static void lte_dl_record(int radio, const uint8_t *b, int len) {
    if (radio < 1 || radio > 2) return;
    int icd = icd_major * 100 + icd_minor;
    /* Block sizes and field offsets by interface version (matches SdmDecode.dlBlock). */
    int pblock, sblock, prbs, pmcs, pord, packs, srbs, smcs, sord, sacks;
    if (icd == 0 || icd >= 533) {
        pblock = sblock = 43; prbs = srbs = 8; pmcs = smcs = 9; pord = sord = 11; packs = sacks = 15;
    } else if (icd >= 515) {
        pblock = sblock = 41; prbs = srbs = 8; pmcs = smcs = 9; pord = sord = 11; packs = sacks = 15;
    } else if (icd == 514) {
        pblock = 37; prbs = 8; pmcs = 9; pord = 11; packs = -1;
        sblock = 35; srbs = 6; smcs = 7; sord = 9; sacks = -1;
    } else if (icd >= 513) {
        pblock = sblock = 35; prbs = srbs = 6; pmcs = smcs = 7; pord = sord = 9; packs = sacks = -1;
    } else if (icd >= 503) {
        pblock = sblock = 31; prbs = srbs = 4; pmcs = smcs = -1; pord = sord = 5; packs = sacks = -1;
    } else {
        pblock = sblock = 31; prbs = srbs = 4; pmcs = smcs = -1; pord = sord = -1; packs = sacks = -1;
    }
    int pneed = packs >= 0 ? packs + 4 : (pord >= 0 ? pord + 2 : prbs + 1);
    if (len < pneed) return;
    LteMods *m = &lte_mods[radio];
    /* The first record, or one after a gap over 10 s (the reader stopped), covers an unknown time. */
    uint32_t gap = m->ticking ? (uint32_t)((uint64_t)(uint32_t)(packet_tick - m->last_tick) * 1000 / 32768) : 0;
    m->ticking = 1;
    m->last_tick = packet_tick;
    m->seen = 1;
    m->records++;
    uint32_t scells = len >= pblock + 4 ? rd32(b + pblock) : 0;
    if (scells > 7) scells = 7;
    for (uint32_t index = 0; index <= scells; index++) {
        int at = index == 0 ? 0 : (pblock + 4) + (int)(index - 1) * sblock;
        int rbs_off = index == 0 ? prbs : srbs;
        int mcs_off = index == 0 ? pmcs : smcs;
        int ord_off = index == 0 ? pord : sord;
        int ack_off = index == 0 ? packs : sacks;
        int need = ack_off >= 0 ? ack_off + 4 : (ord_off >= 0 ? ord_off + 2 : rbs_off + 1);
        if (at + need > len) break;
        uint32_t rbs = b[at + rbs_off];
        int scheduled = rbs >= 1 && rbs <= 110;
        uint32_t taken = 0, failed = 0;
        if (ack_off >= 0) {
            taken = b[at + ack_off] | (b[at + ack_off + 1] << 8);
            failed = b[at + ack_off + 2] | (b[at + ack_off + 3] << 8);
            if (taken + failed == 0 || taken == 0xffff) continue;
            uint32_t ms = gap > LTE_DL_RECORD_MS && gap <= 10000 ? gap : LTE_DL_RECORD_MS;
            if (taken + failed > LTE_DL_BLOCKS_PER_TTI * ms) continue;
        } else if (!scheduled) {
            continue;
        }
        if (gap > 0 && gap <= 10000) m->covered[index] += gap;
        else m->unknown[index] = 1;
        uint32_t *d = m->down[index];
        d[2] += taken;
        d[3] += failed;
        if (!scheduled) continue;
        d[0]++;
        d[1] += rbs;
        if (ord_off < 0) continue;
        int orders[2], words = 0;
        for (int w = 0; w < 2; w++) {
            int order = b[at + ord_off + w];
            if (order != 2 && order != 4 && order != 6 && order != 8 && order != 10) continue;
            orders[words++] = order;
            d[8 + 5 * w + order / 2 - 1]++;
            if (mcs_off >= 0) {
                int mcs = b[at + mcs_off + w];
                if (mcs <= 28) { d[4 + 2 * w] += mcs; d[5 + 2 * w]++; }
            }
        }
        if (words == 0) continue;
        uint32_t weight = ack_off >= 0 ? (taken + failed + words - 1) / words : 1u;
        for (int w = 0; w < words; w++) m->mods[index][orders[w] / 2 - 1] += weight;
    }
}

/* ── LTE uplink, a second at a time ──────────────────────────────────── */

/*
 * LTE 0x13 reports every 200 ms the uplink's last grant (layout in the app's SdmDecode.lteUplinkCell): the PCell's
 * 57-byte block, the SCell count (u32 at 57), then a 57-byte block for each SCell with an uplink (uplink CA). The modem
 * counts nothing by modulation, so the records are summed here (v35) and reported once a second as group 0x83, 11:
 * the span, then for each of 8 carriers (0 the PCell, then the SCell blocks in order) 12 words: the records with a
 * grant, their resource blocks summed, the MCS (0…28) summed and its count, the BLER (% × 100) summed and its count,
 * how many new transmissions (MCS 0…28; 29–31 request a retransmission and their order means nothing) used QPSK,
 * 16QAM, 64QAM, 256QAM, and the PUSCH power (dBm × 100, i32) summed and its count. A block with nothing sent (second
 * word 0), no resource blocks or no modulation adds nothing. Reported every second from a SIM's first 0x13 on, zeros
 * included: nothing went up.
 */
#define LTE_UP_WORDS 12
typedef struct { int seen; uint32_t up[8][LTE_UP_WORDS]; } LteUp;
static LteUp lte_up[3];

static void lte_ul_record(int radio, const uint8_t *b, int len) {
    if (radio < 1 || radio > 2) return;
    int icd = icd_major * 100 + icd_minor;
    /* Block sizes and field offsets by interface version (matches SdmDecode.ulBlock). */
    int block, sent_sz, rbs_off, mcs_off, ord_off, pwr_off;
    if (icd >= 1 && icd <= 502) {
        block = 48; sent_sz = 0; rbs_off = 4; mcs_off = -1; ord_off = -1; pwr_off = 6;
    } else if (icd >= 503 && icd <= 512) {
        block = 48; sent_sz = 0; rbs_off = 4; mcs_off = -1; ord_off = 5; pwr_off = 6;
    } else if (icd == 513) {
        block = 51; sent_sz = 2; rbs_off = 6; mcs_off = 7; ord_off = 8; pwr_off = 9;
    } else if (icd >= 514 && icd <= 532) {
        block = 53; sent_sz = 4; rbs_off = 8; mcs_off = 9; ord_off = 10; pwr_off = 11;
    } else {
        block = 57; sent_sz = 4; rbs_off = 8; mcs_off = 9; ord_off = 10; pwr_off = 11;
    }
    LteUp *u = &lte_up[radio];
    u->seen = 1;
    uint32_t scells = len >= block + 4 ? rd32(b + block) : 0;
    if (scells > 7) scells = 7;
    for (uint32_t index = 0; index <= scells; index++) {
        int at = index == 0 ? 0 : (block + 4) + (int)(index - 1) * block;
        if (at + pwr_off + 2 > len) break;
        uint32_t sent = sent_sz == 0 ? 1u : (sent_sz == 2 ? rd16(b + at + 4) : rd32(b + at + 4));
        uint32_t bler = rd32(b + at);
        int rbs = b[at + rbs_off];
        int mcs = mcs_off >= 0 ? b[at + mcs_off] : -1;
        int order = ord_off >= 0 ? b[at + ord_off] : -1;
        int power = (int16_t)(b[at + pwr_off] | (b[at + pwr_off + 1] << 8));
        if (sent == 0 || rbs < 1 || rbs > 110) continue;
        if (ord_off >= 0 && order != 2 && order != 4 && order != 6 && order != 8 && order != 10) continue;
        uint32_t *w = u->up[index];
        w[0]++;
        w[1] += rbs;
        if (mcs_off >= 0) {
            if (mcs <= 28) {
                w[2] += mcs;
                w[3]++;
                if (order <= 8) w[6 + order / 2 - 1]++;
            }
        } else if (ord_off >= 0 && order <= 8) {
            w[6 + order / 2 - 1]++;
        }
        if (bler <= 10000) { w[4] += bler; w[5]++; }
        if (power >= -5000 && power <= 3300) { w[10] += (uint32_t)power; w[11]++; }
    }
}

/*
 * WCDMA UL1 Power Control Info (0x04:0x13, per SIM, every 10 ms frame on DCH): u16 UL TPC bits at 0 (16 slots,
 * bit set = increase) and 16 × 2-bit DL TPC commands at 8..11 (non-zero = increase; missing trailing bytes count as 0).
 * Summed per SIM over a second and emitted as group 0x83, 15 (span, records, UL set bits, DL non-zero commands);
 * emitted for three quiet seconds after traffic stops so the app clears cleanly.
 */
typedef struct {
    int seen, quiet;
    uint32_t records, ul_bits, dl_cmds;
} WcdmaTpc;
static WcdmaTpc wcdma_tpc[3];

static void wcdma_tpc_record(int radio, const uint8_t *b, int len) {
    if (radio < 1 || radio > 2 || len < 1) return;
    WcdmaTpc *t = &wcdma_tpc[radio];
    uint16_t ul = b[0] | (len > 1 ? ((uint16_t)b[1] << 8) : 0);
    uint32_t ul_set = 0;
    for (int k = 0; k < 16; k++) if ((ul >> k) & 1u) ul_set++;
    uint32_t dl = 0;
    for (int i = 8; i < len && i < 12; i++) dl |= (uint32_t)b[i] << (8 * (i - 8));
    uint32_t dl_set = 0;
    for (int k = 0; k < 16; k++) if ((dl >> (2 * k)) & 3u) dl_set++;
    t->seen = 1;
    t->quiet = 0;
    t->records++;
    t->ul_bits += ul_set;
    t->dl_cmds += dl_set;
}

/* ── The NR scheduler's records, a second at a time ───────────────────── */

/* Carriers the physical layer's records distinguish: byte 4's low four bits are the carrier's number there (0 the
 * primary cell; in SA with n28 + n78 + n3, n78 was 2 and n3 4; in NR-DC n78 0, its SCell n79 2, the PSCell n257 3 and its
 * SCells 7, 8, 9). Not the RRC's SCell numbers: 0xF2 28 has both (byte 4 this one, byte 7 the serving cell's). Helpers
 * before v47 give it halved and cut at four. */
#define NR_CCS 16
static int nr_cc(const uint8_t *b) { return b[4] & 0x0f; }

/*
 * Uplink per physical-layer carrier (v31, item 10; since v47 item 13): with uplink CA each carrier sends its own PUSCH, reported
 * separately (the first carrier as the PCell, the others as SCells). Records 3 and 11 name their carrier like 5 and 6
 * do (byte 4, "CC Index"); 11 also has the PUSCH's own modulation order (bits 9–13 of the word at 8: 1 π/2-BPSK,
 * 2 QPSK, 4 16QAM, 6 64QAM, 8 256QAM) and whether it carried new data (bit 1; 0 = a retransmission).
 */
typedef struct {
    uint32_t grants, sent, sent_new, rbs, powers, layers;
    int32_t power;
    uint64_t bits, bits_new;
    uint32_t mods[5];            /* transmissions by modulation: BPSK, QPSK, 16QAM, 64QAM, 256QAM */
    uint16_t mcs[32];            /* the grants by MCS */
} UpCc;

/*
 * In a connection the modem logs the NR scheduler's decisions slot by slot (some slots, hundreds a second): 0xF1 5
 * the DL assignment and 6 its transport block's outcome, 3 the UL grant and 11 its transmission. The app needs only
 * their means, so they are summed here and reported once a second as two helper-defined items under group 0x83: 1 the
 * downlink, 2 the uplink (little-endian words, laid out as sched_turn() below writes them).
 */
typedef struct {
    int seen;                    /* the radio has sent such records: its summaries are reported from then on */
    uint32_t dl[13];             /* DCIs, RB sum, MCS sum, by modulation order 2..10 (5), blocks, layer sum, failed, kbit passed,
                                    the primary carrier's DCIs */
    uint32_t cc_dl[NR_CCS][12];  /* the same twelve per physical-layer carrier (v26): item 12 */
    uint32_t cc_bwp[NR_CCS];     /* v52: active DL BWP + 1 from 0xF1 5 (0 = unseen) */
    uint32_t ul[9];              /* grants, new, new MCS sum, retx, sent, RB sum, power sum, 64/256QAM table votes */
    uint32_t ul_layers;          /* most layers a primary-cell PUSCH used (v28) */
    int32_t ul_power;
    uint64_t ul_bits;            /* bits of sent blocks, retransmissions too: the UL PHY rate */
    uint16_t ul_mcs[32];
    /* The last grant's MCS by carrier and HARQ process: each carrier has its own processes. */
    uint8_t grant_mcs[NR_CCS][16];
    uint8_t grant_set[NR_CCS][16];
    UpCc cc_ul[NR_CCS];          /* item 13 (v31) */
} Sched;
static Sched sched[3];
static int64_t sched_started = 0;

static uint32_t rd32(const uint8_t *p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }
static uint32_t rd16(const uint8_t *p) { return p[0] | (p[1] << 8); }
static void wr32(uint8_t *p, uint32_t v) { p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24; }

/*
 * 0xF1 1, the NR physical layer's debug statistics ("NR PHY Debug Statistics"), ~25 records a second, one per cell
 * per round: PUSCH, PUCCH and SRS transmit power (whole dBm, words at 28, 32, 36; 0 = channel not sent). Summed here
 * per channel, zeros excluded, and reported once a second as item 6 under 0x83. From v25 also the rank last reported
 * for the primary cell (byte 16, 0 = rank 1; byte 4 names the carrier, [nr_cc]). From v31 the channel powers are also
 * summed per carrier, for item 13. From v46 also each carrier's last CQI (word at 20, 0 = none reported) for item 12: it
 * is 0xF2 28's, and unlike 28 is there when a recorder left 0xF2 out. Offsets are interface 9.00's, 56 bytes; older
 * interfaces lay it out otherwise and are told by length (48 and 60 bytes). A record of any other length is skipped: its
 * fields could be anything.
 */
typedef struct {
    int seen; uint32_t count[3]; int32_t sum[3]; int32_t last[3]; uint32_t rank; uint32_t cc_rank[NR_CCS];
    uint32_t cc_cqi[NR_CCS];     /* v46: each carrier's last CQI, for item 12 */
    uint32_t cqi;                /* v43: the primary cell's last CQI, where 0xF2 28 has none (60-byte records) */
    uint32_t csi_rank, csi_cqi;  /* v55: fallback rank/CQI from 0xF1 29 (NR PHY CSI Report) */
    int older;                   /* v33: records from an older interface (see nr_power_record): 1 of 48 bytes, 2 of 60 */
    uint32_t cc_count[NR_CCS][3]; int32_t cc_sum[NR_CCS][3];
} NrPower;
static NrPower nr_power[3];

/* PUSCH, PUCCH and SRS as halves per antenna (whole dBm, 0xFF not sent), [b] at PUSCH: antenna 0's are summed. */
static void nr_power_halves(NrPower *s, int cc, const uint8_t *b) {
    for (int i = 0; i < 3; i++) {
        int dbm = (int16_t)rd16(b + 4 * i);
        if (dbm == 0xff || dbm < -60 || dbm > 40) continue;
        s->count[i]++;
        s->sum[i] += dbm;
        s->last[i] = dbm;
        s->cc_count[cc][i]++;
        s->cc_sum[cc][i] += dbm;
    }
}

static void nr_power_record(int radio, const uint8_t *b, int len) {
    if (radio < 0 || radio > 2) return;
    NrPower *s = &nr_power[radio];
    if (len == 48) {
        /* v33, an older interface (ICD 7.00): no head with time and carrier, and powers as halves per antenna: the
         * SSB SINR on four receivers (bytes), the rank, the CQI, then PRACH, PUSCH, PUCCH and SRS on antennas 0 and 1
         * (0xFF: not sent), the total power, the MCS down and up, the layers. No carrier is named: the powers belong
         * to the transmitting carrier, the primary cell's without uplink CA; the rank, of unknown carrier, is
         * skipped. */
        s->seen = 1;
        s->older = 1;
        nr_power_halves(s, 0, b + 20);
        return;
    }
    if (len == 52) {
        /* v50, interface 6.22 (Exynos 5123): no head with time and carrier; four receiver SINRs as halves at
         * 4…11, rank at 12 (0 = rank 1), CQI at 16, PRACH/PUSCH/PUCCH/SRS as zero-extended i16 words (0 = not sent) at
         * 20…35, total power at 36, DL/UL MCS at 40/44, layers at 48. Idle records leave CQI and rank at 0, so rank is
         * taken only with a reported CQI. */
        uint32_t rank = rd32(b + 12), cqi = rd32(b + 16);
        s->seen = 1;
        s->older = 3;
        if (cqi >= 1 && cqi <= 15) {
            s->cqi = cqi;
            s->cc_cqi[0] = cqi;
            if (rank < 8) { s->rank = rank + 1; s->cc_rank[0] = rank + 1; }
        }
        for (int i = 0; i < 3; i++) {
            int dbm = (int16_t)rd32(b + 24 + 4 * i);
            if (dbm == 0 || dbm < -60 || dbm > 40) continue;
            s->count[i]++;
            s->sum[i] += dbm;
            s->last[i] = dbm;
            s->cc_count[0][i]++;
            s->cc_sum[0][i] += dbm;
        }
        return;
    }
    if (len == 60) {
        /* v43, interface 7.03 (Exynos 5300): the newer head with time and carrier, then the fields above with the SINR
         * as halves: four receivers at 12…19, the rank at 20 (0 = rank 1), the CQI at 24, PRACH at 28, PUSCH, PUCCH and
         * SRS from 32, the total power at 44, the MCS down and up, the layers. The rank agrees with the CSI reports
         * (0xF1 29). */
        uint32_t rank = rd32(b + 20), cqi = rd32(b + 24);
        int cc = nr_cc(b);
        s->seen = 1;
        s->older = 2;
        if (cc == 0 && rank < 8) s->rank = rank + 1;
        if (cc == 0 && cqi >= 1 && cqi <= 15) s->cqi = cqi;
        if (rank < 8) s->cc_rank[cc] = rank + 1;
        if (cqi >= 1 && cqi <= 15) s->cc_cqi[cc] = cqi;
        nr_power_halves(s, cc, b + 32);
        return;
    }
    if (len != 56) return;
    int cc = nr_cc(b);
    s->seen = 1;
    if (cc == 0 && b[16] < 8) s->rank = b[16] + 1u;
    if (b[16] < 8) s->cc_rank[cc] = b[16] + 1u;   /* every carrier's, for item 12 (v26) */
    uint32_t cqi = rd32(b + 20);
    if (cqi >= 1 && cqi <= 15) s->cc_cqi[cc] = cqi;
    for (int i = 0; i < 3; i++) {
        int32_t dbm = (int32_t)rd32(b + 28 + 4 * i);
        if (dbm == 0 || dbm < -60 || dbm > 40) continue;
        s->count[i]++;
        s->sum[i] += dbm;
        s->last[i] = dbm;
        s->cc_count[cc][i]++;
        s->cc_sum[cc][i] += dbm;
    }
}

/* v55: 0xF1 29 (NR PHY CSI Report, 8 bytes): bitfield [RI:2, Layer:2, CQI:4, CSI_Res:4, PMI...].
 * Provides fallback primary-cell rank and wideband CQI when 0xF1 1 / 0xF2 28 did not report them. */
static void nr_csi_report_record(int radio, const uint8_t *b, int len) {
    if (radio < 0 || radio > 2 || len < 8) return;
    uint32_t w = rd32(b + 4);
    uint32_t ri = (w & 3u) + 1u;
    uint32_t cqi = (w >> 4) & 0xfu;
    if (cqi < 1 || cqi > 15) return;
    NrPower *s = &nr_power[radio];
    s->seen = 1;
    if (s->older == 0) s->older = 4;
    s->csi_rank = ri;
    s->csi_cqi = cqi;
}

/* v55: 0xF1 8 (NR PHY SSB SINR), aggregated per second as item 14 under 0x83:
 * 16 bytes (packed 4×7-bit signed SINR at +12 on ICD 7.02/7.03), 12 bytes (packed at +8 without SCell Index),
 * or 20 bytes (4×8-bit signed SINR at +12 on ICD 9.00). -30 dB is the modem's unmeasured antenna floor. */
typedef struct {
    int seen;
    uint32_t ssb_cnt, ssb_rx_cnt[4];
    int32_t ssb_sum, ssb_rx_sum[4];
} NrPhySinr;
static NrPhySinr nr_phy_sinr[3];

static void nr_phy_sinr_record(int radio, const uint8_t *b, int len) {
    if (radio < 0 || radio > 2) return;
    if (len != 12 && len != 16 && len != 20) return;
    int packed = (len == 12 || len == 16);
    int at = (len == 12) ? 8 : 12;
    int sinr[4], chains = 0, best = -128;
    for (int i = 0; i < 4; i++) {
        sinr[i] = packed ? (int)((rd32(b + at) >> (7 * i)) & 0x7f) : (int8_t)b[at + i];
        if (packed && sinr[i] > 63) sinr[i] -= 128;
        if (sinr[i] > -30 && sinr[i] <= 60 && sinr[i] != 0) chains = i + 1;
    }
    if (!chains) return;
    for (int i = 0; i < chains; i++) {
        if (sinr[i] > -30 && sinr[i] <= 60 && sinr[i] > best) best = sinr[i];
    }
    if (best <= -30 || best > 60) return;
    NrPhySinr *s = &nr_phy_sinr[radio];
    s->seen = 1;
    s->ssb_cnt++;
    s->ssb_sum += best;
    for (int i = 0; i < chains; i++) {
        if (sinr[i] > -30 && sinr[i] <= 60) { s->ssb_rx_cnt[i]++; s->ssb_rx_sum[i] += sinr[i]; }
    }
}

/*
 * 0xF1 10, the CSI-RS SINR the physical layer measured on its tracking reference signals ("NR PHY ISR DC CSIRS
 * SINR"): an all-zero time word (no carrier named), a word, then four 8-byte elements: the SINR on RX 0…3 (signed
 * bytes, whole dB; 0 for an unused chain) and the TRS index. 44 bytes on interface 9.00; 7.00 lacks the second word
 * (40 bytes); 7.03 packs an element into a word (28 bytes): four signed 7-bit SINRs from the low bits, the index in
 * the top four. Item 9 ends with a word of 1 (from v44); the app takes an older
 * interface's sums only with it. Records of all carriers come mixed, and not even the
 * chains tell them apart (one n1 carrier on four chains sent as many records on two, with the same values). Summed
 * by chain count (the best chain's SINR) and reported once a second as item 9 under 0x83 (v27): the span, then for
 * 1…4 chains the element measurement count and their sum (dB). The app uses it only while there is one NR carrier.
 */
typedef struct { int seen; uint32_t count[4]; int32_t sum[4]; uint32_t rx_count[4]; int32_t rx_sum[4]; } CsiSinr;
static CsiSinr csi_sinr[3];

static void csi_sinr_record(int radio, const uint8_t *b, int len) {
    if (radio < 0 || radio > 2) return;
    if (len != 44 && len != 40 && len != 28 && len != 24) return;
    CsiSinr *s = &csi_sinr[radio];
    int packed = len == 28 || len == 24, size = packed ? 4 : 8;
    for (int at = (len == 40 || len == 24) ? 8 : 12; at + size <= len; at += size) {
        int sinr[4], chains = 0, best = -128;
        for (int i = 0; i < 4; i++) {
            sinr[i] = packed ? (int)((rd32(b + at) >> (7 * i)) & 0x7f) : (int8_t)b[at + i];
            if (packed && sinr[i] > 63) sinr[i] -= 128;
            if (sinr[i]) chains = i + 1;
        }
        if (!chains) continue;
        for (int i = 0; i < chains; i++) if (sinr[i] > best) best = sinr[i];
        if (best < -30 || best > 60) continue;
        s->seen = 1;
        s->count[chains - 1]++;
        s->sum[chains - 1] += best;
        for (int i = 0; i < chains; i++) {
            if (sinr[i] < -30 || sinr[i] > 60) continue;
            s->rx_count[i]++;
            s->rx_sum[i] += sinr[i];
        }
    }
}

/* Bits a resource element carries, × 1024, by MCS: TS 38.214 table 5.1.3.1-1 (to 64QAM) and 5.1.3.1-2 (to 256QAM). */
static const uint16_t EFF_64[29] = {240, 314, 386, 502, 616, 758, 898, 1052, 1204, 1358, 1360, 1512, 1736, 1960, 2212, 2464, 2632,
                                    2628, 2796, 3102, 3402, 3696, 3996, 4314, 4632, 4932, 5238, 5460, 5688};
static const uint16_t EFF_256[28] = {240, 386, 616, 898, 1204, 1512, 1736, 1960, 2212, 2464, 2632, 2796, 3102, 3402, 3696, 3996,
                                     4314, 4632, 4932, 5238, 5460, 5688, 6032, 6376, 6728, 7080, 7332, 7584};

/* Whether a block of `bits` bits on `rbs` resource blocks fits the MCS by this table: 80…170 elements per block. */
static int fits(uint32_t bits, uint32_t rbs, uint32_t eff) {
    uint64_t elements = (uint64_t)bits * 1024 / ((uint64_t)rbs * eff);
    return elements >= 80 && elements <= 170;
}

/*
 * v33: slot records of an older interface (ICD 7.00, seen on an Exynos 2200). There 5, 6 and 3 are four bytes
 * shorter (28, 48 and 24): the word after the head, "SCell Index", is missing (a part only some versions send), so
 * every later field sits four bytes earlier; 11 has the newer interface's length and layout. The word at 4 is not the
 * time with the carrier in its low bits but a bare carrier mark: 0 the primary cell, 5 the one SCell seen (n78 beside
 * a primary n3 in SA, n3 beside a primary n78 next to LTE). Such a record gets the missing word and keeps the mark where
 * the newer interface has the carrier's number (byte 4's low bits), and is then read like a newer one.
 */
static int older_slot_record(uint32_t id, int len) { return (id == 5 && len == 28) || (id == 6 && len == 48) || (id == 3 && len == 24); }
static int older_widen(const uint8_t *b, int len, uint8_t *wide) {
    memcpy(wide, b, 4);
    memset(wide + 4, 0, 8);
    wide[4] = b[4] & 0x0f;
    memcpy(wide + 12, b + 8, (size_t)len - 8);
    return len + 4;
}

static void sched_record(int radio, uint32_t id, const uint8_t *b, int len) {
    if (radio < 0 || radio > 2) return;
    Sched *s = &sched[radio];
    uint8_t wide[56];
    if (older_slot_record(id, len)) { len = older_widen(b, len, wide); b = wide; }
    if (id == 5 && len == 32) {              /* downlink assignment: MCS, resource blocks, modulation order, active BWP */
        int cc = nr_cc(b);
        uint32_t order = rd16(b + 30) >> 2;
        uint32_t bwp = (rd32(b + 16) >> 4) & 3;
        s->seen = 1;
        s->dl[0]++;
        if (cc == 0) s->dl[12]++;
        s->dl[1] += rd16(b + 28) >> 2;
        s->dl[2] += b[20] & 0x1f;
        if (order >= 2 && order <= 10 && !(order & 1)) s->dl[3 + order / 2 - 1]++;
        uint32_t *c = s->cc_dl[cc];
        c[0]++;
        c[1] += rd16(b + 28) >> 2;
        c[2] += b[20] & 0x1f;
        if (order >= 2 && order <= 10 && !(order & 1)) c[3 + order / 2 - 1]++;
        s->cc_bwp[cc] = bwp + 1;
    } else if (id == 6 && len == 40) {       /* v50, interface 6.22: 40-byte transport block without the layers word */
        uint32_t state = (rd32(b + 8) >> 14) & 3;
        s->seen = 1;
        s->dl[8]++;
        if (state == 0) s->dl[10]++; else s->dl[11] += rd32(b + 12) / 1000;
        uint32_t *c = s->cc_dl[nr_cc(b)];
        c[8]++;
        if (state == 0) c[10]++; else c[11] += rd32(b + 12) / 1000;
    } else if (id == 6 && len == 52) {       /* its transport block: both CRC bits set = received, none = failed */
        uint32_t state = (rd32(b + 12) >> 14) & 3;
        s->seen = 1;
        s->dl[8]++;
        s->dl[9] += rd32(b + 44);
        if (state == 0) s->dl[10]++; else s->dl[11] += rd32(b + 16) / 1000;
        uint32_t *c = s->cc_dl[nr_cc(b)];
        c[8]++;
        c[9] += rd32(b + 44);
        if (state == 0) c[10]++; else c[11] += rd32(b + 16) / 1000;
    } else if (id == 3 && len == 28) {       /* uplink grant: MCS (28…31 request a retransmission), HARQ process */
        uint32_t mcs = b[20] & 0x1f, process = b[21] & 0x0f;
        int k = nr_cc(b);
        s->seen = 1;
        s->ul[0]++;
        s->ul_mcs[mcs]++;
        if (mcs < 28) { s->ul[1]++; s->ul[2] += mcs; } else s->ul[3]++;
        s->grant_mcs[k][process] = (uint8_t)mcs;
        s->grant_set[k][process] = 1;
        s->cc_ul[k].grants++;
        s->cc_ul[k].mcs[mcs]++;
    } else if (id == 11 && (len == 36 || len == 24)) {      /* its transmission: resource blocks, the block's bits, PUSCH power × 10 */
        /* Interface <= 6.06 omits the 12-byte UCI block (24 bytes total, NumRB 8 bits at 22..29, TB size at +16,
         * TxPower at +20, no UL Layer). From 6.08 on it is 36 bytes: word at 8 has Msg3 (bit 0), new data (1),
         * antenna port, waveform, DMRS, modulation order (9–13), first RB, then the RB count (23–31); TB size at +28,
         * TxPower at +32; word at 12 holds UL Layer in bits 25–27 from interface 6.20 (earlier 6.x kept DMRS start
         * symbol index across bits 21–31). The UL rank is the second's maximum on the carrier, kept for the primary
         * cell (v28). */
        uint32_t w8 = rd32(b + 8);
        int compact = (len == 24);
        uint32_t rbs = compact ? ((w8 >> 22) & 0xff) : ((w8 >> 23) & 0x1ff);
        uint32_t bits = rd32(b + (compact ? 16 : 28));
        uint32_t process = (b[13] >> 5) | ((b[14] & 1) << 3);
        uint32_t fresh = (w8 >> 1) & 1, order = (w8 >> 9) & 0x1f;
        int k = nr_cc(b);
        uint32_t layers = (compact || (icd_major == 6 && icd_minor < 20)) ? 0 : ((rd32(b + 12) >> 25) & 7);
        int32_t power = (int32_t)rd32(b + (compact ? 20 : 32));
        s->seen = 1;
        if (k == 0 && layers > s->ul_layers) s->ul_layers = layers;
        s->ul[4]++;
        s->ul[5] += rbs;
        s->ul_bits += bits;
        if (power > -500 && power < 400) { s->ul_power += power; s->ul[6]++; }
        UpCc *c = &s->cc_ul[k];
        c->sent++;
        c->rbs += rbs;
        c->bits += bits;
        if (fresh) { c->sent_new++; c->bits_new += bits; }
        if (power > -500 && power < 400) { c->power += power; c->powers++; }
        if (layers > c->layers) c->layers = layers;
        if (order == 1) c->mods[0]++;
        else if (order >= 2 && order <= 8 && !(order & 1)) c->mods[order / 2]++;
        /* The UL MCS table in use is not reported: the block's size against its grant's MCS tells. */
        if (rbs > 0 && bits > 0 && s->grant_set[k][process] && s->grant_mcs[k][process] < 28) {
            uint32_t mcs = s->grant_mcs[k][process];
            int by64 = fits(bits, rbs, EFF_64[mcs]), by256 = fits(bits, rbs, EFF_256[mcs]);
            if (by64 && !by256) s->ul[7]++;
            if (by256 && !by64) s->ul[8]++;
        }
    }
}

/* Words a carrier takes in items 12 and 13. */
#define CC_DOWN 15
#define CC_UP 39

/* Once a second: reports the sums as items (zeros too: nothing was scheduled) and restarts them. */
static void sched_turn(int64_t mono) {
    if (sched_started == 0) sched_started = mono;
    if (mono - sched_started < 1000) return;
    uint32_t span = (uint32_t)(mono - sched_started);
    sched_started = mono;
    /* Slot records come without a SIM (radio 0): the app assigns them to the SIM 0xF2 28 names at the time, or without
     * any 28 to the one whose NR MAC counts. */
    for (int radio = 0; radio <= 2; radio++) {
        Sched *s = &sched[radio];
        if (!s->seen) continue;
        uint8_t down[4 + 4 * 13], up[4 + 4 * 9 + 4 + 2 * 32 + 4 + 4];
        wr32(down, span);
        for (int i = 0; i < 13; i++) wr32(down + 4 + 4 * i, s->dl[i]);
        wr32(up, span);
        for (int i = 0; i < 9; i++) wr32(up + 4 + 4 * i, s->ul[i]);
        wr32(up + 40, (uint32_t)s->ul_power);
        for (int i = 0; i < 32; i++) { up[44 + 2 * i] = s->ul_mcs[i] & 0xff; up[45 + 2 * i] = s->ul_mcs[i] >> 8; }
        wr32(up + 108, (uint32_t)(s->ul_bits / 1000));   /* kbit sent (v22) */
        wr32(up + 112, s->ul_layers);                    /* the primary cell's max UL layers, 0 none (v28) */
        keep_item((radio << 16) | (0x83 << 8) | 1, down, sizeof down);
        keep_item((radio << 16) | (0x83 << 8) | 2, up, sizeof up);
        /* The downlink per carrier (item 8 until v47, four carriers by half their number): the span, how many carriers
         * follow, then for each that had assignments, blocks, a rank or a CQI its number ([nr_cc]), item 1's first twelve
         * words and its last reported rank (0xF1 1 byte 16 + 1) and CQI (0 none); from v52 followed by one word per
         * listed carrier holding its last active DL BWP + 1 from 0xF1 5 (0 = unseen). */
        uint8_t cc[8 + 4 * CC_DOWN * NR_CCS + 4 * NR_CCS];
        int listed = 0, cc_list[NR_CCS];
        for (int k = 0; k < NR_CCS; k++) {
            uint32_t rank = nr_power[radio].cc_rank[k], cqi = nr_power[radio].cc_cqi[k];
            if (!s->cc_dl[k][0] && !s->cc_dl[k][8] && !rank && !cqi) continue;
            cc_list[listed] = k;
            uint8_t *at = cc + 8 + 4 * CC_DOWN * listed++;
            wr32(at, (uint32_t)k);
            for (int i = 0; i < 12; i++) wr32(at + 4 + 4 * i, s->cc_dl[k][i]);
            wr32(at + 52, rank);
            wr32(at + 56, cqi);
        }
        for (int i = 0; i < listed; i++) wr32(cc + 8 + 4 * CC_DOWN * listed + 4 * i, s->cc_bwp[cc_list[i]]);
        wr32(cc, span);
        wr32(cc + 4, (uint32_t)listed);
        keep_item((radio << 16) | (0x83 << 8) | 12, cc, 8 + 4 * CC_DOWN * listed + 4 * listed);
        /* The uplink per carrier (item 10 until v47, likewise): the span, how many carriers follow, then for each that had
         * grants, transmissions or a channel's power its number and 38 words: grants (3), transmissions (11), those with
         * new data, their RBs summed, kbit sent (retransmissions too), kbit of new data, how many gave the PUSCH power, its
         * sum (dBm × 10), the most layers, transmissions by modulation (BPSK, QPSK, 16QAM, 64QAM, 256QAM), then 0xF1 1's
         * PUSCH, PUCCH and SRS power for the carrier (count and sum in whole dBm, each), then grants by MCS (32 halves),
         * then bytes sent (retransmissions too) and bytes of new data, exact: an SCell sending a block or two of a few
         * hundred bits a second has 0 kbit. */
        uint8_t ul[8 + 4 * CC_UP * NR_CCS];
        listed = 0;
        for (int k = 0; k < NR_CCS; k++) {
            const UpCc *c = &s->cc_ul[k];
            const NrPower *p = &nr_power[radio];
            if (!c->grants && !c->sent && !p->cc_count[k][0] && !p->cc_count[k][1] && !p->cc_count[k][2]) continue;
            uint8_t *at = ul + 8 + 4 * CC_UP * listed++;
            uint32_t v[21] = {(uint32_t)k, c->grants, c->sent, c->sent_new, c->rbs, (uint32_t)(c->bits / 1000), (uint32_t)(c->bits_new / 1000),
                              c->powers, (uint32_t)c->power, c->layers, c->mods[0], c->mods[1], c->mods[2], c->mods[3], c->mods[4],
                              p->cc_count[k][0], (uint32_t)p->cc_sum[k][0], p->cc_count[k][1], (uint32_t)p->cc_sum[k][1],
                              p->cc_count[k][2], (uint32_t)p->cc_sum[k][2]};
            for (int i = 0; i < 21; i++) wr32(at + 4 * i, v[i]);
            for (int i = 0; i < 32; i++) { at[84 + 2 * i] = c->mcs[i] & 0xff; at[85 + 2 * i] = c->mcs[i] >> 8; }
            wr32(at + 148, (uint32_t)(c->bits / 8));
            wr32(at + 152, (uint32_t)(c->bits_new / 8));
        }
        wr32(ul, span);
        wr32(ul + 4, (uint32_t)listed);
        keep_item((radio << 16) | (0x83 << 8) | 13, ul, 8 + 4 * CC_UP * listed);
        memset(s->cc_ul, 0, sizeof s->cc_ul);
        memset(nr_power[radio].cc_count, 0, sizeof nr_power[radio].cc_count);
        memset(nr_power[radio].cc_sum, 0, sizeof nr_power[radio].cc_sum);
        memset(s->cc_dl, 0, sizeof s->cc_dl);
        memset(s->cc_bwp, 0, sizeof s->cc_bwp);
        memset(nr_power[radio].cc_rank, 0, sizeof nr_power[radio].cc_rank);
        memset(nr_power[radio].cc_cqi, 0, sizeof nr_power[radio].cc_cqi);
        memset(s->dl, 0, sizeof s->dl);
        memset(s->ul, 0, sizeof s->ul);
        memset(s->ul_mcs, 0, sizeof s->ul_mcs);
        s->ul_power = 0;
        s->ul_bits = 0;
        s->ul_layers = 0;
    }
    /* v27: CSI-RS SINR by measuring chain count (0xF1 10): the span, then for 1…4 chains a count and a sum (dB), a word
     * of 1 (v44), and from v52 per-antenna count and sum (dB) for RX 0…3. */
    for (int radio = 0; radio <= 2; radio++) {
        CsiSinr *c = &csi_sinr[radio];
        if (!c->seen) continue;
        uint8_t out[4 + 4 * 8 + 4 + 4 * 8];
        wr32(out, span);
        for (int i = 0; i < 4; i++) { wr32(out + 4 + 8 * i, c->count[i]); wr32(out + 8 + 8 * i, (uint32_t)c->sum[i]); }
        wr32(out + 36, 1);
        for (int i = 0; i < 4; i++) { wr32(out + 40 + 8 * i, c->rx_count[i]); wr32(out + 44 + 8 * i, (uint32_t)c->rx_sum[i]); }
        keep_item((radio << 16) | (0x83 << 8) | 9, out, sizeof out);
        memset(c->count, 0, sizeof c->count);
        memset(c->sum, 0, sizeof c->sum);
        memset(c->rx_count, 0, sizeof c->rx_count);
        memset(c->rx_sum, 0, sizeof c->rx_sum);
    }
    /* v55: NR PHY SSB SINR (0xF1 8), best + per-antenna sums over the second (item 14). */
    for (int radio = 0; radio <= 2; radio++) {
        NrPhySinr *p = &nr_phy_sinr[radio];
        if (!p->seen) continue;
        uint8_t out[4 + 40];
        wr32(out, span);
        wr32(out + 4, p->ssb_cnt);
        wr32(out + 8, (uint32_t)p->ssb_sum);
        for (int i = 0; i < 4; i++) { wr32(out + 12 + 8 * i, p->ssb_rx_cnt[i]); wr32(out + 16 + 8 * i, (uint32_t)p->ssb_rx_sum[i]); }
        keep_item((radio << 16) | (0x83 << 8) | 14, out, sizeof out);
        p->ssb_cnt = 0; p->ssb_sum = 0;
        memset(p->ssb_rx_cnt, 0, sizeof p->ssb_rx_cnt);
        memset(p->ssb_rx_sum, 0, sizeof p->ssb_rx_sum);
    }
    /* RTP, each way: the span, packets, payload bytes, packets lost (sequence gaps), the SSRC, the last payload's size
     * and type, the jitter (µs), the clock (Hz), packets and losses since the stream began, (v40) the last speech
     * packet's size and (v41) the voice bearer's last counted window: PDUs, PDCP bytes, the RTP packets' bytes (kept
     * through silence). Sizes and bytes are whole RTP packets. Reported while packets arrive and for three seconds
     * after, so the app sees the call end. */
    for (int sent = 0; sent < 2; sent++) {
        Rtp *r = &rtp[sent];
        if (!r->seen || r->quiet > 3) continue;
        /* The call left LTE. */
        if (r->voice_pdus && mono_ms() - r->voice_at > VOICE_GONE_MS) r->voice_pdus = r->voice_bytes = r->voice_rtp = 0;
        uint8_t out[4 * 15];
        uint32_t v[15] = {span, r->packets, r->bytes, r->lost, r->ssrc, r->size, r->pt, (uint32_t)r->jitter_us, r->clock, r->total, r->total_lost, r->speech,
                          r->voice_pdus, r->voice_bytes, r->voice_rtp};
        for (int i = 0; i < 15; i++) wr32(out + 4 * i, v[i]);
        keep_item((0 << 16) | (0x83 << 8) | (sent ? 4 : 3), out, sizeof out);
        if (r->packets == 0) r->quiet++;
        r->packets = 0; r->bytes = 0; r->lost = 0;
    }
    /* NR uplink power per channel (PUSCH, PUCCH, SRS): the span, then for each the record count, their sum and the
     * last (dBm); then the primary cell's last rank (0: none this time), the record's layout and (v43) the primary
     * cell's last CQI. Without a SIM (radio 0), like the scheduler sums. */
    for (int radio = 0; radio <= 2; radio++) {
        NrPower *s = &nr_power[radio];
        if (!s->seen) continue;
        uint8_t out[4 + 4 * 9 + 4 + 4 + 4];
        wr32(out, span);
        for (int i = 0; i < 3; i++) {
            wr32(out + 4 + 12 * i, s->count[i]);
            wr32(out + 8 + 12 * i, (uint32_t)s->sum[i]);
            wr32(out + 12 + 12 * i, (uint32_t)s->last[i]);
        }
        wr32(out + 40, s->rank ? s->rank : s->csi_rank);   /* stored without trailing zeros like every item: missing bytes read as 0 */
        /* v33: 1 when the records come from an older interface; helpers before v33 read its slot records and power as
         * the newer interface's, so the app ignores their sums. v43: 2 for interface 7.03's, whose third receiver's
         * SINR
         * helpers before v43 took for the rank (the app ignores it). */
        wr32(out + 44, (uint32_t)s->older);
        wr32(out + 48, s->cqi ? s->cqi : s->csi_cqi);
        keep_item((radio << 16) | (0x83 << 8) | 6, out, sizeof out);
        memset(s->count, 0, sizeof s->count);
        memset(s->sum, 0, sizeof s->sum);
        s->rank = 0;
        s->cqi = 0;
        s->csi_rank = 0;
        s->csi_cqi = 0;
    }
    for (int radio = 1; radio <= 2; radio++) {
        LteMods *m = &lte_mods[radio];
        if (!m->seen) continue;
        uint8_t out[4 + 4 * 40];
        wr32(out, span);
        for (int c = 0; c < 8; c++) for (int k = 0; k < 5; k++) wr32(out + 4 + 4 * (c * 5 + k), m->mods[c][k]);
        keep_item((radio << 16) | (0x83 << 8) | 5, out, sizeof out);
        memset(m->mods, 0, sizeof m->mods);
        uint8_t down[4 + 4 * 8 * LTE_DOWN_WORDS + 4 * 8 + 4];
        wr32(down, span);
        for (int c = 0; c < 8; c++) for (int k = 0; k < LTE_DOWN_WORDS; k++) wr32(down + 4 + 4 * (c * LTE_DOWN_WORDS + k), m->down[c][k]);
        for (int c = 0; c < 8; c++) wr32(down + 4 + 4 * (8 * LTE_DOWN_WORDS + c), m->unknown[c] ? 0 : m->covered[c]);
        wr32(down + 4 + 4 * (8 * LTE_DOWN_WORDS + 8), 1u | (m->records << 1));
        keep_item((radio << 16) | (0x83 << 8) | 7, down, sizeof down);
        memset(m->down, 0, sizeof m->down);
        memset(m->covered, 0, sizeof m->covered);
        memset(m->unknown, 0, sizeof m->unknown);
        m->records = 0;
    }
    for (int radio = 1; radio <= 2; radio++) {
        LteUp *u = &lte_up[radio];
        if (!u->seen) continue;
        uint8_t up[4 + 4 * 8 * LTE_UP_WORDS];
        wr32(up, span);
        for (int c = 0; c < 8; c++) for (int k = 0; k < LTE_UP_WORDS; k++) wr32(up + 4 + 4 * (c * LTE_UP_WORDS + k), u->up[c][k]);
        keep_item((radio << 16) | (0x83 << 8) | 11, up, sizeof up);
        memset(u->up, 0, sizeof u->up);
    }
    for (int radio = 1; radio <= 2; radio++) {
        WcdmaTpc *t = &wcdma_tpc[radio];
        if (!t->seen || t->quiet > 3) continue;
        uint8_t out[16];
        wr32(out, span);
        wr32(out + 4, t->records);
        wr32(out + 8, t->ul_bits);
        wr32(out + 12, t->dl_cmds);
        keep_item((radio << 16) | (0x83 << 8) | 15, out, sizeof out);
        if (t->records == 0) t->quiet++;
        t->records = 0;
        t->ul_bits = 0;
        t->dl_cmds = 0;
    }
}

/* ── The modem's service menu: its screens ────────────────────────────── */

/*
 * The modem draws its service menu over the DM port once it is opened: control 0x9A with 01 01 <part> 10 (part 0x16
 * "Network Setting", 0x23 the main menu; 00 00 00 10 closes it). A key goes as group 0x08, command 0x09, one byte:
 * the character a line shows in brackets ("[A]LTE Cell Forbid"), '\\' back. The modem echoes each key (command 0x0A)
 * and draws the screen that follows as command 0x08: a line count, then per line its number (u16) and 32 characters,
 * NUL-padded. A line without a key ("LTE 20 [ ]" in a lock form's band list) cannot be chosen this way, and typed
 * digits change no field (Exynos 5400): numbers are entered only through the vendor's engineering interface.
 */

/* The last screen the modem drew, as it came; counted and timed for the waits below. */
static uint8_t *menu_page;
static int menu_page_len;
static uint64_t menu_pages;
static int64_t menu_page_at;

static void menu_drawn(const uint8_t *body, int len) {
    uint8_t *copy = malloc(len > 0 ? len : 1);
    if (!copy) return;
    if (len > 0) memcpy(copy, body, len);
    free(menu_page);
    menu_page = copy;
    menu_page_len = len;
    menu_pages++;
    menu_page_at = mono_ms();
}

static void packet(const uint8_t *p, int n) {
    /* p: from 0x7F to 0x7E. Header: 0x7F, len1 (2), 0, len2 (2), stamp (2), direction, group, command, time (4). */
    if (n < 16 || p[8] != 0xa1) return;
    packet_tick = p[11] | (p[12] << 8) | (p[13] << 16) | ((uint32_t)p[14] << 24);
    int radio = p[9] >> 5, group = p[9] & 0x1f, command = p[10];
    const uint8_t *body = p + 15;
    int len = n - 16;
    /* An LTE RRC packet whose stated length is not its size holds bytes of something else, and a time as wrong. */
    int torn = group == 0x02 && command == 0x52 && (len < 4 || 4 + (body[2] | (body[3] << 8)) != len);
    if (!torn) clock_seen(packet_tick);
    if (group == 0x08 && command == 0x08) { menu_drawn(body, len); return; }
    if (group == 0) {
        if (command == 0x01 && len > 57 && icd_major == 0) {
            /* The start answer: the firmware's name is the first field of its extra string (the rest names the IMEIs). */
            int extra = body[54];
            icd_minor = (body[55] & 0x0f) + ((body[55] >> 4) * 10);
            icd_major = body[56];
            int k = 0;
            for (int i = 57; i < len && i < 57 + extra && k < (int)sizeof firmware - 1; i++) {
                char c = (char)body[i];
                if (c == ';' || c == 0) break;
                if (c >= 0x20 && c < 0x7f && c != '"' && c != '\\') firmware[k++] = c;
            }
            firmware[k] = 0;
        }
        return;
    }
    if (group == 0x01 && (command == 0xf1 || command == 0xf2)) {
        /* The "metrics" (selected with 0xA0) arrive here, numbered by their first word. Dozens of them, some
         * thousands a second: only those the app reads are kept, under group 0x81 (0xF1) / 0x82 (0xF2) and the
         * metric's number. */
        if (len < 4) return;
        uint32_t id = body[0] | (body[1] << 8) | (body[2] << 16) | ((uint32_t)body[3] << 24);
        /* 0xF1: 13, 14, 15 NR MAC, RLC, PDCP throughput (once a second), 20 an NR random access (its RAR's timing
         * advance), 31 the best NR cell, 32 NR neighbours on the serving frequency, 33 on others, 35 the secondary
         * carriers (the SCG's beside LTE, the SCells in SA), 43 the NR serving cells' RRC, 44 the NR primary cell's
         * configuration (the MCG's), 55 the PSCell's (beside LTE and in NR-DC); 0xF2: 28 NR downlink statistics (several
         * times a second), 40 and 42 the SCells' configurations (MCG's, SCG's), 52 the NR RRC state (on change). */
        /* v47: in NR-DC 31…35 and 43 are the master group's, and the secondary group has records of its own, ten a
         * second while it is up: 49 its PSCell, 50 and 51 the neighbours measured with it, 53 its SCells, laid out (and as
         * long) as 31, 32, 33 and 35. */
        /* v33: an older interface (ICD 7.00, Exynos 2200) numbers some differently: the serving cells' RRC is 0xF1
         * 42 there (43 the primary cell's configuration), the NR RRC state 0xF2 47, an SCell's configuration 0xF2
         * 173. Kept under their own numbers; the app knows which interface it reads. v44: 0xF2's numbers differ on
         * 7.03 (Exynos 5300) too, where the RRC state is 66 and 28, 42, 52 and 62 are other records (42 comes more than
         * a thousand times a second); the length tells them apart. v45: 183 there is the SCells' configurations, laid
         * out as 7.00's 173 (588 bytes, up to 16 cells). */
        /* v48: some 9.00 firmware has no downlink statistics: 28 is another record, 584
         * bytes against 37, and the numbers after it are two lower, the RRC state 50 and the C-RNTI 60. Later ones
         * have a seven-byte record of a band under 60. */
        static int numbers_two_lower;
        if (command == 0xf2 && id == 28) numbers_two_lower = len > 64;
        /* v50: interface 6.22 (Exynos 5123) puts the NR serving cell list under 0xF2 126 (872 B, layout of
         * 9.00's 0xF1 43), the primary cell configuration under 0xF2 141 (44 B, layout of 0xF1 44 / 55), and the NR
         * RRC state under 0xF2 123 (5 B, no SIM byte). v52: interface 7.02 puts the
         * SCells' configurations under 0xF2 176 (588 B, low-byte PCIs like 173) and RRC state under 47 (5 B, guarded
         * by length against 9.00's 8-byte record); later 7.03 firmware puts SCell configurations under 0xF2 56 (588 B). */
        int wanted = command == 0xf1
            ? (id == 13 || id == 14 || id == 15 || id == 20 || id == 31 || id == 32 || id == 33 || id == 35 || id == 42 || id == 43 || id == 44 || id == 55 ||
               id == 49 || id == 50 || id == 51 || id == 53)
            : ((id == 28 && len >= 37 && len <= 64) || (id == 50 && len == 6 && numbers_two_lower) || ((id == 40 || id == 42) && len > 100) ||
               (id == 47 && (len == 5 || len == 6)) || ((id == 52 || id == 66) && len == 6) ||
               (id == 123 && len == 5) || (id == 126 && len == 872) || (id == 141 && len == 44) ||
               id == 173 || ((id == 56 || id == 176 || id == 183) && len == 588));
        /* The C-RNTI assigned: 0xF2 62 on 9.00, 55 on 7.00, 75 on 7.03, seven bytes on each: whether there is one, the
         * C-RNTI. */
        int rnti = command == 0xf2 && len == 7 && (id == 62 || id == 55 || id == 75 || (id == 60 && numbers_two_lower));
        /* Physical-layer records (0xF2 28, the slot records) come without a SIM (radio 0) and are kept so; the app
         * assigns them to their SIM, which 28 names in byte 6 (the slot, from 0). 28 comes per cell, byte 7 the
         * serving cell index (0 the primary cell): an SCell's is kept under 0x84 and its index, or the cells would
         * take turns under one key. NR-DC's PSCell has index 0 too, but not carrier 0 (byte 4): under 0x84 and 0 (v47). */
        /* NR random access step by step (0xF1 20 an attempt's steps, 12 the PRACH as sent, without a SIM; the C-RNTI
         * assigned): each record also goes to the ring, and the app reassembles the access. */
        if ((command == 0xf1 && (id == 20 || id == 12)) || rnti) keep_msg((radio << 16) | (0x01 << 8) | command, body, len);
        if (wanted && command == 0xf2 && id == 28 && len > 7 && (body[7] != 0 || nr_cc(body) != 0)) keep_item((radio << 16) | (0x84 << 8) | body[7], body, len);
        else if (wanted) keep_item((radio << 16) | ((0x80 | (command & 0x0f)) << 8) | (int)id, body, len);
        else if (command == 0xf1 && (id == 3 || id == 5 || id == 6 || id == 11)) sched_record(radio, id, body, len);
        else if (command == 0xf1 && id == 1) nr_power_record(radio, body, len);
        else if (command == 0xf1 && id == 8) nr_phy_sinr_record(radio, body, len);   /* v55 */
        else if (command == 0xf1 && id == 10) csi_sinr_record(radio, body, len);   /* v27 */
        else if (command == 0xf1 && id == 29) nr_csi_report_record(radio, body, len);   /* v55 */
        return;
    }
    if (group == 0x02 && (command == 0x70 || command == 0x71)) { rtp_record(command == 0x70, p, body, len); return; }
    /* The modem's RTP receive statistics (LTE 0x75) may come without a SIM, like the RTP packets: kept so, and the
     * app gives radio 0's items to each SIM. */
    if (group == 0x02 && command == 0x75) { keep_item((radio << 16) | (group << 8) | command, body, len); return; }
    /* 3G's physical layer may come without a SIM, like NR's: kept so (v29); the app gives radio 0's items to each SIM
     * and uses them where their carrier is the SIM's. */
    if (group == 0x04 && radio == 0) { keep_item((radio << 16) | (group << 8) | command, body, len); return; }
    if (radio == 0) return;                  /* the modem's own housekeeping, no SIM */
    if (group == 0x01 && command >= 0xf0) return;
    int key = (radio << 16) | (group << 8) | command;
    if (group == 0x01 && command == 0x08) { rrc_fragment(&nr_frag, key, radio, body, len); return; }
    if (group == 0x02 && command == 0x54) { rrc_fragment(&lte_frag, key, radio, body, len); return; }
    if (group == 0x01 && command == 0x06) { common_parts(&sip_frag, radio, body, len); return; }
    if (group == 0x02 && command == 0x12) lte_dl_record(radio, body, len);
    if (group == 0x02 && command == 0x13) lte_ul_record(radio, body, len);
    if (group == 0x02 && command == 0x4c) voice_record(body, len);
    if (group == 0x04 && command == 0x13) wcdma_tpc_record(radio, body, len);
    /* SIP (common 0x03): IMS messages as text, sent and received. */
    if (group == 0x01 && command == 0x03 && len >= 1 && (body[0] == 0x40 || body[0] == 0x41)) sdm_sip_seen = 1;
    int signalling =
        (group == 0x01 && (command == 0x03 || command == 0x09)) || (group == 0x0b && (command == 0x30 || command == 0x31)) ||
        (group == 0x02 && (command == 0x15 || command == 0x17 || command == 0x52 || command == 0x55 || command == 0x57 || command == 0x5a || command == 0x5f));
    if (signalling) keep_msg(key, body, len);
    else keep_item(key, body, len);
}

static uint8_t inbuf[1 << 17];
static int inlen = 0;

/*
 * One read per turn, parsed at once. In a connection the modem sends thousands of small packets a second without a
 * pause: reading "until there is no more" would never end, and the app's requests would wait seconds behind it.
 * poll() returns at once while more is waiting.
 */
static void read_dm(void) {
    if (inlen == (int)sizeof inbuf) inlen = 0;          /* garbage filled it: start over */
    int got = read(dm, inbuf + inlen, sizeof inbuf - inlen);
    if (got <= 0) return;
    inlen += got;
    int pos = 0;
    while (pos < inlen) {
        if (inbuf[pos] != 0x7f) { pos++; continue; }
        if (inlen - pos < 15) break;
        int len1 = inbuf[pos + 1] | (inbuf[pos + 2] << 8);
        int len2 = inbuf[pos + 4] | (inbuf[pos + 5] << 8);
        if (len1 < 13 || len2 + 3 != len1) { pos++; continue; }
        if (inlen - pos < len1 + 2) break;
        if (inbuf[pos + 1 + len1] != 0x7e) { pos++; continue; }
        stream_keep(0x7f, inbuf[pos + 8] == 0xa1 ? inbuf[pos + 9] >> 5 : 0, inbuf + pos, len1 + 2);   /* while it is on */
        packet(inbuf + pos, len1 + 2);
        pos += len1 + 2;
    }
    if (pos > 0) { memmove(inbuf, inbuf + pos, inlen - pos); inlen -= pos; }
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

static void out_hex(Out *o, const uint8_t *p, int n) {
    static const char digits[] = "0123456789abcdef";
    char chunk[512];
    int k = 0;
    for (int i = 0; i < n; i++) {
        chunk[k++] = digits[p[i] >> 4];
        chunk[k++] = digits[p[i] & 15];
        if (k == (int)sizeof chunk) { out_add(o, chunk, k); k = 0; }
    }
    out_add(o, chunk, k);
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

/* Turns the raw stream on or off: its ring and the modem's selection. */
static void stream_set(int level) {
    if (level == stream_level) return;
    if (!ring_on(level > 0)) level = 0;
    stream_level = level;
    select_groups();
}

/* {"cmd":"diag","since":N} and {"cmd":"diag","on":false}: see the top. */
static int write_stream(int fd, const char *line) {
    stream_asked = mono_ms();
    if (strstr(line, "\"on\":false")) {
        stream_set(0);
        return write_all(fd, "{\"ok\":true,\"level\":0}\n", 23);
    }
    stream_set(1);
    const char *number = strstr(line, "\"since\":");
    uint32_t since = number ? (uint32_t)strtoul(number + 8, NULL, 10) : 0;
    char head[256];
    int hn = 0;
    uint8_t *out = NULL;
    size_t bytes = 0;
    if (stream_answer(since, stream_level, -1, head, sizeof head, &hn, &out, &bytes) < 0) {
        const char *no = "{\"ok\":false,\"error\":\"no memory for the stream\"}\n";
        return write_all(fd, no, strlen(no));
    }
    int r = write_all(fd, head, (size_t)hn);
    if (r == 0 && bytes) r = write_all(fd, (const char *)out, bytes);
    free(out);
    return r;
}

/* ── The modem's service menu: the app's requests ─────────────────────── */

/* A string field of a request line ("name":"value", no escapes); 0 if absent. */
static int json_text(const char *line, const char *name, char *out, int n) {
    char key[40];
    snprintf(key, sizeof key, "\"%s\"", name);
    const char *at = strstr(line, key);
    if (!at) return 0;
    at += strlen(key);
    while (*at == ' ' || *at == ':') at++;
    if (*at != '"') return 0;
    at++;
    int k = 0;
    while (*at && *at != '"' && k < n - 1) out[k++] = *at++;
    out[k] = 0;
    return 1;
}

static long json_number(const char *line, const char *name, long otherwise) {
    char key[40];
    snprintf(key, sizeof key, "\"%s\"", name);
    const char *at = strstr(line, key);
    if (!at) return otherwise;
    at += strlen(key);
    while (*at == ' ' || *at == ':') at++;
    if (*at != '-' && (*at < '0' || *at > '9')) return otherwise;
    return strtol(at, NULL, 10);
}

static int menu_is_open = 0;

/* One request waiting for the modem's next screen; its client gets the answer when it comes (or the wait ends). */
typedef struct {
    int fd;                      /* -1: none */
    uint64_t before;             /* screens counted when the request went out */
    int64_t deadline;            /* no screen by then: the last one, marked stale */
    int64_t until_ms;            /* how long after the first screen to wait for one containing `until` */
    int64_t quiet;               /* a burst of screens ends after this long without one */
    char until[64];
} MenuWait;
static MenuWait menu_wait = {.fd = -1};

/* Line `index` (from 0) of the last screen: its number, and its text up to 32 characters; 0 if there is none. */
static int menu_line(int index, int *number, char text[33]) {
    const uint8_t *b = menu_page;
    int at = 1 + 34 * index;
    if (!b || menu_page_len < 1 || index < 0 || index >= b[0] || at + 34 > menu_page_len) return 0;
    *number = b[at] | (b[at + 1] << 8);
    memcpy(text, b + at + 2, 32);
    text[32] = 0;
    return 1;
}

static void out_json_text(Out *o, const char *p) {
    char c[8];
    for (; *p; p++) {
        unsigned char u = (unsigned char)*p;
        if (u == '"' || u == '\\') { c[0] = '\\'; c[1] = (char)u; out_add(o, c, 2); }
        else if (u >= 0x20 && u < 0x7f) out_add(o, p, 1);
        else { snprintf(c, sizeof c, "\\u%04x", u); out_str(o, c); }
    }
}

/* The last screen: {"ok":true,"n":<screens so far>,"lines":[[number,"text"],…]}, as efira-engd answers. */
static void menu_render(Out *o, int stale) {
    char tmp[96], text[33];
    snprintf(tmp, sizeof tmp, "{\"ok\":true,\"n\":%llu", (unsigned long long)menu_pages);
    out_str(o, tmp);
    if (stale) out_str(o, ",\"stale\":true");
    if (menu_pages == 0) out_str(o, ",\"why\":\"the modem drew no menu on its diagnostic port\"");
    out_str(o, ",\"lines\":[");
    int number;
    for (int i = 0; menu_line(i, &number, text); i++) {
        snprintf(tmp, sizeof tmp, "%s[%d,\"", i ? "," : "", number);
        out_str(o, tmp);
        out_json_text(o, text);
        out_str(o, "\"]");
    }
    out_str(o, "]}\n");
}

/* Whether a line of the last screen contains `text`, case ignored. */
static int menu_showing(const char *text) {
    char line[33];
    int number;
    for (int i = 0; menu_line(i, &number, line); i++) {
        for (int k = 0; line[k]; k++) {
            int m = 0;
            while (text[m] && line[k + m] && (line[k + m] | 0x20) == (text[m] | 0x20)) m++;
            if (!text[m]) return 1;
        }
    }
    return 0;
}

/*
 * Answers the waiting request once its screen is complete: the first screen, the one containing `until` if asked (at
 * most until_ms after the first), and the rest of the burst (quiet ms without a new one). Returns the ms until it is
 * to be looked at again.
 */
static int menu_poll(int64_t mono) {
    MenuWait *w = &menu_wait;
    if (w->fd < 0) return 500;
    int ready = 0, stale = 0;
    int64_t next = w->deadline;
    if (menu_pages == w->before) {
        if (mono >= w->deadline) ready = stale = 1;
    } else if (w->until[0] && !menu_showing(w->until) && mono < w->deadline && mono < menu_page_at + w->until_ms) {
        next = menu_page_at + w->until_ms < w->deadline ? menu_page_at + w->until_ms : w->deadline;
    } else if (mono < menu_page_at + w->quiet && mono < w->deadline + w->quiet) {
        next = menu_page_at + w->quiet;
    } else {
        ready = 1;
    }
    if (!ready) return next > mono ? (int)(next - mono) : 1;
    Out o = {0};
    menu_render(&o, stale);
    if (o.p) write_all(w->fd, o.p, o.len);
    free(o.p);
    w->fd = -1;
    return 500;
}

static void menu_key(uint8_t key) { send_frame(0x08, 0x09, &key, 1); }

static int menu_refuse(int fd, const char *why) {
    char tmp[200];
    snprintf(tmp, sizeof tmp, "{\"ok\":false,\"error\":\"%s\"}\n", why);
    return write_all(fd, tmp, strlen(tmp));
}

/*
 * The menu's requests (see the top). Each but menu_screen and menu_close sends its frames and parks the client until
 * the modem's screen (menu_poll). Returns 1 when the answer comes later.
 */
static int menu_request(int fd, const char *cmd, const char *line) {
    if (!strcmp(cmd, "menu_screen") || !strcmp(cmd, "menu_close")) {
        Out o = {0};
        if (!strcmp(cmd, "menu_close")) {
            static const uint8_t close_menu[4] = {0x00, 0x00, 0x00, 0x10};
            if (menu_is_open) send_control(0x9a, close_menu, 4);
            menu_is_open = 0;
            out_str(&o, "{\"ok\":true}\n");
        } else {
            menu_render(&o, 0);
        }
        int r = o.p ? write_all(fd, o.p, o.len) : -1;
        free(o.p);
        return r;
    }
    if (menu_wait.fd >= 0) return menu_refuse(fd, "the menu is busy with another request");
    if (!strcmp(cmd, "menu_open")) {
        /* The app's parts: 0 the main menu, 1 "Network Setting". */
        long part = json_number(line, "part", 1);
        if (part != 0 && part != 1) return menu_refuse(fd, "no such part of the menu on the diagnostic port");
        uint8_t open_menu[4] = {0x01, 0x01, part == 0 ? 0x23 : 0x16, 0x10};
        send_control(0x9a, open_menu, 4);
        menu_is_open = 1;
    } else if (!strcmp(cmd, "menu_select")) {
        /* A line is chosen by the key it shows ("[A]LTE Cell Forbid": A); "[=" goes back. */
        long wanted = json_number(line, "line", -1);
        char text[33];
        int number, found = 0;
        for (int i = 0; menu_line(i, &number, text); i++) if (number == wanted) { found = 1; break; }
        if (!found) return menu_refuse(fd, "the screen has no such line");
        const char *t = text;
        while (*t == ' ') t++;
        if (t[0] == '[' && t[1] == '=') menu_key('\\');
        else if (t[0] == '[' && t[1] && t[2] == ']') menu_key((uint8_t)t[1]);
        else return menu_refuse(fd, "a line without a key cannot be picked over the diagnostic port");
    } else if (!strcmp(cmd, "menu_back")) {
        menu_key('\\');
    } else if (!strcmp(cmd, "menu_text")) {
        /* Typed characters as keys, then S to enter them. */
        char text[64];
        if (!json_text(line, "text", text, sizeof text)) text[0] = 0;
        for (int i = 0; text[i]; i++) menu_key((uint8_t)text[i]);
        menu_key('S');
    } else {
        return menu_refuse(fd, "unknown command");
    }
    MenuWait *w = &menu_wait;
    int64_t mono = mono_ms();
    w->before = menu_pages;
    w->deadline = mono + json_number(line, "wait", MENU_WAIT_MS);
    w->quiet = json_number(line, "quiet", MENU_QUIET_MS);
    w->until_ms = json_number(line, "until_ms", MENU_WAIT_MS);
    if (!json_text(line, "until", w->until, sizeof w->until)) w->until[0] = 0;
    w->fd = fd;
    return 1;
}

static int answer(int fd, const char *line) {
    Out o = {0};
    char tmp[160];
    char cmd[32];
    if (json_text(line, "cmd", cmd, sizeof cmd) && !strncmp(cmd, "menu_", 5)) return menu_request(fd, cmd, line);
    if (strstr(line, "\"diag\"")) return write_stream(fd, line);
    if (strstr(line, "\"version\"")) {
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"version\":\"%s\",\"fw\":\"%s\",\"icd\":\"%d.%d\"}\n", VERSION, firmware, icd_major, icd_minor);
        out_str(&o, tmp);
    } else if (strstr(line, "\"state\"")) {
        int64_t mono = mono_ms();
        out_str(&o, "{\"ok\":true,\"items\":[");
        for (int i = 0; i < item_count; i++) {
            Item *it = &items[i];
            snprintf(tmp, sizeof tmp, "%s{\"r\":%d,\"g\":%d,\"c\":%d,\"age\":%lld,\"hex\":\"", i ? "," : "",
                     it->key >> 16, (it->key >> 8) & 0xff, it->key & 0xff, (long long)(mono - it->at));
            out_str(&o, tmp);
            out_hex(&o, it->data, it->len);
            out_str(&o, "\"}");
        }
        out_str(&o, "]}\n");
    } else if (strstr(line, "\"l3\"")) {
        int64_t since = 0;
        const char *s = strstr(line, "\"since\"");
        if (s) { s = strchr(s, ':'); if (s) since = strtoll(s + 1, NULL, 10); }
        int64_t first = next_number - RING;
        if (since + 1 > first) first = since + 1;
        if (first < 1) first = 1;
        out_str(&o, "{\"ok\":true,\"msgs\":[");
        int any = 0;
        for (int64_t n = first; n < next_number; n++) {
            Msg *m = &ring[n % RING];
            if (m->n != n) continue;
            snprintf(tmp, sizeof tmp, "%s{\"n\":%lld,\"t\":%lld,\"k\":%u,\"r\":%d,\"g\":%d,\"c\":%d,\"hex\":\"", any ? "," : "",
                     (long long)m->n, (long long)m->at, (unsigned)m->tick, m->key >> 16, (m->key >> 8) & 0xff, m->key & 0xff);
            out_str(&o, tmp);
            out_hex(&o, m->data, m->len);
            out_str(&o, "\"}");
            any = 1;
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld", (long long)(next_number - 1));
        out_str(&o, tmp);
        if (clock_set) {
            snprintf(tmp, sizeof tmp, ",\"clock\":{\"t\":%lld,\"k\":%u}", (long long)clock_at, (unsigned)clock_tick);
            out_str(&o, tmp);
        }
        out_str(&o, "}\n");
    } else {
        out_str(&o, "{\"ok\":false,\"error\":\"unknown command\"}\n");
    }
    int r = o.p ? write_all(fd, o.p, o.len) : -1;
    free(o.p);
    return r;
}

static void sdm_on_sip(int uplink, const uint8_t *msg, int len) {
    if (sdm_sip_seen) return;
    uint8_t pkt[MAX_MSG];
    int kept = len > MAX_MSG - 7 ? MAX_MSG - 7 : len;
    pkt[0] = 0x40;
    pkt[1] = (uint8_t)(kept >= 4 && memcmp(msg, "SIP/", 4) == 0 ? 0x41 : 0x40);
    pkt[2] = (uint8_t)(uplink ? 1 : 2);
    pkt[3] = (uint8_t)(kept & 0xff);
    pkt[4] = (uint8_t)((kept >> 8) & 0xff);
    pkt[5] = 0;
    pkt[6] = 0;
    memcpy(pkt + 7, msg, (size_t)kept);
    keep_msg((1 << 16) | (0x01 << 8) | 0x03, pkt, 7 + kept);
}

static void on_signal(int sig) { (void)sig; quit = 1; }

int main(int argc, char **argv) {
    long app_uid = -1;
    const char *name = "efira_sdm";
    sip_cap_init(&sip_cap, sdm_on_sip);
    for (int i = 1; i + 1 < argc; i++) {
        if (!strcmp(argv[i], "-uid")) app_uid = strtol(argv[i + 1], NULL, 10);
        else if (!strcmp(argv[i], "-name")) name = argv[i + 1];
    }
    if (app_uid < 0) { fprintf(stderr, "usage: %s -uid <app uid> [-name <socket>]\n", argv[0]); return 2; }
    dm_port = first_port(DM_PORTS, DM_PORTS_N);
    if (!dm_port) { fprintf(stderr, "no Shannon DM port (%s, %s)\n", DM_PORTS[0], DM_PORTS[1]); return 3; }

    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t name_len = strlen(name);
    if (name_len > sizeof a.sun_path - 2) name_len = sizeof a.sun_path - 2;
    memcpy(a.sun_path + 1, name, name_len);
    if (bind(server, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len)) < 0 || listen(server, 4) < 0) {
        fprintf(stderr, "socket %s: %s\n", name, strerror(errno));
        return 4;
    }

    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, on_signal);
    signal(SIGPIPE, SIG_IGN);

    dmd_stop();
    for (int i = 0; i < 60 && port_held(); i++) usleep(50000);
    dm = open(dm_port, O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (dm < 0) {
        fprintf(stderr, "open %s: %s\n", dm_port, strerror(errno));
        dmd_restore();
        return 5;
    }
    start_session();
    if (sip_cap_wanted()) sip_cap_open(&sip_cap, sdm_on_sip);

    int clients[MAX_CLIENTS];
    char lines[MAX_CLIENTS][1024];
    int line_len[MAX_CLIENTS];
    for (int i = 0; i < MAX_CLIENTS; i++) clients[i] = -1;
    int64_t last_request = mono_ms();
    int64_t last_data = mono_ms();
    int64_t started = mono_ms();
    int refreshed = 0;
    int restarted = 0;

    while (!quit) {
        struct pollfd pf[4 + MAX_CLIENTS];
        int np = 0, pkt_i = -1, xfrm_i = -1;
        pf[np++] = (struct pollfd){dm, POLLIN, 0};
        pf[np++] = (struct pollfd){server, POLLIN, 0};
        if (sip_cap.pkt_fd >= 0) { pkt_i = np; pf[np++] = (struct pollfd){sip_cap.pkt_fd, POLLIN, 0}; }
        if (sip_cap.xfrm_fd >= 0) { xfrm_i = np; pf[np++] = (struct pollfd){sip_cap.xfrm_fd, POLLIN, 0}; }
        int clients_from = np;
        for (int i = 0; i < MAX_CLIENTS; i++) if (clients[i] >= 0) pf[np++] = (struct pollfd){clients[i], POLLIN, 0};
        int ready = poll(pf, np, menu_poll(mono_ms()));
        int64_t mono = mono_ms();
        if (mono - last_request > IDLE_MS) break;
        /* Refresh again once the modem has applied the selection: the first refresh can come before that. */
        if (!refreshed && mono - started > 1500) {
            /* No answer to the start yet (something else read it): starting the session again makes it answer. */
            if (icd_major == 0) start_session(); else refresh();
            refreshed = 1;
        }
        if (ready < 0) { if (errno == EINTR) continue; break; }
        if (pf[0].revents & POLLIN) { read_dm(); last_data = mono; restarted = 0; }
        /* A port in error (the modem restarts) has nothing to read and ends every poll() at once. */
        else if (pf[0].revents) usleep(DM_ERROR_MS * 1000);
        sip_cap_ready(&sip_cap, pkt_i >= 0 ? pf[pkt_i].revents : 0, xfrm_i >= 0 ? pf[xfrm_i].revents : 0);
        menu_poll(mono_ms());
        sched_turn(mono);
        if (stream_level && mono - stream_asked > STREAM_IDLE_MS) stream_set(0);   /* the app stopped asking */
        /* A session that went quiet (another process stopped it) is started again. */
        if (mono - last_data > 8000 && !restarted) { start_session(); restarted = 1; last_data = mono; }
        if (pf[1].revents & POLLIN) {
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
                }
            }
        }
        for (int k = clients_from; k < np; k++) {
            if (!(pf[k].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            int i;
            for (i = 0; i < MAX_CLIENTS; i++) if (clients[i] == pf[k].fd) break;
            if (i == MAX_CLIENTS) continue;
            char buf[512];
            ssize_t got = read(clients[i], buf, sizeof buf);
            if (got <= 0) {
                if (menu_wait.fd == clients[i]) menu_wait.fd = -1;
                close(clients[i]);
                clients[i] = -1;
                continue;
            }
            for (ssize_t j = 0; j < got; j++) {
                if (buf[j] == '\n') {
                    lines[i][line_len[i]] = 0;
                    last_request = mono_ms();
                    if (answer(clients[i], lines[i]) < 0) {
                        if (menu_wait.fd == clients[i]) menu_wait.fd = -1;
                        close(clients[i]);
                        clients[i] = -1;
                        break;
                    }
                    line_len[i] = 0;
                } else if (line_len[i] < (int)sizeof lines[i] - 1) {
                    lines[i][line_len[i]++] = buf[j];
                }
            }
        }
    }

    if (menu_is_open) {
        static const uint8_t close_menu[4] = {0x00, 0x00, 0x00, 0x10};
        send_control(0x9a, close_menu, 4);
    }
    sip_cap_close(&sip_cap);
    stop_session();
    close(dm);
    dmd_restore();
    return 0;
}
