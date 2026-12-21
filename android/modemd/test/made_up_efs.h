/*
 * made_up_efs.h: the fake modem (in-memory EFS, NV items, SPC) and scenarios shared by efs_test.c and qrtr_test.c, so
 * both transports must give the same results. Included after efira-diagd.c; tests pass command packets to
 * modem_answers().
 */

/* ── The fake modem ─────────────────────────────────────────────────────────────────────────────────────────── */

enum { GONE, REGULAR, FOLDER, LINK, ITEM };
struct node { int kind, size, mode; char path[200]; unsigned char *data; };
static struct node nodes[400];
static struct { int used; char path[200]; } dirs[8];
static struct { int node, writing; } files[8];

/* Quirks a scenario can switch on. */
static int items_whole, no_lstat, subsystem = 0x13, piece = 4096, dir_dies_at, spc_given, sent, nothing_to_sync, status_asks, mode_set = -1;
static int space_shift, space_odd;              /* STATFS numbers 4 bytes later; invalid numbers */
static unsigned char nv[2][2][128];             /* items 10 and 11 of each SIM */
static int nv_set[2][2];
/* EFS2 DIAG caches the last reply to a sequenced command and replays it when the exact request (same sequence number)
 * repeats; any other EFS command clears the slot. */
static unsigned char dup_req[4096], dup_rsp[4096];
static int dup_req_n, dup_rsp_n;

static struct node *find(const char *path) {
    for (int i = 0; i < 400; i++) if (nodes[i].kind != GONE && !strcmp(nodes[i].path, path)) return &nodes[i];
    return NULL;
}

static struct node *make(const char *path, int kind, const void *data, int size) {
    struct node *n = find(path);
    for (int i = 0; !n && i < 400; i++) if (nodes[i].kind == GONE) n = &nodes[i];
    assert(n);
    free(n->data);
    n->kind = kind;
    n->size = size;
    n->mode = kind == FOLDER ? 040777 : kind == LINK ? 0120777 : kind == ITEM ? 0160666 : 0100666;
    snprintf(n->path, sizeof n->path, "%s", path);
    n->data = malloc((size_t)size + 1);
    if (size) memcpy(n->data, data, (size_t)size);
    return n;
}

static int parent_there(const char *path) {
    char up[200];
    snprintf(up, sizeof up, "%s", path);
    char *slash = strrchr(up, '/');
    if (slash == up) return 1;
    *slash = 0;
    struct node *n = find(up);
    return n && n->kind == FOLDER;
}

/* True if [path] is directly inside [dir]. */
static int child_of(const char *path, const char *dir) {
    size_t len = strlen(dir);
    if (!strcmp(dir, "/")) return path[0] == '/' && path[1] && !strchr(path + 1, '/');
    return !strncmp(path, dir, len) && path[len] == '/' && path[len + 1] && !strchr(path + len + 1, '/');
}

static void put32(unsigned char *b, int at, int32_t v) { memcpy(b + at, &v, 4); }
static int32_t get32(const unsigned char *b, int at) { int32_t v; memcpy(&v, b + at, 4); return v; }

