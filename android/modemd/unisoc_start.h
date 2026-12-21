/*
 * How efira-unisocd takes the modem's nodes at start, and its log session (pure C over the operations below, so a host
 * test can record every open and write). GPL-3.0, like the app.
 *
 * The helper is given the nodes the phone's vendor properties declare (ro.vendor.modem.diag, .log, .tty) and opens
 * nothing else. Before anything is opened, every node another process holds is left alone. Then:
 *   1. the DIAG node gets the version query and nothing else; only a version reply confirms it as the modem's DIAG;
 *   2. AT\r goes to the free rings of the AT prefix from unisoc_at_candidates; the first to answer OK is kept;
 *   3. AT over DIAG only over a confirmed DIAG, when no ring answered; otherwise DIAG is closed again;
 *   4. AT+CGMR for the firmware only when DIAG gave none;
 *   5. a log output a killed helper left on (its marker is there) is switched off with AT+ARMLOG=0, unless another
 *      process holds the log node by now; the marker goes once the modem confirms, or at once in that case.
 * Usable means an AT path. Otherwise everything is closed again and [why] says what each node did. The log node is
 * opened only by unisoc_log_start, while the app records the raw stream.
 */
#ifndef UNISOC_START_H
#define UNISOC_START_H

#include <stdio.h>
#include <string.h>

#include "unisoc_proto.h"

typedef struct {
    void *ctx;
    /* A node to open: a character device on a phone. */
    int (*exists)(void *ctx, const char *path);
    /* unisoc_held_by over the given paths. */
    int (*held)(void *ctx, const char *const *paths, size_t n, char (*comm)[UNISOC_COMM_CAP], int *held);
    int (*open_rw)(void *ctx, const char *path);
    void (*close_fd)(void *ctx, int fd);
    /* Sends the version query; 1 when a non-empty version came back into [fw]. */
    int (*diag_version)(void *ctx, int fd, char *fw, size_t cap);
    /* Sends AT\r to a ring; 1 when it answered OK. */
    int (*tty_at)(void *ctx, int fd);
    /* Sends AT over DIAG; 1 when it answered. */
    int (*diag_at)(void *ctx, int fd);
    /* Sends AT+CGMR over the AT path; fills [fw] with the version line. */
    void (*cgmr)(void *ctx, int fd, int via_diag, char *fw, size_t cap);
    /* The marker a log session leaves while the log output is on by its doing: 1 when it is there. */
    int (*marked)(void *ctx);
    void (*unmark)(void *ctx);
    /* Sends AT+ARMLOG=0 over the AT path; 1 when it answered OK. */
    int (*log_off)(void *ctx, int fd, int via_diag);
} unisoc_ops_t;

typedef struct {
    /* Validated by unisoc_declared_ok, or NULL. */
    const char *diag;
    const char *log;
    const char *tty;
} unisoc_declared_t;

typedef struct {
    int diag_fd;
    int at_fd;
    int at_via_diag;
    char diag_path[UNISOC_NODE_MAX + 1];
    char at_path[UNISOC_NODE_MAX + 8];
    char fw[256];
    char why[512];
} unisoc_found_t;

static inline void unisoc_why(char *why, size_t cap, const char *path, const char *reason, const char *detail) {
    const char *name = strrchr(path, '/');
    name = name ? name + 1 : path;
    size_t used = strlen(why);
    if (used + 4 >= cap) return;
    snprintf(why + used, cap - used, "%s%s %s%s", used ? "; " : "", name, reason, detail ? detail : "");
}

