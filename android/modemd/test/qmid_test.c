/*
 * qmid_test.c: the QMI helper (efira-qmid.c) against a fake modem: per-SIM clients across modem restarts, which
 * requests the helper lets through, indications and late answers. Runs on the computer:
 *   cc -Wall -DEFIRA_HOST_TEST -o /tmp/qmid_test android/modemd/test/qmid_test.c && /tmp/qmid_test
 */
#define EFIRA_HOST_TEST 1
#include "../efira-qmid.c"

/*
 * The fake modem: its service ports (0: down) and, per socket, the binding and queued replies. A NAS client answers
 * with the SIM it is bound to (SIM 1 if never bound); a restart drops all bindings. PDC answers a list (0x24) at once
 * and sends the result as an indication; a scan (NAS 0x21) is answered only when the test says so.
 */
#define FDS 64
#define QUEUE 8
static uint32_t nas_port = 71, pdc_port = 90;
static int64_t now = 1000000;
static int used[FDS], bound[FDS];
static uint8_t queue[FDS][QUEUE][64];
static int queue_n[FDS][QUEUE], queued[FDS];
static int binds, sent, sets, refuse_bind, no_effect, two_modems, silent_scan_fd = -1;
static uint8_t scan_header[HEADER];

static void push(int fd, const void *p, int n) {
    if (queued[fd] == QUEUE) return;
    memcpy(queue[fd][queued[fd]], p, (size_t)n);
    queue_n[fd][queued[fd]++] = n;
}

static void restart(uint32_t port) {
    nas_port = port;
    memset(bound, 0, sizeof bound);
}

int64_t modem_clock(void) { return now++; }

int modem_socket(void) {
    for (int i = 1; i < FDS; i++) {
        if (!used[i]) {
            used[i] = 1;
            bound[i] = 0;
            queued[i] = 0;
            return i;
        }
    }
    return -1;
}

int modem_close(int fd) {
    used[fd] = 0;
    if (fd == silent_scan_fd) silent_scan_fd = -1;
    return 0;
}

int modem_self(int fd, struct sockaddr_qrtr *self) {
    self->sq_family = AF_QIPCRTR;
    self->sq_node = 1;
    self->sq_port = (uint32_t)fd;
    return 0;
}

/* Queues a reply to [q]: the outcome, then the bytes of [more]. */
static void reply(int fd, const uint8_t *q, int kind, uint16_t error, const uint8_t *more, int more_n) {
    uint8_t r[64] = { (uint8_t)kind, q[1], q[2], q[3], q[4], 0, 0, OUTCOME, 4, 0, (uint8_t)(error ? 1 : 0), 0, (uint8_t)error, 0 };
    int n = 14;
    if (kind == KIND_INDICATION) n = HEADER; /* an indication carries no outcome */
    memcpy(r + n, more, (size_t)more_n);
    n += more_n;
    put16(r + 5, (uint16_t)(n - HEADER));
    push(fd, r, n);
}

ssize_t modem_send(int fd, const void *p, size_t n, const struct sockaddr_qrtr *to) {
    const uint8_t *q = p;
    if (to->sq_port == QRTR_PORT_CTRL) {
        const struct qrtr_ctrl_pkt *ask = p;
        struct qrtr_ctrl_pkt told;
        uint32_t port = ask->server.service == NAS ? nas_port : ask->server.service == PDC ? pdc_port : 0;
        memset(&told, 0, sizeof told);
        told.cmd = QRTR_TYPE_NEW_SERVER;
        if (port) {
            /* A second modem's server of the same service is listed first; its instance number is one higher. */
            if (two_modems) {
                told.server.service = ask->server.service;
                told.server.instance = 1 << 8 | 1;
                told.server.node = 3;
                told.server.port = 55;
                push(fd, &told, sizeof told);
            }
            told.server.service = ask->server.service;
            told.server.instance = 2; /* the phone's own, in a later version of the service */
            told.server.node = 0;
            told.server.port = port;
            push(fd, &told, sizeof told);
            memset(&told.server, 0, sizeof told.server);
        }
        push(fd, &told, sizeof told);
        return (ssize_t)n;
    }
    sent++;
    uint16_t message = le16(q + 3);
    if (to->sq_port == pdc_port && pdc_port) {
        static const uint8_t found[] = { 0x10, 1, 0, 7 };
        reply(fd, q, KIND_ANSWER, message == 0x0027 ? 3 : 0, NULL, 0);
        if (message == 0x0024) reply(fd, q, KIND_INDICATION, 0, found, sizeof found);
        return (ssize_t)n;
    }
    if (to->sq_port != nas_port || !nas_port) return (ssize_t)n; /* nobody there: no answer */
    if (message == 0x0045) {
        binds++;
        if (refuse_bind) reply(fd, q, KIND_ANSWER, 3, NULL, 0);
        else if (no_effect && bound[fd] == q[10] + 1) reply(fd, q, KIND_ANSWER, ERROR_NO_EFFECT, NULL, 0);
        else {
            bound[fd] = q[10] + 1;
            reply(fd, q, KIND_ANSWER, 0, NULL, 0);
        }
    } else if (message == 0x0021) {
        silent_scan_fd = fd;
        memcpy(scan_header, q, HEADER);
    } else {
        uint8_t which[] = { 0x10, 1, 0, (uint8_t)(bound[fd] ? bound[fd] : 1) };
        if (message == 0x0033) sets++;
        reply(fd, q, KIND_ANSWER, 0, which, sizeof which);
    }
    return (ssize_t)n;
}

