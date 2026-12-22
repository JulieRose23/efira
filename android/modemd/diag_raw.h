/* The raw stream ("diag"): every log and event the modem sends, as it came, for the app's modem log while the app
 * requests it (off by default). Part of efira-diagd.c.
 *
 * While the stream is on, the modem is asked for more than the helper reads itself. Level 1: a fixed extra set of log
 * codes and events (412 codes and 452 events, as diag_stream_test checks), beside CODES and EVENT_IDS, which it partly
 * overlaps. Level 2: every log code the modem says it has (0x73 operation 1, "retrieve ID ranges") and
 * every event it has a bit for (0x81, the event mask's size). Over DCI the extra codes are added to the client's
 * subscription (and removed again); a modem read in memory-device mode gets them in its log masks instead (diag_md.h,
 * via stream_shared), and its DCI stays unchanged. When the stream goes off (the app says so, or has not asked for
 * STREAM_IDLE_MS), the subscription returns to CODES and EVENT_IDS and the ring is freed. Over DCI the stream can bring
 * a modem down: a Snapdragon 750G's modem restarted ("diagbuf.c:2346:Assertion 0 failed") under level 2 as a download
 * started on an NR leg, and under level 1 at about 400 Mbit/s, while two diag-router phones (SM8850, SM8975) never did,
 * and a memory-device session held on the 750G; so the route stays the one the helper was started with (-md). A modem
 * that restarts under level 2 gets level 1 for the rest of the helper's run (stream_down).
 *
 * The stream is a ring of entries (stream_ring.h, shared with the Shannon helper), little-endian: [u8 kind][u8 SIM]
 * [i64 wall-clock ms][u32 length][the bytes]; kind 0x10 a log from its length field, as DCI hands it ([u16 length]
 * [u16 code][u64 modem time][payload]), with a dual-SIM modem's twin codes as they came; 0x60 one event as DCI hands
 * it ([u16 id and flags][u64 modem time][payload, a length byte first where the flags say so]). The app stores the
 * entries as is in its modem log and builds a QMDL from them on request (modem/log/DiagExport.kt). A ring overrun
 * loses the oldest unread entries; the next answer counts them ("lost"). */
#ifndef DIAG_RAW_H
#define DIAG_RAW_H

#include "stream_ring.h"

