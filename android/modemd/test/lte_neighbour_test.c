/*
 * lte_neighbour_test.c: LTE neighbours from B192 (idle) and B195 (connected), b192_b195() in diag_lte.h. The first two
 * logs are an X85's, with the cells' identities changed, then an SM8150's and an X65's; the others are built here. Runs on the computer (in
 * android/modemd):
 *   cc -w -I test/host -o /tmp/lte_neighbour_test test/lte_neighbour_test.c -lm && /tmp/lte_neighbour_test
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
#include <time.h>
/* The helper runs on the test's clock. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static int failed;

static int unhex(const char *s, uint8_t *out) {
    int n = 0;
    for (; *s; s++) {
        unsigned v;
        if (*s == ' ') continue;
        sscanf(s++, "%2x", &v);
        out[n++] = (uint8_t)v;
    }
    return n;
}

/* The answer's neighbour list must be [wanted], "" for none. */
static void check(const char *what, const char *wanted) {
    static char out[65536];
    char said[1024] = "";
    write_stats(out, sizeof out, 1);
    const char *at = strstr(out, "\"lte_nb\":["), *end = at ? strstr(at, "]]") : NULL;
    if (end) snprintf(said, sizeof said, "%.*s", (int)(end - at - 10 + 1), at + 10);
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s%s%s\n", ok ? "ok  " : "FAIL", what, said[0] ? said : "none", ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

static void start_again(void) {
    memset(S->lte_nb, 0, sizeof S->lte_nb);
    S->last_log = now_ms();
}

static void put_word(uint8_t *p, int at, uint32_t v) { for (int i = 0; i < 4; i++) p[at + i] = (uint8_t)(v >> 8 * i); }

/* A log of one answer subpacket [id] [version] with [cells] cells of [size] bytes, PCI 100, 101 …, RSRP −100 dBm and
 * RSRQ −12 dB unless [rsrp], [rsrq] give a code. Returns its length. */
static int built(uint8_t *p, int id, int version, int cells, int size, uint32_t rsrp, uint32_t rsrq) {
    int body = 8 + cells * size;
    memset(p, 0, (size_t)(8 + body));
    p[0] = 1;
    p[1] = 1;
    p[4] = (uint8_t)id;
    p[5] = (uint8_t)version;
    p[6] = (uint8_t)(body + 4);
    p[7] = (uint8_t)((body + 4) >> 8);
    put_word(p, 8, 1300);
    put_word(p, 12, (uint32_t)cells | 0xFFFFFFE0);         /* the bits after the count are not its */
    for (int k = 0; k < cells; k++) {
        uint8_t *r = p + 16 + k * size;
        put_word(r, 0, (uint32_t)(100 + k) | 0xFFFFFE00);
        put_word(r, 12, rsrp | rsrp << 12);
        put_word(r, 20, rsrq << 10 | rsrq << 20);
    }
    return 8 + body;
}

/* B192: asks for PCI 11 and 12 on channel 100, then gives both. */
static const char *IDLE = "0102ff00 1a022c00 64000000 22000000 0b080000 8e0e0100 8e0e0100 00000000 0c090000 8e0e0100 8e0e0100 00000000"
    "1b387400 64000000 02000000"
    "0b000000 1bb44100 44444400 44444400 04117416 679d7516 27010000 ee380900 00000000 38003800 8e0e0100 8e0e0100 00000000"
    "0c000000 34444300 c8833c00 34444300 1d75b40e eb74d411 27010000 ee380900 00000000 38003800 8e0e0100 8e0e0100 00000000";
/* B195: PCI 21 and 22 on channel 6300. */
static const char *CONNECTED = "01020000 1e383000 9c180000 a2040000 d9900000 15100000 bf430300 bf430300 00000000 16100000 8f430300 8f430300 00000000"
    "1f397400 9c180000 02241f12"
    "15000000 72244700 34444300 72244700 1249840f f8482411 71010000 4d890b00 00000000 38003300 bf430300 bf430300 00000000"
    "16000000 79944700 3bb44300 79944700 1965e40f fe649411 71010000 4e890b00 00000000 38003300 8f430300 8f430300 00000000";

/* B195 from an SM8150: a 0x1E v32 request, then 0x1F v4 with three cells on channel 3400. */
static const char *CONNECTED_V4 =
    "01020100 1e204000 480d0000 23000000 00000000 f6100000 7aa10300 7aa10300 00000000 44110000 8aa10300 "
    "8aa10300 00000000 71110000 8a450200 8a450200 00000000 1f04a800 480d0000 03000000 f6000000 c1144c00 "
    "7bb55700 7bb55700 8c309208 8930c208 45020000 031b1800 00000000 2a002100 7aa10300 7aa10300 00000000 "
    "44010000 ecc44e00 68855600 68855600 b6d85207 75d8620b 46020000 04231800 00000000 2a002100 8aa10300 "
    "8aa10300 00000000 71010000 add44a00 b1155b00 b1155b00 e9a4f30f fffcf30f d5010000 c31a1600 00000000 "
    "2a002100 8a450200 8a450200 00000000";

/* B195 from an X65: 0x1F v56 with two cells on channel 38100. */
static const char *CONNECTED_V56 =
    "01020000 1e383000 d4940000 62020000 e59d0000 de100000 54300400 54300400 00000000 e0080000 68300400 "
    "68300400 00000000 1f387400 d4940000 8292c013 de000000 74477700 24466200 74477700 4b2d4513 342db514 "
    "39040000 00cb2100 00000000 1e003200 54300400 54300400 00000000 e0000000 94466900 7aa55700 94466900 "
    "6bacb108 8b2cb208 39040000 00cb2100 00000000 1e003200 68300400 68300400 00000000";

/* B193 0x19 v40 from an SD855: fixed four-slot array (4 x 132 = 528 bytes) with 3 cells on channel 1377 —
 * serving PCI 178 and neighbours PCI 180 (-94.7 dBm, SINR 5.9) and PCI 179 (-90.9 dBm, SINR 8.6). */
static const char *B193_V40_NC3 =
    "01010000 19281c02 61050000 03000300"
    "b21000000d1a0000e8af0500f4d76a100d2e1700cca55d00df0500006009960000a03500dad55d0068a125166201000068a1e51523c319000000000038030000efffeeff2a002200000060a7c1891b0052ac1e0058bb020000000000b4100000280f0000437f0200000000004e00000068010000250c0000b20b00000000000000000000"
    "b40000000d1e0000eaaf0500f5d76a100d561500ccc55300df0500006009960000502d0055555500eeb8d30bbd000000eeb8e30e28031a000000000040030000efffeeff2a002200000058a7cae00300a3d7010003c7010000000000f7010000d4000000e6800100000000004e000000ee0000002c0c0000bc0b00000000000000000000"
    "b30000000d220000eaaf0500f5d772100ea21500cc155900df050000600996000010310091155900f0c0731007010000071d7410394b1a000000000049030000efffeeff2a002200000058a7db7b0400993607000a3d020000000000f001000070030000e5fc0100000000004e000000070100003a0c0000ce0b00000000000000000000"
    "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000";

/* Same fixed four-slot v40 layout with 2 cells on channel 1377: serving PCI 113 and neighbour PCI 112 (-103.4 dBm, SINR 1.9). */
static const char *B193_V40_NC2 =
    "010144d2 19281c02 61050000 02000300"
    "71100000161000007a2002003d10b10016041400f7545200040500006009960000502a0025955000871dd6188d0100008d3566173bc212000000000058020000fbfff9ff350036000000b8e0a73a080088cd0c00246f02000000000067070000850700001f41020000000000010000008d010000ac080000af0800000000000000000000"
    "70000000161400007c2002003e10b10016781200f7a44c00040500006009960000a02400ca344c001249a4111a0100001a6964124c8a13000000000071020000fbfff9ff350036000000b0e06c84010009770100dbb20100000000006f01000087010000d8b6010000000000010000001a010000ad080000bc0800000000000000000000"
    "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000";

/* B193 0x19 v60 (SM8550 shorter 148-byte records where the table has 164): 2 cells on channel 6400, neighbour PCI 211. */
static const char *B193_V60_NC2 =
    "0101fa61 193c3401 00190000 02000000"
    "030000000001ffffce80000045140000fc8b0200fe4529024504190050366700750600006009960000303f00735667004411f5166f0100006fbdb5158da31c000000000094030000ecffeaff0000000022002200000000000000000011040b0052041d00000000000000000049ce0900000000002a070000f113000000000000000000005625580000000000650000006f010000"
    "030000000001ffffd300000045180000008c0200004629024538190050566000750600006009960000e03c004ee664004f3dd50ffd0000004f3df5148fc31c000000000098030000ecffeaff00000000220022000000000000000000d7be0900f2ca020000000000000000004336080000000000e50800006502000000000000000000005f65520000000000650000004f010000";

int main(void) {
    uint8_t p[2048];
    int n;
    sim_select(0);

    start_again();
    n = unhex(IDLE, p);
    b192(p, n);
    check("B192, 0x1B v56", "[100,11,-111.8,-7.6,null],[100,12,-112.8,-12.2,null]");
    b195(p, n);
    start_again();
    b195(p, n);
    check("B192's subpacket in B195", "");
    n = unhex(CONNECTED, p);
    b195(p, n);
    check("B195, 0x1F v57", "[6300,21,-108.9,-12.9,null],[6300,22,-108.4,-12.4,null]");
    start_again();
    b195(p, n - 1);
    check("cut short", "");
    b192(p, n);
    check("B195's subpacket in B192", "");

    start_again();
    n = unhex(CONNECTED_V56, p);
    b195(p, n);
    check("B195, 0x1F v56", "[38100,222,-60.8,-9.3,null],[38100,224,-74.8,-21.3,null]");
    start_again();
    n = unhex(CONNECTED_V4, p);
    b195(p, n);
    check("B195, 0x1F v4", "[3400,246,-92.3,-21.2,null],[3400,324,-93.5,-18.6,null],[3400,369,-88.9,-14.1,null]");

    /* The versions by cell size; 40 and B192's 4 are an X52's, B195's 4 an SM8150's, 56 an X65's. */
    static const struct { int connected, version, size; } SEEN[] = { { 1, 40, 52 }, { 1, 4, 52 }, { 1, 56, 52 }, { 1, 58, 56 }, { 0, 4, 52 }, { 0, 58, 56 } };
    for (size_t i = 0; i < sizeof SEEN / sizeof SEEN[0]; i++) {
        char what[32];
        snprintf(what, sizeof what, "%s v%d", SEEN[i].connected ? "B195" : "B192", SEEN[i].version);
        start_again();
        n = built(p, SEEN[i].connected ? 0x1F : 0x1B, SEEN[i].version, 3, SEEN[i].size, 1280, 288);
        (SEEN[i].connected ? b195 : b192)(p, n);
        check(what, "[1300,100,-100.0,-12.0,null],[1300,101,-100.0,-12.0,null],[1300,102,-100.0,-12.0,null]");
    }
    start_again();
    b195(p, built(p, 0x1F, 59, 1, 56, 1280, 288));
    check("an unknown version", "");
    b195(p, built(p, 0x1F, 57, 1, 52, 0, 288));
    b195(p, built(p, 0x1F, 57, 1, 52, 0xFFF, 288));
    b195(p, built(p, 0x1F, 57, 1, 52, 0x961, 288));
    check("no RSRP", "");
    b195(p, built(p, 0x1F, 57, 1, 52, 1280, 0x3FF));
    check("no RSRQ", "[1300,100,-100.0,null,null]");
    /* More cells than the log has room for. */
    start_again();
    n = built(p, 0x1F, 57, 2, 52, 1280, 288);
    p[12] = 0xFF;
    b195(p, n);
    check("a count past the end", "[1300,100,-100.0,-12.0,null],[1300,101,-100.0,-12.0,null]");
    /* A connected measurement is held for a shorter time than an idle one. */
    test_ms += LTE_NB_CONNECTED_MS;
    check("B195 held", "[1300,100,-100.0,-12.0,null],[1300,101,-100.0,-12.0,null]");
    b192(p, built(p, 0x1B, 56, 1, 52, 1280, 288));
    test_ms++;
    check("B195 over, B192 held", "[1300,100,-100.0,-12.0,null]");
    test_ms += LTE_NB_HOLD_MS;
    check("B192 over", "");

    /* B193 fixed four-slot array (v40) and shorter-record variant (v60). */
    start_again();
    n = unhex(B193_V40_NC3, p);
    b193(p, n);
    check("B193 v40 fixed 4-slot, 3 cells", "[1377,180,-94.7,-15.1,5.9],[1377,179,-90.9,-13.6,8.6]");
    start_again();
    n = unhex(B193_V40_NC2, p);
    b193(p, n);
    check("B193 v40 fixed 4-slot, 2 cells", "[1377,112,-103.4,-12.4,1.9]");
    start_again();
    n = unhex(B193_V60_NC2, p);
    b193(p, n);
    check("B193 v60 148-byte records, 2 cells", "[6400,211,-79.1,-9.1,9.9]");

    puts(failed ? "FAILED" : "lte_neighbour_test: ok");
    return failed;
}
