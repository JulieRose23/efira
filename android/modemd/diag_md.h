/* Reading the modem in memory-device mode: the helper's state for it, the child process that reads, and its
 * supervision. Part of efira-diagd.c. */
#ifndef DIAG_MD_H
#define DIAG_MD_H

#include <dirent.h>
#include <sys/stat.h>
#ifdef __linux__
#include <sys/sysmacros.h>
#endif

/* ── Reading the modem in memory-device mode ───────────────────────
 * On a Snapdragon 865/870 the modem is an external X55, and its DCI logs lack the subscription header that names the
 * SIM: every log reads as SIM 1, SIM 2's cells included (seen on an SM8250). In memory-device (MD) mode, with the
 * stream read directly, a dual-SIM modem wraps each log in the multi-SIM header (0x98 and the subscription), so the
 * SIMs come apart. This is used for an external modem, and for the SoC's own when asked (-md auto). The SoC's own
 * modem names the SIM over DCI too (a Snapdragon 750G gave the same logs either way), so DCI is its default.
 * The reading:
 *   a child process (the kernel keys an MD session by process) opens the session (/dev/diag, or the vendor's
 *   diag-router socket where the kernel has no DIAG driver, below), asks for the peripherals (ioctl 40) and whether
 *   another process holds the modem's MD session (41: another logging app, an mdlog), switches the modem's processor
 *   to MD mode (7, device bit 1 << processor), sets the log masks of CODES (0x73) and reads
 *   [u32 type 0x20][u32 count] then per buffer [i32 -processor, remote ones only][u32 length][HDLC frames].
 *   Through a pipe it hands the helper each log: [u8 1][u8 SIM][u16 length][the log from its length field, as DCI
 *   gives it] (SIM: 0 no header, 1-2, 3 a header with 0 or less, taken as SIM 1, 4 a larger one); a state line:
 *   [u8 2][u8 0][u16 length][text]; the first bytes of a few packets: [u8 3][u8 0][u16 length][bytes].
 * While that stream brings logs, the same modem's DCI logs are skipped (they would arrive twice, as SIM 1); its
 * commands (EFS, locks) still go over DCI. Event reports come through the session too: reporting on (0x60 1) and the
 * mask of EVENT_IDS (0x82; its size from 0x81), each event handed over as [u8 6][u8 SIM][u16 length][the event as DCI
 * gives it: u16 id and flags, u64 time, payload]. The child tells the helper whether the modem accepted that mask
 * ([u8 9][u8 1 or 0][u16 0]); while it has and the stream brings logs, the same modem's DCI events are skipped and
 * the session's kept, with the SIM from their header. An external modem may send no events over DCI at all (seen on
 * an SM8250 + X55), so the session asks for them: 0x60 1, then 0x82 after the log masks; 0x60 0 on
 * the way out.
 * The session ends with the child: asked to stop, it turns the masks off and switches back to USB mode; killed, the
 * kernel closes the session with its /dev/diag. It also ends with the helper (PR_SET_PDEATHSIG, the pipe). Only one
 * memory-device reader can read the modem: coming second, this one finds it taken, stays on DCI and retries every
 * MD_RETRY_MS.
 * A later reader may silently take the stream away (SM8250, kernel 4.19: ioctl 41 shows only the SoC's own sessions,
 * a process without a session may switch a processor back to USB mode, and this session stays listed while its stream
 * goes nowhere; the child just blocks in its read). So the stream is watched: when DCI brings the same modem's
 * logs while the stream has been silent for MD_QUIET_MS, the child is told (SIGUSR1). It resends the log masks (a
 * reader may only have cleared them) and takes the answer as a sign the session lives; with no answer, or no logs
 * after two resends, it closes the session (leaving masks and mode alone: they are someone else's by then) and the
 * helper starts a new one: at once the first time and after a session that lived MD_STEADY_MS; after one lost
 * sooner, in MD_RETRY_MS, doubling up to MD_WAIT_MOST_MS, so two readers do not keep taking the modem from each other.
 * From the first such sign, for at most MD_HOLD_MS, the modem's DCI logs stay skipped, so SIM 2's cells do not show
 * under SIM 1 while the stream comes back.
 *
 * Where libdiag gives no DCI client at all (no library, or one that cannot open or reach the modem), this session is
 * the only way to the modem (md_only): the SoC's modem is read this way whatever -md says (except "off"), and the
 * session carries everything:
 *   - event reports, as in every session, kept whether or not the modem confirmed their mask;
 *   - modem commands (EFS, NV, locks): the helper writes [u16 length][u32 number][the packet] on a dedicated pipe and
 *     wakes the child (SIGWINCH; it checks that pipe every MD_TURN_MS anyway), which sends it, waits for the answer as
 *     for its own commands and hands it back: [u8 5][u8 0][u16 length][u32 number][the answer, empty when none came];
 *   - the subscription resent while nothing arrives (QUIET_MS): the child is told and resends its masks; with no
 *     answer the session is replaced. Silence alone gives nothing up: nothing else would tell.
 * This is never worse than commands alone over QRTR: while another app holds the session (busy), a command goes over
 * QRTR instead; when no session can be had at all (the device or the router cannot be opened, the switch is refused,
 * no command is answered), the child says so ([u8 7]) and the helper falls back to commands alone
 * (session_refused); a fresh helper, which the app starts later, tries the session again.
 * Before resending masks (on a kick, or a new raw stream level) the child asks who holds the session (41): one that
 * another reader took (some readers switch whoever holds it) is given up untouched, its masks not overwritten.
 *
 * ── The vendor's diag-router ──────────────────────────
 * Newer phones have no DIAG driver in the kernel (an SM8350 with Android 11 already; SM8550, SM8750, SM8850,
 * SM8975): a vendor process, diag-router, serves DIAG to its
 * clients over a Unix socket, libdiag being one. Without the library this child talks to it directly:
 *   - a SOCK_SEQPACKET socket connected to the abstract name of 108 zero bytes, the whole sockaddr_un (110 bytes)
 *     given; every message is one packet;
 *   - what /dev/diag's write takes goes as is: [u32 0x20][i32 -processor, remote ones only][HDLC frames];
 *   - an ioctl goes as [u32 the request][its argument] (the logging mode switch (7) with the caller's pid after the
 *     argument, the remote processors (ioctl 32) as 0x33 with no argument, the session end (9) with nothing), and its
 *     answer comes back as a packet [u32 a kind of its own][the argument as the ioctl would leave it]:
 *     7 → 0x160000 [i32 0, or -errno], 0x33 → 0x10000 [u16 mask], 40 → 0x16000, 41 → 0x32000 (the structs below);
 *     9 has none. The wait for one: ROUTER_ANSWER_MS;
 *   - what /dev/diag's read gives comes in packets of the same layout, [u32 0x20 or 0x800][u32 count][...]; 0x10 ends
 *     the session; a packet of any other kind, ROUTER_ANSWER_MOST bytes at most, is an answer.
 * The router session is left by turning the log masks and event reports off (HDLC frames as above), then 9, then
 * closing, switching no mode back. The router is found via /proc/net/unix (a listening socket named 108 '@') and the
 * kernel driver via /proc/devices ("diag"), creating /dev/diag where the driver has no node; the kernel's comes
 * first. */
#define MD_USB_MODE 1
#define MD_MEMORY_DEVICE_MODE 2
#define MD_USER_SPACE_DATA 0x20
#define MD_DEINIT 0x10
#define MD_IOCTL_SWITCH_LOGGING 7
#define MD_IOCTL_LSM_DEINIT 9
#define MD_IOCTL_REMOTE_DEV 32
#define MD_IOCTL_QUERY_CON_ALL 40
#define MD_IOCTL_QUERY_MD_PID 41
#define ROUTER_REMOTE_DEV 0x33       /* the router's code for ioctl 32 */
#define ROUTER_DATA 0x800            /* a router data packet, laid out like 0x20 */
#define ROUTER_ANSWER_MOST 1023      /* longest packet that is an answer, kind included */
#define ROUTER_ANSWER_MS 1000
#define MD_RETRY_MS 20000
#define MD_LIVE_MS 5000
#define MD_QUIET_MS 4000             /* stream silent this long while DCI brings logs: tell the child */
#define MD_KICK_MS 8000              /* ... and again this often while it stays so */
#define MD_HOLD_MS 15000             /* longest time DCI logs stay skipped from the first sign */
#define MD_STEADY_MS 60000           /* a session lost after living this long is retaken at once */
#define MD_WAIT_MOST_MS 320000       /* longest wait before the next session, after repeated losses */
#define MD_TURN_MS 500               /* the child's read timeout while commands may come (md_only) */
#define MD_ASK_MOST (4096 - 6)       /* longest command handed to the child: one pipe write with its header */
#define MD_ASK_MS 3000               /* the helper's wait for its answer; the child's own is 2 s */
#define MD_NUDGE_MS 30000            /* a second modem silent this long gets its masks again (diag_second.h) */
#define MD_NUDGE_SOON_MS 5000        /* ... this long where it did not take them */
#define MD_KINDS 64                  /* packet kinds told apart (md_kind) */
#define MD_KINDS_EVERY_MS 5000       /* how often their counts go to the helper */
/* A stream packet kind: whether a 0x98 header was in front, its version and bytes beyond its eight, the command after
 * it; for an async log (0x9E) its version, the log code inside and why it was not passed on ([cut]: 1 truncated in
 * the packet, 2 encrypted). [wrapped] 2: a packet of the kernel's that is not the stream, its type in [code] (low 16
 * bits) and [version] (the next 8). */
