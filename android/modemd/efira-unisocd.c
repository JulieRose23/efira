/*
 * efira-unisocd — the Efira app's root helper for UNISOC / Spreadtrum modems. GPL-3.0, like the app.
 *
 *   efira-unisocd -uid <app uid> [-name <abstract socket name>] [-diag <node>] [-log <node>] [-tty <ring prefix>]
 *
 * Nodes: only those given, as the phone's vendor properties declare them (ro.vendor.modem.diag, .log, .tty); how they
 * are taken at start and how the log session runs is in unisoc_start.h.
 *   - DIAG (/dev/sdiag_*): HDLC 0x7E/0x7D without CRC; firmware version query (0x00/0x00), AT over DIAG (MSG_HEAD_T
 *     type 0x68 -> 0x9C). Kept open only when it is the AT path.
 *   - AT (/dev/stty_*<ring>): one ring of the prefix that nobody else holds.
 *   - Log node (/dev/slog_*): opened, and the modem's log output switched on with AT+ARMLOG=1 if it was off, only while
 *     the app polls the raw stream; put back as found when the polls stop, on {"diag","on":false} and at exit. SMP
 *     frames (12-byte header 7E 7E 7E 7E + checksum) go to stream_ring.h as they are.
 *
 * Abstract Unix socket JSON protocol (one line each way, SO_PEERCRED checked against -uid):
 *   {"cmd":"version"}                      -> {"ok":true,"version":"1","mode":"...","at":"...","diag":"...","log":"...","fw":"...","error":"..."}
 *   {"cmd":"state"}                        -> {"ok":true,"mode":"...","at":"...","diag":"...","log":"...","fw":"...","bytes":N,"rate":R,"age":ms,"frames":F,"error":"...","log_error":"..."}
 *   {"cmd":"at","line":"AT+SPENGMD=0,6,0"} -> {"ok":true,"reply":"...","final":"OK"} / {"ok":false,"error":"..."}
 *   {"cmd":"diag","since":N[,"all":true]}  -> stream_ring.h JSON line + B binary entries (kind 0x74 SMP frame, 0x75 raw bytes),
 *                                             or {"ok":false,"error":"..."} when the log session could not start (kept until
 *                                             {"diag","on":false}: no AT is sent again for it)
 *   {"cmd":"diag","on":false}              -> {"ok":true,"level":0}
 *   {"cmd":"quit"}                         -> {"ok":true}
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#include "stream_ring.h"
#include "unisoc_proto.h"
#include "unisoc_start.h"

#define VERSION "3"
#define DEFAULT_SOCK "efira_unisoc"
#define LOCK_FILE "/dev/efira-unisocd.lock"
/* Left while the modem's log output is on by the helper's doing; /dev is tmpfs, so a reboot clears it. */
#ifndef MARKER_FILE
#define MARKER_FILE "/dev/efira-unisocd.armlog"
#endif
#define IDLE_MS 20000
#define STREAM_IDLE_MS 20000
#define AT_TIMEOUT_MS 5000
/*
 * The start must fit RootHelper's 8 s before the socket is bound: scan of open files ~0.5 s, DIAG version query
 * 1.5 s, four rings 4 x 0.3 s, AT over DIAG 1 s, AT+CGMR 1 s, a left log output switched off 0.6 + 1 s; about 6.8 s at
 * worst.
 */
#define DIAG_TIMEOUT_MS 1500
#define RING_PROBE_MS 300
#define DIAG_AT_PROBE_MS 1000
#define CGMR_TIMEOUT_MS 1000
/*
 * One diag request that starts the log session: scan of open files ~0.5 s, a late reply read away 0.6 s, AT+ARMLOG?
 * 2 s, AT+ARMLOG=1 2 s, and after an unconfirmed =1 another 0.6 s read away and AT+ARMLOG=0 1 s; about 6.7 s at worst,
 * inside the app's 8 s socket timeout.
 */
#define ARMLOG_MS 2000
/*
 * AT+ARMLOG=0. At exit at most twice (the session's stop, then finish's restore), 2 x (0.6 + 1) s, inside the 9 s the
 * app waits before it kills the helper.
 */
#define ARMLOG_OFF_MS 1000
/*
 * A node whose exchange timed out may still answer it: before the next exchange on it, input is read until the node is
 * quiet this long, at most LATE_MAX_MS, so a late OK is not taken as the next line's reply.
 */
#define LATE_QUIET_MS 300
#define LATE_MAX_MS 600
#define LINE_BYTES (64 * 1024)
#define KIND_UNISOC_SMP 0x74
#define KIND_UNISOC_BYTES 0x75

static volatile sig_atomic_t quit = 0;

/* Set while the exit puts the log output back: AT exchanges then run to their own timeout despite [quit]. */
static int finishing = 0;

