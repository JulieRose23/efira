/* The modem's file system (EFS) and its numbered NV items, listed, read and written with DIAG command packets over the
 * DCI client. Part of efira-diagd.c, after diag_modem.h, whose efs_cmd sends one packet and waits for the reply (in
 * efs_rsp).
 *
 * The modem keeps its settings as files: NV items (/nv/item_files/...), policy files (XML under /policyman), RF card
 * files (/rfc/...). An NV item is an ITEM file (mode 0160000), read and written whole.
 *
 * Reading (changes nothing):
 *   {"cmd":"efs_ls","path":"/nv"}             -> {"ok":true,"entries":[{"n":"name","t":type,"s":size,"m":mode,
 *                                                "d":modified[,"l":"link target"]},...][,"cut":true]}
 *                                                type: 0 file, 1 directory, 2 link, 15 item; "cut": the modem stopped
 *                                                answering before the directory's end
 *   {"cmd":"efs_stat","path":P}               -> {"ok":true,"mode":M,"size":S,"links":N,"atime":A,"mtime":T,
 *                                                "ctime":C,"how":"lstat"|"stat"[,"link":"target"]}
 *   {"cmd":"efs_read","path":P[,"max":N][,"at":O][,"size":S]}
 *                                             -> {"ok":true,"size":bytes,"end":true|false,"how":"open"|"get",
 *                                                "hex":"..."}: at most N bytes (64 KiB) from offset O; "end": nothing
 *                                                more in the file. "size": the size as listed, for a file the modem
 *                                                gives only as an item (GET needs the exact length).
 *   {"cmd":"efs_space"[,"path":P]}            -> {"ok":true[,"block":B,"blocks":N,"avail":A,"free":F],"hex":"..."}:
 *                                                space of the file system holding P ("/"): block size, block count,
 *                                                blocks still available to a file, free blocks; "hex": the modem's
 *                                                raw reply after its errno
 * Writing. Without "wide", only small files under /nv/item_files/ (the app's own settings); with "wide":true, sent
 * only by the app's EFS editor after an explicit unlock, anywhere:
 *   {"cmd":"efs_write","path":P,"hex":H[,"kind":"file"][,"at":O][,"mode":M][,"wide":true]}   -> {"ok":true,"size":N}
 *   {"cmd":"efs_delete","path":P[,"dir":true][,"wide":true]}                                 -> {"ok":true}
 *   {"cmd":"efs_mkdir","path":P,"wide":true}                                                 -> {"ok":true}
 *   {"cmd":"efs_chmod","path":P,"mode":M,"wide":true}                                        -> {"ok":true}
 *                                                (M: the permission bits, 0..07777, as a number)
 *   {"cmd":"efs_commit"}        -> {"ok":true[,"sync":token]}: flash sync started ("synced":true: nothing to sync)
 *   {"cmd":"efs_synced","sync":token}                                                        -> {"ok":true,"synced":B}
 * NV items by number, the service programming code that unlocks writing them, and a raw packet:
 *   {"cmd":"nv_read","item":N[,"sim":1]}      -> {"ok":true,"status":S,"hex":"<128 bytes>"}
 *   {"cmd":"nv_write","item":N,"hex":H[,"sim":1]} -> {"ok":true,"status":S}
 *   {"cmd":"spc","code":"000000"}             -> {"ok":true,"unlocked":true|false}
 *   {"cmd":"packet","hex":H}                  -> {"ok":true,"hex":"<the reply>"}
 * A failure answers {"ok":false,"error":...,"errno":N} (2: no such file, i.e. an item at its default); a command the
 * modem rejected answers {"ok":false,"error":"refused","code":C} (C its first byte; 0x42: locked until the SPC). */
#ifndef DIAG_EFS_H
#define DIAG_EFS_H

/* EFS2 commands, numbered as phone modems number them. */
enum {
    EFS_OPEN = 2, EFS_CLOSE = 3, EFS_READ = 4, EFS_WRITE = 5, EFS_READLINK = 7, EFS_UNLINK = 8, EFS_MKDIR = 9,
    EFS_RMDIR = 10, EFS_OPENDIR = 11, EFS_READDIR = 12, EFS_CLOSEDIR = 13, EFS_STAT = 15, EFS_LSTAT = 16,
    EFS_CHMOD = 18, EFS_STATFS = 19, EFS_PUT = 38, EFS_GET = 39, EFS_SYNC = 48, EFS_SYNC_STATUS = 49,
};

#define EFS_PATH 256
#define EFS_MAX_READ 65536      /* of one efs_read; a longer file is read on with "at" */
#define EFS_CHUNK 512           /* of one READ or WRITE packet */
#define EFS_WRITE_MAX 512       /* of a write that is not "wide": an NV item */
#define EFS_WIDE_MAX 16384      /* of one "wide" efs_write; a longer file is written on with "at" */
#define EFS_PUT_MAX 2048        /* an item file goes in one packet */
#define EFS_DIR_MAX 20000       /* entries of one directory */