/* Writes the answer to an EFS command into [a]; returns its length. */
static int efs_exec(const unsigned char *q, int n, unsigned char *a) {
    memset(a, 0, 600);
    memcpy(a, q, 4);
    const char *path = (const char *)q + 4;
    struct node *node;
    switch (q[2]) {
    case EFS_OPEN: {
        path = (const char *)q + 12;
        int flags = get32(q, 4);
        node = find(path);
        if (node && node->kind == LINK) node = find((const char *)node->data);
        if (node && node->kind == ITEM && items_whole) node = NULL;
        if (!node && (flags & 0x40) && parent_there(path) && !find(path)) node = make(path, REGULAR, "", 0);
        if (!node || node->kind == FOLDER) { put32(a, 4, -1); put32(a, 8, node ? 21 : 2); return 12; }
        if (flags & 0x200) node->size = 0;
        int slot = 0;
        while (files[slot].node) slot++;
        files[slot].node = (int)(node - nodes) + 1;
        put32(a, 4, slot);
        return 12;
    }
    case EFS_CLOSE:
        files[get32(q, 4)].node = 0;
        return 8;
    case EFS_READ: {
        node = &nodes[files[get32(q, 4)].node - 1];
        int want = get32(q, 8), at = get32(q, 12), left = node->size - at;
        if (want > piece) want = piece;
        if (left < 0) left = 0;
        if (want > left) want = left;
        memcpy(a + 4, q + 4, 4);
        put32(a, 8, at);
        put32(a, 12, want);
        memcpy(a + 20, node->data + at, (size_t)want);
        return 20 + want;
    }
    case EFS_WRITE: {
        node = &nodes[files[get32(q, 4)].node - 1];
        int at = get32(q, 8), size = n - 12;
        if (at + size > node->size) {
            node->data = realloc(node->data, (size_t)(at + size) + 1);
            node->size = at + size;
        }
        memcpy(node->data + at, q + 12, (size_t)size);
        put32(a, 8, at);
        put32(a, 12, size);
        return 20;
    }
    case EFS_READLINK:
        node = find(path);
        if (!node || node->kind != LINK) { put32(a, 4, node ? 22 : 2); return 8; }
        memcpy(a + 8, node->data, (size_t)node->size + 1);
        return 8 + node->size + 1;
    case EFS_UNLINK:
        node = find(path);
        if (!node || node->kind == FOLDER) put32(a, 4, node ? 21 : 2);
        else node->kind = GONE;
        return 8;
    case EFS_MKDIR:
        path = (const char *)q + 6;
        if (find(path)) put32(a, 4, 17);
        else if (!parent_there(path)) put32(a, 4, 2);
        else make(path, FOLDER, "", 0);
        return 8;
    case EFS_RMDIR: {
        node = find(path);
        int full = 0;
        for (int i = 0; i < 400; i++) if (nodes[i].kind != GONE && child_of(nodes[i].path, path)) full = 1;
        if (!node || node->kind != FOLDER) put32(a, 4, node ? 20 : 2);
        else if (full) put32(a, 4, 39);
        else node->kind = GONE;
        return 8;
    }
    case EFS_OPENDIR: {
        node = find(path);
        if (strcmp(path, "/") && (!node || node->kind != FOLDER)) { put32(a, 8, node ? 20 : 2); return 12; }
        int slot = 1;
        while (dirs[slot].used) slot++;
        dirs[slot].used = 1;
        snprintf(dirs[slot].path, sizeof dirs[slot].path, "%s", path);
        put32(a, 4, slot);
        return 12;
    }
    case EFS_READDIR: {
        int slot = get32(q, 4), seq = get32(q, 8), seen = 0;
        if (dir_dies_at && seq >= dir_dies_at) return 0;
        memcpy(a + 4, q + 4, 8);
        for (int i = 0; i < 400; i++) {
            if (nodes[i].kind == GONE || !child_of(nodes[i].path, dirs[slot].path) || ++seen != seq) continue;
            node = &nodes[i];
            put32(a, 16, node->kind == REGULAR ? 0 : node->kind == FOLDER ? 1 : node->kind == LINK ? 2 : 15);
            put32(a, 20, node->mode);
            put32(a, 24, node->size);
            put32(a, 32, 1700000000 + i);
            const char *name = strrchr(node->path, '/') + 1;
            memcpy(a + 40, name, strlen(name) + 1);
            return 40 + (int)strlen(name) + 1;
        }
        return 41;                              /* no name: end of directory */
    }
    case EFS_CLOSEDIR:
        dirs[get32(q, 4)].used = 0;
        return 8;
    case EFS_LSTAT:
        if (no_lstat) return -1;
        /* fall through */
    case EFS_STAT:
        node = find(path);
        if (node && node->kind == LINK && q[2] == EFS_STAT) node = find((const char *)node->data);
        if (!node) { put32(a, 4, 2); return 8; }
        put32(a, 8, node->mode);
        if (q[2] == EFS_LSTAT) {                /* no size, no links */
            put32(a, 16, 1700000000);
            return 24;
        }
        put32(a, 12, node->size);
        put32(a, 16, 1);
        put32(a, 24, 1700000000);
        return 32;
    case EFS_CHMOD: {
        uint16_t bits;
        memcpy(&bits, q + 4, 2);
        node = find((const char *)q + 6);
        if (!node) put32(a, 4, 2);
        else node->mode = (node->mode & ~07777) | bits;
        return 8;
    }
    case EFS_STATFS: {
        int at = 20 + space_shift;
        if (strcmp(path, "/") && !find(path)) { put32(a, 4, 2); return 8; }
        put32(a, 8, 9);                         /* the id */
        memcpy(a + 12, "EFS2", 4);
        put32(a, at, space_odd ? 500 : 512);
        put32(a, at + 4, 5118);
        put32(a, at + 8, 2044);
        put32(a, at + 12, 2040);
        return at + 28;
    }
    case EFS_PUT: {
        int size = get32(q, 4);
        path = (const char *)q + 14 + size;
        node = find(path);
        if (node || !parent_there(path)) memcpy(a + 6, &(int32_t){ node ? 17 : 2 }, 4);
        else make(path, ITEM, q + 14, size);
        memcpy(a + 4, q + 12, 2);
        return 10;
    }
    case EFS_GET: {
        int size = get32(q, 4);
        path = (const char *)q + 14;
        node = find(path);
        if (!node || node->kind != ITEM || node->size != size) { put32(a, 8, node ? 34 : 2); return 14; }
        put32(a, 4, size);
        memcpy(a + 12, q + 12, 2);
        memcpy(a + 14, node->data, (size_t)size);
        return 14 + size;
    }
    case EFS_SYNC:
        memcpy(a + 4, q + 4, 2);
        memcpy(a + 6, &(int32_t){ 77 }, 4);
        if (nothing_to_sync) memcpy(a + 10, &(int32_t){ 306 }, 4);
        return 14;
    case EFS_SYNC_STATUS:
        assert(get32(q, 6) == 77);
        memcpy(a + 4, q + 4, 2);
        a[6] = ++status_asks >= 2;
        return 11;
    }
    return -1;
}

