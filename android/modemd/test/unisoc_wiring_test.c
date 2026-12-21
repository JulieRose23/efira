/*
 * unisoc_wiring_test.c: efira-unisocd.c's log session as the helper runs it, against a fake AT ring (a socketpair
 * whose far end answers like the modem): the diag request switches the log output on, the exit puts it back even when
 * a signal set quit, polls that stop end the session, a failed start is answered from memory without sending AT again,
 * a reply later than its timeout is not taken for the next line's, and a signal during AT+ARMLOG=1 leaves the restore to
 * the exit. Runs on the computer (in
 * android/modemd):
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I test/host -I . -o /tmp/unisoc_wiring_test test/unisoc_wiring_test.c -lm -lpthread && /tmp/unisoc_wiring_test
 */
#include <sys/socket.h>
/* Bionic-only names. */
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid; unsigned uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
/* The marker in a temporary place. */
#define MARKER_FILE "/tmp/unisoc_wiring_test.armlog"
/* A small ring. */
#define STREAM_BYTES 65536u
#define STREAM_REPLY 4096u
/* No /proc here: nobody holds the log node. */
#include "unisoc_proto.h"
static int fake_held_by(const char *proc_root, const char *dev_root, long self, const char *const *paths, size_t n, char (*comm)[UNISOC_COMM_CAP], int *held) {
    (void)proc_root; (void)dev_root; (void)self; (void)paths;
    for (size_t i = 0; i < n; i++) { held[i] = 0; comm[i][0] = '\0'; }
    return 0;
}
#define unisoc_held_by fake_held_by
#define main helper_main
#include "../efira-unisocd.c"
#undef main
#undef unisoc_held_by

static int failed;
static void check(int ok, const char *what) { printf("%s %s\n", ok ? "ok  " : "FAIL", what); failed |= !ok; }

/* The modem's end of the ring: answers each AT line, and records every line it got. */
static int modem_fd = -1;
static const char *armlog_answer = "\r\n+ARMLOG: 0\r\n\r\nOK\r\n";
static char heard[2048];
static pthread_mutex_t heard_mu = PTHREAD_MUTEX_INITIALIZER;
static volatile int modem_quit = 0;
/* AT+SLOW is answered this late. */
static int slow_ms = 0;
/* AT+ARMLOG=1 brings a signal (quit) and then: 0 the usual OK, 1 no answer, 2 an OK 250 ms late. */
static int armlog_on_signal = 0;
/* AT+ARMLOG=0 goes unanswered. */
static int armlog_off_mute = 0;

static void *modem_fn(void *arg) {
    (void)arg;
    char line[256];
    size_t used = 0;
    while (!modem_quit) {
        struct pollfd p = { .fd = modem_fd, .events = POLLIN };
        if (poll(&p, 1, 50) <= 0) continue;
        char c;
        if (read(modem_fd, &c, 1) != 1) break;
        if (c != '\r') {
            if (used + 1 < sizeof line) line[used++] = c;
            continue;
        }
        line[used] = '\0';
        used = 0;
        pthread_mutex_lock(&heard_mu);
        snprintf(heard + strlen(heard), sizeof heard - strlen(heard), "%s|", line);
        pthread_mutex_unlock(&heard_mu);
        if (strcmp(line, "AT+SLOW") == 0) usleep((useconds_t)slow_ms * 1000);
        if (strcmp(line, "AT+ARMLOG=1") == 0 && armlog_on_signal) {
            quit = 1;
            if (armlog_on_signal == 1) continue;
            usleep(250000);
        }
        if (strcmp(line, "AT+ARMLOG=0") == 0 && armlog_off_mute) continue;
        const char *answer = strcmp(line, "AT+ARMLOG?") == 0 ? armlog_answer
            : strcmp(line, "AT+SPENGMD=0,6,0") == 0 ? "\r\n3,0-1650,0-431,0\r\nOK\r\n" : "\r\nOK\r\n";
        if (write(modem_fd, answer, strlen(answer)) < 0) break;
    }
    return NULL;
}

