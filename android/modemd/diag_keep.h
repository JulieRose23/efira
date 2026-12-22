/* Logs the helper hands over as they came: signalling and random access ("l3"), band combinations ("combos"), and
 * the newest payloads of every subscribed log ("raw", "raws"). Part of efira-diagd.c. */
#ifndef DIAG_KEEP_H
#define DIAG_KEEP_H

/* ── Layer-3 signalling ─────────────────────────────────────────────
 * Over-the-air RRC and NAS logs and random access logs are kept as they came (payload after the 12-byte log header)
 * in a ring and handed to the app on {"cmd":"l3","since":N}; the app names and decodes them without root.
 * A message longer than L3_MAX is cut ("len" keeps the true length). An RRC message is at most 9000 bytes on NR (8188
 * on LTE); longer ones go over the air in segments, each logged separately. The longest log seen is such a segment:
 * an X85's NR and LTE capabilities, 9031 bytes. */
#define L3_RING 192
#define L3_MAX 16384
struct l3 { uint32_t seq; uint16_t code; uint8_t sim; int len; int kept; long long wall_ms; uint8_t data[L3_MAX]; };
static struct l3 l3_ring[L3_RING];
static uint32_t l3_seq;

static int l3_code(uint16_t c) {
    return c == 0xB0C0 || c == 0xB0E0 || c == 0xB0E1 || c == 0xB0E2 || c == 0xB0E3 ||
           c == 0xB0EA || c == 0xB0EB || c == 0xB0EC || c == 0xB0ED || c == 0xB821 ||
           c == 0xB800 || c == 0xB801 || c == 0xB80A || c == 0xB80B ||
           /* random access, for the app's RACH analysis and events */
           c == 0xB061 || c == 0xB062 || c == 0xB167 || c == 0xB168 || c == 0xB169 || c == 0xB16A ||
           /* NB-IoT random access (MSG1..MSG4) */
           c == 0xB240 || c == 0xB241 || c == 0xB242 || c == 0xB243 ||
           /* NR random access: trigger and attempt (B88A is also read here for its TA) */
           c == 0xB889 || c == 0xB88A ||
           /* IMS SIP (VoLTE, VoNR) as text, for signalling and calls */
           c == 0x156E ||
           /* CGPS report server TX/RX (LPP and SUPL ULP positioning payloads) */
           c == 0x1386 || c == 0x1387 ||
           /* GSM RR (with cell broadcast), GPRS RLC/MAC control, GPRS mobility and sessions, CS NAS (MM, CC) */
           c == 0x512F || c == 0x5226 || c == 0x5230 || c == 0x713A ||
           /* 3G RRC with cell broadcast */
           c == 0x412F ||
           /* CDMA2000 1xRTT and 1xEV-DO OTA signalling */
           (c >= 0x1004 && c <= 0x1008) || (c >= 0x1076 && c <= 0x1079) || c == 0x107C ||
           /* the MIB as RRC took it (cell, frame, antennas, bandwidth). B0C0 has a BCCH-BCH number, but neither a
              Snapdragon 750G nor an 8+ Gen 1 writes the MIB there; B0C1 comes once a cell is camped on, in the same
              millisecond as its SIB1. */
           c == 0xB0C1;
}

/* Whether an LTE NAS log the modem wrote under a security header (0xB0E0, B0E1, B0EA, B0EB: log version, three
 * bytes of release, then the message) can be read. Qualcomm writes the message after the 6-byte header deciphered
 * on some modems (then it may be the only copy of it), as ciphertext or zeros on others, and integrity-only messages
 * beside their plain log. Only a body that starts as a plain message (EMM with header 0, or ESM) is kept; the app
 * decides the rest. Other codes always pass. */
