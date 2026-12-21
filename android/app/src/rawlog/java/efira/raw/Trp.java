package efira.raw;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.stream.Collectors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A .trp: a ZIP package with one or several phones, each with its modem's own packets, or — where the recorder was told to
 * keep none — with what it decoded of them ({@link TrpValues}). The web viewer reads the same in the browser (its
 * view.js: trpPhones, trpTrace, trpValues); the two should say the same of a file.
 *
 * <pre>
 *   trp/content.xml                                        when the recording began and ended, its UTC offset
 *   trp/systeminformation.xml                              the phone, or the PC where a PC recorded
 *   trp/positions/wptrack.xml                              the drive's track (GPX)
 *   trp/providers/spN/serviceprovider.xml                  a phone: Label, ManufacturerModelName (its IMEI, IMSI, serial
 *                                                          and numbers beside them are not read)
 *   trp/providers/spN/channels/chM/serviceproviderchannel.xml   what a channel is: the modem's is of category AirInterface,
 *                                                          producer QualcommGenericFrame or SamsungDiagnostic
 *   trp/providers/spN/channels/chM/channel.log             8 bytes, then one zlib stream (often not closed) of records
 *                                                          [u64 .NET DateTime.ToBinary, when it reached the recorder]
 *                                                          [u16][u64 type][u16 length][data]
 *   trp/providers/spN/cdf/                                  what the recorder decoded of the phone; read only for a phone
 *                                                          without a modem's channel
 * </pre>
 *
 * <p>A Qualcomm record's data: [0][the way: 1 to the modem, 2 from it, 3 the recorder's own][the DIAG packet, no HDLC].
 * Read ({@link Packets}): logs and events from the modem, on the modem's own clock — the records' times come a second
 * later and in bursts —, moved by the median offset where that clock is off by more than a minute; in time order, a
 * record 0xED before a pause over 5 minutes (efira-qdss does not follow its clock past a jump over 10).
 *
 * <p>A Samsung modem's record's data: [9 from the modem, 11 to it][2 bytes][the DM frame, 7F … 7E]: written as a .sdmraw
 * with the times the frames came as its .idx ({@link #frames}), as efira-sdmread takes them.
 *
 * <p>Only the recording itself, a minute around it: a phone saves what its modem had buffered long before the start too.
 */
final class Trp implements AutoCloseable {
    /** A phone of the log: its modem's packets in [entry], or ([vendor] {@link #VALUES}) its decoded values. */
    record Phone(String vendor, String entry, String provider, String label, String model) {
    }

    /** The vendor of a phone the recorder keeps no modem packets of, only decoded values. */
    static final String VALUES = "values";

    /** The converter's words when the log has several phones and none was chosen; the phones are printed before it. */
    static final String SEVERAL_PHONES = "several phones in the log: choose one";

    private static final Pattern CHANNEL = Pattern.compile("trp/providers/([^/]+)/channels/([^/]+)/serviceproviderchannel\\.xml", Pattern.CASE_INSENSITIVE);
    private static final String PREFIX = "(?:[\\w.-]+:)?";
    private static final long MARGIN_MS = 60_000;

    private final ZipFile zip;
    final List<Phone> phones = new ArrayList<>();
    Phone phone;
    /** The recording with a minute around it, ms since 1970. */
    final long from, to;
    private final String content;

    /**
     * [file]'s phones; one is [chosen] (from 1), or the only one. [values]: every phone's decoded values, though the log
     * holds its modem's packets (to compare the two).
     */
    Trp(Path file, Integer chosen, boolean values) throws IOException, Open.Refused {
        try {
            zip = new ZipFile(file.toFile());
        } catch (ZipException notWhole) {
            throw new Open.Refused("the .trp is not whole: its end is missing, or it is damaged");
        }
        try {
            boolean other = channels(values);
            if (phones.isEmpty()) {
                throw new Open.Refused(other ? "the phone of this .trp has neither a Qualcomm nor a Samsung modem"
                        : "this .trp has no raw modem packets and no decoded values");
            }
            content = text("trp/content.xml");
            Long began = time(value(block(content, "StartTime"), "Time")), ended = time(value(block(content, "StopTime"), "Time"));
            from = began == null ? Long.MIN_VALUE : began - MARGIN_MS;
            to = ended == null ? Long.MAX_VALUE : ended + MARGIN_MS;
            if (chosen != null) {
                if (chosen < 1 || chosen > phones.size()) throw new Open.Refused("no phone " + chosen + " in the log");
                phone = phones.get(chosen - 1);
            } else if (phones.size() == 1) {
                phone = phones.get(0);
            }
        } catch (IOException | Open.Refused | RuntimeException failed) {
            zip.close();
            throw failed;
        }
    }

    @Override
    public void close() throws IOException {
        zip.close();
    }

    /** The phones for the person to choose from: [{"label", "model", "modem"}], in the order --phone counts them. */
    JSONObject listed() throws org.json.JSONException {
        JSONArray all = new JSONArray();
        for (Phone p : phones) all.put(new JSONObject().put("label", p.label).put("model", p.model).put("modem", p.vendor));
        return new JSONObject().put("phones", all);
    }

    /** Finds the phones; true when a channel of another maker's modem was met. */
    private boolean channels(boolean values) throws IOException {
        record Channel(String provider, String channel, String name) {
        }
        List<Channel> channels = new ArrayList<>();
        for (var entries = zip.entries(); entries.hasMoreElements(); ) {
            String name = entries.nextElement().getName();
            Matcher m = CHANNEL.matcher(name);
            if (m.matches()) channels.add(new Channel(m.group(1), m.group(2), name));
        }
        channels.sort((a, b) -> {
            int by = natural(a.provider, b.provider);
            return by != 0 ? by : natural(a.channel, b.channel);
        });
        boolean other = false;
        for (Channel c : channels) {
            if (values) break;
            String xml = text(c.name);
            if (!"AirInterface".equals(property(xml, "ChannelCategory"))) continue;
            String log = c.name.substring(0, c.name.length() - "serviceproviderchannel.xml".length()) + "channel.log";
            ZipEntry entry = zip.getEntry(log);
            // An empty channel is its 8 bytes and an empty zlib stream.
            if (entry == null || entry.getSize() >= 0 && entry.getSize() <= 16) continue;
            String producer = property(xml, "ProducerIdentity");
            String vendor = producer == null || producer.equals("QualcommGenericFrame") ? "qualcomm" : producer.equals("SamsungDiagnostic") ? "shannon" : null;
            if (vendor == null) {
                // Wi-Fi scans go by the same category: no modem.
                if (!producer.toLowerCase(Locale.ROOT).matches(".*wi-?fi.*")) other = true;
                continue;
            }
            phones.add(phone(vendor, log, c.provider));
        }
        for (String provider : TrpValues.providers(zip)) {
            if (phones.stream().noneMatch(p -> p.provider.equals(provider))) phones.add(phone(VALUES, "trp/providers/" + provider + "/cdf/data.cdf", provider));
        }
        phones.sort((a, b) -> natural(a.provider, b.provider));
        return other;
    }

    private Phone phone(String vendor, String entry, String provider) throws IOException {
        String about = text("trp/providers/" + provider + "/serviceprovider.xml");
        return new Phone(vendor, entry, provider, property(about, "Label"), property(about, "ManufacturerModelName"));
    }

    ZipFile zip() {
        return zip;
    }

    // ── What the log says of itself ───────────────────────────────────────

    /** The phone's name: its model; else the system's maker and model, where that is the phone and not a Windows PC; with its label among several. */
    String device() throws IOException {
        String device = phone.model;
        if (device == null) {
            String system = text("trp/systeminformation.xml");
            String os = value(system, "Caption");
            if (os == null || !os.toLowerCase(Locale.ROOT).contains("windows")) {
                String maker = value(system, "Manufacturer"), model = value(system, "Model");
                device = ((maker == null ? "" : maker) + " " + (model == null ? "" : model)).trim();
                if (device.isEmpty()) device = null;
            }
        }
        if (device != null && device.length() > 48) device = device.substring(0, 48);
        if (phones.size() > 1 && phone.label != null) return (device == null ? "Phone" : device) + " (" + phone.label + ")";
        return device;
    }

    /** The recording's UTC offset, minutes; null when it has none. */
    Integer offsetMinutes() {
        String minutes = value(block(content, "StartTime"), "UtcOffset");
        if (minutes == null || !minutes.matches("[+-]?\\d{1,4}")) return null;
        int offset = Integer.parseInt(minutes);
        return Math.abs(offset) >= 18 * 60 ? null : offset;
    }

    /** The recording's UTC offset as a zone («GMT+01:00»); null when it has none. */
    String zone() {
        Integer minutes = offsetMinutes();
        if (minutes == null) return null;
        int offset = minutes;
        return offset == 0 ? "GMT" : String.format(Locale.ROOT, "GMT%s%02d:%02d", offset < 0 ? "-" : "+", Math.abs(offset) / 60, Math.abs(offset) % 60);
    }

    /** The drive's track within the recording. */
    List<Places.Fix> places() throws IOException {
        return Places.of(text("trp/positions/wptrack.xml")).stream().filter(f -> f.ms() >= from && f.ms() <= to).collect(Collectors.toList());
    }

    // ── The channel's records ─────────────────────────────────────────────

    /** The phone's channel.log, its packed bytes counted in [read]. */
    InputStream channel(QcPackets.Counter read) throws IOException {
        ZipEntry entry = zip.getEntry(phone.entry);
        if (entry == null) throw new IOException("no " + phone.entry);
        InputStream in = new QcPackets.CountingInput(zip.getInputStream(entry), read);
        Io.skip(in, 8);
        return in;
    }

    /** The records of a channel one after another: {@link #next} reads one into [data] ([length] bytes) and [ms]. */
    private static final class Records {
        private final InputStream in;
        private final byte[] head = new byte[20];
        byte[] data = new byte[1 << 16];
        int length;
        /** When the record reached the recorder, ms since 1970. */
        long ms;

        Records(InputStream channel) {
            in = new BufferedInputStream(new InflaterInputStream(channel), 1 << 18);
        }

        /** False at the end: the stream closed, or cut short (a log copied while it was written, and many that are whole). */
        boolean next() throws IOException {
            try {
                if (Io.read(in, head, 0, 20) < 20) return false;
                length = Detect.u16(head, 18);
                if (Io.read(in, data, 0, length) < length) return false;
            } catch (EOFException | ZipException ended) {
                return false;
            }
            long ticks = Detect.u64(head, 0) & 0x3FFF_FFFF_FFFF_FFFFL;
            ms = Math.floorDiv(ticks, 10_000L) - 62_135_596_800_000L;
            return true;
        }
    }

    /** True for a record that is a packet from a Qualcomm modem, log or event. */
    private static boolean packet(Records r) {
        if (r.length < 3 || r.data[0] != 0 || r.data[1] != 2) return false;
        int first = r.data[2] & 0xFF;
        return first == 0x10 || first == 0x60 || first == 0x98;
    }

    /** Where the log in the packet [p] (of [n] bytes from [at]) begins; −1 when it holds none. */
    private static int logAt(byte[] p, int at, int n) {
        if (n >= 16 && p[at] == 0x10) return at;
        if (n < 24 || (p[at] & 0xFF) != 0x98) return -1;
        if (p[at + 8] == 0x10) return at + 8;
        // A longer header: the log behind it is where both its lengths end at the packet's end.
        for (int more = 4; more <= 16; more += 4) {
            int o = at + 8 + more, left = n - 8 - more;
            if (left >= 16 && p[o] == 0x10 && p[o + 1] == 0 && Detect.u16(p, o + 2) == left - 4 && Detect.u16(p, o + 4) == left - 4) return o;
        }
        return -1;
    }

    /**
     * A Qualcomm phone's packets in time order. Read twice: first how far the modem's clock is from the recorder's (the
     * median over the logs), then the packets, held for [HOLD_MS] of the recording and given in the order of their times:
     * the modem hands some logs over up to a minute late.
     */
    final class Packets implements QcPackets.Source {
        private static final long HOLD_MS = 75_000;
        private static final long GAP_MS = 300_000;

        private record Held(long time, long n, byte[] data) {
        }

        private final Records records;
        private final long median;
        private final boolean unset;
        private final PriorityQueue<Held> held = new PriorityQueue<>((a, b) -> a.time != b.time ? Long.compare(a.time, b.time) : Long.compare(a.n, b.n));
        private long count, newest = Long.MIN_VALUE, last = Long.MIN_VALUE;
        private boolean ended;
        private byte[] after;

        Packets(InputStream channel) throws IOException {
            median = median();
            unset = Math.abs(median) > 60_000;
            records = new Records(channel);
        }

        private long median() throws IOException {
            long[] offsets = new long[1 << 16];
            int n = 0;
            try (InputStream in = channel(new QcPackets.Counter())) {
                Records r = new Records(in);
                while (r.next()) {
                    if (!packet(r) || r.ms < from || r.ms > to) continue;
                    int at = logAt(r.data, 2, r.length - 2);
                    if (at < 0) continue;
                    if (n == offsets.length) offsets = Arrays.copyOf(offsets, n * 2);
                    offsets[n++] = Detect.diagMs(Detect.u64(r.data, at + 8)) - r.ms;
                }
            }
            if (n == 0) return 0;
            Arrays.sort(offsets, 0, n);
            return offsets[n / 2];
        }

        @Override
        public byte[] next() throws IOException {
            if (after != null) {
                byte[] p = after;
                after = null;
                return p;
            }
            while (!ended && (held.isEmpty() || held.peek().time > newest - HOLD_MS)) {
                if (!records.next()) {
                    ended = true;
                    break;
                }
                if (!packet(records) || records.ms < from || records.ms > to) continue;
                byte[] p = Arrays.copyOfRange(records.data, 2, records.length);
                held.add(new Held(stamped(p), count++, p));
                newest = Math.max(newest, records.ms);
            }
            Held next = held.poll();
            if (next == null) return null;
            boolean gap = last != Long.MIN_VALUE && next.time - last > GAP_MS;
            last = Math.max(last, next.time);
            if (!gap) return next.data;
            after = next.data;
            return new byte[]{(byte) 0xED};
        }

        /** The packet's time, ms since 1970, set in its log's header where it is not the one there. */
        private long stamped(byte[] p) {
            int at = logAt(p, 0, p.length);
            long clock = at < 0 ? 0 : Detect.diagMs(Detect.u64(p, at + 8));
            long time;
            if (at >= 0 && Math.abs(clock - records.ms - median) < 600_000) time = unset ? clock - median : clock;
            else time = records.ms + (unset ? 0 : median);
            if (at >= 0 && time != clock) {
                long units = Math.round((time - Detect.GPS_EPOCH_MS) / 1.25);
                long stamp = units << 16 | Detect.u16(p, at + 8);
                for (int i = 0; i < 8; i++) p[at + 8 + i] = (byte) (stamp >>> 8 * i);
            }
            return time;
        }
    }

    /** A Samsung modem's frames as modem.sdmraw in [work], with their times as modem.idx; null when there is none. */
    Path frames(Path work) throws IOException {
        Path raw = work.resolve("modem.sdmraw");
        StringBuilder times = new StringBuilder();
        long at = 0, marked = Long.MIN_VALUE;
        try (InputStream in = channel(new QcPackets.Counter()); OutputStream out = new BufferedOutputStream(Files.newOutputStream(raw), 1 << 18)) {
            Records r = new Records(in);
            while (r.next()) {
                if (r.length < 5 || r.data[0] != 9 || r.data[3] != 0x7F || r.data[r.length - 1] != 0x7E) continue;
                if (r.ms < from || r.ms > to) continue;
                if (marked == Long.MIN_VALUE || r.ms - marked >= 1000) {
                    times.append(r.ms / 1000).append('.').append(String.format(Locale.ROOT, "%03d", r.ms % 1000)).append(' ').append(at).append('\n');
                    marked = r.ms;
                }
                out.write(r.data, 3, r.length - 3);
                at += r.length - 3;
            }
        }
        if (at == 0) return null;
        Io.write(work.resolve("modem.idx"), times);
        return raw;
    }

    // ── Its XML ───────────────────────────────────────────────────────────
    // Read with plain text matching: the Mac's Java runtime has no XML module. Elements come with a namespace prefix
    // («ns:Name» and the like) or without one.

    /** The entry [name]'s text: UTF-8, or UTF-16 by its byte order mark; "" when there is none. */
    private String text(String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) return "";
        byte[] b;
        try (InputStream in = zip.getInputStream(entry)) {
            b = Io.readAll(in);
        } catch (ZipException | EOFException damaged) {
            return "";
        }
        Charset as = b.length >= 2 && (b[0] == (byte) 0xFF && b[1] == (byte) 0xFE || b[0] == (byte) 0xFE && b[1] == (byte) 0xFF)
                ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8;
        String text = new String(b, as);
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    /** The text of the first element [tag] in [xml] holding text alone; null when there is none, or it is empty. */
    private static String value(String xml, String tag) {
        Matcher m = Pattern.compile("<" + PREFIX + tag + "(?:\\s[^>]*)?>([^<]*)</" + PREFIX + tag + ">").matcher(xml);
        if (!m.find()) return null;
        String text = unescaped(m.group(1)).trim();
        return text.isEmpty() ? null : text;
    }

    /** What is inside the first element [tag] in [xml]; "" when there is none. */
    private static String block(String xml, String tag) {
        Matcher m = Pattern.compile("<" + PREFIX + tag + "(?:\\s[^>]*)?>(.*?)</" + PREFIX + tag + ">", Pattern.DOTALL).matcher(xml);
        return m.find() ? m.group(1) : "";
    }

    /** The property [name]'s value: the first text-only Value in its Property (a typed one nests it). */
    private static String property(String xml, String name) {
        Matcher at = Pattern.compile("<" + PREFIX + "Name>\\s*" + name + "\\s*</" + PREFIX + "Name>").matcher(xml);
        if (!at.find()) return null;
        Matcher end = Pattern.compile("</" + PREFIX + "Property>").matcher(xml);
        String rest = end.find(at.end()) ? xml.substring(at.end(), end.start()) : xml.substring(at.end());
        return value(rest, "Value");
    }

    private static final Pattern ESCAPE = Pattern.compile("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|lt|gt|quot|apos);");

    private static String unescaped(String text) {
        if (text.indexOf('&') < 0) return text;
        Matcher m = ESCAPE.matcher(text);
        StringBuffer out = new StringBuffer(text.length());
        while (m.find()) {
            String c = m.group(1);
            String is = switch (c) {
                case "amp" -> "&";
                case "lt" -> "<";
                case "gt" -> ">";
                case "quot" -> "\"";
                case "apos" -> "'";
                default -> {
                    int code = c.startsWith("#x") ? Integer.parseInt(c.substring(2), 16) : Integer.parseInt(c.substring(1));
                    yield Character.isValidCodePoint(code) ? new String(Character.toChars(code)) : "";
                }
            };
            m.appendReplacement(out, Matcher.quoteReplacement(is));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** An ISO 8601 time (UTC when it names no offset), ms since 1970; null for anything else. */
    private static Long time(String text) {
        if (text == null) return null;
        try {
            return OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (DateTimeParseException noOffset) {
            try {
                return Instant.parse(text + "Z").toEpochMilli();
            } catch (DateTimeParseException bad) {
                return null;
            }
        }
    }

    /** "sp2" before "sp10". */
    private static int natural(String a, String b) {
        Matcher x = Pattern.compile("(\\D*)(\\d{1,9})").matcher(a), y = Pattern.compile("(\\D*)(\\d{1,9})").matcher(b);
        if (x.matches() && y.matches() && x.group(1).equals(y.group(1))) return Integer.compare(Integer.parseInt(x.group(2)), Integer.parseInt(y.group(2)));
        return a.compareTo(b);
    }
}