/* Takes the usable nodes of [d] into [out]; returns 1 when the helper has an AT path, else 0 (all closed). */
static inline int unisoc_discover(const unisoc_ops_t *ops, const unisoc_declared_t *d, unisoc_found_t *out) {
    memset(out, 0, sizeof *out);
    out->diag_fd = out->at_fd = -1;

    /* Every candidate: DIAG, the log node (only asked whether another process holds it), then the rings. */
    char rings[4][UNISOC_NODE_MAX + 8];
    int ring_numbers[4];
    size_t ring_count = d->tty ? unisoc_at_candidates(ring_numbers, 4) : 0;
    const char *paths[6];
    size_t n = 0;
    size_t diag_at = 6, log_at = 6, ring_at = 0;
    if (d->diag) {
        diag_at = n;
        paths[n++] = d->diag;
    }
    if (d->log) {
        log_at = n;
        paths[n++] = d->log;
    }
    ring_at = n;
    for (size_t i = 0; i < ring_count; i++) {
        snprintf(rings[i], sizeof rings[i], "%s%d", d->tty, ring_numbers[i]);
        paths[n++] = rings[i];
    }
    int present[6] = { 0 };
    for (size_t i = 0; i < n; i++) present[i] = ops->exists(ops->ctx, paths[i]);
    char comm[6][UNISOC_COMM_CAP];
    int held[6] = { 0 };
    ops->held(ops->ctx, paths, n, comm, held);

    /* A node is ours to open when it exists and nobody else holds it. */
#define UNISOC_FREE(i) (present[i] && !held[i])
#define UNISOC_SKIPPED(i) unisoc_why(out->why, sizeof out->why, paths[i], present[i] ? "in use by " : "absent", present[i] ? comm[i] : NULL)

    int confirmed = 0;
    if (diag_at < n) {
        if (UNISOC_FREE(diag_at)) {
            int fd = ops->open_rw(ops->ctx, paths[diag_at]);
            if (fd < 0) {
                unisoc_why(out->why, sizeof out->why, paths[diag_at], "would not open", NULL);
            } else if (ops->diag_version(ops->ctx, fd, out->fw, sizeof out->fw) && out->fw[0]) {
                confirmed = 1;
                out->diag_fd = fd;
                snprintf(out->diag_path, sizeof out->diag_path, "%s", paths[diag_at]);
            } else {
                out->fw[0] = '\0';
                ops->close_fd(ops->ctx, fd);
                unisoc_why(out->why, sizeof out->why, paths[diag_at], "gave no version", NULL);
            }
        } else {
            UNISOC_SKIPPED(diag_at);
        }
    }

    int silent = 0;
    for (size_t i = ring_at; i < n && out->at_fd < 0; i++) {
        if (!UNISOC_FREE(i)) {
            if (present[i]) UNISOC_SKIPPED(i);
            continue;
        }
        int fd = ops->open_rw(ops->ctx, paths[i]);
        if (fd < 0) continue;
        if (ops->tty_at(ops->ctx, fd)) {
            out->at_fd = fd;
            snprintf(out->at_path, sizeof out->at_path, "%s", paths[i]);
        } else {
            ops->close_fd(ops->ctx, fd);
            silent++;
        }
    }
    if (out->at_fd < 0 && silent > 0) {
        char detail[16];
        snprintf(detail, sizeof detail, "%d", silent);
        unisoc_why(out->why, sizeof out->why, d->tty, "rings without an answer: ", detail);
    }
    if (out->at_fd < 0 && ring_count > 0) {
        int any = 0;
        for (size_t i = ring_at; i < n; i++) any |= present[i];
        if (!any) unisoc_why(out->why, sizeof out->why, d->tty, "has no ring 26-29", NULL);
    }

    if (out->at_fd < 0 && confirmed && ops->diag_at(ops->ctx, out->diag_fd)) {
        out->at_via_diag = 1;
        snprintf(out->at_path, sizeof out->at_path, "diag:%s", out->diag_path);
    }
    /* DIAG stays open only as the AT path: the vendor's own tools may want it. */
    if (!out->at_via_diag && out->diag_fd >= 0) {
        ops->close_fd(ops->ctx, out->diag_fd);
        out->diag_fd = -1;
    }

    int usable = out->at_fd >= 0 || out->at_via_diag;
    int at = out->at_via_diag ? out->diag_fd : out->at_fd;
    if (usable && out->fw[0] == '\0') ops->cgmr(ops->ctx, at, out->at_via_diag, out->fw, sizeof out->fw);

    if (usable && ops->marked(ops->ctx)) {
        /* Another process on the log node by now wants the output on: left as it is. */
        int taken = log_at < n && present[log_at] && held[log_at];
        if (taken || ops->log_off(ops->ctx, at, out->at_via_diag)) ops->unmark(ops->ctx);
    }

#undef UNISOC_FREE
#undef UNISOC_SKIPPED

    if (usable) return 1;
    if (out->diag_fd >= 0) ops->close_fd(ops->ctx, out->diag_fd);
    out->diag_fd = -1;
    if (!out->why[0]) snprintf(out->why, sizeof out->why, "no UNISOC node declared");
    return 0;
}