static int cancelled(void) {
    return quit && !finishing;
}

/* The node of the last exchange that timed out; -1 when none is pending. Exchanges run under at_mu, or before threads. */
static int late_fd = -1;

static void on_sig(int sig) {
    (void)sig;
    quit = 1;
}

static int64_t mono_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

/* ── Shared daemon state ── */

static pthread_mutex_t state_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t at_mu = PTHREAD_MUTEX_INITIALIZER;

static int at_fd = -1;
static int diag_fd = -1;
static int at_via_diag = 0;
/* The declared log node, opened only by the log session. */
static const char *declared_log = NULL;
static uint32_t diag_seq = 1;

static char at_path[128] = "";
static char diag_path[128] = "";
static char log_path[128] = "";
static char fw_version[256] = "";
static char last_error[512] = "";
/* Why the log session could not start; answered to every diag request until {"diag","on":false}. */
static char log_error[256] = "";

static unisoc_log_t log_session = { -1, 0, "" };
static pthread_t log_tid;
static int log_running = 0;
/* Tells the reader to leave its loop; the node is closed only after it has. */
static atomic_int log_stop = 0;

static uint64_t log_bytes = 0;
static uint64_t log_frames = 0;
static int64_t log_last_ms = 0;
static uint64_t rate_bytes_prev = 0;
static int64_t rate_ms_prev = 0;
static uint64_t log_rate_bps = 0;

static int stream_level = 0;
static int64_t stream_last_poll = 0;

/* ── Serial / device helpers ── */

static int open_tty_raw(const char *path) {
    int fd = open(path, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -1;
    struct termios tio;
    if (tcgetattr(fd, &tio) == 0) {
        cfmakeraw(&tio);
        tio.c_cflag |= (CLOCAL | CREAD);
        tio.c_cc[VMIN] = 0;
        tio.c_cc[VTIME] = 0;
        tcsetattr(fd, TCSANOW, &tio);
    }
    return fd;
}

static ssize_t write_all(int fd, const void *buf, size_t len, int timeout_ms) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0;
    int64_t deadline = mono_ms() + timeout_ms;
    while (sent < len && !cancelled()) {
        int64_t rem = deadline - mono_ms();
        if (rem <= 0) break;
        struct pollfd pfd = { .fd = fd, .events = POLLOUT };
        int r = poll(&pfd, 1, (int)(rem > 250 ? 250 : rem));
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (r == 0) continue;
        ssize_t w = write(fd, p + sent, len - sent);
        if (w < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) continue;
            return -1;
        }
        sent += (size_t)w;
    }
    return (ssize_t)sent;
}

/* Reads away what [fd] holds before a command: a timed-out exchange's late answer first ([late_fd]), then what is pending. */
static void drain_input(int fd) {
    uint8_t drain[512];
    if (fd == late_fd) {
        late_fd = -1;
        int64_t end = mono_ms() + LATE_MAX_MS;
        while (!cancelled()) {
            int64_t rem = end - mono_ms();
            if (rem <= 0) break;
            struct pollfd pfd = { .fd = fd, .events = POLLIN };
            int r = poll(&pfd, 1, (int)(rem < LATE_QUIET_MS ? rem : LATE_QUIET_MS));
            if (r < 0 && errno == EINTR) continue;
            if (r <= 0 || read(fd, drain, sizeof drain) <= 0) break;
        }
        /* Cut short by a signal: the exit's exchange on this node waits for the late answer instead. */
        if (cancelled()) late_fd = fd;
    }
    while (read(fd, drain, sizeof drain) > 0) {}
}

/* Exchanges one HDLC DIAG command on [fd] and waits up to [timeout_ms] for a matching response. */
static int diag_exchange(int fd, uint8_t req_type, const uint8_t *frame, size_t frame_len, uint8_t *rsp_out, size_t rsp_cap, int timeout_ms) {
    drain_input(fd);

    if (write_all(fd, frame, frame_len, 500) != (ssize_t)frame_len) return -1;

    uint8_t acc[8192];
    size_t acc_len = 0;
    int64_t deadline = mono_ms() + timeout_ms;
    while (!cancelled()) {
        int64_t rem = deadline - mono_ms();
        if (rem <= 0) break;
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int r = poll(&pfd, 1, (int)(rem > 100 ? 100 : rem));
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (r == 0) continue;
        if (acc_len >= sizeof acc) acc_len = 0;
        ssize_t n = read(fd, acc + acc_len, sizeof acc - acc_len);
        if (n <= 0) {
            if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) continue;
            return -1;
        }
        acc_len += (size_t)n;
        while (acc_len > 0) {
            size_t consumed = 0;
            int dec = unisoc_hdlc_extract(acc, acc_len, &consumed, rsp_out, rsp_cap);
            if (consumed > 0) {
                memmove(acc, acc + consumed, acc_len - consumed);
                acc_len -= consumed;
            } else {
                break;
            }
            if (dec > 0 && unisoc_diag_matches(req_type, rsp_out, (size_t)dec)) {
                return dec;
            }
        }
    }
    late_fd = fd;
    return -1;
}