struct md_kind { uint8_t wrapped, ext, more, command, version, cut; uint16_t code; uint32_t count; };
#define MD_KIND_BYTES 12             /* one kind in message 8: the six bytes, the code, the count */
#define MD_EVENTS_MOST 4096          /* most event ids a mask is sent for */
#define MD_READ (256 * 1024)
#define MD_FRAME 70000
struct md_switch { uint32_t req_mode, peripheral_mask, pd_mask; uint8_t mode_param, diag_id, pd_val, reserved; int32_t peripheral; uint32_t device_mask; } __attribute__((packed));
struct md_con_all { uint32_t con_all, num_peripherals, upd_map_supported; };
struct md_query_pid { uint32_t peripheral_mask, pd_mask; int32_t pid; uint32_t device_mask; };

/* Where a session comes from: nowhere, the kernel's DIAG driver, or the vendor's diag-router. */
enum { MD_NOWHERE, MD_KERNEL, MD_ROUTER };

static int md_only;                  /* no DCI client: the modem is read and commanded through the MD session alone */
static int md_want = -1;             /* the processor to read in MD mode, -1 none */
static char md_mode[12] = "external";   /* -md value: "external", "auto", "off" or a processor (for the stats) */
static char md_dev[32] = "";         /* where the last session was opened: the kernel's node, or "router" */
static int md_proc = -1;             /* the processor being read (-1 none) */
static pid_t md_pid = 0;             /* the child while it runs */
static long md_last_ms = 0, md_tried_ms = 0;
static long md_started_ms, md_on_ms, md_kicked_ms, md_hold_until;   /* see the watch below */
static int md_hold_src = -1, md_quiet;
static long md_kicks, md_lost;       /* times the child was told, sessions lost: for the stats */
static long md_wait_ms;              /* wait before the next session after the last loss */
static long md_subs[5];              /* logs by the child's SIM byte (see above) */
static long md_events_in;            /* event reports the child handed over */
static int md_events_on;             /* the modem accepted the session's event mask (child's 9): DCI's are skipped */
static int md_refused;               /* the child could not get the session at all (7): see session_refused */
static char md_state[160] = "off";


/* Called with the lock held: whether the MD stream reads DCI client [src]'s modem and brings logs now, or went silent
 * a moment ago and is being restored. */
static int md_live(int src) {
    long now = now_ms();
    if (md_proc == src && md_last_ms && now - md_last_ms < MD_LIVE_MS) return 1;
    return md_hold_src == src && now < md_hold_until;
}

/* Called with the lock held when DCI client [src] brings a log: if the same modem's MD stream is on but silent, the
 * child is told to check its session (see the MD section above). */
static void md_watch(int src) {
    if (md_proc != src || md_pid <= 0 || strncmp(md_state, "on", 2)) return;
    long now = now_ms(), heard = md_last_ms > md_on_ms ? md_last_ms : md_on_ms;
    if (now - heard < MD_QUIET_MS || now - md_kicked_ms < MD_KICK_MS) return;
    md_kicked_ms = now;
    md_kicks++;
    if (!md_quiet) {                 /* first sign of this silence */
        md_quiet = 1;
        md_hold_src = src;
        md_hold_until = now + MD_HOLD_MS;
    }
    kill(md_pid, SIGUSR1);
}

/* Whether a packet can answer a request: it starts like the request (for subsystem commands, 0x4B and 0x80, including
 * subsystem and command), or it is the modem's refusal echoing the request or its start. Nothing in an answer names
 * its request, over DCI as over QRTR (diag_qrtr.h). */
static int diag_answers(const unsigned char *req, int n, const unsigned char *packet, int length) {
    if (n < 1 || length < 1) return 0;
    if (packet[0] == req[0]) {
        int same = req[0] == 0x4B || req[0] == 0x80 ? 4 : 1;
        if (same > n) same = n;
        return length >= same && !memcmp(packet, req, (size_t)same);
    }
    if ((packet[0] >= 0x13 && packet[0] <= 0x18) || packet[0] == 0x42) {
        int same = length - 1 < n ? length - 1 : n;
        return same >= 1 && !memcmp(packet + 1, req, (size_t)same);
    }
    return 0;
}

/* ── Where the session comes from (in the helper before the fork: it reads files and may create a node) ── */

/* The kernel DIAG driver's major number, as /proc/devices lists it among character devices ("diag" or "dia"); -1 when
 * there is none. */
static int diag_driver(void) {
    FILE *f = fopen("/proc/devices", "r");
    if (!f) return -1;
    char line[128], name[64];
    int major = -1, number;
    while (major < 0 && fgets(line, sizeof line, f)) {
        if (!strncmp(line, "Block", 5)) break;
        if (sscanf(line, "%d %63s", &number, name) == 2 && (!strcmp(name, "diag") || !strcmp(name, "dia"))) major = number;
    }
    fclose(f);
    return major;
}

/* Finds a node of driver [major] in /dev (a character device, minor 0) and writes its path into [path]. */
static int diag_node(int major, char *path, size_t room) {
    DIR *dir = opendir("/dev");
    if (!dir) return 0;
    int found = 0;
    for (struct dirent *e; !found && (e = readdir(dir)) != NULL;) {
        char at[300];
        struct stat st;
        snprintf(at, sizeof at, "/dev/%s", e->d_name);
        if (lstat(at, &st) == 0 && S_ISCHR(st.st_mode) && (int)major(st.st_rdev) == major && minor(st.st_rdev) == 0) {
            snprintf(path, room, "%s", at);
            found = 1;
        }
    }
    closedir(dir);
    return found;
}

/* Connects to the router: the abstract name of 108 zero bytes, the whole address given. -1 with errno set. A test puts
 * a fake router behind this name (test/md_router_test.c). */
#ifndef md_router_connect
static int md_router_connect(void) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un at;
    memset(&at, 0, sizeof at);
    at.sun_family = AF_UNIX;
    if (connect(fd, (const struct sockaddr *)&at, sizeof at) == 0) return fd;
    int why = errno;
    close(fd);
    errno = why;
    return -1;
}
#endif

/* Whether the router listens: a listening socket in /proc/net/unix (flags 00010000) named 108 zero bytes, shown as '@'
 * each; if not found there, a connection is tried. */
static int router_listens(void) {
    FILE *f = fopen("/proc/net/unix", "r");
    if (f) {
        char line[512], flags[16], name[256];
        int found = 0;
        while (!found && fgets(line, sizeof line, f))
            found = sscanf(line, "%*s %*s %*s %15s %*s %*s %*s %255s", flags, name) == 2 && !strcmp(flags, "00010000") &&
                    strlen(name) == 108 && strspn(name, "@") == 108;
        fclose(f);
        if (found) return 1;
    }
    int fd = md_router_connect();
    if (fd < 0) return 0;
    close(fd);
    return 1;
}

/* Where a session can be had: the kernel's driver first (/dev/diag, another node of its number, or one created for
 * it), then the router. [path]: the kernel's node. EFIRA_DIAG_MD_DEVICE=diag|router forces one, for testing either on
 * a phone. */
static int md_find(char *path, size_t room) {
    const char *only = getenv("EFIRA_DIAG_MD_DEVICE");
    snprintf(path, room, "/dev/diag");
    if (only && !strcmp(only, "router")) return MD_ROUTER;
    if (only && !strcmp(only, "diag")) return MD_KERNEL;
    struct stat st;
    if (stat("/dev/diag", &st) == 0 && S_ISCHR(st.st_mode)) return MD_KERNEL;
    int major = diag_driver();
    if (major >= 0 && (diag_node(major, path, room) || mknod("/dev/diag", S_IFCHR | 0600, makedev(major, 0)) == 0)) return MD_KERNEL;
    return router_listens() ? MD_ROUTER : MD_NOWHERE;
}

/* ── The MD child (see the MD section above) ──────────────────────
 * It runs in a fork of the helper: no malloc, no stdio streams, no helper locks (other threads may have held them at
 * the fork). */