static int efs_answer(const unsigned char *q, int n, unsigned char *a) {
    int sequenced = q[2] == EFS_PUT || q[2] == EFS_GET || q[2] == EFS_SYNC || q[2] == EFS_SYNC_STATUS;
    if (sequenced && n == dup_req_n && !memcmp(q, dup_req, (size_t)n)) {
        memcpy(a, dup_rsp, (size_t)dup_rsp_n);
        return dup_rsp_n;
    }
    dup_req_n = 0;
    int length = efs_exec(q, n, a);
    if (sequenced && length > 0 && n <= (int)sizeof dup_req && length <= (int)sizeof dup_rsp) {
        memcpy(dup_req, q, (size_t)n);
        dup_req_n = n;
        memcpy(dup_rsp, a, (size_t)length);
        dup_rsp_n = length;
    }
    return length;
}

/* Writes the modem's answer to a command packet into [buf]; returns its length, 0 for no answer. */
static int modem_answers(unsigned char *req, int n, unsigned char *buf) {
    int length = -1;
    sent++;
    if (req[0] == 0x4B && (req[1] == 0x13 || req[1] == 0x3E)) {
        if (req[1] == subsystem) length = efs_answer(req, n, buf);
    } else if (req[0] == 0x4B && req[1] == 0x55) {
        memcpy(buf, req, 4);
        length = 5;
    } else if (req[0] == 0x41) {
        buf[0] = 0x41;
        buf[1] = spc_given = n == 7 && !memcmp(req + 1, "123456", 6);
        length = 2;
    } else if (req[0] == 0x26 || req[0] == 0x27 || (req[0] == 0x4B && req[1] == 0x30)) {
        int wide = req[0] == 0x4B, head = wide ? 8 : 3, write = wide ? req[2] == 2 : req[0] == 0x27;
        int sim = wide ? req[6] : 0, item = req[wide ? 4 : 1] - 10;
        assert(n == head + 130);
        if (write && !spc_given) {              /* locked: the request echoed after 0x42 */
            buf[0] = 0x42;
            memcpy(buf + 1, req, 16);
            length = 17;
        } else {
            memcpy(buf, req, (size_t)n);
            uint16_t status = item < 0 || item > 1 ? 6 : write || nv_set[sim][item] ? 0 : 5;
            if (!status && write) { memcpy(nv[sim][item], req + head, 128); nv_set[sim][item] = 1; }
            if (!status && !write) memcpy(buf + head, nv[sim][item], 128);
            memcpy(buf + head + 128, &status, 2);
            length = n;
        }
    } else if (req[0] == 0x29 && n == 3) {      /* operating mode: stored and echoed */
        mode_set = req[1];
        memcpy(buf, req, 3);
        length = 3;
    } else if (req[0] == 0x7C) {                /* echoed with the bytes after the code reversed */
        buf[0] = req[0];
        for (int i = 1; i < n; i++) buf[i] = req[n - i];
        length = n;
    }
    if (length < 0) {                           /* unknown command: 0x13 */
        buf[0] = 0x13;
        memcpy(buf + 1, req, n < 16 ? (size_t)n : 16);
        length = 1 + (n < 16 ? n : 16);
    }
    return length;
}

/* ── The app's side ─────────────────────────────────────────────────────────────────────────────────────────── */

static int pair[2];
static struct client app;
static char *said;