/* Level 1's log codes, ascending. */
static const uint16_t STANDARD_CODES[] = {
    0x1004, 0x1005, 0x1006, 0x1007, 0x1008, 0x1009, 0x100A, 0x100E, 0x1013, 0x1025, 0x1026, 0x1029,
    0x102B, 0x102C, 0x102D, 0x1031, 0x105F, 0x1068, 0x1069, 0x1070, 0x1071, 0x1076, 0x1077, 0x1078,
    0x1079, 0x107C, 0x107E, 0x1084, 0x1088, 0x108B, 0x1090, 0x1091, 0x1093, 0x10D6, 0x10D7, 0x10D8,
    0x1183, 0x1192, 0x1193, 0x119B, 0x119D, 0x1273, 0x1275, 0x1276, 0x127D, 0x127E, 0x1280, 0x1282,
    0x12C1, 0x134F, 0x1361, 0x1362, 0x1363, 0x1364, 0x14D0, 0x1568, 0x1569, 0x156A, 0x156B, 0x156C,
    0x156D, 0x156E, 0x1571, 0x17F7, 0x1830, 0x1831, 0x1832, 0x184E, 0x1914, 0x1915, 0x1C00, 0x1C07,
    0x1C08, 0x1C09, 0x1C0C, 0x1C0F, 0x1C18, 0x1C94, 0x4000, 0x4005, 0x4010, 0x4015, 0x4016, 0x4023,
    0x4031, 0x4108, 0x4109, 0x410A, 0x410B, 0x410C, 0x410D, 0x4110, 0x4111, 0x4116, 0x4125, 0x4127,
    0x412F, 0x4138, 0x414A, 0x4160, 0x4165, 0x4170, 0x4176, 0x4179, 0x41AC, 0x4200, 0x4206, 0x4207,
    0x4208, 0x420B, 0x420C, 0x4210, 0x4214, 0x421C, 0x4221, 0x4222, 0x4301, 0x4303, 0x4305, 0x4309,
    0x4311, 0x4321, 0x4322, 0x4336, 0x4340, 0x4341, 0x4342, 0x4344, 0x4345, 0x4776, 0x506C, 0x5071,
    0x5072, 0x5076, 0x5079, 0x5088, 0x50C8, 0x50C9, 0x50CA, 0x512C, 0x512E, 0x512F, 0x5130, 0x5131,
    0x5132, 0x5133, 0x5134, 0x5135, 0x5137, 0x5138, 0x5139, 0x513A, 0x513C, 0x5178, 0x51F4, 0x51F5,
    0x51F7, 0x51F9, 0x51FB, 0x51FC, 0x51FD, 0x51FE, 0x5200, 0x5201, 0x5202, 0x5203, 0x5206, 0x5207,
    0x5209, 0x520A, 0x520D, 0x520E, 0x520F, 0x5210, 0x5211, 0x5212, 0x5214, 0x5215, 0x5216, 0x521C,
    0x521E, 0x521F, 0x5220, 0x5221, 0x5226, 0x5228, 0x5229, 0x522A, 0x522B, 0x5230, 0x5231, 0x5234,
    0x5250, 0x5258, 0x525A, 0x7130, 0x7131, 0x7132, 0x7133, 0x7134, 0x7135, 0x7136, 0x7137, 0x7138,
    0x7139, 0x713A, 0x7143, 0x7144, 0x7404, 0xB061, 0xB062, 0xB063, 0xB064, 0xB067, 0xB081, 0xB082,
    0xB083, 0xB084, 0xB085, 0xB086, 0xB087, 0xB091, 0xB092, 0xB093, 0xB094, 0xB095, 0xB096, 0xB097,
    0xB09A, 0xB0A0, 0xB0A1, 0xB0A2, 0xB0A3, 0xB0A4, 0xB0A5, 0xB0A6, 0xB0A7, 0xB0B0, 0xB0B1, 0xB0B2,
    0xB0B3, 0xB0B4, 0xB0B5, 0xB0B6, 0xB0B7, 0xB0C0, 0xB0C1, 0xB0C2, 0xB0C3, 0xB0C4, 0xB0CD, 0xB0E0,
    0xB0E1, 0xB0E2, 0xB0E3, 0xB0E4, 0xB0E5, 0xB0EA, 0xB0EB, 0xB0EC, 0xB0ED, 0xB0EE, 0xB0EF, 0xB116,
    0xB126, 0xB12A, 0xB130, 0xB139, 0xB144, 0xB14D, 0xB14E, 0xB160, 0xB163, 0xB164, 0xB165, 0xB167,
    0xB168, 0xB169, 0xB16A, 0xB16C, 0xB16D, 0xB16E, 0xB171, 0xB173, 0xB179, 0xB17A, 0xB17D, 0xB17F,
    0xB180, 0xB181, 0xB184, 0xB185, 0xB187, 0xB18F, 0xB192, 0xB193, 0xB195, 0xB196, 0xB197, 0xB19B,
    0xB19C, 0xB19D, 0xB19E, 0xB1B0, 0xB1B2, 0xB1B9, 0xB1C1, 0xB1F5, 0xB800, 0xB801, 0xB80A, 0xB80B,
    0xB80C, 0xB80D, 0xB80E, 0xB80F, 0xB810, 0xB811, 0xB812, 0xB813, 0xB814, 0xB815, 0xB821, 0xB822,
    0xB823, 0xB825, 0xB826, 0xB827, 0xB828, 0xB82B, 0xB82C, 0xB840, 0xB841, 0xB842, 0xB84B, 0xB84C,
    0xB84D, 0xB84E, 0xB857, 0xB858, 0xB860, 0xB861, 0xB868, 0xB869, 0xB870, 0xB871, 0xB872, 0xB873,
    0xB880, 0xB881, 0xB883, 0xB884, 0xB885, 0xB886, 0xB887, 0xB888, 0xB889, 0xB88A, 0xB88F, 0xB890,
    0xB891, 0xB896, 0xB89B, 0xB89C, 0xB8A0, 0xB8A7, 0xB8C9, 0xB8D1, 0xB8D2, 0xB8D8, 0xB8DD, 0xB8E2,
    0xB950, 0xB951, 0xB952, 0xB959, 0xB96A, 0xB96D, 0xB96E, 0xB96F, 0xB970, 0xB975, 0xB97F, 0xB981,
    0xB98B, 0xB98F, 0xB992, 0xB9A4, 0xB9A5, 0xB9A7, 0xB9BE, 0xB9BF, 0xD000, 0xD002, 0xD004, 0xD009,
    0xD00A, 0xD010, 0xD016, 0xD023, 0xD026, 0xD027, 0xD028, 0xD058, 0xD08A, 0xD08F, 0xD0E0, 0xD0E2,
    0xD0E3, 0xD10D, 0xD11B, 0xD11D,
};
#define N_STANDARD_CODES ((int)(sizeof STANDARD_CODES / sizeof STANDARD_CODES[0]))

