/* ask <abstract socket> <json line> [seconds] — one request to a helper, its answer; a line of "-" is read from stdin
 * (one longer than an argument may be). GPL-3.0. */
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    memcpy(a.sun_path + 1, argv[1], strlen(argv[1]));
    struct timeval t = {argc > 3 ? atoi(argv[3]) : 3, 0};
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &t, sizeof t);
    if (connect(s, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(argv[1]))) < 0) { perror("connect"); return 1; }
    if (strcmp(argv[2], "-") == 0) {
        char chunk[65536];
        size_t got;
        while ((got = fread(chunk, 1, sizeof chunk, stdin)) > 0) {
            if (write(s, chunk, got) != (ssize_t)got) { perror("write"); return 1; }
        }
        if (write(s, "\n", 1) != 1) { perror("write"); return 1; }
    } else {
        dprintf(s, "%s\n", argv[2]);
    }
    char buf[65536];
    ssize_t n;
    while ((n = read(s, buf, sizeof buf)) > 0) {
        fwrite(buf, 1, (size_t)n, stdout);
        if (buf[n - 1] == '\n') return 0;
    }
    printf("(no answer)\n");
    return 1;
}