static int nas_readable(uint16_t c, const uint8_t *p, int n) {
    if (c != 0xB0E0 && c != 0xB0E1 && c != 0xB0EA && c != 0xB0EB) return 1;
    if (n < 4 + 6 + 2) return 0;
    const uint8_t head = p[4], inner = p[4 + 6];
    if ((head & 0x0F) != 0x07 || (head >> 4) < 1 || (head >> 4) > 4) return 0;
    return inner == 0x07 || (inner & 0x0F) == 0x02;
}

/* The last plain uplink LTE NAS message of each SIM (0xB0E3, B0ED; after 4 bytes of version and release) and when it
 * came. The modem logs an uplink message plain first, then the same bytes behind the security header (0xB0E1, B0EB):
 * that copy is not kept. Downlink the protected log comes first and only the app can tell whether it reads whole, so
 * it pairs those. One plain message pairs once; a longer one than NAS_UP_MAX is not compared. */
#define NAS_UP_MAX 1024
#define NAS_TWIN_MS 1000
static struct { long ms; int n; uint8_t body[NAS_UP_MAX]; } nas_up[SIMS];

/* Whether NAS log [c] of SIM [sub] (1..SIMS) goes into the signalling ring: readable, and not the protected copy of
 * the uplink message just kept plain. Other codes always pass. Called with the lock held. */
static int nas_keep(uint16_t c, int sub, const uint8_t *p, int n) {
    if (!nas_readable(c, p, n)) return 0;
    if (sub < 1 || sub > SIMS) return 1;
    if (c == 0xB0E3 || c == 0xB0ED) {
        nas_up[sub - 1].n = n - 4 >= 0 && n - 4 <= NAS_UP_MAX ? n - 4 : -1;
        nas_up[sub - 1].ms = now_ms();
        if (nas_up[sub - 1].n > 0) memcpy(nas_up[sub - 1].body, p + 4, (size_t)nas_up[sub - 1].n);
        return 1;
    }
    if (c != 0xB0E1 && c != 0xB0EB) return 1;
    const int body = n - 4 - 6;
    if (body <= 0 || body != nas_up[sub - 1].n || now_ms() - nas_up[sub - 1].ms > NAS_TWIN_MS ||
        memcmp(p + 4 + 6, nas_up[sub - 1].body, (size_t)body) != 0) return 1;
    nas_up[sub - 1].n = -1;
    return 0;
}

/* Called with the lock held. */
static void l3_keep(uint16_t code, int sim_number, const uint8_t *pl, int pn) {
    if (pn <= 0) return;
    struct l3 *e = &l3_ring[l3_seq % L3_RING];
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    e->seq = ++l3_seq;
    e->code = code;
    e->sim = (uint8_t)sim_number;
    e->len = pn;
    e->kept = pn > L3_MAX ? L3_MAX : pn;
    e->wall_ms = (long long)t.tv_sec * 1000LL + t.tv_nsec / 1000000;
    memcpy(e->data, pl, (size_t)e->kept);
}

/* ── Band combinations ──────────────────────────────────────────────
 * Band combination logs (0xB0CD, 0xB826) go into a ring of their own, handed over whole on
 * {"cmd":"combos","since":N}. A modem writes them in one burst when it builds its capabilities: three packets on a
 * Snapdragon 750G, several hundred on an 8-series (thousands of combinations, about a hundred per packet, each list
 * more than once). Such a burst would overrun the signalling ring (192 logs, 48 per reply, 8 KB per log) before the
 * app read it, pushing that attach's signalling out too. Here a log keeps its own length; CB_BYTES only stops a
 * modem that never ends. */
#define CB_RING 2048
#define CB_BYTES (24u << 20)
#define CB_REPLY_BYTES (192 * 1024)
struct cb { uint32_t seq; uint16_t code; uint8_t sim; int len; long long wall_ms; uint8_t *data; };
static struct cb cb_ring[CB_RING];
static uint32_t cb_seq;
static size_t cb_bytes;

static int cb_code(uint16_t c) { return c == 0xB0CD || c == 0xB826; }