/* Runs an AT command over a TTY fd. Returns 0 on final response received, -1 on error/timeout. */
static int tty_at_exchange(int fd, const char *line, char *reply, size_t reply_cap, char *final_out, size_t final_cap, int timeout_ms) {
    drain_input(fd);

    size_t slen = strlen(line);
    if (slen > 1024) return -1;
    char cmd[1030];
    memcpy(cmd, line, slen);
    if (slen == 0 || cmd[slen - 1] != '\r') cmd[slen++] = '\r';
    if (write_all(fd, cmd, slen, 500) != (ssize_t)slen) return -1;

    size_t got = 0;
    reply[0] = '\0';
    final_out[0] = '\0';
    int64_t deadline = mono_ms() + timeout_ms;
    while (!cancelled()) {
        int64_t rem = deadline - mono_ms();
        if (rem <= 0) break;
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int r = poll(&pfd, 1, (int)(rem > 100 ? 100 : rem));
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (r == 0) continue;
        if (got + 1 >= reply_cap) break;
        ssize_t n = read(fd, reply + got, reply_cap - 1 - got);
        if (n <= 0) {
            if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) continue;
            return -1;
        }
        got += (size_t)n;
        reply[got] = '\0';
        if (unisoc_at_is_final(reply, got, final_out, final_cap)) return 0;
    }
    late_fd = fd;
    return -1;
}

/* Runs an AT command over DIAG (type=0x68 -> 0x9C). */
static int diag_at_exchange(int fd, const char *line, char *reply, size_t reply_cap, char *final_out, size_t final_cap, int timeout_ms) {
    uint8_t frame[2200];
    int flen = unisoc_build_at_diag_cmd(diag_seq++, line, frame, sizeof frame);
    if (flen < 0) return -1;
    uint8_t rsp[8192];
    int rlen = diag_exchange(fd, UNISOC_DIAG_AT_REQ_TYPE, frame, (size_t)flen, rsp, sizeof rsp, timeout_ms);
    if (rlen < (int)UNISOC_MSG_HEAD_LEN) return -1;
    size_t body = (size_t)rlen - UNISOC_MSG_HEAD_LEN;
    if (body >= reply_cap) body = reply_cap - 1;
    memcpy(reply, rsp + UNISOC_MSG_HEAD_LEN, body);
    reply[body] = '\0';
    final_out[0] = '\0';
    if (!unisoc_at_is_final(reply, body, final_out, final_cap)) {
        snprintf(final_out, final_cap, "OK");
    }
    return 0;
}

static int run_at_locked(const char *line, char *reply, size_t reply_cap, char *final_out, size_t final_cap, int timeout_ms) {
    if (at_fd >= 0) {
        return tty_at_exchange(at_fd, line, reply, reply_cap, final_out, final_cap, timeout_ms);
    }
    if (at_via_diag && diag_fd >= 0) {
        return diag_at_exchange(diag_fd, line, reply, reply_cap, final_out, final_cap, timeout_ms);
    }
    return -1;
}

/* ── Start: the operations unisoc_discover runs on the phone ── */

static int op_exists(void *ctx, const char *path) {
    (void)ctx;
    struct stat st;
    return stat(path, &st) == 0 && S_ISCHR(st.st_mode);
}

static int op_held(void *ctx, const char *const *paths, size_t n, char (*comm)[UNISOC_COMM_CAP], int *held) {
    (void)ctx;
    return unisoc_held_by("/proc", "/dev/", (long)getpid(), paths, n, comm, held);
}

static int op_open_rw(void *ctx, const char *path) {
    (void)ctx;
    return open_tty_raw(path);
}

static void op_close(void *ctx, int fd) {
    (void)ctx;
    if (fd == late_fd) late_fd = -1;
    close(fd);
}

static int op_diag_version(void *ctx, int fd, char *fw, size_t cap) {
    (void)ctx;
    uint8_t cmd[64], rsp[2048];
    int clen = unisoc_build_ver_cmd(cmd, sizeof cmd);
    int rlen = clen > 0 ? diag_exchange(fd, UNISOC_DIAG_VER_TYPE, cmd, (size_t)clen, rsp, sizeof rsp, DIAG_TIMEOUT_MS) : -1;
    return rlen >= 9 && unisoc_parse_ver_rsp(rsp, (size_t)rlen, fw, cap) > 0;
}

