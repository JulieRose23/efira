/*
 * UNISOC / Spreadtrum diagnostic and log wire protocol helpers (pure C, no Android deps so host unit tests compile
 * directly under ASan/UBSan). GPL-3.0, like the app.
 *
 * Control / DIAG channel (HDLC-like, no FCS/CRC):
 *   0x7E [escaped MSG_HEAD_T + body] 0x7E
 *   Escaping: 0x7E -> 0x7D 0x5E, 0x7D -> 0x7D 0x5D (unescape: 0x7D <x> -> <x> ^ 0x20).
 *   MSG_HEAD_T (8 bytes, little-endian):
 *     u32 seq_num, u16 len (header + body), u8 type, u8 subtype.
 *   Commands used:
 *     - Query firmware version: seq=0, len=8, type=0x00, subtype=0x00 -> ASCII version at +8.
 *     - AT over DIAG:           type=0x68, subtype=0x00, payload ASCII AT command + '\r'
 *                               -> response type=0x9C, subtype=0x00, payload ASCII reply.
 *
 * The modem's log output is switched with AT+ARMLOG=1 / AT+ARMLOG=0 and read with AT+ARMLOG? (+ARMLOG: <n>). While it
 * is on, the log node carries SMP frames:
 *   12-byte header:
 *     [0..3]  0x7E 0x7E 0x7E 0x7E  (4-byte sync)
 *     [4..5]  u16 len              (>= 9, length from byte +4 through end of payload; total frame = len + 4)
 *     [6]     u8  lcn              (logical channel number)
 *     [7]     u8  type             (packet type)
 *     [8..9]  u16 reserved         (0x5A5A as the modem writes it)
 *     [10..11] u16 checksum        (ones'-complement sum of the four words [4..11], carries folded back in, is 0xFFFF)
 *     [12..]  payload (len - 8 bytes)
 */
#ifndef UNISOC_PROTO_H
#define UNISOC_PROTO_H

#include <dirent.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define UNISOC_HDLC_FLAG 0x7Eu
#define UNISOC_HDLC_ESC  0x7Du
#define UNISOC_HDLC_XOR  0x20u

#define UNISOC_MSG_HEAD_LEN 8u
#define UNISOC_SMP_HEAD_LEN 12u
#define UNISOC_SMP_MAX_PAYLOAD 65536u

/* DIAG control types */
#define UNISOC_DIAG_VER_TYPE     0x00u
#define UNISOC_DIAG_VER_SUBTYPE  0x00u
#define UNISOC_DIAG_AT_REQ_TYPE  0x68u
#define UNISOC_DIAG_AT_RSP_TYPE  0x9Cu

typedef struct {
    uint32_t seq;
    uint16_t len;
    uint8_t type;
    uint8_t subtype;
} unisoc_msg_head_t;

typedef struct {
    uint16_t len;      /* length from byte +4 through end of payload (>= 9) */
    uint8_t lcn;
    uint8_t type;
    uint16_t reserved;
    uint16_t checksum;
    uint32_t payload_len; /* len - 8 */
} unisoc_smp_head_t;

static inline uint16_t unisoc_u16(const uint8_t *p) {
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

static inline uint32_t unisoc_u32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static inline void unisoc_put_u16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
}

static inline void unisoc_put_u32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
    p[2] = (uint8_t)((v >> 16) & 0xFFu);
    p[3] = (uint8_t)((v >> 24) & 0xFFu);
}

/* Encodes [raw, raw_len] into HDLC frame 0x7E ... 0x7E in [out, out_cap]. Returns encoded length or -1 if too small. */
static inline int unisoc_hdlc_encode(const uint8_t *raw, size_t raw_len, uint8_t *out, size_t out_cap) {
    if (out_cap < 2) return -1;
    size_t pos = 0;
    out[pos++] = UNISOC_HDLC_FLAG;
    for (size_t i = 0; i < raw_len; i++) {
        uint8_t b = raw[i];
        if (b == UNISOC_HDLC_FLAG || b == UNISOC_HDLC_ESC) {
            if (pos + 2 >= out_cap) return -1;
            out[pos++] = UNISOC_HDLC_ESC;
            out[pos++] = (uint8_t)(b ^ UNISOC_HDLC_XOR);
        } else {
            if (pos + 1 >= out_cap) return -1;
            out[pos++] = b;
        }
    }
    if (pos >= out_cap) return -1;
    out[pos++] = UNISOC_HDLC_FLAG;
    return (int)pos;
}

/*
 * Unescapes one HDLC body [in, in_len] (without surrounding 0x7E flags) into [out, out_cap].
 * Returns decoded byte count, or -1 on trailing bare escape / overflow.
 */
