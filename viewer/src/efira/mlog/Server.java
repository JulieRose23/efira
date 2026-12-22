package efira.mlog;

import com.efira.app.modem.log.LogFormat;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * efira.app/viewer (Efira Viewer; nginx redirects efira.app/mlog here): modem logs looked at in a
 * browser, read by the app's own code ({@link Worker}).
 *
 * <pre>
 * GET  /viewer                 — the page: a .mlog picked on it is read and shown, and kept nowhere (/mlog too)
 * GET  /viewer/&lt;id&gt;            — the page of a link the app made: its password, then the log (/mlog/&lt;id&gt; too)
 * POST /api/mlog               — the app: a log, its password and how long to keep it (X-Efira-Keep, hours)
 *                                → {"id", "url", "key", "expires"}
 * POST /api/mlog/view          — the page: a log to look at → {"token", "name"}
 * POST /api/mlog/iphone        — the page: an iPhone's baseband trace out of a sysdiagnose ({@link Iphone}) → the same
 * POST /api/mlog/&lt;id&gt;/open     — the page: {"password"} → {"token", "name", "expires"}
 * POST /api/mlog/&lt;id&gt;/delete   — the app: the link's key (X-Efira-Key) → 204, the link is gone
 * GET  /api/mlog/log           — the log read in (X-Efira-Token): header, span, messages, events
 * GET  /api/mlog/m/&lt;n&gt;         — message n: its header, fields and bytes
 * GET  /api/mlog/series        — the charts' numbers a SIM at a time, and the places for the map
 * GET  /api/mlog/at/&lt;ms&gt;       — the "Modem" page at that moment: each SIM's cells and the modem's own figures;
 *                                with ?pages=1 or 2 what that SIM's other pages read then (sessions, accesses, the call…)
 * GET  /api/mlog/file          — the .mlog itself, to download or open in the app
 * </pre>
 *
 * On efira.app it listens on 127.0.0.1 behind nginx (limits, body sizes, the page's CSP, the static files). A link's log is
 * kept sealed by its password ({@link Seal}) for as long as the app asked (an hour to {@link #KEEP_HOURS_MOST} hours,
 * {@link #KEEP_MS} when it did not say): then it cannot be opened, a page that has it open loses it, and the sweep
 * takes it off the disk within minutes. The service keeps no password and no plain log
 * on the disk: a log being looked at is in the runtime folder (tmpfs) while its worker lives. A log only looked at is
 * never kept. Addresses are not written to the journal, only a hash with the day's salt.
 *
 * <p>What cannot be pushed through here: a body that is not a modem log (its start is checked, then the app's code
 * must read it in a worker of its own, killed past its time and capped in memory); an upload from another site in a
 * browser (X-Efira-Mlog makes the browser ask OPTIONS first, which gets no answer); guessing a password (600 000
 * PBKDF2 rounds a try; {@link Guard}: 20 wrong ones lock the link for 15 minutes, 10 from an address lock it out for 15
 * minutes, then an hour, then a day, kept on the disk across restarts; nginx and fail2ban slow an address down); walking
 * the links (ids at random, 10 of base62).
 */
public final class Server {
    static final String SITE = "https://efira.app";
    // 64 MB: some 20 hours of log (an 8-hour drive is some 26 MB); the app's code reads it in about 9 times
    // that much memory (Workers' heap), the service holds a few copies while it seals or opens one (uploads).
    static final int MAX_LOG = 64 << 20;
    static final int MAX_SMALL = 4 << 10;
    /** The longest a link is kept: 14 days, in hours. */
    static final int KEEP_HOURS_MOST = 336;
    /** What a link is kept when the app sends no X-Efira-Keep: the longest. */
    static final long KEEP_MS = KEEP_HOURS_MOST * 3_600_000L;
    /** The links' boxes together; past it a new link is refused (503). EFIRA_MLOG_STORE_MAX_GB, 20 by default. */
    static final long STORE_MAX = Long.parseLong(System.getenv().getOrDefault("EFIRA_MLOG_STORE_MAX_GB", "20")) << 30;
    static final int STORED_PER_ADDRESS_DAY = 20;
    /**
     * The links' bytes a day from one address and from its network (an IPv4 /24, an IPv6 /56: a server with a thousand
     * addresses counts as one).
     */
    static final long STORED_BYTES_PER_ADDRESS_DAY = gigabytes("EFIRA_MLOG_LINK_GB_ADDRESS", 1);
    static final long STORED_BYTES_PER_NETWORK_DAY = gigabytes("EFIRA_MLOG_LINK_GB_NETWORK", 3);
    static final int STORED_ALL_DAY = 1000;
    static final int VIEWS_PER_ADDRESS_DAY = 60;
    static final int VIEWS_ALL_DAY = 3000;

    /**
     * Run on someone's own computer: no EFIRA_MLOG_STORE (efira.app's service always sets it). Folders under
     * ~/.efira-viewer, no daily limits (every request comes from the same address), the page's static files served
     * from the jar, Google's imagery not offered, and the browser opened on the page.
     */
    static final boolean LOCAL = System.getenv("EFIRA_MLOG_STORE") == null;
    /** What the page loads besides itself, served from the jar's static/ (on efira.app nginx serves its own copies). */
    private static final Pattern STATIC = Pattern.compile(
            "/mlog/view-[0-9]+\\.js|/mlog/maplibre-[0-9.]+/(maplibre-gl(?:-worker)?\\.mjs)|/fonts/([a-z0-9-]+\\.woff2)"
                    + "|/(splash\\.js|favicon\\.ico|favicon\\.svg|apple-touch-icon\\.png)");
    private static final Pattern PAGE = Pattern.compile("/(?:viewer|mlog)/([A-Za-z0-9]{10})");
    private static final Pattern LINK = Pattern.compile("/api/mlog/([A-Za-z0-9]{10})/(open|delete)");
    private static final Pattern MESSAGE = Pattern.compile("/api/mlog/m/([0-9]{1,7})");
    private static final Pattern MOMENT = Pattern.compile("/api/mlog/at/([0-9]{1,15})");
    private static final Pattern NAME_OUT = Pattern.compile("[^\\p{L}\\p{N} ._,+()\\-·×]");

    private final Store store;
    private final Workers workers;
    private final String page;
    private final Semaphore deriving = new Semaphore(4);
    /** Logs coming in at once: each is held a few times over in this JVM's memory while it is read and sealed. */
    private final Semaphore uploads = new Semaphore(2);
    private final Guard guard;
    private final Map<String, Object> keyLocks = new ConcurrentHashMap<>();

    private long day = -1;
    private byte[] daySalt = new byte[0];
    private final Map<String, Integer> storedBy = new HashMap<>();
    private final Map<String, Integer> viewedBy = new HashMap<>();
    private final Map<String, Long> storedBytesBy = new HashMap<>();
    private final Map<String, Long> storedBytesNet = new HashMap<>();
    private int storedAll;
    private int viewedAll;

    private Server(Store store, Workers workers, String page, Guard guard) {
        this.store = store;
        this.workers = workers;
        this.page = page;
        this.guard = guard;
    }

    public static void main(String[] args) throws IOException {
        String host = env("EFIRA_MLOG_HOST", "127.0.0.1");
        int port = Integer.parseInt(env("EFIRA_MLOG_PORT", "8792"));
        Path home = Path.of(System.getProperty("user.home"), ".efira-viewer");
        Path kept = LOCAL ? home.resolve("links") : Path.of(env("EFIRA_MLOG_STORE", "/var/lib/efira-mlog"));
        Store store = new Store(kept);
        Guard guard = new Guard(kept);
        Path run = Path.of(env("EFIRA_MLOG_RUN", LOCAL ? home.resolve("open").toString() : "/run/efira-mlog"));
        Workers workers = new Workers(run, Long.parseLong(env("EFIRA_MLOG_BUDGET_MB", "3072")));
        Runtime.getRuntime().addShutdownHook(new Thread(workers::stopAll, "efira-mlog-stop"));
        String page;
        try (InputStream in = Server.class.getResourceAsStream("/page.html")) {
            if (in == null) throw new IOException("page.html is not in the jar");
            page = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Server server = new Server(store, workers, page, guard);
        HttpServer http = HttpServer.create(new InetSocketAddress(host, port), 64);
        http.createContext("/", server::handle);
        http.setExecutor(Executors.newFixedThreadPool(16));
        http.start();
        Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "efira-mlog-sweep");
            thread.setDaemon(true);
            return thread;
        }).scheduleWithFixedDelay(server::sweep, 0, 5, TimeUnit.MINUTES);
        System.out.println("efira-mlog on " + host + ":" + port + ", " + store.bytes() + " B kept");
        if (LOCAL) {
            String url = "http://" + (host.equals("0.0.0.0") || host.equals("::") ? "127.0.0.1" : host) + ":" + port + "/viewer";
            System.out.println("Efira Viewer: " + url + "  (Ctrl+C stops it)");
            if (!Arrays.asList(args).contains("--no-browser") && !"0".equals(System.getenv("EFIRA_MLOG_BROWSER"))) browse(url);
        }
    }

    /** Opens [url] in the default browser through the system's own command; nothing where there is none (a container). */
    private static void browse(String url) {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String[] command = os.contains("mac") ? new String[] {"open", url}
                : os.contains("win") ? new String[] {"rundll32", "url.dll,FileProtocolHandler", url}
                : new String[] {"xdg-open", url};
        try {
            new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException none) {
            // No browser to open: the address above is enough.
        }
    }

    private void sweep() {
        // Every 5 minutes: a link kept an hour goes off the disk soon after its hour (none of it can be opened past it).
        java.util.List<String> swept = store.sweep();
        for (String id : swept) workers.close("id:" + id);
        if (!swept.isEmpty()) System.out.println("swept " + swept.size() + " links past their time");
        try {
            guard.sweep();
        } catch (IOException failed) {
            System.out.println("guard.json not written: " + failed.getMessage());
        }
    }

    private void handle(HttpExchange x) {
        String path = x.getRequestURI().getRawPath();
        try {
            route(x, path);
        } catch (Refused no) {
            System.out.println("refused " + no.status + " " + no.reason + " " + shortPath(path) + " from " + who(x));
            answer(x, no.status, json(new JSONObject().put("error", no.reason)), "application/json", null);
        } catch (Throwable failed) {
            System.out.println("failed " + shortPath(path) + ": " + failed);
            answer(x, 500, json(new JSONObject().put("error", "something went wrong")), "application/json", null);
        } finally {
            x.close();
        }
    }

    private void route(HttpExchange x, String path) throws Refused, IOException, GeneralSecurityException {
        String method = x.getRequestMethod();
        Matcher match;
        if (path.equals("/")) {
            reading(method);
            answer(x, 302, new byte[0], "text/plain", Map.of("Location", "/viewer"));
        } else if ((match = STATIC.matcher(path)).matches()) {
            reading(method);
            staticFile(x, path, match);
        } else if (path.equals("/viewer") || path.equals("/mlog")) {
            reading(method);
            page(x, "open", "");
        } else if ((match = PAGE.matcher(path)).matches()) {
            reading(method);
            if (store.meta(match.group(1)) == null) throw new Refused(404, "no such log");
            page(x, "locked", match.group(1));
        } else if (path.equals("/api/mlog") || path.equals("/api/mlog/view") || path.equals("/api/mlog/iphone")) {
            posting(method);
            try {
                if (!uploads.tryAcquire(20, TimeUnit.SECONDS)) throw new Refused(503, "busy");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new Refused(503, "busy");
            }
            try {
                if (path.equals("/api/mlog")) keep(x);
                else if (path.equals("/api/mlog/view")) view(x);
                else iphone(x);
            } finally {
                uploads.release();
            }
        } else if ((match = LINK.matcher(path)).matches()) {
            posting(method);
            if (match.group(2).equals("open")) open(x, match.group(1));
            else delete(x, match.group(1));
        } else if (path.equals("/api/mlog/log")) {
            reading(method);
            Workers.Opened opened = workers.redeem(x.getRequestHeaders().getFirst("X-Efira-Token"));
            gzipped(x, opened.summary());
        } else if ((match = MESSAGE.matcher(path)).matches()) {
            reading(method);
            Workers.Opened opened = workers.redeem(x.getRequestHeaders().getFirst("X-Efira-Token"));
            byte[] answer;
            try {
                answer = opened.ask("m " + Integer.parseInt(match.group(1)));
            } catch (IOException gone) {
                throw new Refused(410, "the log was closed: open it again");
            }
            gzipped(x, answer);
        } else if ((match = MOMENT.matcher(path)).matches()) {
            reading(method);
            Workers.Opened opened = workers.redeem(x.getRequestHeaders().getFirst("X-Efira-Token"));
            byte[] answer;
            try {
                answer = opened.ask("a " + Long.parseLong(match.group(1)) + pagesOf(x));
            } catch (IOException gone) {
                throw new Refused(410, "the log was closed: open it again");
            }
            gzipped(x, answer);
        } else if (path.equals("/api/mlog/series")) {
            reading(method);
            Workers.Opened opened = workers.redeem(x.getRequestHeaders().getFirst("X-Efira-Token"));
            byte[] answer;
            try {
                answer = opened.series();
            } catch (IOException gone) {
                throw new Refused(410, "the log was closed: open it again");
            }
            gzipped(x, answer);
        } else if (path.equals("/api/mlog/file")) {
            reading(method);
            file(x, workers.redeem(x.getRequestHeaders().getFirst("X-Efira-Token")));
        } else {
            throw new Refused(404, "not here");
        }
    }

    // ── A link: the app keeps a log behind a password ─────────────────────

    private void keep(HttpExchange x) throws Refused, IOException, GeneralSecurityException {
        fromUs(x);
        octets(x);
        String password = password(header(x, "X-Efira-Password"));
        String name = name(header(x, "X-Efira-Name"));
        long keepMs = keep(header(x, "X-Efira-Keep"));
        // The day's bytes looked at before the body comes (its length said), and again with its real length.
        String length = x.getRequestHeaders().getFirst("Content-Length");
        if (length != null && length.matches("[0-9]{1,12}")) roomToday(x, Math.min(Long.parseLong(length), MAX_LOG), false);
        byte[] log = body(x, MAX_LOG);
        checkLog(log);
        if (store.bytes() + log.length > STORE_MAX) throw new Refused(503, "the store is full");
        String who = who(x);
        roomToday(x, log.length, false);
        count(who, true);
        // Kept only once the app's code has read it, so a link always opens.
        Workers.Opened checked = workers.start("check:" + Workers.random(9), log, 0, log.length, name);
        checked.stop();
        String id = store.freshId();
        String key = Workers.random(16);
        long now = System.currentTimeMillis();
        byte[] box = Seal.close(password, envelope(name, log), id);
        store.put(new Store.Meta(id, now, now + keepMs, log.length, sha256(key)), box);
        roomToday(x, log.length, true);
        System.out.println("kept " + id + " " + log.length + " B from " + who);
        // The /mlog/<id> address: apps that read only this field need it (MlogLink.upload), and the site redirects it to
        // /viewer/<id>; apps that share /viewer/<id> do so whatever this says.
        JSONObject answer = new JSONObject().put("id", id).put("url", SITE + "/mlog/" + id).put("key", key).put("expires", now + keepMs);
        answer(x, 201, json(answer), "application/json", null);
    }

    private void open(HttpExchange x, String id) throws Refused, IOException, GeneralSecurityException {
        fromUs(x);
        Store.Meta meta = store.meta(id);
        if (meta == null) throw new Refused(404, "no such log");
        String address = x.getRequestHeaders().getFirst("X-Real-IP");
        Guard.Locked lock = guard.locked(id, address);
        if (lock != null) {
            throw new Refused(429, (lock.address() ? "too many wrong passwords from your address" : "too many wrong passwords for this link")
                    + ": try again in " + Guard.left(lock.leftMs()));
        }
        String password;
        try {
            password = new JSONObject(new String(body(x, MAX_SMALL), StandardCharsets.UTF_8)).optString("password", "");
        } catch (JSONException bad) {
            throw new Refused(400, "not JSON");
        }
        password = password(password);
        byte[] plain;
        try {
            if (!deriving.tryAcquire(10, TimeUnit.SECONDS)) throw new Refused(503, "busy");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new Refused(503, "busy");
        }
        try {
            plain = Seal.open(password, store.read(id), id);
        } catch (Seal.Wrong no) {
            int[] counts = guard.wrong(id, address);
            System.out.println("wrong password " + id + " (" + counts[0] + ", from here " + counts[1] + ") from " + who(x));
            throw new Refused(403, "wrong password");
        } finally {
            deriving.release();
        }
        ByteBuffer in = ByteBuffer.wrap(plain);
        byte[] nameBytes = new byte[in.getShort() & 0xFFFF];
        in.get(nameBytes);
        String name = new String(nameBytes, StandardCharsets.UTF_8);
        int from = in.position();
        String key = "id:" + id;
        Workers.Opened opened;
        synchronized (keyLocks.computeIfAbsent(key, k -> new Object())) {
            opened = workers.find(key);
            // Read after the answer: the page knows the password was right at once, and waits for the log on /log.
            if (opened == null) opened = workers.launch(key, plain, from, plain.length - from, name);
        }
        guard.right(address);
        System.out.println("opened " + id + " from " + who(x));
        // The log's size: the page judges by it how long reading it takes (its progress bar).
        // The token ends with the link: a page open at its last minute loses the log then.
        JSONObject answer = new JSONObject().put("token", workers.issue(opened, meta.expires())).put("name", name).put("expires", meta.expires()).put("size", meta.size());
        answer(x, 200, json(answer), "application/json", null);
    }

    private void delete(HttpExchange x, String id) throws Refused, IOException {
        fromUs(x);
        Store.Meta meta = store.meta(id);
        if (meta == null) throw new Refused(404, "no such log");
        String key = header(x, "X-Efira-Key");
        if (key == null || !MessageDigest.isEqual(sha256(key).getBytes(StandardCharsets.US_ASCII), meta.keyHash().getBytes(StandardCharsets.US_ASCII))) {
            throw new Refused(403, "not this link's key");
        }
        store.delete(id);
        workers.close("id:" + id);
        System.out.println("deleted " + id);
        answer(x, 204, new byte[0], "application/json", null);
    }

    // ── A log only looked at: read, shown, kept nowhere ──────────────────

    private void view(HttpExchange x) throws Refused, IOException {
        fromUs(x);
        octets(x);
        String name = name(header(x, "X-Efira-Name"));
        byte[] log = body(x, MAX_LOG);
        checkLog(log);
        String who = who(x);
        count(who, false);
        // The same file dropped by several people, or again by one: one worker for it, a token each (as a link's).
        String key = "view:" + fileHash(log);
        Workers.Opened opened;
        synchronized (keyLocks.computeIfAbsent(key, k -> new Object())) {
            opened = workers.find(key);
            if (opened == null) opened = workers.start(key, log, 0, log.length, name);
        }
        System.out.println("viewed " + log.length + " B from " + who);
        answer(x, 200, json(new JSONObject().put("token", workers.issue(opened)).put("name", name)), "application/json", null);
    }

    /**
     * An iPhone's baseband trace from the page (the DIAG logs it took out of a sysdiagnose, gzipped: {@link Iphone}) made
     * into a modem log and looked at as a dropped one is: kept nowhere, its worker by the log's hash.
     */
    private void iphone(HttpExchange x) throws Refused, IOException {
        fromUs(x);
        octets(x);
        String name = name(header(x, "X-Efira-Name"));
        byte[] trace = body(x, MAX_LOG);
        if (!Iphone.looksLike(trace)) throw new Refused(415, "not an iPhone trace");
        String who = who(x);
        count(who, false);
        byte[] log = Iphone.convert(trace, workers.run());
        checkLog(log);
        String key = "view:" + fileHash(log);
        Workers.Opened opened;
        synchronized (keyLocks.computeIfAbsent(key, k -> new Object())) {
            opened = workers.find(key);
            if (opened == null) opened = workers.start(key, log, 0, log.length, name);
        }
        System.out.println("viewed an iPhone trace " + trace.length + " B (log " + log.length + " B) from " + who);
        answer(x, 200, json(new JSONObject().put("token", workers.issue(opened)).put("name", name)), "application/json", null);
    }

    // ── Answers ────────────────────────────────────────────────────────────

    private static void staticFile(HttpExchange x, String path, Matcher match) throws Refused, IOException {
        String name = path.startsWith("/mlog/view-") ? "view.js"
                : match.group(1) != null ? "maplibre/" + match.group(1)
                : match.group(2) != null ? "fonts/" + match.group(2)
                : match.group(3);
        byte[] body;
        try (InputStream in = Server.class.getResourceAsStream("/static/" + name)) {
            if (in == null) throw new Refused(404, "not here");
            body = in.readAllBytes();
        }
        String kind = name.endsWith(".js") || name.endsWith(".mjs") ? "text/javascript; charset=utf-8"
                : name.endsWith(".woff2") ? "font/woff2"
                : name.endsWith(".svg") ? "image/svg+xml"
                : name.endsWith(".png") ? "image/png"
                : "image/x-icon";
        answer(x, 200, body, kind, Map.of("Cache-Control", "no-cache"));
    }

    private void page(HttpExchange x, String mode, String id) throws IOException {
        // EFIRA_MLOG_PAGE: the template read anew each time from a file — for working on the page, never on the server.
        String dev = System.getenv("EFIRA_MLOG_PAGE");
        String template = dev == null || dev.isEmpty() ? page : Files.readString(Path.of(dev), StandardCharsets.UTF_8);
        // Google's imagery straight from its tile servers is efira.app's alone: a copy run elsewhere does not offer it.
        String google = LOCAL ? "0" : "1";
        byte[] body = template.replace("@@MODE@@", mode).replace("@@ID@@", id).replace("@@GOOGLE@@", google).getBytes(StandardCharsets.UTF_8);
        answer(x, 200, body, "text/html; charset=utf-8", Map.of("Cache-Control", "no-cache"));
    }

    /** «?pages=1» or «=2»: the moment with the other pages of SIM 1 or 2 (as « <slot>» for the worker); else none. */
    private static String pagesOf(HttpExchange x) {
        String query = x.getRequestURI().getRawQuery();
        if (query == null) return "";
        for (String part : query.split("&")) {
            if (part.equals("pages=1")) return " 0";
            if (part.equals("pages=2")) return " 1";
        }
        return "";
    }

    private void gzipped(HttpExchange x, byte[] packed) throws IOException {
        String accepts = x.getRequestHeaders().getFirst("Accept-Encoding");
        if (accepts != null && accepts.contains("gzip")) {
            answer(x, 200, packed, "application/json", Map.of("Content-Encoding", "gzip", "Vary", "Accept-Encoding"));
        } else {
            try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(packed))) {
                answer(x, 200, in.readAllBytes(), "application/json", Map.of("Vary", "Accept-Encoding"));
            }
        }
    }

    private void file(HttpExchange x, Workers.Opened opened) throws IOException, Refused {
        if (opened.dead || !Files.exists(opened.plain)) throw new Refused(410, "the log was closed: open it again");
        String name = opened.name + ".mlog";
        String plain = name.replaceAll("[^A-Za-z0-9 ._()\\-]", "_");
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        x.getResponseHeaders().set("Content-Type", "application/octet-stream");
        x.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + plain + "\"; filename*=UTF-8''" + encoded);
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("X-Robots-Tag", "noindex, nofollow");
        long size = Files.size(opened.plain);
        x.sendResponseHeaders(200, x.getRequestMethod().equals("HEAD") ? -1 : size);
        if (!x.getRequestMethod().equals("HEAD")) {
            try (OutputStream out = x.getResponseBody()) {
                Files.copy(opened.plain, out);
            }
        }
    }

    private static void answer(HttpExchange x, int status, byte[] body, String kind, Map<String, String> extra) {
        try {
            x.getResponseHeaders().set("Content-Type", kind);
            x.getResponseHeaders().set("X-Robots-Tag", "noindex, nofollow");
            if (extra == null || !extra.containsKey("Cache-Control")) x.getResponseHeaders().set("Cache-Control", "no-store");
            if (extra != null) extra.forEach((k, v) -> x.getResponseHeaders().set(k, v));
            boolean head = x.getRequestMethod().equals("HEAD");
            x.sendResponseHeaders(status, status == 204 || head ? -1 : body.length);
            if (!head && status != 204) {
                try (OutputStream out = x.getResponseBody()) {
                    out.write(body);
                }
            }
        } catch (IOException gone) {
            // The other side went away.
        }
    }

    // ── Checks ─────────────────────────────────────────────────────────────

    private static void reading(String method) throws Refused {
        if (!method.equals("GET") && !method.equals("HEAD")) throw new Refused(405, "GET only");
    }

    private static void posting(String method) throws Refused {
        if (!method.equals("POST")) throw new Refused(405, "POST only");
    }

    /** The app or the page: a browser on another site cannot send this without asking OPTIONS first. */
    private static void fromUs(HttpExchange x) throws Refused {
        if (!"1".equals(x.getRequestHeaders().getFirst("X-Efira-Mlog"))) throw new Refused(403, "from the app or efira.app only");
    }

    private static void octets(HttpExchange x) throws Refused {
        String kind = x.getRequestHeaders().getFirst("Content-Type");
        if (kind == null || !kind.split(";")[0].trim().equalsIgnoreCase("application/octet-stream")) throw new Refused(415, "a .mlog only");
    }

    private static byte[] body(HttpExchange x, int most) throws Refused, IOException {
        String length = x.getRequestHeaders().getFirst("Content-Length");
        if (length == null || !length.matches("\\d{1,10}")) throw new Refused(411, "length required");
        long size = Long.parseLong(length);
        if (size > most) throw new Refused(413, "too big");
        byte[] body = x.getRequestBody().readNBytes((int) size);
        if (body.length != size) throw new Refused(400, "cut short");
        return body;
    }

    private static void checkLog(byte[] log) throws Refused {
        try {
            LogFormat.INSTANCE.check(Arrays.copyOf(log, Math.min(log.length, LogFormat.INSTANCE.getCHECKED())));
        } catch (Exception no) {
            if (no instanceof LogFormat.NewerFormat) throw new Refused(422, "a log of a newer app than the site reads");
            throw new Refused(415, "not a modem log");
        }
    }

    private static String header(HttpExchange x, String name) throws Refused {
        String value = x.getRequestHeaders().getFirst(name);
        if (value == null) return null;
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException bad) {
            throw new Refused(400, name + ": not percent-encoded");
        }
    }

    /**
     * How long the app asked a link to be kept (X-Efira-Keep: whole hours, 1 to {@link #KEEP_HOURS_MOST}); not said —
     * {@link #KEEP_MS}. Longer is cut to the most rather than refused: app versions up to 1.35-beta (910) offer 720 hours, and
     * the answer's "expires" tells them the real end.
     */
    private static long keep(String hours) throws Refused {
        if (hours == null) return KEEP_MS;
        if (!hours.matches("[0-9]{1,4}")) throw new Refused(400, "X-Efira-Keep: whole hours");
        int kept = Integer.parseInt(hours);
        if (kept < 1) throw new Refused(400, "X-Efira-Keep: 1 to " + KEEP_HOURS_MOST + " hours");
        return Math.min(kept, KEEP_HOURS_MOST) * 3_600_000L;
    }

    private static String password(String password) throws Refused {
        if (password == null || password.isEmpty()) throw new Refused(400, "a password is needed");
        int length = password.codePointCount(0, password.length());
        if (length < 4) throw new Refused(400, "the password is too short");
        if (length > 128) throw new Refused(400, "the password is too long");
        if (password.chars().anyMatch(Character::isISOControl)) throw new Refused(400, "the password has control characters");
        return password;
    }

    /** The log's name for its download: letters, digits and a few marks, without «.mlog». */
    private static String name(String name) {
        String clean = name == null ? "" : NAME_OUT.matcher(name).replaceAll("").trim();
        if (clean.toLowerCase().endsWith(".mlog")) clean = clean.substring(0, clean.length() - 5).trim();
        if (clean.length() > 80) clean = clean.substring(0, 80).trim();
        return clean.isEmpty() ? "modem log" : clean;
    }

    private static byte[] envelope(String name, byte[] log) {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(2 + nameBytes.length + log.length).putShort((short) nameBytes.length).put(nameBytes).put(log).array();
    }

    /**
     * Whether [bytes] more links fit today's bytes of the address of [x] and of its network ([take]: count them); 429
     * past either.
     */
    private synchronized void roomToday(HttpExchange x, long bytes, boolean take) throws Refused {
        if (LOCAL) return;
        String who = who(x);
        String network = network(x);
        long mine = storedBytesBy.getOrDefault(who, 0L);
        long ours = storedBytesNet.getOrDefault(network, 0L);
        if (take) {
            storedBytesBy.put(who, mine + bytes);
            storedBytesNet.put(network, ours + bytes);
            return;
        }
        if (mine + bytes > STORED_BYTES_PER_ADDRESS_DAY) throw new Refused(429, "enough for today from your address: " + inGb(STORED_BYTES_PER_ADDRESS_DAY) + " of links a day");
        if (ours + bytes > STORED_BYTES_PER_NETWORK_DAY) throw new Refused(429, "enough for today from your network: " + inGb(STORED_BYTES_PER_NETWORK_DAY) + " of links a day");
    }

    /** [name] from the environment in GB (a fraction for a test), else [otherwise]. */
    private static long gigabytes(String name, double otherwise) {
        String set = System.getenv(name);
        double gb = set != null && set.matches("[0-9]+(\\.[0-9]+)?") ? Double.parseDouble(set) : otherwise;
        return (long) (gb * (1L << 30));
    }

    private static String inGb(long bytes) {
        double gb = bytes / (double) (1L << 30);
        return (gb == Math.rint(gb) ? String.valueOf((long) gb) : String.format(java.util.Locale.ROOT, "%.3f", gb)) + " GB";
    }

    /** The address's network — an IPv4 /24, an IPv6 /56 — as the address itself is kept: a hash with the day's salt. */
    private synchronized String network(HttpExchange x) {
        rollDay();
        String address = x.getRequestHeaders().getFirst("X-Real-IP");
        byte[] prefix;
        try {
            // A literal only (nginx's $remote_addr): no name is looked up.
            if (address == null || !address.matches("[0-9a-fA-F:.]{2,45}")) throw new IOException("no address");
            byte[] raw = java.net.InetAddress.getByName(address).getAddress();
            prefix = java.util.Arrays.copyOf(raw, raw.length == 4 ? 3 : 7);
        } catch (IOException none) {
            prefix = "-".getBytes(StandardCharsets.US_ASCII);
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(daySalt);
            digest.update((byte) 'n');
            return HexFormat.of().formatHex(digest.digest(prefix)).substring(0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            return "-";
        }
    }

    /** One more upload today from [who] (a link or a look); 429 past the day's limits. */
    private synchronized void count(String who, boolean kept) throws Refused {
        if (LOCAL) return;
        rollDay();
        Map<String, Integer> by = kept ? storedBy : viewedBy;
        int mine = by.getOrDefault(who, 0);
        if (mine >= (kept ? STORED_PER_ADDRESS_DAY : VIEWS_PER_ADDRESS_DAY)) throw new Refused(429, "enough for today");
        if ((kept ? storedAll : viewedAll) >= (kept ? STORED_ALL_DAY : VIEWS_ALL_DAY)) throw new Refused(503, "enough for today");
        by.put(who, mine + 1);
        if (kept) storedAll++;
        else viewedAll++;
    }

    private synchronized void rollDay() {
        long today = System.currentTimeMillis() / 86_400_000L;
        if (today == day) return;
        day = today;
        daySalt = Workers.random(16).getBytes(StandardCharsets.US_ASCII);
        storedBy.clear();
        viewedBy.clear();
        storedBytesBy.clear();
        storedBytesNet.clear();
        storedAll = 0;
        viewedAll = 0;
    }

    /** A file's SHA-256: the same log dropped twice is one worker's. */
    private static String fileHash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            return Workers.random(9);
        }
    }

    private synchronized String who(HttpExchange x) {
        rollDay();
        String address = x.getRequestHeaders().getFirst("X-Real-IP");
        if (address == null) address = "-";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(daySalt);
            return HexFormat.of().formatHex(digest.digest(address.getBytes(StandardCharsets.UTF_8))).substring(0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            return "-";
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String shortPath(String path) {
        return path.length() > 60 ? path.substring(0, 60) : path;
    }

    private static byte[] json(JSONObject json) {
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isEmpty() ? fallback : value;
    }
}