static void cb_drop(struct cb *e) {
    if (!e->data) return;
    cb_bytes -= (size_t)e->len;
    free(e->data);
    e->data = NULL;
}

/* Called with the lock held. */
static void cb_keep(uint16_t code, int sim_number, const uint8_t *pl, int pn) {
    if (pn <= 0) return;
    uint8_t *data = malloc((size_t)pn);
    if (!data) return;
    memcpy(data, pl, (size_t)pn);
    struct cb *e = &cb_ring[cb_seq % CB_RING];
    cb_drop(e);
    /* Drop the oldest when the ring holds too much. */
    uint32_t oldest = cb_seq >= CB_RING ? cb_seq - CB_RING + 1 : 0;
    while (cb_bytes + (size_t)pn > CB_BYTES && oldest < cb_seq) cb_drop(&cb_ring[oldest++ % CB_RING]);
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    e->seq = ++cb_seq;
    e->code = code;
    e->sim = (uint8_t)sim_number;
    e->len = pn;
    e->wall_ms = (long long)t.tv_sec * 1000LL + t.tv_nsec / 1000000;
    e->data = data;
    cb_bytes += (size_t)pn;
}

/* ── Last raw payloads of every log ─────────────────────────────────
 * The newest RAW_KEEP payloads of each subscribed log, for {"cmd":"raw","code":"B88A"}: a modem's log versions and
 * layouts can be read off them without a capture tool (a new decoder starts from them; the app can share them).
 * A payload is cut at RAW_MAX bytes ("len" keeps the whole length). */
#define RAW_KEEP 6
#define RAW_MAX 2048
struct raw_log { long long wall_ms; uint8_t sim; int len, kept; uint8_t data[RAW_MAX]; };
static struct raw_log raw_ring[sizeof CODES / sizeof CODES[0]][RAW_KEEP];
static uint32_t raw_count[sizeof CODES / sizeof CODES[0]];

static int code_index(uint16_t code) {
    for (int i = 0; i < NCODES; i++) if (CODES[i] == code) return i;
    return -1;
}

/* Called with the lock held. */
static void raw_keep(uint16_t code, int sim_number, const uint8_t *pl, int pn) {
    int k = code_index(code);
    if (k < 0 || pn <= 0) return;
    struct raw_log *e = &raw_ring[k][raw_count[k]++ % RAW_KEEP];
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    e->wall_ms = (long long)t.tv_sec * 1000LL + t.tv_nsec / 1000000;
    e->sim = (uint8_t)sim_number;
    e->len = pn;
    e->kept = pn > RAW_MAX ? RAW_MAX : pn;
    /* An RTP packet log carries the call's speech after its header and (v2–v6, v8–v22) the audio part's fields: only
     * these are kept. */
    if (code == RTP_LOG) {
        const int v = pl[0], head = v == 1 ? RTP_HEAD_V1 : v >= 2 && v <= RTP_LAST_VERSION && v != 7 ? RTP_KEPT : RTP_HEAD;
        if (e->kept > head) e->kept = head;
    }
    /* An RTCP packet log: up to the end of its report blocks; the SDES after them names the phone by its address. */
    if (code == RTCP_LOG) {
        int count, at = rtcp_blocks(pl, pn, &count);
        const int end = at ? at + count * (pl[0] <= 10 ? 30 : RTCP_BLOCK) : pn < 13 ? pn : 13;
        if (e->kept > end) e->kept = end;
    }
    /* Vocoder packet logs carry speech audio after their fixed headers: keep only the headers. */
    if ((code == VOC_UP_LOG || code == VOC_DOWN_LOG) && e->kept > VOC_HEAD) e->kept = VOC_HEAD;
    if ((code == 0x7143 || code == 0x7144) && e->kept > 3) e->kept = 3;
    if ((code == 0x7B43 || code == 0x7B44) && e->kept > 4) e->kept = 4;
    memcpy(e->data, pl, (size_t)e->kept);
}