static void heard_now(char *out, size_t cap) {
    pthread_mutex_lock(&heard_mu);
    snprintf(out, cap, "%s", heard);
    heard[0] = '\0';
    pthread_mutex_unlock(&heard_mu);
}

/* One request through the helper's handler; its JSON line back. */
static void ask(const char *request, char *reply, size_t cap) {
    int sv[2];
    socketpair(AF_UNIX, SOCK_STREAM, 0, sv);
    handle_line(sv[0], request);
    close(sv[0]);
    size_t k = 0;
    char c;
    while (k + 1 < cap && read(sv[1], &c, 1) == 1 && c != '\n') reply[k++] = c;
    reply[k] = '\0';
    char rest[4096];
    while (read(sv[1], rest, sizeof rest) > 0) {}
    close(sv[1]);
}

int main(void) {
    int ring[2];
    socketpair(AF_UNIX, SOCK_STREAM, 0, ring);
    at_fd = ring[0];
    modem_fd = ring[1];
    fcntl(at_fd, F_SETFL, O_NONBLOCK);
    pthread_t modem;
    pthread_create(&modem, NULL, modem_fn, NULL);
    declared_log = "/dev/null";
    char reply[1024], got[2048];

    /* (a) The log output was off: asked, then switched on; the marker is set while it is on. */
    unlink(MARKER_FILE);
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    heard_now(got, sizeof got);
    check(strstr(reply, "\"ok\":true") != NULL, "diag answered from the stream");
    check(strcmp(got, "AT+ARMLOG?|AT+ARMLOG=1|") == 0, "AT+ARMLOG? then AT+ARMLOG=1 reach the modem");
    check(log_running && log_session.ours && access(MARKER_FILE, F_OK) == 0, "the session holds the log output, marked");
    ask("{\"cmd\":\"state\"}", reply, sizeof reply);
    check(strstr(reply, "\"mode\":\"at+log\"") != NULL && strstr(reply, "\"log\":\"/dev/null\"") != NULL, "state names the log session");
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    heard_now(got, sizeof got);
    check(got[0] == '\0', "a second poll sends no AT");

    /* (b) A signal ends the loop: the exit still writes AT+ARMLOG=0. */
    quit = 1;
    finish();
    heard_now(got, sizeof got);
    check(strcmp(got, "AT+ARMLOG=0|") == 0, "with quit set, the exit still writes AT+ARMLOG=0");
    check(!log_running && log_session.fd < 0 && access(MARKER_FILE, F_OK) != 0, "the log node is closed, the marker gone");
    quit = 0;
    finishing = 0;

    /* The output was already on: left on at the stop. */
    armlog_answer = "\r\n+ARMLOG: 1\r\n\r\nOK\r\n";
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    ask("{\"cmd\":\"diag\",\"on\":false}", reply, sizeof reply);
    heard_now(got, sizeof got);
    check(strcmp(got, "AT+ARMLOG?|") == 0, "a log output found on is left on");

    /* (c) A failed start is kept: later polls send nothing, until the app lets go. */
    armlog_answer = "\r\nERROR\r\n";
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    heard_now(got, sizeof got);
    check(strstr(reply, "\"ok\":false") != NULL && strstr(reply, "AT+ARMLOG?") != NULL, "the failure is answered");
    check(strcmp(got, "AT+ARMLOG?|") == 0, "one AT+ARMLOG? for the failed start");
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    heard_now(got, sizeof got);
    check(strstr(reply, "\"ok\":false") != NULL && got[0] == '\0', "the next poll gets the failure without AT");
    ask("{\"cmd\":\"state\"}", reply, sizeof reply);
    check(strstr(reply, "\"error\":\"\"") != NULL && strstr(reply, "\"log_error\":\"log output state unknown") != NULL, "state keeps the start's error apart");
    ask("{\"cmd\":\"diag\",\"on\":false}", reply, sizeof reply);
    armlog_answer = "\r\n+ARMLOG: 0\r\n\r\nOK\r\n";
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    heard_now(got, sizeof got);
    check(strstr(reply, "\"ok\":true") != NULL && strcmp(got, "AT+ARMLOG?|AT+ARMLOG=1|") == 0, "after the app let go, a new start");
    finish();
    heard_now(got, sizeof got);
    check(strcmp(got, "AT+ARMLOG=0|") == 0 && access(MARKER_FILE, F_OK) != 0, "put back, marker cleared");
    finishing = 0;

    /* (d) The app stops polling: after STREAM_IDLE_MS the session ends and the output goes back. */
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    heard_now(got, sizeof got);
    check(log_running && strcmp(got, "AT+ARMLOG?|AT+ARMLOG=1|") == 0, "a new session for the idle check");
    stream_idle_check(stream_last_poll + STREAM_IDLE_MS);
    heard_now(got, sizeof got);
    check(log_running && got[0] == '\0', "polled within STREAM_IDLE_MS: the session runs on");
    stream_idle_check(stream_last_poll + STREAM_IDLE_MS + 1);
    heard_now(got, sizeof got);
    check(!log_running && strcmp(got, "AT+ARMLOG=0|") == 0 && access(MARKER_FILE, F_OK) != 0, "polls stopped: AT+ARMLOG=0, marker cleared");

    /* (e) A reply later than its timeout is read away before the next line. */
    char at_reply[512], fin[64];
    slow_ms = 250;
    check(run_at_locked("AT+SLOW", at_reply, sizeof at_reply, fin, sizeof fin, 100) != 0, "the slow line times out");
    check(run_at_locked("AT+SPENGMD=0,6,0", at_reply, sizeof at_reply, fin, sizeof fin, 1000) == 0
              && strcmp(at_reply, "\r\n3,0-1650,0-431,0\r\nOK\r\n") == 0,
          "the next line gets its own reply, not the late OK");
    heard_now(got, sizeof got);
    check(strcmp(got, "AT+SLOW|AT+SPENGMD=0,6,0|") == 0, "each line went out once");

    /* (f) A signal during AT+ARMLOG=1: no session, nothing more sent; the exit sends AT+ARMLOG=0 and clears the marker. */
    unlink(MARKER_FILE);
    armlog_on_signal = 1;
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    heard_now(got, sizeof got);
    check(strstr(reply, "\"ok\":false") != NULL && !log_running && strcmp(got, "AT+ARMLOG?|AT+ARMLOG=1|") == 0, "the start gives up, AT+ARMLOG=0 not sent");
    check(access(MARKER_FILE, F_OK) == 0, "the marker stays");
    finish();
    heard_now(got, sizeof got);
    check(strcmp(got, "AT+ARMLOG=0|") == 0 && access(MARKER_FILE, F_OK) != 0, "the exit sends AT+ARMLOG=0, marker cleared");
    quit = 0;
    finishing = 0;

    /* (g) The same with =1's OK arriving after the signal and =0 unanswered: that OK is not taken for =0's. */
    armlog_on_signal = 2;
    armlog_off_mute = 1;
    ask("{\"cmd\":\"diag\",\"since\":0}", reply, sizeof reply);
    finish();
    heard_now(got, sizeof got);
    check(strcmp(got, "AT+ARMLOG?|AT+ARMLOG=1|AT+ARMLOG=0|") == 0 && access(MARKER_FILE, F_OK) == 0, "=0 unconfirmed: the marker stays");
    unlink(MARKER_FILE);
    armlog_on_signal = 0;
    armlog_off_mute = 0;
    quit = 0;
    finishing = 0;

    modem_quit = 1;
    pthread_join(modem, NULL);
    close(ring[0]);
    close(ring[1]);
    printf(failed ? "unisoc_wiring_test: FAILED\n" : "unisoc_wiring_test: all tests passed\n");
    return failed;
}
