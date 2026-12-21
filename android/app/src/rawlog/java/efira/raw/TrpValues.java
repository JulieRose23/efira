package efira.raw;

import com.efira.app.modem.ModemProcessor;
import com.efira.app.modem.Reading;
import com.efira.app.modem.asn1.AsnNode;
import com.efira.app.modem.asn1.MessageDecoder;
import com.efira.app.modem.log.LogMeta;
import com.efira.app.modem.log.ModemSession;
import com.efira.app.modem.log.RecordedReading;
import com.efira.app.modem.mtk.MtkSignal;
import com.efira.app.modem.qc.L3Message;
import com.efira.app.modem.qc.QcLogRaw;
import com.efira.app.modem.sec.SdmState;
import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the recorder of a .trp decoded of a phone, for a log written without the modem's own packets: the phone's folder has
 * no channels, only trp/providers/spN/cdf/. Where the packets are there, they are read ({@link Trp}) and this is not:
 * decoded values are one recorder's reading of them.
 *
 * <pre>
 *   declarations.cdf   the elements: name, first id, a type naming the enum's table; an array [n] takes n ids in a row,
 *                      nested ones the outer index first
 *   lookuptables.cdf   the enums' tables: a value's name
 *   data.cdf           the values, by time: only when one changes or stops holding (an id without a value)
 * </pre>
 *
 * <p>Each file: 8 bytes, then one zlib stream (often not closed) of protobuf messages, each after its length (a varint).
 * A value: the element's id (1), then one of: an enum (6, zigzag), an unsigned (8) or signed (9) integer, a float (10) or a
 * double (11), text (12), bytes (13), or, for an event, its parameters in the same form (15).
 *
 * <p>Read are the elements below alone — the phone's cells, levels, scheduling, rates and layer-3 messages —, so no
 * identity of the phone or its owner is ever looked at. The messages come whole (their bytes): the app decodes them as any
 * modem's, and the events, the sessions and what the cells broadcast follow from them.
 */
final class TrpValues {
    private static final String FOLDER = "trp/providers/", CDF = "/cdf/";
    private static final Pattern PROVIDER = Pattern.compile("trp/providers/([^/]+)/cdf/data\\.cdf", Pattern.CASE_INSENSITIVE);

    /** The phones [zip] holds decoded values of, by their folder. */
    static List<String> providers(ZipFile zip) {
        List<String> found = new ArrayList<>();
        for (var entries = zip.entries(); entries.hasMoreElements(); ) {
            ZipEntry entry = entries.nextElement();
            Matcher m = PROVIDER.matcher(entry.getName());
            // Nothing decoded: the 8 bytes and an empty stream.
            if (m.matches() && !(entry.getSize() >= 0 && entry.getSize() <= 64)) found.add(m.group(1));
        }
        return found;
    }

    // ── The elements read ─────────────────────────────────────────────────

    private static final String LTE = "Radio.Lte.ServingCell.", NR = "Radio.Nr.ServingCell.";
    private static final String LTE_NEAR = "Radio.Lte.Neighbor.", NR_BEAM = "Radio.Nr.StrongestSsbBeam.", NR_NEAR = "Radio.Intersystem.NrNeighbor.";
    private static final int LTE_CELLS = 8, NR_CELLS = 16;

    private static final List<String> WANTED = new ArrayList<>();

    private static void want(String group, String... names) {
        for (String name : names) WANTED.add(group + name);
    }

    static {
        want("Radio.", "ServingSystem.Mcc", "ServingSystem.Mnc", "ServingSystem.NetworkOperator", "Lte.ServingSystem.Tac", "Lte.ServingSystem.RrcState");
        want(LTE, "CellType", "Pci", "Downlink.Earfcn", "Uplink.Earfcn", "Band", "Downlink.Bandwidth", "CellIdentity.Complete", "Rsrp", "Rsrq", "Rssi", "RsSinr",
                "RxAntenna.Rsrp", "RxAntenna.Rsrq", "RxAntenna.Cinr", "Downlink.Pathloss", "TransmissionMode", "eNodeBAntennaCount", "UeAntennaCount",
                "CqiCodeword0Average", "Stream.Cqi", "RankIndication", "Pmi", "Rank1.Count", "Rank2.Count", "Rank3.Count", "Rank4.Count",
                "Pdsch.Throughput", "Pdsch.NumberOfResourceBlocks", "Pdsch.ResourceBlockAllocationCount", "Pdsch.TtiAllocationCount", "Pdsch.NumberOfLayers",
                "Pdsch.Bler", "Pdsch.Stream.Mcs", "Pdsch.Stream.Modulation",
                "Pdsch.Stream.Modulation.DistributionCountCurrent", "Pusch.Throughput", "Pusch.NumberOfResourceBlocks", "Pusch.Mcs", "Pusch.Modulation",
                "Pusch.BlockErrorRate", "Pusch.TxPower", "Pucch.TxPower");
        want(NR, "CellType", "CellGroup", "Pci", "Downlink.NrArfcn", "Downlink.BwpCenterNrArfcn", "Downlink.BwpBandwidth", "Downlink.BwpId", "Band", "Downlink.Bandwidth",
                "Downlink.BwpSubCarrierSpacing", "Uplink.NrArfcn", "SsRsrp", "SsRsrq", "SsSinr", "Rssi", "RxAntenna.Rsrp", "RxAntenna.Sinr", "RxAntenna.Rssi",
                "SsbBeam.Serving.BeamIndex", "Cri.Cqi", "Pdsch.RankIndicator", "Pdsch.NumberOfLayers", "Pdsch.Throughput", "Pdsch.AverageResourceBlocksPerAllocatedSlot",
                "Pdsch.Bler", "Pdsch.Codeword.Mcs", "Pdsch.Codeword.Modulation", "Pdsch.Codeword.Modulation.DistributionCountCurrent", "Mac.Downlink.Throughput",
                "Pusch.Throughput", "Pusch.AverageResourceBlocksPerAllocatedSlot", "Pusch.Mcs", "Pusch.Modulation",
                "Pusch.NumberOfLayers", "Pusch.TxPower", "Pucch.TxPower", "Srs.TxPower", "Mac.Uplink.Throughput", "Mac.Uplink.BlerInitial",
                "Pusch.Modulation.DistributionCountCurrent");
        want(LTE_NEAR, "Earfcn", "Pci", "Rsrp", "Rsrq", "Rssi");
        want(NR_BEAM, "Type", "NrArfcn", "Pci", "BeamIndex", "Rsrp", "Rsrq", "Snr");
        want(NR_NEAR, "NrArfcn", "Pci", "BestBeamIndex", "SsRsrp", "SsRsrq", "SsSinr");
        want("Radio.", "Nr.Downlink.MacThroughputTotal", "Nr.Uplink.MacThroughputTotal", "Nr.Rlc.Downlink.ThroughputTotal", "Nr.Rlc.Uplink.ThroughputTotal",
                "Lte.Rlc.Downlink.ThroughputTotal", "Lte.Rlc.Uplink.ThroughputTotal", "Common.Mrdc.Pdcp.Downlink.ThroughputTotal",
                "Common.Mrdc.Pdcp.Uplink.ThroughputTotal", "Lte.ServingCellTotal.Mac.Downlink.Throughput", "Lte.ServingCellTotal.Mac.Uplink.Throughput",
                "Lte.ServingCellTotal.Pdsch.Throughput");
    }