/* Level 1's events, ascending. */
static const int STANDARD_EVENTS[] = {
    298, 299, 388, 389, 390, 415, 430, 431, 432, 433, 434, 435, 436, 437, 438, 439,
    442, 443, 444, 445, 446, 447, 448, 451, 452, 500, 501, 502, 503, 504, 505, 506,
    507, 508, 515, 516, 517, 530, 531, 532, 533, 534, 547, 548, 549, 550, 551, 552,
    553, 554, 555, 556, 559, 560, 561, 562, 563, 564, 565, 566, 567, 568, 569, 570,
    571, 619, 620, 623, 625, 626, 627, 628, 636, 639, 896, 897, 900, 901, 902, 903,
    970, 971, 985, 1010, 1012, 1013, 1014, 1015, 1022, 1023, 1024, 1046, 1047, 1048, 1074, 1077,
    1078, 1079, 1080, 1081, 1082, 1083, 1084, 1085, 1086, 1087, 1088, 1089, 1105, 1112, 1129, 1130,
    1136, 1137, 1138, 1139, 1140, 1141, 1191, 1192, 1193, 1194, 1195, 1196, 1197, 1198, 1199, 1204,
    1209, 1210, 1211, 1212, 1230, 1231, 1344, 1347, 1424, 1425, 1426, 1427, 1428, 1429, 1430, 1431,
    1432, 1433, 1434, 1435, 1436, 1437, 1445, 1446, 1456, 1464, 1495, 1496, 1497, 1498, 1499, 1500,
    1501, 1502, 1503, 1518, 1519, 1605, 1606, 1607, 1608, 1611, 1612, 1613, 1614, 1615, 1616, 1617,
    1618, 1619, 1631, 1632, 1637, 1638, 1646, 1647, 1649, 1650, 1651, 1685, 1689, 1690, 1691, 1692,
    1693, 1694, 1695, 1696, 1697, 1698, 1699, 1700, 1701, 1702, 1703, 1704, 1705, 1706, 1707, 1708,
    1709, 1710, 1711, 1712, 1713, 1718, 1720, 1807, 1808, 1888, 1889, 1890, 1924, 1925, 1931, 1933,
    1934, 1935, 1937, 1940, 1957, 1958, 1970, 1971, 1972, 1973, 1979, 1980, 1981, 1982, 1983, 1984,
    1989, 1990, 1991, 1992, 1994, 1995, 2040, 2120, 2121, 2141, 2158, 2159, 2160, 2161, 2162, 2163,
    2164, 2165, 2167, 2178, 2179, 2180, 2181, 2182, 2183, 2184, 2188, 2200, 2201, 2209, 2210, 2226,
    2227, 2228, 2229, 2230, 2239, 2240, 2241, 2242, 2247, 2248, 2249, 2251, 2252, 2254, 2255, 2258,
    2259, 2460, 2461, 2466, 2467, 2479, 2480, 2485, 2487, 2488, 2505, 2511, 2512, 2513, 2514, 2518,
    2521, 2535, 2537, 2539, 2542, 2543, 2544, 2545, 2546, 2547, 2548, 2549, 2550, 2552, 2555, 2556,
    2557, 2558, 2559, 2560, 2561, 2568, 2569, 2570, 2571, 2572, 2573, 2574, 2575, 2585, 2586, 2590,
    2591, 2592, 2595, 2599, 2600, 2601, 2602, 2604, 2605, 2606, 2607, 2608, 2610, 2611, 2612, 2613,
    2614, 2615, 2616, 2617, 2618, 2619, 2620, 2621, 2674, 2675, 2676, 2679, 2680, 2681, 2682, 2686,
    2687, 2688, 2689, 2690, 2691, 2692, 2694, 2696, 2697, 2698, 2699, 2700, 2718, 2719, 2720, 2721,
    2728, 2729, 2730, 2740, 2822, 2824, 2843, 2856, 2858, 2862, 2863, 2865, 2866, 2868, 2869, 2879,
    2880, 2882, 2883, 3184, 3188, 3189, 3190, 3213, 3214, 3215, 3243, 3246, 3252, 3253, 3258, 3259,
    3260, 3266, 3269, 3270, 3271, 3272, 3273, 3274, 3275, 3276, 3279, 3281, 3284, 3285, 3286, 3287,
    3288, 3289, 3291, 3292, 3293, 3294, 3295, 3296, 3297, 3300, 3308, 3309, 3315, 3324, 3325, 3326,
    3327, 3334, 3337, 3339,
};
#define N_STANDARD_EVENTS ((int)(sizeof STANDARD_EVENTS / sizeof STANDARD_EVENTS[0]))

