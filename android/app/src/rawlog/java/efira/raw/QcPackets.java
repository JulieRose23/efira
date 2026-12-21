package efira.raw;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/**
 * A Qualcomm modem's DIAG packets out of its raw log files, one at a time, in time order:
 *
 * <ul>
 *   <li>.qmdl — HDLC frames: the packet and its CRC-16/X.25 (low byte first), 0x7E / 0x7D escaped as 0x7D and the
 *       byte xor 0x20, 0x7E at the end; frames with a bad CRC are counted and left out. Also the unframed form
 *       [7E][01][u16 length][packet][7E] a modem sends with HDLC off.</li>
 *   <li>.qmdl2 (diag_mdlog) — [u32 the head's length, itself included] and the head, then HDLC frames.</li>
 *   <li>.qdss (diag_mdlog's QDSS trace) — the same head, then CoreSight formatter frames whose trace ID 50 carries the
 *       DIAG stream in 16-byte units ({@link Qdss}).</li>
 *   <li>.dlf — records [u16 length][u16 code][u64 time][payload] one after another, no CRC: each becomes the log packet
 *       [10 00 len len][record]. .hdf — the same records, each behind [10 00 len len] already (found by the two lengths).</li>
 *   <li>.trp — the modem's packets of the phone opened, in time order already ({@link Trp.Packets}).</li>
 *   <li>.log — its DIAG logs, each behind the multi-SIM header where the log has two SIMs
 *       ({@link FieldLog.Packets}).</li>
 * </ul>
 *
 * Files (each may be gzipped) of one kind given together are parts of one stream, read in name order; a file whose first
 * log comes 10 minutes or more after the stream's latest is another session, and [0xED] goes before it unless another
 * stream went on meanwhile. Streams of different kinds (a diag_mdlog's .qmdl2 beside its .qdss: written at the same time by different cores) are merged by the packets' DIAG
 * time. A packet without a time of its own (an event, an answer) keeps its stream's last one.
 *
 * <p>An async log (0x9E, a motorola signature 27's two of three logs) whose payload is in the clear — the test of the
 * phone helper's own md_packet (android/modemd/diag_md.h) — is passed on as the plain log it holds
 * ([98 01 00 00][u32 SIM][10 00 len len][the log]), so its time moves the reader's clock as a plain log's does; an
 * enciphered one is counted and left out.
 */
final class QcPackets {
    /** A DIAG packet and its time (ms since 1970; −1 none of its own). */
    record Packet(byte[] data, long ms) {
    }

    /** What reading the files met. */
    static final class Counts {
        long packets, logs, events, badFrames, asyncClear, asyncEnciphered, other;
        /** The modem's build (an answer to the extended build ID command, 0x7C, when the log has one). */
        String build;

        String json() {
            return "\"packets\":" + packets + ",\"logs\":" + logs + ",\"events\":" + events + ",\"badFrames\":" + badFrames
                    + ",\"asyncClear\":" + asyncClear + ",\"asyncEnciphered\":" + asyncEnciphered;
        }
    }

    interface Source {
        /** The next packet as it came; null at the end. */
        byte[] next() throws IOException;
    }

    private final List<Stream> streams = new ArrayList<>();
    final Counts counts = new Counts();
    private final Counter read;
    private final Trp trp;
    private final FieldLog log;

    /**
     * [files] by their kinds (each list in name order already), [trp] and [log]: the .trp or .log among them. [read]
     * counts the bytes read, for the progress.
     */
    QcPackets(Map<Detect.Kind, List<Path>> files, Trp trp, FieldLog log, Counter read) {
        this.read = read;
        this.trp = trp;
        this.log = log;
        for (Map.Entry<Detect.Kind, List<Path>> e : files.entrySet()) streams.add(new Stream(e.getKey(), e.getValue()));
    }

    /** Counts the bytes the readers took from the files. */
    static final class Counter {
        volatile long bytes;
    }

    /** The file being read last (for a read that failed). */
    private volatile String reading = "";

    String reading() {
        return reading;
    }

    /** The latest time of the packets given. */
    private long givenMs = -1;

    /** The next packet of all streams in time order; null when all are done. */
    Packet next() throws IOException {
        for (;;) {
            Stream best = null;
            for (Stream s : streams) {
                Packet head = s.peek();
                if (head == null) continue;
                if (best == null || head.ms < best.peek().ms) best = s;
            }
            if (best == null) return null;
            Packet p = best.take();
            if (p.data == WINDOW_END && p.ms - givenMs < SESSION_GAP_MS) continue;
            givenMs = Math.max(givenMs, p.ms);
            return p;
        }
    }