static volatile sig_atomic_t md_stop = 0, md_kick = 0, md_widen = 0;
static void md_on_signal(int s) { (void)s; md_stop = 1; }
static void md_on_kick(int s) { (void)s; md_kick = 1; }   /* from the helper: DCI brings logs, the stream does not */
static void md_on_widen(int s) { (void)s; md_widen = 1; } /* from the helper: the raw stream changed its level */
static void md_on_alarm(int s) { (void)s; }   /* only ends a read that waits too long */
static void md_on_ask(int s) { (void)s; }     /* only ends a read: a command waits on its pipe */

static int md_sock;                  /* the session is the router's, over its socket */
static int md_alone;                 /* the session is the only way to the modem (md_only): commands come on a pipe */
static int md_second;                /* the session is the second modem's, NR alone (diag_second.h) */
static int md_events_had;            /* the modem answered 0x60 1: reporting is switched off on the way out */
static int md_out = -1;              /* the pipe to the helper */
/* An fd a test keeps open while the child closes the helper's fds (its fake router); -1 otherwise. */
static int md_keep_fd = -1;

static int md_put(int wfd, int type, int simno, const uint8_t *p, int n) {
    if (n > 65535) n = 65535;
    uint8_t h[4] = { (uint8_t)type, (uint8_t)simno, (uint8_t)n, (uint8_t)(n >> 8) };
    if (write_all(wfd, (const char *)h, 4) < 0) return -1;
    return n > 0 ? write_all(wfd, (const char *)p, (size_t)n) : 0;
}

static void md_say(int wfd, const char *fmt, ...) {
    char t[160];
    va_list a;
    va_start(a, fmt);
    int n = vsnprintf(t, sizeof t, fmt, a);
    va_end(a);
    if (n < 0) return;
    if (n >= (int)sizeof t) n = (int)sizeof t - 1;
    for (int i = 0; i < n; i++) if (t[i] == '"' || t[i] == '\\' || (unsigned char)t[i] < 0x20) t[i] = '\'';   /* goes into JSON */
    md_put(wfd, 2, 0, (const uint8_t *)t, n);
}

/* HDLC's CRC (CRC-16/X.25), as DIAG frames carry it after the packet, low byte first. */
static uint16_t hdlc_crc(const uint8_t *p, int n) {
    uint16_t c = 0xFFFF;
    for (int i = 0; i < n; i++) {
        c ^= p[i];
        for (int k = 0; k < 8; k++) c = (c & 1) ? (uint16_t)((c >> 1) ^ 0x8408) : (uint16_t)(c >> 1);
    }
    return (uint16_t)~c;
}

/* Writes one packet to the session in one write: the router's socket keeps packets apart and takes one whole or not
 * at all; the kernel device returns 0 for an accepted write (X52, kernel 4.19), not the length. */
static int md_write(int fd, const uint8_t *p, int n) {
    for (;;) {
        if (write(fd, p, (size_t)n) >= 0) return 0;
        if (errno != EINTR) return -1;
    }
}

/* A command to the modem of [proc]: [u32 0x20][i32 -proc, a remote one only][the packet, HDLC framed]. */
static int md_send(int fd, int proc, const uint8_t *cmd, int n) {
    static uint8_t buf[8 + 2 * (MD_ASK_MOST + 2) + 1];
    int o = 0;
    int32_t type = MD_USER_SPACE_DATA;
    memcpy(buf, &type, 4);
    o = 4;
    if (proc > 0) {
        int32_t token = -proc;
        memcpy(buf + o, &token, 4);
        o += 4;
    }
    uint16_t crc = hdlc_crc(cmd, n);
    for (int i = 0; i < n + 2; i++) {
        uint8_t b = i < n ? cmd[i] : (uint8_t)(i == n ? crc & 0xFF : crc >> 8);
        if (o + 3 > (int)sizeof buf) return -1;
        if (b == 0x7E || b == 0x7D) { buf[o++] = 0x7D; buf[o++] = b ^ 0x20; }
        else buf[o++] = b;
    }
    buf[o++] = 0x7E;
    return md_write(fd, buf, o);
}

/* The raw stream's share of the masks (diag_raw.h): codes and events it wants beyond CODES and EVENT_IDS, read from a
 * page shared with the helper. */
static void stream_share(void);
static int md_extra(uint16_t code);
static int md_extra_last(int equip);
static int md_events_wanted(int id);
static int md_events_last(void);
static void stream_ranges(const uint32_t last[16]);
static uint32_t md_ranges[16];       /* log code ranges the modem reported (0x73 op 1); md_ranges_ok once it did */
static int md_ranges_ok;

/* The command whose answer is awaited (md_command), and that answer once it came (md_ans_n >= 0). */
static const uint8_t *md_asked;
static int md_asked_n;
static uint8_t md_ans[8192];
static int md_ans_n = -1;

/* Log masks: 0x73 LOG_CONFIG, operation 3 (set the mask of one equipment, the high nibble of a log code) with CODES'
 * items on (and the raw stream's while it is on), the rest of that equipment off; [on] 0 turns all logging off
 * (operation 0). 0 when the modem accepted any, -1 when it refused them, -2 when a command got no answer (the stream
 * is no longer this session's). */
static int md_command(int fd, int wfd, int proc, const uint8_t *cmd, int n);
static int md_masks(int fd, int wfd, int proc, int on) {
    if (!on) {
        static const uint8_t off[8] = { 0x73, 0, 0, 0, 0, 0, 0, 0 };
        return md_command(fd, wfd, proc, off, sizeof off);
    }
    /* Raw stream level 2: the modem's own ranges, which it reports to this session (not over DCI: diag_raw.h). A second
     * modem's stay here: those the helper shares are the chip's. */
    if ((md_second ? md_extra_last(0xB) >= 0 : md_extra_last(0xB) == 0xFFF) && !md_ranges_ok) {
        static const uint8_t ranges[8] = { 0x73, 0, 0, 0, 1, 0, 0, 0 };
        if (md_command(fd, wfd, proc, ranges, sizeof ranges) == 0 && md_ranges_ok && !md_second) stream_ranges(md_ranges);
    }
    int sent = 0, r = 0;
    for (int equip = 0; equip < 16; equip++) {
        if (md_second && equip != 0xB) continue;
        int last = -1;
        for (int i = 0; i < NCODES; i++) if ((CODES[i] >> 12) == equip && (CODES[i] & 0xFFF) > last) last = CODES[i] & 0xFFF;
        int extra = md_extra_last(equip);
        if (md_second && md_ranges_ok && extra > (int)md_ranges[equip]) extra = (int)md_ranges[equip];
        if (extra > last) last = extra;
        if (last < 0) continue;
        static uint8_t cmd[16 + 512];
        int items = last + 1, bytes = (items + 7) / 8;
        memset(cmd, 0, sizeof cmd);
        uint32_t h[4] = { 0x73, 3, (uint32_t)equip, (uint32_t)items };
        memcpy(cmd, h, sizeof h);
        for (int i = 0; i < NCODES; i++) if ((CODES[i] >> 12) == equip) cmd[16 + (CODES[i] & 0xFFF) / 8] |= (uint8_t)(1 << ((CODES[i] & 0xFFF) % 8));
        for (int item = 0; item <= extra; item++)
            if (md_extra((uint16_t)(equip << 12 | item))) cmd[16 + item / 8] |= (uint8_t)(1 << (item % 8));
        r = md_command(fd, wfd, proc, cmd, 16 + bytes);
        if (r == 0) sent++;
        if (r == -2) return -2;            /* no answer at all: the rest would wait as long for nothing */
    }
    return sent > 0 ? 0 : -1;
}

/* The session's event reports: reporting on (0x60 1) and the mask (0x82: [u8 0x82][u8 0][u16 0][u16 bits][the bits])
 * of EVENT_IDS and the raw stream's events; as many bits as the modem has events (0x81's answer: [u8 0x81][u8 error]
 * [u16][u16 bits]), or, where it does not say, enough for the highest wanted. 0, -1, -2 as for the log masks. */