#define STREAM_IDLE_MS 20000          /* the app has not asked this long: the stream goes off */
#define STREAM_BATCH 512              /* most codes per subscription call */
#define ALL_EVENTS_MOST 4096          /* most level 2 events (level 1's highest is 3339) */

static int stream_level;              /* 0 off, 1 the lists above, 2 everything the modem has */
static long stream_asked_ms;          /* the app's last "diag" */

/* What the stream asks of the modem beyond CODES and EVENT_IDS at its level; built by stream_set. */
static uint16_t *extra_codes;
static int n_extra_codes;
static int *extra_events;
static int n_extra_events;

/* What the MD child builds its masks from: shared with it (mapped before the fork), signalled with SIGUSR2. */
struct stream_shared { volatile int level; volatile uint32_t last[16]; };
static struct stream_shared *stream_shared;

static int say(int fd, const char *text);

/* A modem that restarts under level 2 gets level 1 until the helper exits: the restart is told by its crash count where
 * the kernel keeps one, else by its silence (stream_silent). The answer says so ("most":1). The subscription is left
 * alone for DOWN_WAIT_MS after the restart, or until the modem's silence brings the usual resubscription: masks sent
 * while its DIAG came back kept a Snapdragon 750G's kernel from finishing the handshake ("unable to write feature
 * mask"), and DCI stayed shut until the phone restarted. */
#define DOWN_WAIT_MS 10000
static int stream_most = 2;                 /* the highest level the app may have */
static long down_ms;                        /* when the restart was seen */
static int stream_crashes = -1;             /* the modem's crash count when level 2 began; -1 unknown */
static char crash_file[96];                 /* where the kernel keeps it (crash_looked: searched) */
static int crash_looked;

/* The SoC modem's crash count (msm_subsys); -1 where the kernel has none. */
static int modem_crashes(void) {
    if (!crash_looked) {
        crash_looked = 1;
        for (int i = 0; i < 16 && !crash_file[0]; i++) {
            char name[96], got[16] = "";
            snprintf(name, sizeof name, "/sys/bus/msm_subsys/devices/subsys%d/name", i);
            FILE *f = fopen(name, "r");
            if (!f) continue;
            if (fgets(got, sizeof got, f) && !strcmp(got, "modem\n"))
                snprintf(crash_file, sizeof crash_file, "/sys/bus/msm_subsys/devices/subsys%d/crash_count", i);
            fclose(f);
        }
    }
    int n = -1;
    FILE *f = crash_file[0] ? fopen(crash_file, "r") : NULL;
    if (f) {
        if (fscanf(f, "%d", &n) != 1) n = -1;
        fclose(f);
    }
    return n;
}

