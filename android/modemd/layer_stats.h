/*
 * layer_stats.h: where each version of the RLC and PDCP statistics logs keeps a radio bearer's byte counter, for
 * efira-diagd.c's throughput by layer.
 *
 * Each such log is a short header, a bearer count and one record per bearer; a record starts with the bearer's index
 * and holds its bytes since setup. Versions differ in where the count is, where the records start, the record size
 * and where the counter sits in it: one LAYER_SHAPES line each.
 *
 * The lines cover every version known to have a byte counter. The X52 (Snapdragon 750G) ones, 0xB087 v49, 0xB097 v1
 * with subpacket v1, 0xB0A4 v52, 0xB842 0.6 and 0xB84D 0.4, were read from that modem and checked against the PHY
 * rate under load.
 *
 * NR uplink (0xB860, 0xB868): RLC "Total Tx Bytes" and PDCP "Total Num RX Bytes" (the bytes PDCP took from above to
 * send: PDCP UL).
 *
 * Two things the layouts do not settle:
 *   - The RLC DL header changed length without a new version: 0xB087 v49 has three headers, told apart by the log's
 *     length (records from byte 5, 72 or 84), and 0xB84D 0.4's records may start at 68 where an X52 writes them from
 *     84. The records always end the log, so their start is counted back from the end (LAYER_TAIL).
 *   - Elsewhere the records must fill the log to its end (up to 3 bytes of padding); a log of another length is not
 *     read at all. No rate is better than one read from the wrong bytes.
 *
 * 0xB842 0.2 and 0xB84D 0.3 (X50) end with places for 19 bearers, set up or not: the first ones, as many as counted, are
 * read. A bearer counted there several times is several readings of one counter, 100 ms apart: the last stands.
 *
 * Left out on purpose: 0xB087 v48 and 0xB84D 0.2 (no byte counter), 0xB842 0.1 (a fixed array, seen in no log),
 * 0xB0A4 v56–60 (its fields there are the uplink's, unused).
 *
 * 0xB0A4 v1 with subpacket 0xC4 v40 has records of two lengths (107 bytes, or 163 when record byte 6 is 1, carrying a
 * second counter at offset 43 for split bearers; both counters are summed).
 */
#ifndef LAYER_STATS_H
#define LAYER_STATS_H
#include <stdint.h>

enum { LAYER_LTE_RLC_DL, LAYER_LTE_RLC_UL, LAYER_LTE_PDCP_DL, LAYER_NR_RLC_DL, LAYER_NR_PDCP_DL, LAYER_NR_RLC_UL, LAYER_NR_PDCP_UL,
       LAYERS };

#define LAYER_TAIL (-1)     /* start: the records end the log, wherever its header ends */
#define LAYER_PLAIN (-1)    /* sub: the log has no subpackets */
#define LAYER_PLACES (-2)   /* start: the last 19 records, however many are counted */
#define PLACES 19

struct layer_shape {
    uint16_t code;
    uint32_t version;       /* LTE: the log's first byte; NR: (major << 16) | minor, from the log's first four bytes */
    int16_t sub;            /* LTE version 1 logs consist of subpackets: this one's version; else LAYER_PLAIN */
    uint8_t layer;
    uint16_t count_at;      /* the bearer count: its byte ... */
    uint8_t count_bits;     /* ... and how many of its low bits */
    int16_t start;          /* the first record, LAYER_TAIL or LAYER_PLACES */
    uint16_t size;          /* record size */
    uint8_t id_bits;        /* the bearer's index: this many bits of the record's first two bytes (little-endian) ... */
    uint16_t bytes_at;      /* the counter in the record, little-endian (the low half of a 64-bit one) */
    uint8_t sub_id;         /* the subpacket id the layout requires; 0: any */
    uint8_t id_shift;       /* ... from this bit: 0 except NR PDCP UL, whose record has 6 bits before the RB ID */
};
/* A subpacket line's offsets count from the subpacket's start, its 4 bytes of id, version and size included. */