    private static final String MESSAGE = "Message.3Gpp.Layer3Message";
    private static final String LTE_MAC = "Radio.Lte.ServingCellTotal.Mac.";

    /** An element's place in the state: where its first value is, and its array's sizes (none for a single value). */
    private record Place(int at, int[] sizes) {
        int count() {
            int n = 1;
            for (int s : sizes) n *= s;
            return n;
        }
    }

    // ── The conversion ────────────────────────────────────────────────────

    /** Readings are taken of the state once a second, as the app takes a modem's. */
    private static final long EVERY_MS = 1_000;
    /** The values come nearly in order, half a second late at most. Held this long, they are put in order. */
    private static final long HOLD_MS = 5_000;
    /**
     * The recorder writes what the modem measured about a second after it: a new PCell 1.0–1.2 s after its handover's message.
     * The readings go back by it; the messages have their own time.
     */
    private static final long LATE_MS = 1_000;

    static Open.Result convert(Open.Options o, Inputs inputs, List<Places.Fix> fixes, Progress progress) throws Exception {
        Trp trp = inputs.trp;
        TrpValues values = new TrpValues(trp.zip(), trp.phone.provider());
        long[] span = values.span(trp.from, trp.to);
        if (span == null) throw new Open.Refused("nothing decoded in it");
        long first = span[0], last = span[1];
        // The recorder's clock runs in UTC; a message's own time is the phone's local time of day.
        LogMeta meta = new LogMeta(first, "", Open.device(o, "Phone", inputs), o.android, o.zone, null, null, o.baseband, null, null, Map.of(), false);
        MessageDecoder decoder = new MessageDecoder(Open::asset);
        ModemSession session = ModemSession.Companion.live(o.writing.toFile(), meta, new ModemProcessor(decoder, null), new SdmState());
        Timeline timeline = new Timeline(session, fixes, first - LATE_MS, last);
        int[] messages = new int[2];
        try (timeline) {
            values.read(trp.from, trp.to, timeline, decoder, trp.offsetMinutes(), messages, at -> progress.at(0.05 + 0.94 * Math.min(1, (at - first) / (double) Math.max(1, last - first))));
        }
        if (timeline.readings == 0) throw new Open.Refused("the phone had no cell in the log");
        Open.Result result = new Open.Result().from(timeline);
        result.info.put("values", true).put("unreadMessages", messages[1]).put("timeGuessed", false).put("timeFrom", "log")
                .put("lacks", new JSONArray(List.of("modem packets", "2G/3G cells", "places (add a .gpx)")));
        return result;
    }

    private final ZipFile zip;
    private final String folder;
    /** By id: the place in [state] of each value read; the message's id and its parameters'. */
    private final Map<Integer, Integer> places = new HashMap<>();
    private final Map<String, Place> elements = new HashMap<>();
    private final Map<Integer, String> enumOf = new HashMap<>();
    private final Map<String, Map<Long, String>> tables = new HashMap<>();
    private final Map<Integer, String> parameters = new HashMap<>();
    private final Map<Integer, String> parameterEnums = new HashMap<>();
    private int message = -1;
    /** Every value now: a Double, a String, or null while the recorder has none. */
    private Object[] state = new Object[0];
    /** The last value of each that was not null, and when it was written. */
    private Object[] told = new Object[0];
    private long[] toldAt = new long[0];
    /** The moment a reading is taken of. */
    private long now;

    private TrpValues(ZipFile zip, String provider) throws IOException, Open.Refused {
        this.zip = zip;
        this.folder = FOLDER + provider + CDF;
        tables();
        declarations();
        if (elements.isEmpty() && message < 0) throw new Open.Refused("this .trp's decoded values are of a kind not read");
    }

    private void tables() throws IOException {
        for (Messages m = open("lookuptables.cdf"); m != null && m.next(); ) {
            String name = null;
            Map<Long, String> table = new HashMap<>();
            for (Field f = m.first(); f.next(); ) {
                if (f.number == 1 && f.wire == 2) name = f.text();
                else if (f.number == 2 && f.wire == 2) {
                    String label = null;
                    long value = 0;
                    for (Field g = f.inside(); g.next(); ) {
                        if (g.number == 1 && g.wire == 2) label = g.text();
                        else if (g.number == 2 && g.wire == 0) value = g.value;
                    }
                    if (label != null) table.put(value, label);
                }
            }
            if (name != null) tables.put(name, table);
        }
    }

    private void declarations() throws IOException {
        int at = 0;
        for (Messages m = open("declarations.cdf"); m != null && m.next(); ) {
            String name = null, table = null;
            int id = -1;
            byte[] parameters = null;
            for (Field f = m.first(); f.next(); ) {
                if (f.number == 1 && f.wire == 2) name = f.text();
                else if (f.number == 2 && f.wire == 0) id = (int) f.value;
                else if (f.number == 5 && f.wire == 2) table = enumName(f.inside());
                else if (f.number == 6 && f.wire == 2) parameters = f.copy();
            }
            if (name == null || id < 0) continue;
            if (name.equals(MESSAGE) && parameters != null) {
                message = id;
                messageParameters(parameters);
                continue;
            }
            String bare = name.replaceAll("\\[\\d+\\]", "");
            if (!WANTED.contains(bare) || elements.containsKey(bare)) continue;
            List<Integer> sizes = new ArrayList<>();
            for (Matcher s = SIZE.matcher(name); s.find(); ) sizes.add(Integer.parseInt(s.group(1)));
            Place place = new Place(at, sizes.stream().mapToInt(Integer::intValue).toArray());
            int count = place.count();
            if (count <= 0 || count > 1 << 16) continue;
            elements.put(bare, place);
            for (int k = 0; k < count; k++) {
                places.put(id + k, at + k);
                if (table != null) enumOf.put(id + k, table);
            }
            at += count;
        }
        state = new Object[at];
        told = new Object[at];
        toldAt = new long[at];
        Arrays.fill(toldAt, Long.MIN_VALUE / 2);
    }

    private static final Pattern SIZE = Pattern.compile("\\[(\\d+)\\]");

    private static String enumName(Field type) {
        while (type.next()) if (type.number == 6 && type.wire == 2) return type.text();
        return null;
    }

    /** The message event's own values: [1: [1: [1 name, 2 id, 5 type]]]. */
    private void messageParameters(byte[] body) {
        for (Field a = new Field(body, 0, body.length); a.next(); ) {
            if (a.wire != 2) continue;
            for (Field b = a.inside(); b.next(); ) {
                if (b.wire != 2) continue;
                String name = null, table = null;
                int id = -1;
                for (Field c = b.inside(); c.next(); ) {
                    if (c.number == 1 && c.wire == 2) name = c.text();
                    else if (c.number == 2 && c.wire == 0) id = (int) c.value;
                    else if (c.number == 5 && c.wire == 2) table = enumName(c.inside());
                }
                if (name == null || id < 0) continue;
                parameters.put(id, name.substring(name.lastIndexOf('.') + 1));
                if (table != null) parameterEnums.put(id, table);
            }
        }
    }