/* Maps the page the MD child reads its masks from (before its fork; called from diag_md.h). */
static void stream_share(void) {
    if (stream_shared) return;
    void *m = mmap(NULL, sizeof *stream_shared, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (m != MAP_FAILED) stream_shared = m;
}

/* For the MD child's masks: whether the stream wants [code] beyond CODES, and the last item of [equip] it may want
 * (-1: none). Read in the child from the shared page. */
static int md_extra(uint16_t code) {
    if (!stream_shared || stream_shared->level <= 0) return 0;
    if (stream_shared->level == 2) return (code & 0xFFF) <= stream_shared->last[code >> 12] && stream_shared->last[code >> 12];
    int lo = 0, hi = N_STANDARD_CODES - 1;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        if (STANDARD_CODES[mid] == code) return 1;
        if (STANDARD_CODES[mid] < code) lo = mid + 1; else hi = mid - 1;
    }
    return 0;
}

/* The modem's own ranges, as reported to the MD session; they replace level 2's guess. */
static void stream_ranges(const uint32_t last[16]) {
    if (!stream_shared || stream_shared->level != 2) return;
    for (int e = 0; e < 16; e++) stream_shared->last[e] = last[e];
}

static int md_extra_last(int equip) {
    if (!stream_shared || stream_shared->level <= 0) return -1;
    if (stream_shared->level == 2) return stream_shared->last[equip] ? (int)stream_shared->last[equip] : -1;
    int last = -1;
    for (int i = 0; i < N_STANDARD_CODES; i++) if ((STANDARD_CODES[i] >> 12) == equip) last = STANDARD_CODES[i] & 0xFFF;
    return last;
}

static int in_codes(uint16_t code) {
    int lo = 0, hi = NCODES - 1;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        if (CODES[mid] == code) return mid;
        if (CODES[mid] < code) lo = mid + 1; else hi = mid - 1;
    }
    return -1;
}

static int in_events(int id) {
    for (int i = 0; i < NEVENTS; i++) if (EVENT_IDS[i] == id) return 1;
    return 0;
}

/* For the event mask of an MD session that is the only way to the modem (diag_md.h): EVENT_IDS, plus the stream's
 * events while it is on (level 1's list, or at level 2 every one the modem has). Read in the child from the shared
 * page. */
static int md_events_wanted(int id) {
    if (in_events(id)) return 1;
    if (!stream_shared || stream_shared->level <= 0) return 0;
    if (stream_shared->level == 2) return 1;
    int lo = 0, hi = N_STANDARD_EVENTS - 1;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        if (STANDARD_EVENTS[mid] == id) return 1;
        if (STANDARD_EVENTS[mid] < id) lo = mid + 1; else hi = mid - 1;
    }
    return 0;
}

/* The highest event id to send a mask for when the modem does not say how many it has: EVENT_IDS' highest, or level
 * 1's while the stream is on. */
static int md_events_last(void) {
    int last = 0;
    for (int i = 0; i < NEVENTS; i++) if (EVENT_IDS[i] > last) last = EVENT_IDS[i];
    if (stream_shared && stream_shared->level > 0 && STANDARD_EVENTS[N_STANDARD_EVENTS - 1] > last) last = STANDARD_EVENTS[N_STANDARD_EVENTS - 1];
    return last;
}

/* Level 2's lists: what the modem says it has, where it says so. It answers a logging session (0x73 operation 1 for
 * log codes, 0x81 for events; diag_md.h asks in memory-device mode), but over DCI neither is answered (seen on an
 * X52). So the whole range of each radio's equipment is requested instead: 0x1 (common: IMS, data), 0x4 (WCDMA), 0x5
 * (GSM, GPRS), 0x7 (UMTS NAS), 0xB (LTE, NR), 0xD (D0xx); a code the modem lacks costs nothing. Events likewise, 0 to
 * ALL_EVENTS_MOST - 1. */
