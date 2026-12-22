package efira.raw;

import com.efira.app.modem.ModemProcessor;
import com.efira.app.modem.NetworkMode;
import com.efira.app.modem.RadioSnapshot;
import com.efira.app.modem.Reading;
import com.efira.app.modem.SimRadio;
import com.efira.app.modem.SourceKind;
import com.efira.app.modem.asn1.MessageDecoder;
import com.efira.app.modem.log.LogMeta;
import com.efira.app.modem.log.ModemSession;
import com.efira.app.modem.mtk.MediatekSource;
import com.efira.app.modem.mtk.MtkAccess;
import com.efira.app.modem.mtk.MtkCall;
import com.efira.app.modem.mtk.MtkEmFallback;
import com.efira.app.modem.mtk.MtkGsm;
import com.efira.app.modem.mtk.MtkIcdLayouts;
import com.efira.app.modem.mtk.MtkLayout;
import com.efira.app.modem.mtk.MtkLte;
import com.efira.app.modem.mtk.MtkNr;
import com.efira.app.modem.mtk.MtkPlaces;
import com.efira.app.modem.mtk.MtkRach;
import com.efira.app.modem.mtk.MtkSignal;
import com.efira.app.modem.mtk.MtkStacks;
import com.efira.app.modem.mtk.MtkWcdma;
import com.efira.app.modem.sec.SdmState;
import com.efira.app.modem.qc.L3Layer;
import com.efira.app.modem.qc.L3Message;
import com.efira.app.modem.qc.QcLogRaw;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A MediaTek (Dimensity) raw log — an MDLog folder's .muxz parts, Efira's .muxraw, or the logger stream of a
 * .log ({@link FieldLog#mediatek}) — as a modem log: the logger's records through the phone's own helper
 * (efira-muxread, the helper's code on this Mac), then MediatekSource's agent round without Android: the messages over
 * the air (agentSignalling), the events, random access and SIP records (agentEvents), the cells and carriers of the
 * physical layer's and RRC's records (agentRound: withRecords, then withGsm / withWcdma). Where the phone gives its own
 * SIMs' cells as the base, here each protocol stack the records name stands for a SIM of its own.
 *
 * <p>Without the modem's md1_mdmlayout (an MDLog folder does not hold it; the app reads it out of the phone's partition):
 * the over-the-air channels are named by the reference table (MtkSignal.channel with no layout), and 2G GSM/GPRS,
 * 3G WCDMA/HSPA, speech codec and whole SIP engineering messages are decoded by MtkEmFallback (em_info fallback).
 * Not there: IMS registration, operator names, Android's cells and SIM names.
 */
final class MediatekRaw {
    private MediatekRaw() {
    }

    static final Set<String> LEG_ENDS = Set.of("RRC Connection Release", "SCG Failure Information NR");
    static final long DUPLICATE_MS = 1_500L;

    static Open.Result convert(Open.Options o, Inputs inputs, List<Places.Fix> fixes, Progress progress, Path work) throws Exception {
        if (inputs.raw.containsKey(Detect.Kind.MDMON)) {
            throw new Open.Refused("md_monitor traps (a Helio without the logging agent) can not be read without the modem's md1_mdmlayout");
        }
        List<Path> muxz = inputs.raw.getOrDefault(Detect.Kind.MUXZ, List.of());
        List<Path> muxraw = inputs.raw.getOrDefault(Detect.Kind.MUXRAW, List.of());
        if (inputs.log != null) {
            Path stream = inputs.log.mediatek(work, progress, 0.05, 0.1);
            if (stream == null) throw new Open.Refused("no MediaTek logger frames in it");
            muxraw = List.of(stream);
        }
        List<String> command = new ArrayList<>();
        command.add(Open.tool(o, "efira-muxread").toString());
        Open.Anchor guessed = null;
        if (o.start != null) {
            command.add("--anchor");
            command.add(String.valueOf(o.start));
        } else if (muxz.isEmpty()) {
            // No wall time in it: the reader measures the log and lays it to end at a guessed time.
            guessed = Open.guessedEnd(fixes, Files.getLastModifiedTime(muxraw.get(muxraw.size() - 1)).toMillis());
            command.add("--end");
            command.add(String.valueOf(guessed.ms()));
        }
        command.add("--rate");
        command.add(String.valueOf(o.rateMs));
        List<Integer> codes = new ArrayList<>(MtkNr.INSTANCE.getCODES());
        codes.addAll(MtkLte.INSTANCE.getCODES());
        List<Integer> recent = new ArrayList<>(MtkAccess.Companion.getCODES());
        recent.add(MtkSignal.SIP_RECORD);
        recent.add(MtkIcdLayouts.NR_PAGING);
        recent.addAll(MtkNr.Heard.Companion.getCODES());
        recent.addAll(MtkCall.Companion.getCODES());
        command.add("--codes");
        command.add(join(codes));
        command.add("--recent");
        command.add(join(recent));
        command.add("--em");
        command.add(join(MtkEmFallback.INSTANCE.getOFFLINE_EM_INFOS()));
        command.add("--recent-em");
        command.add(join(MtkEmFallback.INSTANCE.getEVENT_EM_INFOS()));
        for (Path p : muxz) command.add("muxz:" + p);
        for (Path p : muxraw) command.add("muxraw:" + p);

        Path lines = work.resolve("mediatek.lines");
        Helper.run(command, lines, progress, 0, 0.5);
        JSONObject head = new JSONObject();
        long frames = 0, records = 0, first = 0, last = 0, blocks = 0, blocksBad = 0, badBytes = 0;
        int timing = 3;
        for (String line : Helper.tail(lines, 2)) {
            if (line.startsWith("H ")) head = new JSONObject(line.substring(2));
            else if (line.startsWith("E ")) {
                String[] p = line.split(" ");
                frames = Long.parseLong(p[1]);
                badBytes = Long.parseLong(p[2]);
                records = Long.parseLong(p[3]);
                timing = Integer.parseInt(p[5]);
                first = Long.parseLong(p[6]);
                last = Long.parseLong(p[7]);
                blocks = Long.parseLong(p[8]);
                blocksBad = Long.parseLong(p[9]);
            }
        }
        if (frames == 0) throw new Open.Refused("no MediaTek logger frames in it");
        if (timing == 3 || first < 946_684_800_000L) throw new Open.Refused("the log's time is not known: give when it began");
        String zone = o.zone;
        int offset = head.optInt("offset", Integer.MIN_VALUE);
        if (!o.zoneGiven && offset != Integer.MIN_VALUE && Math.abs(offset) <= 14 * 3600) {
            // The time zone the phone logged in, as its log's head says.
            zone = ZoneId.ofOffset("GMT", java.time.ZoneOffset.ofTotalSeconds(offset)).getId();
        }
        String chip = head.optString("chip", "");
        String software = head.optString("software", "");
        LogMeta meta = new LogMeta(first, "", Open.device(o, "MediaTek", inputs), o.android, zone, null,
                chip.isEmpty() ? "MediaTek" : "MediaTek " + chip, software.isEmpty() ? o.baseband : software, null, null, Map.of(), false);
        MessageDecoder decoder = new MessageDecoder(Open::asset);
        ModemSession session = ModemSession.Companion.live(o.writing.toFile(), meta, new ModemProcessor(decoder, null), new SdmState(), ModemSession.FAST_PRESET);
        Timeline timeline = new Timeline(session, fixes, first, last);
        Agent agent = new Agent(timeline, inputs.log, first, last);
        try (timeline) {
            agent.read(lines, progress, 0.5, 0.99);
        }
        if (agent.withCells == 0) throw new Open.Refused("the modem had no cell in the log");
        Open.Result result = new Open.Result().from(timeline);
        result.info.put("frames", frames).put("badBytes", badBytes).put("records", records).put("blocks", blocks).put("blocksBad", blocksBad)
                .put("timeGuessed", guessed != null).put("timeFrom", guessed != null ? guessed.from() : o.start != null && inputs.log == null ? "given" : "log")
                .put("lacks", new JSONArray(List.of("operator names", "IMS registration (needs the modem's md1_mdmlayout)",
                        "Android's cells and SIM names", "places (add a .gpx)")));
        return result;
    }

    /**
     * The records of a round's line, one after another: {@link #bytes} (at most [most] of them) and {@link #age} of each.
     * Taken off the line by position where it has the shape the reader writes — {"ok":true,"records":[{"c":…,"t":…,"n":…,
     * "age":…,"hex":"…"},…]}, a quarter of a megabyte a second of the log, mostly hex, slow as JSON —, as JSON
     * otherwise.
     */
    abstract static class Items {
        private static final String HEAD = "{\"ok\":true,\"records\":[", AGE = "\"age\":", HEX = "\"hex\":\"";

        /** The next record; false after the last. */
        abstract boolean next();

        abstract long age();

        abstract byte[] bytes();

        static Items of(String line, int from, int most) throws org.json.JSONException {
            if (line.startsWith(HEAD, from) && line.endsWith("]}")) return new Shaped(line, from + HEAD.length(), most);
            JSONArray list = new JSONObject(line.substring(from)).optJSONArray("records");
            return new Parsed(list == null ? new JSONArray() : list, most);
        }

        private static final class Shaped extends Items {
            private final String line;
            private final int most;
            private int at, hexFrom, hexTo;
            private long age;

            Shaped(String line, int at, int most) {
                this.line = line;
                this.at = at;
                this.most = most;
            }

            @Override
            boolean next() {
                int a = line.indexOf(AGE, at);
                if (a < 0) return false;
                int h = line.indexOf(HEX, a);
                if (h < 0) return false;
                int to = line.indexOf('"', h + HEX.length());
                if (to < 0) return false;
                int i = a + AGE.length();
                boolean minus = line.charAt(i) == '-';
                if (minus) i++;
                long value = 0;
                for (char c; i < line.length() && (c = line.charAt(i)) >= '0' && c <= '9'; i++) value = value * 10 + (c - '0');
                age = minus ? -value : value;
                hexFrom = h + HEX.length();
                hexTo = to;
                at = to;
                return true;
            }

            @Override
            long age() {
                return age;
            }

            @Override
            byte[] bytes() {
                int n = Math.min((hexTo - hexFrom) / 2, most);
                byte[] b = new byte[n];
                for (int k = 0, c = hexFrom; k < n; k++, c += 2)
                    b[k] = (byte) (Character.digit(line.charAt(c), 16) << 4 | Character.digit(line.charAt(c + 1), 16));
                return b;
            }
        }

        /** As JSON: an item that is no object, or whose hex is none, is passed over. */
        private static final class Parsed extends Items {
            private final JSONArray list;
            private final int most;
            private int i = -1;
            private long age;
            private byte[] bytes;

            Parsed(JSONArray list, int most) {
                this.list = list;
                this.most = most;
            }

            @Override
            boolean next() {
                while (++i < list.length()) {
                    JSONObject item = list.optJSONObject(i);
                    if (item == null) continue;
                    try {
                        bytes = QualcommRaw.hex(item.optString("hex"));
                    } catch (RuntimeException bad) {
                        continue;
                    }
                    if (bytes.length > most) bytes = Arrays.copyOf(bytes, most);
                    age = item.optLong("age");
                    return true;
                }
                return false;
            }

            @Override
            long age() {
                return age;
            }

            @Override
            byte[] bytes() {
                return bytes;
            }
        }
    }

    static String join(List<Integer> codes) {
        StringBuilder out = new StringBuilder();
        for (int c : new TreeSet<>(codes)) out.append(out.length() == 0 ? "" : ",").append(c);
        return out.toString();
    }

    /** MediatekSource's agent round, its state from round to round. */
    static final class Agent {
        final Timeline timeline;
        final FieldLog log;
        final long first, last;
        final Map<String, java.util.Set<Integer>> familyModules = new HashMap<>();
        final Map<Integer, Long> lately = new LinkedHashMap<>();
        final Map<Integer, Long> legEnded = new HashMap<>();
        final Map<Integer, MtkNr.Heard> heard = new HashMap<>();
        final Map<Integer, MtkCall> calls = new HashMap<>();
        final Map<Integer, MtkAccess> accesses = new HashMap<>();
        final Map<Integer, kotlin.Pair<Integer, Integer>> nrAdvance = new HashMap<>();
        final Map<Integer, kotlin.Triple<Integer, Integer, Integer>> timingAdvance = new HashMap<>();
        final Map<Integer, Integer> lastAnswer = new HashMap<>();
        final Map<Integer, MtkNr.Measurings> measurings = new HashMap<>();
        final Map<Integer, kotlin.Pair<Long, MtkLte.Identity>> identities = new HashMap<>();
        final MtkStacks stacks = new MtkStacks();
        final MtkPlaces places = new MtkPlaces(stacks);
        final Map<Integer, MtkGsm.Selected> selections = new HashMap<>();
        boolean plainNasSeen, wholeSip, nrPagingTraced;
        long rachNumber = 1L << 40;
        long lastAt;
        int withCells;

        Agent(Timeline timeline, FieldLog log, long first, long last) {
            this.timeline = timeline;
            this.log = log;
            this.first = first;
            this.last = last;
        }

        /** The one SIM (1, 2) all the log's records are of; 0 when they name both or none. */
        int onlySim;

        /**
         * Which SIMs the records name, over the whole log, by their protocol stack (MtkNr.slotOf, MtkStacks). With one, the
         * messages are all its own: their modules alone can't tell SIM 2 apart without the modem's layout.
         */
        void stacks(Path lines) throws IOException, org.json.JSONException {
            Set<Integer> protocols = new java.util.HashSet<>(), engineering = new java.util.HashSet<>();
            try (BufferedReader in = Files.newBufferedReader(lines, StandardCharsets.UTF_8)) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (!line.startsWith("R ")) continue;
                    try {
                        // Of each record its first eight bytes.
                        for (Items items = Items.of(line, line.indexOf(' ', 2) + 1, 8); items.next(); ) {
                            byte[] bytes = items.bytes();
                            if (bytes.length < 8) continue;
                            int protocol = MtkStacks.Companion.of(bytes);
                            if (bytes[0] == 0x13) {
                                engineering.add(protocol);
                                continue;
                            }
                            stacks.measured(protocol, (bytes[6] & 0xFF) | (bytes[7] & 0xFF) << 8);
                            protocols.add(protocol);
                        }
                    } catch (Exception bad) {
                        // a line the helper cut short (Android's JSONException is no RuntimeException)
                    }
                }
            }
            boolean fromZero = stacks.getRecordsFromZero();
            Set<Integer> slots = new java.util.HashSet<>();
            for (int protocol : protocols) slots.add(MtkNr.INSTANCE.slotOf(protocol, fromZero));
            // Only the messages the app knows are in the lines: a 3 among them tells how all are numbered.
            if (engineering.contains(3) && !fromZero) stacks.heard(3, false, null);
            Integer from = stacks.getFirst();
            for (int stack : engineering) if (stack != 0) slots.add(from != null ? stack - from : MtkNr.INSTANCE.slotOf(stack, fromZero));
            slots.removeIf(slot -> slot != 0 && slot != 1);
            onlySim = slots.size() == 1 ? slots.iterator().next() + 1 : 0;
        }

        void read(Path lines, Progress progress, double from, double to) throws IOException, org.json.JSONException {
            stacks(lines);
            if (log != null) {
                for (QcLogRaw sip : log.sips()) {
                    if (sip.getAt() >= first - 60_000L && sip.getAt() <= last + 60_000L) {
                        timeline.signal(sip);
                    }
                }
                log.lines(timeline, first, last);
            }
            long size = Math.max(1, Files.size(lines)), read = 0;
            try (BufferedReader in = Files.newBufferedReader(lines, StandardCharsets.UTF_8)) {
                for (String line; (line = in.readLine()) != null; ) {
                    read += line.length() + 1;
                    progress.at(from + (to - from) * Math.min(1, read / (double) size));
                    try {
                        if (line.startsWith("O ")) signalling(new JSONObject(line.substring(2)));
                        else if (line.startsWith("C ")) events(new JSONObject(line.substring(2)));
                        else if (line.startsWith("R ")) {
                            int space = line.indexOf(' ', 2);
                            long at = Long.parseLong(line.substring(2, space));
                            round(at, Items.of(line, space + 1, Integer.MAX_VALUE));
                            timeline.settle(at);
                        }
                    } catch (Exception bad) {
                        // a line the helper cut short (a reply past its buffer): the next round asks again
                    }
                }
            }
        }

        /**
         * 1 or 2: the SIM a message of [family] from [module] speaks for, without the layout's list: SIM 2's module is the one
         * right after SIM 1's, as MediatekSource.simOfFamily reads it.
         */
        int simOfFamily(String family, int module) {
            if (onlySim != 0) return onlySim;
            java.util.Set<Integer> seen = familyModules.computeIfAbsent(family, k -> new java.util.HashSet<>());
            seen.add(module);
            return seen.contains(module - 1) ? 2 : 1;
        }

        /** agentSignalling: the messages over the air since the last round. */
        void signalling(JSONObject reply) throws org.json.JSONException {
            JSONArray messages = reply.optJSONArray("msgs");
            if (messages == null) return;
            long now = lastAt;
            lately.entrySet().removeIf(e -> now - e.getValue() > DUPLICATE_MS);
            for (int i = 0; i < messages.length(); i++) {
                JSONObject item = messages.optJSONObject(i);
                if (item == null) continue;
                int channel = item.optInt("ch");
                Integer id = MtkSignal.INSTANCE.channel(channel, null);
                if (id == null) continue;
                byte[] pdu;
                byte[] before;
                try {
                    pdu = QualcommRaw.hex(item.optString("hex"));
                    before = QualcommRaw.hex(item.optString("pre"));
                } catch (RuntimeException bad) {
                    continue;
                }
                if (pdu.length == 0) continue;
                byte[] payload = MtkSignal.INSTANCE.otaPayload(id, before, pdu);
                L3Message told = MtkSignal.INSTANCE.log(new QcLogRaw(0, 0, 1, MtkSignal.OTA, payload));
                if (told == null) continue;
                int sim = simOfFamily("OTA " + id / 100, item.optInt("mod"));
                long t = item.optLong("t");
                if (told.getLayer() == L3Layer.LTE_RRC && LEG_ENDS.contains(told.getName())) legEnded.merge(sim, t, Math::max);
                if (told.getLayer() == L3Layer.NR_RRC && "PCCH".equals(told.getChannel())) nrPagingTraced = true;
                if (MtkSignal.INSTANCE.plainNas(payload)) plainNasSeen = true;
                if (plainNasSeen && MtkSignal.INSTANCE.ciphered(payload)) continue;
                if (MtkSignal.INSTANCE.broadcast(payload)) {
                    int key = Arrays.hashCode(payload);
                    if (lately.containsKey(key)) continue;
                    lately.put(key, t);
                }
                timeline.signal(new QcLogRaw(item.optLong("n"), t, sim, MtkSignal.OTA, payload));
            }
        }

        MtkCall call(int sim) {
            return calls.computeIfAbsent(sim, k -> new MtkCall());
        }

        List<Integer> engineeringSims(byte[] record) {
            return stacks.sims(MtkStacks.Companion.of(record), stacks.getRecordsFromZero());
        }

        /** agentEvents: the records that count one by one. */
        void events(JSONObject reply) throws org.json.JSONException {
            JSONArray messages = reply.optJSONArray("msgs");
            if (messages == null) return;
            for (int i = 0; i < messages.length(); i++) {
                JSONObject item = messages.optJSONObject(i);
                if (item == null) continue;
                byte[] bytes;
                try {
                    bytes = QualcommRaw.hex(item.optString("hex"));
                } catch (RuntimeException bad) {
                    continue;
                }
                if (bytes.length == 0) continue;
                if (bytes[0] == 0x13) {
                    MtkLayout.Message msg = MtkEmFallback.INSTANCE.resolveAgent(bytes);
                    if (msg != null && MtkSignal.SIP_MESSAGE.equals(msg.getName())) {
                        kotlin.Pair<Integer, byte[]> sip = MtkSignal.INSTANCE.sipMessage(msg, bytes);
                        if (sip != null) {
                            wholeSip = true;
                            timeline.signal(new QcLogRaw(item.optLong("n"), item.optLong("t"), sip.getFirst(), MtkSignal.SIP, sip.getSecond()));
                        }
                    }
                    continue;
                }
                MtkNr.Record record = MtkNr.INSTANCE.record(0, bytes);
                if (record == null) continue;
                int sim = MtkNr.INSTANCE.slotOf(record.getProtocol(), stacks.getRecordsFromZero()) == 1 ? 2 : 1;
                long t = item.optLong("t");
                if (MtkNr.Heard.Companion.getCODES().contains(record.getCode())) {
                    heard.computeIfAbsent(sim, k -> new MtkNr.Heard()).on(record.getCode(), record.getBody(), t, record.getTimeMs());
                    continue;
                }
                if (MtkCall.Companion.getCODES().contains(record.getCode())) {
                    call(sim).on(record.getCode(), record.getBody(), t);
                    continue;
                }
                if (record.getCode() == MtkIcdLayouts.NR_PAGING) {
                    if (!nrPagingTraced) timeline.signal(new QcLogRaw(item.optLong("n"), t, sim, MtkSignal.NR_PAGING, record.getBody()));
                    continue;
                }
                if (record.getCode() == MtkSignal.SIP_RECORD) {
                    if (!wholeSip) {
                        byte[] sip = MtkSignal.INSTANCE.sipPayload(record.getBody());
                        if (sip != null) timeline.signal(new QcLogRaw(item.optLong("n"), t, sim, MtkSignal.SIP, sip));
                    }
                    continue;
                }
                for (kotlin.Pair<Integer, JSONObject> step : accesses.computeIfAbsent(sim, k -> new MtkAccess()).on(record.getCode(), record.getBody())) {
                    timeline.signal(rachLog(sim, t, step.getFirst(), step.getSecond()));
                }
            }
            for (MtkCall call : calls.values()) call.counted(List.of(), lastAt);
        }

        QcLogRaw rachLog(int sim, long at, int code, JSONObject json) throws org.json.JSONException {
            if (code == MtkRach.CODE_MSG2 && json.has("ta")) lastAnswer.put(sim, json.getInt("ta"));
            if (code == MtkRach.CODE_NR_TRY && json.optInt("result", -1) == 0 && json.has("ta")) {
                nrAdvance.put(sim, new kotlin.Pair<>(json.has("pci") ? json.getInt("pci") : null, json.getInt("ta")));
            }
            if (code == MtkRach.CODE_END && json.has("ta")) lastAnswer.put(sim, json.getInt("ta"));
            if (code == MtkRach.CODE_END && json.optInt("result", -1) == 0 && json.has("earfcn") && json.has("pci")) {
                Integer ta = lastAnswer.get(sim);
                if (ta != null) timingAdvance.put(sim, new kotlin.Triple<>(json.getInt("earfcn"), json.getInt("pci"), ta));
            }
            return new QcLogRaw(rachNumber++, at, sim, code, json.toString().getBytes(StandardCharsets.UTF_8));
        }

        /** agentRound: the cells and carriers of the last records, a SIM for each protocol stack they name. */
        void round(long at, Items items) throws org.json.JSONException {
            lastAt = at;
            List<MtkNr.Record> records = new ArrayList<>();
            Map<Integer, Map<String, kotlin.Pair<MtkLayout.Message, byte[]>>> em = new HashMap<>();
            Map<Integer, Long> selectedAt = new HashMap<>();
            while (items.next()) {
                byte[] bytes = items.bytes();
                if (bytes.length == 0) continue;
                if (bytes[0] == 0x13) {
                    MtkLayout.Message msg = MtkEmFallback.INSTANCE.resolveAgent(bytes);
                    if (msg == null) continue;
                    String name = msg.getName();
                    if (MtkPlaces.MESSAGE.equals(name)) {
                        int stack = MtkStacks.Companion.of(bytes);
                        if (!stacks.getRecordsFromZero()) stacks.heard(stack, true, null);
                        places.on(msg, bytes, engineeringSims(bytes), stack);
                        continue;
                    }
                    if (MtkCall.SPEECH.equals(name)) {
                        for (int sim : engineeringSims(bytes)) call(sim).speech(msg, bytes);
                        continue;
                    }
                    boolean isGsm = MtkGsm.INSTANCE.getMESSAGES().contains(name);
                    boolean isWcdma = MtkWcdma.INSTANCE.getMESSAGES().contains(name);
                    if (!isGsm && !isWcdma) continue;
                    long fresh = MtkGsm.RADIO_LINK.equals(name) ? 120_000L
                            : MtkGsm.LAI.equals(name) || MtkGsm.CELL_SELECT.equals(name) ? Long.MAX_VALUE
                            : isWcdma ? MtkWcdma.INSTANCE.freshMs(name) : 5_000L;
                    if (items.age() <= fresh) {
                        for (int sim : engineeringSims(bytes)) {
                            em.computeIfAbsent(sim, k -> new HashMap<>()).put(name, new kotlin.Pair<>(msg, bytes));
                            if (MtkGsm.CELL_SELECT.equals(name)) selectedAt.put(sim, at - items.age());
                        }
                    }
                    continue;
                }
                MtkNr.Record record = MtkNr.INSTANCE.record(items.age(), bytes);
                if (record != null) records.add(record);
            }
            for (Map.Entry<Integer, Long> e : selectedAt.entrySet()) {
                selections.computeIfAbsent(e.getKey(), k -> new MtkGsm.Selected()).check(em.get(e.getKey()), e.getValue());
            }
            TreeSet<Integer> slots = new TreeSet<>();
            for (MtkNr.Record r : records) {
                int slot = MtkNr.INSTANCE.slotOf(r.getProtocol(), stacks.getRecordsFromZero());
                if (slot == 0 || slot == 1) slots.add(slot);
            }
            for (int sim : em.keySet()) if (sim == 1 || sim == 2) slots.add(sim - 1);
            if (slots.isEmpty()) return;
            List<SimRadio> base = new ArrayList<>();
            for (int slot : slots) base.add(new SimRadio(slot + 1, slot, log != null ? log.carrierAt(slot, at) : "", NetworkMode.NONE, List.of(), null, false, null, null, null));
            Reading.Cells reading = new Reading.Cells(new RadioSnapshot(SourceKind.MEDIATEK, at, base), null, null, Map.of());
            Reading.Cells cells = MediatekSource.Companion.withRecords$app(reading, records, nrAdvance, timingAdvance, heard, stacks.getRecordsFromZero(),
                    Map.of(), calls, at, measurings, legEnded, identities);
            cells = MediatekSource.Companion.seedLegacy$app(cells, em);
            cells = MediatekSource.Companion.withGsm$app(cells, em, calls, at);
            cells = MediatekSource.Companion.withWcdma$app(cells, em, calls, at);
            // A SIM the records named but gave no cell to is no SIM of the log.
            List<SimRadio> sims = new ArrayList<>();
            for (SimRadio sim : cells.getSnapshot().getSims()) {
                if (!sim.getCells().isEmpty() && (sim.getPrimary() == null || sim.getPrimary().getArfcn() != null || sim.getPrimary().getPci() != null)) {
                    sims.add(places.fill(log != null ? FieldLog.enrich(sim, log, at) : sim));
                }
            }
            if (sims.isEmpty()) return;
            Map<Integer, String> stats = new HashMap<>();
            for (Map.Entry<Integer, String> e : cells.getStats().entrySet()) {
                for (SimRadio sim : sims) if (sim.getSlot() == e.getKey()) stats.put(e.getKey(), e.getValue());
            }
            timeline.reading(new Reading.Cells(new RadioSnapshot(SourceKind.MEDIATEK, at, sims), cells.getRaw(), cells.getSdm(), stats));
            withCells++;
        }
    }
}