    // ── Reading the values ────────────────────────────────────────────────

    /** One moment of data.cdf within the recording: its time and the message, kept until its turn. */
    private record Moment(long at, long n, byte[] body) {
    }

    /**
     * Whether the recorder counts the bytes of LTE's MAC, which it does for a modem that reports each block (Qualcomm). What
     * some elements mean depends on it.
     */
    private boolean blockByBlock;

    /** When the values begin and end (ms since 1970) within [from]…[to]; null without any. Settles [blockByBlock] too. */
    private long[] span(long from, long to) throws IOException {
        long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
        int mac = place(LTE_MAC + "Downlink.Throughput");
        for (Messages m = open("data.cdf"); m != null && m.next(); ) {
            long at = time(m.first());
            if (at < from || at > to) continue;
            first = Math.min(first, at);
            last = Math.max(last, at);
            for (Field f = m.first(); mac >= 0 && !blockByBlock && f.next(); ) {
                if (f.number != 3 || f.wire != 2) continue;
                Field v = f.inside();
                if (v.next() && v.number == 1 && places.getOrDefault((int) v.value, -1) == mac && v.next()) blockByBlock = true;
            }
        }
        return first == Long.MAX_VALUE ? null : new long[]{first, last};
    }

    interface Moments {
        void at(long ms);
    }

    private void read(long from, long to, Timeline timeline, MessageDecoder decoder, Integer offset, int[] messages, Moments progress) throws Exception {
        PriorityQueue<Moment> held = new PriorityQueue<>((a, b) -> a.at != b.at ? Long.compare(a.at, b.at) : Long.compare(a.n, b.n));
        Messages m = open("data.cdf");
        long newest = Long.MIN_VALUE, count = 0, next = Long.MIN_VALUE;
        Plmn plmn = new Plmn(decoder);
        while (true) {
            boolean more = m != null && m.next();
            if (more) {
                long at = time(m.first());
                if (at < from || at > to) continue;
                held.add(new Moment(at, count++, m.copy()));
                newest = Math.max(newest, at);
                progress.at(at);
            }
            while (!held.isEmpty() && (!more || held.peek().at <= newest - HOLD_MS)) {
                Moment moment = held.poll();
                if (next == Long.MIN_VALUE) next = (moment.at / EVERY_MS + 1) * EVERY_MS;
                // The seconds before this moment stand on what came before it.
                while (next <= moment.at) {
                    take(next, timeline, plmn);
                    next += EVERY_MS;
                    timeline.settle(next);
                }
                apply(moment, timeline, offset, messages, plmn);
            }
            if (!more) break;
        }
        if (next != Long.MIN_VALUE) take(next, timeline, plmn);
    }

    private static long time(Field f) {
        while (f.next()) {
            if (f.number != 1 || f.wire != 2) continue;
            long seconds = 0, nanos = 0;
            for (Field t = f.inside(); t.next(); ) {
                if (t.number == 1) seconds = t.value;
                else if (t.number == 2) nanos = t.value;
            }
            return seconds * 1000 + nanos / 1_000_000;
        }
        return Long.MIN_VALUE;
    }

    private void apply(Moment moment, Timeline timeline, Integer offset, int[] messages, Plmn plmn) throws Exception {
        for (Field f = new Field(moment.body, 0, moment.body.length); f.next(); ) {
            if (f.number != 3 || f.wire != 2) continue;
            Field v = f.inside();
            if (!v.next() || v.number != 1 || v.wire != 0) continue;
            int id = (int) v.value;
            if (id == message) {
                if (v.next() && v.number == 15 && v.wire == 2) message(moment, v.inside(), timeline, offset, messages, plmn);
                continue;
            }
            Integer at = places.get(id);
            if (at == null) continue;
            Object value = v.next() ? value(v, enumOf.get(id)) : null;
            state[at] = value;
            if (value != null) {
                told[at] = value;
                toldAt[at] = moment.at;
            }
        }
    }

    private Object value(Field v, String table) {
        return switch (v.number) {
            case 6 -> {
                long code = v.value >>> 1 ^ -(v.value & 1);
                Map<Long, String> names = table == null ? null : tables.get(table);
                String name = names == null ? null : names.get(code);
                yield name != null ? name : (Object) (double) code;
            }
            case 8, 9 -> (double) v.value;
            case 10 -> v.wire == 5 ? (double) Float.intBitsToFloat((int) v.value) : null;
            case 11 -> v.wire == 1 ? Double.longBitsToDouble(v.value) : null;
            case 12 -> v.wire == 2 ? v.text() : null;
            default -> null;
        };
    }

    // ── A layer-3 message ─────────────────────────────────────────────────

    private void message(Moment moment, Field parameters, Timeline timeline, Integer offset, int[] messages, Plmn plmn) throws Exception {
        String protocol = null, channel = null, name = null;
        long ofDay = -1;
        byte[] bytes = null;
        while (parameters.next()) {
            if (parameters.number != 1 || parameters.wire != 2) continue;
            Field p = parameters.inside();
            if (!p.next() || p.number != 1 || p.wire != 0) continue;
            String told = this.parameters.get((int) p.value);
            String table = parameterEnums.get((int) p.value);
            if (told == null || !p.next()) continue;
            switch (told) {
                case "Protocol" -> protocol = value(p, table) instanceof String s ? s : null;
                case "ChannelType" -> channel = value(p, table) instanceof String s ? s : null;
                case "MessageIdentity" -> name = value(p, table) instanceof String s ? s : null;
                case "DeviceTime" -> ofDay = p.wire == 0 ? p.value : -1;
                case "Payload" -> bytes = p.number == 13 && p.wire == 2 ? p.copy() : null;
                default -> {
                }
            }
        }
        if (bytes == null || bytes.length == 0) return;
        int id = channel(protocol, channel, name, bytes);
        if (id < 0) {
            messages[1]++;
            return;
        }
        long at = clock(moment.at, ofDay, offset);
        QcLogRaw log = new QcLogRaw(++messages[0], at, slot() + 1, MtkSignal.OTA, MtkSignal.INSTANCE.otaPayload(id, new byte[0], bytes));
        plmn.heard(log);
        timeline.signal(log);
    }

    /**
     * The phone's own time of the message, from its time of day ([ofDay], ms) and the recording's UTC offset; the
     * recorder's [at] where they are more than a minute apart.
     */
    private static long clock(long at, long ofDay, Integer offset) {
        if (ofDay < 0 || ofDay >= 86_400_000L || offset == null) return at;
        long utc = Math.floorMod(ofDay - offset * 60_000L, 86_400_000L);
        long day = Math.floorDiv(at, 86_400_000L) * 86_400_000L;
        long best = at;
        long near = 60_001;
        for (long d = day - 86_400_000L; d <= day + 86_400_000L; d += 86_400_000L) {
            long apart = Math.abs(d + utc - at);
            if (apart < near) {
                near = apart;
                best = d + utc;
            }
        }
        return best;
    }