#define EFS_IFMT 0170000
#define EFS_IFLNK 0120000
#define EFS_PERMISSIONS 07777

/* ── Building a request ─────────────────────────────────────────────────────────────────────────────────────── */

struct efs_req { unsigned char b[4 + 16 + EFS_PUT_MAX + 2 * EFS_PATH]; int n; };

/* The file system is DIAG subsystem 0x13; a module that uses the alternate one (0x3E) is detected when the first
 * command on 0x13 goes unanswered. */
static unsigned char efs_subsystem = 0x13;
static int efs_settled;

static void req_begin(struct efs_req *q, int command) {
    q->b[0] = 0x4B; q->b[1] = efs_subsystem; q->b[2] = (unsigned char)command; q->b[3] = 0;
    q->n = 4;
}
static void req_bytes(struct efs_req *q, const void *p, size_t n) {
    if (q->n + n > sizeof q->b) n = sizeof q->b - (size_t)q->n;
    memcpy(q->b + q->n, p, n);
    q->n += (int)n;
}
static void req_u16(struct efs_req *q, uint16_t v) { req_bytes(q, &v, 2); }
static void req_u32(struct efs_req *q, uint32_t v) { req_bytes(q, &v, 4); }
static void req_text(struct efs_req *q, const char *s) { req_bytes(q, s, strlen(s) + 1); }

static int efs_answered(const struct efs_req *q, int n) {
    return n >= 4 && efs_rsp[0] == 0x4B && efs_rsp[1] == q->b[1] && efs_rsp[2] == q->b[2];
}

/* Sends the request; returns the reply length, below 0 if the modem gave no reply to this command. */
static int efs_ask(struct efs_req *q) {
    q->b[1] = efs_subsystem;
    int n = efs_cmd(q->b, q->n);
    if (efs_answered(q, n)) { efs_settled = 1; return n; }
    if (efs_settled) return -1;
    q->b[1] = efs_subsystem == 0x13 ? 0x3E : 0x13;
    n = efs_cmd(q->b, q->n);
    if (!efs_answered(q, n)) return -1;
    efs_subsystem = q->b[1];
    efs_settled = 1;
    return n;
}

static uint16_t efs_u16(int at) { uint16_t v; memcpy(&v, efs_rsp + at, 2); return v; }

/* ── Parsing the app's request ──────────────────────────────────────────────────────────────────────────────── */

/* The number after a request key ("\"max\":"), or [otherwise] if the key is absent. */
static long asked_number(const char *in, const char *key, long otherwise) {
    const char *at = strstr(in, key);
    return at ? strtol(at + strlen(key), NULL, 10) : otherwise;
}

static int asked_true(const char *in, const char *key) {
    const char *at = strstr(in, key);
    return at && !strncmp(at + strlen(key), "true", 4);
}

static int hex_digit(char c) {
    return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
}

/* The bytes of a key's hex text ("\"hex\":\""); their count, below 0 if not hex or over [cap]. */
static int asked_hex(const char *in, const char *key, unsigned char *out, int cap) {
    const char *h = strstr(in, key);
    if (!h) return -1;
    int n = 0;
    for (h += strlen(key); *h && *h != '"'; h += 2) {
        int hi = hex_digit(h[0]), lo = hi < 0 ? -1 : hex_digit(h[1]);
        if (lo < 0 || n >= cap) return -1;
        out[n++] = (unsigned char)(hi << 4 | lo);
    }
    return *h == '"' ? n : -1;
}

/* A path the app may name: absolute, with no "/../", "/./" or "//". */
static int efs_sane(const char *path) {
    return path[0] == '/' && !strstr(path, "/../") && !strstr(path, "/./") && !strstr(path, "//");
}

/* Where a non-"wide" write may go: a file under the NV items. */
static int efs_writable(const char *path) {
    return !strncmp(path, "/nv/item_files/", 15) && efs_sane(path) && path[strlen(path) - 1] != '/';
}

/* ── Building the reply ─────────────────────────────────────────────────────────────────────────────────────── */

struct said { char *s; size_t n, room; int lost; };

static int said_room(struct said *o, size_t more) {
    if (o->lost) return 0;
    if (o->n + more + 1 <= o->room) return 1;
    size_t room = o->room ? o->room : 1024;
    while (room < o->n + more + 1) room *= 2;
    char *s = realloc(o->s, room);
    if (!s) { o->lost = 1; return 0; }
    o->s = s;
    o->room = room;
    return 1;
}

