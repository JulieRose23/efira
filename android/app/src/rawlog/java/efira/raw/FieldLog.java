package efira.raw;

import com.efira.app.modem.CellRole;
import com.efira.app.modem.LteCellId;
import com.efira.app.modem.RadioCell;
import com.efira.app.modem.Rat;
import com.efira.app.modem.SimRadio;
import com.efira.app.modem.qc.IphoneTrace;
import com.efira.app.modem.qc.L3;
import com.efira.app.modem.qc.NasPlmn;
import com.efira.app.modem.qc.QcLogRaw;
import com.efira.app.modem.qc.QmiChanges;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A .log file (or gzipped: .log.gz), with the raw packets of the phone's modem among the recorder's own
 * records:
 *
 * <pre>
 *   21 4E 53 47                     its magic
 *   [varint n][n bytes]             a head in XML: the modem's module (the first test/modules/module/type:
 *                                   ModuleQualcomm, ModuleExynos, ModuleMediatek, ModuleHisilicon) and the phone (host:
 *                                   manufacturer, model, sdk_int, radio — none where a PC recorded a modem over a serial
 *                                   port)
 *   [u8 module][varint SIM][varint µs since the start][u8 type][varint group][varint length][data]   the records
 * </pre>
 *
 * Varints are little-endian groups of seven bits. The module and the type are one byte each (some logs have records
 * of type F0): read as varints, the records after them would be lost. The group is 0 but where said below. The module:
 * 0 the recorder itself; the modem's, as the
 * head numbers it (its module's index, 1); FF another processor. Its DIAG logs are left out but for the NR ones
 * (0xB800–0xBFFF): a phone of the first 5G generation (Snapdragon 855 with an X50) has NR in a modem of its own, LTE
 * and NAS in the chip's, and the two write to one log. The X50 has its own clock, seconds off the chip's, so the time of
 * its logs is set to the chip's ({@link ModemClock}). The rest of FF (0x1FFB) carries no time of a modem's clock and
 * would throw it years ahead. The records read, by type:
 * <ul>
 *   <li>0x00 — the start: u64 µs since 1970; the records after it count from it;</li>
 *   <li>0x03 — a modem's record behind a mask (older logs keep whole DIAG codes so, LTE RRC and NAS among them):
 *       its whole words of four bytes, not the one to three bytes after them, XORed with a key of four bytes, one for the
 *       file, over [u16 the record's type, 0x10][u16 mark][its data]. The mark is 0xABC8, in the first such logs the DIAG
 *       code once more. Read as the record it holds ({@link Records#unmask});</li>
 *   <li>0x10 — a Qualcomm DIAG log without its command and length: [u16 length][u16 code][u64 time][payload]. SIM 0 is
 *       the SIM with mobile data when the log began, whatever its slot ({@link #slots});</li>
 *   <li>0x11 — an answer to a command of the recorder's: [u32 1][u32 service][a QMI message from its control byte on].
 *   Read
 *       for the changes to the modem's network types and bands ({@link QmiChanges});</li>
 *   <li>0x21, and 0x11 and 0x12 of group 1 — a test download's or upload's state ({@link TestSteps});</li>
 *   <li>0x1C — a DIAG packet that is no plain log: of these an asynchronous log (0x9E) goes on as it is, and
 *       {@link QcPackets} counts it as enciphered or reads it;</li>
 *   <li>0x16 — a standalone SIP message: [u16 version 1][u8 response][u8 direction][3 bytes][len+src IP][u16 src port]
 *       [len+dst IP][u16 dst port][len+Call-ID][u32 method]([u32 status][len+reason] when response)[u32 len][text],
 *       wrapped as an IMS SIP log (0x156E, version 1) when the modem's own stream carries none;</li>
 *   <li>0x18 — a Shannon DM frame's fields: [u16 interface version][u16 sequence][u8 way][u8 group][u8 command]
 *       [u32 tick][payload];</li>
 *   <li>0x19 — a piece of a MediaTek logger port's stream: [0B][a frame's 16-byte head], or the frame's own records
 *       ([u8 type][u24 length]…, as long as the head says), each whole; [08 …] is the recorder's own;</li>
 *   <li>0x35 — Android's own: [kind 0x40…0x44][JSON] — places (an event «change» with latitude, longitude and its
 *       time), the SIMs (defaultDataSubscriptionId, subscriptions' slots and names), and 0x42 telephony
 *       (ScheduleCellInfo and serviceState: fallback cell identities, bandwidths and operator names) —; in older logs
 *       binary, a place [20][u32][f64 latitude][f64 longitude][f64 altitude][f32 ×3][u64 µs since 1970], cell info
 *       [00] and service state [05];</li>
 *   <li>0x30 — a GPS receiver's sentence (NMEA 0183): RMC and GGA give places where Android's give none.</li>
 * </ul>
 * Others, the recorder's own enciphered ones among them, are not read. A log cut short (copied while it was written)
 * ends with
 * its last whole record.
 *
 * <p>Read in passes, each from the file's start: {@link #survey} (the SIMs, places, when the streams begin), then the
 * modem's own: Qualcomm packets as a {@link QcPackets.Source} ({@link Packets}); Shannon frames as a .sdmraw with an
 * .idx of their wall times ({@link #frames}); the MediaTek stream as a .muxraw ({@link #mediatek}).
 */
final class FieldLog {
    static final byte[] MAGIC = {0x21, 0x4E, 0x53, 0x47};
    /** A record longer than this is taken for damage: the log ends before it. */
    private static final int MOST = 64 << 20;
    private static final Pattern MODULE = Pattern.compile("<type>\\s*(Module\\w+)\\s*</type>");
    private static final Pattern MODULE_BLOCK = Pattern.compile("<module>(.*?)</module>", Pattern.DOTALL);
    private static final Pattern INDEX = Pattern.compile("<index>\\s*(\\d{1,3})\\s*</index>");
    private static final Pattern ROOT_START = Pattern.compile("<(?:root|config)\\b[^>]*\\sstart=\"([^\"]+)\"");

    final Path file;
    /** The modem's module as the head names it («ModuleQualcomm»); null when it names none. */
    final String module;
    /** qualcomm, shannon or mediatek; null for a modem not read here (HiSilicon) or none. */
    final String vendor;
    /** The modem's module: the records of its stream come from it (the module's index in the head, 1 where none). */
    final int modemModule;
    private final String maker, model;
    /** Android's SDK level (0 where the head has none), the modem's firmware. */
    final int sdk;
    final String radio;
    private final long headStartUs;

    // What the survey found.
    private boolean surveyed;
    private final TreeSet<Long> sims = new TreeSet<>();
    private Map<Long, Long> slots = Map.of();
    private final List<Places.Fix> places = new ArrayList<>(), binaryPlaces = new ArrayList<>(), rmcPlaces = new ArrayList<>(), ggaPlaces = new ArrayList<>();
    private final Map<String, Integer> subToSlot = new HashMap<>();
    private final Map<Integer, String> simCarriers = new HashMap<>();
    private final Map<Integer, List<TimedName>> serviceCarriers = new HashMap<>();
    private final List<CellSample<LteCellId>> lteSamples = new ArrayList<>();
    private final List<CellSample<IphoneTrace.NrCellId>> nrSamples = new ArrayList<>();
    private final List<CellSample<Long>> wcdmaSamples = new ArrayList<>();
    private final List<CellSample<Integer>> gsmSamples = new ArrayList<>();
    private final List<BinaryCell> binaryCells = new ArrayList<>();
    private final Map<Integer, Integer> binaryMncDigits = new HashMap<>();
    private final IphoneTrace.Names<LteCellId> androidLte = new IphoneTrace.Names<>();
    private final IphoneTrace.Names<IphoneTrace.NrCellId> androidNr = new IphoneTrace.Names<>();
    private final IphoneTrace.Names<Long> androidWcdma = new IphoneTrace.Names<>();
    private final IphoneTrace.Names<Integer> androidGsm = new IphoneTrace.Names<>();
    private final Map<Integer, List<CellSample<Integer>>> binaryLteByPci = new HashMap<>();
    private final Map<Integer, List<CellSample<Integer>>> binaryWcdmaByPsc = new HashMap<>();
    private final List<SipRaw> sipRaws = new ArrayList<>();
    private final TestSteps tests = new TestSteps();
    private final QmiChanges changes = new QmiChanges();
    private final List<Forced> forced = new ArrayList<>();

    private record TimedName(long ms, String name) {
    }

    private record CellSample<K>(long ms, K key, IphoneTrace.Named named) {
    }

    private record BinaryCell(long ms, int rat, int mcc, int mnc, int tac, long cellId, int pci) {
    }

    private record SipRaw(long sim, long ms, byte[] payload) {
    }

    /** A change to the modem's settings; [slot] null where its client was bound to no SIM. */
    private record Forced(long ms, Integer slot, String text) {
    }

    private static final long BINARY_CELL_WINDOW_MS = 60_000L;
    private static final long SIP_NUMBERS = 1L << 41;
    /** The first Shannon frame's interface version (major × 100 + minor); null without one. */
    Integer icd;
    /** When the log began and when its MediaTek stream did, µs since 1970; −1 unknown. */
    private long startUs = -1, mediatekUs = -1;
    long records;
    /** The work folder the survey wrote the modem's stream into, and what it made there (null: none). */
    private Path copiedTo, copied;

    private FieldLog(Path file, String head) {
        this.file = file;
        Matcher m = MODULE.matcher(head);
        module = m.find() ? m.group(1) : null;
        vendor = module == null ? null : switch (module) {
            case "ModuleQualcomm" -> "qualcomm";
            case "ModuleExynos" -> "shannon";
            case "ModuleMediatek" -> "mediatek";
            default -> null;
        };
        int index = 1;
        for (Matcher b = MODULE_BLOCK.matcher(head); b.find(); ) {
            if (!MODULE.matcher(b.group(1)).find()) continue;
            Matcher i = INDEX.matcher(b.group(1));
            if (i.find()) index = Integer.parseInt(i.group(1));
            break;
        }
        modemModule = index;
        String host = block(head, "host");
        maker = value(host, "manufacturer");
        model = value(host, "model");
        String level = value(host, "sdk_int");
        sdk = level != null && level.matches("\\d{1,3}") ? Integer.parseInt(level) : 0;
        String r = value(host, "radio");
        radio = r == null ? null : r.split(",")[0].trim().replaceAll("\\s+", " ");
        Matcher s = ROOT_START.matcher(head);
        long at = -1;
        if (s.find()) {
            try {
                Instant i = Instant.parse(s.group(1));
                at = i.getEpochSecond() * 1_000_000L + i.getNano() / 1000;
            } catch (DateTimeParseException bad) {
                // no start in the head
            }
        }
        headStartUs = at;
    }

    /** [file]'s head read: what modem, what phone. */
    static FieldLog open(Path file) throws IOException, Open.Refused {
        try (InputStream in = stream(file, new QcPackets.Counter())) {
            String head = head(in);
            if (head == null) throw new Open.Refused("the log's head is not whole");
            return new FieldLog(file, head);
        }
    }

    /** The phone as Android names it («Google Pixel 9»), as the recorder's own logs do; null where a PC recorded. */
    String device() {
        if (model == null) return null;
        String name = maker == null || model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT)) ? model : maker + " " + model;
        return name.length() > 48 ? name.substring(0, 48) : name;
    }

    /** The modem for the person, when it is not one read here: «HiSilicon». */
    String modemName() {
        if (module == null) return null;
        String name = module.startsWith("Module") ? module.substring(6) : module;
        return name.equalsIgnoreCase("Hisilicon") ? "HiSilicon" : name;
    }

    // ── Reading ───────────────────────────────────────────────────────────

    /**
     * The file's bytes, inflated where it is gzipped; the bytes taken from the file itself counted in [read]. Not
     * buffered again: {@link Records} has a buffer of its own, and a buffered read that loops for more (as
     * BufferedInputStream's does) drops what it took when the inflater fails at the end of a log cut short.
     */
    static InputStream stream(Path file, QcPackets.Counter read) throws IOException {
        InputStream raw = new QcPackets.CountingInput(new BufferedInputStream(Files.newInputStream(file), 1 << 20), read);
        raw.mark(2);
        int a = raw.read(), b = raw.read();
        raw.reset();
        return a == 0x1F && b == 0x8B ? new GZIPInputStream(raw, 1 << 16) : raw;
    }

    /** Whether [b] (a file's first [n] bytes) opens a log: the magic, as it is or inside gzip. */
    static boolean is(byte[] b, int n) {
        if (n >= 4 && b[0] == MAGIC[0] && b[1] == MAGIC[1] && b[2] == MAGIC[2] && b[3] == MAGIC[3]) return true;
        if (n < 18 || (b[0] & 0xFF) != 0x1F || (b[1] & 0xFF) != 0x8B) return false;
        try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(b, 0, n), 512)) {
            byte[] four = Io.read(in, 4);
            return four.length == 4 && four[0] == MAGIC[0] && four[1] == MAGIC[1] && four[2] == MAGIC[2] && four[3] == MAGIC[3];
        } catch (IOException notGzip) {
            return false;
        }
    }

    /** The magic and the head's XML; null when the stream is not a log or its head is cut short. */
    static String head(InputStream in) throws IOException {
        byte[] magic = Io.read(in, 4);
        if (magic.length < 4 || magic[0] != MAGIC[0] || magic[1] != MAGIC[1] || magic[2] != MAGIC[2] || magic[3] != MAGIC[3]) return null;
        long n = varint(in);
        if (n < 0 || n > MOST) return null;
        byte[] xml = Io.read(in, (int) n);
        if (xml.length < n) return null;
        return new String(xml, StandardCharsets.UTF_8);
    }

    /** A varint; −1 at the stream's end or past ten bytes. */
    private static long varint(InputStream in) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 70; shift += 7) {
            int b = in.read();
            if (b < 0) return -1;
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
        }
        return -1;
    }

    /**
     * The records one after another: {@link #next} reads one into its fields; [at] is its time, µs since 1970. Read
     * through a buffer of its own: a byte at a time from the stream, its lock and the thread's interrupt flag (checked
     * every {@link #CHECK_EVERY} records) cost more than the inflating of a log of many small records.
     */
    static final class Records {
        private static final int CHECK_EVERY = 4096;
        private final InputStream in;
        private final byte[] buffer = new byte[1 << 18];
        private int pos, end;
        private int count;
        int module, length;
        long sim, type, group, at;
        byte[] data = new byte[1 << 16];
        /** The start the records count from: the head's, then the last start record's. */
        private long start;

        Records(InputStream in, long start) {
            this.in = in;
            this.start = Math.max(0, start);
        }

        /** False at the end: the file's, or a record cut short or damaged. InterruptedIOException: the conversion stopped. */
        boolean next() throws IOException {
            if (++count % CHECK_EVERY == 0 && Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("stopped");
            try {
                int m = read();
                if (m < 0) return false;
                long sim = varint(), us = varint(), type = read(), group = varint(), length = varint();
                if (sim < 0 || us < 0 || type < 0 || group < 0 || length < 0 || length > MOST) return false;
                if (data.length < length) data = new byte[(int) Math.max(length, data.length * 2L)];
                if (!take((int) length)) return false;
                module = m;
                this.sim = sim;
                this.type = type;
                this.group = group;
                this.length = (int) length;
                if (type == 0x00 && length == 8) start = Detect.u64(data, 0);
                at = start + us;
                if (type == 0x03) unmask();
                return true;
            } catch (EOFException | ZipException cutShort) {
                return false;
            }
        }

        private static final int MASKED_TYPE = 0x10, MARK = 0xABC8;
        /** The file's mask, its first byte lowest; known from the first masked record it can be told from. */
        private int mask;
        private boolean maskKnown;

        /** The masked record in [data] as the DIAG log it holds; left as it is when it holds no whole one. */
        private void unmask() {
            if (length < 16 || !maskKnown && !(maskKnown = findMask())) return;
            int head = (int) Detect.u32(data, 0) ^ mask, next = (int) Detect.u32(data, 4) ^ mask;
            int mark = head >>> 16, code = next >>> 16;
            if ((head & 0xFFFF) != MASKED_TYPE || mark != MARK && mark != code || (next & 0xFFFF) != length - 4) return;
            int words = (length & ~3) - 4;
            length -= 4;
            for (int i = 0; i < words; i++) data[i] = (byte) (data[i + 4] ^ mask >>> 8 * (i & 3));
            System.arraycopy(data, words + 4, data, words, length - words);
            type = MASKED_TYPE;
        }

        /**
         * The mask from the record in [data]: its type and mark are known, and the log's own length must then come out as
         * the record's. With the code for a mark (the two masked words are equal) only the lower half is known so; the
         * upper one covers the upper 16 bits of the log's time, which the recorder's time tells: the log must then be
         * stamped within a day of it.
         */
        private boolean findMask() {
            int key = (int) Detect.u32(data, 0) ^ (MASKED_TYPE | MARK << 16);
            if ((Detect.u16(data, 4) ^ key & 0xFFFF) != length - 4) return false;
            if (Detect.u16(data, 2) != Detect.u16(data, 6)) {
                mask = key;
                return true;
            }
            long ms = Math.floorDiv(at, 1000L), upper = (ms - Detect.GPS_EPOCH_MS) * 4 / 5 >>> 32;
            for (long u = upper - 1; u <= upper + 1; u++) {
                key = key & 0xFFFF | (Detect.u16(data, 14) ^ (int) u & 0xFFFF) << 16;
                long ts = Detect.u64(data, 8) ^ (key & 0xFFFFFFFFL | (long) key << 32);
                if (Math.abs(Detect.diagMs(ts) - ms) < 86_400_000L) {
                    mask = key;
                    return true;
                }
            }
            return false;
        }

        private boolean fill() throws IOException {
            int n = in.read(buffer, 0, buffer.length);
            pos = 0;
            end = Math.max(0, n);
            return n > 0;
        }

        /** A byte; −1 at the stream's end. */
        private int read() throws IOException {
            if (pos == end && !fill()) return -1;
            return buffer[pos++] & 0xFF;
        }

        /** As {@link FieldLog#varint}. */
        private long varint() throws IOException {
            long value = 0;
            for (int shift = 0; shift < 70; shift += 7) {
                int b = read();
                if (b < 0) return -1;
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return value;
            }
            return -1;
        }

        /** The next [n] bytes into [data]; false when the stream ends first. */
        private boolean take(int n) throws IOException {
            for (int done = 0; done < n; ) {
                if (pos == end && !fill()) return false;
                int k = Math.min(n - done, end - pos);
                System.arraycopy(buffer, pos, data, done, k);
                pos += k;
                done += k;
            }
            return true;
        }
    }

    /** The log read from its start, past its head. */
    private Records records(QcPackets.Counter read, InputStream[] opened) throws IOException {
        InputStream in = stream(file, read);
        opened[0] = in;
        if (head(in) == null) throw new IOException("not a log");
        return new Records(in, headStartUs);
    }

    // ── The survey ────────────────────────────────────────────────────────

    /**
     * Reads the log once through for what the modem's own stream does not say (its progress from [from] to [to]): the
     * SIMs of the DIAG logs and the slot of each, places, the start, the first Shannon interface version, when the
     * MediaTek stream began. With [work], a Shannon or MediaTek modem's stream is written there on the way, as
     * {@link #frames} and {@link #mediatek} write it: one pass less through the log.
     */
    void survey(Progress progress, double from, double to, Path work) throws IOException {
        if (surveyed) return;
        QcPackets.Counter read = new QcPackets.Counter();
        long size = Math.max(1, Files.size(file));
        InputStream[] opened = new InputStream[1];
        try (Copy copy = work == null ? null : copy(work)) {
            Records r = records(read, opened);
            while (r.next()) {
                records++;
                if (copy != null) copy.see(r);
                if (r.type == 0x00 && r.length == 8 && startUs < 0) startUs = Detect.u64(r.data, 0);
                else if (r.module != modemModule && (r.type == 0x10 || r.type == 0x18 || r.type == 0x19)) continue;
                else if (r.type == 0x10) sims.add(r.sim);
                else if (r.type == 0x18 && r.length >= 11 && icd == null) icd = Detect.u16(r.data, 0);
                else if (r.type == 0x19 && mediatekUs < 0 && frameHead(r)) mediatekUs = r.at;
                else if (r.type == 0x35 && r.length >= 1) android(r);
                else if (r.type == 0x30 && r.length >= 6) nmea(r);
                else if (r.type == 0x16 && r.module != 0xFF && r.length >= 16) sip(r);
                else if (r.type == 0x21 && r.length > 4) tests.json(r.at, r.data, r.length);
                else if (r.group == 1 && (r.type == 0x11 || r.type == 0x12) && r.length > 0) tests.binary(r.at, r.type == 0x12, r.data, r.length);
                else if (r.group == 0 && r.type == 0x11 && r.length >= 15 && Detect.u32(r.data, 0) == 1) qmi(r);
                if (progress != null && (records & 0x3FFF) == 0) progress.at(from + (to - from) * read.bytes / size);
            }
            if (copy != null) {
                copied = copy.made();
                copiedTo = work;
            }
        } finally {
            if (opened[0] != null) opened[0].close();
        }
        if (startUs < 0) startUs = headStartUs;
        finalizeSurvey();
        surveyed = true;
    }

    /** The modem's stream written into the work folder as the records go by; null for a Qualcomm modem's. */
    private Copy copy(Path work) throws IOException {
        if ("shannon".equals(vendor)) return new Frames(work);
        if ("mediatek".equals(vendor)) return new Mux(work);
        return null;
    }

    /** A pass through the log for [copy] alone. */
    private Path pass(Copy copy, Progress progress, double from, double to) throws IOException {
        QcPackets.Counter read = new QcPackets.Counter();
        long size = Math.max(1, Files.size(file)), n = 0;
        InputStream[] opened = new InputStream[1];
        try (copy) {
            Records r = records(read, opened);
            while (r.next()) {
                if ((++n & 0x3FFF) == 0) progress.at(from + (to - from) * read.bytes / size);
                copy.see(r);
            }
            return copy.made();
        } finally {
            if (opened[0] != null) opened[0].close();
        }
    }

    /** A writer of the modem's stream: {@link #see} each record, then {@link #made} (null: the log had none of it). */
    private interface Copy extends AutoCloseable {
        void see(Records r) throws IOException;

        Path made() throws IOException;

        @Override
        void close() throws IOException;
    }

    private static boolean frameHead(Records r) {
        return r.length == 17 && r.data[0] == 0x0B && Detect.u32(r.data, 1) == 0x10EFCAACL;
    }

    /** Android's record: a place, the SIMs' slots and names, or telephony fallback (cells, operator names). */
    private void android(Records r) {
        int kind = r.data[0] & 0xFF;
        if (kind < 0x40 || kind > 0x44) {
            binary(r);
            return;
        }
        String text = new String(r.data, 1, r.length - 1, StandardCharsets.UTF_8);
        boolean place = text.contains("\"latitude\"");
        boolean subscriptions = text.contains("\"defaultDataSubscriptionId\"") || text.contains("\"subscriptions\"");
        boolean telephony = kind == 0x42 && (text.contains("\"cells\"") || text.contains("\"operator-long\"") || text.contains("\"operator-short\""));
        if (!place && !subscriptions && !telephony) return;
        JSONObject said;
        try {
            said = new JSONObject(text);
        } catch (JSONException bad) {
            return;
        }
        if (subscriptions) {
            if (slots.isEmpty()) {
                Map<Long, Long> found = slotsOf(said);
                if (found != null) slots = found;
            }
            subscriptions(said);
        }
        if (telephony) telephony(said, r);
        if (place && "change".equals(said.opt("event")) && said.has("latitude") && said.has("longitude")) {
            double time = said.optDouble("time", 0);
            if (!(time != 0 && Double.isFinite(time))) time = r.at / 1e6;
            double seconds = time > 1e11 ? time / 1000 : time;
            fix(places, Math.floorDiv(Math.round(seconds * 1e6), 1000L), said.optDouble("latitude", Double.NaN), said.optDouble("longitude", Double.NaN));
        }
    }

    private void subscriptions(JSONObject said) {
        JSONArray list = said.optJSONArray("subscriptions");
        if (list == null) return;
        for (int i = 0; i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null) continue;
            int slot = s.optInt("simSlotIndex", -1);
            if (slot != 0 && slot != 1) continue;
            if (s.has("subscriptionId") && !s.isNull("subscriptionId")) {
                subToSlot.put(String.valueOf(s.opt("subscriptionId")), slot);
            }
            String name = cleanCarrier(s.optString("carrierName", ""));
            if (name.isEmpty()) name = cleanCarrier(s.optString("displayName", ""));
            if (!name.isEmpty()) simCarriers.put(slot, name);
        }
    }

    private void telephony(JSONObject said, Records r) {
        long ms = Math.floorDiv(r.at, 1000L);
        String event = said.optString("event", "");
        if ("serviceState".equals(event) || said.has("operator-long") || said.has("operator-short")) {
            String name = cleanCarrier(said.optString("operator-long", ""));
            if (name.isEmpty()) name = cleanCarrier(said.optString("operator-short", ""));
            int slot = slotOfTelephony(said, r.sim);
            if (!name.isEmpty() && (slot == 0 || slot == 1)) {
                List<TimedName> list = serviceCarriers.computeIfAbsent(slot, k -> new ArrayList<>());
                if (list.isEmpty() || !list.get(list.size() - 1).name().equals(name)) {
                    list.add(new TimedName(ms, name));
                }
            }
        }
        if ("ScheduleCellInfo".equals(event) || said.has("cells")) {
            JSONArray cells = said.optJSONArray("cells");
            if (cells == null) return;
            for (int i = 0; i < cells.length(); i++) {
                JSONObject c = cells.optJSONObject(i);
                if (c == null) continue;
                String type = c.optString("type", "");
                NasPlmn net = plmnOf(c.optString("mcc", ""), c.optString("mnc", ""));
                switch (type) {
                    case "lte" -> {
                        long earfcn = c.optLong("earfcn", -1);
                        int pci = c.optInt("pci", -1);
                        if (earfcn < 0 || earfcn > 262_143 || pci < 0 || pci > 503) break;
                        Long eci = validLong(c, "eci", 1L, 0x0FFFFFFFL);
                        Integer tac = validInt(c, "tac", 0, 0xFFFF);
                        Double bw = lteBandwidthMhz(c.optInt("bandWidth", -1));
                        if (eci != null || tac != null || net != null || bw != null) {
                            lteSamples.add(new CellSample<>(ms, new LteCellId(earfcn, pci), new IphoneTrace.Named(eci, tac, net, bw)));
                        }
                    }
                    case "nr5g" -> {
                        long arfcn = c.optLong("arfcn", -1);
                        int pci = c.optInt("pci", -1);
                        if (arfcn < 0 || arfcn > 3_279_165 || pci < 0 || pci > 1007) break;
                        Long nci = validLong(c, "nci", 1L, 0xFFFFFFFFFL);
                        Integer tac = validInt(c, "tac", 0, 0xFFFFFF);
                        if (nci != null || tac != null || net != null) {
                            nrSamples.add(new CellSample<>(ms, new IphoneTrace.NrCellId(arfcn, pci), new IphoneTrace.Named(nci, tac, net, null)));
                        }
                    }
                    case "umts" -> {
                        int uarfcn = c.optInt("uarfcn", -1);
                        int psc = c.optInt("psc", -1);
                        if (uarfcn < 0 || uarfcn > 65535 || psc < 0 || psc > 511) break;
                        Long ci = validLong(c, "ci", 1L, 0x0FFFFFFFL);
                        Integer lac = validInt(c, "lac", 0, 0xFFFF);
                        if (ci != null || lac != null || net != null) {
                            wcdmaSamples.add(new CellSample<>(ms, (((long) uarfcn) << 16) | psc, new IphoneTrace.Named(ci, lac, net, null)));
                        }
                    }
                    case "gsm" -> {
                        int arfcn = c.optInt("arfcn", -1);
                        if (arfcn < 0 || arfcn > 65535) break;
                        Long ci = validLong(c, "ci", 1L, 0xFFFFL);
                        Integer lac = validInt(c, "lac", 0, 0xFFFF);
                        if (ci != null || lac != null || net != null) {
                            gsmSamples.add(new CellSample<>(ms, arfcn, new IphoneTrace.Named(ci, lac, net, null)));
                        }
                    }
                    default -> {
                    }
                }
            }
        }
    }

    private int slotOfTelephony(JSONObject said, long recSim) {
        int s = said.optInt("slotId", -1);
        if (s == 0 || s == 1) return s;
        if (said.has("subId") && !said.isNull("subId")) {
            Integer mapped = subToSlot.get(String.valueOf(said.opt("subId")));
            if (mapped != null) return mapped;
        }
        if (said.optBoolean("default", false) && slots.containsKey(0L)) {
            return slots.get(0L).intValue();
        }
        return slots.getOrDefault(recSim, recSim).intValue();
    }

    private static String cleanCarrier(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        return t.isEmpty() || "null".equalsIgnoreCase(t) ? "" : t;
    }

    private static NasPlmn plmnOf(String mcc, String mnc) {
        if (mcc == null || mnc == null) return null;
        String c = mcc.trim(), n = mnc.trim();
        if (c.length() != 3 || (n.length() != 2 && n.length() != 3)) return null;
        if (!allDigits(c) || !allDigits(n)) return null;
        return new NasPlmn(c, n);
    }

    private static boolean allDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return !s.isEmpty();
    }

    private static Long validLong(JSONObject o, String key, long min, long max) {
        if (!o.has(key) || o.isNull(key)) return null;
        long v = o.optLong(key, Long.MIN_VALUE);
        return v >= min && v <= max ? v : null;
    }

    private static Integer validInt(JSONObject o, String key, int min, int max) {
        if (!o.has(key) || o.isNull(key)) return null;
        long v = o.optLong(key, Long.MIN_VALUE);
        return v >= min && v <= max ? (int) v : null;
    }

    private static Double lteBandwidthMhz(int khz) {
        return switch (khz) {
            case 1400 -> 1.4;
            case 3000 -> 3.0;
            case 5000 -> 5.0;
            case 10000 -> 10.0;
            case 15000 -> 15.0;
            case 20000 -> 20.0;
            default -> null;
        };
    }

    /** Binary records of older logs: a place (0x20), cell info (0x00), service state (0x05). */
    private void binary(Records r) {
        int kind = r.data[0] & 0xFF;
        if (kind == 0x20) {
            if (r.length < 49) return;
            double lat = Double.longBitsToDouble(Detect.u64(r.data, 5)), lon = Double.longBitsToDouble(Detect.u64(r.data, 13));
            long us = Detect.u64(r.data, 41);
            fix(binaryPlaces, Math.floorDiv(us, 1000L), lat, lon);
        } else if (kind == 0x05) {
            if (r.length < 21 || (r.data[1] & 0xFF) != 1) return;
            int mcc = (int) Detect.u32(r.data, 12);
            int mnc = (int) Detect.u32(r.data, 16);
            int len = r.data[20] & 0xFF;
            if (mcc < 1 || mcc > 999 || mnc < 0 || mnc > 999 || (len != 5 && len != 6) || 21 + len > r.length) return;
            String plmn = new String(r.data, 21, len, StandardCharsets.US_ASCII);
            if (allDigits(plmn) && Integer.parseInt(plmn.substring(0, 3)) == mcc) {
                binaryMncDigits.put(mcc, len - 3);
            }
        } else if (kind == 0x00) {
            if (r.length < 10 || (r.data[1] & 0xFF) != 1) return;
            int sdk = (int) Detect.u32(r.data, 2);
            long count = Detect.u32(r.data, 6);
            if (count <= 0 || count > 256) return;
            long ms = Math.floorDiv(r.at, 1000L);
            int off = 10;
            for (int i = 0; i < count; i++) {
                if (off + 5 > r.length) break;
                int reg = r.data[off] & 0xFF;
                int ctype = (int) Detect.u32(r.data, off + 1);
                int sz = switch (ctype) {
                    case 0 -> 5;
                    case 1 -> sdk <= 25 ? 41 : 57;
                    case 2 -> 37;
                    case 3 -> 33;
                    default -> -1;
                };
                if (sz < 0 || off + sz > r.length) break;
                if (reg == 1 && (ctype == 1 || ctype == 2)) {
                    long mccL = Detect.u32(r.data, off + 5);
                    long mncL = Detect.u32(r.data, off + 9);
                    long tacL = Detect.u32(r.data, off + 13);
                    long ciL = Detect.u32(r.data, off + 17);
                    long pciL = Detect.u32(r.data, off + 21);
                    int pciMax = ctype == 1 ? 503 : 511;
                    int mcc = mccL >= 1 && mccL <= 999 ? (int) mccL : -1;
                    int mnc = mncL >= 0 && mncL <= 999 ? (int) mncL : -1;
                    int tac = tacL >= 0 && tacL <= 0xFFFFL ? (int) tacL : -1;
                    long ci = ciL >= 1 && ciL <= 0x0FFFFFFFL ? ciL : -1L;
                    int pci = pciL >= 0 && pciL <= pciMax ? (int) pciL : -1;
                    if (pci >= 0 && (ci > 0 || tac >= 0 || (mcc > 0 && mnc >= 0))) {
                        binaryCells.add(new BinaryCell(ms, ctype, mcc, mnc, tac, ci, pci));
                    }
                }
                off += sz;
            }
        }
    }

    /** A standalone SIP message (0x16, version 1), wrapped as an IMS SIP log (0x156E, version 1). */
    private void sip(Records r) {
        if (Detect.u16(r.data, 0) != 1) return;
        int isResponse = r.data[2] & 0xFF;
        int direction = r.data[3] & 0xFF;
        if ((isResponse != 0 && isResponse != 1) || (direction != 0 && direction != 1)) return;
        int off = 7;
        off = skipLenBytes(r.data, off, r.length);
        if (off < 0) return;
        off += 2;
        off = skipLenBytes(r.data, off, r.length);
        if (off < 0) return;
        off += 2;
        off = skipLenBytes(r.data, off, r.length);
        if (off < 0 || off + 4 > r.length) return;
        off += 4;
        if (isResponse != 0) {
            if (off + 4 > r.length) return;
            off += 4;
            off = skipLenBytes(r.data, off, r.length);
        }
        if (off < 0 || off + 4 > r.length) return;
        long textLen = Detect.u32(r.data, off);
        off += 4;
        if (textLen <= 0 || textLen > 0xFFFF || off + textLen > r.length) return;
        int n = (int) textLen;
        byte[] payload = new byte[16 + n];
        payload[0] = 1;
        payload[1] = (byte) direction;
        payload[4] = payload[6] = (byte) n;
        payload[5] = payload[7] = (byte) (n >>> 8);
        System.arraycopy(r.data, off, payload, 16, n);
        sipRaws.add(new SipRaw(r.sim, Math.floorDiv(r.at, 1000L), payload));
    }

    private void qmi(Records r) {
        for (String text : changes.heard((int) Detect.u32(r.data, 4), java.util.Arrays.copyOfRange(r.data, 8, r.length))) {
            forced.add(new Forced(Math.floorDiv(r.at, 1000L), changes.getSim(), text));
        }
    }

    /**
     * The test downloads' and uploads' steps and the changes to the modem's settings between the readings of [first] and
     * [last]: the steps under the SIM with mobile data, the changes under the one the modem was told them for.
     */
    void lines(Timeline timeline, long first, long last) {
        int data = slots.getOrDefault(0L, -1L).intValue();
        for (TestSteps.Step step : tests.steps) {
            if (step.ms() >= first && step.ms() <= last) timeline.line(step.ms(), data, step.text(), false);
        }
        for (Forced f : forced) {
            if (f.ms() >= first && f.ms() <= last) timeline.line(f.ms(), f.slot() != null ? f.slot() : Math.max(0, data), f.text(), true);
        }
    }

    private static int skipLenBytes(byte[] b, int off, int end) {
        if (off < 0 || off >= end) return -1;
        int next = off + 1 + (b[off] & 0xFF);
        return next > end ? -1 : next;
    }

    private void finalizeSurvey() {
        for (List<TimedName> list : serviceCarriers.values()) {
            list.sort(Comparator.comparingLong(TimedName::ms));
        }
        lteSamples.sort(Comparator.comparingLong(CellSample::ms));
        for (CellSample<LteCellId> s : lteSamples) androidLte.put(s.key(), s.ms(), s.named(), false);
        nrSamples.sort(Comparator.comparingLong(CellSample::ms));
        for (CellSample<IphoneTrace.NrCellId> s : nrSamples) androidNr.put(s.key(), s.ms(), s.named(), false);
        wcdmaSamples.sort(Comparator.comparingLong(CellSample::ms));
        for (CellSample<Long> s : wcdmaSamples) androidWcdma.put(s.key(), s.ms(), s.named(), false);
        gsmSamples.sort(Comparator.comparingLong(CellSample::ms));
        for (CellSample<Integer> s : gsmSamples) androidGsm.put(s.key(), s.ms(), s.named(), false);
        if (!binaryCells.isEmpty()) {
            binaryCells.sort(Comparator.comparingLong(BinaryCell::ms));
            for (BinaryCell bc : binaryCells) {
                NasPlmn net = null;
                if (bc.mcc() > 0 && bc.mnc() >= 0) {
                    int digits = binaryMncDigits.getOrDefault(bc.mcc(), bc.mnc() >= 100 ? 3 : 2);
                    if (digits == 3 && bc.mnc() < 1000) {
                        net = new NasPlmn(String.format(Locale.ROOT, "%03d", bc.mcc()), String.format(Locale.ROOT, "%03d", bc.mnc()));
                    } else if (digits == 2 && bc.mnc() < 100) {
                        net = new NasPlmn(String.format(Locale.ROOT, "%03d", bc.mcc()), String.format(Locale.ROOT, "%02d", bc.mnc()));
                    }
                }
                Long ci = bc.cellId() > 0 ? bc.cellId() : null;
                Integer tac = bc.tac() >= 0 ? bc.tac() : null;
                if (ci == null && tac == null && net == null) continue;
                IphoneTrace.Named named = new IphoneTrace.Named(ci, tac, net, null);
                Map<Integer, List<CellSample<Integer>>> target = bc.rat() == 1 ? binaryLteByPci : binaryWcdmaByPsc;
                target.computeIfAbsent(bc.pci(), k -> new ArrayList<>()).add(new CellSample<>(bc.ms(), bc.pci(), named));
            }
        }
    }

    boolean hasCarriers() {
        return !serviceCarriers.isEmpty() || !simCarriers.isEmpty();
    }

    String carrierAt(int slot, long ms) {
        List<TimedName> list = serviceCarriers.get(slot);
        if (list != null && !list.isEmpty()) {
            int lo = 0, hi = list.size() - 1, best = 0;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (list.get(mid).ms() <= ms) {
                    best = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            return list.get(best).name();
        }
        return simCarriers.getOrDefault(slot, "");
    }

    Map<LteCellId, IphoneTrace.Named> lteFallbackAt(long ms) {
        return lteSamples.isEmpty() ? Map.of() : androidLte.at(ms);
    }

    Map<IphoneTrace.NrCellId, IphoneTrace.Named> nrFallbackAt(long ms) {
        return nrSamples.isEmpty() ? Map.of() : androidNr.at(ms);
    }

    IphoneTrace.Named lteFallbackByPci(int pci, long ms) {
        return nearest(binaryLteByPci.get(pci), ms);
    }

    IphoneTrace.Named wcdmaFallback(int uarfcn, int psc, long ms) {
        if (!wcdmaSamples.isEmpty()) {
            IphoneTrace.Named exact = androidWcdma.at(ms).get((((long) uarfcn) << 16) | psc);
            if (exact != null) return exact;
        }
        return nearest(binaryWcdmaByPsc.get(psc), ms);
    }

    IphoneTrace.Named gsmFallback(int arfcn, long ms) {
        return gsmSamples.isEmpty() ? null : androidGsm.at(ms).get(arfcn);
    }

    private static IphoneTrace.Named nearest(List<CellSample<Integer>> list, long ms) {
        if (list == null || list.isEmpty()) return null;
        int lo = 0, hi = list.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).ms() < ms) lo = mid + 1;
            else hi = mid;
        }
        CellSample<Integer> best = null;
        long bestDiff = Long.MAX_VALUE;
        for (int idx : new int[]{lo - 1, lo}) {
            if (idx < 0 || idx >= list.size()) continue;
            CellSample<Integer> s = list.get(idx);
            long diff = Math.abs(s.ms() - ms);
            if (diff <= BINARY_CELL_WINDOW_MS && diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best == null ? null : best.named();
    }

    static IphoneTrace.Named fill(IphoneTrace.Named primary, IphoneTrace.Named fallback) {
        if (primary == null) return fallback;
        if (fallback == null) return primary;
        return new IphoneTrace.Named(
                primary.getCellId() != null ? primary.getCellId() : fallback.getCellId(),
                primary.getTac() != null ? primary.getTac() : fallback.getTac(),
                primary.getNetwork() != null ? primary.getNetwork() : fallback.getNetwork(),
                primary.getBandwidthMhz() != null ? primary.getBandwidthMhz() : fallback.getBandwidthMhz());
    }

    /** Adds the Android operator name and fills missing identity fields on the primary cell from [log]. */
    static SimRadio enrich(SimRadio sim, FieldLog log, long at) {
        String carrier = sim.getCarrier().isEmpty() ? log.carrierAt(sim.getSlot(), at) : sim.getCarrier();
        boolean carrierChanged = !carrier.equals(sim.getCarrier());
        List<RadioCell> cells = sim.getCells();
        List<RadioCell> updatedCells = null;
        for (int i = 0; i < cells.size(); i++) {
            RadioCell c = cells.get(i);
            if (c.getRole() != CellRole.PRIMARY) continue;
            boolean needsId = c.getMcc() == null || c.getMnc() == null || c.getTac() == null || c.getCellId() == null;
            if (!needsId) break;
            IphoneTrace.Named fb = switch (c.getRat()) {
                case LTE -> {
                    IphoneTrace.Named n = (c.getArfcn() != null && c.getPci() != null)
                            ? log.lteFallbackAt(at).get(new LteCellId(c.getArfcn(), c.getPci())) : null;
                    yield c.getPci() != null ? fill(n, log.lteFallbackByPci(c.getPci(), at)) : n;
                }
                case NR -> (c.getArfcn() != null && c.getPci() != null)
                        ? log.nrFallbackAt(at).get(new IphoneTrace.NrCellId(c.getArfcn(), c.getPci())) : null;
                case WCDMA -> (c.getArfcn() != null && c.getPci() != null)
                        ? log.wcdmaFallback(c.getArfcn(), c.getPci(), at) : null;
                case GSM -> c.getArfcn() != null ? log.gsmFallback(c.getArfcn(), at) : null;
                default -> null;
            };
            if (fb == null) break;
            String mcc = c.getMcc(), mnc = c.getMnc();
            if (mcc == null && mnc == null && fb.getNetwork() != null) {
                mcc = fb.getNetwork().getMcc();
                mnc = fb.getNetwork().getMnc();
            }
            Integer tac = c.getTac() != null ? c.getTac() : fb.getTac();
            Long cellId = c.getCellId() != null ? c.getCellId() : fb.getCellId();
            Integer bw = c.getBandwidthKhz() != null ? c.getBandwidthKhz()
                    : fb.getBandwidthMhz() != null ? (int) Math.round(fb.getBandwidthMhz() * 1000.0) : null;
            if (!java.util.Objects.equals(mcc, c.getMcc()) || !java.util.Objects.equals(mnc, c.getMnc())
                    || !java.util.Objects.equals(tac, c.getTac()) || !java.util.Objects.equals(cellId, c.getCellId())
                    || !java.util.Objects.equals(bw, c.getBandwidthKhz())) {
                updatedCells = new ArrayList<>(cells);
                updatedCells.set(i, new RadioCell(
                        c.getRat(), c.getRole(), mcc, mnc, tac, cellId, c.getPci(), c.getArfcn(), c.getBand(), bw,
                        c.getRsrp(), c.getRsrq(), c.getRssi(), c.getSinr(), c.getCqi(), c.getTimingAdvance(), c.getBeam(),
                        c.getCsiRsrp(), c.getCsiRsrq(), c.getCsiSinr(), c.getTimingAdvanceUs(), c.getSinrReported()));
            }
            break;
        }
        if (!carrierChanged && updatedCells == null) return sim;
        return new SimRadio(sim.getSubscriptionId(), sim.getSlot(), carrier, sim.getMode(),
                updatedCells != null ? updatedCells : cells, sim.getDiag(), sim.getLimited(),
                sim.getPacket(), sim.getEgprs(), sim.getCarriers());
    }

    /** Standalone SIP messages wrapped as synthetic IMS SIP logs (0x156E), ordered by time. */
    List<QcLogRaw> sips() {
        if (sipRaws.isEmpty()) return List.of();
        List<SipRaw> sorted = new ArrayList<>(sipRaws);
        sorted.sort(Comparator.comparingLong(SipRaw::ms));
        List<QcLogRaw> out = new ArrayList<>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            SipRaw s = sorted.get(i);
            long mapped = slots.getOrDefault(s.sim(), s.sim()) + 1;
            int sim = mapped == 1 || mapped == 2 ? (int) mapped : 1;
            out.add(new QcLogRaw(SIP_NUMBERS + i, s.ms(), sim, L3.IMS_SIP, s.payload()));
        }
        return out;
    }

    private static void fix(List<Places.Fix> to, long ms, double lat, double lon) {
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180) return;
        if (lat == 0 && lon == 0) return;
        to.add(new Places.Fix(ms, lat, lon));
    }

    /**
     * The data SIM's slot: its subscription (defaultDataSubscriptionId) among the subscriptions' slots (simSlotIndex);
     * the modem's SIM 0 is that slot, SIM 1 the other.
     */
    private static Map<Long, Long> slotsOf(JSONObject said) {
        JSONArray subscriptions = said.optJSONArray("subscriptions");
        if (subscriptions == null || !said.has("defaultDataSubscriptionId")) return null;
        Object data = said.opt("defaultDataSubscriptionId");
        for (int i = 0; i < subscriptions.length(); i++) {
            JSONObject s = subscriptions.optJSONObject(i);
            if (s == null || !s.has("subscriptionId") || !String.valueOf(s.opt("subscriptionId")).equals(String.valueOf(data))) continue;
            long slot = s.optLong("simSlotIndex", -1);
            return slot == 0 || slot == 1 ? Map.of(0L, slot, 1L, 1 - slot) : null;
        }
        return null;
    }

    /** As {@link #slotsOf(JSONObject)}, of an Android record (null where it says nothing of them). */
    private static Map<Long, Long> slotsOf(Records r) {
        int kind = r.data[0] & 0xFF;
        if (kind < 0x40 || kind > 0x44) return null;
        String text = new String(r.data, 1, r.length - 1, StandardCharsets.UTF_8);
        if (!text.contains("\"defaultDataSubscriptionId\"")) return null;
        try {
            return slotsOf(new JSONObject(text));
        } catch (JSONException bad) {
            return null;
        }
    }

    /**
     * A GPS sentence: RMC with a valid fix (its own UTC date and time), GGA with a fix (its time of day, on the
     * record's day). Its checksum, where it has one, must hold.
     */
    private void nmea(Records r) {
        String line = new String(r.data, 0, r.length, StandardCharsets.US_ASCII).trim();
        if (line.length() < 6 || line.charAt(0) != '$') return;
        int star = line.indexOf('*');
        String body = line.substring(1, star > 0 ? star : line.length());
        if (star > 0) {
            int sum = 0;
            for (int i = 0; i < body.length(); i++) sum ^= body.charAt(i);
            if (star + 3 > line.length() || !line.substring(star + 1, star + 3).equalsIgnoreCase(String.format(Locale.ROOT, "%02X", sum))) return;
        }
        String[] f = body.split(",", -1);
        String kind = f[0].length() == 5 ? f[0].substring(2) : "";
        try {
            if (kind.equals("RMC") && f.length >= 10 && f[2].equals("A") && f[9].length() == 6 && f[1].length() >= 6) {
                int year = Integer.parseInt(f[9].substring(4, 6));
                long day = java.time.LocalDate.of(year < 80 ? 2000 + year : 1900 + year, Integer.parseInt(f[9].substring(2, 4)),
                        Integer.parseInt(f[9].substring(0, 2))).toEpochDay();
                fix(rmcPlaces, day * 86_400_000L + ofDay(f[1]), degrees(f[3], f[4]), degrees(f[5], f[6]));
            } else if (kind.equals("GGA") && f.length >= 7 && !f[6].isEmpty() && !f[6].equals("0") && f[1].length() >= 6) {
                long at = Math.floorDiv(r.at, 1000L), day = Math.floorDiv(at, 86_400_000L) * 86_400_000L;
                long ms = day + ofDay(f[1]);
                if (ms - at > 43_200_000L) ms -= 86_400_000L;
                else if (at - ms > 43_200_000L) ms += 86_400_000L;
                fix(ggaPlaces, ms, degrees(f[2], f[3]), degrees(f[4], f[5]));
            }
        } catch (RuntimeException bad) {
            // not a sentence read here
        }
    }

    /** «hhmmss.ss» as ms since midnight. */
    private static long ofDay(String hhmmss) {
        return Integer.parseInt(hhmmss.substring(0, 2)) * 3_600_000L + Integer.parseInt(hhmmss.substring(2, 4)) * 60_000L
                + Math.round(Double.parseDouble(hhmmss.substring(4)) * 1000);
    }

    /** «ddmm.mmmm» (or dddmm.mmmm) and its hemisphere as degrees; NaN where empty. */
    private static double degrees(String value, String hemisphere) {
        if (value.isEmpty()) return Double.NaN;
        double v = Double.parseDouble(value), whole = Math.floor(v / 100);
        double degrees = whole + (v - whole * 100) / 60;
        return hemisphere.equals("S") || hemisphere.equals("W") ? -degrees : degrees;
    }

    /**
     * The places, in time order: Android's own location events; else (older logs) the binary ones; else the GPS
     * receiver's sentences.
     */
    List<Places.Fix> places() {
        List<Places.Fix> out = new ArrayList<>(!places.isEmpty() ? places : !binaryPlaces.isEmpty() ? binaryPlaces : !rmcPlaces.isEmpty() ? rmcPlaces : ggaPlaces);
        out.sort((a, b) -> Long.compare(a.ms(), b.ms()));
        return out;
    }

    /** When the log began, ms since 1970; null unknown. */
    Long startMs() {
        return startUs < 0 ? null : startUs / 1000;
    }

    /** When the MediaTek stream's first frame came, ms since 1970; null without one. */
    Long mediatekStartMs() {
        return mediatekUs < 0 ? null : mediatekUs / 1000;
    }

    /** The SIMs (of the modem's numbering) that DIAG logs came from, with the slot each is in: «0→1». */
    String simsSeen() {
        StringBuilder out = new StringBuilder();
        for (long sim : sims) out.append(out.length() == 0 ? "" : " ").append(sim).append("→").append(slots.getOrDefault(sim, sim));
        return out.toString();
    }

    // ── Qualcomm ──────────────────────────────────────────────────────────

    /** How the packets are made: behind the multi-SIM header or not, and the slot of each SIM ({@link Packets}). */
    record Packing(boolean named, Map<Long, Long> slots) {
        static Packing of(java.util.Set<Long> sims, Map<Long, Long> slots) {
            boolean other = false;
            for (long sim : sims) other |= slots.getOrDefault(sim, sim) != 0;
            return new Packing(sims.size() > 1 || other, slots);
        }
    }

    /** What the packets go by when not by the survey ({@link #packBy}). */
    private volatile Packing packing;

    /** The packing the survey says. */
    Packing packing() {
        return Packing.of(sims, slots);
    }

    void packBy(Packing p) {
        packing = p;
    }

    /** A first look takes the log's first two minutes, at most this many records. */
    private static final long GLANCE_US = 120_000_000L;
    private static final int GLANCE_RECORDS = 2_000_000;

    /**
     * The packing by a first look at the log ({@link #GLANCE_US}) — for packets made while the survey reads the whole
     * log: the same as the survey's unless a SIM is heard first later, or the data SIM's slot is told later.
     */
    Packing glance() throws IOException {
        TreeSet<Long> heard = new TreeSet<>();
        Map<Long, Long> told = Map.of();
        InputStream[] opened = new InputStream[1];
        try {
            Records r = records(new QcPackets.Counter(), opened);
            long first = Long.MIN_VALUE;
            for (int n = 0; n < GLANCE_RECORDS && r.next(); n++) {
                if (first == Long.MIN_VALUE) first = r.at;
                else if (r.at - first > GLANCE_US) break;
                if (r.type == 0x10 && r.module == modemModule) {
                    heard.add(r.sim);
                } else if (r.type == 0x35 && r.length >= 1 && told.isEmpty()) {
                    Map<Long, Long> said = slotsOf(r);
                    if (said != null) told = said;
                }
            }
        } finally {
            if (opened[0] != null) opened[0].close();
        }
        return Packing.of(heard, told);
    }

    /** Whether packets made by [p] are those of the survey's packing: the same header for each SIM of the log. */
    boolean packsAs(Packing p) {
        Packing s = packing();
        if (p.named() != s.named()) return false;
        if (!s.named()) return true;
        for (long sim : sims) if (p.slots().getOrDefault(sim, sim).longValue() != s.slots().getOrDefault(sim, sim).longValue()) return false;
        return true;
    }

    /**
     * The DIAG logs as packets [10 00 len len][the log]. With two SIMs, or one SIM not in the first slot, each behind
     * the multi-SIM header [98 01 00 00][u32 the slot + 1], as a dual-SIM modem sends it.
     */
    final class Packets implements QcPackets.Source {
        /** µs: the recorder's pause between two modem logs after which the converter's window ends ([0xED]). */
        private static final long GAP_US = 300_000_000L;
        /** ms since 1970, 2010-01-01: a recorder's time before it is none (a log without its start record). */
        private static final long HEARD_FROM_MS = 1_262_304_000_000L;
        private final Records records;
        private final boolean named;
        private final Map<Long, Long> slots;
        private final ModemClock clock = new ModemClock(), secondClock = new ModemClock();
        /** ms: a second modem's log waits this long at most for the first's to reach its time. */
        private static final long HOLD_MS = 1000;
        private final java.util.ArrayDeque<Held> held = new java.util.ArrayDeque<>();
        private long stamped = Long.MIN_VALUE;
        private long lastAt = Long.MIN_VALUE, heardMs = Long.MIN_VALUE;
        private final java.util.ArrayDeque<byte[]> after = new java.util.ArrayDeque<>();
        long skipped;

        /** [in]: the log from its start ({@link #stream}); made as {@link #packBy} said, else as the survey says. */
        Packets(InputStream in) throws IOException {
            if (head(in) == null) throw new IOException("not a log");
            records = new Records(in, headStartUs);
            Packing p = packing != null ? packing : packing();
            named = p.named();
            slots = p.slots();
        }

        /**
         * The next packet. Before a modem log: [0xED] alone after a pause of the recorder over [GAP_US] (the converter
         * takes a jump ahead of its clock without a return for a step of the modem's clock, and a pause must stay one);
         * [0xEE][u64 ms since 1970] when the recorder's time moved by a second or more (the converter takes the base of
         * a window's first logs that agrees with it). A second modem's log comes after the first's of its time: ahead of
         * them it would end the converter's windows early, with the first's logs of the last 0.2 s still on their way.
         */
        @Override
        public byte[] next() throws IOException {
            if (!after.isEmpty()) return after.poll();
            while (records.next()) {
                if (records.type == 0x1C && records.module == modemModule && records.length >= 32 && (records.data[0] & 0xFF) == 0x9E) {
                    return java.util.Arrays.copyOf(records.data, records.length);
                }
                if (records.type != 0x10) continue;
                int n = records.length;
                boolean second = records.module == SECOND_MODEM && modemModule != SECOND_MODEM;
                if (second ? n < 12 || Detect.u16(records.data, 2) >>> 11 != 0xB800 >>> 11 : records.module != modemModule) continue;
                if (n < 2 || Detect.u16(records.data, 0) != n) {
                    skipped++;
                    continue;
                }
                if (n >= 12) {
                    long ts = Detect.u64(records.data, 4), ms = Detect.diagMs(ts);
                    (second ? secondClock : clock).heard(Math.floorDiv(records.at, 1000L), ms);
                    if (second) {
                        if (!clock.known()) continue;
                        // Never later than it came: its clock may have been set, which is not told by one log.
                        long lag = Math.min(secondClock.lag(), Math.floorDiv(records.at, 1000L) - ms);
                        ts += (lag - clock.lag()) * (1L << 18) / 5;
                        for (int b = 0; b < 8; b++) records.data[4 + b] = (byte) (ts >>> 8 * b);
                    } else {
                        stamped = ms;
                    }
                }
                int at = named ? 8 : 0;
                byte[] p = new byte[at + 4 + n];
                if (named) {
                    long sim = slots.getOrDefault(records.sim, records.sim) + 1;
                    p[0] = (byte) 0x98;
                    p[1] = 1;
                    for (int b = 0; b < 4; b++) p[4 + b] = (byte) (sim >>> 8 * b);
                }
                p[at] = 0x10;
                p[at + 2] = (byte) n;
                p[at + 3] = (byte) (n >>> 8);
                System.arraycopy(records.data, 0, p, at + 4, n);
                long recorded = Math.floorDiv(records.at, 1000L);
                boolean gap = lastAt != Long.MIN_VALUE && records.at - lastAt > GAP_US;
                lastAt = records.at;
                if (gap) {
                    while (!held.isEmpty()) after.add(held.poll().packet());
                    after.add(new byte[]{(byte) 0xED});
                }
                if (second) held.add(new Held(Detect.diagMs(Detect.u64(records.data, 4)), recorded, p));
                if (recorded >= HEARD_FROM_MS && (gap || heardMs == Long.MIN_VALUE || recorded - heardMs >= 1000 || recorded < heardMs)) {
                    byte[] mark = new byte[9];
                    mark[0] = (byte) 0xEE;
                    for (int b = 0; b < 8; b++) mark[1 + b] = (byte) (recorded >>> 8 * b);
                    after.add(mark);
                    heardMs = recorded;
                }
                if (!second) after.add(p);
                while (!held.isEmpty() && (held.peek().ms() <= stamped || recorded - held.peek().heard() > HOLD_MS)) after.add(held.poll().packet());
                if (!after.isEmpty()) return after.poll();
            }
            return held.isEmpty() ? null : held.poll().packet();
        }
    }

    /** The module of a second modem's records. */
    private static final int SECOND_MODEM = 0xFF;

    /** A second modem's log: its time by the first's clock and when it was recorded, ms since 1970. */
    private record Held(long ms, long heard, byte[] packet) {
    }

    /**
     * How far a modem's clock is behind the recorder's: the least its logs of late came after their own time. A log's way
     * to the recorder takes up to 0.2 s, so the least is nearest the truth; it stands until logs come sooner still, or
     * until all of the last [WINDOW_MS] came later by over [STEP_MS] (the clock was set, or drifts while it searches). A log
     * over [FAR_MS] ahead of the others counts only after [FAR_LOGS] such in a row: single ones have a wrong time.
     */
    static final class ModemClock {
        private static final long WINDOW_MS = 2000, STEP_MS = 250, FAR_MS = 1000, NONE = Long.MAX_VALUE;
        private static final int FAR_LOGS = 8;
        private long lag = NONE, least = NONE, before = NONE, since = Long.MIN_VALUE;
        private int far;

        boolean known() {
            return lag != NONE;
        }

        long lag() {
            return lag;
        }

        /** A log stamped [modemMs] came at [heardMs], both ms since 1970. */
        void heard(long heardMs, long modemMs) {
            long l = heardMs - modemMs;
            if (lag != NONE && l < lag - FAR_MS) {
                if (++far < FAR_LOGS) return;
                least = before = NONE;
                since = heardMs;
                lag = l;
            }
            far = 0;
            if (lag == NONE) {
                since = heardMs;
                lag = l;
            }
            if (heardMs - since >= WINDOW_MS || heardMs < since) {
                before = least;
                least = NONE;
                since = heardMs;
            }
            least = Math.min(least, l);
            if (l < lag) lag = l;
            else if (before != NONE && Math.min(least, before) > lag + STEP_MS) lag = Math.min(least, before);
        }
    }

    // ── Shannon ───────────────────────────────────────────────────────────

    /**
     * The Shannon frames as modem.sdmraw in [work] — [7F][u16 l + 3][00][u16 l][u16 sequence][way][group][command]
     * [u32 tick][payload][7E], l the record's length —, with modem.idx beside it: a frame's wall time where it moved by
     * 20 ms or more. Null when there is none. Written by the survey already where it was given [work].
     */
    Path frames(Path work, Progress progress, double from, double to) throws IOException {
        return work.equals(copiedTo) ? copied : pass(new Frames(work), progress, from, to);
    }

    private final class Frames implements Copy {
        private final Path work, raw;
        private final OutputStream out;
        private final StringBuilder times = new StringBuilder();
        private final byte[] head = new byte[15];
        private long offset, marked = Long.MIN_VALUE;
        private boolean closed;

        Frames(Path work) throws IOException {
            this.work = work;
            raw = work.resolve("modem.sdmraw");
            out = new BufferedOutputStream(Files.newOutputStream(raw), 1 << 18);
        }

        @Override
        public void see(Records r) throws IOException {
            if (r.type != 0x18 || r.module != modemModule || r.length < 11) return;
            long ms = Math.floorDiv(r.at, 1000L);
            if (marked == Long.MIN_VALUE || ms - marked >= 20) {
                times.append(Math.floorDiv(ms, 1000L)).append('.').append(String.format(Locale.ROOT, "%03d", Math.floorMod(ms, 1000L)))
                        .append(' ').append(offset).append('\n');
                marked = ms;
            }
            int l = r.length;
            head[0] = 0x7F;
            head[1] = (byte) (l + 3);
            head[2] = (byte) ((l + 3) >>> 8);
            head[3] = 0;
            head[4] = (byte) l;
            head[5] = (byte) (l >>> 8);
            System.arraycopy(r.data, 2, head, 6, 9);
            out.write(head);
            out.write(r.data, 11, l - 11);
            out.write(0x7E);
            offset += 15 + l - 11 + 1;
        }

        @Override
        public Path made() throws IOException {
            close();
            if (offset == 0) return null;
            Io.write(work.resolve("modem.idx"), times);
            return raw;
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            out.close();
        }
    }

    // ── MediaTek ──────────────────────────────────────────────────────────

    /**
     * The MediaTek logger stream put back together as modem.muxraw in [work]; null when there is none. Written by the
     * survey already where it was given [work].
     */
    Path mediatek(Path work, Progress progress, double from, double to) throws IOException {
        return work.equals(copiedTo) ? copied : pass(new Mux(work), progress, from, to);
    }

    private final class Mux implements Copy {
        private final Path raw;
        private final OutputStream out;
        private long written;
        private boolean closed;

        Mux(Path work) throws IOException {
            raw = work.resolve("modem.muxraw");
            out = new BufferedOutputStream(Files.newOutputStream(raw), 1 << 18);
        }

        @Override
        public void see(Records r) throws IOException {
            if (r.type != 0x19 || r.module != modemModule || r.length == 0) return;
            if (frameHead(r)) {
                out.write(r.data, 1, 16);
                written += 16;
            } else if (r.data[0] != 0x08) {
                out.write(r.data, 0, r.length);
                written += r.length;
            }
        }

        @Override
        public Path made() throws IOException {
            close();
            return written == 0 ? null : raw;
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            out.close();
        }
    }

    // ── Its XML ───────────────────────────────────────────────────────────
    // Plain text matching: the Mac's Java runtime has no XML module.

    private static String block(String xml, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">(.*?)</" + tag + ">", Pattern.DOTALL).matcher(xml);
        return m.find() ? m.group(1) : "";
    }

    private static String value(String xml, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">([^<]*)</" + tag + ">").matcher(xml);
        if (!m.find()) return null;
        String text = m.group(1).replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").trim();
        return text.isEmpty() ? null : text;
    }

    // ── A look from the command line ──────────────────────────────────────

    /**
     * {@code java -cp efira-raw.jar efira.raw.FieldLog <log> <out base>}: the modem's stream as the converter takes
     * it — <base>.qmdl (the packets in HDLC frames), or <base>.sdmraw and <base>.idx, or <base>.muxraw —, the places
     * as <base>.gpx; prints what the log is.
     */
    public static void main(String[] args) throws Exception {
        FieldLog log = open(Paths.get(args[0]));
        Path base = Paths.get(args[1]);
        Path dir = base.toAbsolutePath().getParent();
        String stem = base.getFileName().toString();
        log.survey(null, 0, 0, dir);
        Map<String, Object> said = new HashMap<>();
        said.put("module", log.module);
        said.put("device", log.device());
        said.put("records", log.records);
        said.put("sims", log.simsSeen());
        said.put("start", log.startMs());
        said.put("icd", log.icd);
        said.put("mediatekStart", log.mediatekStartMs());
        said.put("places", log.places().size());
        said.put("gps", log.rmcPlaces.size() + " RMC, " + log.ggaPlaces.size() + " GGA");
        if ("qualcomm".equals(log.vendor)) {
            long packets = 0, skipped;
            try (InputStream in = stream(log.file, new QcPackets.Counter());
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(dir.resolve(stem + ".qmdl")), 1 << 18)) {
                Packets source = log.new Packets(in);
                for (byte[] p; (p = source.next()) != null; ) {
                    if (QcPackets.marker(p)) continue;
                    hdlc(p, out);
                    packets++;
                }
                skipped = source.skipped;
            }
            said.put("packets", packets);
            said.put("skipped", skipped);
        } else if ("shannon".equals(log.vendor)) {
            Path made = log.frames(dir, new Progress(System.err), 0, 0);
            if (made != null) {
                Files.move(made, dir.resolve(stem + ".sdmraw"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Files.move(dir.resolve("modem.idx"), dir.resolve(stem + ".idx"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } else if ("mediatek".equals(log.vendor)) {
            Path made = log.mediatek(dir, new Progress(System.err), 0, 0);
            if (made != null) Files.move(made, dir.resolve(stem + ".muxraw"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        List<Places.Fix> fixes = log.places();
        if (!fixes.isEmpty()) {
            StringBuilder gpx = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\"><trk><trkseg>\n");
            for (Places.Fix f : fixes) {
                gpx.append("<trkpt lat=\"").append(f.lat()).append("\" lon=\"").append(f.lon()).append("\"><time>")
                        .append(Instant.ofEpochMilli(f.ms())).append("</time></trkpt>\n");
            }
            Io.write(dir.resolve(stem + ".gpx"), gpx.append("</trkseg></trk></gpx>\n"));
        }
        System.out.println(new JSONObject(said));
    }

    /** [p] as an HDLC frame: its CRC-16/X.25 after it, 7E and 7D escaped, 7E at the end. */
    private static void hdlc(byte[] p, OutputStream out) throws IOException {
        int crc = Detect.crc(p, 0, p.length);
        for (int i = 0; i < p.length + 2; i++) {
            int b = i < p.length ? p[i] & 0xFF : i == p.length ? crc & 0xFF : crc >>> 8;
            if (b == 0x7E || b == 0x7D) {
                out.write(0x7D);
                out.write(b ^ 0x20);
            } else {
                out.write(b);
            }
        }
        out.write(0x7E);
    }
}