    /**
     * Whether [p] is a reader's mark for the converter, not the modem's: [0xED] (a window ends) or [0xEE][u64 ms] (the
     * recorder's time of the packets that follow).
     */
    static boolean marker(byte[] p) {
        return p.length == 1 && (p[0] & 0xFF) == 0xED || p.length == 9 && (p[0] & 0xFF) == 0xEE;
    }

    /**
     * A file of a chain whose first log is this far (ms) after the chain's latest is another session: the converter
     * takes a jump ahead of its clock by 10 minutes or more without a return for a step of the modem's clock, so
     * [0xED] ends its window before that file. It goes in at that log's time: where another stream gave packets in the
     * gap, it is left out.
     */
    private static final long SESSION_GAP_MS = 600_000;
    private static final byte[] WINDOW_END = {(byte) 0xED};
    /**
     * Packets without a time held at most while a file's first log with one is looked for (a clock not set has none).
     * Past it the file's packets without a time go on in the window before, as they come; [0xED], if its first log
     * with a time shows a gap, goes before that log.
     */
    private static final int OPENING_MOST = 4096;

    /** A chain of files of one kind. */
    private final class Stream {
        final Detect.Kind kind;
        final ArrayDeque<Path> left;
        Source source;
        InputStream in;
        Packet head;
        long lastMs = -1;
        boolean done;
        String name = "";
        /** Packets ready in order: a file's first ones, held until its first log with a time ([opening]). */
        final ArrayDeque<Packet> ready = new ArrayDeque<>();
        final List<byte[]> untimed = new ArrayList<>();
        boolean opening, overflowed;

        Stream(Detect.Kind kind, List<Path> files) {
            this.kind = kind;
            this.left = new ArrayDeque<>(files);
        }

        Packet peek() throws IOException {
            while (head == null && !done) {
                if (!ready.isEmpty()) {
                    head = ready.poll();
                    break;
                }
                if (source == null) {
                    Path file = left.poll();
                    if (file == null) {
                        done = true;
                        break;
                    }
                    open(file);
                    opening = lastMs >= 0;
                    overflowed = false;
                }
                reading = name;
                byte[] p = source.next();
                if (p == null) {
                    in.close();
                    source = null;
                    opened(false, lastMs);
                    continue;
                }
                p = taken(p);
                if (p == null) continue;
                long ms = logMs(p);
                if (opening && ms <= 0) {
                    if (!overflowed && untimed.size() < OPENING_MOST) {
                        untimed.add(p);
                        continue;
                    }
                    overflowed = true;
                    release(lastMs);
                } else if (opening) {
                    boolean gap = ms - lastMs >= SESSION_GAP_MS;
                    opened(gap, gap ? ms : lastMs);
                }
                if (ms > 0) {
                    // A log stamped far behind the stream's last (a clock not set) keeps the stream's time for the merge.
                    if (lastMs < 0 || ms >= lastMs - 600_000) lastMs = Math.max(lastMs, ms);
                }
                ready.add(new Packet(p, lastMs < 0 ? 0 : lastMs));
            }
            return head;
        }

        /** The opening file's held packets go on at [ms], behind [0xED] if [gap]. */
        private void opened(boolean gap, long ms) {
            if (!opening) return;
            opening = false;
            if (gap) ready.add(new Packet(WINDOW_END, ms));
            release(ms);
        }

        /** The held packets without a time go on at [ms]. */
        private void release(long ms) {
            for (byte[] p : untimed) ready.add(new Packet(p, ms));
            untimed.clear();
        }

        Packet take() {
            Packet p = head;
            head = null;
            return p;
        }