static int md_event_bits;            /* the modem's event count; 0 not asked yet, -1 not reported */
static int md_event_masks(int fd, int wfd, int proc) {
    static const uint8_t on[2] = { 0x60, 1 };
    if (md_command(fd, wfd, proc, on, sizeof on) == -2) return -2;
    md_events_had = 1;
    if (!md_event_bits) {
        static const uint8_t get[4] = { 0x81, 0, 0, 0 };
        md_event_bits = -1;
        if (md_command(fd, wfd, proc, get, sizeof get) == 0 && md_ans_n >= 6 && md_ans[1] == 0) {
            int told = md_ans[4] | md_ans[5] << 8;
            if (told > 0 && told <= MD_EVENTS_MOST) md_event_bits = told;
        }
    }
    int count = md_event_bits > 0 ? md_event_bits : md_events_last() + 1;
    if (count > MD_EVENTS_MOST) count = MD_EVENTS_MOST;
    static uint8_t cmd[6 + MD_EVENTS_MOST / 8];
    memset(cmd, 0, sizeof cmd);
    cmd[0] = 0x82;
    cmd[4] = (uint8_t)count;
    cmd[5] = (uint8_t)(count >> 8);
    for (int id = 0; id < count; id++) if (md_events_wanted(id)) cmd[6 + id / 8] |= (uint8_t)(1 << (id % 8));
    return md_command(fd, wfd, proc, cmd, 6 + (count + 7) / 8);
}

/* An event report from the stream ([u8 0x60][u16 length][events]); each event is handed over as DCI gives one:
 * [u16 id and flags][u64 time][payload, a length byte first where the flags say]. An event's time may be cut to its
 * low two bytes (bit 15 of its id word); the rest comes from the last full one. */
static void md_event_report(int wfd, int simno, const uint8_t *p, int n) {
    if (n < 3) return;
    int end = 3 + le16(p + 1);
    if (end > n) end = n;
    uint64_t time = 0;
    uint8_t one[10 + 1 + 255];
    for (int at = 3; at + 2 <= end;) {
        unsigned word = le16(p + at);
        int cut = (word >> 15) & 1, size = (word >> 13) & 3, from = at + 2 + (cut ? 2 : 8), lead = 0;
        if (from > end) break;
        time = cut ? (time & ~(uint64_t)0xFFFF) | le16(p + at + 2) : le_bytes(p + at + 2, 8);
        if (size == 3) {
            if (from >= end) break;
            size = p[from];
            lead = 1;
        }
        if (from + lead + size > end) break;
        uint16_t id = (uint16_t)(word & 0x7FFF);
        one[0] = (uint8_t)id;
        one[1] = (uint8_t)(id >> 8);
        for (int b = 0; b < 8; b++) one[2 + b] = (uint8_t)(time >> 8 * b);
        memcpy(one + 10, p + from, (size_t)(lead + size));
        md_put(wfd, 6, simno, one, 10 + lead + size);
        at = from + lead + size;
    }
}

/* Packet kinds the stream brings, with counts, for the debug archive (struct md_kind). The first of each kind that is
 * not a passed-on log goes to the helper as it came (3: [u32 its length][its first bytes]); the counts go every few
 * seconds and at the end (8: MD_KIND_BYTES each). This exposes a modem that sends logs in a shape the readers do not
 * know, e.g. an SM8975 (X105): two of three logs as async logs (0x9E), which its libdiag drops
 * over DCI ("process_ext_header_packet: Async packet does not support dci version: 1"). */
static long md_packets, md_buffers, md_logs_out;
static struct md_kind md_kinds[MD_KINDS];
static struct md_kind md_kinds_heard[MD_KINDS];   /* the helper's copy of the latest counts (8) */
static int md_kinds_heard_n;
static int md_kinds_n;
static long md_kinds_told;
static int md_kinds_dirty;           /* the counts changed since they were last told */
static void md_kinds_tell(int wfd) {
    uint8_t out[MD_KINDS * MD_KIND_BYTES];
    for (int i = 0; i < md_kinds_n; i++) {
        const struct md_kind *k = &md_kinds[i];
        uint8_t *e = out + MD_KIND_BYTES * i;
        e[0] = k->wrapped; e[1] = k->ext; e[2] = k->more; e[3] = k->command; e[4] = k->version; e[5] = k->cut;
        e[6] = (uint8_t)k->code;
        e[7] = (uint8_t)(k->code >> 8);
        for (int b = 0; b < 4; b++) e[8 + b] = (uint8_t)(k->count >> 8 * b);
    }
    md_put(wfd, 8, 0, out, MD_KIND_BYTES * md_kinds_n);
    md_kinds_told = now_ms();
    md_kinds_dirty = 0;
}
/* The counts go every MD_KINDS_EVERY_MS while they change, and once more after the stream falls silent (the child's
 * read is bounded while they are untold), so the last packets before a silence are counted too. */
static void md_kinds_due(int wfd) {
    if (md_kinds_dirty && now_ms() - md_kinds_told >= MD_KINDS_EVERY_MS) md_kinds_tell(wfd);
}
static void md_kind(int wfd, const uint8_t *whole, int whole_n, struct md_kind kind, int show) {
    md_kinds_dirty = 1;
    for (int i = 0; i < md_kinds_n; i++) {
        struct md_kind *k = &md_kinds[i];
        if (k->wrapped == kind.wrapped && k->ext == kind.ext && k->more == kind.more && k->command == kind.command &&
            k->version == kind.version && k->cut == kind.cut && k->code == kind.code) { k->count++; return; }
    }
    if (md_kinds_n == MD_KINDS) return;
    kind.count = 1;
    md_kinds[md_kinds_n++] = kind;
    if (!show) return;
    uint8_t head[4 + HEAD_BYTES];
    int kept = whole_n < HEAD_BYTES ? whole_n : HEAD_BYTES;
    for (int b = 0; b < 4; b++) head[b] = (uint8_t)((uint32_t)whole_n >> 8 * b);
    memcpy(head + 4, whole, (size_t)kept);
    md_put(wfd, 3, 0, head, 4 + kept);
}

/* One DIAG packet of the stream: a log (0x10: [0x10][0][u16][the log]) is passed on with the SIM from a 0x98 header;
 * an event report's events too; the answer to the waiting command is kept. */
static int md_over;
static int md_async_shown;
static void md_packet(int wfd, const uint8_t *p, int n) {
    md_packets++;
    const uint8_t *whole = p;
    const int whole_n = n;
    struct md_kind kind = { 0 };
    int simno = 0;
    if (n >= 8 && p[0] == 0x98) {
        int32_t s = (int32_t)le32(p + 4);
        simno = s <= 0 ? 3 : s > SIMS ? 4 : s;
        kind.wrapped = 1;
        kind.ext = p[1];
        p += 8;
        n -= 8;
        /* A header longer than version 1's eight bytes: the log behind it is where both its lengths say it ends
         * exactly at the packet's end. */
        for (int more = 4; n > 0 && p[0] != 0x10 && more <= 16; more += 4)
            if (n >= more + 16 && p[more] == 0x10 && p[more + 1] == 0 && (int)le16(p + more + 2) == n - more - 4 &&
                (int)le16(p + more + 4) == n - more - 4) {
                kind.more = (uint8_t)more;
                p += more;
                n -= more;
                break;
            }
    }
    if (n <= 0) return;
    kind.command = p[0];
    /* An async log, 0x9E (seen on an SM8975 / X105, whose libdiag drops all of them over
     * DCI): [0x9E][1][u16][u32 SIM][12 bytes], then the log's own header in the clear ([u16 length][u16 code]
     * [u64 time]) and its payload, encrypted: the first four bytes differ in every log, about 8 bits of entropy per
     * byte (the twelve bytes are likely key and counter). Passed on as a log only where that length reaches the
     * packet's end exactly and the payload opens with an NR-style version word ([u16 minor] under 64, [u16 major]
     * under 16), which an encrypted one passes once in four million; encrypted ones passed on would make the readers
     * report bogus versions. The others are counted ("enc"). */
    if (p[0] == 0x9E) {
        kind.version = n > 1 ? p[1] : 0;
        kind.code = n >= 24 ? le16(p + 22) : 0;
        const int whole_log = n >= 20 + 12 && p[1] == 1 && (int)le16(p + 20) == n - 20;
        const uint8_t *v = p + 20 + 12;
        const int versioned = n >= 20 + 12 + 4 && v[0] < 64 && v[1] == 0 && v[2] < 16 && v[3] == 0;
        const int taken = whole_log && versioned;
        kind.cut = (uint8_t)(!whole_log ? 1 : !versioned ? 2 : 0);
        md_kind(wfd, whole, whole_n, kind, kind.cut == 1 || (taken && !md_async_shown++));
        if (!taken) return;
        if (!kind.wrapped) {
            int32_t s = (int32_t)le32(p + 4);
            simno = s <= 0 ? 3 : s > SIMS ? 4 : s;
        }
        md_put(wfd, 1, simno, p + 20, n - 20);
        md_logs_out++;
        return;
    }
    md_kind(wfd, whole, whole_n, kind, 1);
    if (n >= 12 + 16 * 4 && p[0] == 0x73 && le32(p + 4) == 1 && le32(p + 8) == 0) {
        for (int e = 0; e < 16; e++) md_ranges[e] = le32(p + 12 + 4 * e) > 0xFFF ? 0xFFF : le32(p + 12 + 4 * e);
        md_ranges_ok = 1;
    }
    if (n > 0 && p[0] == 0x60) md_event_report(wfd, simno, p, n);
    if (n > 0 && p[0] != 0x10 && md_asked && md_ans_n < 0 && diag_answers(md_asked, md_asked_n, p, n)) {
        md_ans_n = n < (int)sizeof md_ans ? n : (int)sizeof md_ans;
        memcpy(md_ans, p, (size_t)md_ans_n);
    }
    if (n < 16 || p[0] != 0x10) return;
    int length = le16(p + 4);
    if (length < 12 || 4 + length > n) return;
    md_put(wfd, 1, simno, p + 4, length);
    md_logs_out++;
}