/* ── Log session: the log node open and the modem's log output on, only while the app records the raw stream ── */

typedef struct {
    void *ctx;
    /* 1 when another process holds [path]; its name goes to [comm]. */
    int (*held)(void *ctx, const char *path, char *comm, size_t cap);
    int (*open_read)(void *ctx, const char *path);
    void (*close_fd)(void *ctx, int fd);
    /* Sends one AT line over the AT path; 0 with the reply in [reply] when it ended in OK, else -1. */
    int (*at)(void *ctx, const char *line, char *reply, size_t cap);
    /* Sets (1) or clears (0) the marker that the log output is on by the helper's doing. */
    void (*mark)(void *ctx, int set);
} unisoc_log_ops_t;

typedef struct {
    int fd;
    /* The output was off and the session switched it on: the stop switches it off again. */
    int ours;
    char why[160];
} unisoc_log_t;

/*
 * Opens [path] and makes sure the modem's log output is on. The marker is set before AT+ARMLOG=1 goes out, so a helper
 * killed in between still leaves a trace for the next start. An AT+ARMLOG=1 without OK may still take effect (a late
 * reply, a signal during the wait): AT+ARMLOG=0 goes out at once (after a signal nothing goes out; the exit sends it),
 * and the marker stays, since an OK then may be the late answer to =1; the exit and the next start clear it as they
 * restore, which is harmless if the output is off. Returns 1, or 0 with [s->why] and nothing left open.
 */
static inline int unisoc_log_start(const unisoc_log_ops_t *ops, const char *path, unisoc_log_t *s) {
    memset(s, 0, sizeof *s);
    s->fd = -1;
    char comm[UNISOC_COMM_CAP] = "";
    if (ops->held(ops->ctx, path, comm, sizeof comm)) {
        unisoc_why(s->why, sizeof s->why, path, "in use by ", comm);
        return 0;
    }
    int fd = ops->open_read(ops->ctx, path);
    if (fd < 0) {
        unisoc_why(s->why, sizeof s->why, path, "would not open", NULL);
        return 0;
    }
    char reply[512];
    int state = ops->at(ops->ctx, "AT+ARMLOG?", reply, sizeof reply) == 0 ? unisoc_armlog_state(reply) : -1;
    if (state < 0) {
        ops->close_fd(ops->ctx, fd);
        snprintf(s->why, sizeof s->why, "log output state unknown (AT+ARMLOG?)");
        return 0;
    }
    if (state == 0) {
        ops->mark(ops->ctx, 1);
        if (ops->at(ops->ctx, "AT+ARMLOG=1", reply, sizeof reply) != 0) {
            ops->at(ops->ctx, "AT+ARMLOG=0", reply, sizeof reply);
            ops->close_fd(ops->ctx, fd);
            snprintf(s->why, sizeof s->why, "log output would not switch on (AT+ARMLOG=1)");
            return 0;
        }
        s->ours = 1;
    }
    s->fd = fd;
    return 1;
}

/*
 * Puts the log output back as the session found it and closes the node; the reader must have stopped. When the modem
 * does not confirm AT+ARMLOG=0, the marker stays for the next start.
 */
static inline void unisoc_log_stop(const unisoc_log_ops_t *ops, unisoc_log_t *s) {
    if (s->ours) {
        char reply[512];
        if (ops->at(ops->ctx, "AT+ARMLOG=0", reply, sizeof reply) == 0) ops->mark(ops->ctx, 0);
        s->ours = 0;
    }
    if (s->fd >= 0) ops->close_fd(ops->ctx, s->fd);
    s->fd = -1;
}

#endif
