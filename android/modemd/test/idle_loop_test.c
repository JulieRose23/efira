/*
 * idle_loop_test.c: with nothing to do the Shannon helper sleeps in poll(). Started with stdin from /dev/null, which is
 * always readable, it must not wait on descriptor 0 (with the SIP capture closed that would take a whole
 * core); nor may a modem port that reports only an error keep its loop turning. Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/idle_loop_test android/modemd/test/idle_loop_test.c && /tmp/idle_loop_test
 */
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif

static int port[2], polls, on_stdin, port_error;
static int slept_ms;
static void stop_helper(void);

static int test_poll(struct pollfd *p, nfds_t n, int ms) {
    for (nfds_t i = 0; i < n; i++) {
        p[i].revents = 0;
        if (p[i].fd == 0) on_stdin++;
        if (port_error && p[i].fd == port[0]) p[i].revents = POLLHUP;
    }
    if (++polls >= 20) stop_helper();
    if (!port_error) slept_ms += ms;
    return port_error;
}
static int test_usleep(unsigned us) { if (us >= 50000) slept_ms += us / 1000; return 0; }
static int test_open(const char *path, int flags, ...) { return strstr(path, "umts_dm0") ? port[0] : -1; }
#define poll test_poll
#define usleep test_usleep
#define open test_open
#define stat(path, st) ((st)->st_mode = strstr(path, "umts_dm0") ? S_IFCHR : 0, 0)
#define bind(a, b, c) 0
#define listen(a, b) 0
#define main helper_main
#include "../efira-sdmd.c"
#undef main
#undef open

static void stop_helper(void) { quit = 1; }

static int run(int error) {
    char *args[] = {"efira-sdmd", "-uid", "10000"};
    polls = on_stdin = slept_ms = quit = 0;
    port_error = error;
    helper_main(3, args);
    return slept_ms;
}

int main(void) {
    int null = open("/dev/null", O_RDONLY), failures = 0;
    dup2(null, 0);
    if (pipe(port) != 0) return 2;
    int idle = run(0);
    if (on_stdin) { failures++; printf("FAIL: polls stdin (%d of %d)\n", on_stdin, polls); }
    if (idle < 20 * 400) { failures++; printf("FAIL: %d polls ask to sleep %d ms in all\n", polls, idle); }
    if (pipe(port) != 0) return 2;     /* the helper closed its end */
    int broken = run(1);
    if (broken < 19 * DM_ERROR_MS) { failures++; printf("FAIL: a port in error: %d polls in %d ms\n", polls, broken); }
    printf(failures ? "%d failures\n" : "idle loop: ok\n", failures);
    return failures != 0;
}