/* {"cmd":"raw","code":"B88A"} -> {"ok":true,"code":"B88A","seen":N,"logs":[{"t":ms,"sim":1,"len":L,"hex":"…"},…]},
 * oldest first; "seen" counts the log's payloads since the helper started. */
static int write_raw(int fd, const char *in) {
    const char *c = strstr(in, "\"code\":\"");
    uint16_t code = c ? (uint16_t)strtoul(c + 8, NULL, 16) : 0;
    int k = code_index(code);
    size_t cap = (size_t)RAW_KEEP * (2 * RAW_MAX + 96) + 128;
    char *out = malloc(cap);
    if (!out) return -1;
    size_t n = 0;
    pthread_mutex_lock(&lock);
    uint32_t seen = k >= 0 ? raw_count[k] : 0;
    n += (size_t)snprintf(out + n, cap - n, "{\"ok\":%s,\"code\":\"%04X\",\"seen\":%u,\"logs\":[", k >= 0 ? "true" : "false", code, seen);
    uint32_t from = seen > RAW_KEEP ? seen - RAW_KEEP : 0;
    for (uint32_t q = from; q < seen; q++) {
        const struct raw_log *e = &raw_ring[k][q % RAW_KEEP];
        n += (size_t)snprintf(out + n, cap - n, "%s{\"t\":%lld,\"sim\":%d,\"len\":%d,\"hex\":\"", q > from ? "," : "", e->wall_ms, e->sim, e->len);
        for (int i = 0; i < e->kept; i++) {
            out[n++] = "0123456789abcdef"[e->data[i] >> 4];
            out[n++] = "0123456789abcdef"[e->data[i] & 15];
        }
        out[n++] = '"';
        out[n++] = '}';
    }
    pthread_mutex_unlock(&lock);
    n += (size_t)snprintf(out + n, cap - n, "]}\n");
    int r = write_all(fd, out, n);
    free(out);
    return r;
}

/* {"cmd":"raws"} -> {"ok":true,"version":"…","logs":[{"code":"B173","seen":N,"last":[{"t":ms,"sim":1,"len":L,
 * "hex":"…"},…]},…]}: the newest RAWS_KEEP payloads of every subscribed log except signalling (already in the modem
 * log, and it names the subscriber), for the app's debug archive: which versions a phone's modem writes and what they
 * look like, without a capture tool. */