/* Lets the helper read whatever is pending. */
static void hear(long *asked) {
    struct pollfd waits = { .fd = pair[0], .events = POLLIN };
    while (poll(&waits, 1, 0) > 0) {
        client_read(&app, asked);
        assert(app.fd >= 0);
    }
}

/* Sends one line to the helper; returns its answer line (valid until the next call). */
static const char *ask(const char *format, ...) {
    static char line[70000];
    va_list ap;
    va_start(ap, format);
    int n = vsnprintf(line, sizeof line - 1, format, ap);
    va_end(ap);
    assert(n > 0 && (size_t)n < sizeof line - 1);
    line[n++] = '\n';
    long asked = 0;
    size_t got = 0, room = 400000;
    free(said);
    said = malloc(room);
    for (int at = 0; at < n || !got || said[got - 1] != '\n';) {
        if (at < n) {
            ssize_t k = write(pair[1], line + at, (size_t)(n - at) < 4096 ? (size_t)(n - at) : 4096);
            assert(k > 0);
            at += (int)k;
        }
        hear(&asked);
        ssize_t k = recv(pair[1], said + got, room - got - 1, MSG_DONTWAIT);
        if (k > 0) got += (size_t)k;
    }
    said[got] = 0;
    return said;
}

static void expect(const char *got, const char *wanted) {
    if (strstr(got, wanted)) return;
    printf("%.300s\n  instead of\n%s\n", got, wanted);
    exit(1);
}

static void refuse(const char *got) { expect(got, "\"ok\":false"); }

/* The bytes in hex, as the helper writes them. */
static const char *hex(const void *bytes, int n) {
    static char text[4][70000];
    static int turn;
    char *out = text[turn++ & 3];
    for (int i = 0; i < n; i++) snprintf(out + 2 * i, 3, "%02x", ((const unsigned char *)bytes)[i]);
    out[2 * n] = 0;
    return out;
}

/* Connects the app's end of the helper socket and creates the starting files. */
static void stage(void) {
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
    int room = 1 << 20;
    for (int i = 0; i < 2; i++) {
        setsockopt(pair[i], SOL_SOCKET, SO_SNDBUF, &room, sizeof room);
        setsockopt(pair[i], SOL_SOCKET, SO_RCVBUF, &room, sizeof room);
    }
    app.fd = pair[0];

    make("/nv", FOLDER, "", 0);
    make("/nv/item_files", FOLDER, "", 0);
    make("/nv/item_files/mode", ITEM, "\x05\x00", 2);
    make("/nv/item_files/odd \"name\"", REGULAR, "?", 1);
    make("/nv/item_files/to_mode", LINK, "/nv/item_files/mode", 19);
    find("/nv/item_files/to_mode")->data[19] = 0;
    make("/nv/item_files/plain", REGULAR, "plain", 5);
    make("/nv/item_files/modem", FOLDER, "", 0);
    make("/policyman", FOLDER, "", 0);
}