static void say_text(struct said *o, const char *format, ...) {
    char piece[512];
    va_list ap;
    va_start(ap, format);
    int k = vsnprintf(piece, sizeof piece, format, ap);
    va_end(ap);
    if (k < 0) return;
    if ((size_t)k >= sizeof piece) k = (int)sizeof piece - 1;
    if (!said_room(o, (size_t)k)) return;
    memcpy(o->s + o->n, piece, (size_t)k);
    o->n += (size_t)k;
}

static void say_hex(struct said *o, const unsigned char *b, size_t n) {
    if (!said_room(o, 2 * n)) return;
    for (size_t i = 0; i < n; i++) {
        o->s[o->n++] = "0123456789abcdef"[b[i] >> 4];
        o->s[o->n++] = "0123456789abcdef"[b[i] & 15];
    }
}

/* A name escaped as JSON string content: control bytes become \u00XX so the line stays one line. */
static void say_name(struct said *o, const char *s) {
    for (; *s; s++) {
        unsigned char ch = (unsigned char)*s;
        if (ch == '"' || ch == '\\') say_text(o, "\\%c", ch);
        else if (ch < 0x20 || ch == 0x7F) say_text(o, "\\u%04x", ch);
        else say_text(o, "%c", ch);
    }
}

static int said_send(int fd, struct said *o) {
    int w = o->lost ? -1 : write_all(fd, o->s, o->n);
    free(o->s);
    return w;
}

static int efs_done(int fd) { return write_all(fd, "{\"ok\":true}\n", 12); }

/* ── File system calls: 0 on success, else the modem's errno; below 0 on no reply ───────────────────────────── */

/* A command that takes a path and replies with an errno only. */
static int efs_by_path(int command, const char *path) {
    struct efs_req q;
    req_begin(&q, command);
    req_text(&q, path);
    return efs_ask(&q) < 8 ? -1 : efs_i32(4);
}

static int efs_unlink(const char *path) { return efs_by_path(EFS_UNLINK, path); }
static int efs_rmdir(const char *path) { return efs_by_path(EFS_RMDIR, path); }

/* The mode goes in 16 bits. */
static int efs_mkdir(const char *path) {
    struct efs_req q;
    req_begin(&q, EFS_MKDIR);
    req_u16(&q, 0777);
    req_text(&q, path);
    return efs_ask(&q) < 8 ? -1 : efs_i32(4);
}

/* Sets the permission bits of a file, item or directory (its type stays): 16 bits, as in MKDIR. */
static int efs_chmod(const char *path, int mode) {
    struct efs_req q;
    req_begin(&q, EFS_CHMOD);
    req_u16(&q, (uint16_t)(mode & EFS_PERMISSIONS));
    req_text(&q, path);
    return efs_ask(&q) < 8 ? -1 : efs_i32(4);
}

/* Creates every missing directory above [path] ("exists" isn't a failure and isn't reported). */
static void efs_mkdirs(const char *path) {
    char part[EFS_PATH];
    for (const char *slash = strchr(path + 1, '/'); slash; slash = strchr(slash + 1, '/')) {
        size_t len = (size_t)(slash - path);
        if (len >= sizeof part) return;
        memcpy(part, path, len);
        part[len] = 0;
        efs_mkdir(part);
    }
}

static int efs_open(const char *path, int32_t flags, int32_t mode, int32_t *file) {
    struct efs_req q;
    req_begin(&q, EFS_OPEN);
    req_u32(&q, (uint32_t)flags);
    req_u32(&q, (uint32_t)mode);
    req_text(&q, path);
    if (efs_ask(&q) < 12) return -1;
    *file = efs_i32(4);
    int err = efs_i32(8);
    return *file >= 0 ? 0 : err ? err : -1;
}

static void efs_close(int32_t file) {
    struct efs_req q;
    req_begin(&q, EFS_CLOSE);
    req_u32(&q, (uint32_t)file);
    efs_ask(&q);
}

struct efs_stat { int32_t mode, size, links, atime, mtime, ctime; };

/* STAT (follows links) or LSTAT (describes the link itself). LSTAT's reply has no size or link count: the two are told
 * apart by length, and missing fields are -1. */
static int efs_stat(int command, const char *path, struct efs_stat *st) {
    struct efs_req q;
    req_begin(&q, command);
    req_text(&q, path);
    int n = efs_ask(&q);
    if (n >= 8 && efs_i32(4)) return efs_i32(4);
    if (n < 24) return -1;
    int whole = n >= 32;
    st->mode = efs_i32(8);
    st->size = whole ? efs_i32(12) : -1;
    st->links = whole ? efs_i32(16) : -1;
    st->atime = efs_i32(whole ? 20 : 12);
    st->mtime = efs_i32(whole ? 24 : 16);
    st->ctime = efs_i32(whole ? 28 : 20);
    return 0;
}