static void everything(uint32_t last[16], int *events) {
    static const unsigned char ranges[8] = { 0x73, 0, 0, 0, 1, 0, 0, 0 };
    int n = efs_cmd(ranges, sizeof ranges);
    if (n >= 12 + 16 * 4 && efs_rsp[0] == 0x73 && efs_i32(8) == 0) {
        for (int e = 0; e < 16; e++) {
            uint32_t v = (uint32_t)efs_i32(12 + 4 * e);
            last[e] = v > 0xFFF ? 0xFFF : v;
        }
    } else {
        static const int RADIO[] = { 0x1, 0x4, 0x5, 0x7, 0xB, 0xD };
        for (int e = 0; e < 16; e++) last[e] = 0;
        for (size_t i = 0; i < sizeof RADIO / sizeof RADIO[0]; i++) last[RADIO[i]] = 0xFFF;
    }
    static const unsigned char mask[1] = { 0x81 };
    n = efs_cmd(mask, sizeof mask);
    *events = n >= 6 && efs_rsp[0] == 0x81 && efs_rsp[1] == 0 ? (int)(efs_rsp[4] | efs_rsp[5] << 8) : ALL_EVENTS_MOST;
    if (*events > ALL_EVENTS_MOST || *events <= 0) *events = ALL_EVENTS_MOST;
}

/* Sets the extra codes and events for [level] (none for 0); [last]: the modem's ranges for level 2. */
static void extras_for(int level, const uint32_t last[16], int all_events) {
    free(extra_codes);
    free(extra_events);
    extra_codes = NULL;
    extra_events = NULL;
    n_extra_codes = n_extra_events = 0;
    if (level <= 0) return;
    int room = level == 2 ? 16 * 4096 : N_STANDARD_CODES;
    extra_codes = malloc(sizeof *extra_codes * (size_t)room);
    if (level == 2) {
        for (int e = 0; e < 16 && extra_codes; e++)
            for (uint32_t item = 0; item <= last[e] && last[e]; item++) {
                uint16_t code = (uint16_t)(e << 12 | item);
                if (in_codes(code) < 0) extra_codes[n_extra_codes++] = code;
            }
    } else {
        for (int i = 0; i < N_STANDARD_CODES && extra_codes; i++) if (in_codes(STANDARD_CODES[i]) < 0) extra_codes[n_extra_codes++] = STANDARD_CODES[i];
    }
    room = level == 2 && all_events > 0 ? all_events : N_STANDARD_EVENTS;
    extra_events = malloc(sizeof *extra_events * (size_t)room);
    for (int i = 0; i < room && extra_events; i++) {
        int id = level == 2 && all_events > 0 ? i : STANDARD_EVENTS[i];
        if (!in_events(id)) extra_events[n_extra_events++] = id;
    }
}

/* Turns the extra codes and events on or off for a DCI source, a batch at a time. */
static void extras_asked(const struct source *s, int on) {
    if (!s->open || !diag.logs) return;
    for (int at = 0; at < n_extra_codes; at += STREAM_BATCH) {
        int n = n_extra_codes - at < STREAM_BATCH ? n_extra_codes - at : STREAM_BATCH;
        diag.logs(s->client, on, extra_codes + at, n);
    }
    if (!s->events || !diag.events) return;
    for (int at = 0; at < n_extra_events; at += STREAM_BATCH) {
        int n = n_extra_events - at < STREAM_BATCH ? n_extra_events - at : STREAM_BATCH;
        diag.events(s->client, on, extra_events + at, n);
    }
}

/* Whether the extra subscription goes over DCI: not while a modem is read in memory-device mode (its masks get it). */
static int extras_by_dci(void) { return md_want < 0; }

/* Sets the stream to [level] (0 off): the ring, the modem's subscription and the MD child's masks. Not with the lock
 * held (library calls may wait for its callbacks). */
static void stream_set(int level) {
    uint32_t last[16] = { 0 };
    int all_events = 0;
    if (level == stream_level) return;
    if (level == 2) everything(last, &all_events);
    if (stream_level > 0 && extras_by_dci())
        for (const struct source *s = sources; s < sources + SOURCES; s++) extras_asked(s, 0);
    extras_for(level, last, all_events);
    if (level > 0 && extras_by_dci())
        for (const struct source *s = sources; s < sources + SOURCES; s++) extras_asked(s, 1);
    pthread_mutex_lock(&lock);
    if (!ring_on(level > 0)) level = 0;
    stream_level = level;
    if (stream_shared) {
        for (int e = 0; e < 16; e++) stream_shared->last[e] = last[e];
        stream_shared->level = level;
    }
    pid_t child = md_pid;
    pthread_mutex_unlock(&lock);
    if (child > 0) kill(child, SIGUSR2);
    second_tell(SIGUSR2);
    if (level == 2) stream_crashes = modem_crashes();
}

