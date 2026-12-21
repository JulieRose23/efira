package efira.raw;

import com.efira.app.modem.ModemProcessor;
import com.efira.app.modem.asn1.MessageDecoder;
import com.efira.app.modem.log.LogMeta;
import com.efira.app.modem.log.ModemSession;
import com.efira.app.modem.sec.SdmState;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * A raw modem log made into an Efira modem log (.mlog) on this computer, with the phone's own helpers and the app's own
 * decoder — then the viewer opens it as any log (efira.mlog.Worker).
 *
 * <pre>
 *   java -cp efira-mlog.jar:efira-raw.jar efira.raw.Open &lt;in…&gt; &lt;out.mlog&gt; --tools &lt;dir&gt;
 *        [--start &lt;ms&gt;] [--zone &lt;id&gt;] [--icd &lt;n&gt;] [--phone &lt;n&gt;] [--device &lt;name&gt;] [--places &lt;gpx&gt;]… [--rate &lt;ms&gt;] [--keep &lt;dir&gt;]
 * </pre>
 *
 * In: raw logs of one modem — Qualcomm .qmdl, .qmdl2 and .qdss (a diag_mdlog folder's parts), .dlf, .hdf; Shannon
 * .sdmraw (with the .idx beside it, if there is one) and .sdm; MediaTek .muxz (an MDLog folder's parts, in name order),
 * .muxraw; a .trp of a phone with either modem ({@link Trp}) or, of any, what its recorder decoded ({@link TrpValues});
 * a .log (.log.gz) of a phone with any of the three ({@link FieldLog}) — files or folders, and GPX tracks for places. Out: the
 * log, written as the phone writes one. Given through {@link Request}, the inputs are planned here first
 * ({@link Inputs#planned}): a folder's raw log found below it, raw ZIPs and compressed parts unpacked.
 *
 * <ul>
 *   <li>{@code --tools}: where the helpers built for this computer are (efira-qdss, efira-sdmread, efira-muxread; .exe on
 *       Windows).</li>
 *   <li>{@code --start}: when the log began (ms since 1970), for a log without wall time of its own (a .sdmraw without
 *       .idx, a .muxraw, or a Qualcomm log whose modem clock was never set). Without it the end is guessed
 *       ({@link #guessedEnd}): the file's modification time, or the track's last place when that time is far from it.</li>
 *   <li>{@code --zone}: the time zone the log is shown in (default: this computer's).</li>
 *   <li>{@code --icd}: a Shannon modem's interface version (major × 100 + minor, 700 for a Galaxy S22), when the log
 *       does not hold the modem's start answer.</li>
 *   <li>{@code --phone}: which phone of a .trp with several, counted from 1. Without it such a log is refused, with a line
 *       {@code A {"phones": [{"label", "model", "modem"}…]}} to choose from before the reason.</li>
 *   <li>{@code --read values}: a .trp's values as its recorder decoded them, though the log holds the modem's packets (to
 *       compare the two); a phone without packets is read so anyway ({@link TrpValues}).</li>
 *   <li>{@code --device}: the phone's name for the log (default: the modem and its files, «Shannon modem (.sdmraw)»).</li>
 *   <li>{@code --rate}: how often a reading is taken of the modem's state, ms (default 1000, the app's default).</li>
 *   <li>{@code --keep}: keep the helper's lines there (for looking into a conversion).</li>
 * </ul>
 *
 * Output, a line each: {@code P <0..1>} as it goes; {@code I <json>} once, what the log is made of (kind, vendor,
 * counts, whether its time is a guess, what such a log lacks); last, {@code <n> readings, <m> messages, <p> places}. On
 * failure the last line says why in words, and the exit code is 2.
 */
public final class Open {
    private Open() {
    }

    /** Built for Windows: the readers are .exe files, and a command line holds at most 32K UTF-16 units. */
    static final boolean WINDOWS = java.io.File.separatorChar == '\\';

    /** A failure told to the person in words. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;

        Refused(String why) {
            super(why);
        }
    }

    static final class Options {
        final List<Path> inputs = new ArrayList<>();
        Path out, tools, keep;
        /** Where the log is written while it is made ([out] + ".part"), put in place of [out] once whole. */
        Path writing;
        Long start;
        String zone = ZoneId.systemDefault().getId();
        boolean zoneGiven;
        Integer icd;
        /** The phone of a .trp with several, counted from 1. */
        Integer phone;
        /** Read a .trp's decoded values though it holds the modem's packets ({@code --read values}). */
        boolean values;
        /** The phone's name for the log, where the caller knows it; else the log names the modem and its files. */
        String device;
        /** What a .log says of its phone: the modem's firmware (where its stream has none), Android's SDK level. */
        String baseband;
        int android;
        long rateMs = 1000;
        final List<Path> places = new ArrayList<>();

        static Options of(String[] args) throws Refused {
            Options o = new Options();
            List<String> plain = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                if (a.startsWith("--")) {
                    if (i + 1 >= args.length) throw new Refused("no value after " + a);
                    String v = args[++i];
                    try {
                        switch (a) {
                            case "--tools" -> o.tools = Paths.get(v);
                            case "--start" -> o.start = Long.parseLong(v);
                            case "--zone" -> {
                                o.zone = ZoneId.of(v).getId();
                                o.zoneGiven = true;
                            }
                            case "--icd" -> o.icd = Integer.parseInt(v);
                            case "--phone" -> o.phone = Integer.parseInt(v);
                            case "--read" -> {
                                if (!v.equals("values")) throw new Refused("not a value for --read: " + v);
                                o.values = true;
                            }
                            case "--device" -> o.device = v;
                            case "--places" -> o.places.add(Paths.get(v));
                            case "--rate" -> o.rateMs = Math.max(200, Math.min(10_000, Long.parseLong(v)));
                            case "--keep" -> o.keep = Paths.get(v);
                            default -> throw new Refused("unknown option " + a);
                        }
                    } catch (NumberFormatException | java.time.DateTimeException bad) {
                        throw new Refused("not a value for " + a + ": " + v);
                    }
                } else {
                    plain.add(a);
                }
            }
            if (plain.size() < 2) throw new Refused("usage: efira.raw.Open <in…> <out.mlog> --tools <dir>");
            for (String p : plain.subList(0, plain.size() - 1)) o.inputs.add(Paths.get(p));
            o.out = Paths.get(plain.get(plain.size() - 1));
            if (o.tools == null) o.tools = Paths.get(System.getProperty("efira.tools", "."));
            return o;
        }
    }

    public static void main(String[] args) {
        PrintStream said = System.out;
        // The protocol is this stream's alone: whatever the app's code prints goes to the error stream.
        System.setOut(System.err);
        String why = make(args, said);
        if (why != null) fail(said, why);
    }

    /** [main]'s work for a program that runs it in its own JVM: null when the log was made, else why not, in words. */
    public static String make(String[] args, PrintStream said) {
        try {
            run(Options.of(args), said);
            return null;
        } catch (Refused refused) {
            return refused.getMessage();
        } catch (OutOfMemoryError full) {
            return "the raw log is too big for the memory given";
        } catch (Throwable failed) {
            failed.printStackTrace();
            return "the raw log could not be read";
        }
    }

    private static void fail(PrintStream said, String why) {
        said.println(why);
        said.flush();
        System.exit(2);
    }

    static void run(Options o, PrintStream said) throws Exception {
        for (Path p : o.inputs) if (!Files.exists(p)) throw new Refused("not found: " + p.getFileName());
        if (!Inputs.planned) {
            convert(o, said, Inputs.of(o.inputs));
            return;
        }
        // Unpacked beside the log being written: the caller's own folder, removed with it.
        try (Archives archives = new Archives(o.out.toAbsolutePath().getParent())) {
            convert(o, said, Inputs.of(archives.expand(WindowsInputs.resolve(o.inputs))));
        }
    }

    private static void convert(Options o, PrintStream said, Inputs inputs) throws Exception {
        List<Path> fieldLogs = inputs.raw.get(Detect.Kind.LOG);
        if (fieldLogs != null) {
            if (fieldLogs.size() > 1 || inputs.raw.size() > 1) throw new Refused(ShannonRaw.SEVERAL);
            FieldLog log = FieldLog.open(fieldLogs.get(0));
            if (log.vendor == null) throw new Refused(log.module == null ? "the log names no modem" : "a " + log.modemName() + " modem's log can not be read");
            inputs.log = log;
            if (o.device == null) o.device = log.device();
            o.baseband = log.radio;
            o.android = log.sdk;
            write(o, said, inputs);
            return;
        }
        List<Path> logs = inputs.raw.get(Detect.Kind.TRP);
        if (logs == null) {
            write(o, said, inputs);
            return;
        }
        if (logs.size() > 1 || inputs.raw.size() > 1) throw new Refused(ShannonRaw.SEVERAL);
        try (Trp trp = new Trp(logs.get(0), o.phone, o.values)) {
            if (trp.phone == null) {
                said.println("A " + trp.listed());
                throw new Refused(Trp.SEVERAL_PHONES);
            }
            inputs.trp = trp;
            if (o.device == null) o.device = trp.device();
            if (!o.zoneGiven && trp.zone() != null) o.zone = trp.zone();
            write(o, said, inputs);
        }
    }

    private static void write(Options o, PrintStream said, Inputs inputs) throws Exception {
        inputs.tracks.addAll(o.places);
        String vendor = inputs.vendor();
        if (vendor == null) {
            if (!inputs.anchors.isEmpty()) throw new Refused("an .idx only holds start times: open it with its .sdmraw");
            if (inputs.raw.isEmpty() && inputs.skipped.stream().anyMatch(s -> s.endsWith("(isf)")))
                throw new Refused("an .isf log can not be read: save it as .qmdl or .dlf in the tool that wrote it");
            throw new Refused("no raw modem log among the files");
        }
        if (vendor.equals("mixed")) throw new Refused("raw logs of different modems: open them one at a time");
        if (inputs.raw.containsKey(Detect.Kind.ISF)) throw new Refused("an .isf log can not be read: save it as .qmdl or .dlf in the tool that wrote it");
        if (vendor.equals("shannon")) ShannonRaw.oneLog(inputs);
        Progress progress = new Progress(said);
        progress.at(0);
        // The log is written aside and put in place whole: a conversion cut short (stopped, failed) leaves no log that
        // opens as if it were all there.
        Path out = o.out.toAbsolutePath();
        Path part = out.resolveSibling(out.getFileName() + ".part");
        try {
            Files.deleteIfExists(out);
            Files.deleteIfExists(part);
            Files.newOutputStream(part).close();
        } catch (IOException | SecurityException cannot) {
            throw new Refused("can not write " + out.getFileName());
        }
        o.writing = part;
        Path work = Inputs.planned ? Files.createTempDirectory(out.getParent(), "efira-raw") : Files.createTempDirectory("efira-raw");
        AtomicBoolean finished = new AtomicBoolean();
        // Told to stop (the viewer closed, the conversion cancelled): the reader, the part written and the work go.
        Thread stopped = new Thread(() -> {
            if (finished.get()) return;
            Helper.stop();
            deleteQuietly(part);
            deleteTree(work);
        }, "efira-raw-stopped");
        Runtime.getRuntime().addShutdownHook(stopped);
        Result result;
        try {
            // A .log is read through once for what the modem's stream does not say: the SIMs' slots,
            // places, when it began. A Shannon or MediaTek modem's stream goes into the work folder on the way; a
            // Qualcomm modem's packets are made meanwhile on another thread (qualcomm).
            boolean surveyNow = inputs.log != null && !vendor.equals("qualcomm");
            if (surveyNow) inputs.log.survey(progress, 0, 0.1, work);
            List<Places.Fix> fixes = new ArrayList<>(Places.read(inputs.tracks));
            // A track given with a .trp or a .log is used instead of its own.
            if (inputs.trp != null && fixes.isEmpty()) fixes.addAll(inputs.trp.places());
            if (surveyNow) surveyed(o, inputs, vendor, fixes);
            result = switch (vendor) {
                case "qualcomm" -> qualcomm(o, inputs, fixes, progress, work);
                case "shannon" -> ShannonRaw.convert(o, inputs, fixes, progress, work);
                case "mediatek" -> MediatekRaw.convert(o, inputs, fixes, progress, work);
                case Trp.VALUES -> TrpValues.convert(o, inputs, fixes, progress);
                default -> throw new Refused("no raw modem log among the files");
            };
            if (result.writeFailed) throw new Refused("can not write " + out.getFileName());
            try {
                Files.move(part, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException cannot) {
                throw new Refused("can not write " + out.getFileName());
            }
            finished.set(true);
        } finally {
            if (!finished.get()) deleteQuietly(part);
            if (o.keep != null) {
                Files.createDirectories(o.keep);
                try (var listed = Files.list(work)) {
                    for (Path p : listed.collect(Collectors.toList())) Files.move(p, o.keep.resolve(p.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            deleteTree(work);
            finished.set(true);
            try {
                Runtime.getRuntime().removeShutdownHook(stopped);
            } catch (IllegalStateException shuttingDown) {
                // the hook runs now and finds the conversion finished
            }
        }
        progress.at(1);
        boolean dropPlaces = result.places > 0;
        boolean dropOperators = inputs.log != null && inputs.log.hasCarriers();
        if ((dropPlaces || dropOperators) && result.info.has("lacks")) {
            org.json.JSONArray lacks = new org.json.JSONArray();
            // By index: Android's JSONArray is no Iterable.
            org.json.JSONArray all = result.info.getJSONArray("lacks");
            for (int i = 0; i < all.length(); i++) {
                String item = String.valueOf(all.get(i));
                if (dropPlaces && item.startsWith("places")) continue;
                if (dropOperators && item.equals("operator names")) continue;
                lacks.put(all.get(i));
            }
            result.info.put("lacks", lacks);
        }
        result.info.put("kind", inputs.kinds()).put("vendor", vendor).put("files", inputs.raw.values().stream().mapToInt(List::size).sum())
                .put("readings", result.readings).put("messages", result.messages).put("places", result.places);
        if (!inputs.skipped.isEmpty()) result.info.put("skipped", new org.json.JSONArray(inputs.skipped));
        said.println("I " + result.info);
        said.println(result.readings + " readings, " + result.messages + " messages, " + result.places + " places");
        said.flush();
    }

    /** What a .log's survey gives the conversion: when it began, the interface version, places. */
    private static void surveyed(Options o, Inputs inputs, String vendor, List<Places.Fix> fixes) {
        if (o.start == null) o.start = vendor.equals("mediatek") ? inputs.log.mediatekStartMs() : inputs.log.startMs();
        if (o.icd == null) o.icd = inputs.log.icd;
        if (fixes.isEmpty()) fixes.addAll(inputs.log.places());
    }

    /** What came of a conversion. */
    static final class Result {
        int readings, messages, places;
        boolean writeFailed;
        final org.json.JSONObject info = new org.json.JSONObject();

        Result from(Timeline t) {
            readings = t.readings;
            messages = t.messages;
            places = t.places;
            writeFailed = t.writeFailed;
            return this;
        }
    }

    static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // what is left is in the temporary folder or beside the log
        }
    }

    /** The work folder (flat: the readers' lines) and itself. */
    static void deleteTree(Path dir) {
        try (var listed = Files.list(dir)) {
            for (Path p : listed.collect(Collectors.toList())) deleteQuietly(p);
        } catch (IOException ignored) {
            // gone already
        }
        deleteQuietly(dir);
    }

    // ── Qualcomm ──────────────────────────────────────────────────────────

    static Result qualcomm(Options o, Inputs inputs, List<Places.Fix> fixes, Progress progress, Path work) throws Exception {
        Map<Detect.Kind, List<Path>> files = inputs.of("qualcomm");
        long total = Math.max(1, inputs.bytes());
        Path tool = tool(o, "efira-qdss");
        Path lines = work.resolve("qualcomm.lines");
        UnsetClock unset = new UnsetClock();
        QcPackets.Counts c;
        FieldLog log = inputs.log;
        if (log == null) {
            c = runQualcomm(tool, lines, files, inputs, total, 0, logSpan(fixes, o.start, lastModifiedMs(files)), unset, progress);
        } else {
            // The survey reads the whole log on another thread while the packets are made by a first look at it; in a
            // log where the survey says otherwise (a SIM heard first late), they are made again by the survey's word.
            FieldLog.Packing first = log.glance();
            log.packBy(first);
            java.util.concurrent.FutureTask<Void> survey = new java.util.concurrent.FutureTask<>(() -> {
                log.survey(null, 0, 0, null);
                return null;
            });
            Thread surveying = new Thread(survey, "efira-raw-survey");
            surveying.setDaemon(true);
            surveying.start();
            try {
                c = runQualcomm(tool, lines, files, inputs, total, 0, logSpan(fixes, o.start, lastModifiedMs(files)), unset, progress);
                joined(survey);
            } finally {
                survey.cancel(true);
            }
            surveyed(o, inputs, "qualcomm", fixes);
            if (!log.packsAs(first)) {
                System.err.println("packets made again: the survey heard SIMs " + log.simsSeen() + ", a first look " + first);
                log.packBy(log.packing());
                unset = new UnsetClock();
                c = runQualcomm(tool, lines, files, inputs, total, 0, logSpan(fixes, o.start, lastModifiedMs(files)), unset, progress);
            }
        }
        String end = lastLine(lines);
        MessageDecoder decoder = new MessageDecoder(Open::asset);
        QualcommRaw.Named named = QualcommRaw.name(lines, decoder, progress, 0.6, 0.7);
        long clockUnset = endField(end, 5);
        boolean timeGuessed = false;
        String timeFrom = "log";
        // A modem whose TOD clock stayed on the 1980 GPS epoch for the whole capture: anchor its uptime
        // to --start (if given), else to the end of its places or the input file's modification time (unsetAnchor).
        if (named.rounds == 0 && clockUnset > 0 && unset.first > 0) {
            long anchor;
            long fileEndMs = 0;
            if (o.start != null) {
                anchor = o.start;
                timeFrom = inputs.log != null ? "log" : "given";
            } else {
                fileEndMs = lastModifiedMs(files);
                if (fileEndMs < UnsetClock.UNSET_BEFORE_MS) fileEndMs = System.currentTimeMillis();
                Anchor guess = unsetAnchor(fixes, fileEndMs, unset.span);
                anchor = guess.ms();
                timeGuessed = true;
                timeFrom = guess.from();
            }
            for (int pass = 0; pass < 2 && anchor >= UnsetClock.UNSET_BEFORE_MS; pass++) {
                c = runQualcomm(tool, lines, files, inputs, total, anchor - unset.first, null, null, progress);
                end = lastLine(lines);
                named = QualcommRaw.name(lines, decoder, progress, 0.6, 0.7);
                if (!timeGuessed || named.rounds == 0 || pass > 0) break;
                // A restart can add a stretch the uptime estimate missed. Measure from the anchor, since the
                // first S is already at a second boundary. Replay at most once to align all packets and rounds.
                long corrected = unsetAnchor(fixes, fileEndMs, named.lastRound - anchor).ms();
                if (corrected == anchor) break;
                anchor = corrected;
            }
        }
        Result result = new Result();
        result.info.put("packets", c.packets).put("logs", c.logs).put("events", c.events).put("badFrames", c.badFrames)
                .put("asyncClear", c.asyncClear).put("asyncEnciphered", c.asyncEnciphered)
                .put("timeGuessed", timeGuessed).put("timeFrom", timeFrom)
                .put("lacks", new org.json.JSONArray(List.of("operator names", "2G/3G cells", "RSSI", "Android's cells and SIM names", "places (add a .gpx)")));
        if (end != null && end.startsWith("E ")) {
            String[] e = end.split(" ");
            if (e.length >= 6) result.info.put("handed", QualcommRaw.parseLong(e[2])).put("backInTime", QualcommRaw.parseLong(e[3])).put("clockUnset", QualcommRaw.parseLong(e[5]));
        }
        if (named.rounds == 0) {
            if (c.logs == 0 && c.asyncEnciphered > 0) throw new Refused("the modem's logs in it are all enciphered");
            if (c.logs == 0) throw new Refused("no modem logs in it");
            throw new Refused("the modem had no cell in the log");
        }
        LogMeta meta = new LogMeta(named.firstRound, "", device(o, "Qualcomm", inputs), o.android, o.zone, null,
                "Qualcomm", c.build != null ? c.build : o.baseband, null, null, Map.of(), false);
        ModemSession session = ModemSession.Companion.live(o.writing.toFile(), meta, new ModemProcessor(decoder, null), new SdmState(), ModemSession.FAST_PRESET);
        Timeline timeline = new Timeline(session, fixes, named.firstRound, named.lastRound);
        try (timeline) {
            QualcommRaw.write(lines, named, timeline, inputs.log, progress, 0.7, 0.99);
        }
        return result.from(timeline);
    }

    private static final int CHECK_EVERY = 256;

    /** Waits for [task]: its failure is this thread's, and this thread interrupted stops the conversion. */
    private static void joined(java.util.concurrent.FutureTask<Void> task) throws Exception {
        try {
            task.get();
        } catch (java.util.concurrent.ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception e) throw e;
            if (cause instanceof Error e) throw e;
            throw failed;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("stopped");
        }
    }

    private static QcPackets.Counts runQualcomm(Path tool, Path lines, Map<Detect.Kind, List<Path>> files, Inputs inputs,
                                                long total, long shiftMs, long[] span, UnsetClock unset, Progress progress) throws Exception {
        QcPackets.Counter read = new QcPackets.Counter();
        QcPackets packets = new QcPackets(files, inputs.trp, inputs.log, read);
        List<String> cmd = new ArrayList<>(List.of(tool.toString()));
        if (shiftMs != 0) cmd.addAll(List.of("--shift", String.valueOf(shiftMs)));
        if (span != null && (span[0] != 0 || span[1] != 0)) cmd.addAll(List.of("--span", String.valueOf(span[0]), String.valueOf(span[1])));
        Process helper = new ProcessBuilder(cmd).redirectOutput(lines.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        Helper.current = helper;
        OutputStream to = new BufferedOutputStream(helper.getOutputStream(), 1 << 20);
        try {
            to.write("EFIRADG1".getBytes(StandardCharsets.US_ASCII));
            to.write(new byte[4]);
            byte[] length = new byte[4];
            // The interrupt flag and the progress every [CHECK_EVERY] packets: each costs a lock, a log has millions.
            for (long n = 0; ; n++) {
                boolean check = n % CHECK_EVERY == 0;
                if (check && Thread.currentThread().isInterrupted()) {
                    helper.destroyForcibly();
                    throw new java.io.InterruptedIOException("stopped");
                }
                QcPackets.Packet p;
                try {
                    p = packets.next();
                } catch (java.io.InterruptedIOException stopped) {
                    helper.destroyForcibly();
                    throw stopped;
                } catch (IOException unread) {
                    // The files themselves (a disk gone, a read error): not a log cut short without a word.
                    helper.destroyForcibly();
                    throw new Refused("the raw log could not be read: " + packets.reading());
                }
                if (p == null) break;
                byte[] data = p.data();
                if (unset != null) unset.see(data);
                int size = data.length;
                length[0] = (byte) size;
                length[1] = (byte) (size >>> 8);
                length[2] = (byte) (size >>> 16);
                length[3] = (byte) (size >>> 24);
                to.write(length);
                to.write(data);
                if (check) progress.at(0.6 * read.bytes / total);
            }
            to.close();
        } catch (IOException broken) {
            // The helper went away early: its exit says why.
            try {
                to.close();
            } catch (IOException alsoBroken) {
                // the same pipe
            }
        }
        if (Helper.waitFor(helper) != 0) throw new Refused("the raw log could not be read (the DIAG reader stopped)");
        return packets.counts;
    }

    private static long endField(String end, int index) {
        if (end == null || !end.startsWith("E ")) return 0;
        String[] e = end.split(" ");
        return e.length > index ? Math.max(0, QualcommRaw.parseLong(e[index])) : 0;
    }

    private static long lastModifiedMs(Map<Detect.Kind, List<Path>> files) {
        long latest = 0;
        for (List<Path> list : files.values()) {
            for (Path p : list) {
                try {
                    latest = Math.max(latest, Files.getLastModifiedTime(p).toMillis());
                } catch (IOException ignored) {
                    // keep the rest
                }
            }
        }
        return latest;
    }

    /**
     * The time a log lies in (ms since 1970; 0: open), for the converter to tell which of its first logs' bases is the
     * modem's clock (--span): its places' first and last, else a given start and the file's time (written at the log's
     * end or copied later, so never before it).
     */
    static long[] logSpan(List<Places.Fix> fixes, Long start, long fileMs) {
        if (!fixes.isEmpty()) {
            long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
            for (Places.Fix f : fixes) {
                first = Math.min(first, f.ms());
                last = Math.max(last, f.ms());
            }
            return new long[]{first, last};
        }
        long lo = start != null && start >= UnsetClock.UNSET_BEFORE_MS ? start : 0;
        long hi = fileMs >= UnsetClock.UNSET_BEFORE_MS ? fileMs : 0;
        return new long[]{lo, hi};
    }

    /** A guessed time of a log without a clock, and what it was guessed from: "track" or "file time". */
    record Anchor(long ms, String from) {
    }

    /** How far from its places a file's time may be and still be the log's end (copied or saved later). */
    static final long TRACK_SLACK_MS = 600_000;

    /**
     * When a log of any modem without a clock ended, given no start: at its file's time [fileEndMs] when that lies within
     * its places ([fixes], ±{@link #TRACK_SLACK_MS}) or it has none, else at its last place.
     */
    static Anchor guessedEnd(List<Places.Fix> fixes, long fileEndMs) {
        long end = fileEndMs;
        String from = "file time";
        if (!fixes.isEmpty()) {
            long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
            for (Places.Fix f : fixes) {
                first = Math.min(first, f.ms());
                last = Math.max(last, f.ms());
            }
            if (fileEndMs < first - TRACK_SLACK_MS || fileEndMs > last + TRACK_SLACK_MS) {
                end = last;
                from = "track";
            }
        }
        return new Anchor(end, from);
    }

    /** The start of a Qualcomm log on 1980 uptime of [spanMs], given no start: [spanMs] before its {@link #guessedEnd}. */
    static Anchor unsetAnchor(List<Places.Fix> fixes, long fileEndMs, long spanMs) {
        Anchor end = guessedEnd(fixes, fileEndMs);
        return new Anchor(Math.max(UnsetClock.UNSET_BEFORE_MS, end.ms() - spanMs), end.from());
    }

    /**
     * Initial span estimate for 1980 GPS-epoch uptime (nonzero timestamps before 2010). Ignore backward stamps and
     * gaps of at least ten minutes. Eight logs within a minute confirm a forward jump. The shifted reader's last
     * round gives the actual end, including any elapsed time after an uptime reset.
     */
    static final class UnsetClock {
        static final long GPS_EPOCH_MS = 315_964_800_000L;
        static final long UNSET_BEFORE_MS = 1_262_304_000_000L;
        long first, last, span;
        private long jumpFrom, jumpMs;
        private int jumpN;

        void see(byte[] p) {
            int at = p.length >= 8 && (p[0] & 0xFF) == 0x98 ? 8 : 0;
            if (p.length < at + 16 || (p[at] & 0xFF) != 0x10) return;
            long ts = Detect.u64(p, at + 8);
            if (ts == 0) return;
            long ms = Detect.diagMs(ts);
            if (ms <= GPS_EPOCH_MS || ms >= UNSET_BEFORE_MS) return;
            if (first == 0) {
                first = last = ms;
                return;
            }
            if (ms >= last && ms - last < 600_000) {
                span += ms - last;
                last = ms;
                jumpN = 0;
            } else if (ms > last) {
                if (jumpN > 0 && ms >= jumpMs - 5_000 && ms - jumpMs < 60_000) {
                    if (ms > jumpMs) jumpMs = ms;
                    jumpN++;
                } else {
                    jumpFrom = jumpMs = ms;
                    jumpN = 1;
                }
                if (jumpN >= 8) {
                    span += jumpMs - jumpFrom;
                    last = jumpMs;
                    jumpN = 0;
                }
            }
        }
    }

    // ── Shared ────────────────────────────────────────────────────────────

    /** The log's device: the phone's name given, else the modem and what its files are («Shannon modem (.sdmraw)»). */
    static String device(Options o, String modem, Inputs inputs) {
        return o.device != null ? o.device : modem + " modem (" + dotted(inputs.kinds()) + ")";
    }

    /**
     * Where the decoder's files (ASN.1 schemas, tables) come from: the class path, as the desktop's jar holds them; the
     * phone app, which runs the converter in its own process, gives its assets.
     */
    public static volatile java.util.function.Function<String, InputStream> assets = name -> Open.class.getResourceAsStream("/" + name);

    static InputStream asset(String name) {
        InputStream in = assets.apply(name);
        if (in == null) throw new IllegalStateException("missing " + name);
        return in;
    }

    /**
     * Stops the conversion running in this JVM (the phone app's, on a thread it then interrupts): its reader is killed,
     * so the conversion ends at once with a failure, and what it wrote is deleted.
     */
    public static void stop() {
        Helper.stop();
    }

    /**
     * A reader in [o]'s tools: as built for this computer (efira-qdss; .exe on Windows), or as the phone app carries it
     * among its native libraries (libefira-qdss.so: Android runs an app's programs only from there).
     */
    static Path tool(Options o, String name) throws Refused {
        for (String file : WINDOWS ? List.of(name + ".exe") : List.of(name, "lib" + name + ".so")) {
            Path tool = o.tools.resolve(file);
            if (Files.isExecutable(tool)) return tool;
        }
        throw new Refused("the reader " + name + " is missing");
    }

    /** "qdss+qmdl2" → ".qdss + .qmdl2". */
    static String dotted(String kinds) {
        return "." + kinds.replace("+", " + .");
    }

    /** The last line of a text file (its last 64 KB read). */
    static String lastLine(Path file) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
            long size = f.length();
            int n = (int) Math.min(size, 65536);
            byte[] tail = new byte[n];
            f.seek(size - n);
            f.readFully(tail);
            String text = new String(tail, StandardCharsets.UTF_8).stripTrailing();
            int nl = text.lastIndexOf('\n');
            return nl < 0 ? text : text.substring(nl + 1);
        }
    }
}
