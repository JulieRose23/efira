package efira.mlog;

import com.efira.app.modem.ModemProcessor;
import com.efira.app.modem.asn1.MessageDecoder;
import com.efira.app.modem.log.LogMeta;
import com.efira.app.modem.qc.IphoneTrace;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * An iPhone's baseband trace made into a modem log, from a sysdiagnose given to the viewer.
 *
 * <p>The page reads the sysdiagnose in the browser and sends only the modem's DIAG logs out of its baseband trace
 * (view.js, {@code iphoneTrace}) and the QMI packets CommCenter logged in the system log ({@code tracevQmi}, records
 * {@code [0xEF][SIM][u64 ms][packet]}): {@code "EFIRADG1" [u32 meta length][meta JSON]} then {@code [u32 length][packet]}…,
 * gzipped. The rest of the archive (the phone's own logs, its people and places) never leaves the browser. Here the trace
 * goes through the DIAG helper's own readers ({@code efira-qdss}, built from android/modemd: qdss/efira-qdss.c) and the
 * app's code writes the log ({@link IphoneTrace}) — in a JVM of its own, as a log is read ({@link Worker}): a trace made
 * to hang it takes only that process down, killed past {@link #SECONDS}.
 *
 * <p>The meta (all from the archive, nothing of the person): its name, the iPhone's model identifier, iOS and its build,
 * the modem's radio type and firmware (the trace's trace.info), the archive's UTC offset. And where the phone was, when
 * a GPX track came with the archives: {@code "places": [[ms, lat, lon], …]}, the track's fixes over the log's time only
 * (the page leaves the rest of the track in the browser), a line {@code P <ms> <lat> <lon>} each for {@link IphoneTrace}.
 *
 * <p>A .trp comes the same way ({@code trpTrace} in view.js), with {@code "kind": "trp"} and the
 * phone's model, its modem firmware, the UTC offset and the drive's track in the meta. Of a Qualcomm phone: the DIAG
 * packets that came from its modem, on the modem's own clock (moved where it is unset), {@code [0xED]} before a pause
 * over 5 minutes. Of a Samsung modem ({@code "modem": "shannon"}): its DM frames and when they came ([shannon]). Of a
 * phone recorded without its modem's packets ({@code "modem": "values"}): what the recorder decoded of its cells, and the
 * layer-3 messages ([values]).
 *
 * <p>A .log (or .log.gz) comes with {@code "kind": "log"} ({@code fieldLogTrace} in view.js):
 * after the meta, the log itself with only its modem's records, a head naming the modem and the phone, and the SIMs'
 * slots; the places in the meta, the browser's UTC offset at its start. It goes to the desktop viewers' raw log
 * converter as it is ([fieldLog]).
 */
public final class Iphone {
    static final byte[] MAGIC = "EFIRADG1".getBytes(StandardCharsets.US_ASCII);
    /** The meta: a track's fixes make it long, a fix a second for hours. */
    static final int MAX_META = 16 << 20;
    /** A fix a second for 48 hours: more is not a track of the archives' time. */
    static final int MAX_PLACES = 172_800;
    /** The trace unpacked: the plain logs of a sysdiagnose's four minutes are some 170 MB. */
    static final int MAX_TRACE = 512 << 20;
    /** Under nginx's 120 s for the request, so the page is told why (EFIRA_MLOG_TRACE_SECONDS where there is no nginx). */
    static final int SECONDS = Integer.parseInt(System.getenv().getOrDefault("EFIRA_MLOG_TRACE_SECONDS", "90"));
    /** The trace reader built from qdss/efira-qdss.c: EFIRA_MLOG_QDSS, else beside the jar (build.sh puts it there). */
    static final String TOOL = System.getenv().getOrDefault("EFIRA_MLOG_QDSS", besideJar("efira-qdss"));

    private static String besideJar(String name) {
        try {
            return Path.of(Iphone.class.getProtectionDomain().getCodeSource().getLocation().toURI()).resolveSibling(name).toString();
        } catch (Exception unknown) {
            return name;
        }
    }

    /**
     * Model identifiers by the names Apple sells the phones under (a GSM, CDMA or regional variant is the same phone);
     * one not here is shown as it is. Identifiers without a confirmed name (iPhone19,1 and 19,6) are left out.
     */
    private static final Map<String, String> MODELS = models("""
            1,1 iPhone; 1,2 iPhone 3G; 2,1 iPhone 3GS; 3,1 3,2 3,3 iPhone 4; 4,1 iPhone 4S; 5,1 5,2 iPhone 5; 5,3 5,4 iPhone 5c;
            6,1 6,2 iPhone 5s; 7,1 iPhone 6 Plus; 7,2 iPhone 6; 8,1 iPhone 6s; 8,2 iPhone 6s Plus; 8,4 iPhone SE;
            9,1 9,3 iPhone 7; 9,2 9,4 iPhone 7 Plus; 10,1 10,4 iPhone 8; 10,2 10,5 iPhone 8 Plus; 10,3 10,6 iPhone X;
            11,2 iPhone XS; 11,4 11,6 iPhone XS Max; 11,8 iPhone XR; 12,1 iPhone 11; 12,3 iPhone 11 Pro; 12,5 iPhone 11 Pro Max;
            12,8 iPhone SE (2nd generation); 13,1 iPhone 12 mini; 13,2 iPhone 12; 13,3 iPhone 12 Pro; 13,4 iPhone 12 Pro Max;
            14,2 iPhone 13 Pro; 14,3 iPhone 13 Pro Max; 14,4 iPhone 13 mini; 14,5 iPhone 13; 14,6 iPhone SE (3rd generation);
            14,7 iPhone 14; 14,8 iPhone 14 Plus; 15,2 iPhone 14 Pro; 15,3 iPhone 14 Pro Max; 15,4 iPhone 15; 15,5 iPhone 15 Plus;
            16,1 iPhone 15 Pro; 16,2 iPhone 15 Pro Max; 17,1 iPhone 16 Pro; 17,2 iPhone 16 Pro Max; 17,3 iPhone 16;
            17,4 iPhone 16 Plus; 17,5 iPhone 16e; 18,1 iPhone 17 Pro; 18,2 iPhone 17 Pro Max; 18,3 iPhone 17; 18,4 iPhone Air;
            18,5 iPhone 17e; 19,2 iPhone 18 Pro; 19,3 19,7 iPhone 18 Pro Max; 19,4 iPhone Duo""");
    private static final Pattern MODEL = Pattern.compile("iPhone[0-9]{1,2},[0-9]{1,2}");
    private static final Pattern OFFSET = Pattern.compile("([+-])([0-9]{2})([0-9]{2})");

    private Iphone() {
    }

    /** «1,1 iPhone; 3,1 3,2 iPhone 4; …»: each identifier's numbers, then the name. */
    private static Map<String, String> models(String table) {
        Map<String, String> out = new java.util.HashMap<>();
        for (String entry : table.replace('\n', ' ').split(";")) {
            String[] words = entry.trim().split(" +");
            int at = 0;
            while (at < words.length && words[at].matches("[0-9]+,[0-9]+")) at++;
            String name = String.join(" ", java.util.Arrays.copyOfRange(words, at, words.length));
            for (int i = 0; i < at; i++) out.put("iPhone" + words[i], name);
        }
        return Map.copyOf(out);
    }

    /** True when [body] is a gzipped trace from the page. */
    static boolean looksLike(byte[] body) {
        return body.length > 2 && (body[0] & 0xFF) == 0x1F && (body[1] & 0xFF) == 0x8B;
    }

    /** In the service: the page's gzipped trace into a .mlog's bytes, made in a JVM of its own. */
    static byte[] convert(byte[] gzipped, Path run) throws Refused, IOException {
        // Everything made on the way is in this folder, the temporary files of that JVM and of its readers too: it is
        // deleted here, however they ended (a killed JVM, or one that exits, deletes nothing itself).
        Path folder = Files.createTempDirectory(run, "iphone-");
        Process process = null;
        try {
            Path trace = folder.resolve("trace.ediag");
            Path out = folder.resolve("trace.mlog");
            unpack(gzipped, trace);
            String java = ProcessHandle.current().info().command().orElse("java");
            process = new ProcessBuilder(java, "-Xmx768m", "-Xss4m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                    "-Djava.io.tmpdir=" + folder, "-cp", System.getProperty("java.class.path") + File.pathSeparator + besideJar("efira-raw.jar"),
                    Iphone.class.getName(),
                    trace.toString(), out.toString(), TOOL)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            process.getOutputStream().close();
            String said;
            try (InputStream in = process.getInputStream()) {
                if (!process.waitFor(SECONDS, TimeUnit.SECONDS)) throw new Refused(422, "the trace took too long to read");
                said = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new Refused(503, "busy");
            }
            if (process.exitValue() != 0 || !Files.isRegularFile(out)) {
                throw new Refused(422, said.isEmpty() ? "the trace could not be read" : said);
            }
            System.out.println("iphone trace " + Files.size(trace) + " B → log " + Files.size(out) + " B: " + said);
            return Files.readAllBytes(out);
        } finally {
            if (process != null) end(process);
            Workers.delete(folder);
        }
    }

    /**
     * [process] and the readers it started, killed and gone: a reader outlives the JVM that started it, and either could
     * still write into the folder being deleted.
     */
    private static void end(Process process) {
        if (!process.isAlive()) return;
        // Listed before the first is killed: a reader whose JVM is gone is no longer found as its child.
        List<ProcessHandle> all = Stream.concat(Stream.of(process.toHandle()), process.descendants()).toList();
        all.forEach(ProcessHandle::destroyForcibly);
        CompletableFuture.allOf(all.stream().map(ProcessHandle::onExit).toArray(CompletableFuture[]::new))
                .completeOnTimeout(null, 5, TimeUnit.SECONDS).join();
    }

    /** The gzipped trace onto the disk (the run folder: tmpfs), checked to be one and kept under [MAX_TRACE]. */
    private static void unpack(byte[] gzipped, Path trace) throws Refused, IOException {
        long written = 0;
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipped), 1 << 16);
             OutputStream file = Files.newOutputStream(trace)) {
            byte[] head = in.readNBytes(MAGIC.length);
            if (!java.util.Arrays.equals(head, MAGIC)) throw new Refused(415, "not an iPhone trace");
            file.write(head);
            written = head.length;
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) {
                written += n;
                if (written > MAX_TRACE) throw new Refused(413, "too big");
                file.write(buffer, 0, n);
            }
        } catch (java.util.zip.ZipException bad) {
            throw new Refused(415, "not an iPhone trace");
        }
    }

    /**
     * {@code java … efira.mlog.Iphone <trace> <out.mlog> <efira-qdss>}: the trace through the helper's readers, the log
     * written by the app's code. Prints what came of it; on failure why, for the page (exit 2).
     */
    public static void main(String[] args) {
        PrintStream said = System.out;
        System.setOut(System.err);
        String why;
        try {
            why = read(Path.of(args[0]), Path.of(args[1]), args[2], said);
        } catch (Throwable failed) {
            failed.printStackTrace();
            why = "the trace could not be read";
        }
        if (why == null) return;
        // Only here, past every finally: exit runs none of them, and a folder a reader made would stay.
        said.println(why);
        said.flush();
        System.exit(2);
    }

    /** [main]'s work: null when the log was made (what came of it said), else why not. */
    private static String read(Path trace, Path out, String qdss, PrintStream said) throws IOException, InterruptedException {
        JSONObject meta = meta(trace);
        Path tools = Path.of(qdss).toAbsolutePath().getParent();
        if ("log".equals(meta.optString("kind"))) return fieldLog(trace, out, tools, meta, said);
        if ("shannon".equals(meta.optString("modem"))) return shannon(trace, out, tools, meta, said);
        if ("values".equals(meta.optString("modem"))) return values(trace, out, tools, meta, said);
        Process tool = new ProcessBuilder(qdss).redirectInput(trace.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        List<String> lines = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(tool.getInputStream(), StandardCharsets.UTF_8), 1 << 16)) {
            for (String line; (line = in.readLine()) != null; ) lines.add(line);
        }
        if (tool.waitFor() != 0) return "the trace could not be read";
        lines.addAll(places(meta));
        // The log starts at its first moment: the trace's first round, or the system log's first QMI packet before it.
        long first = 0;
        for (String line : lines) {
            if (!line.startsWith("S ") && !line.startsWith("Q ")) continue;
            long at = Long.parseLong(line.split(" ", 4)[2]);
            if (at > 0 && (first == 0 || at < first)) first = at;
        }
        if (first == 0) return (trp(meta) ? "the .trp" : "the sysdiagnose") + " has no reading of the modem in it";
        MessageDecoder decoder = new MessageDecoder(Worker::asset);
        int readings = IphoneTrace.INSTANCE.write(lines, out.toFile(), logMeta(meta, first), new ModemProcessor(decoder, null), decoder);
        if (readings == 0) return "the modem had no cell in the trace";
        said.println(readings + " readings");
        said.flush();
        return null;
    }

    /**
     * A Samsung modem's DM frames out of a .trp (view.js, trpTrace): a record is a frame (7F … 7E) or {@code [0xEE][u64
     * ms]}, the time the recorder had the frames after it. They go on as the frames' file and its times (an .idx) to the
     * raw log converter the desktop viewers use ({@code efira.raw.Open}, its {@code efira-sdmread} in [tools]). Null when
     * the log was made, else why not ([values] and [fieldLog] the same).
     */
    private static String shannon(Path trace, Path out, Path tools, JSONObject meta, PrintStream said) throws IOException {
        Path folder = Files.createTempDirectory(out.toAbsolutePath().getParent(), "trp-");
        try {
            Path frames = folder.resolve("modem.sdmraw");
            StringBuilder times = new StringBuilder();
            long at = 0;
            try (InputStream in = new BufferedInputStream(Files.newInputStream(trace), 1 << 16);
                 OutputStream file = new BufferedOutputStream(Files.newOutputStream(frames), 1 << 16)) {
                in.skipNBytes(MAGIC.length);
                in.skipNBytes(little(in.readNBytes(4)));
                for (byte[] head; (head = in.readNBytes(4)).length == 4; ) {
                    int size = little(head);
                    if (size <= 0 || size > 1 << 20) break;
                    byte[] record = in.readNBytes(size);
                    if (record.length < size) break;
                    if (record[0] == (byte) 0xEE && size == 9) {
                        long ms = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN).getLong(1);
                        times.append(ms / 1000).append('.').append(String.format("%03d", ms % 1000)).append(' ').append(at).append('\n');
                    } else if (record[0] == 0x7F) {
                        file.write(record);
                        at += size;
                    }
                }
            }
            Files.writeString(folder.resolve("modem.idx"), times);
            List<String> command = new ArrayList<>(List.of(frames.toString(), out.toString(), "--tools", tools.toString(), "--zone", zone(meta)));
            String device = text(meta, "device", 48);
            command.addAll(List.of("--device", device == null ? "Samsung Shannon phone" : device));
            Path track = track(folder, meta);
            if (track != null) command.addAll(List.of("--places", track.toString()));
            String why = raw(command, said, "this copy of the viewer does not read the .trp of a Samsung modem");
            if (why == null) return null;
            return why.equals("the modem had no cell in the log") || why.equals("no Shannon frames in it") ? "the .trp has no reading of the modem in it" : why;
        } finally {
            Workers.delete(folder);
        }
    }

    /**
     * The values a recorder decoded of a phone, out of a .trp without the modem's packets (view.js, trpValues): the first
     * record is the declarations of the elements sent, the second their enums' tables, each other a moment's values. They go
     * on as the .trp they came from, with nothing else in it, to the raw log converter of the desktop viewers.
     */
    private static String values(Path trace, Path out, Path tools, JSONObject meta, PrintStream said) throws IOException {
        Path folder = Files.createTempDirectory(out.toAbsolutePath().getParent(), "trp-");
        try {
            Path log = folder.resolve("values.trp");
            try (InputStream in = new BufferedInputStream(Files.newInputStream(trace), 1 << 16);
                 ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(log), 1 << 16))) {
                in.skipNBytes(MAGIC.length);
                in.skipNBytes(little(in.readNBytes(4)));
                zip.setMethod(ZipOutputStream.DEFLATED);
                zip.setLevel(Deflater.NO_COMPRESSION);
                Matcher offset = OFFSET.matcher(meta.optString("zone"));
                if (offset.matches()) {
                    int minutes = Integer.parseInt(offset.group(2)) * 60 + Integer.parseInt(offset.group(3));
                    zip.putNextEntry(new ZipEntry("trp/content.xml"));
                    zip.write(("<Content><StartTime><UtcOffset>" + offset.group(1) + minutes + "</UtcOffset></StartTime></Content>").getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
                for (String name : new String[]{"declarations", "lookuptables", "data"}) {
                    zip.putNextEntry(new ZipEntry("trp/providers/sp1/cdf/" + name + ".cdf"));
                    zip.write(new byte[8]);
                    Deflater packer = new Deflater(Deflater.BEST_SPEED);
                    DeflaterOutputStream packed = new DeflaterOutputStream(zip, packer, 1 << 16);
                    while (true) {
                        byte[] head = in.readNBytes(4);
                        int size = little(head);
                        if (size <= 0 || size > 1 << 20) break;
                        byte[] record = in.readNBytes(size);
                        if (record.length < size) break;
                        if (!name.equals("data")) {
                            packed.write(record);
                            break;
                        }
                        for (int n = size; ; n >>>= 7) {
                            packed.write(n > 0x7F ? n & 0x7F | 0x80 : n);
                            if (n <= 0x7F) break;
                        }
                        packed.write(record);
                    }
                    packed.finish();
                    packer.end();
                    zip.closeEntry();
                }
            }
            List<String> command = new ArrayList<>(List.of(log.toString(), out.toString(), "--tools", tools.toString(), "--zone", zone(meta)));
            String device = text(meta, "device", 48);
            command.addAll(List.of("--device", device == null ? "Phone" : device));
            Path track = track(folder, meta);
            if (track != null) command.addAll(List.of("--places", track.toString()));
            String why = raw(command, said, "this copy of the viewer does not read a .trp without the modem's packets");
            if (why == null) return null;
            return why.equals("the phone had no cell in the log") || why.equals("nothing decoded in it") ? "the .trp has no cell of the phone in it" : why;
        } finally {
            Workers.delete(folder);
        }
    }

    /**
     * A .log as the page sends it (view.js, fieldLogTrace): after the meta, the log itself, with only
     * its modem's records, a head naming the modem and the phone, the SIMs' slots. It goes to the raw log converter of
     * the desktop viewers as the .log it is ({@code efira.raw.Open}: its {@code efira-qdss}, {@code efira-sdmread} or
     * {@code efira-muxread} in [tools]), with the meta's places as a GPX track and its UTC offset as the zone.
     */
    private static String fieldLog(Path trace, Path out, Path tools, JSONObject meta, PrintStream said) throws IOException {
        Path folder = Files.createTempDirectory(out.toAbsolutePath().getParent(), "log-");
        try {
            Path log = folder.resolve("modem.log");
            try (InputStream in = new BufferedInputStream(Files.newInputStream(trace), 1 << 16)) {
                in.skipNBytes(MAGIC.length);
                in.skipNBytes(little(in.readNBytes(4)));
                Files.copy(in, log);
            }
            List<String> command = new ArrayList<>(List.of(log.toString(), out.toString(), "--tools", tools.toString(), "--zone", zone(meta)));
            Path track = track(folder, meta);
            if (track != null) command.addAll(List.of("--places", track.toString()));
            String why = raw(command, said, "this copy of the viewer does not read field-test logs");
            if (why == null) return null;
            if (why.equals("the reader efira-muxread is missing")) return "this copy of the viewer does not read the logs of a MediaTek modem";
            return why.equals("the modem had no cell in the log") ? "the log has no reading of the modem in it" : why;
        } finally {
            Workers.delete(folder);
        }
    }

    /** The meta's places as the GPX the converter reads, in [folder]; null without any. */
    private static Path track(Path folder, JSONObject meta) throws IOException {
        List<String> places = places(meta);
        if (places.isEmpty()) return null;
        StringBuilder gpx = new StringBuilder("<gpx version=\"1.1\"><trk><trkseg>");
        for (String place : places) {
            String[] p = place.split(" ");
            gpx.append("<trkpt lat=\"").append(p[2]).append("\" lon=\"").append(p[3]).append("\"><time>")
                    .append(java.time.Instant.ofEpochMilli(Long.parseLong(p[1]))).append("</time></trkpt>");
        }
        Path track = folder.resolve("track.gpx");
        Files.writeString(track, gpx.append("</trkseg></trk></gpx>"));
        return track;
    }

    /**
     * The raw log converter of the desktop viewers ({@code efira.raw.Open.make}) run on [command]: null when the log
     * was made (its last line, the counts, said), else why not in its words ([missing] where this copy has none).
     */
    private static String raw(List<String> command, PrintStream said, String missing) {
        ByteArrayOutputStream told = new ByteArrayOutputStream();
        String why;
        try {
            // By name: the converter is a jar of its own beside the service's, and a copy without it still runs.
            why = (String) Class.forName("efira.raw.Open").getMethod("make", String[].class, PrintStream.class)
                    .invoke(null, command.toArray(new String[0]), new PrintStream(told, true, StandardCharsets.UTF_8));
        } catch (ReflectiveOperationException none) {
            none.printStackTrace();
            return missing;
        }
        if (why != null) return why;
        String[] lines = told.toString(StandardCharsets.UTF_8).trim().split("\n");
        said.println(lines[lines.length - 1]);
        said.flush();
        return null;
    }

    private static int little(byte[] four) {
        return four.length < 4 ? -1 : ByteBuffer.wrap(four).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    /** The track's fixes of the meta as lines {@code P <ms> <lat> <lon>}; IphoneTrace checks each. */
    static List<String> places(JSONObject meta) {
        List<String> out = new ArrayList<>();
        org.json.JSONArray places = meta.optJSONArray("places");
        if (places == null) return out;
        for (int i = 0; i < places.length() && out.size() < MAX_PLACES; i++) {
            org.json.JSONArray fix = places.optJSONArray(i);
            if (fix == null || fix.length() < 3) continue;
            long at = fix.optLong(0);
            double lat = fix.optDouble(1);
            double lon = fix.optDouble(2);
            if (at <= 0 || !Double.isFinite(lat) || !Double.isFinite(lon)) continue;
            out.add("P " + at + " " + lat + " " + lon);
        }
        return out;
    }

    /** The trace's meta, from its head. */
    private static JSONObject meta(Path trace) throws IOException {
        try (InputStream in = Files.newInputStream(trace)) {
            in.readNBytes(MAGIC.length);
            byte[] length = in.readNBytes(4);
            if (length.length < 4) return new JSONObject();
            int size = ByteBuffer.wrap(length).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (size < 0 || size > MAX_META) return new JSONObject();
            try {
                return new JSONObject(new String(in.readNBytes(size), StandardCharsets.UTF_8));
            } catch (JSONException bad) {
                return new JSONObject();
            }
        }
    }

    /** A .trp's modem packets (view.js trpTrace), not an iPhone's trace. */
    static boolean trp(JSONObject meta) {
        return "trp".equals(meta.optString("kind"));
    }

    /**
     * What the log says of itself: the iPhone, its modem and iOS, the archive's time zone; written by no app. Of a .trp:
     * the phone as the file names it, its modem firmware, its time zone (no iOS, no Android version).
     */
    static LogMeta logMeta(JSONObject meta, long first) {
        if (trp(meta)) {
            String device = text(meta, "device", 48);
            return new LogMeta(first, "", device == null ? "Qualcomm phone" : device, 0, zone(meta), null, "Qualcomm",
                    text(meta, "baseband", 64), null, null, Map.of(), false);
        }
        String product = text(meta, "product", 24);
        String device = product == null || !MODEL.matcher(product).matches() ? "Apple iPhone" : "Apple " + MODELS.getOrDefault(product, product);
        String radio = text(meta, "radio", 16);
        String ios = text(meta, "ios", 16);
        String build = text(meta, "build", 16);
        String firmware = ios == null ? null : "iOS " + ios + (build == null ? "" : " (" + build + ")");
        return new LogMeta(first, "", device, 0, zone(meta), null, radio == null ? "Qualcomm" : "Qualcomm (" + radio + ")",
                text(meta, "baseband", 32), firmware, null, Map.of(), false);
    }

    /** The meta's UTC offset ("+0100") as the log's time zone ("GMT+01:00"); UTC without one. */
    private static String zone(JSONObject meta) {
        Matcher offset = OFFSET.matcher(meta.optString("zone"));
        return offset.matches() ? "GMT" + offset.group(1) + offset.group(2) + ":" + offset.group(3) : "UTC";
    }

    /** A short value of the meta: letters, digits, spaces and . , _ - ( ) + / only, trimmed; null otherwise. */
    private static String text(JSONObject meta, String key, int most) {
        String value = meta.optString(key, "").trim();
        if (value.isEmpty() || value.length() > most || !value.matches("[A-Za-z0-9.,_ ()+/-]+")) return null;
        return value;
    }
}
