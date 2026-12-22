/* A 5G modem of its own beside the chip's: the first 5G phones, a Snapdragon 855 with an X50. The chip's modem has LTE,
 * NAS and everything older, the X50 NR alone; each has its own DIAG channel and its own clock. The chip's is read as on
 * any phone (diag_start, md_start); here the X50's NR logs are joined to it. Part of efira-diagd.c.
 *
 * Which phone has one: the kernel's list of modems beside the chip (esoc: "SDX50M"), or libdiag naming a modem on both
 * processors.
 * How it is read: in a memory-device session of its own on processor 1 (md_child in a second child process: the kernel
 * keeps a process's sessions apart from another's), beside the chip's DCI client or session; over DCI where libdiag has
 * that modem and the session brings nothing (busy, or not yet on). Its commands are none: EFS, NV and locks are the
 * chip's.
 * What is taken: NR logs alone (0xB800–0xBFFF), and none once the chip's own modem measures NR. They are the SIM's with
 * mobile data, which the app names ("data" in "stats"); a log that names SIM 2 is SIM 2's. */
#ifndef DIAG_SECOND_H
#define DIAG_SECOND_H

static void decode_locked(int sub, int tagged, const uint8_t *ptr, int len);

/* How far a modem's clock is behind this one's: the least its logs of late came after their own time (one takes up to
 * 0.2 s to get here, so the least is nearest the truth). It stands until logs come sooner still, or until all of the last
 * CLOCK_WINDOW_MS came later by over CLOCK_STEP_MS (the clock was set, or drifts while the modem searches). A log over
 * CLOCK_FAR_MS sooner counts after CLOCK_FAR_LOGS such in a row: single ones have a wrong time. */
#define CLOCK_WINDOW_MS 2000
#define CLOCK_STEP_MS 250
#define CLOCK_FAR_MS 1000
#define CLOCK_FAR_LOGS 8
struct modem_clock { int known, far; long long lag, least, before; long since; };
#define CLOCK_NONE INT64_MAX

/* A log's time in ms, by its modem's clock (its u64 counts 1.25 ms in the upper 48 bits). */
static long long log_time_ms(const uint8_t *log) { return (long long)(le_bytes(log + 4, 8) >> 16) * 5 / 4; }

/* A log of time [modem_ms] came at [now]. */
static void clock_heard(struct modem_clock *c, long now, long long modem_ms) {
    const long long lag = now - modem_ms;
    if (c->known && lag < c->lag - CLOCK_FAR_MS) {
        if (++c->far < CLOCK_FAR_LOGS) return;
        c->known = 0;
    }
    c->far = 0;
    if (!c->known) *c = (struct modem_clock){ .known = 1, .lag = lag, .least = CLOCK_NONE, .before = CLOCK_NONE, .since = now };
    if (now - c->since >= CLOCK_WINDOW_MS) {
        c->before = c->least;
        c->least = CLOCK_NONE;
        c->since = now;
    }
    if (lag < c->least) c->least = lag;
    const long long late = c->least < c->before ? c->least : c->before;
    if (lag < c->lag) c->lag = lag;
    else if (c->before != CLOCK_NONE && late > c->lag + CLOCK_STEP_MS) c->lag = late;
}

static struct {
    int on;                             /* the phone has one */
    char name[24];                      /* by the kernel; "" when only libdiag named it */
    int sub;                            /* the SIM its logs are: 1 or 2 */
    int decoding;                       /* one of its logs is being read (decode_locked) */
    int chip_nr;                        /* the chip's modem measures NR itself: this one's logs are left */
    struct modem_clock clock, chip;
    long shifted;                       /* ms last added to its logs' time */
    long logs_md, logs_dci, left;       /* logs read from the session and over DCI; those that were no NR */
    /* its memory-device session, as md_* for the main one */
    pid_t pid;
    long last_ms, tried_ms, started_ms, on_ms, kicked_ms, wait_ms, lost;
    char state[160];
} second_modem = { .sub = 1, .state = "off" };

static const char *esoc_dir = "/sys/bus/esoc/devices";

/* Whether the kernel lists an X50 beside the chip; its name goes to second_modem.name. EFIRA_DIAG_ESOC is another list, for
 * testing on a phone without one. */