static inline int unisoc_hdlc_unescape(const uint8_t *in, size_t in_len, uint8_t *out, size_t out_cap) {
    size_t pos = 0;
    for (size_t i = 0; i < in_len; i++) {
        uint8_t b = in[i];
        if (b == UNISOC_HDLC_ESC) {
            if (i + 1 >= in_len) return -1;
            b = (uint8_t)(in[++i] ^ UNISOC_HDLC_XOR);
        }
        if (pos >= out_cap) return -1;
        out[pos++] = b;
    }
    return (int)pos;
}

/*
 * Extracts the next complete HDLC frame (between 0x7E flags) from [buf, len].
 * Advances *consumed past the closing flag (or garbage before a leading flag).
 * Returns decoded payload length (> 0) into [out, out_cap], 0 if incomplete, or -1 on invalid escape/overflow.
 */
static inline int unisoc_hdlc_extract(const uint8_t *buf, size_t len, size_t *consumed, uint8_t *out, size_t out_cap) {
    *consumed = 0;
    const uint8_t *start = (const uint8_t *)memchr(buf, UNISOC_HDLC_FLAG, len);
    if (!start) {
        *consumed = len;
        return 0;
    }
    size_t s = (size_t)(start - buf);
    /* Collapse consecutive leading flags (0x7E 0x7E ...). */
    while (s + 1 < len && buf[s + 1] == UNISOC_HDLC_FLAG) s++;
    const uint8_t *end = (s + 1 < len) ? (const uint8_t *)memchr(buf + s + 1, UNISOC_HDLC_FLAG, len - s - 1) : NULL;
    if (!end) {
        *consumed = s;
        return 0;
    }
    size_t e = (size_t)(end - buf);
    *consumed = e + 1;
    if (e <= s + 1) return 0;
    return unisoc_hdlc_unescape(buf + s + 1, e - s - 1, out, out_cap);
}

static inline int unisoc_parse_msg_head(const uint8_t *buf, size_t len, unisoc_msg_head_t *head) {
    if (len < UNISOC_MSG_HEAD_LEN) return -1;
    head->seq = unisoc_u32(buf);
    head->len = unisoc_u16(buf + 4);
    head->type = buf[6];
    head->subtype = buf[7];
    return 0;
}

static inline void unisoc_write_msg_head(uint8_t *buf, uint32_t seq, uint16_t total_len, uint8_t type, uint8_t subtype) {
    unisoc_put_u32(buf, seq);
    unisoc_put_u16(buf + 4, total_len);
    buf[6] = type;
    buf[7] = subtype;
}

/* Builds HDLC-encoded version query (seq=0, len=8, type=0, subtype=0). Returns encoded length or -1. */
static inline int unisoc_build_ver_cmd(uint8_t *out, size_t out_cap) {
    uint8_t raw[UNISOC_MSG_HEAD_LEN];
    unisoc_write_msg_head(raw, 0, UNISOC_MSG_HEAD_LEN, UNISOC_DIAG_VER_TYPE, UNISOC_DIAG_VER_SUBTYPE);
    return unisoc_hdlc_encode(raw, sizeof raw, out, out_cap);
}

/* Builds HDLC-encoded AT-over-DIAG command (type=0x68, subtype=0x00, line + '\r'). */
static inline int unisoc_build_at_diag_cmd(uint32_t seq, const char *line, uint8_t *out, size_t out_cap) {
    size_t slen = strlen(line);
    if (slen > 1024) return -1;
    uint8_t raw[UNISOC_MSG_HEAD_LEN + 1026];
    size_t body_len = slen;
    memcpy(raw + UNISOC_MSG_HEAD_LEN, line, slen);
    if (body_len == 0 || raw[UNISOC_MSG_HEAD_LEN + body_len - 1] != '\r') {
        raw[UNISOC_MSG_HEAD_LEN + body_len++] = '\r';
    }
    uint16_t total = (uint16_t)(UNISOC_MSG_HEAD_LEN + body_len);
    unisoc_write_msg_head(raw, seq, total, UNISOC_DIAG_AT_REQ_TYPE, 0x00);
    return unisoc_hdlc_encode(raw, total, out, out_cap);
}

/* True if unescaped DIAG response [rsp] matches request [req_type]. */
static inline int unisoc_diag_matches(uint8_t req_type, const uint8_t *rsp, size_t rsp_len) {
    if (rsp_len < UNISOC_MSG_HEAD_LEN) return 0;
    uint8_t rtype = rsp[6];
    uint8_t rsub = rsp[7];
    if (req_type == UNISOC_DIAG_AT_REQ_TYPE) return rtype == UNISOC_DIAG_AT_RSP_TYPE && rsub == 0x00;
    return rtype == req_type;
}