#define RAWS_KEEP 3
static int second_json(char *out, size_t cap);   /* diag_second.h */
static int write_raws(int fd) {
    size_t cap = (size_t)NCODES * ((size_t)RAWS_KEEP * (2 * RAW_MAX + 96) + 64) + 128 + (3 * HEADS + MD_HEADS) * (2 * HEAD_BYTES + 40) + MD_KINDS * 48 + LISTED_MOST * 40 + 1024;
    char *out = malloc(cap);
    if (!out) return -1;
    size_t n = 0;
    int first = 1;
    char sip_json[256];
    sip_cap_raws_json(sip_json, sizeof sip_json);
    pthread_mutex_lock(&lock);
    n += (size_t)snprintf(out + n, cap - n, "{\"ok\":true,\"version\":\"%s\",", HELPER_VERSION);
    /* Counts received and read: DCI logs per client without and with the SIM-naming header, logs of requested codes
     * among them, event reports, and packets of unknown shape (a modem whose logs arrive but are not read; an unknown
     * header reads as an unrequested code); the memory-device session's logs and events, whether the modem accepted
     * its event mask, and the DCI events skipped in its favour. */
    long known = 0;
    for (int k = 0; k < NCODES; k++) known += raw_count[k];
    n += (size_t)snprintf(out + n, cap - n, "\"counts\":{\"dci_logs\":[[%ld,%ld],[%ld,%ld]],\"logs_known\":%ld,\"events\":%ld,\"events_unread\":%ld,\"md_logs\":%ld,\"md_events\":%ld,\"md_events_on\":%s,\"events_over\":%ld},",
                          dci_logs[0][0], dci_logs[0][1], dci_logs[1][0], dci_logs[1][1], known, n_events, n_events_unread,
                          md_subs[0] + md_subs[1] + md_subs[2] + md_subs[3] + md_subs[4], md_events_in,
                          md_events_on ? "true" : "false", n_events_over);
    /* The route to the modem (the helper's own memory-device session alone, or DCI) and the session's state; the first
     * bytes of the newest DCI packets per client (before the subscription header is stripped) and of the MD stream's
     * first packets: what a modem sends when the SIMs cannot be told apart */
    n += (size_t)snprintf(out + n, cap - n, "\"route\":\"%s\",\"md_dev\":\"%s\",\"md\":\"%s\",", md_only ? "md" : "dci", md_dev, md_state);
    /* Whether the modem has joined the kernel's DIAG driver (efira-diagd.c modem_probe): the verdict, the probe's
     * answers, the driver's DCI list, how many probes and how long ago the last; then the DIAG servers on QRTR
     * ([instance, node, port] each; null when the name service could not be asked). */
    n += (size_t)snprintf(out + n, cap - n, "\"modem_diag\":\"%s\",\"probe\":[%d,%d],\"dci_modem\":[%d,%d],\"probes\":%ld,\"probe_ago\":%ld,\"qrtr_diag\":",
                          modem_diag_word(), probe_said[0], probe_said[1], probe_dci[0], probe_dci[1], n_probes,
                          probe_ms ? now_ms() - probe_ms : -1);
    if (raws_listed_n < 0) n += (size_t)snprintf(out + n, cap - n, "null");
    for (int i = 0; i < raws_listed_n; i++)
        n += (size_t)snprintf(out + n, cap - n, "%s[%u,%u,%u]%s", i ? "," : "[", raws_listed[i][0], raws_listed[i][1], raws_listed[i][2],
                              i == raws_listed_n - 1 ? "]" : "");
    if (raws_listed_n == 0) n += (size_t)snprintf(out + n, cap - n, "[]");
    n += (size_t)snprintf(out + n, cap - n, ",");
    n += (size_t)second_json(out + n, cap - n);
    n += (size_t)snprintf(out + n, cap - n, "\"heads\":{");
    for (int src = 0; src < 4; src++) {
        const struct head *ring = src < 2 ? dci_heads[src] : src == 2 ? md_heads : ev_heads;
        const uint32_t size = src == 2 ? MD_HEADS : HEADS;
        uint32_t seen = src < 2 ? dci_heads_n[src] : src == 2 ? md_heads_n : ev_heads_n, kept = seen > size ? size : seen;
        n += (size_t)snprintf(out + n, cap - n, "%s\"%s\":[", src ? "," : "", src == 0 ? "dci_soc" : src == 1 ? "dci_external" : src == 2 ? "md" : "events");
        for (uint32_t q = seen - kept; q < seen; q++) {
            const struct head *e = &ring[q % size];
            n += (size_t)snprintf(out + n, cap - n, "%s{\"len\":%d,\"hex\":\"", q > seen - kept ? "," : "", e->len);
            for (int i = 0; i < e->kept; i++) {
                out[n++] = "0123456789abcdef"[e->b[i] >> 4];
                out[n++] = "0123456789abcdef"[e->b[i] & 15];
            }
            out[n++] = '"';
            out[n++] = '}';
        }
        out[n++] = ']';
    }
    /* Packet kinds the memory-device session has seen (diag_md.h): "98.1 10" a log behind a version 1 header,
     * "98.2+4 10" one behind a header four bytes longer, "- 73" a packet with no header, "kernel 000002" a packet of
     * the kernel's that is not the stream (type 0x2, a log mask update), "- 9e.1 B8DD" an async B8DD
     * log passed on, "… cut" one not whole in its packet, "… enc" an encrypted one. */
    n += (size_t)snprintf(out + n, cap - n, "},\"md_kinds\":{");
    for (int i = 0; i < md_kinds_heard_n; i++) {
        const struct md_kind *k = &md_kinds_heard[i];
        char header[16] = "-", inner[24] = "";
        if (k->wrapped && k->more) snprintf(header, sizeof header, "98.%u+%u", k->ext, k->more);
        else if (k->wrapped) snprintf(header, sizeof header, "98.%u", k->ext);
        if (k->command == 0x9E) snprintf(inner, sizeof inner, ".%u %04X%s", k->version, k->code, k->cut == 1 ? " cut" : k->cut == 2 ? " enc" : "");
        if (k->wrapped == 2) n += (size_t)snprintf(out + n, cap - n, "%s\"kernel %02X%04X\":%u", i ? "," : "", k->version, k->code, k->count);
        else n += (size_t)snprintf(out + n, cap - n, "%s\"%s %02x%s\":%u", i ? "," : "", header, k->command, inner, k->count);
    }
    n += (size_t)snprintf(out + n, cap - n, "},%s,\"logs\":[", sip_json);
    for (int k = 0; k < NCODES; k++) {
        if (l3_code(CODES[k])) continue;
        uint32_t seen = raw_count[k];
        n += (size_t)snprintf(out + n, cap - n, "%s{\"code\":\"%04X\",\"seen\":%u,\"last\":[", first ? "" : ",", CODES[k], seen);
        first = 0;
        uint32_t kept = seen > RAW_KEEP ? RAW_KEEP : seen;
        uint32_t from = seen - (kept > RAWS_KEEP ? RAWS_KEEP : kept);
        for (uint32_t q = from; q < seen; q++) {
            const struct raw_log *e = &raw_ring[k][q % RAW_KEEP];
            n += (size_t)snprintf(out + n, cap - n, "%s{\"t\":%lld,\"sim\":%d,\"len\":%d,\"hex\":\"", q > from ? "," : "", e->wall_ms, e->sim, e->len);
            for (int i = 0; i < e->kept; i++) {
                out[n++] = "0123456789abcdef"[e->data[i] >> 4];
                out[n++] = "0123456789abcdef"[e->data[i] & 15];
            }
            out[n++] = '"';
            out[n++] = '}';
        }
        out[n++] = ']';
        out[n++] = '}';
    }
    pthread_mutex_unlock(&lock);
    n += (size_t)snprintf(out + n, cap - n, "]}\n");
    int r = write_all(fd, out, n);
    free(out);
    return r;
}