static int op_tty_at(void *ctx, int fd) {
    (void)ctx;
    char reply[512], fin[64];
    return tty_at_exchange(fd, "AT", reply, sizeof reply, fin, sizeof fin, RING_PROBE_MS) == 0 && strcmp(fin, "OK") == 0;
}

static int op_diag_at(void *ctx, int fd) {
    (void)ctx;
    char reply[512], fin[64];
    return diag_at_exchange(fd, "AT", reply, sizeof reply, fin, sizeof fin, DIAG_AT_PROBE_MS) == 0;
}

static void op_cgmr(void *ctx, int fd, int via_diag, char *fw, size_t cap) {
    (void)ctx;
    char reply[512], fin[64];
    int rc = via_diag ? diag_at_exchange(fd, "AT+CGMR", reply, sizeof reply, fin, sizeof fin, CGMR_TIMEOUT_MS)
                      : tty_at_exchange(fd, "AT+CGMR", reply, sizeof reply, fin, sizeof fin, CGMR_TIMEOUT_MS);
    if (rc == 0 && strcmp(fin, "OK") == 0) unisoc_cgmr_version(reply, "AT+CGMR", fw, cap);
}

static int op_marked(void *ctx) {
    (void)ctx;
    return access(MARKER_FILE, F_OK) == 0;
}

static void op_mark(void *ctx, int set) {
    (void)ctx;
    if (!set) {
        unlink(MARKER_FILE);
        return;
    }
    int fd = open(MARKER_FILE, O_CREAT | O_WRONLY | O_CLOEXEC, 0600);
    if (fd >= 0) close(fd);
}

static void op_unmark(void *ctx) {
    op_mark(ctx, 0);
}

static int op_log_off(void *ctx, int fd, int via_diag) {
    (void)ctx;
    char reply[512], fin[64];
    int rc = via_diag ? diag_at_exchange(fd, "AT+ARMLOG=0", reply, sizeof reply, fin, sizeof fin, ARMLOG_OFF_MS)
                      : tty_at_exchange(fd, "AT+ARMLOG=0", reply, sizeof reply, fin, sizeof fin, ARMLOG_OFF_MS);
    return rc == 0 && strcmp(fin, "OK") == 0;
}

/* Returns 1 when the given nodes gave something to read; else [last_error] says why. */
static int discover_devices(const unisoc_declared_t *declared) {
    static const unisoc_ops_t ops = {
        NULL, op_exists, op_held, op_open_rw, op_close, op_diag_version, op_tty_at, op_diag_at, op_cgmr, op_marked,
        op_unmark, op_log_off,
    };
    unisoc_found_t found;
    int usable = unisoc_discover(&ops, declared, &found);
    diag_fd = found.diag_fd;
    at_fd = found.at_fd;
    at_via_diag = found.at_via_diag;
    declared_log = declared->log;
    snprintf(diag_path, sizeof diag_path, "%s", found.diag_path);
    snprintf(at_path, sizeof at_path, "%s", found.at_path);
    snprintf(fw_version, sizeof fw_version, "%s", found.fw);
    snprintf(last_error, sizeof last_error, "%s", usable ? "" : found.why);
    return usable;
}

/* ── SMP binary log reader thread ── */

static void *log_thread_fn(void *arg) {
    int fd = *(const int *)arg;
    uint8_t *buf = malloc(131072);
    if (!buf) return NULL;
    size_t used = 0;
    pthread_mutex_lock(&state_mu);
    rate_ms_prev = mono_ms();
    rate_bytes_prev = log_bytes;
    pthread_mutex_unlock(&state_mu);

    while (!quit && !atomic_load(&log_stop)) {
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int r = poll(&pfd, 1, 250);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }
        int64_t now = mono_ms();
        pthread_mutex_lock(&state_mu);
        if (now - rate_ms_prev >= 2000) {
            uint64_t db = log_bytes - rate_bytes_prev;
            int64_t dt = now - rate_ms_prev;
            log_rate_bps = dt > 0 ? (db * 1000u) / (uint64_t)dt : 0;
            rate_bytes_prev = log_bytes;
            rate_ms_prev = now;
        }
        pthread_mutex_unlock(&state_mu);

        if (r == 0) continue;
        if (used >= 131072) used = 0;
        ssize_t n = read(fd, buf + used, 131072 - used);
        if (n <= 0) {
            if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) continue;
            usleep(50000);
            continue;
        }
        pthread_mutex_lock(&state_mu);
        log_bytes += (uint64_t)n;
        log_last_ms = now;
        if (stream_level >= 2) {
            stream_keep(KIND_UNISOC_BYTES, 0, buf + used, (int)n);
        }
        pthread_mutex_unlock(&state_mu);

        used += (size_t)n;
        while (used >= UNISOC_SMP_HEAD_LEN) {
            size_t consumed = 0, fstart = 0, flen = 0;
            unisoc_smp_head_t h;
            int got = unisoc_smp_next(buf, used, &consumed, &fstart, &flen, &h);
            if (got == 1) {
                pthread_mutex_lock(&state_mu);
                log_frames++;
                if (stream_level == 1) {
                    stream_keep(KIND_UNISOC_SMP, 0, buf + fstart, (int)flen);
                }
                pthread_mutex_unlock(&state_mu);
            }
            if (consumed > 0) {
                memmove(buf, buf + consumed, used - consumed);
                used -= consumed;
            } else {
                break;
            }
        }
    }
    free(buf);
    return NULL;
}

