package efira.mlog;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * The logs being looked at: each read by a {@link Worker} process of its own, from its plain copy in the runtime
 * folder (a tmpfs — the plain log is never on the disk), and the tokens that let a page (or the app) ask about it.
 * A worker goes when nobody has asked it anything for {@link #IDLE_MS}, its copy with it; the tokens to it then
 * answer 410 and the page asks for the log again.
 */
final class Workers {
    /** How long a log stays open with no question asked of it. */
    // 5 minutes: a log left alone gives its memory back sooner.
    static final long IDLE_MS = 5 * 60_000L;
    /** How long a token lasts at most, asked or not. */
    static final long TOKEN_MS = 4 * 3_600_000L;
    private static final int LOAD_SECONDS = 90;
    private static final int ASK_SECONDS = 20;
    /** How many logs may be open at once (EFIRA_MLOG_MOST_OPEN), whatever their heaps leave of the budget. */
    private static final int MOST_OPEN = Integer.parseInt(System.getenv().getOrDefault("EFIRA_MLOG_MOST_OPEN", "8"));
    private static final long MOST_FRAME = 256L << 20;
    /**
     * What a killed service leaves in the runtime folder: open logs' copies and the folders of traces being read
     * ({@link Iphone}). The last three were left by older versions, where such a folder was the converter's own.
     */
    private static final Pattern LEFT = Pattern.compile(".+\\.mlog|iphone-.+|(?:log-|trp-|efira-raw)[0-9]+");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A log open in its worker. */
    final class Opened {
        final String key;
        final String name;
        final Path plain;
        final long size;
        final int heapMb;
        private final Process process;
        private final InputStream frames;
        private final OutputStream questions;
        volatile long usedAt = System.currentTimeMillis();
        volatile boolean dead;
        private volatile int asking;
        /** The summary the worker sends once it has read the log (or why it could not). */
        private final CompletableFuture<byte[]> loaded = new CompletableFuture<>();

        private Opened(String key, String name, Path plain, long size, int heapMb, Process process) {
            this.key = key;
            this.name = name;
            this.plain = plain;
            this.size = size;
            this.heapMb = heapMb;
            this.process = process;
            this.frames = process.getInputStream();
            this.questions = process.getOutputStream();
        }

        /** The answer to [question] (gzipped JSON); Refused when the worker says no, IOException when it is gone. */
        synchronized byte[] ask(String question) throws IOException, Refused {
            if (dead) throw new IOException("closed");
            asking++;
            try {
                questions.write((question + "\n").getBytes(StandardCharsets.US_ASCII));
                questions.flush();
                return frame(ASK_SECONDS);
            } finally {
                asking--;
                usedAt = System.currentTimeMillis();
            }
        }

        private byte[] frame(int seconds) throws IOException, Refused {
            ScheduledFuture<?> limit = clock.schedule(() -> {
                System.out.println("worker " + key + " past " + seconds + " s: killed");
                stop();
            }, seconds, TimeUnit.SECONDS);
            try {
                String head = line(frames);
                if (head == null) throw new IOException("worker ended");
                if (head.startsWith("ERR ")) throw new Refused(422, head.substring(4));
                if (!head.startsWith("OK ")) throw new IOException("bad frame");
                long length = Long.parseLong(head.substring(3).trim());
                if (length < 0 || length > MOST_FRAME) throw new IOException("bad frame length");
                byte[] body = frames.readNBytes((int) length);
                if (body.length != length) throw new IOException("worker ended");
                return body;
            } catch (IOException | NumberFormatException gone) {
                stop();
                throw gone instanceof IOException io ? io : new IOException("bad frame");
            } finally {
                limit.cancel(false);
            }
        }

        /** The worker's first frame, its summary, read while nothing else is asked (the same lock as {@link #ask}). */
        private synchronized void load() {
            try {
                byte[] read = frame(LOAD_SECONDS);
                usedAt = System.currentTimeMillis();
                loaded.complete(read);
            } catch (Refused no) {
                stop();
                loaded.completeExceptionally(no);
            } catch (IOException | RuntimeException failed) {
                stop();
                loaded.completeExceptionally(new Refused(422, "the log could not be read"));
            }
        }

        /** The log's summary ({@link Export#summary}), once the worker has read it; 422 when it could not. */
        byte[] summary() throws Refused {
            try {
                return loaded.get(LOAD_SECONDS + 10, TimeUnit.SECONDS);
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof Refused no) throw no;
                throw new Refused(422, "the log could not be read");
            } catch (TimeoutException late) {
                throw new Refused(503, "busy");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new Refused(503, "busy");
            }
        }

        /** The charts' numbers and the places ({@link Export#series}), asked once. */
        synchronized byte[] series() throws IOException, Refused {
            if (series == null) series = ask("s");
            return series;
        }

        private byte[] series;

        /** Asked something, or still reading the log: not to be closed for room or for being idle. */
        boolean busy() {
            return asking > 0 || !loaded.isDone();
        }

        void stop() {
            if (dead) return;
            dead = true;
            process.destroyForcibly();
            delete(plain);
            synchronized (Workers.this) {
                if (open.get(key) == this) open.remove(key);
            }
        }
    }

    private record Token(Opened opened, long until, long[] usedAt) {
    }

    private final Path run;
    private final String java;
    private final String classPath;
    private final long budgetMb;
    private final Map<String, Opened> open = new HashMap<>();
    private final Map<String, Token> tokens = new HashMap<>();
    private final Semaphore loading = new Semaphore(2);
    /** The workers' first frames read here, so that a link's password is answered before its log is read. */
    private final ExecutorService loaders = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "efira-mlog-load");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService clock = Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task, "efira-mlog-clock");
        thread.setDaemon(true);
        return thread;
    });

    /** The runtime folder (tmpfs): open logs, and an iPhone's trace while it is made into one ({@link Iphone}). */
    Path run() {
        return run;
    }

    Workers(Path run, long budgetMb) throws IOException {
        this.run = run;
        this.budgetMb = budgetMb;
        this.java = ProcessHandle.current().info().command().orElse("java");
        this.classPath = System.getProperty("java.class.path");
        Files.createDirectories(run);
        // Nobody can ask about them any more.
        try (var left = Files.newDirectoryStream(run, path -> LEFT.matcher(path.getFileName().toString()).matches())) {
            for (Path path : left) delete(path);
        }
        clock.scheduleWithFixedDelay(this::sweep, 1, 1, TimeUnit.MINUTES);
    }

    /** The log open under [key] (a stored link's), if it is. */
    synchronized Opened find(String key) {
        Opened found = open.get(key);
        return found == null || found.dead ? null : found;
    }

    /**
     * [plain] read in a new worker under [key]: its summary is in {@link Opened#summary}. Refused 422 when it is no
     * log the app reads, 503 when the service has no room for another now.
     */
    Opened start(String key, byte[] plain, int offset, int length, String name) throws IOException, Refused {
        Opened opened = launch(key, plain, offset, length, name);
        opened.summary();
        return opened;
    }

    /**
     * [plain] put in a new worker under [key], which reads it after this has returned (a link's page gets its answer to
     * the password at once, then waits for the log in {@link Opened#summary()}). Refused 503 when there is no room.
     */
    Opened launch(String key, byte[] plain, int offset, int length, String name) throws IOException, Refused {
        // Measured: a log takes some 9 times its size to read (26 MB in 224 MB, not in 192); half as much
        // again for room.
        int heapMb = (int) Math.min(1280, Math.max(192, 128 + 12 * ((length + (1 << 20) - 1) >> 20)));
        try {
            if (!loading.tryAcquire(30, TimeUnit.SECONDS)) throw new Refused(503, "busy");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new Refused(503, "busy");
        }
        boolean handed = false;
        try {
            makeRoom(heapMb);
            Path file = run.resolve(random(12) + ".mlog");
            Process process;
            try {
                try (var out = Files.newOutputStream(file)) {
                    out.write(plain, offset, length);
                }
                try {
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException noPosix) {
                    // Windows: the folder is the OS account's own.
                }
                process = new ProcessBuilder(java, "-Xmx" + heapMb + "m", "-Xss4m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                        "-Djava.io.tmpdir=" + run, "-cp", classPath, Worker.class.getName(), file.toString())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
            } catch (IOException failed) {
                // A copy cut short (the file system full) goes too.
                delete(file);
                throw failed;
            }
            Opened opened = new Opened(key, name, file, length, heapMb, process);
            synchronized (this) {
                Opened before = open.put(key, opened);
                if (before != null) before.stop();
            }
            // Read there, the loading slot let go once it is done (or failed).
            loaders.execute(() -> {
                try {
                    opened.load();
                } finally {
                    loading.release();
                }
            });
            handed = true;
            return opened;
        } finally {
            if (!handed) loading.release();
        }
    }

    /** Idle logs go, oldest first, until [heapMb] more fit; 503 when they cannot. */
    private void makeRoom(int heapMb) throws Refused {
        List<Opened> idle;
        synchronized (this) {
            idle = new ArrayList<>(open.values());
        }
        idle.sort((a, b) -> Long.compare(a.usedAt, b.usedAt));
        for (Opened oldest : idle) {
            if (fits(heapMb)) return;
            if (!oldest.busy()) oldest.stop();
        }
        if (!fits(heapMb)) throw new Refused(503, "busy");
    }

    private synchronized boolean fits(int heapMb) {
        long used = 0;
        for (Opened opened : open.values()) used += opened.heapMb;
        return open.size() < MOST_OPEN && used + heapMb <= budgetMb;
    }

    synchronized String issue(Opened opened) {
        return issue(opened, Long.MAX_VALUE);
    }

    /** A token to [opened] that ends at [until] at the latest (a link's own end). */
    synchronized String issue(Opened opened, long until) {
        String token = random(32);
        long now = System.currentTimeMillis();
        tokens.put(token, new Token(opened, Math.min(now + TOKEN_MS, until), new long[]{now}));
        return token;
    }

    /** The log a token opens; Refused 401 for a token there is no such, 410 for one whose log was closed. */
    synchronized Opened redeem(String token) throws Refused {
        Token found = token == null ? null : tokens.get(token);
        long now = System.currentTimeMillis();
        if (found == null || now > found.until() || now - found.usedAt()[0] > IDLE_MS) {
            if (found != null) tokens.remove(token);
            throw new Refused(401, "open the log again");
        }
        if (found.opened().dead) {
            tokens.remove(token);
            throw new Refused(410, "the log was closed: open it again");
        }
        found.usedAt()[0] = now;
        found.opened().usedAt = now;
        return found.opened();
    }

    /** The link [key] is gone: its worker and the tokens to it. */
    synchronized void close(String key) {
        Opened opened = open.get(key);
        if (opened != null) opened.stop();
        tokens.values().removeIf(token -> token.opened().key.equals(key));
    }

    private void sweep() {
        long now = System.currentTimeMillis();
        List<Opened> all;
        synchronized (this) {
            tokens.values().removeIf(token -> token.opened().dead || now > token.until() || now - token.usedAt()[0] > IDLE_MS);
            all = new ArrayList<>(open.values());
        }
        for (Opened opened : all) {
            if (!opened.busy() && now - opened.usedAt > IDLE_MS) {
                System.out.println("worker " + opened.key + " idle: closed");
                opened.stop();
            }
        }
    }

    synchronized int count() {
        return open.size();
    }

    /** The service is being stopped: the open logs' copies go with it, not when it starts again. */
    void stopAll() {
        List<Opened> all;
        synchronized (this) {
            all = new ArrayList<>(open.values());
        }
        for (Opened opened : all) opened.stop();
    }

    /** [path] deleted, a folder with all that is in it (a link as itself); what could not be is said, the rest goes. */
    static void delete(Path path) {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (var inside = Files.newDirectoryStream(path)) {
                for (Path file : inside) delete(file);
            } catch (IOException | DirectoryIteratorException unread) {
                // Said below: a folder with something left in it is not deleted.
            }
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException failed) {
            System.out.println("could not delete " + path.getFileName() + ": " + failed.getMessage());
        }
    }

    static String random(int bytes) {
        byte[] made = new byte[bytes];
        RANDOM.nextBytes(made);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(made);
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            int next = in.read();
            if (next < 0) return line.length() == 0 ? null : line.toString();
            if (next == '\n') return line.toString();
            if (line.length() > 300) throw new IOException("bad frame");
            line.append((char) next);
        }
    }
}