/* The signalling kept after message `since` (its "n"), oldest first, at most L3_REPLY per reply; "last" is where to
 * ask from next time. */
#define L3_REPLY 48
static int write_l3(int fd, uint32_t since) {
    size_t n = 0;
    int sent = 0;
    pthread_mutex_lock(&lock);
    uint32_t last = l3_seq;
    uint32_t first = last > L3_RING ? last - L3_RING + 1 : 1;
    uint32_t from = since + 1 < first ? first : since + 1;
    if (since > last) from = first;                     /* a count from an earlier helper run */
    uint32_t upto = from > 0 ? from - 1 : 0;
    /* Size for this reply: most logs are short, so not L3_REPLY times the longest. */
    size_t cap = 128;
    int counted = 0;
    for (uint32_t q = from; q <= last && q != 0 && counted < L3_REPLY; q++) {
        const struct l3 *e = &l3_ring[(q - 1) % L3_RING];
        if (e->seq != q) continue;
        cap += 2 * (size_t)e->kept + 96;
        counted++;
    }
    char *out = malloc(cap);
    if (!out) {
        pthread_mutex_unlock(&lock);
        return -1;
    }
    n += (size_t)snprintf(out + n, cap - n, "{\"ok\":true,\"msgs\":[");
    for (uint32_t q = from; q <= last && q != 0 && sent < L3_REPLY; q++) {
        struct l3 *e = &l3_ring[(q - 1) % L3_RING];
        upto = q;
        if (e->seq != q) continue;
        n += (size_t)snprintf(out + n, cap - n, "%s{\"n\":%u,\"t\":%lld,\"sim\":%d,\"code\":%u,\"len\":%d,\"hex\":\"",
                              sent ? "," : "", q, e->wall_ms, e->sim, e->code, e->len);
        for (int i = 0; i < e->kept; i++) {
            out[n++] = "0123456789abcdef"[e->data[i] >> 4];
            out[n++] = "0123456789abcdef"[e->data[i] & 15];
        }
        out[n++] = '"';
        out[n++] = '}';
        sent++;
    }
    pthread_mutex_unlock(&lock);
    n += (size_t)snprintf(out + n, cap - n, "],\"last\":%u}\n", upto);
    int r = write_all(fd, out, n);
    free(out);
    return r;
}