/* A link's target; for anything that isn't a link the modem replies with an errno. */
static int efs_readlink(const char *path, char *out, size_t cap) {
    struct efs_req q;
    req_begin(&q, EFS_READLINK);
    req_text(&q, path);
    int n = efs_ask(&q);
    if (n < 8) return -1;
    if (efs_i32(4)) return efs_i32(4);
    size_t len = strnlen((const char *)efs_rsp + 8, (size_t)n - 8);
    if (len == 0 || len >= cap) return -1;
    memcpy(out, efs_rsp + 8, len);
    out[len] = 0;
    return 0;
}

/* A whole item file by GET: the requested length must be the item's own ([size]). */
static int efs_get(const char *path, int size, unsigned char *out, int *got) {
    struct efs_req q;
    req_begin(&q, EFS_GET);
    req_u32(&q, (uint32_t)size);
    req_u32(&q, (uint32_t)strlen(path) + 1);
    req_u16(&q, efs_next_seq());
    req_text(&q, path);
    int n = efs_ask(&q);
    if (n < 14) return -1;
    int bytes = efs_i32(4), err = efs_i32(8);
    if (err) return err;
    if (bytes < 0 || bytes > n - 14 || bytes > size) return -1;
    memcpy(out, efs_rsp + 14, (size_t)bytes);
    *got = bytes;
    return 0;
}

/* A whole item file by PUT: the data, then the path. */
static int efs_put(const char *path, const unsigned char *data, int size) {
    struct efs_req q;
    req_begin(&q, EFS_PUT);
    req_u32(&q, (uint32_t)size);
    req_u32(&q, 0x41);                                  /* O_CREAT | O_WRONLY */
    req_u16(&q, efs_next_seq());
    req_bytes(&q, data, (size_t)size);
    req_text(&q, path);
    return efs_ask(&q) < 10 ? -1 : efs_i32(6);
}

/* Starts the flash sync. Below 0: no reply; 1: the modem gave a [token] to poll the sync with; 2: nothing to sync
 * (errno 306, e.g. an X52 right after a sync); 0: any other reply. */
static int efs_sync_start(uint32_t *token) {
    struct efs_req q;
    req_begin(&q, EFS_SYNC);
    req_u16(&q, efs_next_seq());
    req_text(&q, "/");
    int n = efs_ask(&q);
    if (n < 8) return -1;
    if (n < 14) return 0;
    *token = (uint32_t)efs_i32(6);
    return efs_i32(10) == 0 ? 1 : efs_i32(10) == 306 ? 2 : 0;
}

/* ── Reading ────────────────────────────────────────────────────────────────────────────────────────────────── */

static int write_efs_ls(int fd, const char *in) {
    char path[EFS_PATH], name[EFS_PATH], full[2 * EFS_PATH], target[EFS_PATH];
    if (!efs_path(in, path, sizeof path)) return efs_fail(fd, "bad path", 0);
    struct efs_req q;
    req_begin(&q, EFS_OPENDIR);
    req_text(&q, path);
    if (efs_ask(&q) < 12) return efs_fail(fd, "no answer", 0);
    uint32_t dir = (uint32_t)efs_i32(4);
    if (efs_i32(8)) return efs_fail(fd, "opendir", efs_i32(8));
    struct said o = { 0 };
    say_text(&o, "{\"ok\":true,\"entries\":[");
    int count = 0, cut = 0;
    for (uint32_t seq = 1; ; seq++) {
        req_begin(&q, EFS_READDIR);
        req_u32(&q, dir);
        req_u32(&q, seq);
        int n = efs_ask(&q);
        /* The directory ends with an unnamed entry; anything else that ends it left part of it unread. */
        if (n < 41 || efs_i32(12) != 0 || seq > EFS_DIR_MAX) { cut = 1; break; }
        size_t len = strnlen((const char *)efs_rsp + 40, (size_t)n - 40);
        if (len == 0) break;
        if (len >= sizeof name) continue;
        memcpy(name, efs_rsp + 40, len);
        name[len] = 0;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        int32_t type = efs_i32(16), mode = efs_i32(20), size = efs_i32(24), modified = efs_i32(32);
        say_text(&o, "%s{\"n\":\"", count++ ? "," : "");
        say_name(&o, name);
        say_text(&o, "\",\"t\":%d,\"s\":%d,\"m\":%d,\"d\":%d", type, size, mode, modified);
        if (type == 2 || (mode & EFS_IFMT) == EFS_IFLNK) {
            snprintf(full, sizeof full, "%s%s%s", path, path[strlen(path) - 1] == '/' ? "" : "/", name);
            if (efs_readlink(full, target, sizeof target) == 0) {
                say_text(&o, ",\"l\":\"");
                say_name(&o, target);
                say_text(&o, "\"");
            }
        }
        say_text(&o, "}");
    }
    req_begin(&q, EFS_CLOSEDIR);
    req_u32(&q, dir);
    efs_ask(&q);
    say_text(&o, "]%s}\n", cut ? ",\"cut\":true" : "");
    return said_send(fd, &o);
}

