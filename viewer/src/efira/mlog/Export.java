package efira.mlog;

import com.efira.app.modem.CsiPortsKt;
import com.efira.app.modem.LatLon;
import com.efira.app.modem.LteBandsKt;
import com.efira.app.modem.NrBandsKt;
import com.efira.app.modem.NrFrame;
import com.efira.app.modem.ResolvedSim;
import com.efira.app.modem.ModemEvent;
import com.efira.app.modem.RadioCell;
import com.efira.app.modem.RadioKt;
import com.efira.app.modem.RadioSnapshot;
import com.efira.app.modem.Rat;
import com.efira.app.modem.Reading;
import com.efira.app.modem.Sample;
import com.efira.app.modem.SimRadio;
import com.efira.app.modem.SourceKind;
import com.efira.app.modem.LinkHoldKt;
import com.efira.app.modem.AndroidSide;
import com.efira.app.modem.RachAccess;
import com.efira.app.modem.RachKt;
import com.efira.app.modem.ResolvedCell;
import com.efira.app.modem.RachAttempt;
import com.efira.app.modem.VendorTracker;
import com.efira.app.modem.VolteCall;
import com.efira.app.modem.qc.ChannelBandsKt;
import com.efira.app.modem.qc.DiagStats;
import com.efira.app.modem.log.IndoorDot;
import com.efira.app.modem.log.IndoorPin;
import com.efira.app.modem.log.IndoorStep;
import com.efira.app.modem.log.IndoorWalk;
import com.efira.app.modem.log.Timed;
import com.efira.app.modem.asn1.AsnNode;
import com.efira.app.modem.asn1.MessageDecoder;
import com.efira.app.modem.asn1.MessageFact;
import com.efira.app.modem.asn1.ReadableTree;
import com.efira.app.modem.log.LogMeta;
import com.efira.app.modem.log.ModemSession;
import com.efira.app.modem.log.SessionView;
import com.efira.app.modem.qc.L3FilterGroup;
import com.efira.app.modem.qc.L3FilterSub;
import com.efira.app.modem.qc.L3Kind;
import com.efira.app.modem.qc.L3Kinds;
import com.efira.app.modem.qc.L3Layer;
import com.efira.app.modem.qc.L3Message;
import com.efira.app.modem.qc.MessageHeaders;
import com.efira.app.ui.modem.LastFigures;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What the page gets of a log, as JSON: its header, the span, every signalling message as a row (the message itself
 * on request, {@link #message}) and the events. The rows carry what the app's signalling list carries: the line
 * ("Name//Inside : detail"), the layer, the way, the channel, the cell and the facts in the app's words ({@link Facts}).
 */
final class Export {
    static final int VERSION = 1;

    private Export() {
    }

    /** Every message of the log, both SIMs, in time order: a row's number on the page is its place here. */
    static List<L3Message> messages(SessionView all) {
        List<L3Message> merged = new ArrayList<>();
        for (List<L3Message> slot : all.getMessages().values()) merged.addAll(slot);
        merged.sort(Comparator.comparingLong(L3Message::getAt).thenComparingLong(L3Message::getNumber));
        return merged;
    }

    static JSONObject summary(ModemSession session, SessionView all, List<L3Message> messages) {
        LogMeta meta = session.getMeta();
        JSONObject out = new JSONObject()
                .put("v", VERSION)
                .put("device", meta.getDevice())
                .put("android", meta.getAndroid())
                .put("app", meta.getApp())
                .put("zone", meta.getZone())
                .put("anonymous", meta.getAnonymous())
                .put("started", meta.getStartedAt())
                .put("from", session.getFirstAt())
                .put("to", session.getLastAt());
        if (meta.getChip() != null) out.put("chip", meta.getChip());
        if (meta.getBaseband() != null) out.put("baseband", meta.getBaseband());
        if (meta.getFirmware() != null) out.put("firmware", meta.getFirmware());
        if (meta.getCommit() != null) out.put("commit", meta.getCommit());
        // How much the charts and the map have, so the page shows their tabs before it asks for them.
        int readings = 0;
        for (int slot = 0; slot < 2; slot++) readings += session.samplesUpTo(slot, Long.MAX_VALUE).size();
        out.put("readings", readings).put("places", session.placesUpTo(Long.MAX_VALUE).size());
        // Walks on floor plans (the app's Indoor), only in a log that has them: the series bring them.
        int walks = IndoorWalk.Companion.of(session.indoorUpTo(Long.MAX_VALUE)).size();
        if (walks > 0) out.put("indoor", walks);

        JSONArray layers = new JSONArray();
        for (L3Layer layer : L3Layer.values()) layers.put(layer.getLabel());
        out.put("layers", layers);

        JSONArray rows = new JSONArray();
        // The app's signalling filter: each message's kind (group, channel or protocol, name), by its place in «kinds».
        Map<String, Integer> kindAt = new LinkedHashMap<>();
        Map<String, L3Kind> kindsSeen = new LinkedHashMap<>();
        for (L3Message message : messages) {
            JSONArray row = new JSONArray()
                    .put(message.getAt())
                    .put(message.getSim())
                    .put(message.getLayer().ordinal())
                    .put(message.getUplink() == null ? -1 : message.getUplink() ? 1 : 0)
                    .put(message.getChannel() == null ? JSONObject.NULL : message.getChannel())
                    .put(message.getLine())
                    .put(message.getPci() == null ? JSONObject.NULL : message.getPci())
                    .put(message.getArfcn() == null ? JSONObject.NULL : message.getArfcn());
            List<MessageFact> facts = message.getFacts();
            if (facts.isEmpty()) {
                row.put(JSONObject.NULL);
            } else {
                JSONArray said = new JSONArray();
                for (MessageFact fact : facts) said.put(new JSONArray().put(Facts.text(fact)).put(Facts.tone(fact)));
                row.put(said);
            }
            L3Kind kind = L3Kinds.INSTANCE.of(message);
            Integer at = kindAt.get(kind.getId());
            if (at == null) {
                at = kindAt.size();
                kindAt.put(kind.getId(), at);
                kindsSeen.put(kind.getId(), kind);
            }
            row.put(at);
            String other = otherNames(message);
            if (!other.isEmpty()) row.put(other);
            rows.put(row);
        }
        out.put("m", rows);
        out.put("kinds", new JSONArray(kindAt.keySet()));
        // The filter's tree as the app lists it: the groups, their channels or protocols, every name in its place.
        JSONArray tree = new JSONArray();
        for (L3FilterGroup group : L3Kinds.INSTANCE.tree(kindsSeen.values())) {
            JSONArray subs = new JSONArray();
            for (L3FilterSub sub : group.getSubs()) {
                subs.put(kinds(sub));
            }
            tree.put(new JSONArray().put(group.getGroup().name()).put(group.getGroup().getTitle()).put(subs));
        }
        out.put("kindTree", tree);

        // The app's own lines (slot −1: a helper started, a note) are in each SIM's list: once here, as SIM 0.
        JSONArray events = new JSONArray();
        List<ModemEvent> merged = new ArrayList<>();
        Set<String> app = new HashSet<>();
        for (Map.Entry<Integer, List<ModemEvent>> slot : all.getEvents().entrySet()) {
            for (ModemEvent event : slot.getValue()) {
                if (event.getSlot() < 0 && !app.add(event.getAt() + "\n" + event.getTitle() + "\n" + event.getDetail())) continue;
                merged.add(event);
            }
        }
        merged.sort(Comparator.comparingLong(ModemEvent::getAt));
        for (ModemEvent event : merged) {
            events.put(new JSONArray().put(event.getAt()).put(Math.max(0, event.getSlot() + 1)).put(event.getTitle())
                    .put(event.getDetail() == null ? JSONObject.NULL : event.getDetail()));
        }
        out.put("e", events);
        return out;
    }

    /** A protocol or channel of the filter's tree: {@code [title, names, other names]}, the last as {@link #otherNames}. */
    static JSONArray kinds(L3FilterSub sub) {
        JSONArray names = new JSONArray();
        JSONArray others = new JSONArray();
        for (L3Kind kind : sub.getKinds()) {
            names.put(kind.getName());
            others.put((L3Kinds.INSTANCE.otherNames(kind.getName()) + " " + L3Kinds.INSTANCE.otherLabel(sub.getTitle())).trim());
        }
        return new JSONArray().put(sub.getTitle()).put(names).put(others);
    }

    /**
     * What else a search finds the message by, lower case, for its name and the message inside ("mib" for a Master
     * Information Block, as {@link L3Kinds#otherNames}) and for its protocol ("5gmm"); empty if nothing.
     */
    static String otherNames(L3Message message) {
        String name = L3Kinds.INSTANCE.otherNames(message.getName());
        String inside = message.getInside() == null ? "" : L3Kinds.INSTANCE.otherNames(message.getInside());
        return ((name + " " + inside).trim() + " " + L3Kinds.INSTANCE.otherLabel(message.getLayer().getLabel())).trim();
    }

    /**
     * The charts' numbers a SIM at a time — every reading the session kept for them (Sample: what Cell Graphing, Data
     * Metrics, the modulation and rank pages draw) as columns, null where a reading has none, a column only where any
     * reading has it — and where the phone was (the map's track; none in an anonymous log).
     */
    static JSONObject series(ModemSession session) {
        JSONObject sims = new JSONObject();
        JSONObject cells = new JSONObject();
        Known known = Known.of(session);
        for (int slot = 0; slot < 2; slot++) {
            List<Sample> samples = session.samplesUpTo(slot, Long.MAX_VALUE);
            if (samples.isEmpty()) continue;
            sims.put(String.valueOf(slot + 1), columns(samples, slot, known));
            cells.put(String.valueOf(slot + 1), servedCells(session, slot, samples));
        }
        JSONArray places = new JSONArray();
        for (Timed<LatLon> place : session.placesUpTo(Long.MAX_VALUE)) {
            places.put(new JSONArray().put(place.getAt())
                    .put(Math.round(place.getValue().getLat() * 1e6) / 1e6)
                    .put(Math.round(place.getValue().getLon() * 1e6) / 1e6));
        }
        JSONObject out = new JSONObject().put("sims", sims).put("places", places).put("cells", cells);
        JSONObject indoor = indoor(session);
        if (indoor != null) out.put("indoor", indoor);
        return out;
    }

    /**
     * [samples] of the SIM in [slot] as columns, one a figure; those that stay empty all through are left out. A live log's
     * pieces ({@code LiveFeed.piece}) are made of the same: glued together they are the finished log's.
     */
    static JSONObject columns(List<Sample> samples, int slot, Known known) {
        Columns c = new Columns();
        for (Sample s : samples) {
            c.put("t", s.getAt());
            c.put("cell", s.getCellId());
            c.put("rat", s.getRat() == null ? null : s.getRat().name().substring(0, 1));
            // The serving cell's band and the NR leg's, for the statistics by band (Summary, its CSV and report).
            c.put("band", s.getBand());
            c.put("nrband", s.getNrBand());
            c.put("rsrp", tenths(s.getRsrp()));
            c.put("rsrq", tenths(s.getRsrq()));
            c.put("sinr", tenths(s.getSinr()));
            c.put("rssi", tenths(s.getRssi()));
            c.put("s1rsrp", tenths(s.getS1Rsrp()));
            c.put("s1sinr", tenths(s.getS1Sinr()));
            c.put("s1rssi", tenths(s.getS1Rssi()));
            c.put("pusch", tenths(s.getPusch()));
            c.put("down", hundredths(s.getDown()));
            c.put("up", hundredths(s.getUp()));
            c.put("nrdown", hundredths(s.getNrDown()));
            c.put("nrup", hundredths(s.getNrUp()));
            c.put("nrrsrp", tenths(s.getNrRsrp()));
            c.put("nrsinr", tenths(s.getNrSinr()));
            c.put("nrrsrq", tenths(s.getNrRsrq()));
            c.put("nrrssi", tenths(s.getNrRssi()));
            c.put("nrpusch", tenths(s.getNrPusch()));
            c.put("rbs", tenths(s.getRbs()));
            // As the app's charts take them (Matrix.share): DL QPSK, 16, 64, 256, 1024QAM; UL from π/2-BPSK.
            c.put("dl64", tenths(share(s.getMods(), 2)));
            c.put("dl256", tenths(share(s.getMods(), 3)));
            c.put("dl1024", tenths(share(s.getMods(), 4)));
            c.put("ul64", tenths(share(s.getUlMods(), 3)));
            c.put("ul256", tenths(share(s.getUlMods(), 4)));
            for (int rank = 0; rank < 4; rank++) c.put("rank" + (rank + 1), tenths(share(s.getRanks(), rank)));
            c.put("rxqual", tenths(s.getRxQual()));
            // How far apart the first two receive chains hear each LTE carrier (the MIMO page's chart), a column a carrier.
            List<Double> rx = s.getRxDifferences();
            for (int k = 0; k < 4; k++) c.put("rxd" + (k + 1), rx != null && k < rx.size() ? tenths(rx.get(k)) : null);
            // A source with only some of the modem's figures: what it had for whole pages (Known's bits).
            c.put("partial", known.partial(slot, s.getAt()));
        }
        return c.json();
    }

    /**
     * Each cell a SIM's readings were served by, by the readings' cell, as it was where it first served (the app's
     * CellNaming): [technology, MCC, MNC, TAC, cell ID, PCI, channel, band], null where the reading had none. For the
     * track's CSV.
     */
    private static JSONObject servedCells(ModemSession session, int slot, List<Sample> samples) {
        Map<Long, Long> first = new LinkedHashMap<>();
        for (Sample s : samples) if (s.getCellId() != null) first.putIfAbsent(s.getCellId(), s.getAt());
        JSONObject out = new JSONObject();
        for (Map.Entry<Long, Long> cell : first.entrySet()) {
            if (!(session.readingAt(cell.getValue()).getFirst() instanceof Reading.Cells cells)) continue;
            for (SimRadio sim : cells.getSnapshot().getSims()) {
                RadioCell primary = sim.getSlot() == slot ? sim.getPrimary() : null;
                if (primary == null) continue;
                Integer band = primary.getBand();
                if (band == null && primary.getBandName() != null) {
                    try {
                        band = Integer.valueOf(primary.getBandName().substring(1));
                    } catch (NumberFormatException e) {
                        band = null;
                    }
                }
                JSONArray row = new JSONArray().put(primary.getRat().getLabel());
                for (Object value : new Object[]{primary.getMcc(), primary.getMnc(), primary.getTac(), primary.getCellId(), primary.getPci(), primary.getArfcn(), band}) {
                    row.put(value == null ? JSONObject.NULL : value);
                }
                out.put(String.valueOf(cell.getKey()), row);
            }
        }
        return out;
    }

    /**
     * The log's walks on floor plans (the app's Indoor, IndoorPage): each plan once with its picture as the log keeps it
     * (base64, the image's own type), each walk ({@code IndoorWalk.of}: the pins as they stand, those taken back gone)
     * with its plan's place in {@code plans}, its span, its pins ({@code [at, x, y, route point]}, px of the plan) and,
     * a SIM at a time, where its readings go on the way ({@code IndoorWalk.dots}: {@code [i, x, y]}, i the reading's place
     * in that SIM's series). The page colours them as the map's track. Null when the log has none (an anonymous copy
     * never has: AnonymousLog leaves them out).
     */
    static JSONObject indoor(ModemSession session) {
        List<IndoorWalk> walks = IndoorWalk.Companion.of(session.indoorUpTo(Long.MAX_VALUE));
        if (walks.isEmpty()) return null;
        List<List<Sample>> samples = new ArrayList<>();
        List<Map<Sample, Integer>> places = new ArrayList<>();
        for (int slot = 0; slot < 2; slot++) {
            List<Sample> list = session.samplesUpTo(slot, Long.MAX_VALUE);
            Map<Sample, Integer> at = new IdentityHashMap<>();
            for (int i = 0; i < list.size(); i++) at.put(list.get(i), i);
            samples.add(list);
            places.add(at);
        }
        JSONArray plans = new JSONArray();
        Map<Long, Integer> planAt = new LinkedHashMap<>();
        JSONArray shown = new JSONArray();
        for (IndoorWalk walk : walks) {
            IndoorStep.Plan plan = walk.getPlan();
            Integer index = planAt.get(plan.getId());
            if (index == null) {
                index = planAt.size();
                planAt.put(plan.getId(), index);
                JSONObject json = new JSONObject()
                        .put("name", plan.getName())
                        .put("w", plan.getWidth())
                        .put("h", plan.getHeight())
                        .put("type", imageType(plan.getImage()))
                        .put("image", Base64.getEncoder().encodeToString(plan.getImage()));
                if (plan.getRoute() != null) json.put("route", plan.getRoute());
                plans.put(json);
            }
            JSONArray pins = new JSONArray();
            for (IndoorPin pin : walk.getPins()) {
                pins.put(new JSONArray().put(pin.getAt()).put(tenths(pin.getX())).put(tenths(pin.getY())).put(pin.getPoint()));
            }
            JSONObject dots = new JSONObject();
            for (int slot = 0; slot < 2; slot++) {
                if (samples.get(slot).isEmpty()) continue;
                Map<Sample, Integer> at = places.get(slot);
                // The app's colour slot carries the reading's place in the series: the page colours it by its legends.
                List<IndoorDot> found = walk.dots(samples.get(slot), sample -> at.get(sample));
                if (found.isEmpty()) continue;
                JSONArray list = new JSONArray();
                for (IndoorDot dot : found) list.put(new JSONArray().put(dot.getColor()).put(tenths(dot.getX())).put(tenths(dot.getY())));
                dots.put(String.valueOf(slot + 1), list);
            }
            JSONObject json = new JSONObject()
                    .put("plan", index)
                    .put("from", walk.getStartAt())
                    .put("to", walk.getEndAt() == null ? JSONObject.NULL : walk.getEndAt())
                    .put("pins", pins)
                    .put("dots", dots);
            shown.put(json);
        }
        return new JSONObject().put("plans", plans).put("walks", shown);
    }

    /** A plan picture's type by its first bytes (the app keeps PNG or JPEG). */
    private static String imageType(byte[] image) {
        if (image.length > 3 && (image[0] & 0xFF) == 0x89 && image[1] == 'P' && image[2] == 'N' && image[3] == 'G') return "image/png";
        if (image.length > 2 && (image[0] & 0xFF) == 0xFF && (image[1] & 0xFF) == 0xD8) return "image/jpeg";
        if (image.length > 11 && image[0] == 'R' && image[1] == 'I' && image[8] == 'W' && image[9] == 'E') return "image/webp";
        return "application/octet-stream";
    }

    private static Double tenths(float value) {
        return Float.isNaN(value) || Float.isInfinite(value) ? null : Math.round(value * 10) / 10.0;
    }

    /** Columns of one SIM's readings; those that stay empty all through are left out. */
    private static final class Columns {
        private final Map<String, JSONArray> arrays = new LinkedHashMap<>();
        private final Set<String> filled = new HashSet<>();

        void put(String name, Object value) {
            arrays.computeIfAbsent(name, k -> new JSONArray()).put(value == null ? JSONObject.NULL : value);
            if (value != null) filled.add(name);
        }

        JSONObject json() {
            JSONObject out = new JSONObject();
            arrays.forEach((name, values) -> {
                if (filled.contains(name)) out.put(name, values);
            });
            return out;
        }
    }

    private static Double tenths(Double value) {
        return value == null || value.isNaN() || value.isInfinite() ? null : Math.round(value * 10) / 10.0;
    }

    private static Double hundredths(Double value) {
        return value == null || value.isNaN() || value.isInfinite() ? null : Math.round(value * 100) / 100.0;
    }

    /** The share of [index] among [counts], in percent; null while nothing was counted (the app's Matrix.share). */
    private static Double share(List<Long> counts, int index) {
        if (counts == null) return null;
        long total = 0;
        for (Long count : counts) total += count;
        if (total <= 0) return null;
        return 100.0 * (index < counts.size() ? counts.get(index) : 0) / total;
    }

    /**
     * The "Modem" page at [at], as the app's player holds it there (ModemPlayer.frameAt): the reading of that moment,
     * each SIM's cells — serving, aggregated, neighbours — and the modem's own figures for them (DiagStats, whatever
     * fields it has: {@link Dump}); a SIM with no serving cell then shows its last reading that had one, with when
     * ({@code staleAt}), as the app marks it stale; where the phone was.
     */
    static JSONObject moment(ModemSession session, long at) {
        return moment(session, at, -1);
    }

    /**
     * {@link #moment(ModemSession, long)}, and for the SIM in [pagesSlot] (0, 1; −1: none) what the app's other pages read
     * then ({@link #pages}): only the SIM the page shows them for, only while one of them is open.
     */
    static JSONObject moment(ModemSession session, long at, int pagesSlot) {
        SessionView view = session.view(at);
        JSONObject out = new JSONObject().put("at", at);
        if (view.getReadingAt() != null) out.put("readingAt", view.getReadingAt());
        // The SIM mobile data went through then, as the log's Android side tells (the app's LoggedDataSim: the first that
        // carries): the switch marks it with Android's arrows. −1: none, or the log does not say (a root log without that record).
        int carrying = -1;
        for (Map.Entry<Integer, AndroidSide> side : view.getAndroid().entrySet()) {
            if (side.getValue().getCarries()) {
                carrying = side.getKey();
                break;
            }
        }
        out.put("dataSlot", carrying);
        LatLon place = view.getPlace();
        if (place != null) out.put("place", new JSONArray().put(place.getLat()).put(place.getLon()));
        Reading reading = view.getReading();
        if (reading instanceof Reading.Stopped stopped) {
            out.put("stopped", stopped.getReason().name());
        } else if (reading instanceof Reading.Cells cells) {
            RadioSnapshot snapshot = cells.getSnapshot();
            out.put("source", snapshot.getSource().name());
            JSONArray sims = new JSONArray();
            for (SimRadio sim : snapshot.getSims()) {
                SimRadio shownSim = framed(lastFigures(session, snapshot, sim), view);
                JSONObject shown = sim(shownSim, session);
                if (sim.getPrimary() == null && sim.getSlot() >= 0) {
                    Long served = session.lastServedAt(sim.getSlot(), at);
                    if (served != null && session.readingAt(served).getFirst() instanceof Reading.Cells then) {
                        for (SimRadio before : then.getSnapshot().getSims()) {
                            if (before.getSlot() == sim.getSlot() && before.getPrimary() != null) {
                                shownSim = framed(before, view);
                                shown = sim(shownSim, session).put("staleAt", served);
                            }
                        }
                    }
                }
                if (sim.getSlot() == pagesSlot && pagesSlot >= 0) shown.put("pages", pages(view, sim, shownSim, at));
                sims.put(shown);
            }
            out.put("sims", sims);
        }
        return out;
    }

    /**
     * The SIM as the app's screen shows it beside the RRC of the moment (ModemScreen: withHeld, withPorts, withAccessTa,
     * withNrBands, withPscell, withLteBands, withNrWidths, withNrUplinks, withNrMaxPower, withNrPowerLimit, in its order): where the moment's window has nothing, 0 for
     * what went and each carrier's link as it last was (LinkHold.withHeld); the NR carriers' CSI-RS ports, a band and bandwidth parts the modem left out, a Shannon carrier's
     * «Tx Mode» up from its PUSCH's ports (CsiPorts.withPorts); the LTE serving cell's timing advance from its last random access
     * where the readings carry none (Rach.withAccessTa); a cell on a channel two bands hold gets only a band something said
     * (NrBands.withNrBands: the modem's carrier, RRC, a serving cell on the same channel), never the country's or the
     * most used; NR-DC's secondary group — the carriers
     * the modem named, and those that are cells of the group RRC configured — and its PSCell, the group's carrier the RRC's
     * sync named, are marked (DiagNrCarrier.scg, pscell); an LTE carrier the modem left without its band or width
     * gets its channel's band and the width RRC gave the cell (LteBands.withLteBands); each NR serving carrier the width of the
     * carrier as SIB1 or RRC gave it, not the part of it the modem named (NrBands.withNrWidths: O2.de's n78 70 MHz, not 60);
     * each NR SCell the uplink RRC gave it (NrBands.withNrUplinks); each NR carrier the phone's maximum power on its band
     * from its UE Capability and the network's limit on it from RRC, for the power headroom (NrBands.withNrMaxPower,
     * withNrPowerLimit).
     */
    static SimRadio framed(SimRadio sim, SessionView view) {
        // Without RRC too: the band by a serving cell's and by the country, as the app does.
        NrFrame frame = sim.getSlot() >= 0 ? view.getFrames().get(sim.getSlot()) : null;
        ResolvedSim held = LinkHoldKt.withHeld(resolved(sim), view.getLinkHeld());
        ResolvedSim told = RachKt.withAccessTa(CsiPortsKt.withPorts(held, view.getCsiPorts()), view.getRach());
        ResolvedSim banded = LteBandsKt.withLteBands(NrBandsKt.withPscell(NrBandsKt.withNrBands(told, frame), frame), frame);
        ResolvedSim uplinked = NrBandsKt.withNrUplinks(NrBandsKt.withNrWidths(banded, frame), frame);
        ResolvedSim powered = NrBandsKt.withNrMaxPower(uplinked, sim.getSlot() >= 0 ? view.getBands().get(sim.getSlot()) : null);
        return NrBandsKt.withNrPowerLimit(powered, frame).getSim();
    }

    static ResolvedSim resolved(SimRadio sim) {
        RadioCell serving = sim.getPrimary();
        return new ResolvedSim(sim, null, serving != null ? new ResolvedCell(serving, null, null) : null, List.of(), List.of());
    }

    /** How far back a SIM's last figures are looked for: LastFigures keeps them less than four seconds. */
    private static final long LAST_FIGURES_MS = 4_000;

    /**
     * [sim] of a reading without root, its figures and its call those it last had where the reading lacks them (the app's
     * LastFigures): a text screen's come beside Android's cells and only while both name the same cell, which after a
     * handover takes a second or two. A counting modem's are shown as logged.
     */
    private static SimRadio lastFigures(ModemSession session, RadioSnapshot snapshot, SimRadio sim) {
        if (snapshot.getSource() != SourceKind.SHIZUKU) return sim;
        DiagStats own = sim.getDiag();
        if (own != null && (own.getRatesMeasured() || own.getSpeech() != null)) return sim;
        long now = snapshot.getTakenAt();
        // The readings to keep from, back to the last one with a call.
        Deque<Map.Entry<Long, SimRadio>> kept = new ArrayDeque<>();
        steps:
        for (Long at = session.stepFrom(now, -1); at != null && now - at <= LAST_FIGURES_MS; at = session.stepFrom(at, -1)) {
            if (!(session.readingAt(at).getFirst() instanceof Reading.Cells cells)) continue;
            for (SimRadio before : cells.getSnapshot().getSims()) {
                if (before.getSlot() != sim.getSlot() || before.getDiag() == null) continue;
                if (before.getDiag().getRatesMeasured()) break steps;
                kept.push(Map.entry(at, before));
                if (before.getDiag().getSpeech() != null) break steps;
            }
        }
        if (kept.isEmpty()) return sim;
        LastFigures figures = new LastFigures();
        for (Map.Entry<Long, SimRadio> before : kept) figures.fill(resolved(before.getValue()), before.getKey());
        return figures.fill(resolved(sim), now).getSim();
    }

    /** The accesses a page lists: the last one and the ones before it (the app's tracker keeps more). */
    static final int RACH_SHOWN = 30;
    /** The tries of one access a page lists before its last (a failed access sends dozens). */
    static final int TRIES_SHOWN = 8;

    /**
     * What the app's pages beside the cells read for the SIM [sim] at [at] (ModemScreen: sessions, accesses, calls,
     * capability bands, eNB makers, NR frames, Android's own view, 2G and 3G cells): the app's objects as they are
     * ({@link Dump}), each SIM's own; a few numbers worked out here by the app's code (the vendor of the serving eNB,
     * whether the call is on at [at]).
     */
    static JSONObject pages(SessionView view, SimRadio sim, long at) {
        return pages(view, sim, framed(sim, view), at);
    }

    private static JSONObject pages(SessionView view, SimRadio sim, SimRadio shown, long at) {
        int slot = sim.getSlot();
        JSONObject out = new JSONObject();
        put(out, "sessions", Dump.of(view.getSessions().get(slot)));
        List<RachAccess> accesses = view.getRach().get(slot);
        if (accesses != null && !accesses.isEmpty()) {
            JSONArray list = new JSONArray();
            for (RachAccess access : accesses.subList(Math.max(0, accesses.size() - RACH_SHOWN), accesses.size())) {
                Object dumped = Dump.of(access);
                if (!(dumped instanceof JSONObject json)) continue;
                // The tries: the last few, with how many came before them; the first one's power (initial Tx power).
                List<RachAttempt> tries = access.getAttempts();
                if (!tries.isEmpty() && tries.get(0).getTxPower() != null) json.put("firstTxPower", tries.get(0).getTxPower());
                if (tries.size() > TRIES_SHOWN) {
                    json.put("attempts", Dump.of(tries.subList(tries.size() - TRIES_SHOWN, tries.size())));
                    json.put("attemptsBefore", tries.size() - TRIES_SHOWN);
                }
                list.put(json);
            }
            out.put("rach", list);
        }
        VolteCall call = view.getCalls().get(slot);
        if (call != null && Dump.of(call) instanceof JSONObject json) out.put("call", json.put("live", call.live(at)));
        put(out, "bands", Dump.of(view.getBands().get(slot)));
        NrFrame frame = view.getFrames().get(slot);
        put(out, "frame", Dump.of(frame == null ? null : frame.forView(shown)));
        AndroidSide side = view.getAndroid().get(slot);
        if (side != null) {
            put(out, "network", Dump.of(side.getNetwork()));
            put(out, "rates", Dump.of(side.getRates()));
            // What IMS voice is registered over as Android says (ImsVoice name), for a call's technology.
            put(out, "ims", Dump.of(side.getIms()));
        }
        put(out, "shell", Dump.of(view.getShell().get(slot)));
        put(out, "gsm", Dump.of(view.getGsm().get(slot)));
        put(out, "umts", Dump.of(view.getUmts().get(slot)));
        RadioCell primary = sim.getPrimary();
        if (primary != null) {
            String enb = VendorTracker.Companion.keyOf(primary);
            if (enb != null) put(out, "vendor", Dump.of(view.getVendors().get(enb)));
            // The uplink's cyclic prefix as the serving cell gave it (SIB2, a handover command): BroadcastTracker.key.
            if (primary.getRat() == Rat.LTE && primary.getArfcn() != null && primary.getPci() != null) {
                put(out, "ulExtended", view.getPrefixes().get(slot + "/" + primary.getArfcn() + "/" + primary.getPci()));
            }
        }
        return out;
    }

    private static JSONObject sim(SimRadio sim, ModemSession session) {
        JSONObject out = new JSONObject()
                .put("slot", sim.getSlot())
                .put("carrier", sim.getCarrier())
                .put("mode", sim.getMode().getLabel())
                .put("limited", sim.getLimited());
        if (sim.getPacket() != null) out.put("packet", sim.getPacket());
        if (sim.getEgprs() != null) out.put("egprs", sim.getEgprs());
        // How many carriers Android says the SIM is on (no root, in a connection): the count in the mode title ("LTE 4xCA").
        put(out, "carriersTold", sim.getCarriers());
        JSONArray cells = new JSONArray();
        for (RadioCell cell : sim.getCells()) cells.put(cell(cell));
        out.put("cells", cells);
        Object diag = Dump.of(sim.getDiag());
        if (diag instanceof JSONObject told && !sim.getDiag().getRatesMeasured()) Known.tell(told, sim, session);
        if (diag != null) out.put("diag", diag);
        return out;
    }

    private static JSONObject cell(RadioCell cell) {
        JSONObject out = new JSONObject().put("rat", cell.getRat().getLabel()).put("role", cell.getRole().name());
        put(out, "mcc", cell.getMcc());
        put(out, "mnc", cell.getMnc());
        put(out, "tac", cell.getTac());
        put(out, "cellId", cell.getCellId());
        put(out, "enb", cell.getEnb());
        put(out, "localCell", cell.getLocalCell());
        put(out, "pci", cell.getPci());
        put(out, "arfcn", cell.getArfcn());
        put(out, "band", cell.getBandName());
        put(out, "bandwidthKhz", cell.getBandwidthKhz());
        put(out, "rsrp", tenths(cell.getRsrp()));
        put(out, "rsrq", tenths(cell.getRsrq()));
        put(out, "rssi", tenths(cell.getRssi()));
        put(out, "sinr", tenths(cell.getSinr()));
        // SINR from the signal report (no root), not from a measurement: flagged as such.
        if (cell.getSinrReported()) out.put("sinrReported", true);
        put(out, "cqi", cell.getCqi());
        put(out, "ta", cell.getTimingAdvance());
        // A log does not say which unit its phone's Android counts in: the standard 16 Ts.
        put(out, "taMetres", tenths(cell.timingAdvanceMetres(RadioCell.LTE_TA_STEP_M)));
        // NR without root: Android's timing advance in microseconds, not the modem's steps.
        put(out, "taUs", cell.getTimingAdvanceUs());
        put(out, "beam", cell.getBeam());
        put(out, "csiRsrp", tenths(cell.getCsiRsrp()));
        put(out, "csiRsrq", tenths(cell.getCsiRsrq()));
        put(out, "csiSinr", tenths(cell.getCsiSinr()));
        // LTE's downlink frequency by its channel (TS 36.101).
        if (cell.getRat() == Rat.LTE && cell.getArfcn() != null) {
            Double dl = ChannelBandsKt.lteDownlinkMhz(cell.getArfcn());
            if (dl != null) out.put("dlMhz", Math.round(dl * 10) / 10.0);
        }
        if (cell.getRat() == Rat.NR && cell.getArfcn() != null) {
            out.put("mhz", Math.round(RadioKt.nrArfcnMhz(cell.getArfcn()) * 1000) / 1000.0);
            put(out, "gscn", RadioKt.nrGscn(cell.getArfcn()));
        }
        return out;
    }

    private static void put(JSONObject out, String name, Object value) {
        if (value != null) out.put(name, value);
    }

    /**
     * One message in full, as the app decodes it: the log's header first, the fields with the
     * identities as numbers (ReadableTree), the bytes 16 to a line. Fields empty: it did not decode.
     */
    static JSONObject message(L3Message message, MessageDecoder decoder) {
        AsnNode node = decoder.decode(message);
        String fields = node == null ? "" : ReadableTree.INSTANCE.of(node).text();
        AsnNode head = fields.isEmpty() ? null : MessageHeaders.INSTANCE.of(message);
        JSONObject out = new JSONObject().put("line", message.getLine()).put("fields", fields).put("hex", hex(message.getPdu()));
        if (head != null) out.put("header", head.text());
        if (message.getAsnType() != null) out.put("type", message.getAsnType());
        return out;
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 3);
        for (int i = 0; i < bytes.length; i++) {
            if (i > 0) out.append(i % 16 == 0 ? '\n' : ' ');
            out.append(Character.forDigit((bytes[i] >> 4) & 0xF, 16)).append(Character.forDigit(bytes[i] & 0xF, 16));
        }
        return out.toString();
    }
}