static void reading(void) {
    expect(ask("{\"cmd\":\"efs_ls\",\"path\":\"/\"}"), "{\"ok\":true,\"entries\":[{\"n\":\"nv\",\"t\":1,\"s\":0,\"m\":16895,\"d\":1700000000}");
    const char *listed = ask("{\"cmd\":\"efs_ls\",\"path\":\"\\/nv\\/item_files\"}");     /* the app writes / as \/ */
    expect(listed, "{\"n\":\"mode\",\"t\":15,\"s\":2,\"m\":57782,");
    expect(listed, "{\"n\":\"odd \\\"name\\\"\",\"t\":0,");
    expect(listed, "{\"n\":\"to_mode\",\"t\":2,\"s\":19,\"m\":41471,\"d\":1700000004,\"l\":\"/nv/item_files/mode\"}");
    assert(!strstr(listed, "cut"));
    expect(ask("{\"cmd\":\"efs_ls\",\"path\":\"/none\"}"), "{\"ok\":false,\"error\":\"opendir\",\"errno\":2}");
    refuse(ask("{\"cmd\":\"efs_ls\",\"path\":\"nv\"}"));

    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/mode\"}"), "{\"ok\":true,\"size\":2,\"end\":true,\"how\":\"open\",\"hex\":\"0500\"}");
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/none\"}"), "{\"ok\":false,\"error\":\"open\",\"errno\":2}");
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/to_mode\"}"), "\"hex\":\"0500\"");

    /* A long file: whole, in the modem's small pieces, and from an offset. */
    static unsigned char big[150000];
    for (int i = 0; i < 150000; i++) big[i] = (unsigned char)(i * 7 + i / 251);
    make("/big", REGULAR, big, 150000);
    for (piece = 4096; piece >= 100; piece -= 3996) {
        const char *first = ask("{\"cmd\":\"efs_read\",\"path\":\"/big\",\"max\":65536}");
        expect(first, "{\"ok\":true,\"size\":65536,\"end\":false,\"how\":\"open\",\"hex\":\"");
        assert(!strncmp(strstr(first, "\"hex\":\"") + 7, hex(big, 65536), 131072));
        const char *last = ask("{\"cmd\":\"efs_read\",\"path\":\"/big\",\"max\":65536,\"at\":131072}");
        expect(last, "{\"ok\":true,\"size\":18928,\"end\":true,");
        assert(!strncmp(strstr(last, "\"hex\":\"") + 7, hex(big + 131072, 18928), 37856));
    }
    piece = 4096;
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/big\",\"max\":100,\"at\":150000}"), "{\"ok\":true,\"size\":0,\"end\":true,");

    expect(ask("{\"cmd\":\"efs_stat\",\"path\":\"/big\"}"), "{\"ok\":true,\"mode\":33206,\"size\":150000,\"links\":1,\"atime\":0,\"mtime\":1700000000,\"ctime\":0,\"how\":\"lstat\"}");
    expect(ask("{\"cmd\":\"efs_stat\",\"path\":\"/nv/item_files/to_mode\"}"), "\"mode\":41471,\"size\":2,\"links\":1,\"atime\":0,\"mtime\":1700000000,\"ctime\":0,\"how\":\"lstat\",\"link\":\"/nv/item_files/mode\"}");
    expect(ask("{\"cmd\":\"efs_stat\",\"path\":\"/none\"}"), "{\"ok\":false,\"error\":\"stat\",\"errno\":2}");

    /* STATFS: the four numbers at the usual offset, 4 bytes later, and invalid. */
    expect(ask("{\"cmd\":\"efs_space\"}"), "{\"ok\":true,\"block\":512,\"blocks\":5118,\"avail\":2044,\"free\":2040,\"hex\":\"090000004546533200000000000200" "00fe130000fc070000f8070000");
    space_shift = 4;
    expect(ask("{\"cmd\":\"efs_space\",\"path\":\"/nv\"}"), "{\"ok\":true,\"block\":512,\"blocks\":5118,\"avail\":2044,\"free\":2040,\"hex\":\"0900000045465332000000000000000000020000fe13");
    space_odd = 1;
    expect(ask("{\"cmd\":\"efs_space\"}"), "{\"ok\":true,\"hex\":\"09000000454653320000000000000000f4010000fe13");
    space_shift = space_odd = 0;
    expect(ask("{\"cmd\":\"efs_space\",\"path\":\"/none\"}"), "{\"ok\":false,\"error\":\"statfs\",\"errno\":2}");

    /* A modem without LSTAT: STAT, with the link target from READLINK. */
    no_lstat = 1;
    expect(ask("{\"cmd\":\"efs_stat\",\"path\":\"/nv/item_files/to_mode\"}"), "\"mode\":57782,\"size\":2,\"links\":1,\"atime\":0,\"mtime\":1700000000,\"ctime\":0,\"how\":\"stat\",\"link\":\"/nv/item_files/mode\"}");
    expect(ask("{\"cmd\":\"efs_stat\",\"path\":\"/big\"}"), "\"size\":150000,\"links\":1,\"atime\":0,\"mtime\":1700000000,\"ctime\":0,\"how\":\"stat\"}");
    no_lstat = 0;

    /* A modem that returns item files only whole (GET): by the listed size, else by STAT's. */
    items_whole = 1;
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/mode\",\"size\":2}"), "{\"ok\":true,\"size\":2,\"end\":true,\"how\":\"get\",\"hex\":\"0500\"}");
    /* A second GET without other EFS commands between them must still use a new sequence number and read fresh bytes. */
    find("/nv/item_files/mode")->data[0] = 6;
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/mode\",\"size\":2}"), "{\"ok\":true,\"size\":2,\"end\":true,\"how\":\"get\",\"hex\":\"0600\"}");
    find("/nv/item_files/mode")->data[0] = 5;
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/mode\"}"), "\"how\":\"get\",\"hex\":\"0500\"}");
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/mode\",\"size\":3}"), "{\"ok\":false,\"error\":\"open\",\"errno\":2}");
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/none\"}"), "{\"ok\":false,\"error\":\"open\",\"errno\":2}");
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/plain\"}"), "\"how\":\"open\",\"hex\":\"706c61696e\"}");
    items_whole = 0;

    /* The modem stops answering mid-directory: the entries so far are returned, marked "cut". */
    dir_dies_at = 3;
    listed = ask("{\"cmd\":\"efs_ls\",\"path\":\"/nv/item_files\"}");
    expect(listed, "\"n\":\"mode\"");
    expect(listed, "],\"cut\":true}");
    dir_dies_at = 0;

    /* A directory of 300 long names: listed whole, not cut. */
    char path[64];
    make("/many", FOLDER, "", 0);
    for (int i = 0; i < 300; i++) {
        snprintf(path, sizeof path, "/many/a_rather_long_name_of_an_item_file_%03d", i);
        make(path, ITEM, "x", 1);
    }
    listed = ask("{\"cmd\":\"efs_ls\",\"path\":\"/many\"}");
    expect(listed, "_299\",\"t\":15,\"s\":1,");
    assert(!strstr(listed, "cut") && strlen(listed) > 20000);
    for (int i = 0; i < 300; i++) {
        snprintf(path, sizeof path, "/many/a_rather_long_name_of_an_item_file_%03d", i);
        find(path)->kind = GONE;
    }
    find("/many")->kind = GONE;
}