/* Logs the kernel's DCI side dropped before they reached this helper, since it started (it has few buffers per
 * client: a burst of a few hundred long packets, like a flagship's combination lists, can overrun them); -1 when the
 * library does not say. */
static int dci_dropped(void) {
    if (!diag.health) return -1;
    const struct source *of = &sources[sources[SOC].open ? SOC : EXTERNAL];
    struct dci_health stats;
    memset(&stats, 0, sizeof stats);            /* reset_status 0: counters keep running */
    if (diag.health(of->client, &stats, of->processor) != DCI_NO_ERROR) return -1;
    return stats.dropped_logs;
}

/* Combination logs kept after number `since`, oldest first, about CB_REPLY_BYTES per reply (at least one); "last" is
 * where to ask from next time, "more" whether to ask again at once, "dropped" how many logs of any kind the kernel
 * has dropped so far (see dci_dropped). */
static int write_combos(int fd, uint32_t since) {
    size_t cap = 2 * (size_t)(CB_REPLY_BYTES + 65536) + 64 * 1024;
    char *out = malloc(cap);
    if (!out) return -1;
    size_t n = 0, bytes = 0;
    int sent = 0;
    int dropped = dci_dropped();
    pthread_mutex_lock(&lock);
    uint32_t last = cb_seq;
    uint32_t first = last > CB_RING ? last - CB_RING + 1 : 1;
    uint32_t from = since + 1 < first ? first : since + 1;
    if (since > last) from = first;                     /* a count from an earlier helper run */
    uint32_t upto = from > 0 ? from - 1 : 0;
    n += (size_t)snprintf(out + n, cap - n, "{\"ok\":true,\"msgs\":[");
    for (uint32_t q = from; q <= last && q != 0; q++) {
        struct cb *e = &cb_ring[(q - 1) % CB_RING];
        if (e->seq == q && e->data) {
            if (sent && bytes + (size_t)e->len > CB_REPLY_BYTES) break;
            if (n + 2 * (size_t)e->len + 160 > cap) break;
            n += (size_t)snprintf(out + n, cap - n, "%s{\"n\":%u,\"t\":%lld,\"sim\":%d,\"code\":%u,\"hex\":\"",
                                  sent ? "," : "", q, e->wall_ms, e->sim, e->code);
            for (int i = 0; i < e->len; i++) {
                out[n++] = "0123456789abcdef"[e->data[i] >> 4];
                out[n++] = "0123456789abcdef"[e->data[i] & 15];
            }
            out[n++] = '"';
            out[n++] = '}';
            bytes += (size_t)e->len;
            sent++;
        }
        upto = q;
    }
    int more = upto < last;
    pthread_mutex_unlock(&lock);
    n += (size_t)snprintf(out + n, cap - n, "],\"last\":%u,\"more\":%s,\"dropped\":%d}\n", upto, more ? "true" : "false", dropped);
    int r = write_all(fd, out, n);
    free(out);
    return r;
}

#endif