/* ── Log session: the operations unisoc_log_start / unisoc_log_stop run on the phone ── */

static int log_op_held(void *ctx, const char *path, char *comm, size_t cap) {
    (void)ctx;
    const char *paths[1] = { path };
    char names[1][UNISOC_COMM_CAP];
    int held[1] = { 0 };
    unisoc_held_by("/proc", "/dev/", (long)getpid(), paths, 1, names, held);
    if (held[0]) snprintf(comm, cap, "%s", names[0]);
    return held[0];
}

static int log_op_open_read(void *ctx, const char *path) {
    (void)ctx;
    return open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
}

/* Each AT line of the session; AT+ARMLOG=0 gets the shorter timeout. */
static int log_op_at(void *ctx, const char *line, char *reply, size_t cap) {
    (void)ctx;
    char fin[64];
    pthread_mutex_lock(&at_mu);
    int rc = run_at_locked(line, reply, cap, fin, sizeof fin, strcmp(line, "AT+ARMLOG=0") == 0 ? ARMLOG_OFF_MS : ARMLOG_MS);
    pthread_mutex_unlock(&at_mu);
    return rc == 0 && strcmp(fin, "OK") == 0 ? 0 : -1;
}

static const unisoc_log_ops_t log_ops = { NULL, log_op_held, log_op_open_read, op_close, log_op_at, op_mark };

/* Starts the log session and its reader; 1 on success, else [log_error] says why (kept until the app lets go). */
static int log_begin(void) {
    if (log_running) return 1;
    if (log_error[0]) return 0;
    if (!declared_log) {
        snprintf(log_error, sizeof log_error, "no log node declared");
        return 0;
    }
    if (!unisoc_log_start(&log_ops, declared_log, &log_session)) {
        snprintf(log_error, sizeof log_error, "%s", log_session.why);
        return 0;
    }
    atomic_store(&log_stop, 0);
    if (pthread_create(&log_tid, NULL, log_thread_fn, &log_session.fd) != 0) {
        unisoc_log_stop(&log_ops, &log_session);
        snprintf(log_error, sizeof log_error, "no reader thread");
        return 0;
    }
    snprintf(log_path, sizeof log_path, "%s", declared_log);
    log_running = 1;
    return 1;
}

/* Stops the reader first, then puts the log output back and closes the node. */
static void log_end(void) {
    if (!log_running) return;
    atomic_store(&log_stop, 1);
    pthread_join(log_tid, NULL);
    unisoc_log_stop(&log_ops, &log_session);
    log_path[0] = '\0';
    log_running = 0;
}

/* The raw stream off: nothing kept, the log session ended, a failed start forgotten. */
static void stream_off(void) {
    pthread_mutex_lock(&state_mu);
    stream_level = 0;
    ring_on(0);
    pthread_mutex_unlock(&state_mu);
    log_end();
    log_error[0] = '\0';
}

/* The app stopped polling the raw stream for STREAM_IDLE_MS: the log session ends as on {"diag","on":false}. */
static void stream_idle_check(int64_t now) {
    pthread_mutex_lock(&state_mu);
    int stale = stream_level > 0 && now - stream_last_poll > STREAM_IDLE_MS;
    pthread_mutex_unlock(&state_mu);
    if (stale) stream_off();
}

/*
 * At exit, whatever ended the loop (quit, idle, a signal): the log output goes back as found before the AT path closes.
 * A marker left after the session (AT+ARMLOG=1 or =0 unconfirmed, a signal before =0 went out) is cleared as at the
 * start: by another process holding the log node, or by AT+ARMLOG=0 answered OK.
 */
static void finish(void) {
    finishing = 1;
    stream_off();
    if (!op_marked(NULL) || (at_fd < 0 && !at_via_diag)) return;
    char comm[UNISOC_COMM_CAP], reply[512];
    if ((declared_log && log_op_held(NULL, declared_log, comm, sizeof comm)) || log_op_at(NULL, "AT+ARMLOG=0", reply, sizeof reply) == 0) {
        op_unmark(NULL);
    }
}