/* HDLC frames from a stream buffer; a frame may continue in the next buffer. A buffer of whole non-HDLC frames
 * ([0x7E][1][u16 length][packet][0x7E], when someone turned HDLC off) is read as such, also behind the four bytes a
 * modem may put in front ([a byte][0][u16 length of the rest], as with answers over QRTR: diag_qrtr.h). */
static uint8_t md_frame[MD_FRAME];
static int md_frame_n, md_escape, md_bad;
static void md_buffer(int wfd, const uint8_t *p, int n) {
    if (md_frame_n == 0 && n >= 9 && p[1] == 0 && le16(p + 2) == n - 4 && p[4] == 0x7E && p[5] == 1) {
        p += 4;
        n -= 4;
    }
    if (md_frame_n == 0 && n >= 5 && p[0] == 0x7E && p[1] == 1) {
        int at = 0;
        while (at + 4 <= n && p[at] == 0x7E && p[at + 1] == 1) {
            int length = le16(p + at + 2);
            if (at + 4 + length + 1 > n || p[at + 4 + length] != 0x7E) break;
            at += 4 + length + 1;
        }
        if (at == n) {
            for (at = 0; at < n;) {
                int length = le16(p + at + 2);
                md_packet(wfd, p + at + 4, length);
                at += 4 + length + 1;
            }
            return;
        }
    }
    for (int i = 0; i < n; i++) {
        uint8_t b = p[i];
        if (b == 0x7E) {
            if (md_frame_n >= 3 && hdlc_crc(md_frame, md_frame_n - 2) == le16(md_frame + md_frame_n - 2)) md_packet(wfd, md_frame, md_frame_n - 2);
            else if (md_frame_n > 0) md_bad++;
            md_frame_n = 0;
            md_escape = 0;
            continue;
        }
        if (md_escape) { b ^= 0x20; md_escape = 0; }
        else if (b == 0x7D) { md_escape = 1; continue; }
        if (md_frame_n < MD_FRAME) md_frame[md_frame_n++] = b;
    }
}

static uint8_t md_read_buf[MD_READ];
/* The router's last answer: its kind (0 when none came since the last request) and its contents. */
static uint32_t md_reply_kind;
static uint8_t md_reply[ROUTER_ANSWER_MOST];
static int md_reply_len;

/* Reads the stream once and handles its buffers (md_pump, below). */
static int md_read_once(int fd, int wfd, int wait_ms) {
    struct itimerval t;
    memset(&t, 0, sizeof t);
    if (wait_ms > 0) {
        t.it_value.tv_sec = wait_ms / 1000;
        t.it_value.tv_usec = (wait_ms % 1000) * 1000;
        setitimer(ITIMER_REAL, &t, NULL);
    }
    ssize_t k = read(fd, md_read_buf, sizeof md_read_buf);
    int e = errno;
    if (wait_ms > 0) {
        memset(&t, 0, sizeof t);
        setitimer(ITIMER_REAL, &t, NULL);
    }
    if (k < 0) {
        if (e == EINTR || e == EAGAIN) return 0;
        md_say(wfd, "off: read: %s", strerror(e));
        md_over = 1;
        return -1;
    }
    if (k == 0 && md_sock) {               /* the router closed the connection */
        md_say(wfd, "off: the router closed the session");
        md_over = 1;
        return -1;
    }
    if (k < 4) return 0;
    uint32_t type = le32(md_read_buf);
    if (md_sock) {                         /* a router packet: data, the end, or an answer */
        if (type == MD_DEINIT) { md_say(wfd, "off: the router ended the session"); md_over = 1; return -1; }
        if (type != MD_USER_SPACE_DATA && type != ROUTER_DATA) {
            if (k <= ROUTER_ANSWER_MOST) {
                md_reply_len = (int)k - 4;
                memcpy(md_reply, md_read_buf + 4, (size_t)md_reply_len);
                md_reply_kind = type;
            }
            return 0;
        }
    } else {
        if (type & MD_DEINIT) { md_say(wfd, "off: the kernel ended the session"); md_over = 1; return -1; }
        if (!(type & MD_USER_SPACE_DATA)) {
            md_kind(wfd, NULL, 0, (struct md_kind){ .wrapped = 2, .version = (uint8_t)(type >> 16), .code = (uint16_t)type }, 0);
            return 0;
        }
    }
    if (k < 8) return 0;
    int count = (int)le32(md_read_buf + 4), at = 8;
    for (int c = 0; c < count && at + 4 <= k; c++) {
        int32_t v = (int32_t)le32(md_read_buf + at);
        if (v < 0) {                        /* a remote processor's token before its buffer */
            at += 4;
            if (at + 4 > k) break;
            v = (int32_t)le32(md_read_buf + at);
        }
        at += 4;
        if (v < 0 || at + v > k) break;
        md_buffer(wfd, md_read_buf + at, v);
        at += v;
        md_buffers++;
    }
    return 0;
}

/* Reads the stream once and handles its buffers. [wait_ms] > 0 bounds the wait (by SIGALRM); 0 waits for data or a
 * signal. 0 after data, a timeout, a signal or a packet that is not the stream (the kernel's mask updates, which it
 * sends every client whenever one changes masks); -1 when the stream is over. After any of these the kind counts go
 * out once due, for any stream that brings anything (an idle modem's too). */
static int md_pump(int fd, int wfd, int wait_ms) {
    int r = md_read_once(fd, wfd, wait_ms);
    if (r == 0) md_kinds_due(wfd);
    return r;
}

/* Does what an ioctl of the kernel device does, on the current session: the ioctl itself on /dev/diag; on the
 * router's socket, its request and the awaited answer (see the router above), reading the stream meanwhile. 0, or -1
 * with errno. */
static int md_ioctl(int fd, unsigned request, void *arg, int len) {
    if (!md_sock) return ioctl(fd, request, arg);
    uint8_t m[4 + 32 + 4];
    uint32_t word = request == MD_IOCTL_REMOTE_DEV ? ROUTER_REMOTE_DEV : request, kind = 0;
    int n = 4, padded = (len + 3) & ~3;
    memcpy(m, &word, 4);
    if (request == MD_IOCTL_SWITCH_LOGGING || request == MD_IOCTL_QUERY_CON_ALL || request == MD_IOCTL_QUERY_MD_PID) {
        if (len < 0 || padded > 32) { errno = EINVAL; return -1; }
        memset(m + 4, 0, (size_t)padded);
        memcpy(m + 4, arg, (size_t)len);
        n += padded;
    }
    if (request == MD_IOCTL_SWITCH_LOGGING) {
        uint32_t pid = (uint32_t)getpid();
        memcpy(m + n, &pid, 4);
        n += 4;
    }
    switch (request) {
    case MD_IOCTL_SWITCH_LOGGING: kind = 0x160000; break;
    case MD_IOCTL_REMOTE_DEV: kind = 0x10000; break;
    case MD_IOCTL_QUERY_CON_ALL: kind = 0x16000; break;
    case MD_IOCTL_QUERY_MD_PID: kind = 0x32000; break;
    case MD_IOCTL_LSM_DEINIT: break;
    default: errno = EINVAL; return -1;
    }
    md_reply_kind = 0;
    if (md_write(fd, m, n) < 0) return -1;
    if (!kind) return 0;
    for (long until = now_ms() + ROUTER_ANSWER_MS; md_reply_kind != kind;) {
        long left = until - now_ms();
        if (left <= 0) { errno = ETIMEDOUT; return -1; }
        if (md_pump(fd, md_out, (int)left) < 0) { errno = EPIPE; return -1; }
    }
    if (request == MD_IOCTL_SWITCH_LOGGING) {
        int32_t result = 0;
        memcpy(&result, md_reply, md_reply_len < 4 ? (size_t)md_reply_len : 4);
        if (result < 0) { errno = -result; return -1; }
        return 0;
    }
    memcpy(arg, md_reply, md_reply_len < len ? (size_t)md_reply_len : (size_t)len);
    return 0;
}