static int write_efs_stat(int fd, const char *in) {
    char path[EFS_PATH], target[EFS_PATH];
    if (!efs_path(in, path, sizeof path)) return efs_fail(fd, "bad path", 0);
    struct efs_stat st, through;
    /* A modem without LSTAT: STAT, which follows links; READLINK then tells whether the path is one. */
    const char *how = "lstat";
    int err = efs_stat(EFS_LSTAT, path, &st);
    if (err) {
        how = "stat";
        if ((err = efs_stat(EFS_STAT, path, &st)) != 0) return efs_fail(fd, "stat", err < 0 ? 0 : err);
    } else if (efs_stat(EFS_STAT, path, &through) == 0) {
        st.size = through.size;
        st.links = through.links;
    }
    int link = efs_readlink(path, target, sizeof target) == 0;
    struct said o = { 0 };
    say_text(&o, "{\"ok\":true,\"mode\":%d,\"size\":%d,\"links\":%d,\"atime\":%d,\"mtime\":%d,\"ctime\":%d,\"how\":\"%s\"",
        st.mode, st.size, st.links, st.atime, st.mtime, st.ctime, how);
    if (link) {
        say_text(&o, ",\"link\":\"");
        say_name(&o, target);
        say_text(&o, "\"");
    }
    say_text(&o, "}\n");
    return said_send(fd, &o);
}

/* A file system's space. After the reply's errno come an ID and the 8-byte file system name, then four numbers: block
 * size, block count, blocks still available to a file, and free blocks (X52: 512, 5118, 2044, 2044, i.e. 2.5 MiB with
 * 1 MiB free). Modems may not all start them at the same offset, so the first run of four that fits is taken: a block
 * size that is a power of two from 128 bytes to 64 KiB, some blocks, and no more available than in total. If none
 * fits, only the raw reply is passed on. */
static int efs_space_at(int n) {
    for (int at = 8; at + 16 <= n; at += 4) {
        uint32_t block = (uint32_t)efs_i32(at), blocks = (uint32_t)efs_i32(at + 4);
        if (block < 128 || block > 65536 || (block & (block - 1)) || blocks == 0 || blocks > 0x7FFFFFFF) continue;
        if ((uint32_t)efs_i32(at + 8) <= blocks && (uint32_t)efs_i32(at + 12) <= blocks) return at;
    }
    return -1;
}

static int write_efs_space(int fd, const char *in) {
    char path[EFS_PATH];
    if (!efs_path(in, path, sizeof path)) snprintf(path, sizeof path, "/");
    struct efs_req q;
    req_begin(&q, EFS_STATFS);
    req_text(&q, path);
    int n = efs_ask(&q);
    if (n < 8) return efs_fail(fd, "no answer", 0);
    if (efs_i32(4)) return efs_fail(fd, "statfs", efs_i32(4));
    int at = efs_space_at(n);
    struct said o = { 0 };
    say_text(&o, "{\"ok\":true,");
    if (at >= 0) say_text(&o, "\"block\":%d,\"blocks\":%d,\"avail\":%d,\"free\":%d,", efs_i32(at), efs_i32(at + 4), efs_i32(at + 8), efs_i32(at + 12));
    say_text(&o, "\"hex\":\"");
    say_hex(&o, efs_rsp + 8, (size_t)n - 8);
    say_text(&o, "\"}\n");
    return said_send(fd, &o);
}

/* The file from [at] on via OPEN / READ / CLOSE; returns the byte count, below 0 if a read failed before any data.
 * [end]: the modem reported no more. */
static long efs_read_open(int32_t file, long at, long max, unsigned char *data, int *end) {
    long got = 0;
    int failed = 0;
    *end = 0;
    while (got < max) {
        struct efs_req q;
        uint32_t want = (uint32_t)(max - got < EFS_CHUNK ? max - got : EFS_CHUNK);
        req_begin(&q, EFS_READ);
        req_u32(&q, (uint32_t)file);
        req_u32(&q, want);
        req_u32(&q, (uint32_t)(at + got));
        int n = efs_ask(&q);
        if (n < 20 || efs_i32(16) != 0) { failed = 1; break; }
        int32_t bytes = efs_i32(12);
        if (bytes <= 0) { *end = 1; break; }
        if (bytes > n - 20) bytes = n - 20;
        if ((uint32_t)bytes > want) bytes = (int32_t)want;
        memcpy(data + got, efs_rsp + 20, (size_t)bytes);
        got += bytes;
    }
    return failed && got == 0 ? -1 : got;
}