        void open(Path file) throws IOException {
            name = file.getFileName().toString();
            if (kind == Detect.Kind.TRP) {
                in = trp.channel(read);
                source = trp.new Packets(in);
                return;
            }
            if (kind == Detect.Kind.LOG) {
                in = FieldLog.stream(file, read);
                source = log.new Packets(in);
                return;
            }
            in = FieldLog.stream(file, read);
            if (in instanceof GZIPInputStream) in = new BufferedInputStream(new Inflated(in), 1 << 18);
            switch (kind) {
                case QMDL -> {
                    byte[] start = new byte[64 << 10];
                    in.mark(start.length);
                    int n = Io.read(in, start, 0, start.length);
                    in.reset();
                    source = Detect.plainFrames(start, 0, n, 3) ? new Plain(in) : new Hdlc(in, counts);
                }
                case QMDL2 -> {
                    skipHead(in);
                    source = new Hdlc(in, counts);
                }
                case QDSS -> {
                    skipHead(in);
                    source = new Qdss(in);
                }
                case DLF -> source = new Dlf(in, false);
                case HDF -> source = new Dlf(in, true);
                default -> throw new IOException("not a Qualcomm log: " + file.getFileName());
            }
        }
    }

    /** A diag_mdlog head: [u32 its length, itself included] and the rest of it. */
    private static void skipHead(InputStream in) throws IOException {
        byte[] four = Io.read(in, 4);
        if (four.length < 4) return;
        long length = Detect.u32(four, 0);
        Io.skip(in, Math.max(0, length - 4));
    }

    /**
     * What goes on of a packet: logs (0x10), events (0x60), the answers the log may hold; an async log in the clear as a
     * plain log, an enciphered one not at all. Counted.
     */
    private byte[] taken(byte[] p) {
        if (marker(p)) return p;
        counts.packets++;
        int at = 0;
        if (p.length >= 8 && (p[0] & 0xFF) == 0x98) at = 8;
        if (at >= p.length) return null;
        int command = p[at] & 0xFF;
        if (command == 0x9E) {
            int n = p.length - at;
            boolean whole = n >= 32 && (p[at + 1] & 0xFF) == 1 && Detect.u16(p, at + 20) == n - 20;
            int v = at + 32;
            boolean versioned = n >= 36 && (p[v] & 0xFF) < 64 && p[v + 1] == 0 && (p[v + 2] & 0xFF) < 16 && p[v + 3] == 0;
            if (!whole || !versioned) {
                counts.asyncEnciphered++;
                return null;
            }
            counts.asyncClear++;
            counts.logs++;
            long sim = at == 8 ? Detect.u32(p, 4) : Detect.u32(p, at + 4);
            int length = n - 20;
            byte[] out = new byte[8 + 4 + length];
            out[0] = (byte) 0x98;
            out[1] = 1;
            for (int b = 0; b < 4; b++) out[4 + b] = (byte) (sim >>> 8 * b);
            out[8] = 0x10;
            out[10] = (byte) length;
            out[11] = (byte) (length >>> 8);
            System.arraycopy(p, at + 20, out, 12, length);
            return out;
        }
        if (command == 0x10) counts.logs++;
        else if (command == 0x60) counts.events++;
        else {
            counts.other++;
            if (command == 0x7C && counts.build == null) counts.build = buildId(p, at);
        }
        return p;
    }

    /** The extended build ID answer (0x7C): [7C][version][2][u32 hardware][u32 model][build ID\0][model name\0]. */
    private static String buildId(byte[] p, int at) {
        int from = at + 12;
        if (from >= p.length) return null;
        int to = from;
        while (to < p.length && p[to] != 0) to++;
        String id = new String(p, from, to - from, StandardCharsets.ISO_8859_1).trim();
        return id.matches("[A-Za-z0-9._\\-]{3,64}") ? id : null;
    }

    /** A log packet's time ([98 …] [10 00 len len][len][code][u64 time]); −1 for anything else or a clock not set. */
    static long logMs(byte[] p) {
        int at = p.length >= 8 && (p[0] & 0xFF) == 0x98 ? 8 : 0;
        if (p.length < at + 16 || (p[at] & 0xFF) != 0x10) return -1;
        long ms = Detect.diagMs(Detect.u64(p, at + 8));
        return ms < 1_262_304_000_000L ? -1 : ms;
    }

    // ── Framings ──────────────────────────────────────────────────────────

    /** HDLC frames with their CRCs checked. */
    static final class Hdlc implements Source {
        private final InputStream in;
        private final Counts counts;
        private byte[] frame = new byte[1 << 16];
        private final byte[] buf = new byte[1 << 16];
        private int at, end;

        Hdlc(InputStream in, Counts counts) {
            this.in = in;
            this.counts = counts;
        }