/* Sends a command, then reads the stream until its answer (diag_answers: the command echoed, or the modem's refusal),
 * at most 2 s. The kernel keeps one answer at a time per session and holds the next command until it is read (10 ms
 * steps, for seconds), so every command waits for its answer. 0 when it came, -1 for a refusal, -2 when none came;
 * the answer is in md_ans (md_ans_n bytes). */
static int md_command(int fd, int wfd, int proc, const uint8_t *cmd, int n) {
    md_asked = cmd;
    md_asked_n = n;
    md_ans_n = -1;
    int r = -2;
    if (md_send(fd, proc, cmd, n) == 0) {
        long until = now_ms() + 2000;
        while (md_ans_n < 0) {
            long left = until - now_ms();
            if (left <= 0 || md_pump(fd, wfd, (int)left) < 0) break;
        }
        if (md_ans_n >= 0) r = md_ans[0] == cmd[0] ? 0 : -1;
    }
    md_asked = NULL;
    return r;
}

/* Sends and answers the helper's commands waiting on their pipe (md_only, see above), one at a time. -1 when the
 * pipe is gone (the helper's end closed). */
static uint8_t md_ask_in[2 * (6 + MD_ASK_MOST)];
static int md_ask_have;
static int md_serve(int fd, int wfd, int cfd, int proc) {
    for (;;) {
        ssize_t k = read(cfd, md_ask_in + md_ask_have, sizeof md_ask_in - (size_t)md_ask_have);
        if (k == 0) return -1;
        if (k < 0) {
            if (errno == EAGAIN || errno == EINTR) break;
            return -1;
        }
        md_ask_have += (int)k;
        if (md_ask_have == (int)sizeof md_ask_in) break;
    }
    while (md_ask_have >= 6 && !md_over) {
        int n = le16(md_ask_in);
        if (n < 1 || n > MD_ASK_MOST) { md_ask_have = 0; break; }   /* not from the helper: none of it can be trusted */
        if (md_ask_have < 6 + n) break;
        static uint8_t out[4 + sizeof md_ans];
        memcpy(out, md_ask_in + 2, 4);                              /* its number */
        int len = 4;
        if (md_command(fd, wfd, proc, md_ask_in + 6, n) != -2 && md_ans_n > 0) {
            memcpy(out + 4, md_ans, (size_t)md_ans_n);
            len += md_ans_n;
        }
        md_put(wfd, 5, 0, out, len);
        md_ask_have -= 6 + n;
        memmove(md_ask_in, md_ask_in + 6 + n, (size_t)md_ask_have);
    }
    return 0;
}

/* The process now holding the session when it is another one (41 names it): ours is gone then. 0 when it is ours,
 * nobody's, or the question went unanswered. */
static int md_taker(int fd, uint32_t peripherals, int proc) {
    struct md_query_pid q = { peripherals, 0, 0, 1u << proc };
    if (md_ioctl(fd, MD_IOCTL_QUERY_MD_PID, &q, sizeof q) < 0 || q.pid <= 0 || q.pid == getpid()) return 0;
    return q.pid;
}

/* The session's masks: logs, then events; the helper is told whether the modem accepted the event mask ([9]). 0, -1,
 * -2 as md_masks. A second modem's events are not asked for: those read are the chip's. Beside DCI an unanswered event
 * mask does not count against the session: its logs show whether it lives, and the events stay DCI's. */
static int md_all_masks(int fd, int wfd, int proc) {
    int r = md_masks(fd, wfd, proc, 1);
    if (r == -2 || md_second) return r;
    int e = md_event_masks(fd, wfd, proc);
    md_put(wfd, 9, e == 0, NULL, 0);
    return e == -2 && md_alone ? -2 : r;
}

/* Whether the remote modem of [proc] is on: the driver lists it only while its link is up. Unknown counts as on. */
static int md_remote_on(int fd, int proc) {
    uint16_t remote = 0;
    return md_ioctl(fd, MD_IOCTL_REMOTE_DEV, &remote, sizeof remote) < 0 || (remote & (1 << (proc - 1))) != 0;
}

/* The second modem's session between reads. The phone switches that modem off while it has no 5G to save power, and the
 * kernel keeps no masks for it: they are sent again once it is back, and after a long silence (it may have restarted
 * between two looks). An unanswered mask ends nothing: the modem may be asleep. */
static void md_second_turn(int fd, int wfd, int proc, const char *over, int took) {
    static long looked, heard, logs;
    static int off, taken = -3;
    const long now = now_ms();
    if (taken == -3) {                       /* the first turn, after the session's first masks */
        taken = took;
        heard = now;
    }
    if (md_logs_out != logs) {
        logs = md_logs_out;
        heard = now;
        if (taken != 0) md_say(wfd, "on: processor %d over %s", proc, over);
        taken = 0;
    }
    if (now - looked < 1000) return;
    looked = now;
    if (!md_remote_on(fd, proc)) {
        if (!off) md_say(wfd, "waiting: the modem of processor %d is switched off", proc);
        off = 1;
        return;
    }
    if (!off && now - heard < (taken == 0 ? MD_NUDGE_MS : MD_NUDGE_SOON_MS)) return;
    const int was = off ? -3 : taken;
    off = 0;
    taken = md_masks(fd, wfd, proc, 1);
    heard = now_ms();
    if (taken == was || md_over) return;
    if (taken == 0) md_say(wfd, "on: processor %d over %s", proc, over);
    else md_say(wfd, "on, the modem %s over %s", taken == -1 ? "did not take the masks" : "answers nothing", over);
}