static int second_listed(void) {
    const char *other = getenv("EFIRA_DIAG_ESOC");
    if (other) esoc_dir = other;
    DIR *d = opendir(esoc_dir);
    int found = 0;
    for (struct dirent *e; d && !found && (e = readdir(d)) != NULL;) {
        char path[300], name[24];
        if (e->d_name[0] == '.' || snprintf(path, sizeof path, "%s/%s/esoc_name", esoc_dir, e->d_name) >= (int)sizeof path) continue;
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        ssize_t n = fd < 0 ? -1 : read(fd, name, sizeof name - 1);
        if (fd >= 0) close(fd);
        if (n <= 0) continue;
        name[n] = 0;
        name[strcspn(name, "\n\"\\")] = 0;
        if (!strstr(name, "SDX50")) continue;
        snprintf(second_modem.name, sizeof second_modem.name, "%s", name);
        found = 1;
    }
    if (d) closedir(d);
    return found;
}

/* A log of the chip's modem, while this phone has a second: its clock, and whether it measures NR itself. */
static void second_beside(uint16_t code, const uint8_t *log) {
    if (!second_modem.on || second_modem.decoding) return;
    clock_heard(&second_modem.chip, now_ms(), log_time_ms(log));
    if (code == 0xB97F || code == 0xB887) second_modem.chip_nr = 1;
}

/* One log of the second modem ([u16 length][u16 code][u64 time], the payload); [named]: the SIM it names, 0 none. Its
 * time is set to the chip's clock. It says nothing of the chip's modem, so the watch for silence (quiet_due) and the
 * tags stay as they were. Called with the lock held. */
static void second_log_locked(int named, const uint8_t *log, int len) {
    static uint8_t own[65536];
    if (len < LOG_HEADER || len > (int)sizeof own) return;
    if (le16(log + 2) >> 11 != 0xB800 >> 11 || second_modem.chip_nr) {
        second_modem.left++;
        return;
    }
    memcpy(own, log, (size_t)len);
    const long now = now_ms();
    const long long ms = log_time_ms(log);
    clock_heard(&second_modem.clock, now, ms);
    if (second_modem.clock.known && second_modem.chip.known) {
        /* never later than it came: its clock may have been set, which one log does not tell */
        const long long lag = second_modem.clock.lag < now - ms ? second_modem.clock.lag : now - ms, by = lag - second_modem.chip.lag;
        const uint64_t time = le_bytes(log + 4, 8) + (uint64_t)(by * (1 << 18) / 5);
        for (int b = 0; b < 8; b++) own[4 + b] = (uint8_t)(time >> 8 * b);
        second_modem.shifted = (long)by;
    }
    const long heard = heard_ms;
    const int tags = tags_seen;
    second_modem.decoding = 1;
    decode_locked(named == 2 ? 2 : second_modem.sub, 1, own, len);
    second_modem.decoding = 0;
    heard_ms = heard;
    tags_seen = tags;
}

/* Whether its session brings logs now; its DCI logs are then passed over. */
static int second_live(void) { return second_modem.last_ms && now_ms() - second_modem.last_ms < MD_LIVE_MS; }

/* A log of its DCI client. While that brings logs and the session is on but silent, the session's child is told to look
 * whether another reader took its stream (as md_watch). Called with the lock held. */
static void second_from_dci(int named, const uint8_t *log, int len) {
    const long now = now_ms(), heard = second_modem.last_ms > second_modem.on_ms ? second_modem.last_ms : second_modem.on_ms;
    if (second_modem.pid > 0 && !strncmp(second_modem.state, "on", 2) && now - heard >= MD_QUIET_MS && now - second_modem.kicked_ms >= MD_KICK_MS) {
        second_modem.kicked_ms = now;
        kill(second_modem.pid, SIGUSR1);
    }
    if (second_live()) return;
    second_modem.logs_dci++;
    second_log_locked(named, log, len);
}

static void *second_reader(void *arg) {
    const int rfd = (int)(intptr_t)arg;
    static uint8_t body[65536];
    uint8_t h[4];
    while (read_full(rfd, h, 4) == 0) {
        const int n = h[2] | h[3] << 8;
        if (n > 0 && read_full(rfd, body, n) < 0) break;
        pthread_mutex_lock(&lock);
        if (h[0] == 1 && !draining) {
            second_modem.logs_md++;
            second_modem.last_ms = now_ms();
            second_log_locked(h[1] == 1 || h[1] == 2 ? h[1] : 0, body, n);
        } else if (h[0] == 2) {
            snprintf(second_modem.state, sizeof second_modem.state, "%.*s", n, (const char *)body);
            if (!strncmp(second_modem.state, "on", 2)) second_modem.on_ms = now_ms();
        } else if (h[0] == 4) {                 /* lost to another reader: the next one as for the main session */
            const long now = now_ms();
            if (second_modem.lost++ == 0 || now - second_modem.started_ms > MD_STEADY_MS) second_modem.wait_ms = 1000;
            else second_modem.wait_ms = second_modem.wait_ms < MD_RETRY_MS ? MD_RETRY_MS : second_modem.wait_ms * 2 > MD_WAIT_MOST_MS ? MD_WAIT_MOST_MS : second_modem.wait_ms * 2;
            second_modem.tried_ms = now - MD_RETRY_MS + second_modem.wait_ms;
        }
        pthread_mutex_unlock(&lock);
    }
    close(rfd);
    pthread_mutex_lock(&lock);
    const pid_t child = second_modem.pid;
    pthread_mutex_unlock(&lock);
    if (child > 0) waitpid(child, NULL, 0);
    pthread_mutex_lock(&lock);
    second_modem.pid = 0;
    second_modem.last_ms = 0;
    if (strncmp(second_modem.state, "off", 3) && strncmp(second_modem.state, "busy", 4)) snprintf(second_modem.state, sizeof second_modem.state, "off: the reader ended");
    pthread_mutex_unlock(&lock);
    return NULL;
}

