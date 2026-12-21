/*
 * hspa_power_test.c: tests the Shannon helper on real records:
 *  - select_groups() subscribes to WCDMA 0x04:0x00 (power control SIR fallback);
 *  - WCDMA 0x04:0x13 accumulates UL & DL TPC commands per SIM into 0x83 15 (including trimmed DL=0 records and quiet stop);
 *  - LTE 0x02:0x51 (RRC Status Variable) is stored via keep_item() (not only keep_msg()) for both 1-byte and 2-byte layouts.
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I android/modemd/test/host -o /tmp/hspa_power_test android/modemd/test/hspa_power_test.c && /tmp/hspa_power_test
 */
#include <sys/socket.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#define main helper_main
#include "../efira-sdmd.c"
#undef main

static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

static const Item *find_item(int radio, int group, int command) {
    int key = (radio << 16) | (group << 8) | command;
    for (int i = 0; i < item_count; i++) if (items[i].key == key) return &items[i];
    return NULL;
}

static uint32_t item_u32(const Item *it, int off) {
    uint8_t w[4] = {0};
    for (int i = 0; i < 4; i++) if (off + i < it->len) w[i] = it->data[off + i];
    return rd32(w);
}

static void feed_pkt(int radio, int group, int command, const uint8_t *body, int len) {
    uint8_t pkt[64] = {0x7f};
    int len1 = len + 14;
    pkt[1] = (uint8_t)(len1 & 0xff);
    pkt[2] = (uint8_t)(len1 >> 8);
    pkt[4] = (uint8_t)((len1 - 3) & 0xff);
    pkt[5] = (uint8_t)((len1 - 3) >> 8);
    pkt[8] = 0xa1;
    pkt[9] = (uint8_t)((radio << 5) | (group & 0x1f));
    pkt[10] = (uint8_t)command;
    memcpy(pkt + 15, body, (size_t)len);
    pkt[15 + len] = 0x7e;
    packet(pkt, len + 16);
}

int main(void) {
    /* 1. select_groups() subscribes to WCDMA 0x04:0x00 on control 0x40. */
    int fds[2];
    CHECK(pipe(fds) == 0, "pipe failed");
    dm = fds[1];
    stream_level = 0;
    select_groups();
    close(fds[1]);

    uint8_t buf[8192];
    int total = 0;
    for (;;) {
        ssize_t r = read(fds[0], buf + total, sizeof buf - total);
        if (r <= 0) break;
        total += (int)r;
    }
    close(fds[0]);

    int found_00 = 0;
    for (int i = 0; i + 16 < total;) {
        if (buf[i] != 0x7f) { i++; continue; }
        int len1 = buf[i + 1] | (buf[i + 2] << 8);
        if (len1 < 13 || i + len1 + 2 > total || buf[i + 1 + len1] != 0x7e) { i++; continue; }
        if (buf[i + 8] == 0xa0 && buf[i + 9] == 0x00 && buf[i + 10] == 0x40) {
            int n = len1 - 14;
            const uint8_t *p = buf + i + 15;
            if (n > 1 && p[0] * 2 + 1 == n) {
                for (int k = 0; k < p[0]; k++) {
                    if (p[1 + 2 * k] == 0x00 && p[2 + 2 * k] == 1) found_00 = 1;
                }
            }
        }
        i += len1 + 2;
    }
    CHECK(found_00, "select_groups() did not select WCDMA 0x00 on control 0x40");

    /* 2. WCDMA 0x04:0x13 per-second accumulation into 0x83 15 across real records (including trimmed DL=0). */
    item_count = 0;
    sched_started = 1000;
    /* Real 12-byte 0x04:0x13: ul=0x7fff (15 bits), dl=0x37777775 (15 non-zero 2-bit slots). */
    const uint8_t tpc_hi[12] = {0xff, 0x7f, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x75, 0x77, 0x77, 0x37};
    /* Real 12-byte 0x04:0x13: ul=0x0810 (2 bits), dl=0x37777775 (15 non-zero 2-bit slots). */
    const uint8_t tpc_lo[12] = {0x10, 0x08, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x75, 0x77, 0x77, 0x37};
    /* Real 0x04:0x13 with all-zero DL commands (trimmed to 7 bytes): ul=0x0003 (2 bits), dl=0 (0 slots). */
    const uint8_t tpc_dl0[7] = {0x03, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01};
    feed_pkt(1, 0x04, 0x13, tpc_hi, sizeof tpc_hi);
    feed_pkt(1, 0x04, 0x13, tpc_lo, sizeof tpc_lo);
    feed_pkt(1, 0x04, 0x13, tpc_dl0, sizeof tpc_dl0);
    sched_turn(2000);

    const Item *it15 = find_item(1, 0x83, 15);
    CHECK(it15 != NULL, "missing 0x83 15 after WCDMA 0x04:0x13 records");
    if (it15) {
        CHECK(item_u32(it15, 0) == 1000, "span %u != 1000", item_u32(it15, 0));
        CHECK(item_u32(it15, 4) == 3, "records %u != 3", item_u32(it15, 4));
        CHECK(item_u32(it15, 8) == 19, "ul_bits %u != 19", item_u32(it15, 8));
        CHECK(item_u32(it15, 12) == 30, "dl_cmds %u != 30", item_u32(it15, 12));
    }
    CHECK(find_item(2, 0x83, 15) == NULL, "unseen radio 2 emitted 0x83 15");

    /* Quiet flush: next second emits records=0 so the app clears; stops emitting after 4 quiet turns. */
    sched_turn(3000);
    it15 = find_item(1, 0x83, 15);
    CHECK(it15 != NULL && item_u32(it15, 4) == 0 && item_u32(it15, 8) == 0 && item_u32(it15, 12) == 0,
          "quiet flush did not zero 0x83 15");
    sched_turn(4000);
    sched_turn(5000);
    sched_turn(6000);
    /* After 4 quiet turns (quiet == 4 > 3), item_count reset verifies 0x83 15 is no longer re-emitted. */
    item_count = 0;
    sched_turn(7000);
    CHECK(find_item(1, 0x83, 15) == NULL, "0x83 15 kept emitting past quiet stop");

    /* 3. LTE 0x02:0x51 (RRC Status Variable) kept via keep_item() for 1-byte and 2-byte real payloads. */
    item_count = 0;
    const uint8_t rrc1_idle[1] = {0x00};
    feed_pkt(1, 0x02, 0x51, rrc1_idle, sizeof rrc1_idle);
    const Item *rrc = find_item(1, 0x02, 0x51);
    CHECK(rrc != NULL && rrc->len == 1 && rrc->data[0] == 0x00, "1-byte 0x02:0x51 (Idle) not kept as item");

    const uint8_t rrc2_conn[2] = {0x02, 0x04};
    feed_pkt(1, 0x02, 0x51, rrc2_conn, sizeof rrc2_conn);
    rrc = find_item(1, 0x02, 0x51);
    CHECK(rrc != NULL && rrc->len == 2 && rrc->data[0] == 0x02 && rrc->data[1] == 0x04,
          "2-byte 0x02:0x51 (Connected) not kept as item");

    printf(failures ? "%d failed\n" : "hspa_power_test: all passed\n", failures);
    return failures != 0;
}
