package efira.mlog;

import com.efira.app.modem.CsiPorts;
import com.efira.app.modem.CsiPortsKt;
import com.efira.app.modem.RadioCell;
import com.efira.app.modem.RadioSnapshot;
import com.efira.app.modem.Rat;
import com.efira.app.modem.Reading;
import com.efira.app.modem.SimRadio;
import com.efira.app.modem.SourceKind;
import com.efira.app.modem.log.ModemSession;
import com.efira.app.modem.qc.DiagCarrier;
import com.efira.app.modem.qc.DiagNrCarrier;
import com.efira.app.modem.qc.DiagStats;
import com.efira.app.modem.qc.DiagStatsKt;
import com.efira.app.modem.qc.SourceTotals;
import com.efira.app.ui.modem.LastFigures;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Which of the modem's figures a log has at all, a SIM at a time, where its source gives only some of them and counts no
 * carrier by itself ({@code DiagStats.ratesMeasured} false: a text screen, a few AT answers). The pages leave out the lines,
 * columns and pages no moment of the log has a value for; one with a value somewhere stays, a dash where a moment lacks it.
 * A modem that counts its carriers' blocks has every line, and nothing here.
 */
final class Known {
    /**
     * Bits of the charts' column {@code partial}: levels per receive antenna, a rank or a transmission mode (LTE), a transmit
     * power with no channel named, a call on, told by its codec alone (held through a short gap as {@code LastFigures} does).
     */
    static final int ANTENNAS = 1;
    static final int RANK = 2;
    static final int TX_POWER = 4;
    static final int CALL = 8;

    /** Never null in the app's carriers, so 0 where nothing is counted. */
    private static final Set<String> UNCOUNTED = Set.of("mbps", "transportBlocks");

    /** Of the log this process reads. */
    private static Known last;

    /** The fields with a value at some moment, by the names {@link Dump} gives them. */
    private static final class Fields {
        final Set<String> lte = new TreeSet<>();
        final Set<String> nr = new TreeSet<>();
        final Set<String> totals = new TreeSet<>();
        /** By reading of such a source: its bits. */
        final Map<Long, Integer> readings = new HashMap<>();
    }

    private final ModemSession session;
    private final Map<Integer, Fields> bySlot = new HashMap<>();
    /** By SIM: the call a reading without its rows still has. */
    private final Map<Integer, LastFigures> talks = new HashMap<>();
    private boolean some;
    private long readTo = Long.MIN_VALUE;

    private Known(ModemSession session) {
        this.session = session;
    }

    /** What [session] has so far: each reading is looked at once, a live log's new ones as they come. */
    static Known of(ModemSession session) {
        if (last == null || last.session != session) last = new Known(session);
        last.read();
        return last;
    }

    /** The column {@code partial} at the reading of [at]: null from a source that counts, or without figures. */
    Integer partial(int slot, long at) {
        Fields fields = bySlot.get(slot);
        return fields == null ? null : fields.readings.get(at);
    }

    /**
     * [told], such a source's figures of [sim] as {@link Dump} wrote them, without the zeros that stand for what it does not
     * count: no carrier's rate, the rate of all together only where the source gave one ({@code totals}). A carrier with its
     * technology to itself has that one's ({@code downMbps}, {@code upMbps}), as the app's Data Metrics. {@code known}: the
     * fields of the LTE carriers, the NR carriers and the totals the log has.
     */
    static void tell(JSONObject told, SimRadio sim, ModemSession session) {
        DiagStats diag = sim.getDiag();
        lte(told.optJSONArray("carriers"), diag.getCarriers(), diag);
        lte(told.optJSONArray("caCarriers"), diag.getCaCarriers(), diag);
        JSONArray nr = told.optJSONArray("nr");
        for (int i = 0; nr != null && i < nr.length(); i++) {
            boolean alone = alone(diag, diag.getNr().get(i));
            rates(nr.getJSONObject(i), alone ? DiagStatsKt.getNrDownMbps(diag) : null, alone ? DiagStatsKt.getNrUpMbps(diag) : null);
        }
        told.put("totalMbps", Dump.of(DiagStatsKt.getDownMbps(diag)));
        told.put("totalUlMbps", Dump.of(DiagStatsKt.getUpMbps(diag)));
        Known known = of(session);
        // Not told by the readings [some] looks at: all of them, once.
        if (!known.bySlot.containsKey(sim.getSlot()) && !known.some) {
            known.some = true;
            known.read();
        }
        Fields fields = known.bySlot.computeIfAbsent(sim.getSlot(), slot -> new Fields());
        // What a page adds to a reading (from the signalling, where the log has it) counts from the first moment that shows it.
        add(sim, fields);
        told.put("known", new JSONObject().put("lte", new JSONArray(fields.lte)).put("nr", new JSONArray(fields.nr)).put("totals", new JSONArray(fields.totals)));
    }

    private static void lte(JSONArray told, List<DiagCarrier> carriers, DiagStats diag) {
        for (int i = 0; told != null && i < told.length(); i++) {
            rates(told.getJSONObject(i), DiagStatsKt.downMbpsOf(diag, carriers.get(i)), DiagStatsKt.upMbpsOf(diag, carriers.get(i)));
        }
    }

