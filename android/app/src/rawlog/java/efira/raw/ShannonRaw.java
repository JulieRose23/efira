package efira.raw;

import com.efira.app.modem.ModemProcessor;
import com.efira.app.modem.Reading;
import com.efira.app.modem.asn1.MessageDecoder;
import com.efira.app.modem.log.LogMeta;
import com.efira.app.modem.log.ModemSession;
import com.efira.app.modem.log.SdmRoundRecord;
import com.efira.app.modem.qc.QcLogRaw;
import com.efira.app.modem.sec.SdmDecode;
import com.efira.app.modem.sec.SdmItem;
import com.efira.app.modem.sec.SdmLastReports;
import com.efira.app.modem.sec.SdmRaw;
import com.efira.app.modem.sec.SdmSimRaw;
import com.efira.app.modem.sec.SdmState;
import com.efira.app.modem.sec.UmtsBroadcast;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A Shannon (Exynos) raw log — .sdmraw (DM port frames; its .idx beside it for the wall time), .sdm (Samsung's own,
 * with a wall time on every record) or the modem's frames of a .trp ({@link Trp#frames}) or of a .log
 * ({@link FieldLog#frames}) — as a modem log: the frames through the phone's own helper (efira-sdmread, the
 * helper's code on this Mac), then ShannonSource.read() without Android, a round every --rate ms of the log's time:
 * the helper's "state" items by radio (radio 0's, the physical layer's without a SIM, to each SIM), the throughput
 * report before the last (SdmLastReports), the 3G cell's broadcast heard (UmtsBroadcast), SdmDecode.reading; the
 * signalling as it came. Not there without the phone: the SIMs' names and Android's own list of them (the SIMs shown
 * are the radios the modem reported for), the network's name (MCC-MNC is shown).
 */
final class ShannonRaw {
    private ShannonRaw() {
    }

    /**
     * The Shannon files given are one log: a .sdmraw (with its .idx) — or the numbered parts of one, without an .idx of
     * their own each (an .idx holds one file's places) —, or .sdm files (each record has its time). Several exports in
     * one folder would be read as one stream at the first one's times: refused, to be opened one at a time.
     */
    static void oneLog(Inputs inputs) throws Open.Refused {
        List<Path> raw = inputs.raw.getOrDefault(Detect.Kind.SDMRAW, List.of());
        List<Path> sdm = inputs.raw.getOrDefault(Detect.Kind.SDM, List.of());
        if (!raw.isEmpty() && !sdm.isEmpty()) throw new Open.Refused(SEVERAL);
        if (raw.size() < 2) return;
        String stem = null;
        for (Path p : raw) {
            // An .idx holds one file's places: a file with one of its own is a log of its own.
            if (anchorOf(inputs, p) != null) throw new Open.Refused(SEVERAL);
            String s = partStem(p);
            if (s == null || (stem != null && !stem.equals(s))) throw new Open.Refused(SEVERAL);
            stem = s;
        }
    }

    static final String SEVERAL = "several logs among the files: open them one at a time";

    /** A part's name without its number: «log_002.sdmraw» → «log_»; null when it has no number (not a part). */
    static String partStem(Path p) {
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        int end = stem.length();
        while (end > 0 && Character.isDigit(stem.charAt(end - 1))) end--;
        return end == stem.length() ? null : stem.substring(0, end);
    }

    /** The .idx of [raw]: the one named as it is (given, or found beside it); null when there is none. */
    static Path anchorOf(Inputs inputs, Path raw) {
        String name = raw.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String idx = (dot > 0 ? name.substring(0, dot) : name) + ".idx";
        for (Path a : inputs.anchors) if (a.getFileName().toString().equalsIgnoreCase(idx)) return a;
        return null;
    }

    static Open.Result convert(Open.Options o, Inputs inputs, List<Places.Fix> fixes, Progress progress, Path work) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Open.tool(o, "efira-sdmread").toString());
        List<Path> raw = inputs.raw.getOrDefault(Detect.Kind.SDMRAW, List.of());
        List<Path> sdm = inputs.raw.getOrDefault(Detect.Kind.SDM, List.of());
        Path times = null;
        if (inputs.trp != null) {
            Path frames = inputs.trp.frames(work);
            if (frames == null) throw new Open.Refused("no Shannon frames in it");
            raw = List.of(frames);
            times = frames.resolveSibling("modem.idx");
        }
        if (inputs.log != null) {
            Path frames = inputs.log.frames(work, progress, 0.05, 0.1);
            if (frames == null) throw new Open.Refused("no Shannon frames in it");
            raw = List.of(frames);
            times = frames.resolveSibling("modem.idx");
        }
        Open.Anchor guessed = null;
        if (!raw.isEmpty()) {
            if (times != null) {
                command.add("--idx");
                command.add(times.toString());
            } else if (o.start != null) {
                command.add("--anchor");
                command.add(String.valueOf(o.start));
            } else if (raw.size() == 1 && (anchorOf(inputs, raw.get(0)) != null || inputs.anchors.size() == 1)) {
                // Its own .idx; or the one .idx given with it (named otherwise).
                Path anchor = anchorOf(inputs, raw.get(0));
                command.add("--idx");
                command.add((anchor != null ? anchor : inputs.anchors.get(0)).toString());
            } else {
                // No wall time anywhere: the reader measures the log and lays it to end at a guessed time.
                guessed = Open.guessedEnd(fixes, Files.getLastModifiedTime(raw.get(raw.size() - 1)).toMillis());
                command.add("--end");
                command.add(String.valueOf(guessed.ms()));
            }
        }
        command.add("--rate");
        command.add(String.valueOf(o.rateMs));
        for (Path p : raw) command.add("raw:" + p);
        for (Path p : sdm) command.add("sdm:" + p);

        Path lines = work.resolve("shannon.lines");
        Helper.run(command, lines, progress, 0, 0.5);
        List<String> tail = Helper.tail(lines, 3);
        JSONObject version = new JSONObject();
        long older = 0, newer = 0, first = 0, last = 0, frames = 0, bad = 0;
        int timing = 0;
        for (String line : tail) {
            if (line.startsWith("V ")) version = new JSONObject(line.substring(2));
            else if (line.startsWith("O ")) {
                String[] p = line.split(" ");
                older = Long.parseLong(p[1]);
                newer = Long.parseLong(p[2]);
            } else if (line.startsWith("E ")) {
                String[] p = line.split(" ");
                frames = Long.parseLong(p[1]);
                bad = Long.parseLong(p[2]);
                timing = Integer.parseInt(p[4]);
                first = Long.parseLong(p[5]);
                last = Long.parseLong(p[6]);
            }
        }
        if (frames == 0) throw new Open.Refused("no Shannon frames in it");
        if (timing == 3 || first < 946_684_800_000L) throw new Open.Refused("the log's time is not known: give when it began");
        // The modem's interface version: its start answer, else as told, else the slot records' length (ICD 7.00's are
        // four bytes shorter: a Galaxy S22), else the newer interface.
        int icd = icd(version.optString("icd", "0.0"));
        String icdFrom = "modem";
        if (icd == 0 && o.icd != null) {
            icd = o.icd;
            icdFrom = "given";
        } else if (icd == 0 && older > 100 && older > newer) {
            icd = 700;
            icdFrom = "guessed";
        } else if (icd == 0) {
            icdFrom = "unknown";
        }
        String firmware = version.optString("fw", "");
        LogMeta meta = new LogMeta(first, "", Open.device(o, "Shannon", inputs), o.android, o.zone, null,
                "Samsung Shannon", firmware.isEmpty() ? o.baseband : firmware, null, null, Map.of(), false);
        MessageDecoder decoder = new MessageDecoder(Open::asset);
        // One Shannon decoder state for the whole conversion: readings and signalling, as one stream in the app.
        SdmState shannon = new SdmState();
        ModemSession session = ModemSession.Companion.live(o.writing.toFile(), meta, new ModemProcessor(decoder, null), shannon, ModemSession.FAST_PRESET);
        Timeline timeline = new Timeline(session, fixes, first, last);
        int rounds;
        try (timeline) {
            rounds = write(lines, icd, timeline, shannon, inputs.log, first, last, progress, 0.5, 0.99);
        }
        if (rounds == 0) throw new Open.Refused("the modem had no cell in the log");
        Open.Result result = new Open.Result().from(timeline);
        result.info.put("frames", frames).put("badBytes", bad).put("icd", icd).put("icdFrom", icdFrom)
                .put("timeGuessed", guessed != null).put("timeFrom", switch (timing) {
                    case 1 -> inputs.trp != null || inputs.log != null ? "log" : "idx";
                    case 2 -> guessed.from();
                    default -> o.start != null && !raw.isEmpty() ? "given" : "log";
                })
                .put("lacks", new JSONArray(List.of("operator names", "Android's cells and SIM names", "places (add a .gpx)")));
        return result;
    }

    static int icd(String text) {
        String[] p = text.split("\\.");
        try {
            return Integer.parseInt(p[0]) * 100 + (p.length > 1 ? Integer.parseInt(p[1]) : 0);
        } catch (NumberFormatException bad) {
            return 0;
        }
    }

    /** ShannonSource.read(), a line at a time. How many rounds had a SIM. */
    static int write(Path lines, int icd, Timeline timeline, SdmState shannon, FieldLog fieldLog, long first, long last, Progress progress, double from, double to) throws IOException, org.json.JSONException {
        if (fieldLog != null) {
            for (QcLogRaw sip : fieldLog.sips()) {
                if (sip.getAt() >= first - 60_000L && sip.getAt() <= last + 60_000L) {
                    timeline.signal(sip);
                }
            }
            fieldLog.lines(timeline, first, last);
        }
        SdmLastReports lastReports = new SdmLastReports();
        UmtsBroadcast broadcast = new UmtsBroadcast();
        Map<Integer, Object[]> umtsCarriers = new HashMap<>();
        long lastRoundAt = 0;
        int rounds = 0;
        long size = Math.max(1, Files.size(lines)), read = 0;
        try (BufferedReader in = Files.newBufferedReader(lines, StandardCharsets.UTF_8)) {
            for (String line; (line = in.readLine()) != null; ) {
                read += line.length() + 1;
                progress.at(from + (to - from) * Math.min(1, read / (double) size));
                if (line.startsWith("L ")) {
                    JSONArray msgs = new JSONObject(line.substring(2)).optJSONArray("msgs");
                    if (msgs == null) continue;
                    for (int i = 0; i < msgs.length(); i++) {
                        JSONObject m = msgs.optJSONObject(i);
                        if (m == null) continue;
                        byte[] payload;
                        try {
                            payload = QualcommRaw.hex(m.optString("hex"));
                        } catch (RuntimeException bad) {
                            continue;
                        }
                        QcLogRaw log = new QcLogRaw(m.optLong("n"), m.optLong("t"), m.optInt("r", 1),
                                SdmRaw.Companion.signalCode(m.optInt("g"), m.optInt("c")), payload);
                        byte[] block = SdmDecode.INSTANCE.umtsBroadcastBlock(log);
                        if (block != null) broadcast.heard(log.getSim(), log.getAt(), block);
                        timeline.signal(log);
                    }
                } else if (line.startsWith("S ")) {
                    String[] parts = line.split(" ", 3);
                    if (parts.length < 3) continue;
                    long at = Long.parseLong(parts[1]);
                    JSONArray list = new JSONObject(parts[2]).optJSONArray("items");
                    Map<Integer, Map<Integer, SdmItem>> byRadio = new HashMap<>();
                    for (int i = 0; list != null && i < list.length(); i++) {
                        JSONObject item = list.optJSONObject(i);
                        if (item == null) continue;
                        byte[] bytes;
                        try {
                            bytes = QualcommRaw.hex(item.optString("hex"));
                        } catch (RuntimeException bad) {
                            continue;
                        }
                        int age = (int) Math.max(0, Math.min(Integer.MAX_VALUE, item.optLong("age")));
                        byRadio.computeIfAbsent(item.optInt("r"), k -> new HashMap<>())
                                .put(SdmRaw.Companion.key(item.optInt("g"), item.optInt("c")), new SdmItem(age, bytes));
                    }
                    Map<Integer, SdmItem> shared = byRadio.getOrDefault(0, Map.of());
                    List<SdmSimRaw> sims = new ArrayList<>();
                    // The SIMs: the radios the modem reported for (no phone here to list its SIMs).
                    for (int slot = 0; slot <= 1; slot++) {
                        Map<Integer, SdmItem> own = byRadio.get(slot + 1);
                        if (own == null || own.isEmpty()) continue;
                        Map<Integer, SdmItem> both = new HashMap<>(shared);
                        both.putAll(own);
                        Map<Integer, SdmItem> items = new HashMap<>(lastReports.add(slot, both, at));
                        // On 3G: the broadcast heard since the SIM went on its carrier (ShannonSource.read).
                        Integer carrier = SdmDecode.INSTANCE.umtsCarrier(items, icd);
                        boolean connected = SdmDecode.INSTANCE.umtsConnected(items);
                        Object[] before = umtsCarriers.get(slot);
                        if (before == null || !Objects.equals(before[0], carrier)) {
                            boolean kept = before != null && connected && before[0] != null && carrier != null;
                            umtsCarriers.put(slot, new Object[]{carrier, before == null ? 0L : kept ? (Long) before[1] : lastRoundAt - 500});
                        }
                        if (carrier != null) {
                            SdmItem heard = broadcast.item(slot + 1, null, carrier, (Long) umtsCarriers.get(slot)[1], at, !connected);
                            if (heard != null) items.put(SdmDecode.INSTANCE.getUmtsHeardKey(), heard);
                        }
                        String operator = fieldLog != null ? fieldLog.carrierAt(slot, at) : "";
                        sims.add(new SdmSimRaw(slot, slot + 1, operator, false, items));
                    }
                    lastRoundAt = at;
                    SdmRaw raw = new SdmRaw(at, icd, sims);
                    Reading reading = SdmDecode.INSTANCE.reading(raw, shannon);
                    timeline.reading(at, new SdmRoundRecord(raw), reading);
                    if (!sims.isEmpty()) rounds++;
                    timeline.settle(at);
                }
            }
        }
        return rounds;
    }
}