static int write_efs_read(int fd, const char *in) {
    char path[EFS_PATH];
    if (!efs_path(in, path, sizeof path)) return efs_fail(fd, "bad path", 0);
    long max = asked_number(in, "\"max\":", 4096), at = asked_number(in, "\"at\":", 0), listed = asked_number(in, "\"size\":", -1);
    if (max <= 0 || max > EFS_MAX_READ) max = EFS_MAX_READ;
    if (at < 0) return efs_fail(fd, "bad offset", 0);
    unsigned char *data = malloc((size_t)max);
    if (!data) return -1;
    const char *how = "open";
    int32_t file;
    long got;
    int end = 1, err = efs_open(path, 0, 0, &file);
    if (err == 0) {
        got = efs_read_open(file, at, max, data, &end);
        efs_close(file);
        if (got < 0) { free(data); return efs_fail(fd, "read", 0); }
    } else {
        /* Not openable: an item file on a modem that returns items only whole (GET, with the item's exact length as
         * listed, else from STAT). The errno reported is the open's: 2 when there is no such file at all. */
        struct efs_stat st;
        int size = (int)listed, bytes = 0;
        if (size < 0 && efs_stat(EFS_STAT, path, &st) == 0) size = st.size;
        if (at != 0 || size < 0 || size > max || efs_get(path, size, data, &bytes) != 0) {
            free(data);
            return efs_fail(fd, "open", err < 0 ? 0 : err);
        }
        how = "get";
        got = bytes;
    }
    struct said o = { 0 };
    say_text(&o, "{\"ok\":true,\"size\":%ld,\"end\":%s,\"how\":\"%s\",\"hex\":\"", got, end ? "true" : "false", how);
    say_hex(&o, data, (size_t)got);
    say_text(&o, "\"}\n");
    free(data);
    return said_send(fd, &o);
}

/* ── Writing ────────────────────────────────────────────────────────────────────────────────────────────────────
 * A setting the modem reads is an ITEM file, written with PUT. A regular file of the same name (OPEN / WRITE,
 * "kind":"file") is NOT read as the setting (on an X52 the modem keeps advertising what the item's absence
 * means). A write from offset 0 first removes the old content (UNLINK: writing over doesn't turn an item into a file
 * or back) and creates missing directories. The modem reads most items at start, so they apply after a modem restart.
 * The app saves a file's old content before writing. */

/* A write's path and whether it is allowed: "wide" anywhere, otherwise only as an NV item. */
static int efs_write_path(const char *in, char *path, size_t cap, int *wide) {
    *wide = asked_true(in, "\"wide\":");
    return efs_path(in, path, cap) && (*wide ? efs_sane(path) && path[strlen(path) - 1] != '/' : efs_writable(path));
}

/* Writes a regular file's bytes from [at] on; returns the errno of what failed, 0 on success. */
static int efs_write_open(const char *path, long at, int mode, const unsigned char *data, int size) {
    int32_t file;
    int err = efs_open(path, at == 0 ? 0x241 : 0x41, mode, &file);      /* O_WRONLY | O_CREAT, and O_TRUNC at the start */
    if (err) return err;
    for (int done = 0; done < size && !err;) {
        struct efs_req q;
        int piece = size - done < EFS_CHUNK ? size - done : EFS_CHUNK;
        req_begin(&q, EFS_WRITE);
        req_u32(&q, (uint32_t)file);
        req_u32(&q, (uint32_t)(at + done));
        req_bytes(&q, data + done, (size_t)piece);
        if (efs_ask(&q) < 20) err = -1;
        else if (efs_i32(16)) err = efs_i32(16);
        else if (efs_i32(12) <= 0) err = -1;
        else done += efs_i32(12) < piece ? efs_i32(12) : piece;
    }
    efs_close(file);
    return err;
}

static int write_efs_write(int fd, const char *in) {
    char path[EFS_PATH];
    int wide;
    if (!efs_write_path(in, path, sizeof path, &wide)) return efs_fail(fd, "path not allowed", 0);
    int regular = strstr(in, "\"kind\":\"file\"") != NULL;
    long at = asked_number(in, "\"at\":", 0), mode = asked_number(in, "\"mode\":", 0666);
    unsigned char *data = malloc(EFS_WIDE_MAX);
    if (!data) return -1;
    int size = asked_hex(in, "\"hex\":\"", data, wide ? EFS_WIDE_MAX : EFS_WRITE_MAX), err;
    /* Nothing to write is an error, except for a regular file the editor creates empty. */
    if (size < 0 || (size == 0 && !(wide && regular)) || at < 0 || (!regular && (at != 0 || size > EFS_PUT_MAX))) {
        free(data);
        return efs_fail(fd, size < 0 ? "bad hex" : "bad size", 0);
    }
    if (at == 0) {
        efs_mkdirs(path);
        efs_unlink(path);
    }
    err = regular ? efs_write_open(path, at, (int)mode & 0777, data, size) : efs_put(path, data, size);
    free(data);
    if (err) return efs_fail(fd, regular ? "write" : "put", err < 0 ? 0 : err);
    char msg[64];
    int len = snprintf(msg, sizeof msg, "{\"ok\":true,\"size\":%d}\n", size);
    return write_all(fd, msg, (size_t)len);
}