/*
 * Extracts the ASCII firmware version from an unescaped DIAG version response of [rsp_len] bytes (the whole frame).
 * The text runs to the end of the frame; the header's length field is not trusted, since some modems fill it wrong.
 * Returns length or -1.
 */
static inline int unisoc_parse_ver_rsp(const uint8_t *rsp, size_t rsp_len, char *out, size_t out_cap) {
    if (rsp_len < 9 || out_cap < 2) return -1;
    size_t n = rsp_len - UNISOC_MSG_HEAD_LEN;
    size_t dst = 0;
    for (size_t i = 0; i < n && dst + 1 < out_cap; i++) {
        uint8_t c = rsp[UNISOC_MSG_HEAD_LEN + i];
        if (c == 0) break;
        if (c >= 0x20 && c < 0x7F) out[dst++] = (char)c;
    }
    while (dst > 0 && (out[dst - 1] == ' ' || out[dst - 1] == '\r' || out[dst - 1] == '\n')) dst--;
    out[dst] = '\0';
    return (int)dst;
}

/* 16-bit ones'-complement sum of [sum]'s halves, carries folded back in until none is left. */
static inline uint16_t unisoc_fold16(uint32_t sum) {
    sum = (sum & 0xFFFFu) + (sum >> 16);
    sum += sum >> 16;
    return (uint16_t)sum;
}

/* SMP header checksum: the complement of the folded sum of len, (type << 8) | lcn and reserved. */
static inline uint16_t unisoc_smp_checksum(uint16_t len, uint8_t lcn, uint8_t type, uint16_t reserved) {
    uint32_t sum = (uint32_t)len + (uint32_t)(((uint16_t)type << 8) | lcn) + (uint32_t)reserved;
    return (uint16_t)~unisoc_fold16(sum);
}

/* Validates a 12-byte SMP header. Returns 0 on valid header, -1 otherwise. */
static inline int unisoc_smp_parse_head(const uint8_t *buf, size_t len, unisoc_smp_head_t *out) {
    if (len < UNISOC_SMP_HEAD_LEN) return -1;
    if (buf[0] != 0x7Eu || buf[1] != 0x7Eu || buf[2] != 0x7Eu || buf[3] != 0x7Eu) return -1;
    uint16_t flen = unisoc_u16(buf + 4);
    if (flen < 9u) return -1;
    uint8_t lcn = buf[6];
    uint8_t type = buf[7];
    uint16_t res = unisoc_u16(buf + 8);
    uint16_t cksum = unisoc_u16(buf + 10);
    if (unisoc_fold16((uint32_t)flen + (uint32_t)(((uint16_t)type << 8) | lcn) + (uint32_t)res + (uint32_t)cksum) != 0xFFFFu) return -1;
    out->len = flen;
    out->lcn = lcn;
    out->type = type;
    out->reserved = res;
    out->checksum = cksum;
    out->payload_len = (uint32_t)flen - 8u;
    return 0;
}

/*
 * Scans [buf, len] for the next valid SMP frame.
 * Sets *consumed to the number of bytes to advance past the frame (or garbage before an incomplete sync).
 * Returns:
 *   1 if a full frame was found (*frame_start, *frame_len, *head filled)
 *   0 if more bytes are needed
 */
static inline int unisoc_smp_next(
    const uint8_t *buf, size_t len, size_t *consumed,
    size_t *frame_start, size_t *frame_len, unisoc_smp_head_t *head
) {
    *consumed = 0;
    size_t pos = 0;
    while (pos < len) {
        const uint8_t *mark = (const uint8_t *)memchr(buf + pos, 0x7E, len - pos);
        if (!mark) {
            *consumed = len;
            return 0;
        }
        pos = (size_t)(mark - buf);
        if (len - pos < UNISOC_SMP_HEAD_LEN) {
            *consumed = pos;
            return 0;
        }
        unisoc_smp_head_t h;
        if (unisoc_smp_parse_head(buf + pos, len - pos, &h) == 0) {
            size_t total = (size_t)h.len + 4u;
            if (len - pos < total) {
                *consumed = pos;
                return 0;
            }
            *frame_start = pos;
            *frame_len = total;
            *head = h;
            *consumed = pos + total;
            return 1;
        }
        pos++;
    }
    *consumed = pos;
    return 0;
}