        @Override
        public byte[] next() throws IOException {
            int len = 0;
            boolean escape = false;
            for (;;) {
                if (at == end) {
                    end = in.read(buf, 0, buf.length);
                    at = 0;
                    if (end <= 0) {
                        end = 0;
                        if (len > 0) counts.badFrames++;
                        return null;
                    }
                }
                int x = buf[at++] & 0xFF;
                if (x == 0x7E) {
                    if (len == 0) continue;
                    if (len >= 3 && Detect.crc(frame, 0, len - 2) == ((frame[len - 2] & 0xFF) | (frame[len - 1] & 0xFF) << 8)) {
                        byte[] out = new byte[len - 2];
                        System.arraycopy(frame, 0, out, 0, len - 2);
                        return out;
                    }
                    counts.badFrames++;
                    len = 0;
                    escape = false;
                    continue;
                }
                if (escape) {
                    x ^= 0x20;
                    escape = false;
                } else if (x == 0x7D) {
                    escape = true;
                    continue;
                }
                if (len == frame.length) {
                    if (frame.length >= 1 << 20) {
                        // Not a frame: a megabyte without its end. Dropped, and the next 0x7E starts again.
                        counts.badFrames++;
                        len = 0;
                        continue;
                    }
                    frame = java.util.Arrays.copyOf(frame, frame.length * 2);
                }
                frame[len++] = (byte) x;
            }
        }
    }

    /** [7E][01][u16 length][packet][7E] one after another. */
    static final class Plain implements Source {
        private final InputStream in;

        Plain(InputStream in) {
            this.in = in;
        }

        @Override
        public byte[] next() throws IOException {
            for (;;) {
                int b = in.read();
                if (b < 0) return null;
                if (b != 0x7E) continue;
                int version = in.read();
                if (version != 1) continue;
                byte[] two = Io.read(in, 2);
                if (two.length < 2) return null;
                int length = Detect.u16(two, 0);
                byte[] p = Io.read(in, length);
                if (p.length < length) return null;
                in.read(); // 0x7E
                return p;
            }
        }
    }

    /** DLF records ([u16 length][u16 code][u64 time][payload]) as log packets; [hdf]: each behind [10 00 len len]. */
    static final class Dlf implements Source {
        private final InputStream in;
        private final boolean hdf;

        Dlf(InputStream in, boolean hdf) {
            this.in = in;
            this.hdf = hdf;
        }

        @Override
        public byte[] next() throws IOException {
            for (;;) {
                if (hdf) {
                    // Find [10 00 L L] whose L is the record's own first word too.
                    in.mark(6);
                    byte[] h = Io.read(in, 6);
                    if (h.length < 6) return null;
                    if (h[0] != 0x10 || h[1] != 0 || h[2] != h[4] || h[3] != h[5] || Detect.u16(h, 2) < 12) {
                        in.reset();
                        Io.skip(in, 1);
                        continue;
                    }
                    int length = Detect.u16(h, 2);
                    byte[] p = new byte[4 + length];
                    System.arraycopy(h, 0, p, 0, 6);
                    if (Io.read(in, p, 6, length - 2) < length - 2) return null;
                    return p;
                }
                byte[] two = Io.read(in, 2);
                if (two.length < 2) return null;
                int length = Detect.u16(two, 0);
                if (length < 2) continue;
                byte[] p = new byte[4 + length];
                p[0] = 0x10;
                p[2] = two[0];
                p[3] = two[1];
                p[4] = two[0];
                p[5] = two[1];
                if (Io.read(in, p, 6, length - 2) < length - 2) return null;
                return p;
            }
        }
    }

    /** A gzipped file's bytes; where it is cut short or damaged they end, and what came before stays read. */
    private static final class Inflated extends FilterInputStream {
        Inflated(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return super.read(b, off, len);
            } catch (EOFException | ZipException cut) {
                return -1;
            }
        }
    }

    /** An InputStream that counts what is read from it. */
    static final class CountingInput extends FilterInputStream {
        private final Counter counter;
        private long markedAt, at;

        CountingInput(InputStream in, Counter counter) {
            super(in);
            this.counter = counter;
        }

        private void moved(long n) {
            if (n > 0) {
                at += n;
                counter.bytes += n;
            }
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) moved(1);
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            moved(n);
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long s = super.skip(n);
            moved(s);
            return s;
        }

        @Override
        public synchronized void mark(int limit) {
            super.mark(limit);
            markedAt = at;
        }

        @Override
        public synchronized void reset() throws IOException {
            super.reset();
            counter.bytes -= at - markedAt;
            at = markedAt;
        }
    }
}