static void md_child(int proc, int wfd, int cfd, int way, const char *path) {
    /* Close every helper descriptor (its socket, and above all libdiag's: a copy left here would keep the helper's DCI
     * client open after the helper exits). */
    for (int f = 3; f < 4096; f++) if (f != wfd && f != cfd && f != md_keep_fd) close(f);
    prctl(PR_SET_NAME, "efira-diagd-md", 0, 0, 0);
    prctl(PR_SET_PDEATHSIG, SIGTERM, 0, 0, 0);
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = md_on_signal;          /* no SA_RESTART: a signal ends the blocking read */
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    sa.sa_handler = md_on_alarm;
    sigaction(SIGALRM, &sa, NULL);
    sa.sa_handler = md_on_kick;
    sigaction(SIGUSR1, &sa, NULL);
    sa.sa_handler = md_on_widen;
    sigaction(SIGUSR2, &sa, NULL);
    sa.sa_handler = md_on_ask;
    sigaction(SIGWINCH, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);
    /* Unblock all: the fork inherits the forking thread's blocked set, and libdiag blocks SIGUSR2 in it (Snapdragon
     * 750G, X52: SigBlk 0x80000800), which would keep a new raw stream level from reaching a session beside DCI. */
    sigset_t none;
    sigemptyset(&none);
    sigprocmask(SIG_SETMASK, &none, NULL);
    md_out = wfd;
    md_alone = cfd >= 0;
    if (getppid() == 1) return;
    md_sock = way == MD_ROUTER;
    const char *over = md_sock ? "the router" : path;
    int fd = md_sock ? md_router_connect() : open(path, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        md_say(wfd, "off: %s: %s", md_sock ? "diag-router" : path, strerror(errno));
        md_put(wfd, 7, 0, NULL, 0);
        return;
    }
    struct md_con_all all;
    memset(&all, 0, sizeof all);
    int have_all = md_ioctl(fd, MD_IOCTL_QUERY_CON_ALL, &all, sizeof all) == 0;
    uint32_t peripherals = have_all && all.con_all ? all.con_all : 0x7F;
    if (md_second && !md_remote_on(fd, proc)) {
        md_say(wfd, "waiting: the modem of processor %d is switched off", proc);
        while (!md_stop && getppid() != 1 && !md_remote_on(fd, proc)) usleep(1000 * 1000);
        if (md_stop || getppid() == 1) {
            close(fd);
            md_say(wfd, "off: stopped");
            return;
        }
    } else if (proc > 0) {
        uint16_t remote = 0;
        if (md_ioctl(fd, MD_IOCTL_REMOTE_DEV, &remote, sizeof remote) == 0 && !(remote & (1 << (proc - 1)))) {
            md_say(wfd, "off: no remote processor %d (mask %u)", proc, remote);
            close(fd);
            return;
        }
    }
    struct md_query_pid q = { peripherals, 0, 0, 1u << proc };
    if (md_ioctl(fd, MD_IOCTL_QUERY_MD_PID, &q, sizeof q) == 0 && q.pid > 0 && q.pid != getpid()) {
        char comm[32] = "?", at[48];
        snprintf(at, sizeof at, "/proc/%d/comm", q.pid);
        int cf = open(at, O_RDONLY | O_CLOEXEC);
        if (cf >= 0) {
            ssize_t k = read(cf, comm, sizeof comm - 1);
            comm[k > 0 ? k : 0] = 0;
            if (k > 0 && comm[k - 1] == '\n') comm[k - 1] = 0;
            close(cf);
        }
        md_say(wfd, "busy: pid %d %s holds processor %d", q.pid, comm, proc);
        close(fd);
        return;
    }
    struct md_switch s;
    memset(&s, 0, sizeof s);
    s.req_mode = MD_MEMORY_DEVICE_MODE;
    s.peripheral_mask = peripherals;
    s.device_mask = 1u << proc;
    if (md_ioctl(fd, MD_IOCTL_SWITCH_LOGGING, &s, sizeof s) < 0) {
        int first = errno;
        int ok = 0;
        if (!have_all) {                   /* retried with an older kernel's parameters (byte 8 is mode_param there) */
            memset(&s, 0, sizeof s);
            s.req_mode = MD_MEMORY_DEVICE_MODE;
            s.peripheral_mask = peripherals;
            ((uint8_t *)&s)[8] = 1;
            ok = md_ioctl(fd, MD_IOCTL_SWITCH_LOGGING, &s, sizeof s) == 0;
        }
        if (!ok) {
            md_say(wfd, "off: switch to MD mode over %s: %s", over, strerror(first));
            md_put(wfd, 7, 0, NULL, 0);
            close(fd);
            return;
        }
    }
    int took = md_all_masks(fd, wfd, proc);
    if (took == -2 && md_alone) {
        /* The only way to the modem, and not one command answered: the session is useless (a router speaking another
         * protocol). The helper is told (7) and sends its commands over QRTR, as without a session. */
        md_say(wfd, "off: the session answered no command over %s", over);
        md_put(wfd, 7, 0, NULL, 0);
        if (md_sock) md_ioctl(fd, MD_IOCTL_LSM_DEINIT, NULL, 0);
        else {
            memset(&s, 0, sizeof s);
            s.req_mode = MD_USB_MODE;
            s.peripheral_mask = peripherals;
            s.device_mask = 1u << proc;
            ioctl(fd, MD_IOCTL_SWITCH_LOGGING, &s);
        }
        close(fd);
        return;
    }
    if (took < 0) md_say(wfd, "on, the modem did not take the masks over %s", over);
    else md_say(wfd, "on: processor %d over %s", proc, over);
    /* When the helper reports the stream silent while DCI brings logs (see the MD section above), the masks are sent
     * again; with no answer, or a third report with no log since the first, the session is given up for a new one.
     * A report arriving between the check and the read waits for the next round. Where the session is the only way
     * (md_only), a report only resends the masks: nothing tells silence from a quiet modem there. */
    int told = 0, lost = 0, taker = 0;
    long logs_then = -1;
    while (!md_stop && !md_over && getppid() != 1) {
        if (cfd >= 0 && md_serve(fd, wfd, cfd, proc) < 0) cfd = -1;
        if (md_over) break;
        /* Before resending masks (new stream level, or a report): is the session still ours? Another reader that took
         * it (some readers switch whoever holds it) would have its masks overwritten by ours. */
        if ((md_widen || md_kick) && (taker = md_taker(fd, peripherals, proc)) > 0) { lost = 1; break; }
        if (md_over) break;
        if (md_widen) {                    /* all off, then the masks of the new stream level */
            md_widen = 0;
            md_masks(fd, wfd, proc, 0);
            int r = md_all_masks(fd, wfd, proc);
            if (md_over) break;
            if (r == -2 && !md_second) { lost = 1; break; }
            if (r < 0) md_say(wfd, "on, the modem did not take the raw stream's masks over %s", over);
            else md_say(wfd, "on: processor %d over %s, the raw stream's masks sent", proc, over);
            continue;
        }
        if (md_kick) {
            md_kick = 0;
            told = md_logs_out == logs_then ? told + 1 : 1;
            logs_then = md_logs_out;
            int r = told > 2 && !md_alone ? -2 : md_all_masks(fd, wfd, proc);
            if (md_over) break;
            if (r == -2) { lost = 1; break; }
            if (r < 0) md_say(wfd, "on, the modem did not take the masks sent again over %s", over);
            else md_say(wfd, "on: processor %d over %s, the masks sent again", proc, over);
            continue;
        }
        if (md_second) md_second_turn(fd, wfd, proc, over, took);
        if (md_pump(fd, wfd, cfd >= 0 ? MD_TURN_MS : md_second ? 1000 : md_kinds_dirty ? MD_KINDS_EVERY_MS : 0) < 0) break;
    }
    if (lost) {
        /* The stream is another reader's or nobody's: its masks and mode are not ours to change. Closing ends this
         * session in the kernel (and with the router). */
        close(fd);
        md_kinds_tell(wfd);
        if (taker > 0) md_say(wfd, "off: pid %d took the session after %ld logs, a new session follows", taker, md_logs_out);
        else md_say(wfd, "off: the stream stopped after %ld logs (another reader took the modem?), a new session follows", md_logs_out);
        md_put(wfd, 4, 0, NULL, 0);
        return;
    }
    md_masks(fd, wfd, proc, 0);
    if (md_events_had) {
        static const uint8_t off[2] = { 0x60, 0 };
        md_command(fd, wfd, proc, off, sizeof off);
    }
    if (md_sock) {
        md_ioctl(fd, MD_IOCTL_LSM_DEINIT, NULL, 0);   /* router session left: no mode switched back */
        /* Then read until the router says the session is over (0x10), ROUTER_ANSWER_MS at most: closing a socket with
         * unread packets makes the router's next read fail (ECONNRESET) with the 9 still unread (seen in 3 sessions
         * of 6). */
        for (long until = now_ms() + ROUTER_ANSWER_MS, left; !md_over && (left = until - now_ms()) > 0;)
            if (md_pump(fd, wfd, (int)left) < 0) break;
    } else {
        memset(&s, 0, sizeof s);
        s.req_mode = MD_USB_MODE;
        s.peripheral_mask = peripherals;
        s.device_mask = 1u << proc;
        ioctl(fd, MD_IOCTL_SWITCH_LOGGING, &s);
    }
    close(fd);
    md_kinds_tell(wfd);
    md_say(wfd, "off: stopped after %ld buffers, %ld packets, %d bad frames", md_buffers, md_packets, md_bad);
}

/* ── The helper's side of the MD child ── */
static int read_full(int fd, uint8_t *p, int n) {
    while (n > 0) {
        ssize_t k = read(fd, p, (size_t)n);
        if (k < 0 && errno == EINTR) continue;
        if (k <= 0) return -1;
        p += k;
        n -= (int)k;
    }
    return 0;
}

/* Commands handed to the child (md_only): their pipe while it runs, the number of the one awaiting its answer (0:
 * none) and that answer (its length; -1 while none came, 0 when the child had none). */
static pthread_mutex_t md_ask_mx = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t md_ask_cv = PTHREAD_COND_INITIALIZER;
static int md_ask_fd = -1;
static uint32_t md_ask_seq, md_ask_waiting;
static int md_ask_got;
static uint8_t md_ask_rsp[8192];
static long md_asked_n_total, md_answered_n;   /* for the stats */

/* An event of SIM [sub] from the child, as DCI gives one ([u16 id and flags][u64 time][payload]): kept like a DCI one
 * (efira-diagd.c). Called with the lock held. */
static void event_md_locked(int sub, const uint8_t *event, int n);