    /**
     * The app's channel number of a message ({@link MtkSignal}); −1 for one it does not decode. A cell's system
     * information blocks the recorder also gives one by one are in the System Information message they came in.
     */
    private static int channel(String protocol, String channel, String name, byte[] bytes) {
        if (protocol == null) return -1;
        int first = bytes[0] & 0xFF;
        return switch (protocol) {
            case "EpsRrc" -> name != null && BLOCK.matcher(name).matches() ? -1 : EPS_RRC.getOrDefault(channel == null ? "" : channel, -1);
            case "NrRrc" -> name != null && NR_BLOCK.matcher(name).matches() ? -1 : NR_RRC.getOrDefault(channel == null ? "" : channel, -1);
            // Protected, or plain (security header type 0): TS 24.301 §9.3.1, TS 24.501 §9.3.
            case "EpsMm", "EpsSm" -> first >> 4 == 0 || (first & 0x0F) == 2 ? 801 : 800;
            case "Mm5G", "Sm5G" -> first == 0x2E ? 803 : bytes.length > 1 && (bytes[1] & 0x0F) == 0 ? 804 : 802;
            case "Rrc" -> UMTS_RRC.getOrDefault(channel == null ? "" : channel, -1);
            // 2G and 3G NAS, from its protocol discriminator on.
            case "Mm", "Cc", "Gmm", "Sm", "Ss", "Sms" -> 400;
            default -> -1;
        };
    }

    private static final Pattern BLOCK = Pattern.compile("EpsSystemInformationBlock\\d+");
    private static final Pattern NR_BLOCK = Pattern.compile("NrSib([2-9]|\\d\\d)[A-Za-z]*");
    private static final Map<String, Integer> EPS_RRC = Map.of("BcchBch", 700, "BcchSch", 701, "CcchDl", 702, "DcchDl", 703, "Pcch", 704, "CcchUl", 705, "DcchUl", 706, "Mcch", 707);
    private static final Map<String, Integer> NR_RRC = Map.of("BcchBch", 1300, "BcchSch", 1310, "Pcch", 1311, "CcchDl", 1312, "CcchUl", 1313, "Ccch1Ul", 1314, "DcchDl", 1301, "DcchUl", 1302);
    private static final Map<String, Integer> UMTS_RRC = Map.of("BcchBch", 900, "BcchFach", 901, "CcchDl", 902, "DcchDl", 903, "Pcch", 907, "CcchUl", 908, "DcchUl", 909);

    /**
     * How many digits a network's MNC has, as the cells' SIB1 writes it: the recorder gives it as a number (1 for 01 and
     * for 001).
     */
    private static final class Plmn {
        private final MessageDecoder decoder;
        private final Map<String, Integer> digits = new HashMap<>();

        Plmn(MessageDecoder decoder) {
            this.decoder = decoder;
        }

        void heard(QcLogRaw log) {
            int id = log.getPayload()[1] & 0xFF | (log.getPayload()[2] & 0xFF) << 8;
            if (id != 701 && id != 1310) return;
            try {
                L3Message message = MtkSignal.INSTANCE.log(log);
                AsnNode tree = message == null ? null : decoder.decode(message);
                if (tree != null) networks(tree);
            } catch (Exception unread) {
                // A message that does not decode names no network.
            }
        }

        private void networks(AsnNode node) {
            if (node.getName().equals("plmn-Identity") || node.getName().equals("PLMN-Identity")) {
                String mcc = null, mnc = null;
                for (AsnNode part : node.getChildren()) {
                    if (part.getName().equals("mcc")) mcc = digits(part);
                    if (part.getName().equals("mnc")) mnc = digits(part);
                }
                if (mcc != null && mnc != null) digits.put(mcc + "/" + Integer.parseInt(mnc), mnc.length());
                else if (mnc != null) digits.put("*/" + Integer.parseInt(mnc), mnc.length());
            }
            for (AsnNode child : node.getChildren()) networks(child);
        }

        /** The digits of a SEQUENCE OF MCC-MNC-Digit, or of a text of them. */
        private static String digits(AsnNode node) {
            StringBuilder out = new StringBuilder();
            if (node.getValue() != null) for (char c : node.getValue().toCharArray()) if (Character.isDigit(c)) out.append(c);
            if (out.length() == 0) {
                for (AsnNode child : node.getChildren()) {
                    if (child.getValue() == null) return null;
                    String v = child.getValue().trim();
                    if (v.matches("\\d")) out.append(v);
                }
            }
            return out.length() == 0 || out.length() > 3 ? null : out.toString();
        }

        /** [mnc] as text: as SIB1 writes it, else two digits (three past 99). */
        String text(int mcc, int mnc) {
            Integer n = digits.get(String.format(Locale.ROOT, "%03d", mcc) + "/" + mnc);
            if (n == null) n = digits.get("*/" + mnc);
            return String.format(Locale.ROOT, "%0" + (n != null ? n : mnc > 99 ? 3 : 2) + "d", mnc);
        }
    }

    // ── A reading of the state ────────────────────────────────────────────

    /** The SIM the recorder follows, by slot. Where it says nothing of it, the first. */
    private int slot() {
        return 0;
    }

    private void take(long at, Timeline timeline, Plmn plmn) throws Exception {
        now = at;
        String told = sim(plmn);
        Reading.Cells reading = told == null ? null : RecordedReading.INSTANCE.of(at - LATE_MS, told);
        if (reading != null) timeline.reading(reading);
    }