/* Starts the session's child. */
static void second_start(void) {
    int p[2];
    char path[160];
    const int way = md_find(path, sizeof path);
    stream_share();                             /* before the fork, as in md_start */
    pthread_mutex_lock(&lock);
    second_modem.tried_ms = second_modem.started_ms = now_ms();
    if (way == MD_NOWHERE || pipe2(p, O_CLOEXEC) < 0) {
        snprintf(second_modem.state, sizeof second_modem.state, way == MD_NOWHERE ? "off: no /dev/diag and no diag-router" : "off: no pipe");
        pthread_mutex_unlock(&lock);
        return;
    }
    const pid_t child = fork();                 /* no other thread is inside the lock */
    if (child == 0) {
        close(p[0]);
        md_second = 1;
        md_child(DIAG_PROC_MDM, p[1], -1, way, path);
        _exit(0);
    }
    snprintf(second_modem.state, sizeof second_modem.state, child < 0 ? "off: no process" : "starting");
    second_modem.pid = child < 0 ? 0 : child;
    pthread_mutex_unlock(&lock);
    close(p[1]);
    pthread_t t;
    if (child > 0 && pthread_create(&t, NULL, second_reader, (void *)(intptr_t)p[0]) == 0) {
        pthread_detach(t);
        return;
    }
    close(p[0]);
    if (child < 0) return;
    kill(child, SIGTERM);
    waitpid(child, NULL, 0);
    pthread_mutex_lock(&lock);
    second_modem.pid = 0;
    snprintf(second_modem.state, sizeof second_modem.state, "off: no reader thread");
    pthread_mutex_unlock(&lock);
}

/* Every main-loop turn: a session that ended or was refused is tried again. */
static void second_turn(void) {
    if (!second_modem.on || !second_modem.started_ms) return;
    pthread_mutex_lock(&lock);
    const int due = !second_modem.pid && now_ms() - second_modem.tried_ms > MD_RETRY_MS;
    pthread_mutex_unlock(&lock);
    if (due) second_start();
}

/* Tells the session's child ([sig]: SIGUSR2, the raw stream's masks changed; SIGTERM). */
static void second_tell(int sig) {
    pthread_mutex_lock(&lock);
    const pid_t child = second_modem.pid;
    pthread_mutex_unlock(&lock);
    if (child > 0) kill(child, sig);
}

/* Ends the session, waiting up to 3 s for its child. */
static void second_finish(void) {
    second_modem.started_ms = 0;
    second_tell(SIGTERM);
    for (int i = 0; i < 30; i++) {
        pthread_mutex_lock(&lock);
        const int gone = !second_modem.pid;
        pthread_mutex_unlock(&lock);
        if (gone) return;
        usleep(100 * 1000);
    }
}

/* "nr_modem":{…}, for "stats" and "raws"; nothing on a phone without one. [md]: the session, [dci]: whether libdiag has a
 * client on it, [logs]: read from each and left as no NR, [shift]: ms its clock is behind the chip's. */
static int second_json(char *out, size_t cap) {
    if (!second_modem.on) return 0;
    const int n = snprintf(out, cap, "\"nr_modem\":{\"name\":\"%s\",\"sim\":%d,\"md\":\"%s\",\"dci\":%s,\"logs\":[%ld,%ld,%ld],\"shift\":%ld,\"lost\":%ld,\"chip_nr\":%s},",
                           second_modem.name, second_modem.sub, second_modem.state, sources[EXTERNAL].open ? "true" : "false", second_modem.logs_md, second_modem.logs_dci, second_modem.left,
                           second_modem.shifted, second_modem.lost, second_modem.chip_nr ? "true" : "false");
    return n < 0 || n >= (int)cap ? 0 : n;
}

#endif