/* The modem restarted under level 2: level 1 until the helper exits, the subscription changed later. */
static void stream_down(long now) {
    if (stream_most < 2) return;
    stream_most = 1;
    down_ms = now;
}

/* Every main-loop turn at level 2: a modem restart brings level 1, DOWN_WAIT_MS later. */
static void stream_tick(long now) {
    static long checked;
    if (stream_level != 2) return;
    if (stream_most < 2) {
        if (now - down_ms < DOWN_WAIT_MS) return;
        stream_set(1);
        subscribe_again();
        return;
    }
    if (now - checked < 500) return;
    checked = now;
    int crashes = modem_crashes();
    if (crashes >= 0 && stream_crashes >= 0 && crashes != stream_crashes) stream_down(now);
}

/* Before the resubscription after QUIET_MS of silence at level 2: silence where the kernel keeps no crash count, or with
 * a count that went up, is taken for a restart, and level 1 is subscribed. A modem whose count stands still is just
 * quiet (no service) and keeps level 2. */
static void stream_silent(long now) {
    if (stream_level != 2) return;
    int crashes = modem_crashes();
    if (crashes < 0 || stream_crashes < 0 || crashes != stream_crashes) stream_down(now);
    if (stream_most < 2) stream_set(1);
}

/* {"cmd":"diag","since":N[,"all":true][,"on":false]} → {"ok":true,"level":L,"last":M,"more":bool,"lost":K,
 * "dropped":D,"bytes":B[,"most":1]}, a newline, then B bytes: the entries after number N, oldest first, about
 * STREAM_REPLY of them. "last" is where to ask from next time; "lost" counts entries after N the ring no longer had;
 * "dropped" the logs the kernel dropped before they reached the helper (dci_dropped; -1 when unknown); "most":1 after a
 * modem restart under level 2. "on":false turns the stream off and answers {"ok":true,"level":0}. */
static int write_stream(int fd, const char *in) {
    stream_asked_ms = now_ms();
    if (strstr(in, "\"on\":false")) {
        stream_set(0);
        return say(fd, "{\"ok\":true,\"level\":0}\n");
    }
    if (qrtr.on || sip_only) return say(fd, "{\"ok\":false,\"error\":\"no logs are read\"}\n");
    int wanted = strstr(in, "\"all\":true") ? 2 : 1, level = wanted < stream_most ? wanted : stream_most;
    /* After a restart under level 2, stream_tick or stream_silent changes the subscription when it is safe. */
    if (stream_level == 2 && stream_most < 2) level = 2;
    stream_set(level);
    const char *number = strstr(in, "\"since\":");
    uint32_t since = number ? (uint32_t)strtoul(number + 8, NULL, 10) : 0;
    int dropped = dci_dropped();
    char head[256];
    int hn = 0;
    uint8_t *out = NULL;
    size_t bytes = 0;
    pthread_mutex_lock(&lock);
    int got = stream_answer(since, stream_level, dropped, head, sizeof head, &hn, &out, &bytes);
    pthread_mutex_unlock(&lock);
    if (got < 0) return say(fd, "{\"ok\":false,\"error\":\"no memory for the stream\"}\n");
    if (hn >= 2 && stream_most < 2) hn += snprintf(head + hn - 2, sizeof head - (size_t)hn + 2, ",\"most\":%d}\n", stream_most) - 2;
    int r = write_all(fd, head, (size_t)hn);
    if (r == 0 && bytes) r = write_all(fd, (const char *)out, bytes);
    free(out);
    return r;
}

/* After a modem restart the subscription is resent (subscribe_again), the extra part with it. */
static void stream_resubscribe(const struct source *s, int on) {
    if (stream_level > 0 && extras_by_dci()) extras_asked(s, on);
}

/* Turns the stream off when the app has not asked for a while (it died, or its setting went off silently). */
static void stream_idle(long now) {
    if (stream_level && now - stream_asked_ms > STREAM_IDLE_MS) stream_set(0);
}

#endif
