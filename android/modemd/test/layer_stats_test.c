/*
 * layer_stats_test.c: layer_stats.h over made-up statistics logs, one or two of each layout. Runs on the computer:
 *   cc -Wall -Wextra -o /tmp/layer_stats_test android/modemd/test/layer_stats_test.c && /tmp/layer_stats_test
 */
#include <stdio.h>
#include <string.h>
#include "../layer_stats.h"

static struct bearer { int layer, rb; uint32_t value; } got[32];
static int gots, failed;
static uint8_t data[4096];

static void take(int layer, int rb, uint32_t value) {
    if (gots < 32) got[gots] = (struct bearer){ layer, rb, value };
    gots++;
}

static void put32(int at, uint32_t v) { for (int i = 0; i < 4; i++) data[at + i] = (uint8_t)(v >> (8 * i)); }

/* Clears the log and writes the version: one byte for LTE, four for NR. */
static void fresh(uint16_t code, uint32_t version) {
    memset(data, 0, sizeof data);
    if (code < 0xB800) data[0] = (uint8_t)version; else put32(0, version);
}

/* Reads n bytes as the log and checks the bearers against (layer, rb, value) triples. */
static void expect(const char *what, uint16_t code, int n, int count, const struct bearer *want) {
    gots = 0;
    int read = layer_read(code, data, n, take);
    int ok = read == count && gots == count;
    for (int i = 0; ok && i < count; i++)
        ok = got[i].layer == want[i].layer && got[i].rb == want[i].rb && got[i].value == want[i].value;
    if (ok) return;
    failed++;
    printf("FAILED %s: read %d, wanted %d:", what, read, count);
    for (int i = 0; i < gots && i < 32; i++) printf(" %d/%d=%u", got[i].layer, got[i].rb, got[i].value);
    printf("\n");
}

/* RLC DL statistics as an X52 writes them: count at byte 4, 100-byte records at the end of the log. */
static void rlc_dl(uint16_t code, uint32_t version, int head_end, int layer, const char *what) {
    fresh(code, version);
    data[4] = 2;
    data[head_end] = 33; data[head_end + 1] = 1; put32(head_end + 94, 1817);
    data[head_end + 100] = 34; data[head_end + 101] = 1; put32(head_end + 194, 7);
    const struct bearer want[] = { { layer, 33, 1817 }, { layer, 34, 7 } };
    expect(what, code, head_end + 200, 2, want);
}