/* Removes a file (missing is not a failure: an item back at its default), or with "dir" an empty directory. */
static int write_efs_delete(int fd, const char *in) {
    char path[EFS_PATH];
    int wide;
    if (!efs_write_path(in, path, sizeof path, &wide)) return efs_fail(fd, "path not allowed", 0);
    if (wide && asked_true(in, "\"dir\":")) {
        int err = efs_rmdir(path);
        return err ? efs_fail(fd, "rmdir", err < 0 ? 0 : err) : efs_done(fd);
    }
    int err = efs_unlink(path);
    return err != 0 && err != 2 ? efs_fail(fd, "unlink", err < 0 ? 0 : err) : efs_done(fd);
}

/* Creates a directory and its parents; an existing one is not a failure. */
static int write_efs_mkdir(int fd, const char *in) {
    char path[EFS_PATH];
    int wide;
    if (!efs_write_path(in, path, sizeof path, &wide) || !wide) return efs_fail(fd, "path not allowed", 0);
    efs_mkdirs(path);
    int err = efs_mkdir(path);
    return err != 0 && err != 17 ? efs_fail(fd, "mkdir", err < 0 ? 0 : err) : efs_done(fd);
}

/* Sets the permission bits of whatever is at the path. */
static int write_efs_chmod(int fd, const char *in) {
    char path[EFS_PATH];
    int wide;
    long mode = asked_number(in, "\"mode\":", -1);
    if (!efs_write_path(in, path, sizeof path, &wide) || !wide) return efs_fail(fd, "path not allowed", 0);
    if (mode < 0 || mode > EFS_PERMISSIONS) return efs_fail(fd, "bad mode", 0);
    int err = efs_chmod(path, (int)mode);
    return err ? efs_fail(fd, "chmod", err < 0 ? 0 : err) : efs_done(fd);
}

/* Syncs the file system and tells the modem to re-read its items, as after every write (traced on an X52): the
 * sync, then two DIAG subsystem 0x55 commands (cmd 0x0A with 6 and 4; their meaning isn't public). The sync continues
 * on its own for a while (seconds on an X52 after 40 KiB): the reply carries its token, and "efs_synced" reports when
 * it is done. */
static int write_efs_commit(int fd, const char *in) {
    (void)in;
    uint32_t token = 0;
    int started = efs_sync_start(&token);
    if (started < 0) return efs_fail(fd, "sync", 0);
    unsigned char refresh[13] = { 0x4B, 0x55, 0x0A, 0, 6, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF };
    efs_cmd(refresh, 13);
    refresh[4] = 4;
    efs_cmd(refresh, 13);
    if (started == 2) return write_all(fd, "{\"ok\":true,\"synced\":true}\n", 26);
    if (started == 0) return efs_done(fd);
    char msg[64];
    int len = snprintf(msg, sizeof msg, "{\"ok\":true,\"sync\":%u}\n", token);
    return write_all(fd, msg, (size_t)len);
}

/* Whether the sync for a token is done, per the modem: 1 when it is. */
static int write_efs_synced(int fd, const char *in) {
    struct efs_req q;
    req_begin(&q, EFS_SYNC_STATUS);
    req_u16(&q, efs_next_seq());
    req_u32(&q, (uint32_t)strtoul(strstr(in, "\"sync\":") ? strstr(in, "\"sync\":") + 7 : "0", NULL, 10));
    req_text(&q, "/");
    if (efs_ask(&q) < 11 || efs_i32(7)) return efs_fail(fd, "sync status", 0);
    return efs_rsp[6] == 1 ? write_all(fd, "{\"ok\":true,\"synced\":true}\n", 26) : write_all(fd, "{\"ok\":true,\"synced\":false}\n", 27);
}

/* ── NV items by number ─────────────────────────────────────────────────────────────────────────────────────────
 * DIAG 0x26 reads and 0x27 writes an item: its number, 128 bytes of content, and a status the modem fills in (0 done,
 * 5 never set, 6 no such item, 7 read-only). The second SIM's copy goes through the extended commands of subsystem
 * 0x30 (1 read, 2 write), which take the SIM index after the number. A modem allows item writes only after it gets
 * its service programming code (0x41 and six digits; it replies 1 when correct); until then a write comes back as
 * 0x42 followed by the request. */
#define NV_BYTES 128