static void *md_reader(void *arg) {
    int rfd = (int)(intptr_t)arg;
    static uint8_t body[65536];
    uint8_t h[4];
    while (read_full(rfd, h, 4) == 0) {
        int n = h[2] | h[3] << 8;
        if (n > 0 && read_full(rfd, body, n) < 0) break;
        if (h[0] == 5) {                   /* an answer to one of the helper's commands */
            pthread_mutex_lock(&md_ask_mx);
            if (n >= 4 && md_ask_waiting && le32(body) == md_ask_waiting && md_ask_got < 0) {
                md_ask_got = n - 4 > (int)sizeof md_ask_rsp ? (int)sizeof md_ask_rsp : n - 4;
                memcpy(md_ask_rsp, body + 4, (size_t)md_ask_got);
                if (md_ask_got > 0) md_answered_n++;
                pthread_cond_broadcast(&md_ask_cv);
            }
            pthread_mutex_unlock(&md_ask_mx);
            continue;
        }
        pthread_mutex_lock(&lock);
        if (h[0] == 1 && !draining && h[1] <= 4) {
            md_subs[h[1]]++;
            md_last_ms = now_ms();
            md_quiet = 0;
            md_hold_until = 0;
            int sub = h[1] == 0 || h[1] == 3 ? 1 : h[1];
            if (sub <= SIMS) decode_locked(sub, h[1] == 1 || h[1] == 2, body, n);
        } else if (h[0] == 6 && !draining && h[1] <= 4) {
            md_events_in++;
            int sub = h[1] == 0 || h[1] == 3 ? 1 : h[1];
            /* Beside DCI only once the modem accepted the session's mask; until then the events are DCI's. */
            if (sub <= SIMS && (md_only || md_events_on)) event_md_locked(sub, body, n);
        } else if (h[0] == 9) {            /* whether the modem accepted the session's event mask */
            md_events_on = h[1] != 0;
        } else if (h[0] == 2) {
            snprintf(md_state, sizeof md_state, "%.*s", n, (const char *)body);
            if (!strncmp(md_state, "on", 2)) md_on_ms = now_ms();
        } else if (h[0] == 4) {            /* session lost; the next one at once or after the usual wait */
            long now = now_ms();
            if (md_lost++ == 0 || now - md_started_ms > MD_STEADY_MS) md_wait_ms = 1000;
            else md_wait_ms = md_wait_ms < MD_RETRY_MS ? MD_RETRY_MS : md_wait_ms * 2 > MD_WAIT_MOST_MS ? MD_WAIT_MOST_MS : md_wait_ms * 2;
            md_tried_ms = now - MD_RETRY_MS + md_wait_ms;
        } else if (h[0] == 3 && n >= 4) {          /* [u32 the packet's length][its first bytes] */
            head_keep(md_heads, MD_HEADS, &md_heads_n, body + 4, n - 4);
            md_heads[(md_heads_n - 1) % MD_HEADS].len = (int)le32(body);
        } else if (h[0] == 8) {            /* packet kinds the session has seen, counted */
            md_kinds_heard_n = 0;
            for (int i = 0; i + MD_KIND_BYTES <= n && md_kinds_heard_n < MD_KINDS; i += MD_KIND_BYTES) {
                const uint8_t *e = body + i;
                md_kinds_heard[md_kinds_heard_n++] = (struct md_kind){ e[0], e[1], e[2], e[3], e[4], e[5], (uint16_t)le16(e + 6), le32(e + 8) };
            }
        } else if (h[0] == 7) {            /* no session could be had at all */
            md_refused = 1;
        }
        pthread_mutex_unlock(&lock);
    }
    close(rfd);
    pthread_mutex_lock(&md_ask_mx);
    if (md_ask_fd >= 0) close(md_ask_fd);
    md_ask_fd = -1;
    pthread_cond_broadcast(&md_ask_cv);
    pthread_mutex_unlock(&md_ask_mx);
    pthread_mutex_lock(&lock);
    pid_t child = md_pid;
    pthread_mutex_unlock(&lock);
    if (child > 0) waitpid(child, NULL, 0);
    pthread_mutex_lock(&lock);
    md_pid = 0;
    md_proc = -1;
    md_last_ms = 0;
    md_events_on = 0;
    if (!strncmp(md_state, "on", 2) || !strcmp(md_state, "starting")) snprintf(md_state, sizeof md_state, "off: the reader ended");
    pthread_mutex_unlock(&lock);
    return NULL;
}

/* Whether the child's session is on, so commands can go through it. */
static int md_session_on(void) {
    pthread_mutex_lock(&lock);
    int on = md_pid > 0 && !strncmp(md_state, "on", 2);
    pthread_mutex_unlock(&lock);
    return on;
}

/* Sends one command packet through the child's session; the answer goes into [rsp] (cut to [room]). Returns its
 * length, -1 when none came (the session is off because another app holds the modem, or the modem said nothing). */
static int md_cmd(const unsigned char *req, int n, unsigned char *rsp, int room) {
    pthread_mutex_lock(&lock);
    pid_t child = md_pid;
    int on = child > 0 && !strncmp(md_state, "on", 2);
    pthread_mutex_unlock(&lock);
    if (!on || n < 1 || n > MD_ASK_MOST) return -1;
    static uint8_t m[6 + MD_ASK_MOST];
    pthread_mutex_lock(&md_ask_mx);
    if (md_ask_fd < 0) {
        pthread_mutex_unlock(&md_ask_mx);
        return -1;
    }
    if (++md_ask_seq == 0) ++md_ask_seq;
    uint32_t mine = md_ask_waiting = md_ask_seq;
    md_ask_got = -1;
    m[0] = (uint8_t)n;
    m[1] = (uint8_t)(n >> 8);
    memcpy(m + 2, &mine, 4);
    memcpy(m + 6, req, (size_t)n);
    int sent = write(md_ask_fd, m, (size_t)(6 + n)) == 6 + n;   /* one write of at most PIPE_BUF: whole or not at all */
    if (sent) {
        md_asked_n_total++;
        kill(child, SIGWINCH);
    }
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += MD_ASK_MS / 1000;
    while (sent && md_ask_got < 0 && md_ask_fd >= 0)
        if (pthread_cond_timedwait(&md_ask_cv, &md_ask_mx, &until) != 0) break;
    int got = sent && md_ask_got > 0 ? md_ask_got : -1;
    if (got > room) got = room;
    if (got > 0) memcpy(rsp, md_ask_rsp, (size_t)got);
    md_ask_waiting = 0;
    pthread_mutex_unlock(&md_ask_mx);
    return got;
}

/* Starts the MD child for processor [proc], on the session md_find finds. */
static void md_start(int proc) {
    int p[2], c[2] = { -1, -1 };
    char path[160];
    int way = md_find(path, sizeof path);
    stream_share();                        /* before the fork: the child reads the raw stream's masks from it */
    pthread_mutex_lock(&lock);
    md_tried_ms = md_started_ms = now_ms();
    if (way == MD_NOWHERE) {
        snprintf(md_state, sizeof md_state, "off: no /dev/diag and no diag-router");
        pthread_mutex_unlock(&lock);
        return;
    }
    snprintf(md_dev, sizeof md_dev, "%s", way == MD_ROUTER ? "router" : path);
    if (pipe2(p, O_CLOEXEC) < 0) { snprintf(md_state, sizeof md_state, "off: pipe: %s", strerror(errno)); pthread_mutex_unlock(&lock); return; }
    /* The command pipe, when the session is the only way: neither end blocks (a hung child fails a command, not the
     * helper). */
    if (md_only && (pipe2(c, O_CLOEXEC | O_NONBLOCK) < 0)) {
        snprintf(md_state, sizeof md_state, "off: pipe: %s", strerror(errno));
        pthread_mutex_unlock(&lock);
        close(p[0]);
        close(p[1]);
        return;
    }
    /* no other thread is inside the lock at the fork (the child never takes it) */
    pid_t child = fork();
    if (child == 0) {
        close(p[0]);
        if (c[1] >= 0) close(c[1]);
        md_child(proc, p[1], c[0], way, path);
        _exit(0);
    }
    if (c[0] >= 0) close(c[0]);
    if (child < 0) {
        snprintf(md_state, sizeof md_state, "off: fork: %s", strerror(errno));
        pthread_mutex_unlock(&lock);
        close(p[0]);
        close(p[1]);
        if (c[1] >= 0) close(c[1]);
        return;
    }
    md_pid = child;
    md_proc = proc;
    md_events_on = 0;
    snprintf(md_state, sizeof md_state, "starting");
    pthread_mutex_unlock(&lock);
    close(p[1]);
    pthread_mutex_lock(&md_ask_mx);
    if (md_ask_fd >= 0) close(md_ask_fd);
    md_ask_fd = c[1];
    pthread_mutex_unlock(&md_ask_mx);
    pthread_t t;
    if (pthread_create(&t, NULL, md_reader, (void *)(intptr_t)p[0]) == 0) {
        pthread_detach(t);
    } else {
        kill(child, SIGTERM);
        waitpid(child, NULL, 0);
        close(p[0]);
        pthread_mutex_lock(&md_ask_mx);
        if (md_ask_fd >= 0) close(md_ask_fd);
        md_ask_fd = -1;
        pthread_mutex_unlock(&md_ask_mx);
        pthread_mutex_lock(&lock);
        md_pid = 0;
        md_proc = -1;
        snprintf(md_state, sizeof md_state, "off: no reader thread");
        pthread_mutex_unlock(&lock);
    }
}

/* Asks the child to stop (it switches the modem back) and waits for it, up to 3 s. */
static void md_finish(void) {
    pthread_mutex_lock(&lock);
    pid_t child = md_pid;
    pthread_mutex_unlock(&lock);
    if (child <= 0) return;
    kill(child, SIGTERM);
    for (int i = 0; i < 30; i++) {
        pthread_mutex_lock(&lock);
        int gone = md_pid == 0;
        pthread_mutex_unlock(&lock);
        if (gone) return;
        usleep(100 * 1000);
    }
}

#endif