int main(void) {
    /* The header length does not follow from the version: records are counted back from the log's end. */
    rlc_dl(0xB087, 49, 84, LAYER_LTE_RLC_DL, "LTE RLC DL v49, records from 84 (X52)");
    rlc_dl(0xB087, 49, 72, LAYER_LTE_RLC_DL, "LTE RLC DL v49, records from 72");
    rlc_dl(0xB087, 49, 5, LAYER_LTE_RLC_DL, "LTE RLC DL v49, no head");
    rlc_dl(0xB087, 64, 56, LAYER_LTE_RLC_DL, "LTE RLC DL v64");
    rlc_dl(0xB84D, 0x00004, 84, LAYER_NR_RLC_DL, "NR RLC DL 0.4, records from 84 (X52)");
    rlc_dl(0xB84D, 0x00004, 68, LAYER_NR_RLC_DL, "NR RLC DL 0.4, records from 68");
    rlc_dl(0xB84D, 0x40000, 56, LAYER_NR_RLC_DL, "NR RLC DL 4.0");

    /* The later NR record is 108 bytes, the counter 8 bytes further in. */
    fresh(0xB84D, 0x30005);
    data[4] = 1; data[384] = 3; put32(384 + 102, 123456789);
    expect("NR RLC DL 3.5", 0xB84D, 384 + 108, 1, (const struct bearer[]){ { LAYER_NR_RLC_DL, 3, 123456789 } });

    /* PDCP DL: records from byte 18 must fill the log (at most 3 bytes of padding). */
    fresh(0xB0A4, 52);
    data[4] = 3;
    data[18] = 33; put32(18 + 18, 2208);
    data[140] = 34;
    data[262] = 1; put32(262 + 18, 0xFFFFFFF0u); put32(262 + 22, 5);     /* a 64-bit counter: low half */
    const struct bearer pdcp[] = { { LAYER_LTE_PDCP_DL, 33, 2208 }, { LAYER_LTE_PDCP_DL, 34, 0 }, { LAYER_LTE_PDCP_DL, 1, 0xFFFFFFF0u } };
    expect("LTE PDCP DL v52 (X52)", 0xB0A4, 384, 3, pdcp);
    expect("LTE PDCP DL v52, padded", 0xB0A4, 387, 3, pdcp);
    expect("LTE PDCP DL v52, 4 bytes too long", 0xB0A4, 388, 0, NULL);
    expect("LTE PDCP DL v52, a byte short", 0xB0A4, 383, 0, NULL);

    fresh(0xB0A4, 49);
    data[4] = 1; data[18] = 4; put32(18 + 20, 999);
    expect("LTE PDCP DL v49", 0xB0A4, 18 + 84, 1, (const struct bearer[]){ { LAYER_LTE_PDCP_DL, 4, 999 } });

    /* 0.2 (X50): nineteen places, one bearer counted; the others hold what was there before. */
    fresh(0xB842, 0x00002);
    data[4] = 1; data[18] = 3; put32(18 + 20, 555); data[102] = 4; put32(102 + 20, 77);
    const struct bearer first[] = { { LAYER_NR_PDCP_DL, 3, 555 } };
    expect("NR PDCP DL 0.2 (X50)", 0xB842, 18 + 19 * 84, 1, first);
    expect("NR PDCP DL 0.2, too short for its places", 0xB842, 18 * 84, 0, NULL);
    fresh(0xB84D, 0x00003);
    data[4] = 1; data[84] = 6; put32(84 + 94, 4321); data[84 + 18 * 100] = 9; put32(84 + 18 * 100 + 94, 8);
    expect("NR RLC DL 0.3 (X50)", 0xB84D, 84 + 19 * 100, 1, (const struct bearer[]){ { LAYER_NR_RLC_DL, 6, 4321 } });
    data[4] = 3; data[184] = 6; put32(184 + 94, 5000); data[284] = 2; put32(284 + 94, 11);
    expect("NR RLC DL 0.3, a bearer's counter read twice", 0xB84D, 84 + 19 * 100, 2, (const struct bearer[]){ { LAYER_NR_RLC_DL, 6, 5000 }, { LAYER_NR_RLC_DL, 2, 11 } });

    fresh(0xB842, 0x00006);
    data[4] = 1; data[18] = 2; put32(18 + 18, 11012);
    expect("NR PDCP DL 0.6 (X52)", 0xB842, 140, 1, (const struct bearer[]){ { LAYER_NR_PDCP_DL, 2, 11012 } });

    fresh(0xB842, 0x30000);
    data[4] = 2; data[18] = 1; put32(18 + 18, 10); data[168] = 2; put32(168 + 18, 20);
    expect("NR PDCP DL 3.0", 0xB842, 18 + 300, 2, (const struct bearer[]){ { LAYER_NR_PDCP_DL, 1, 10 }, { LAYER_NR_PDCP_DL, 2, 20 } });

    /* LTE version 1 has subpackets. An X52's RLC UL: one of 516 bytes, 4 bearers of 126 bytes from its byte 9. */
    fresh(0xB097, 1);
    data[1] = 1; data[4] = 0x47; data[5] = 1; data[6] = 516 & 0xFF; data[7] = 516 >> 8; data[8] = 4;
    for (int i = 0; i < 4; i++) { data[13 + i * 126] = (uint8_t)(33 + i); put32(13 + i * 126 + 10, 546 + i); }
    const struct bearer ul[] = { { LAYER_LTE_RLC_UL, 33, 546 }, { LAYER_LTE_RLC_UL, 34, 547 }, { LAYER_LTE_RLC_UL, 35, 548 }, { LAYER_LTE_RLC_UL, 36, 549 } };
    expect("LTE RLC UL v1, subpacket v1 (X52)", 0xB097, 520, 4, ul);
    expect("LTE RLC UL v1, cut short", 0xB097, 400, 0, NULL);

    fresh(0xB097, 1);
    data[1] = 1; data[4] = 0x47; data[5] = 3; data[6] = 25 + 162; data[8] = 1;
    data[4 + 25] = 5; put32(4 + 25 + 46, 77);
    expect("LTE RLC UL v1, subpacket v3", 0xB097, 4 + 25 + 162, 1, (const struct bearer[]){ { LAYER_LTE_RLC_UL, 5, 77 } });

    fresh(0xB087, 1);
    data[1] = 1; data[4] = 0x42; data[5] = 2; data[6] = (13 + 182) & 0xFF; data[8] = 1;
    data[4 + 13] = 3; put32(4 + 13 + 10, 4242);
    expect("LTE RLC DL v1, subpacket v2", 0xB087, 4 + 13 + 182, 1, (const struct bearer[]){ { LAYER_LTE_RLC_DL, 3, 4242 } });

    /* The old PDCP DL subpacket is also matched by its id. */
    fresh(0xB0A4, 1);
    data[1] = 1; data[4] = 0xC4; data[5] = 41; data[6] = 29 + 175; data[8] = 1;
    data[4 + 29] = 3; put32(4 + 29 + 15, 31337);
    expect("LTE PDCP DL v1, subpacket v41", 0xB0A4, 4 + 29 + 175, 1, (const struct bearer[]){ { LAYER_LTE_PDCP_DL, 3, 31337 } });
    data[4] = 0xC0;
    expect("LTE PDCP DL v1, another subpacket", 0xB0A4, 4 + 29 + 175, 0, NULL);

    /* Each subpacket is read by its own version; one of an unknown version is skipped. */
    fresh(0xB097, 1);
    data[1] = 3;
    data[4] = 0x47; data[5] = 4; data[6] = 9 + 66 + 1; data[8] = 1; data[13] = 1; put32(13 + 10, 11);         /* 76 bytes */
    data[80] = 0x47; data[81] = 9; data[82] = 20;                                                              /* unknown */
    data[100] = 0x47; data[101] = 1; data[102] = 9 + 126; data[104] = 1; data[109] = 2; put32(109 + 10, 22);
    expect("LTE RLC UL v1, three subpackets", 0xB097, 100 + 9 + 126, 2, (const struct bearer[]){ { LAYER_LTE_RLC_UL, 1, 11 }, { LAYER_LTE_RLC_UL, 2, 22 } });

    /* Later LTE RLC UL: the count is 5 bits of its byte, the bearer index 6 bits of its own. */
    fresh(0xB097, 56);
    data[5] = 0xE0 | 2;
    data[12] = 0x40 | 5; put32(12 + 8, 100);
    data[84] = 0x80 | 6; put32(84 + 8, 200);
    expect("LTE RLC UL v56", 0xB097, 12 + 144, 2, (const struct bearer[]){ { LAYER_LTE_RLC_UL, 5, 100 }, { LAYER_LTE_RLC_UL, 6, 200 } });

    /* NR RLC UL 3.0: count in 5 bits of byte 5; 104-byte records from 36 fill the log; LCID in 6 bits of the first
     * byte, "Total Tx Bytes" 56 bytes in. */
    fresh(0xB868, 0x30000);
    data[5] = 0xE0 | 2;
    data[36] = 0xC0 | 4; put32(36 + 56, 5000);
    data[140] = 5; put32(140 + 56, 6000);
    expect("NR RLC UL 3.0", 0xB868, 244, 2, (const struct bearer[]){ { LAYER_NR_RLC_UL, 4, 5000 }, { LAYER_NR_RLC_UL, 5, 6000 } });
    expect("NR RLC UL 3.0, a byte short", 0xB868, 243, 0, NULL);

    /* NR PDCP UL 2.0: 128-byte records from 76; RB ID in 6 bits from the record's bit 6, "Total Num RX Bytes" at 40. */
    fresh(0xB860, 0x20000);
    data[5] = 2;
    data[76] = 0x3F | (1 << 6); data[77] = 0xF0;             /* RB ID 1; the surrounding bits are other fields */
    put32(76 + 40, 777);
    data[204] = (uint8_t)(2 << 6); data[205] = 0;            /* RB ID 2 */
    put32(204 + 40, 888);
    expect("NR PDCP UL 2.0", 0xB860, 332, 2, (const struct bearer[]){ { LAYER_NR_PDCP_UL, 1, 777 }, { LAYER_NR_PDCP_UL, 2, 888 } });

    fresh(0xB860, 0x40000);
    data[5] = 1; data[77] = 0x01;                            /* RB ID 4: high two bits in the second byte */
    put32(76 + 40, 31);
    expect("NR PDCP UL 4.0", 0xB860, 76 + 112, 1, (const struct bearer[]){ { LAYER_NR_PDCP_UL, 4, 31 } });

    /* 3.18 and 5.3 are fixed 248-byte records with the counter at offset 120. */
    fresh(0xB860, 0x30012);
    data[5] = 1; data[77] = 0x01; put32(76 + 120, 4242);
    expect("NR PDCP UL 3.18", 0xB860, 76 + 248, 1, (const struct bearer[]){ { LAYER_NR_PDCP_UL, 4, 4242 } });
    fresh(0xB860, 0x50003);
    data[5] = 1; data[77] = 0x02; put32(76 + 120, 9001);
    expect("NR PDCP UL 5.3", 0xB860, 76 + 248, 1, (const struct bearer[]){ { LAYER_NR_PDCP_UL, 8, 9001 } });

    /* A bearer listed twice in one log counts once, with the sum. */
    fresh(0xB84D, 0x00004);
    data[4] = 3;
    data[84] = 2; put32(84 + 94, 5);
    data[184] = 7; put32(184 + 94, 9);
    data[284] = 2; put32(284 + 94, 1000);
    expect("the same bearer twice", 0xB84D, 384, 2, (const struct bearer[]){ { LAYER_NR_RLC_DL, 2, 1005 }, { LAYER_NR_RLC_DL, 7, 9 } });

    /* Versions without a usable byte counter give nothing. */
    fresh(0xB087, 48); data[4] = 1;
    expect("LTE RLC DL v48", 0xB087, 1740, 0, NULL);
    fresh(0xB0A4, 56); data[5] = 1;
    expect("LTE PDCP DL v56", 0xB0A4, 16 + 162, 0, NULL);
    fresh(0xB84D, 0x00002); data[4] = 1;
    expect("NR RLC DL 0.2", 0xB84D, 1740, 0, NULL);
    fresh(0xB842, 0x70000); data[4] = 1;
    expect("NR PDCP DL of a version to come", 0xB842, 18 + 150, 0, NULL);

    /* LTE PDCP UL (0xB0B4) has no line: its rate is not taken. */
    fresh(0xB0B4, 57);
    data[5] = 1; data[12 + 4] = 3; put32(12 + 16, 1200);
    expect("LTE PDCP UL v57", 0xB0B4, 12 + 100, 0, NULL);

    printf(failed ? "%d failed\n" : "all passed\n", failed);
    return failed ? 1 : 0;
}