ssize_t modem_recv(int fd, void *p, size_t n, int wait_ms) {
    (void)n;
    if (!queued[fd]) {
        now += wait_ms;
        return 0;
    }
    int k = queue_n[fd][0];
    memcpy(p, queue[fd][0], (size_t)k);
    queued[fd]--;
    memmove(queue[fd][0], queue[fd][1], sizeof queue[fd][0] * (QUEUE - 1));
    memmove(queue_n[fd], queue_n[fd] + 1, sizeof(int) * (QUEUE - 1));
    return k;
}

static int failures;
static Out said;

static void check(int ok, const char *what) {
    printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    if (!ok) failures++;
}

static const char *ask(const char *line) {
    said.len = 0;
    answer(line, &said);
    return said.text;
}

static void fresh(void) {
    for (int i = 0; i < CLIENTS; i++) clients[i].fd = -1;
    for (int i = 0; i < LATER; i++) later_drop(&later[i]);
    memset(used, 0, sizeof used);
    memset(queued, 0, sizeof queued);
    memset(bound, 0, sizeof bound);
    nas_port = 71;
    refuse_bind = no_effect = two_modems = 0;
    silent_scan_fd = -1;
}

/* One round on [sim]: returns the SIM answered for, 0 if nothing answered, -1 if the helper sent nothing. */
static int round_of(int sim) {
    char line[160];
    snprintf(line, sizeof line, "{\"cmd\":\"qmi\",\"svc\":3,\"chan\":%d,\"open\":[\"0045:0101000%d\"],\"renew\":5000,\"send\":[\"004d\",\"004f\"]}", sim, sim - 1);
    const char *text = ask(line);
    if (strstr(text, "\"ok\":false")) return -1;
    /* The second answer: its last byte is the SIM. */
    const char *second = strstr(text, "},{\"rx\":\"");
    if (!second) return 0;
    const char *end = strstr(second + 9, "\"");
    return end ? end[-1] - '0' : 0;
}