    private static void rates(JSONObject carrier, Double down, Double up) {
        for (String name : UNCOUNTED) carrier.remove(name);
        carrier.put("downMbps", Dump.of(down)).put("upMbps", Dump.of(up));
    }

    /** The one NR carrier there is, and not a secondary one: NR's rate is its own (the app's DataMetricsPage). */
    private static boolean alone(DiagStats diag, DiagNrCarrier carrier) {
        return diag.getNr().size() == 1 && !Boolean.FALSE.equals(carrier.getPcell());
    }

    private void read() {
        if (!some && !(some = some())) return;
        for (Long at = session.stepFrom(readTo, 1); at != null; at = session.stepFrom(at, 1)) {
            readTo = at;
            if (!(session.readingAt(at).getFirst() instanceof Reading.Cells cells)) continue;
            for (SimRadio sim : cells.getSnapshot().getSims()) {
                boolean call = calls(cells.getSnapshot(), sim, at);
                if (sim.getDiag() == null || sim.getDiag().getRatesMeasured()) {
                    if (call) bySlot.computeIfAbsent(sim.getSlot(), slot -> new Fields()).readings.put(at, CALL);
                    continue;
                }
                Fields fields = bySlot.computeIfAbsent(sim.getSlot(), slot -> new Fields());
                fields.readings.put(at, bits(sim.getDiag()) | (call ? CALL : 0));
                // An uplink's Tx mode follows from its layers, without any signalling.
                add(CsiPortsKt.withPorts(Export.resolved(sim), CsiPorts.Companion.getNONE()).getSim(), fields);
            }
        }
    }

    /** Whether the SIM's page of [at] has a call: the figures {@code Export} gives that moment. */
    private boolean calls(RadioSnapshot snapshot, SimRadio sim, long at) {
        if (snapshot.getSource() != SourceKind.SHIZUKU) return false;
        // As Export: nothing is kept across a counting modem's figures.
        if (sim.getDiag() != null && sim.getDiag().getRatesMeasured()) {
            talks.remove(sim.getSlot());
            return false;
        }
        SimRadio shown = talks.computeIfAbsent(sim.getSlot(), slot -> new LastFigures()).fill(Export.resolved(sim), at).getSim();
        return shown.getDiag() != null && shown.getDiag().getSpeech() != null;
    }

    /**
     * Whether such readings can be there, by the source of the log's first, middle and last one: a root helper's readings
     * always count, and unpacking all of them again takes as long as reading the log.
     */
    private boolean some() {
        Long first = session.getFirstReadingAt();
        Long end = session.getLastReadingAt();
        if (first == null || end == null) return false;
        for (long at : new long[] {first, first + (end - first) / 2, end}) {
            if (!(session.readingAt(at).getFirst() instanceof Reading.Cells cells)) return true;
            RadioSnapshot snapshot = cells.getSnapshot();
            if (!snapshot.getSource().getRooted() || snapshot.getSource() == SourceKind.UNISOC) return true;
        }
        return false;
    }

    private static int bits(DiagStats diag) {
        int bits = 0;
        for (DiagCarrier carrier : diag.getCarriers()) {
            if (carrier.getRsrpRx() != null || carrier.getSinrRx() != null) bits |= ANTENNAS;
            if (carrier.getRank() != null || carrier.getTransmissionMode() != null) bits |= RANK;
        }
        SourceTotals totals = diag.getTotals();
        return totals != null && (totals.getLteTxPower() != null || totals.getNrTxPower() != null) ? bits | TX_POWER : bits;
    }

    private static void add(SimRadio sim, Fields fields) {
        DiagStats diag = sim.getDiag();
        for (DiagCarrier carrier : diag.getCarriers()) {
            add(carrier, fields.lte);
            if (DiagStatsKt.downMbpsOf(diag, carrier) != null) fields.lte.add("downMbps");
            if (DiagStatsKt.upMbpsOf(diag, carrier) != null) fields.lte.add("upMbps");
        }
        RadioCell serving = sim.getPrimary();
        for (DiagNrCarrier carrier : diag.getNr()) {
            add(carrier, fields.nr);
            if (alone(diag, carrier) && DiagStatsKt.getNrDownMbps(diag) != null) fields.nr.add("downMbps");
            if (alone(diag, carrier) && DiagStatsKt.getNrUpMbps(diag) != null) fields.nr.add("upMbps");
            // The matrix has Android's on the primary cell.
            if (serving != null && serving.getRat() == Rat.NR && serving.getCsiRsrp() != null) fields.nr.add("csiRsrp");
        }
        if (diag.getTotals() != null) add(diag.getTotals(), fields.totals);
    }

    /** The names of [object]'s fields that have a value, into [found]. */
    private static void add(Object object, Set<String> found) {
        for (Method getter : Dump.getters(object.getClass())) {
            String name = Dump.name(getter);
            if (found.contains(name) || UNCOUNTED.contains(name)) continue;
            try {
                Object value = getter.invoke(object);
                if (value instanceof Collection<?> items ? items.stream().anyMatch(Objects::nonNull) : value != null) found.add(name);
            } catch (ReflectiveOperationException | RuntimeException failed) {
                // As Dump: a getter that fails has nothing.
            }
        }
    }
}
