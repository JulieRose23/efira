/*
 * second_modem_test.c: a 5G modem of its own beside the chip's (diag_second.h; a Snapdragon 855 with an X50): how it is
 * found, its session beside DCI over md_router_test.c's fake router, its masks, power cuts and logs, the two clocks,
 * its DCI client in the session's place. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/second_modem_test test/second_modem_test.c -lm -lpthread && /tmp/second_modem_test
 */
#define MD_ROUTER_PARTS
#include "md_router_test.c"

static int second_state_is(const char *prefix, int ms) {
    for (int t = 0; t <= ms; t += 10) {
        pthread_mutex_lock(&lock);
        const int yes = !strncmp(second_modem.state, prefix, strlen(prefix));
        pthread_mutex_unlock(&lock);
        if (yes) return 1;
        usleep(10 * 1000);
    }
    printf("     state: %s\n", second_modem.state);
    return 0;
}

/* A log of [code] with 8 bytes of payload, stamped [ms] by its modem's clock; returns its length. */
static int a_log(uint8_t *p, uint16_t code, long long ms) {
    memset(p, 0, 20);
    p[0] = 20;
    p[2] = (uint8_t)code;
    p[3] = (uint8_t)(code >> 8);
    const uint64_t time = (uint64_t)(ms * 4 / 5) << 16;
    for (int b = 0; b < 8; b++) p[4 + b] = (uint8_t)(time >> 8 * b);
    return 20;
}

/* The same log from the session, behind [sim]'s header (0: none). */
static void session_log(int sim, uint16_t code, long long ms) {
    uint8_t p[8 + 4 + 20] = { 0x98, 1 };
    p[4] = (uint8_t)sim;
    p[8] = 0x10;
    p[10] = (uint8_t)a_log(p + 12, code, ms);
    send_packet(sim ? p : p + 8, sim ? 32 : 24);
}

/* The signalling ring's count, and its newest entry's SIM and code. */
static uint32_t newest(int *sim, int *code) {
    pthread_mutex_lock(&lock);
    const uint32_t n = l3_seq;
    const struct l3 *e = n ? &l3_ring[(n - 1) % L3_RING] : NULL;
    *sim = e ? e->sim : 0;
    *code = e ? e->code : 0;
    pthread_mutex_unlock(&lock);
    return n;
}

/* A libdiag whose list says which processors have a modem. */
static int lib_has[2], lib_opened[2], lib_remote;
static int lib_init(void *v) { (void)v; return 1; }
static int lib_end(void) { return 1; }
static int lib_open(int *client, uint16_t *of, int processor, void *wake) { (void)of; (void)wake; *client = processor + 1; lib_opened[processor]++; return DCI_NO_ERROR; }
static int lib_close(int *client) { (void)client; return DCI_NO_ERROR; }
static int lib_calls(int c, void (*l)(unsigned char *, int), void (*e)(unsigned char *, int)) { (void)c; (void)l; (void)e; return DCI_NO_ERROR; }
static int lib_logs(int c, int on, uint16_t *codes, int n) { (void)c; (void)on; (void)codes; (void)n; return DCI_NO_ERROR; }
static int lib_list(int processor, uint16_t *mask) { *mask = lib_has[processor] > 0 ? DIAG_CON_MPSS : 0; return lib_has[processor] < 0 ? 1002 : DCI_NO_ERROR; }
static int lib_far(uint16_t *mask) { *mask = (uint16_t)lib_remote; return 1; }