/* Builds a valid SMP frame into [out, out_cap]. Returns total frame bytes or -1. */
static inline int unisoc_smp_build(
    uint8_t lcn, uint8_t type, uint16_t reserved,
    const uint8_t *payload, size_t payload_len, uint8_t *out, size_t out_cap
) {
    if (payload_len == 0 || payload_len > 65527u) return -1;
    size_t total = UNISOC_SMP_HEAD_LEN + payload_len;
    if (total > out_cap) return -1;
    uint16_t flen = (uint16_t)(payload_len + 8u);
    out[0] = out[1] = out[2] = out[3] = 0x7Eu;
    unisoc_put_u16(out + 4, flen);
    out[6] = lcn;
    out[7] = type;
    unisoc_put_u16(out + 8, reserved);
    unisoc_put_u16(out + 10, unisoc_smp_checksum(flen, lcn, type, reserved));
    memcpy(out + UNISOC_SMP_HEAD_LEN, payload, payload_len);
    return (int)total;
}

/* Checks whether an accumulated AT response buffer ends with a final result line (OK / ERROR / +CME/+CMS ERROR). */
static inline int unisoc_at_is_final(const char *buf, size_t len, char *final_out, size_t final_cap) {
    /* Scan lines from start for a complete final line terminated by \r or \n. */
    size_t i = 0;
    while (i < len) {
        while (i < len && (buf[i] == '\r' || buf[i] == '\n')) i++;
        size_t start = i;
        while (i < len && buf[i] != '\r' && buf[i] != '\n') i++;
        if (i == len && (len == 0 || (buf[len - 1] != '\r' && buf[len - 1] != '\n'))) break;
        size_t l = i - start;
        if (l == 2 && memcmp(buf + start, "OK", 2) == 0) {
            if (final_out && final_cap >= 3) memcpy(final_out, "OK", 3);
            return 1;
        }
        if (l == 5 && memcmp(buf + start, "ERROR", 5) == 0) {
            if (final_out && final_cap >= 6) memcpy(final_out, "ERROR", 6);
            return 1;
        }
        if (l >= 10 && (memcmp(buf + start, "+CME ERROR", 10) == 0 || memcmp(buf + start, "+CMS ERROR", 10) == 0)) {
            if (final_out && final_cap > 1) {
                size_t cp = l < final_cap - 1 ? l : final_cap - 1;
                memcpy(final_out, buf + start, cp);
                final_out[cp] = '\0';
            }
            return 1;
        }
    }
    return 0;
}

/* ── Start rules: which nodes the helper may open and when it may write ── */

#define UNISOC_NODE_MAX 32u
#define UNISOC_COMM_CAP 32u

enum { UNISOC_NODE_DIAG, UNISOC_NODE_LOG, UNISOC_NODE_TTY };

/*
 * True for a node name as the vendor's properties declare it: /dev/sdiag_<x>, /dev/slog_<x> or the AT ring prefix
 * /dev/stty_<x>, <x> lower-case letters and digits, at most UNISOC_NODE_MAX characters. Same rules as the app's
 * UnisocDevices: nothing else is ever opened.
 */
static inline int unisoc_declared_ok(const char *path, int kind) {
    static const char *const prefix[] = { "/dev/sdiag_", "/dev/slog_", "/dev/stty_" };
    if (!path || kind < UNISOC_NODE_DIAG || kind > UNISOC_NODE_TTY) return 0;
    size_t len = strlen(path), plen = strlen(prefix[kind]);
    if (len > UNISOC_NODE_MAX || len <= plen || strncmp(path, prefix[kind], plen) != 0) return 0;
    for (size_t i = plen; i < len; i++) {
        char c = path[i];
        if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) return 0;
    }
    return 1;
}

/*
 * The AT rings the helper may probe, in order. Each ring of the prefix is an AT session of its own. The radio
 * interface layer opens rings from 0, three per SIM (0-11 with four SIMs), and the vendor's engineering service uses
 * 30 and 31; the helper keeps to the free rings below those.
 */
static inline size_t unisoc_at_candidates(int *out, size_t cap) {
    static const int rings[] = { 29, 28, 27, 26 };
    size_t n = 0;
    for (; n < sizeof rings / sizeof rings[0] && n < cap; n++) out[n] = rings[n];
    return n;
}

/*
 * The firmware version from an AT+CGMR [reply]: its first line that is neither blank, the echo of [sent], nor the
 * final result. Returns its length (0 if none).
 */