static const struct layer_shape LAYER_SHAPES[] = {
    /* LTE RLC DL Statistics: "Num Data PDU Bytes" in the subpacket layout, "Rlc Data Bytes" in the later one */
    { 0xB087, 1, 1, LAYER_LTE_RLC_DL, 4, 8, 13, 166, 8, 10, 0, 0 },
    { 0xB087, 1, 2, LAYER_LTE_RLC_DL, 4, 8, 13, 182, 8, 10, 0, 0 },
    { 0xB087, 1, 3, LAYER_LTE_RLC_DL, 4, 8, 13, 262, 8, 10, 0, 0 },
    { 0xB087, 49, LAYER_PLAIN, LAYER_LTE_RLC_DL, 4, 8, LAYER_TAIL, 100, 8, 94, 0, 0 },    /* X52 */
    { 0xB087, 50, LAYER_PLAIN, LAYER_LTE_RLC_DL, 4, 8, LAYER_TAIL, 100, 8, 94, 0, 0 },
    { 0xB087, 64, LAYER_PLAIN, LAYER_LTE_RLC_DL, 4, 8, LAYER_TAIL, 100, 8, 94, 0, 0 },
    /* LTE RLC UL Statistics: "Number Of Data PDU Bytes" */
    { 0xB097, 1, 1, LAYER_LTE_RLC_UL, 4, 8, 9, 126, 8, 10, 0, 0 },                        /* X52 */
    { 0xB097, 1, 3, LAYER_LTE_RLC_UL, 4, 8, 25, 162, 8, 46, 0, 0 },
    { 0xB097, 1, 4, LAYER_LTE_RLC_UL, 4, 8, 9, 66, 8, 10, 0, 0 },
    { 0xB097, 56, LAYER_PLAIN, LAYER_LTE_RLC_UL, 5, 5, 12, 72, 6, 8, 0, 0 },
    { 0xB097, 57, LAYER_PLAIN, LAYER_LTE_RLC_UL, 5, 5, 12, 64, 6, 8, 0, 0 },
    /* LTE PDCP DL Statistics: "Num Data PDU Rx Bytes" in the subpacket layout, "Data PDU Bytes Received" later */
    { 0xB0A4, 1, 1, LAYER_LTE_PDCP_DL, 4, 8, 9, 167, 8, 15, 0xC4, 0 },
    { 0xB0A4, 1, 2, LAYER_LTE_PDCP_DL, 4, 8, 17, 167, 8, 15, 0xC4, 0 },
    { 0xB0A4, 1, 40, LAYER_LTE_PDCP_DL, 4, 8, 29, 107, 8, 11, 0xC4, 0 },
    { 0xB0A4, 1, 41, LAYER_LTE_PDCP_DL, 4, 8, 29, 175, 8, 15, 0xC4, 0 },
    { 0xB0A4, 49, LAYER_PLAIN, LAYER_LTE_PDCP_DL, 4, 8, 18, 84, 8, 20, 0, 0 },
    { 0xB0A4, 50, LAYER_PLAIN, LAYER_LTE_PDCP_DL, 4, 8, 18, 116, 8, 20, 0, 0 },
    { 0xB0A4, 51, LAYER_PLAIN, LAYER_LTE_PDCP_DL, 4, 8, 18, 116, 8, 20, 0, 0 },
    { 0xB0A4, 52, LAYER_PLAIN, LAYER_LTE_PDCP_DL, 4, 8, 18, 122, 8, 18, 0, 0 },           /* X52 */
    { 0xB0A4, 53, LAYER_PLAIN, LAYER_LTE_PDCP_DL, 4, 8, 18, 150, 8, 18, 0, 0 },
    /* NR5G PDCP DL Rbs Stats: "Data PDU Bytes Received" */
    { 0xB842, 0x00002, LAYER_PLAIN, LAYER_NR_PDCP_DL, 4, 8, LAYER_PLACES, 84, 8, 20, 0, 0 },        /* X50 */
    { 0xB842, 0x00003, LAYER_PLAIN, LAYER_NR_PDCP_DL, 4, 8, 18, 84, 8, 20, 0, 0 },
    { 0xB842, 0x00004, LAYER_PLAIN, LAYER_NR_PDCP_DL, 4, 8, 18, 104, 8, 20, 0, 0 },
    { 0xB842, 0x00005, LAYER_PLAIN, LAYER_NR_PDCP_DL, 4, 8, 18, 116, 8, 20, 0, 0 },
    { 0xB842, 0x00006, LAYER_PLAIN, LAYER_NR_PDCP_DL, 4, 8, 18, 122, 8, 18, 0, 0 },       /* X52 */
    { 0xB842, 0x30000, LAYER_PLAIN, LAYER_NR_PDCP_DL, 4, 8, 18, 150, 8, 18, 0, 0 },
    /* NR5G RLC DL Stats: "RLC Data Bytes" */
    { 0xB84D, 0x00003, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_PLACES, 100, 8, 94, 0, 0 },    /* X50 */
    { 0xB84D, 0x00004, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_TAIL, 100, 8, 94, 0, 0 },    /* X52 */
    { 0xB84D, 0x30000, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_TAIL, 100, 8, 94, 0, 0 },
    { 0xB84D, 0x30001, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_TAIL, 100, 8, 94, 0, 0 },
    { 0xB84D, 0x30002, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_TAIL, 108, 8, 102, 0, 0 },
    { 0xB84D, 0x30003, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_TAIL, 108, 8, 102, 0, 0 },
    { 0xB84D, 0x30004, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_TAIL, 108, 8, 102, 0, 0 },
    { 0xB84D, 0x30005, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_TAIL, 108, 8, 102, 0, 0 },
    { 0xB84D, 0x40000, LAYER_PLAIN, LAYER_NR_RLC_DL, 4, 8, LAYER_TAIL, 100, 8, 94, 0, 0 },
    /* NR5G RLC UL Stats: "Total Tx Bytes" (the bearer's LCID first in the record) */
    { 0xB868, 0x00001, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 60, 80, 6, 32, 0, 0 },
    { 0xB868, 0x00002, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 60, 88, 6, 32, 0, 0 },
    { 0xB868, 0x00003, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 60, 120, 6, 56, 0, 0 },
    { 0xB868, 0x00004, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 104, 6, 56, 0, 0 },
    { 0xB868, 0x20000, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 104, 6, 56, 0, 0 },
    { 0xB868, 0x20001, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 104, 6, 56, 0, 0 },
    { 0xB868, 0x30000, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 104, 6, 56, 0, 0 },
    { 0xB868, 0x30001, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 104, 6, 56, 0, 0 },
    { 0xB868, 0x30002, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 128, 6, 56, 0, 0 },
    { 0xB868, 0x30003, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 128, 6, 56, 0, 0 },
    { 0xB868, 0x30004, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 136, 6, 56, 0, 0 },
    { 0xB868, 0x30005, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 136, 6, 56, 0, 0 },
    { 0xB868, 0x30006, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 160, 6, 56, 0, 0 },
    { 0xB868, 0x30007, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 176, 6, 56, 0, 0 },
    { 0xB868, 0x30008, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 176, 6, 56, 0, 0 },
    { 0xB868, 0x30009, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 176, 6, 56, 0, 0 },
    { 0xB868, 0x40000, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 104, 6, 56, 0, 0 },
    { 0xB868, 0x40001, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 136, 6, 56, 0, 0 },
    { 0xB868, 0x40002, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 136, 6, 56, 0, 0 },
    { 0xB868, 0x40003, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 160, 6, 56, 0, 0 },
    { 0xB868, 0x40004, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 160, 6, 56, 0, 0 },
    { 0xB868, 0x60000, LAYER_PLAIN, LAYER_NR_RLC_UL, 5, 5, 36, 160, 6, 56, 0, 0 },
    /* NR5G PDCP UL Stats: "Total Num RX Bytes", what PDCP took from above (the RB ID from the record's bit 6).
     * Left out: 0.1 (no byte counter). */
    { 0xB860, 0x00002, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 84, 64, 6, 24, 0, 6 },
    { 0xB860, 0x00003, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 96, 88, 6, 24, 0, 6 },
    { 0xB860, 0x00004, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 100, 88, 6, 24, 0, 6 },
    { 0xB860, 0x00005, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 108, 104, 6, 24, 0, 6 },
    { 0xB860, 0x00006, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 108, 128, 6, 24, 0, 6 },
    { 0xB860, 0x00007, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 108, 136, 6, 32, 0, 6 },
    { 0xB860, 0x00008, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 108, 144, 6, 40, 0, 6 },
    { 0xB860, 0x00009, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x20000, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x20001, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x20002, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x20003, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x20004, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 168, 6, 56, 0, 6 },
    { 0xB860, 0x30000, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x30001, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x30002, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x30003, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 128, 6, 40, 0, 6 },
    { 0xB860, 0x30004, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 168, 6, 56, 0, 6 },
    { 0xB860, 0x30005, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 168, 6, 56, 0, 6 },
    { 0xB860, 0x30006, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 208, 6, 96, 0, 6 },
    { 0xB860, 0x30007, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 208, 6, 96, 0, 6 },
    { 0xB860, 0x30008, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 208, 6, 96, 0, 6 },
    { 0xB860, 0x30009, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 208, 6, 96, 0, 6 },
    { 0xB860, 0x3000A, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 208, 6, 96, 0, 6 },
    { 0xB860, 0x3000B, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 208, 6, 96, 0, 6 },
    { 0xB860, 0x3000C, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 216, 6, 104, 0, 6 },
    { 0xB860, 0x3000D, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 224, 6, 104, 0, 6 },
    { 0xB860, 0x3000E, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 232, 6, 112, 0, 6 },
    { 0xB860, 0x3000F, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 216, 6, 104, 0, 6 },
    { 0xB860, 0x30010, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 232, 6, 112, 0, 6 },
    { 0xB860, 0x30011, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 232, 6, 112, 0, 6 },
    { 0xB860, 0x30012, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 248, 6, 120, 0, 6 },
    { 0xB860, 0x40000, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 112, 6, 40, 0, 6 },
    { 0xB860, 0x40001, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 152, 6, 56, 0, 6 },
    { 0xB860, 0x40002, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 192, 6, 96, 0, 6 },
    { 0xB860, 0x40003, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 192, 6, 96, 0, 6 },
    { 0xB860, 0x40004, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 192, 6, 96, 0, 6 },
    { 0xB860, 0x40005, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 192, 6, 96, 0, 6 },
    { 0xB860, 0x50000, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 232, 6, 112, 0, 6 },
    { 0xB860, 0x50001, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 240, 6, 120, 0, 6 },
    { 0xB860, 0x50002, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 248, 6, 120, 0, 6 },
    { 0xB860, 0x50003, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 248, 6, 120, 0, 6 },
    { 0xB860, 0x60000, LAYER_PLAIN, LAYER_NR_PDCP_UL, 5, 5, 76, 200, 6, 96, 0, 6 },
};