static void writing(void) {
    /* Without "wide": only small files under the NV items. */
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/nv/item_files/modem/new/one\",\"hex\":\"01\"}"), "{\"ok\":true,\"size\":1}");
    assert(find("/nv/item_files/modem/new/one")->kind == ITEM && find("/nv/item_files/modem/new")->kind == FOLDER);
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/nv/item_files/modem/new/one\",\"hex\":\"0203\",\"kind\":\"file\"}"), "{\"ok\":true,\"size\":2}");
    assert(find("/nv/item_files/modem/new/one")->kind == REGULAR && find("/nv/item_files/modem/new/one")->size == 2);
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/nv/item_files/modem/new/one\",\"hex\":\"04\"}"), "{\"ok\":true,\"size\":1}");
    assert(find("/nv/item_files/modem/new/one")->kind == ITEM && find("/nv/item_files/modem/new/one")->data[0] == 4);
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/x\",\"hex\":\"01\"}"), "path not allowed");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/nv/item_files/../x\",\"hex\":\"01\"}"), "path not allowed");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/nv/item_files/x\",\"hex\":\"\"}"), "bad size");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/nv/item_files/x\",\"hex\":\"0g\"}"), "bad hex");
    static unsigned char big[40000];
    for (int i = 0; i < 40000; i++) big[i] = (unsigned char)(i * 13 + i / 97);
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/nv/item_files/x\",\"hex\":\"%s\"}", hex(big, 513)), "bad hex");
    expect(ask("{\"cmd\":\"efs_delete\",\"path\":\"/policyman/x\"}"), "path not allowed");
    expect(ask("{\"cmd\":\"efs_delete\",\"path\":\"/nv/item_files/modem/new/one\"}"), "{\"ok\":true}");
    /* Deleting a missing file succeeds. */
    expect(ask("{\"cmd\":\"efs_delete\",\"path\":\"/nv/item_files/modem/new/one\"}"), "{\"ok\":true}");
    assert(!find("/nv/item_files/modem/new/one"));
    expect(ask("{\"cmd\":\"efs_mkdir\",\"path\":\"/nv/item_files/dir\"}"), "path not allowed");

    /* With "wide": any path, a long file in pieces. */
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/deep/er/file.xml\",\"hex\":\"%s\",\"kind\":\"file\",\"wide\":true}", hex(big, 16384)), "{\"ok\":true,\"size\":16384}");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/deep/er/file.xml\",\"hex\":\"%s\",\"kind\":\"file\",\"wide\":true,\"at\":16384}", hex(big + 16384, 16384)), "{\"ok\":true,\"size\":16384}");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/deep/er/file.xml\",\"hex\":\"%s\",\"kind\":\"file\",\"wide\":true,\"at\":32768}", hex(big + 32768, 7232)), "{\"ok\":true,\"size\":7232}");
    struct node *file = find("/policyman/deep/er/file.xml");
    assert(file && file->kind == REGULAR && file->size == 40000 && !memcmp(file->data, big, 40000));
    /* Rewriting truncates to the new length; an empty file is allowed. */
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/deep/er/file.xml\",\"hex\":\"616263\",\"kind\":\"file\",\"wide\":true}"), "{\"ok\":true,\"size\":3}");
    file = find("/policyman/deep/er/file.xml");
    assert(file->size == 3 && !memcmp(file->data, "abc", 3));
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/empty\",\"hex\":\"\",\"kind\":\"file\",\"wide\":true}"), "{\"ok\":true,\"size\":0}");
    assert(find("/policyman/empty")->size == 0);
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/item\",\"hex\":\"\",\"wide\":true}"), "bad size");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/item\",\"hex\":\"%s\",\"wide\":true}", hex(big, 2049)), "bad size");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/item\",\"hex\":\"%s\",\"wide\":true}", hex(big, 2048)), "{\"ok\":true,\"size\":2048}");
    assert(find("/policyman/item")->kind == ITEM && !memcmp(find("/policyman/item")->data, big, 2048));
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/item\",\"hex\":\"01\",\"wide\":true,\"at\":4}"), "bad size");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman//x\",\"hex\":\"01\",\"wide\":true}"), "path not allowed");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/dir/\",\"hex\":\"01\",\"wide\":true}"), "path not allowed");
    expect(ask("{\"cmd\":\"efs_write\",\"path\":\"/policyman/x\",\"hex\":\"%s\",\"kind\":\"file\",\"wide\":true}", hex(big, 16385)), "bad hex");

    expect(ask("{\"cmd\":\"efs_mkdir\",\"path\":\"/made/here\",\"wide\":true}"), "{\"ok\":true}");
    expect(ask("{\"cmd\":\"efs_mkdir\",\"path\":\"/made/here\",\"wide\":true}"), "{\"ok\":true}");
    assert(find("/made/here")->kind == FOLDER);
    expect(ask("{\"cmd\":\"efs_delete\",\"path\":\"/made\",\"dir\":true,\"wide\":true}"), "{\"ok\":false,\"error\":\"rmdir\",\"errno\":39}");
    expect(ask("{\"cmd\":\"efs_delete\",\"path\":\"/made/here\",\"dir\":true,\"wide\":true}"), "{\"ok\":true}");
    expect(ask("{\"cmd\":\"efs_delete\",\"path\":\"/made\",\"dir\":true,\"wide\":true}"), "{\"ok\":true}");
    assert(!find("/made"));
    expect(ask("{\"cmd\":\"efs_delete\",\"path\":\"/policyman/empty\",\"wide\":true}"), "{\"ok\":true}");
    assert(!find("/policyman/empty"));

    /* chmod on a file, an item, a directory: only with "wide", and only the permission bits change. */
    expect(ask("{\"cmd\":\"efs_chmod\",\"path\":\"/policyman/item\",\"mode\":292,\"wide\":true}"), "{\"ok\":true}");
    assert(find("/policyman/item")->mode == 0160444 && find("/policyman/item")->kind == ITEM);
    expect(ask("{\"cmd\":\"efs_chmod\",\"path\":\"/policyman/deep\",\"mode\":493,\"wide\":true}"), "{\"ok\":true}");
    assert(find("/policyman/deep")->mode == 040755);
    expect(ask("{\"cmd\":\"efs_chmod\",\"path\":\"/policyman/deep/er/file.xml\",\"mode\":0,\"wide\":true}"), "{\"ok\":true}");
    assert(find("/policyman/deep/er/file.xml")->mode == 0100000);
    expect(ask("{\"cmd\":\"efs_chmod\",\"path\":\"/policyman/none\",\"mode\":438,\"wide\":true}"), "{\"ok\":false,\"error\":\"chmod\",\"errno\":2}");
    expect(ask("{\"cmd\":\"efs_chmod\",\"path\":\"/policyman/item\",\"mode\":438}"), "path not allowed");
    expect(ask("{\"cmd\":\"efs_chmod\",\"path\":\"/nv/item_files/mode\",\"mode\":438}"), "path not allowed");
    expect(ask("{\"cmd\":\"efs_chmod\",\"path\":\"/policyman/item\",\"wide\":true}"), "bad mode");
    expect(ask("{\"cmd\":\"efs_chmod\",\"path\":\"/policyman/item\",\"mode\":4096,\"wide\":true}"), "bad mode");
    assert(find("/policyman/item")->mode == 0160444);

    /* Commit: the sync plus its two follow-up commands, and a token to poll with. Back-to-back SYNC and SYNC_STATUS
     * calls must use fresh sequence numbers so the modem's duplicate-request cache does not replay a stale answer. */
    int before = sent;
    expect(ask("{\"cmd\":\"efs_commit\"}"), "{\"ok\":true,\"sync\":77}\n");
    assert(sent - before == 3);
    nothing_to_sync = 1;
    expect(ask("{\"cmd\":\"efs_commit\"}"), "{\"ok\":true,\"synced\":true}\n");
    nothing_to_sync = 0;
    expect(ask("{\"cmd\":\"efs_commit\"}"), "{\"ok\":true,\"sync\":77}\n");
    expect(ask("{\"cmd\":\"efs_synced\",\"sync\":77}"), "{\"ok\":true,\"synced\":false}");
    expect(ask("{\"cmd\":\"efs_synced\",\"sync\":77}"), "{\"ok\":true,\"synced\":true}");
    nothing_to_sync = 1;
    expect(ask("{\"cmd\":\"efs_commit\"}"), "{\"ok\":true,\"synced\":true}\n");
}