static inline size_t unisoc_cgmr_version(const char *reply, const char *sent, char *out, size_t cap) {
    if (cap == 0) return 0;
    out[0] = '\0';
    size_t sent_len = strlen(sent);
    const char *p = reply;
    while (*p) {
        while (*p == '\r' || *p == '\n' || *p == ' ') p++;
        const char *start = p;
        while (*p && *p != '\r' && *p != '\n') p++;
        size_t len = (size_t)(p - start);
        while (len > 0 && start[len - 1] == ' ') len--;
        if (len == 0) continue;
        if (len == sent_len && strncmp(start, sent, sent_len) == 0) continue;
        if (len == 2 && strncmp(start, "OK", 2) == 0) break;
        if (len >= 5 && strncmp(start, "ERROR", 5) == 0) break;
        if (len >= cap) len = cap - 1;
        memcpy(out, start, len);
        out[len] = '\0';
        return len;
    }
    return 0;
}

/* The same node: a character device by its device number, any other file by device and inode. */
static inline int unisoc_same_node(const struct stat *a, const struct stat *b) {
    if (S_ISCHR(a->st_mode) && S_ISCHR(b->st_mode)) return a->st_rdev == b->st_rdev;
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino;
}

/*
 * Which of [paths] another process holds open, by every process's open files under [proc_root] (/proc), skipping
 * [self]. Only open files under [dev_root] ("/dev/") are stat'ed: a stat of any other file can wait on its file system
 * (a stalled FUSE daemon), which would hold up the start. A holder's name goes to [comm][i] and [held][i] is set. A path
 * that does not exist is never held. Returns 0, or -1 when the process table cannot be read (process 1's files
 * hidden): every path then counts as held.
 */
static inline int unisoc_held_by(const char *proc_root, const char *dev_root, long self, const char *const *paths, size_t n, char (*comm)[UNISOC_COMM_CAP], int *held) {
    struct stat want[8];
    int known[8];
    if (n > 8) n = 8;
    for (size_t i = 0; i < n; i++) {
        held[i] = 0;
        comm[i][0] = '\0';
        known[i] = paths[i] && stat(paths[i], &want[i]) == 0;
    }
    char dir[512];
    snprintf(dir, sizeof dir, "%s/1/fd", proc_root);
    DIR *first = opendir(dir);
    if (!first) {
        for (size_t i = 0; i < n; i++) {
            held[i] = 1;
            snprintf(comm[i], UNISOC_COMM_CAP, "%s", "unknown");
        }
        return -1;
    }
    closedir(first);
    DIR *procs = opendir(proc_root);
    if (!procs) return -1;
    struct dirent *pe;
    while ((pe = readdir(procs)) != NULL) {
        char *end = NULL;
        long pid = strtol(pe->d_name, &end, 10);
        if (end == pe->d_name || *end != '\0' || pid == self) continue;
        snprintf(dir, sizeof dir, "%s/%ld/fd", proc_root, pid);
        DIR *fds = opendir(dir);
        if (!fds) continue;
        struct dirent *fe;
        while ((fe = readdir(fds)) != NULL) {
            if (fe->d_name[0] == '.') continue;
            char link[600], target[256];
            snprintf(link, sizeof link, "%s/%s", dir, fe->d_name);
            ssize_t tl = readlink(link, target, sizeof target - 1);
            if (tl <= 0) continue;
            target[tl] = '\0';
            if (strncmp(target, dev_root, strlen(dev_root)) != 0) continue;
            struct stat got;
            if (stat(link, &got) != 0) continue;
            for (size_t i = 0; i < n; i++) {
                if (!known[i] || held[i] || !unisoc_same_node(&got, &want[i])) continue;
                held[i] = 1;
                char cpath[512];
                snprintf(cpath, sizeof cpath, "%s/%ld/comm", proc_root, pid);
                FILE *f = fopen(cpath, "r");
                if (!f || !fgets(comm[i], UNISOC_COMM_CAP, f)) snprintf(comm[i], UNISOC_COMM_CAP, "pid %ld", pid);
                if (f) fclose(f);
                comm[i][strcspn(comm[i], "\r\n")] = '\0';
            }
        }
        closedir(fds);
    }
    closedir(procs);
    return 0;
}

/*
 * The modem's log output from an AT+ARMLOG? [reply]: after "+ARMLOG:" and any spaces, the first character decides,
 * '0' off and '1' on; anything after it is ignored. -1 when no such line or another value.
 */
static inline int unisoc_armlog_state(const char *reply) {
    static const char key[] = "+ARMLOG:";
    for (const char *p = reply; p && (p = strstr(p, key)) != NULL; p += sizeof key - 1) {
        if (p != reply && p[-1] != '\r' && p[-1] != '\n') continue;
        const char *v = p + sizeof key - 1;
        while (*v == ' ') v++;
        if (*v == '0') return 0;
        if (*v == '1') return 1;
        return -1;
    }
    return -1;
}

#endif