/* A reply of [n] bytes that isn't this command's: the modem's refusal, by its first byte. */
static int nv_refused(int fd, int n) {
    if (n < 1) return efs_fail(fd, "no answer", 0);
    char msg[80];
    int len = snprintf(msg, sizeof msg, "{\"ok\":false,\"error\":\"refused\",\"code\":%d}\n", efs_rsp[0]);
    return write_all(fd, msg, (size_t)len);
}

/* Reads (with [data] NULL) or writes item [item] of SIM [sim] (from 0). Returns the reply length; [body] is where its
 * content starts, followed by the status, or 0 when the reply isn't this command's (see nv_refused). */
static int nv_ask(int item, int sim, const unsigned char *data, int size, int *body) {
    unsigned char q[8 + NV_BYTES + 2] = { 0 };
    uint16_t number = (uint16_t)item, context = (uint16_t)sim;
    int head;
    if (sim > 0) {
        q[0] = 0x4B; q[1] = 0x30; q[2] = data ? 2 : 1;
        memcpy(q + 4, &number, 2);
        memcpy(q + 6, &context, 2);
        head = 8;
    } else {
        q[0] = data ? 0x27 : 0x26;
        memcpy(q + 1, &number, 2);
        head = 3;
    }
    if (data) memcpy(q + head, data, (size_t)size);
    int n = efs_cmd(q, head + NV_BYTES + 2);
    *body = n >= head + NV_BYTES + 2 && !memcmp(efs_rsp, q, sim > 0 ? 4 : 1) ? head : 0;
    return n;
}

/* A request's item number and SIM (from 0); 0 when either is missing. */
static int nv_asked(const char *in, int *item, int *sim) {
    long number = asked_number(in, "\"item\":", -1), slot = asked_number(in, "\"sim\":", 0);
    *item = (int)number;
    *sim = (int)slot;
    return number >= 0 && number <= 0xFFFF && slot >= 0 && slot <= 7;
}

static int write_nv_read(int fd, const char *in) {
    int item, sim, body;
    if (!nv_asked(in, &item, &sim)) return efs_fail(fd, "bad item", 0);
    int n = nv_ask(item, sim, NULL, 0, &body);
    if (!body) return nv_refused(fd, n);
    struct said o = { 0 };
    say_text(&o, "{\"ok\":true,\"status\":%d,\"hex\":\"", efs_u16(body + NV_BYTES));
    say_hex(&o, efs_rsp + body, NV_BYTES);
    say_text(&o, "\"}\n");
    return said_send(fd, &o);
}

static int write_nv_write(int fd, const char *in) {
    unsigned char data[NV_BYTES];
    int item, sim, body, size = asked_hex(in, "\"hex\":\"", data, NV_BYTES);
    if (!nv_asked(in, &item, &sim)) return efs_fail(fd, "bad item", 0);
    if (size <= 0) return efs_fail(fd, "bad hex", 0);
    int n = nv_ask(item, sim, data, size, &body);
    if (!body) return nv_refused(fd, n);
    char msg[64];
    int len = snprintf(msg, sizeof msg, "{\"ok\":true,\"status\":%d}\n", efs_u16(body + NV_BYTES));
    return write_all(fd, msg, (size_t)len);
}

static int write_spc(int fd, const char *in) {
    const char *code = strstr(in, "\"code\":\"");
    unsigned char q[7] = { 0x41 };
    if (!code) return efs_fail(fd, "no code", 0);
    code += 8;
    for (int i = 0; i < 6; i++) {
        if (code[i] < '0' || code[i] > '9') return efs_fail(fd, "the code is six digits", 0);
        q[1 + i] = (unsigned char)code[i];
    }
    if (code[6] != '"') return efs_fail(fd, "the code is six digits", 0);
    int n = efs_cmd(q, 7);
    memset(q, 0, sizeof q);
    if (n < 2 || efs_rsp[0] != 0x41) return nv_refused(fd, n);
    return efs_rsp[1] == 1 ? write_all(fd, "{\"ok\":true,\"unlocked\":true}\n", 28) : write_all(fd, "{\"ok\":true,\"unlocked\":false}\n", 29);
}

/* ── Raw packets ────────────────────────────────────────────────────────────────────────────────────────────── */

static int write_packet(int fd, const char *in) {
    unsigned char q[2048];
    int size = asked_hex(in, "\"hex\":\"", q, sizeof q);
    if (size <= 0) return efs_fail(fd, "bad hex", 0);
    int n = efs_cmd(q, size);
    if (n < 0) return efs_fail(fd, "no answer", 0);
    struct said o = { 0 };
    say_text(&o, "{\"ok\":true,\"hex\":\"");
    say_hex(&o, efs_rsp, (size_t)n);
    say_text(&o, "\"}\n");
    return said_send(fd, &o);
}

#endif