/* ── Minimal JSON helpers ── */

static int json_get_string(const char *json, const char *key, char *out, size_t cap) {
    char pat[64];
    snprintf(pat, sizeof pat, "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return -1;
    p += strlen(pat);
    while (*p == ' ' || *p == ':' || *p == '\t') p++;
    if (*p != '"') return -1;
    p++;
    size_t dst = 0;
    while (*p && *p != '"' && dst + 1 < cap) {
        if (*p == '\\' && p[1]) {
            p++;
            switch (*p) {
                case 'n': out[dst++] = '\n'; break;
                case 'r': out[dst++] = '\r'; break;
                case 't': out[dst++] = '\t'; break;
                default:  out[dst++] = *p; break;
            }
            p++;
        } else {
            out[dst++] = *p++;
        }
    }
    out[dst] = '\0';
    return 0;
}

static int64_t json_get_i64(const char *json, const char *key, int64_t defval) {
    char pat[64];
    snprintf(pat, sizeof pat, "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return defval;
    p += strlen(pat);
    while (*p == ' ' || *p == ':' || *p == '\t') p++;
    char *end = NULL;
    long long v = strtoll(p, &end, 10);
    return (end != p) ? (int64_t)v : defval;
}

static int json_get_bool(const char *json, const char *key, int defval) {
    char pat[64];
    snprintf(pat, sizeof pat, "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return defval;
    p += strlen(pat);
    while (*p == ' ' || *p == ':' || *p == '\t') p++;
    if (strncmp(p, "true", 4) == 0) return 1;
    if (strncmp(p, "false", 5) == 0) return 0;
    return defval;
}

static size_t json_escape(const char *src, char *dst, size_t cap) {
    size_t pos = 0;
    for (const unsigned char *p = (const unsigned char *)src; *p && pos + 6 < cap; p++) {
        switch (*p) {
            case '"':  dst[pos++] = '\\'; dst[pos++] = '"'; break;
            case '\\': dst[pos++] = '\\'; dst[pos++] = '\\'; break;
            case '\n': dst[pos++] = '\\'; dst[pos++] = 'n'; break;
            case '\r': dst[pos++] = '\\'; dst[pos++] = 'r'; break;
            case '\t': dst[pos++] = '\\'; dst[pos++] = 't'; break;
            default:
                if (*p < 0x20) pos += (size_t)snprintf(dst + pos, cap - pos, "\\u%04x", *p);
                else dst[pos++] = (char)*p;
                break;
        }
    }
    dst[pos] = '\0';
    return pos;
}

static void send_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0;
    while (sent < len) {
        ssize_t w = send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (w < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (w == 0) break;
        sent += (size_t)w;
    }
}

static const char *mode_name(void) {
    if (at_via_diag) return log_running ? "diag-at+log" : "diag-at";
    if (at_fd >= 0) return log_running ? "at+log" : "at";
    return "none";
}

/* ── Client request handler ── */

static void handle_line(int cfd, const char *line) {
    char cmd[32] = "";
    if (json_get_string(line, "cmd", cmd, sizeof cmd) != 0) {
        const char *err = "{\"ok\":false,\"error\":\"missing cmd\"}\n";
        send_all(cfd, err, strlen(err));
        return;
    }

    if (strcmp(cmd, "version") == 0) {
        char e_at[256], e_diag[256], e_log[256], e_fw[512], e_err[512];
        json_escape(at_path, e_at, sizeof e_at);
        json_escape(diag_path, e_diag, sizeof e_diag);
        json_escape(log_path, e_log, sizeof e_log);
        json_escape(fw_version, e_fw, sizeof e_fw);
        json_escape(last_error, e_err, sizeof e_err);
        char out[2048];
        int n = snprintf(out, sizeof out,
            "{\"ok\":true,\"version\":\"%s\",\"mode\":\"%s\",\"at\":\"%s\",\"diag\":\"%s\",\"log\":\"%s\",\"fw\":\"%s\",\"error\":\"%s\"}\n",
            VERSION, mode_name(), e_at, e_diag, e_log, e_fw, e_err);
        if (n > 0) send_all(cfd, out, (size_t)n);
        return;
    }

    if (strcmp(cmd, "state") == 0) {
        pthread_mutex_lock(&state_mu);
        uint64_t bytes = log_bytes, frames = log_frames, rate = log_rate_bps;
        int64_t age = log_last_ms > 0 ? (mono_ms() - log_last_ms) : -1;
        pthread_mutex_unlock(&state_mu);

        char e_at[256], e_diag[256], e_log[256], e_fw[512], e_err[512], e_log_err[512];
        json_escape(at_path, e_at, sizeof e_at);
        json_escape(diag_path, e_diag, sizeof e_diag);
        json_escape(log_path, e_log, sizeof e_log);
        json_escape(fw_version, e_fw, sizeof e_fw);
        json_escape(last_error, e_err, sizeof e_err);
        json_escape(log_error, e_log_err, sizeof e_log_err);
        char out[2560];
        int n = snprintf(out, sizeof out,
            "{\"ok\":true,\"mode\":\"%s\",\"at\":\"%s\",\"diag\":\"%s\",\"log\":\"%s\",\"fw\":\"%s\","
            "\"bytes\":%llu,\"rate\":%llu,\"age\":%lld,\"frames\":%llu,\"error\":\"%s\",\"log_error\":\"%s\"}\n",
            mode_name(), e_at, e_diag, e_log, e_fw,
            (unsigned long long)bytes, (unsigned long long)rate, (long long)age,
            (unsigned long long)frames, e_err, e_log_err);
        if (n > 0) send_all(cfd, out, (size_t)n);
        return;
    }

    if (strcmp(cmd, "at") == 0) {
        char at_line[1024] = "";
        if (json_get_string(line, "line", at_line, sizeof at_line) != 0 || at_line[0] == '\0') {
            const char *err = "{\"ok\":false,\"error\":\"missing line\"}\n";
            send_all(cfd, err, strlen(err));
            return;
        }
        char reply[16384], fin[128];
        pthread_mutex_lock(&at_mu);
        int rc = run_at_locked(at_line, reply, sizeof reply, fin, sizeof fin, AT_TIMEOUT_MS);
        pthread_mutex_unlock(&at_mu);
        if (rc != 0) {
            const char *err = (at_fd < 0 && !at_via_diag)
                ? "{\"ok\":false,\"error\":\"no AT channel\"}\n"
                : "{\"ok\":false,\"error\":\"AT timeout or I/O error\"}\n";
            send_all(cfd, err, strlen(err));
            return;
        }
        char *esc_reply = malloc(sizeof reply * 2 + 16);
        char esc_fin[256];
        if (!esc_reply) {
            const char *err = "{\"ok\":false,\"error\":\"oom\"}\n";
            send_all(cfd, err, strlen(err));
            return;
        }
        json_escape(reply, esc_reply, sizeof reply * 2 + 16);
        json_escape(fin, esc_fin, sizeof esc_fin);
        size_t out_cap = strlen(esc_reply) + 512;
        char *out = malloc(out_cap);
        if (out) {
            int n = snprintf(out, out_cap, "{\"ok\":true,\"reply\":\"%s\",\"final\":\"%s\"}\n", esc_reply, esc_fin);
            if (n > 0) send_all(cfd, out, (size_t)n);
            free(out);
        }
        free(esc_reply);
        return;
    }

    if (strcmp(cmd, "diag") == 0) {
        int on = json_get_bool(line, "on", 1);
        if (!on) {
            stream_off();
            const char *ok = "{\"ok\":true,\"level\":0}\n";
            send_all(cfd, ok, strlen(ok));
            return;
        }
        if (!log_begin()) {
            char e_why[512], out[640];
            json_escape(log_error, e_why, sizeof e_why);
            int n = snprintf(out, sizeof out, "{\"ok\":false,\"error\":\"%s\"}\n", e_why);
            if (n > 0) send_all(cfd, out, (size_t)n);
            return;
        }
        uint32_t since = (uint32_t)json_get_i64(line, "since", 0);
        int all = json_get_bool(line, "all", 0);
        int level = all ? 2 : 1;
        char head[256];
        int hn = 0;
        uint8_t *bytes = NULL;
        size_t nbytes = 0;
        pthread_mutex_lock(&state_mu);
        stream_last_poll = mono_ms();
        stream_level = level;
        int ok = ring_on(1) && stream_answer(since, level, -1, head, sizeof head, &hn, &bytes, &nbytes) == 0;
        pthread_mutex_unlock(&state_mu);
        if (!ok) {
            const char *err = "{\"ok\":false,\"error\":\"stream oom\"}\n";
            send_all(cfd, err, strlen(err));
            return;
        }
        send_all(cfd, head, (size_t)hn);
        if (nbytes > 0 && bytes) send_all(cfd, bytes, nbytes);
        free(bytes);
        return;
    }

    if (strcmp(cmd, "quit") == 0) {
        const char *ok = "{\"ok\":true}\n";
        send_all(cfd, ok, strlen(ok));
        quit = 1;
        return;
    }

    const char *err = "{\"ok\":false,\"error\":\"unknown cmd\"}\n";
    send_all(cfd, err, strlen(err));
}

static int listen_abstract(const char *name) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    size_t nlen = strlen(name);
    if (nlen + 1 >= sizeof addr.sun_path) {
        close(fd);
        return -1;
    }
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, nlen);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nlen);
    if (bind(fd, (struct sockaddr *)&addr, alen) != 0 || listen(fd, 4) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

int main(int argc, char **argv) {
    uid_t allow_uid = (uid_t)-1;
    const char *sock_name = DEFAULT_SOCK;
    unisoc_declared_t declared = { NULL, NULL, NULL };
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "-uid") == 0 && i + 1 < argc) allow_uid = (uid_t)strtoul(argv[++i], NULL, 10);
        else if (strcmp(argv[i], "-name") == 0 && i + 1 < argc) sock_name = argv[++i];
        else if ((strcmp(argv[i], "-diag") == 0 || strcmp(argv[i], "-log") == 0 || strcmp(argv[i], "-tty") == 0) && i + 1 < argc) {
            int kind = argv[i][1] == 'd' ? UNISOC_NODE_DIAG : argv[i][1] == 'l' ? UNISOC_NODE_LOG : UNISOC_NODE_TTY;
            const char *path = argv[++i];
            if (!unisoc_declared_ok(path, kind)) {
                fprintf(stderr, "efira-unisocd: %s ignored: not a declared node name\n", argv[i - 1]);
                continue;
            }
            if (kind == UNISOC_NODE_DIAG) declared.diag = path;
            else if (kind == UNISOC_NODE_LOG) declared.log = path;
            else declared.tty = path;
        }
    }
    if (allow_uid == (uid_t)-1) {
        fprintf(stderr, "efira-unisocd: -uid required\n");
        return 2;
    }

    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);
    signal(SIGPIPE, SIG_IGN);

    int lock_fd = open(LOCK_FILE, O_CREAT | O_RDWR | O_CLOEXEC, 0600);
    if (lock_fd >= 0 && flock(lock_fd, LOCK_EX | LOCK_NB) != 0) {
        fprintf(stderr, "efira-unisocd: another instance holds lock\n");
        close(lock_fd);
        return 1;
    }

    if (!discover_devices(&declared)) {
        fprintf(stderr, "efira-unisocd: %s\n", last_error);
        if (lock_fd >= 0) close(lock_fd);
        return 1;
    }

    int srv = listen_abstract(sock_name);
    if (srv < 0) {
        fprintf(stderr, "efira-unisocd: bind @%s failed: %s\n", sock_name, strerror(errno));
        if (lock_fd >= 0) close(lock_fd);
        return 1;
    }

    int client_fd = -1;
    char *line_buf = malloc(LINE_BYTES);
    size_t line_used = 0;
    int64_t last_active = mono_ms();

    while (!quit && line_buf) {
        struct pollfd pfds[2];
        int nfds = 0;
        pfds[nfds].fd = srv;
        pfds[nfds].events = POLLIN;
        nfds++;
        if (client_fd >= 0) {
            pfds[nfds].fd = client_fd;
            pfds[nfds].events = POLLIN;
            nfds++;
        }
        int r = poll(pfds, (nfds_t)nfds, 500);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }
        int64_t now = mono_ms();
        if (now - last_active > IDLE_MS) break;
        stream_idle_check(now);

        if (r == 0) continue;

        if (pfds[0].revents & POLLIN) {
            int nfd = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
            if (nfd >= 0) {
                struct ucred cred;
                socklen_t clen = sizeof cred;
                if (getsockopt(nfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) == 0 && (cred.uid == allow_uid || cred.uid == 0)) {
                    if (client_fd >= 0) close(client_fd);
                    client_fd = nfd;
                    line_used = 0;
                    last_active = now;
                } else {
                    close(nfd);
                }
            }
        }

        if (client_fd >= 0 && nfds == 2 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = recv(client_fd, line_buf + line_used, LINE_BYTES - 1 - line_used, 0);
            if (n <= 0) {
                close(client_fd);
                client_fd = -1;
                line_used = 0;
            } else {
                line_used += (size_t)n;
                line_buf[line_used] = '\0';
                last_active = now;
                char *nl;
                while ((nl = strchr(line_buf, '\n')) != NULL) {
                    *nl = '\0';
                    handle_line(client_fd, line_buf);
                    size_t rest = line_used - (size_t)(nl - line_buf + 1);
                    memmove(line_buf, nl + 1, rest);
                    line_used = rest;
                    line_buf[line_used] = '\0';
                    if (quit) break;
                }
                if (line_used >= LINE_BYTES - 1) line_used = 0;
            }
        }
    }

    quit = 1;
    if (client_fd >= 0) close(client_fd);
    close(srv);
    free(line_buf);
    finish();
    if (at_fd >= 0) close(at_fd);
    if (diag_fd >= 0) close(diag_fd);
    if (lock_fd >= 0) close(lock_fd);
    return 0;
}