/* Which clients stay open: 1 the chip's, 2 the external modem's; -1 where a second modem is not as [beside] says. */
static int opened(int soc, int external, int remote, int listed, int beside) {
    memset(&diag, 0, sizeof diag);
    diag.init = lib_init; diag.deinit = lib_end; diag.client_open = lib_open; diag.client_close = lib_close;
    diag.callbacks = lib_calls; diag.logs = lib_logs; diag.peripherals = lib_list; diag.remote = lib_far;
    sources[SOC].open = sources[EXTERNAL].open = 0;
    lib_has[0] = soc; lib_has[1] = external; lib_remote = remote; second_modem.on = listed;
    const int started = diag_start(), as_said = second_modem.on == beside;
    const int got = sources[SOC].open | sources[EXTERNAL].open << 1;
    second_modem.on = sources[SOC].open = sources[EXTERNAL].open = 0;
    memset(&diag, 0, sizeof diag);
    return started && as_said ? got : -1;
}

static void put_text(const char *path, const char *text) {
    FILE *f = fopen(path, "w");
    fputs(text, f);
    fclose(f);
}

int main(void) {
    int pair[2], sim, code;
    char dir[] = "/tmp/second_modemXXXXXX", at[128];
    assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, pair) == 0 && mkdtemp(dir));
    router = pair[0];
    test_router_fd = md_keep_fd = pair[1];
    setenv("EFIRA_DIAG_MD_DEVICE", "router", 1);
    pthread_t t;
    pthread_create(&t, NULL, router_main, NULL);

    /* Which phone has one. */
    esoc_dir = "/nowhere";
    check(!second_listed(), "no list of modems beside the chip: none");
    esoc_dir = dir;
    check(!second_listed(), "an empty list: none");
    snprintf(at, sizeof at, "%s/esoc0", dir);
    mkdir(at, 0700);
    snprintf(at, sizeof at, "%s/esoc0/esoc_name", dir);
    put_text(at, "SDX55M");
    check(!second_listed(), "an X55 is the phone's only modem: none");
    put_text(at, "SDX50M\n");
    check(second_listed() && !strcmp(second_modem.name, "SDX50M"), "an X50 is a second");
    unlink(at);
    snprintf(at, sizeof at, "%s/esoc0", dir);
    rmdir(at);
    rmdir(dir);

    check(opened(1, 0, 0, 0, 0) == 1, "a phone with the chip's modem alone: its client");
    check(opened(0, 1, 1, 0, 0) == 2, "with an external one alone: that one's");
    check(opened(-1, -1, 1, 0, 0) == 3, "a library that cannot say, a remote device: both, the first heard is read");
    check(opened(1, 1, 1, 1, 1) == 3 && opened(1, 1, 1, 0, 1) == 3, "a modem on both processors: both, listed by the kernel or not");
    check(opened(1, 0, 0, 1, 1) == 1 && opened(-1, -1, 1, 1, 1) == 1, "an X50 libdiag does not have: the chip's client, the X50 by its session");
    check(opened(0, 1, 1, 1, 1) == 3, "beside an X50 the chip's client stays, its modem not joined yet");

    /* Its session, while the modem is off and once it is on. */
    second_modem.on = 1;
    remote_mask = 0;
    second_start();
    check(second_state_is("waiting:", 3000), "the modem switched off: the session waits");
    second_finish();
    check(second_state_is("off: stopped", 100) && !switch_devices, "... and stopped so, it was never opened");
    second_start();
    check(second_state_is("waiting:", 3000) && masks_on == 0, "... no masks sent meanwhile");
    remote_mask = 1;
    check(second_state_is("on: processor 1", 4000) && switch_devices == 2, "switched on: the session on processor 1");
    check(mask_equips == 1 << 0xB && events_on == 0, "NR's log masks alone, no events");

    /* The chip's modem by DCI, one second behind this clock; the second one's logs five and a half. */
    uint8_t log[32];
    const long long zero = 1500000000000LL;
    for (int i = 0; i < 40; i++) {
        const long now = now_ms();
        soc_log(log, a_log(log, 0xB193, zero + now - 1000));
        session_log(0, 0xB821, zero + now - 5500);
        usleep(5 * 1000);
    }
    usleep(100 * 1000);
    uint32_t n = newest(&sim, &code);
    check(n == 40 && sim == 1 && code == 0xB821, "its NR signalling read, SIM 1's as nothing else is told");
    check(second_modem.shifted > 4400 && second_modem.shifted < 4600, "its clock set by the chip's");
    printf("     shift %ld ms\n", second_modem.shifted);
    uint8_t *kept = NULL;
    pthread_mutex_lock(&lock);
    const long heard = heard_ms = now_ms() - 60000;
    pthread_mutex_unlock(&lock);
    session_log(1, 0xB821, zero + now_ms() - 5500);
    usleep(100 * 1000);
    check(newest(&sim, &code) == n + 1 && heard_ms == heard, "it is no sign of life of the chip's modem");
    second_modem.sub = 2;                            /* mobile data on SIM 2 */
    session_log(1, 0xB821, zero + now_ms() - 5500);
    usleep(100 * 1000);
    newest(&sim, &code);
    check(sim == 2, "its logs are the SIM's with mobile data, whatever 1 it names");
    second_modem.sub = 1;
    session_log(2, 0xB821, zero + now_ms() - 5500);
    usleep(100 * 1000);
    n = newest(&sim, &code);
    check(sim == 2, "a log naming SIM 2 is SIM 2's");
    session_log(0, 0xB0C0, zero + now_ms() - 5500);
    session_log(0, 0xB0EC, zero + now_ms() - 5500);
    usleep(100 * 1000);
    check(newest(&sim, &code) == n && second_modem.left == 2, "nothing but NR is taken from it");

    /* Its DCI client: passed over while the session brings logs, read when it does not; never the readers' source. */
    sources[SOC].open = sources[EXTERNAL].open = 1;
    external_log(log, a_log(log, 0xB821, zero + now_ms() - 5500));
    check(newest(&sim, &code) == n && second_modem.logs_dci == 0, "its DCI logs passed over beside a live session");
    pthread_mutex_lock(&lock);
    second_modem.last_ms = now_ms() - MD_LIVE_MS - 1;
    pthread_mutex_unlock(&lock);
    external_log(log, a_log(log, 0xB821, zero + now_ms() - 5500));
    check(newest(&sim, &code) == n + 1 && second_modem.logs_dci == 1, "... and read without one");
    check(decode_src == SOC && commanded() == &sources[SOC], "the chip's modem stays the readers' and the commands'");

    /* The raw stream's level 2: the codes to the end of the range this modem has, the shared ranges left. */
    stream_set(2);
    check(wait_until(&ranges_asked, 1, 2000) && wait_until(&mask_items, 0x9E2, 2000) && mask_items == 0x9E2, "everything asked for: its own range's codes");
    printf("     %d codes\n", mask_items);
    check(stream_shared && stream_shared->last[0xB] == 0xFFF, "... the ranges the chip's session goes by untouched");
    stream_set(0);

    /* The phone switches the modem off and on again. */
    usleep(300 * 1000);
    int sent = masks_on;
    remote_mask = 0;
    check(second_state_is("waiting:", 4000), "switched off under the session: it waits");
    remote_mask = 1;
    check(wait_until(&masks_on, sent + 1, 4000) && second_state_is("on: processor 1", 1000), "back: the masks sent again");

    char json[600];
    second_json(json, sizeof json);
    printf("     %s\n", json);
    check(strstr(json, "\"md\":\"on: processor 1 over the router\"") && strstr(json, "\"sim\":1"), "the stats say how it is read");

    /* A chip that measures NR itself is no such phone. */
    n = newest(&sim, &code);
    soc_log(log, a_log(log, 0xB97F, zero + now_ms() - 1000));
    session_log(0, 0xB821, zero + now_ms() - 5500);
    usleep(100 * 1000);
    check(newest(&sim, &code) == n, "the chip's own NR measured: the second's logs are left");

    const int off = masks_off;
    second_finish();
    check(second_state_is("off", 100) && masks_off == off + 1 && asked_deinit > 0, "the session ends with its masks off");
    return failed;
}