int main(void) {
    fresh();
    check(round_of(1) == 1 && round_of(2) == 2, "each SIM's client answers for its SIM");
    int before = binds;
    for (int i = 0; i < 4; i++) round_of(2);
    check(binds == before, "no binding a round while it is fresh");
    now += 6000;
    check(round_of(2) == 2 && binds == before + 1, "bound again after a while");

    fresh();
    round_of(1);
    round_of(2);
    restart(0);
    int wrong = 0;
    for (int i = 0; i < 6; i++) {
        if (round_of(2) > 0) wrong++;
        if (round_of(1) > 0) wrong++;
    }
    check(!wrong, "the modem down: nothing is read for either SIM");
    restart(71);
    check(round_of(2) == 2 && round_of(1) == 1, "back on its port: SIM 2 is SIM 2 at once");

    fresh();
    round_of(1);
    round_of(2);
    restart(0);
    round_of(2);
    restart(17);
    check(round_of(2) == 2 && round_of(1) == 1, "back on another port: new clients, each for its SIM");

    fresh();
    round_of(1);
    round_of(2);
    restart(17);
    int got = 0, rounds = 0, other = 0;
    while (rounds++ < 4 && got != 2) {
        got = round_of(2);
        if (got == 1) other++;
    }
    check(got == 2 && !other, "another port while nobody looked: never SIM 1's answers");

    fresh();
    round_of(1);
    round_of(2);
    restart(71); /* nobody asked meanwhile, and the port is the same */
    now += 6000;
    check(round_of(2) == 2, "a restart nobody saw: SIM 2 again once the binding is due");

    fresh();
    no_effect = 1;
    round_of(2);
    int kept = client_find(NAS, 2)->fd;
    now += 6000;
    check(round_of(2) == 2 && client_find(NAS, 2) && client_find(NAS, 2)->fd == kept, "«no effect» keeps the client");

    fresh();
    round_of(2);
    refuse_bind = 1;
    now += 6000;
    check(round_of(2) == -1 && !client_find(NAS, 2), "a binding the modem refuses: nothing is read");
    refuse_bind = 0;
    check(round_of(2) == 2, "and is tried again");

    fresh();
    restart(0);
    check(round_of(2) == -1, "a modem never reached is an error");

    fresh();
    int was = sent;
    sets = 0;
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":3,\"send\":[\"0033:110200ff00\",\"004d\"]}"), "[{\"err\":\"refused\"},{\"rx\":") && sets == 0 && sent == was + 1,
          "a change without «write» is not sent; the read beside it is");
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":3,\"write\":true,\"send\":[\"0033:110200ff00\"]}"), "[{\"rx\":") && sets == 1, "with «write» it goes out");
    was = sent;
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":3,\"send\":[\"00be:0204000100000000\"]}"), "[{\"err\":\"refused\"}]") != NULL, "a GSM cell is barred only with «write»");
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":3,\"write\":true,\"send\":[\"5555\"]}"), "[{\"err\":\"refused\"}]") && sent == was, "a message in neither list never goes out");
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":3,\"chan\":3,\"write\":true,\"open\":[\"0033:110200ff00\"],\"send\":[\"004d\"]}"), "\"ok\":false") && sent == was,
          "a change is not an opening message");
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":77,\"send\":[\"004d\"]}"), "no such service") != NULL, "a service the modem has not");
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":3,\"send\":[\"4d\"]}"), "bad request") && strstr(ask("{\"cmd\":\"qmi\",\"svc\":3,\"chan\":9,\"send\":[\"004d\"]}"), "bad request")
              && strstr(ask("{\"cmd\":\"qmi\",\"svc\":3,\"send\":[\"004d:abc\"]}"), "bad request") && strstr(ask("{\"cmd\":\"nothing\"}"), "unknown command"),
          "requests that are none");
    check(is_write(DMS, 0x002E) && !is_read(DMS, 0x002E) && is_read(DMS, 0x002D), "the operating mode: read freely, set only with «write»");
    {
        /* UIM's APDU message: slot 1 (TLV 0x01), the command (TLV 0x02: length, APDU), channel 2 (TLV 0x10). */
        const char *reads[] = {
            "01010001" "02070005008078000100" "10010002", /* GET IDENTITY, SUCI */
            "01010001" "02070005008078000200" "10010002", /* GET IDENTITY, SUCI 5G NSWO */
            "01010001" "020700050000C0000030" "10010002", /* GET RESPONSE */
        };
        const char *others[] = {
            "01010001" "02070005008078000300" "10010002",   /* GET IDENTITY in an unknown context */
            "01010001" "020800060000D6000001FF" "10010002", /* UPDATE BINARY */
            "01010001" "0209000700807800010100" "10010002", /* GET IDENTITY with data */
            "0101000110010002",                             /* no command */
            "0101000102",                                   /* cut short */
        };
        int reads_go = 1, others_stay = 1;
        for (size_t i = 0; i < sizeof reads / sizeof *reads; i++) {
            Send apdu = { UIM_APDU, reads[i], (int)strlen(reads[i]) / 2 };
            reads_go &= may_send(UIM, &apdu, 0);
        }
        for (size_t i = 0; i < sizeof others / sizeof *others; i++) {
            Send apdu = { UIM_APDU, others[i], (int)strlen(others[i]) / 2 };
            others_stay &= !may_send(UIM, &apdu, 1);
        }
        check(reads_go, "GET IDENTITY and GET RESPONSE go out through UIM's APDU message, even without «write»");
        check(others_stay, "any other card command does not, even with «write»");
        Send open = { 0x0042, "", 0 }, write_file = { 0x0022, "", 0 };
        check(may_send(UIM, &open, 0) && !may_send(UIM, &write_file, 1), "a channel opens as a read; a SIM file is never written");
    }
    check(!strcmp(ask("{\"cmd\":\"version\"}"), "{\"ok\":true,\"version\":\"" VERSION "\"}\n"), "its version");

    fresh();
    const char *listed = ask("{\"cmd\":\"qmi\",\"svc\":36,\"ind\":2000,\"send\":[\"0024:1104000100000010040001000000\",\"0022\"]}");
    check(strstr(listed, "\"ind\":\"04010024000400100100" "07\"") != NULL, "an indication comes with its answer");
    check(strstr(strstr(listed, "},{"), "\"ind\"") == NULL, "and none is made up where the modem sent none");
    /* An indication arriving after its request timed out is not taken for the next request's. */
    Client *pdc = client_find(PDC, 0);
    uint8_t stale[] = { KIND_INDICATION, 9, 0, 0x24, 0, 4, 0, 0x10, 1, 0, 9 };
    push(pdc->fd, stale, sizeof stale);
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":36,\"ind\":2000,\"send\":[\"0024\"]}"), "100100" "07\"") != NULL, "a stale indication is not taken for a new one");

    /* A refused request sends no indication, so none is waited for. */
    int64_t before_refusal = now;
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":36,\"write\":true,\"ind\":8000,\"send\":[\"0027\"]}"), "\"rx\":") && now - before_refusal < 1000, "no indication is waited for after a refusal");
    check(client_find(PDC, 0) != NULL && strstr(ask("{\"cmd\":\"close\",\"svc\":36}"), "\"ok\":true") && !client_find(PDC, 0), "a client is closed when asked");
    check(strstr(ask("{\"cmd\":\"qmi\",\"svc\":36,\"close\":true,\"send\":[\"0022\"]}"), "\"rx\":") && !client_find(PDC, 0), "and after the request that says so");

    fresh();
    two_modems = 1;
    check(round_of(2) == 2 && client_find(NAS, 2)->where.sq_port == 71 && client_find(NAS, 2)->where.sq_node == 0, "of two modems' services the phone's own is taken");

    fresh();
    const char *started = ask("{\"cmd\":\"later\",\"svc\":3,\"open\":[\"0045:01010001\"],\"send\":\"0021:1001000f\",\"write\":true,\"ms\":300000}");
    check(strstr(started, "\"id\":") != NULL && silent_scan_fd > 0 && bound[silent_scan_fd] == 2, "a late answer is waited for on a client of its own, bound as asked");
    char taken[64];
    snprintf(taken, sizeof taken, "{\"cmd\":\"taken\",\"id\":%d}", later_ids);
    check(strstr(ask(taken), "\"state\":\"waiting\"") != NULL && round_of(1) == 1, "waiting; other requests are answered meanwhile");
    uint8_t found[] = { 0x10, 2, 0, 0xAB, 0xCD };
    reply(silent_scan_fd, scan_header, KIND_ANSWER, 0, found, sizeof found);
    check(strstr(ask(taken), "\"state\":\"done\"") && strstr(said.text, "abcd\""), "done, with the answer");
    check(strstr(ask(taken), "\"state\":\"gone\"") != NULL, "handed over once");
    ask("{\"cmd\":\"later\",\"svc\":3,\"send\":\"0021\",\"write\":true,\"ms\":5000}");
    snprintf(taken, sizeof taken, "{\"cmd\":\"taken\",\"id\":%d}", later_ids);
    now += 6000;
    check(strstr(ask(taken), "\"state\":\"timeout\"") != NULL && silent_scan_fd == -1, "no answer in its time: given up, the client closed");
    ask("{\"cmd\":\"later\",\"svc\":3,\"send\":\"0021\",\"write\":true}");
    char drop[64];
    snprintf(drop, sizeof drop, "{\"cmd\":\"drop\",\"id\":%d}", later_ids);
    snprintf(taken, sizeof taken, "{\"cmd\":\"taken\",\"id\":%d}", later_ids);
    check(silent_scan_fd > 0 && strstr(ask(drop), "\"ok\":true") && silent_scan_fd == -1 && strstr(ask(taken), "gone"), "dropped: its client is closed");
    check(strstr(ask("{\"cmd\":\"later\",\"svc\":3,\"send\":\"0021\"}"), "refused") != NULL, "a scan is a change: not without «write»");

    printf(failures ? "%d FAILED\n" : "all passed\n", failures);
    return failures != 0;
}