    /** The SIM now, as {@link RecordedReading} takes it; null where the recorder has no cell for it. */
    private String sim(Plmn plmn) throws JSONException {
        JSONArray cells = new JSONArray(), lte = new JSONArray(), nr = new JSONArray();
        String operator = text("Radio.ServingSystem.NetworkOperator");
        double mcc = number("Radio.ServingSystem.Mcc"), mnc = number("Radio.ServingSystem.Mnc");
        JSONObject network = new JSONObject();
        if (mcc >= 100 && mcc <= 999 && mnc >= 0 && mnc <= 999) network.put("mcc", String.format(Locale.ROOT, "%03d", (int) mcc)).put("mnc", plmn.text((int) mcc, (int) mnc));
        boolean leg = false, standalone = false, aggregated = false;
        for (int k = 0; k < LTE_CELLS; k++) {
            double pci = number(LTE + "Pci", k), earfcn = number(LTE + "Downlink.Earfcn", k);
            if (!(pci >= 0 && pci <= 503) || !(earfcn >= 0)) continue;
            String type = text(LTE + "CellType", k);
            boolean primary = type == null ? k == 0 : type.equals("ServingCell") || type.equals("ServingPrimaryCell");
            // An SCell is measured every second while it is configured; the recorder may list it for half a minute after that.
            if (!primary && level(fresh(LTE + "Rsrp", k)) == null) continue;
            Integer band = digits(text(LTE + "Band", k));
            Double width = width(text(LTE + "Downlink.Bandwidth", k));
            JSONObject cell = new JSONObject().put("rat", "LTE").put("role", primary ? "PRIMARY" : "SECONDARY").put("pci", (int) pci).put("arfcn", (int) earfcn);
            if (primary) {
                for (String key : new String[]{"mcc", "mnc"}) if (network.has(key)) cell.put(key, network.get(key));
                put(cell, "tac", number("Radio.Lte.ServingSystem.Tac"));
                double id = number(LTE + "CellIdentity.Complete", k);
                if (id > 0 && id < 1L << 28) cell.put("id", (long) id);
            }
            if (band != null) cell.put("band", (int) band);
            if (width != null) cell.put("khz", (int) Math.round(width * 1000));
            // Whether an SCell is active the recorder does not say, only its data does.
            boolean active = primary || rate(LTE + "Pdsch.Throughput", k, LTE + "Pdsch.NumberOfResourceBlocks", LTE + "Pdsch.Bler") > 0;
            JSONObject carrier = new JSONObject().put("slot", primary ? 0 : k).put("earfcn", (long) earfcn).put("pci", (int) pci).put("state", active ? 2 : 1);
            if (!primary && active) aggregated = true;
            if (band != null) carrier.put("band", (int) band);
            if (width != null) carrier.put("bw", width);
            put(carrier, "ul_earfcn", number(LTE + "Uplink.Earfcn", k));
            Double rsrp = level(fresh(LTE + "Rsrp", k)), rsrq = level(fresh(LTE + "Rsrq", k)), rssi = level(fresh(LTE + "Rssi", k)), sinr = finite(fresh(LTE + "RsSinr", k));
            put(cell, "rsrp", rsrp);
            put(cell, "rsrq", rsrq);
            put(cell, "rssi", rssi);
            put(cell, "sinr", sinr);
            put(carrier, "rsrp", rsrp);
            put(carrier, "rsrq", rsrq);
            put(carrier, "sinr", sinr);
            antennas(carrier, "rsrp_rx", LTE + "RxAntenna.Rsrp", k, true);
            antennas(carrier, "rsrq_rx", LTE + "RxAntenna.Rsrq", k, false);
            antennas(carrier, "sinr_rx", LTE + "RxAntenna.Cinr", k, false);
            Integer mode = digits(text(LTE + "TransmissionMode", k));
            if (mode != null) carrier.put("tm", (int) mode);
            put(carrier, "tx", number(LTE + "eNodeBAntennaCount", k));
            put(carrier, "rx", number(LTE + "UeAntennaCount", k));
            put(carrier, "pathloss", fresh(LTE + "Downlink.Pathloss", k));
            // The averages count reports without the codeword as 0: the last one's CQI is read, codeword 0's average without it.
            Double cqi0 = cqi(fresh(LTE + "Stream.Cqi", k, 0), fresh(LTE + "CqiCodeword0Average", k));
            put(carrier, "cqi0", cqi0);
            put(carrier, "cqi1", cqi(fresh(LTE + "Stream.Cqi", k, 1), Double.NaN));
            if (primary) put(cell, "cqi", cqi0);
            double rank = fresh(LTE + "RankIndication", k);
            // The rank the phone reports stands for the one it gets data at, as with a modem that says no other.
            if (rank >= 1 && rank <= 4) carrier.put("ri", (int) rank).put("rank", (int) rank);
            put(carrier, "pmi", fresh(LTE + "Pmi", k));
            counts(carrier, "ranks", LTE, k, "Rank1.Count", "Rank2.Count", "Rank3.Count", "Rank4.Count");
            double down = rate(LTE + "Pdsch.Throughput", k, LTE + "Pdsch.NumberOfResourceBlocks", LTE + "Pdsch.Bler");
            carrier.put("tb", 0).put("mbps_sched", down > 0 ? down / 1000 : 0.0);
            if (down > 0) {
                put(carrier, "rbs", blocks(k));
                put(carrier, "bler", fresh(LTE + "Pdsch.Bler", k));
                double[] mcs = {fresh(LTE + "Pdsch.Stream.Mcs", k, 0), fresh(LTE + "Pdsch.Stream.Mcs", k, 1)};
                String[] modulations = {modulation(freshText(LTE + "Pdsch.Stream.Modulation", k, 0)), modulation(freshText(LTE + "Pdsch.Stream.Modulation", k, 1))};
                // A codeword's MCS 29…31 only repeats a block, its order the first one's.
                double sum = 0;
                int n = 0;
                JSONArray cw = new JSONArray(), cwMod = new JSONArray();
                for (int i = 0; i < 2; i++) {
                    boolean sent = mcs[i] >= 0 && mcs[i] <= 28;
                    cw.put(sent ? (Object) mcs[i] : JSONObject.NULL);
                    cwMod.put(modulations[i] != null ? modulations[i] : JSONObject.NULL);
                    if (sent) {
                        sum += mcs[i];
                        n++;
                    }
                }
                if (n > 0) carrier.put("mcs", sum / n);
                carrier.put("mcs_cw", cw).put("mod_cw", cwMod);
                double spatial = fresh(LTE + "Pdsch.NumberOfLayers", k);
                // One codeword takes one layer, two as many as the rank (TS 36.211 §6.3.3.2). One seen at a higher rank does not
                // say: the recorder names the codewords of some subframes only.
                if (Double.isNaN(spatial)) spatial = modulations[1] != null ? rank > 2 ? rank : 2 : modulations[0] != null && rank == 1 ? 1 : Double.NaN;
                if (spatial >= 1) carrier.put("layers", spatial);
                if (modulations[0] != null) carrier.put("mod", modulations[0]);
                long[] mods = new long[5];
                for (int stream = 0; stream < 2; stream++) for (int m = 0; m < 5; m++) mods[m] += count(fresh(LTE + "Pdsch.Stream.Modulation.DistributionCountCurrent", k, stream, m));
                blocks(carrier, mods);
            }
            double up = rate(LTE + "Pusch.Throughput", k, LTE + "Pusch.NumberOfResourceBlocks", LTE + "Pusch.BlockErrorRate");
            if (up > 0) carrier.put("ul_mbps", up / 1000);
            put(carrier, "ul_pwr", fresh(LTE + "Pusch.TxPower", k));
            put(carrier, "ul_pucch", fresh(LTE + "Pucch.TxPower", k));
            if (up > 0) {
                // Block by block, the recorder's average is over every subframe with a grant of either direction, and below 1.
                if (!blockByBlock) put(carrier, "ul_rbs", fresh(LTE + "Pusch.NumberOfResourceBlocks", k));
                double mcs = fresh(LTE + "Pusch.Mcs", k);
                if (mcs >= 0 && mcs <= 28) carrier.put("ul_mcs", mcs);
                put(carrier, "ul_bler", fresh(LTE + "Pusch.BlockErrorRate", k));
                String order = modulation(freshText(LTE + "Pusch.Modulation", k));
                if (order != null) carrier.put("ul_mod", order);
            }
            cells.put(cell);
            lte.put(carrier);
        }
        for (int k = 0; k < NR_CELLS; k++) {
            double pci = number(NR + "Pci", k), arfcn = number(NR + "Downlink.NrArfcn", k);
            if (!(pci >= 0 && pci <= 1007) || !(arfcn >= 0)) continue;
            String type = text(NR + "CellType", k), group = text(NR + "CellGroup", k);
            boolean scg = type != null && type.startsWith("SCG") || type == null && group != null && group.startsWith("SCG");
            boolean special = type != null && type.contains("PCell") || type != null && type.contains("PSCell") || type == null && k == 0;
            if (scg) leg = true;
            else standalone = true;
            Integer band = digits(text(NR + "Band", k));
            Double width = width(text(NR + "Downlink.Bandwidth", k));
            Integer scs = digits(text(NR + "Downlink.BwpSubCarrierSpacing", k));
            Double rsrp = level(fresh(NR + "SsRsrp", k)), rsrq = level(fresh(NR + "SsRsrq", k)), rssi = level(fresh(NR + "Rssi", k)), sinr = finite(fresh(NR + "SsSinr", k));
            double beam = number(NR + "SsbBeam.Serving.BeamIndex", k);
            JSONObject cell = new JSONObject().put("rat", "NR").put("role", !scg && special ? "PRIMARY" : "SECONDARY").put("pci", (int) pci).put("arfcn", (int) arfcn);
            if (!scg && special) for (String key : new String[]{"mcc", "mnc"}) if (network.has(key)) cell.put(key, network.get(key));
            if (band != null) cell.put("band", (int) band);
            if (width != null) cell.put("khz", (int) Math.round(width * 1000));
            put(cell, "rsrp", rsrp);
            put(cell, "rsrq", rsrq);
            put(cell, "rssi", rssi);
            put(cell, "sinr", sinr);
            put(cell, "beam", beam);
            JSONObject carrier = new JSONObject().put("cc", k).put("pcell", special).put("pci", (int) pci).put("arfcn", (long) arfcn).put("scg", scg && standalone);
            if (band != null) carrier.put("band", (int) band);
            if (width != null) carrier.put("bw", (int) Math.round(width));
            if (scs != null) carrier.put("scs", (int) scs);
            // The bandwidth part's centre is the carrier's where the part takes the whole of it.
            double centre = number(NR + "Downlink.BwpCenterNrArfcn", k), part = number(NR + "Downlink.BwpBandwidth", k);
            if (centre > 0 && width != null && part >= width * 0.85) carrier.put("dl_arfcn", (long) centre);
            put(carrier, "bwp", number(NR + "Downlink.BwpId", k));
            put(carrier, "ul_arfcn", number(NR + "Uplink.NrArfcn", k));
            put(carrier, "rsrp", rsrp);
            put(carrier, "rsrq", rsrq);
            put(carrier, "sinr", sinr);
            put(carrier, "rssi", rssi);
            put(carrier, "ssb", beam);
            antennas(carrier, "rsrp_rx", NR + "RxAntenna.Rsrp", k, true);
            antennas(carrier, "sinr_rx", NR + "RxAntenna.Sinr", k, false);
            antennas(carrier, "rssi_rx", NR + "RxAntenna.Rssi", k, true);
            Double cqi = cqi(fresh(NR + "Cri.Cqi", k, 0), fresh(NR + "Cri.Cqi", k, 1));
            put(carrier, "cqi", cqi);
            double rank = fresh(NR + "Pdsch.RankIndicator", k);
            if (rank >= 1 && rank <= 8) carrier.put("ri", (int) rank);
            double down = rate(NR + "Pdsch.Throughput", k, NR + "Pdsch.AverageResourceBlocksPerAllocatedSlot", NR + "Pdsch.Bler");
            carrier.put("tb", 0).put("mbps_sched", down > 0 ? down / 1000 : 0.0);
            if (down >= 0) carrier.put("dl_phy", down / 1000);
            if (down > 0) {
                put(carrier, "rbs", fresh(NR + "Pdsch.AverageResourceBlocksPerAllocatedSlot", k));
                put(carrier, "bler", fresh(NR + "Pdsch.Bler", k));
                put(carrier, "layers", fresh(NR + "Pdsch.NumberOfLayers", k));
                double mcs = fresh(NR + "Pdsch.Codeword.Mcs", k, 0);
                if (mcs >= 0 && mcs <= 28) carrier.put("mcs", mcs);
                String order = modulation(freshText(NR + "Pdsch.Codeword.Modulation", k, 0));
                if (order != null) carrier.put("mod", order);
                long[] mods = new long[5];
                for (int word = 0; word < 2; word++) for (int m = 1; m < 6; m++) mods[m - 1] += count(fresh(NR + "Pdsch.Codeword.Modulation.DistributionCountCurrent", k, word, m));
                blocks(carrier, mods);
            }
            double mac = fresh(NR + "Mac.Downlink.Throughput", k);
            if (mac >= 0) carrier.put("mbps", mac / 1000);
            double up = rate(NR + "Pusch.Throughput", k, NR + "Pusch.AverageResourceBlocksPerAllocatedSlot", NR + "Mac.Uplink.BlerInitial");
            if (up > 0) carrier.put("ul_mbps", up / 1000).put("ul_phy", up / 1000);
            double upMac = fresh(NR + "Mac.Uplink.Throughput", k);
            if (upMac >= 0) carrier.put("ul_mac", upMac / 1000);
            put(carrier, "ul_pwr", fresh(NR + "Pusch.TxPower", k));
            put(carrier, "ul_pucch", fresh(NR + "Pucch.TxPower", k));
            // Of another modem it holds something else, some 2 dBm whatever the PUSCH power.
            if (blockByBlock) put(carrier, "ul_srs", fresh(NR + "Srs.TxPower", k));
            if (up > 0) {
                put(carrier, "ul_rbs", fresh(NR + "Pusch.AverageResourceBlocksPerAllocatedSlot", k));
                double mcs = fresh(NR + "Pusch.Mcs", k);
                if (mcs >= 0 && mcs <= 28) carrier.put("ul_mcs", mcs);
                put(carrier, "ul_layers", fresh(NR + "Pusch.NumberOfLayers", k));
                // Of first transmissions; a modem's own count, where the app has one, is of the bytes sent again.
                put(carrier, "ul_bler", fresh(NR + "Mac.Uplink.BlerInitial", k));
                String order = modulation(freshText(NR + "Pusch.Modulation", k));
                if (order != null) carrier.put("ul_mod", order);
                long[] mods = new long[5];
                for (int m = 0; m < 5; m++) mods[m] = count(fresh(NR + "Pusch.Modulation.DistributionCountCurrent", k, m));
                if (Arrays.stream(mods).sum() > 0) carrier.put("ul_mods", new JSONArray(Arrays.stream(mods).boxed().collect(Collectors.toList())));
            }
            cells.put(cell);
            nr.put(carrier);
        }
        if (cells.length() == 0) return null;
        JSONArray neighbours = neighbours(cells);
        JSONObject stats = new JSONObject().put("exact", 1).put("ms", EVERY_MS).put("carriers", lte).put("nr", nr)
                .put("nr_by_cc", true).put("nr_down_by_cc", true).put("nr_up_by_cc", true);
        JSONObject layers = layers(lte, nr);
        if (layers != null) stats.put("layers", layers);
        double phy = fresh("Radio.Lte.ServingCellTotal.Pdsch.Throughput");
        JSONObject phyDown = new JSONObject();
        if (phy >= 0) phyDown.put("lte", phy / 1000);
        double nrPhy = 0;
        for (int i = 0; i < nr.length(); i++) nrPhy += nr.getJSONObject(i).optDouble("dl_phy", 0);
        if (nr.length() > 0) phyDown.put("nr", nrPhy);
        if (phyDown.length() > 0) stats.put("phy_down", phyDown);
        String rrc = text("Radio.Lte.ServingSystem.RrcState");
        if (rrc != null) stats.put("lte_rrc", rrc);
        JSONObject sim = new JSONObject().put("slot", slot()).put("carrier", operator == null ? "" : operator)
                .put("mode", standalone ? "NR_SA" : leg ? "NR_NSA" : aggregated ? "LTE_CA" : lte.length() > 0 ? "LTE" : "NONE")
                .put("cells", neighbours).put("stats", stats);
        return new JSONObject().put("sims", new JSONArray().put(sim)).toString();
    }