static void items_by_number(void) {
    char zeros[257];
    memset(zeros, '0', 256);
    zeros[256] = 0;
    expect(ask("{\"cmd\":\"nv_read\",\"item\":10}"), "{\"ok\":true,\"status\":5,\"hex\":\"");
    expect(ask("{\"cmd\":\"nv_read\",\"item\":99}"), "{\"ok\":true,\"status\":6,");
    refuse(ask("{\"cmd\":\"nv_read\"}"));
    expect(ask("{\"cmd\":\"nv_write\",\"item\":10,\"hex\":\"0a0b\"}"), "{\"ok\":false,\"error\":\"refused\",\"code\":66}");
    expect(ask("{\"cmd\":\"spc\",\"code\":\"000000\"}"), "{\"ok\":true,\"unlocked\":false}");
    expect(ask("{\"cmd\":\"spc\",\"code\":\"12345\"}"), "the code is six digits");
    expect(ask("{\"cmd\":\"spc\",\"code\":\"1234567\"}"), "the code is six digits");
    expect(ask("{\"cmd\":\"spc\",\"code\":\"123456\"}"), "{\"ok\":true,\"unlocked\":true}");
    expect(ask("{\"cmd\":\"nv_write\",\"item\":10,\"hex\":\"0a0b\"}"), "{\"ok\":true,\"status\":0}");
    expect(ask("{\"cmd\":\"nv_write\",\"item\":11,\"hex\":\"0c\",\"sim\":1}"), "{\"ok\":true,\"status\":0}");
    char wanted[300];
    snprintf(wanted, sizeof wanted, "{\"ok\":true,\"status\":0,\"hex\":\"0a0b%.252s\"}", zeros);
    expect(ask("{\"cmd\":\"nv_read\",\"item\":10}"), wanted);
    expect(ask("{\"cmd\":\"nv_read\",\"item\":10,\"sim\":1}"), "{\"ok\":true,\"status\":5,");
    snprintf(wanted, sizeof wanted, "{\"ok\":true,\"status\":0,\"hex\":\"0c%.254s\"}", zeros);
    expect(ask("{\"cmd\":\"nv_read\",\"item\":11,\"sim\":1}"), wanted);
    expect(ask("{\"cmd\":\"nv_read\",\"item\":11}"), "{\"ok\":true,\"status\":5,");
    refuse(ask("{\"cmd\":\"nv_write\",\"item\":10,\"hex\":\"\"}"));

    expect(ask("{\"cmd\":\"packet\",\"hex\":\"7c010203\"}"), "{\"ok\":true,\"hex\":\"7c030201\"}");
    /* 0x13: the modem's "bad command" answer. */
    expect(ask("{\"cmd\":\"packet\",\"hex\":\"7e01\"}"), "{\"ok\":true,\"hex\":\"137e01\"}");
    refuse(ask("{\"cmd\":\"packet\",\"hex\":\"7c0\"}"));
    refuse(ask("{\"cmd\":\"packet\"}"));
}

/* A modem with EFS on the alternate subsystem (0x3E): detected by the first command. */
static void alternate_subsystem(void) {
    subsystem = 0x3E;
    efs_settled = 0;
    efs_subsystem = 0x13;
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/mode\"}"), "\"how\":\"open\",\"hex\":\"0500\"}");
    assert(efs_subsystem == 0x3E && efs_settled);
    expect(ask("{\"cmd\":\"efs_ls\",\"path\":\"/policyman\"}"), "\"n\":\"deep\"");
}

/* A line longer than any request is dropped and the next one answered. */
static void long_line(void) {
    static char flood[70001];
    memset(flood, 'a', 70000);
    assert(write(pair[1], flood, 70000) == 70000);
    long asked = 0;
    hear(&asked);
    assert(write(pair[1], "\n", 1) == 1);
    hear(&asked);
    char left[256];
    ssize_t k = recv(pair[1], left, sizeof left - 1, MSG_DONTWAIT);     /* the flood's tail: not a command */
    assert(k > 0);
    expect(ask("{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/mode\"}"), "\"hex\":\"0500\"}");
}