/* Receives a bearer's counter from a log: the layer (LAYER_…), the bearer's index, its bytes so far. */
typedef void (*layer_sink)(int layer, int rb, uint32_t value);

static uint32_t layer_le32(const uint8_t *p) {
    return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

static const struct layer_shape *layer_shape_of(uint16_t code, uint32_t version, int sub) {
    for (unsigned i = 0; i < sizeof LAYER_SHAPES / sizeof LAYER_SHAPES[0]; i++) {
        const struct layer_shape *s = &LAYER_SHAPES[i];
        if (s->code == code && s->version == version && s->sub == sub) return s;
    }
    return 0;
}

/* A record's bearer index. */
static int layer_id(const struct layer_shape *s, const uint8_t *record) {
    return ((record[0] | record[1] << 8) >> s->id_shift) & ((1 << s->id_bits) - 1);
}

/* Passes the bearers in the n bytes at p (a whole log or one subpacket) to the sink; returns how many. None when the
 * records do not fill the bytes as the shape says. A bearer with two records in one log (an X52 writes the old and
 * new RLC entity side by side while a bearer is re-established) is given once, as their sum; given separately they
 * would look like a counter jumping back and forth. */
static int layer_records(const struct layer_shape *s, const uint8_t *p, int n, layer_sink sink) {
    if (n <= s->count_at) return 0;
    int count = p[s->count_at] & ((1 << s->count_bits) - 1);
    int places = s->start == LAYER_PLACES ? PLACES : count;
    int start = s->start < 0 ? n - places * s->size : s->start;
    if (start <= s->count_at) return 0;
    const uint8_t *records[256];
    int at = start;
    const int b0a4_v40 = s->code == 0xB0A4 && s->sub == 40;
    for (int i = 0; i < count; i++) {
        if (at + s->size > n) return 0;
        records[i] = p + at;
        int step = s->size;
        if (b0a4_v40 && p[at + 6] == 1) step = 163;
        else if (b0a4_v40 && p[at + 6] != 0) return 0;
        if (at + step > n) return 0;
        at += step;
    }
    at += (places - count) * s->size;
    if (at > n || n - at > 3) return 0;
    int given = 0;
    for (int i = 0; i < count; i++) {
        int id = layer_id(s, records[i]), seen = 0;
        for (int k = 0; k < i && !seen; k++) seen = layer_id(s, records[k]) == id;
        if (seen) continue;
        uint32_t value = 0;
        for (int k = i; k < count; k++) {
            if (layer_id(s, records[k]) == id) {
                if (s->start == LAYER_PLACES) value = 0;
                value += layer_le32(records[k] + s->bytes_at);
                if (b0a4_v40 && records[k][6] == 1) value += layer_le32(records[k] + 43);
            }
        }
        sink(s->layer, id, value);
        given++;
    }
    return given;
}

/* Passes one statistics log's bearer counters to the sink; returns how many. An unknown version (or length) gives
 * nothing. */
static int layer_read(uint16_t code, const uint8_t *p, int n, layer_sink sink) {
    if (n < 5) return 0;
    int lte = code < 0xB800;    /* an LTE log starts with a u8 version, an NR one with u16 minor, u16 major */
    uint32_t version = lte ? p[0] : layer_le32(p);
    if (!lte || version != 1) {
        const struct layer_shape *s = layer_shape_of(code, version, LAYER_PLAIN);
        return s ? layer_records(s, p, n, sink) : 0;
    }
    /* LTE version 1: u8 subpackets, u16 reserved, then each {u8 id, u8 version, u16 size, the rest}; the size
     * includes the subpacket's first four bytes. */
    int read = 0, at = 4;
    for (int k = 0; k < p[1] && at + 4 <= n; k++) {
        int size = p[at + 2] | p[at + 3] << 8;
        if (size < 4 || at + size > n) break;
        const struct layer_shape *s = layer_shape_of(code, 1, p[at + 1]);
        if (s && (!s->sub_id || s->sub_id == p[at])) read += layer_records(s, p + at, size, sink);
        at += size;
    }
    return read;
}

#endif