    /** [cells], then the neighbours the phone measured, but not a serving cell again. */
    private JSONArray neighbours(JSONArray cells) throws JSONException {
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < cells.length(); i++) {
            JSONObject cell = cells.getJSONObject(i);
            seen.add(cell.getString("rat") + cell.getInt("arfcn") + "/" + cell.getInt("pci"));
            out.put(cell);
        }
        for (int k = 0, n = count(LTE_NEAR + "Pci"); k < n; k++) {
            double pci = number(LTE_NEAR + "Pci", k), earfcn = number(LTE_NEAR + "Earfcn", k);
            Double rsrp = level(number(LTE_NEAR + "Rsrp", k));
            if (!(pci >= 0) || !(earfcn >= 0) || rsrp == null || !seen.add("LTE" + (int) earfcn + "/" + (int) pci)) continue;
            JSONObject cell = new JSONObject().put("rat", "LTE").put("role", "NEIGHBOUR").put("pci", (int) pci).put("arfcn", (int) earfcn).put("rsrp", rsrp);
            put(cell, "rsrq", level(number(LTE_NEAR + "Rsrq", k)));
            put(cell, "rssi", level(number(LTE_NEAR + "Rssi", k)));
            out.put(cell);
        }
        // A cell's strongest beam stands for it: the beams are listed strongest first.
        for (String from : new String[]{NR_BEAM, NR_NEAR}) {
            boolean beams = from.equals(NR_BEAM);
            for (int k = 0, n = count(from + "Pci"); k < n; k++) {
                double pci = number(from + "Pci", k), arfcn = number(from + "NrArfcn", k);
                Double rsrp = level(number(from + (beams ? "Rsrp" : "SsRsrp"), k));
                if (!(pci >= 0) || !(arfcn >= 0) || rsrp == null || beams && "Serving".equals(text(from + "Type", k))) continue;
                if (!seen.add("NR" + (int) arfcn + "/" + (int) pci)) continue;
                JSONObject cell = new JSONObject().put("rat", "NR").put("role", "NEIGHBOUR").put("pci", (int) pci).put("arfcn", (int) arfcn).put("rsrp", rsrp);
                put(cell, "rsrq", level(number(from + (beams ? "Rsrq" : "SsRsrq"), k)));
                put(cell, "sinr", finite(number(from + (beams ? "Snr" : "SsSinr"), k)));
                put(cell, "beam", number(from + (beams ? "BeamIndex" : "BestBeamIndex"), k));
                out.put(cell);
            }
        }
        return out;
    }

    /**
     * Rates by layer, Mbit/s: MAC, RLC and PDCP, each down and up. With an NR leg the PDCP of a split bearer is NR's. MAC is
     * the carriers' rates together where the recorder has no count of its own, as the app takes it from such a modem.
     */
    private JSONObject layers(JSONArray lte, JSONArray nr) throws JSONException {
        JSONObject out = new JSONObject();
        double pdcpDown = fresh("Radio.Common.Mrdc.Pdcp.Downlink.ThroughputTotal"), pdcpUp = fresh("Radio.Common.Mrdc.Pdcp.Uplink.ThroughputTotal");
        boolean leg = nr.length() > 0;
        if (leg) {
            JSONArray rates = rates(fresh("Radio.Nr.Downlink.MacThroughputTotal"), fresh("Radio.Nr.Uplink.MacThroughputTotal"),
                    fresh("Radio.Nr.Rlc.Downlink.ThroughputTotal"), fresh("Radio.Nr.Rlc.Uplink.ThroughputTotal"), pdcpDown, pdcpUp);
            if (withMac(rates, nr)) out.put("nr", rates);
        }
        JSONArray rates = rates(fresh(LTE_MAC + "Downlink.Throughput"), fresh(LTE_MAC + "Uplink.Throughput"),
                fresh("Radio.Lte.Rlc.Downlink.ThroughputTotal"), fresh("Radio.Lte.Rlc.Uplink.ThroughputTotal"), leg ? Double.NaN : pdcpDown, leg ? Double.NaN : pdcpUp);
        if (lte.length() > 0 && withMac(rates, lte)) out.put("lte", rates);
        return out.length() == 0 ? null : out;
    }

    /** Fills in the MAC of [rates] from its [carriers]; false where nothing of them is known. */
    private static boolean withMac(JSONArray rates, JSONArray carriers) throws JSONException {
        boolean any = false;
        for (int i = 0; i < rates.length(); i++) any |= !rates.isNull(i);
        double down = 0, up = 0;
        for (int i = 0; i < carriers.length(); i++) {
            down += carriers.getJSONObject(i).optDouble("mbps_sched", 0);
            up += carriers.getJSONObject(i).optDouble("ul_mbps", 0);
        }
        if (rates.isNull(0)) rates.put(0, down);
        if (rates.isNull(1)) rates.put(1, up);
        return any || down > 0 || up > 0;
    }

    private static JSONArray rates(double... kbps) throws JSONException {
        JSONArray out = new JSONArray();
        for (double v : kbps) out.put(Double.isNaN(v) ? JSONObject.NULL : (Object) (v / 1000));
        return out;
    }

    private void antennas(JSONObject to, String key, String element, int cell, boolean level) throws JSONException {
        JSONArray out = new JSONArray();
        boolean any = false;
        for (int a = 0; a < 4; a++) {
            double v = fresh(element, cell, a);
            Double shown = level ? level(v) : finite(v);
            any |= shown != null;
            out.put(shown == null ? JSONObject.NULL : (Object) shown);
        }
        if (any) to.put(key, out);
    }

    /**
     * RBs of an LTE carrier's subframe with data, on average. Block by block, the recorder's own figure is the last subframe's;
     * its counts of RBs and subframes give the average.
     */
    private double blocks(int cell) {
        double subframes = fresh(LTE + "Pdsch.TtiAllocationCount", cell), all = fresh(LTE + "Pdsch.ResourceBlockAllocationCount", cell);
        return blockByBlock && subframes > 0 && all > 0 ? all / subframes : fresh(LTE + "Pdsch.NumberOfResourceBlocks", cell);
    }

    /** The blocks by modulation, and their sum as the carrier's: with data but no count, one. */
    private static void blocks(JSONObject carrier, long[] mods) throws JSONException {
        long all = Arrays.stream(mods).sum();
        carrier.put("tb", (int) Math.max(1, all));
        if (all > 0) carrier.put("mods", new JSONArray(Arrays.stream(mods).boxed().collect(Collectors.toList())));
    }

    private void counts(JSONObject to, String key, String group, int cell, String... elements) throws JSONException {
        JSONArray out = new JSONArray();
        long all = 0;
        for (String element : elements) {
            long n = count(fresh(group + element, cell));
            all += n;
            out.put(n);
        }
        if (all > 0) to.put(key, out);
    }

    // ── The state ─────────────────────────────────────────────────────────

    // The recorder writes a measurement anew each second (NR's twice), even when it reads the same, and takes most of
    // them back when their window ends, before the next: a reading takes the last one of the past [FRESH_MS]. What a
    // cell is and the cells there are, written when they change, count as they stand. A rate of a carrier with no data
    // is not taken back, only written no more: not fresh, it is none.

    private static final long FRESH_MS = 1_500;

    /** The element's value measured within the last [FRESH_MS]. */
    private Object measured(String element, int... index) {
        int at = place(element, index);
        return at < 0 || toldAt[at] <= now - FRESH_MS ? null : told[at];
    }

    private int count(String element) {
        Place place = elements.get(element);
        return place == null ? 0 : place.count();
    }

    /** Where the value of an element at [index] is in the state; −1 where it has none such. */
    private int place(String element, int... index) {
        Place place = elements.get(element);
        if (place == null || index.length != place.sizes.length) return -1;
        int at = 0;
        for (int i = 0; i < index.length; i++) {
            if (index[i] < 0 || index[i] >= place.sizes[i]) return -1;
            at = at * place.sizes[i] + index[i];
        }
        return place.at + at;
    }

    /** The element's number as it stands; NaN while it has none. */
    private double number(String element, int... index) {
        int at = place(element, index);
        return at >= 0 && state[at] instanceof Double d ? d : Double.NaN;
    }

    private String text(String element, int... index) {
        int at = place(element, index);
        return at >= 0 && state[at] instanceof String s && !s.isEmpty() ? s : null;
    }

    /** The element's number as last measured ([measured]); NaN without a fresh one. */
    private double fresh(String element, int... index) {
        return measured(element, index) instanceof Double d ? d : Double.NaN;
    }

    /**
     * A carrier's rate, kbit/s, where its scheduling was measured with it ([marks]: any of them fresh); 0 where only the
     * rate was, NaN where neither. After a carrier's data ends the recorder may go on writing its last rate each second,
     * though not its RBs or BLER.
     */
    private double rate(String element, int cell, String... marks) {
        double rate = fresh(element, cell);
        for (String mark : marks) if (measured(mark, cell) != null) return rate;
        return Double.isNaN(rate) ? rate : 0;
    }

    private String freshText(String element, int... index) {
        return measured(element, index) instanceof String s && !s.isEmpty() ? s : null;
    }

    private static long count(double v) {
        return v > 0 && v < 1e9 ? Math.round(v) : 0;
    }

    private static Double finite(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? null : v;
    }

    /** A level in dBm or dB; none at −141, what an antenna or a cell not measured reads. */
    private static Double level(double v) {
        return Double.isNaN(v) || v <= -140.5 ? null : v;
    }

    private static Double cqi(double average, double last) {
        double v = average >= 0.5 && average <= 15.5 ? average : last;
        return v >= 0.5 && v <= 15.5 ? v : null;
    }

    private static void put(JSONObject to, String key, Double value) throws JSONException {
        if (value != null && !value.isNaN() && !value.isInfinite()) to.put(key, value.doubleValue());
    }

    /** The number in an enum's name: «Band20», «n78», «Scs30Khz», «TransmissionMode4». */
    private static Integer digits(String name) {
        if (name == null) return null;
        Matcher m = Pattern.compile("(\\d+)").matcher(name);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    /** «Bandwidth1p4MHz», «Bandwidth10MHz», «MHz100». */
    private static Double width(String name) {
        if (name == null) return null;
        Matcher m = Pattern.compile("(\\d+)(?:p(\\d+))?").matcher(name);
        if (!m.find()) return null;
        double v = Double.parseDouble(m.group(1) + (m.group(2) == null ? "" : "." + m.group(2)));
        return name.contains("KHz") ? v / 1000 : v;
    }

    /** «Qpsk», «Qam256»: as the app writes them. */
    private static String modulation(String name) {
        if (name == null) return null;
        return switch (name) {
            case "Bpsk" -> "BPSK";
            case "Qpsk" -> "QPSK";
            case "Qam16" -> "16QAM";
            case "Qam64" -> "64QAM";
            case "Qam256" -> "256QAM";
            case "Qam1024" -> "1024QAM";
            default -> null;
        };
    }

    // ── Protobuf ──────────────────────────────────────────────────────────

    /** [name] of the phone's folder; null when it is not there. */
    private Messages open(String name) throws IOException {
        ZipEntry entry = zip.getEntry(folder + name);
        return entry == null ? null : new Messages(zip.getInputStream(entry));
    }

    /** The messages of a file one after another. */
    private static final class Messages {
        private final InputStream in;
        private byte[] body = new byte[256];
        private int length;

        Messages(InputStream file) throws IOException {
            Io.skip(file, 8);
            in = new BufferedInputStream(new InflaterInputStream(file), 1 << 18);
        }

        /** False at the end: the stream closed, or cut short, as many of these are. */
        boolean next() throws IOException {
            try {
                long n = 0;
                for (int shift = 0; ; shift += 7) {
                    int b = in.read();
                    if (b < 0) return false;
                    n |= (long) (b & 0x7F) << shift;
                    if (b < 0x80) break;
                    if (shift > 28) return false;
                }
                if (n > 1 << 26) return false;
                length = (int) n;
                if (body.length < length) body = new byte[Math.max(length, body.length * 2)];
                return Io.read(in, body, 0, length) == length;
            } catch (EOFException | ZipException ended) {
                return false;
            }
        }

        Field first() {
            return new Field(body, 0, length);
        }

        byte[] copy() {
            return Arrays.copyOf(body, length);
        }
    }

    /** A message's fields one after another; [value] is a varint's, a fixed one's bits, or a length-delimited one's end. */
    static final class Field {
        private final byte[] b;
        private int at;
        private final int end;
        int number, wire;
        long value;
        private int from;

        Field(byte[] b, int from, int to) {
            this.b = b;
            this.at = from;
            this.end = to;
        }

        boolean next() {
            if (at >= end) return false;
            long key = varint();
            number = (int) (key >>> 3);
            wire = (int) key & 7;
            switch (wire) {
                case 0 -> value = varint();
                case 1 -> value = fixed(8);
                case 5 -> value = fixed(4);
                case 2 -> {
                    long n = varint();
                    from = at;
                    if (n < 0 || n > end - at) return stop();
                    at += (int) n;
                    value = at;
                }
                default -> {
                    return stop();
                }
            }
            return at <= end;
        }

        private boolean stop() {
            at = end;
            return false;
        }

        private long varint() {
            long v = 0;
            for (int shift = 0; at < end && shift < 64; shift += 7) {
                byte c = b[at++];
                v |= (long) (c & 0x7F) << shift;
                if (c >= 0) return v;
            }
            return v;
        }

        private long fixed(int bytes) {
            if (end - at < bytes) {
                at = end;
                return 0;
            }
            long v = 0;
            for (int i = 0; i < bytes; i++) v |= (b[at + i] & 0xFFL) << 8 * i;
            at += bytes;
            return v;
        }

        Field inside() {
            return new Field(b, from, (int) value);
        }

        String text() {
            return new String(b, from, (int) value - from, StandardCharsets.UTF_8);
        }

        byte[] copy() {
            return Arrays.copyOfRange(b, from, (int) value);
        }
    }
}
