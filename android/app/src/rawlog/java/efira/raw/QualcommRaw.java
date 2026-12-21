package efira.raw;

import com.efira.app.modem.LteCellId;
import com.efira.app.modem.RadioSnapshot;
import com.efira.app.modem.Reading;
import com.efira.app.modem.SimRadio;
import com.efira.app.modem.SourceKind;
import com.efira.app.modem.qc.DiagStats;
import com.efira.app.modem.qc.HeardCell;
import com.efira.app.modem.qc.IphoneTrace;
import com.efira.app.modem.qc.L3;
import com.efira.app.modem.asn1.MessageDecoder;
import com.efira.app.modem.qc.L3Stream;
import com.efira.app.modem.qc.QcLogRaw;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/**
 * A Qualcomm raw log's lines (from efira-qdss: the phone's own DIAG helper on this Mac) as a modem log: the loop of the
 * app's IphoneTrace.write, without the iPhone's QMI and SIP, read from a file twice instead of held in memory (a raw
 * log of hours has millions of lines).
 *
 * <p>Pass one names the cells, as IphoneTrace.identities does: an LTE cell by its serving cell info (B0C2) or
 * its SIB1 (with the MIB's width), an NR one by its SIB1. Pass two makes the readings (one a second of the modem's time,
 * every SIM the helper had statistics for) and the signalling as it came.
 */
final class QualcommRaw {
    /** What pass one found. */
    static final class Named {
        final IphoneTrace.Names<LteCellId> lte = new IphoneTrace.Names<>();
        final IphoneTrace.Names<IphoneTrace.NrCellId> nr = new IphoneTrace.Names<>();
        long firstRound, lastRound;
        int rounds;
        boolean hasSip;
    }

    static Named name(Path lines, MessageDecoder decoder, Progress progress, double from, double to) throws IOException {
        Named named = new Named();
        Map<Integer, byte[]> mib = new HashMap<>();
        L3Stream stream = new L3Stream();
        long size = Math.max(1, Files.size(lines)), read = 0;
        try (BufferedReader in = Files.newBufferedReader(lines, StandardCharsets.UTF_8)) {
            for (String line; (line = in.readLine()) != null; ) {
                read += line.length() + 1;
                progress.at(from + (to - from) * Math.min(1, read / (double) size));
                if (line.startsWith("C ")) {
                    String[] parts = line.split(" ", 4);
                    if (parts.length < 4) continue;
                    try {
                        kotlin.Pair<LteCellId, IphoneTrace.Named> info = IphoneTrace.INSTANCE.servingCellInfo(hex(parts[3]));
                        if (info != null) named.lte.put(info.getFirst(), parseLong(parts[2]), info.getSecond(), true);
                    } catch (RuntimeException bad) {
                        // not one
                    }
                } else if (line.startsWith("L ")) {
                    if (!named.hasSip && line.contains("\"code\":" + L3.IMS_SIP)) named.hasSip = true;
                    // Only a reply holding an LTE SIB1 or MIB, or NR RRC, is worth taking apart here.
                    if (!line.contains("\"code\":" + L3.LTE_RRC) && !line.contains("\"code\":" + L3.LTE_MIB_LOG)
                            && !line.contains("\"code\":" + L3.NR_RRC)) continue;
                    for (QcLogRaw log : IphoneTrace.INSTANCE.signalling(line.substring(2))) {
                        if (log.getCode() == L3.NR_RRC) {
                            kotlin.Pair<IphoneTrace.NrCellId, IphoneTrace.Named> sib1 = IphoneTrace.INSTANCE.nrSib1(log, stream, decoder);
                            if (sib1 != null) named.nr.put(sib1.getFirst(), log.getAt(), sib1.getSecond(), true);
                        } else if (log.getCode() == L3.LTE_MIB_LOG) {
                            mib.put(log.getSim(), log.getPayload());
                        } else if (log.getCode() == L3.LTE_RRC) {
                            HeardCell heard;
                            try {
                                heard = HeardCell.Companion.of(log.getPayload(), mib.get(log.getSim()));
                            } catch (RuntimeException bad) {
                                continue;
                            }
                            if (heard == null) continue;
                            LteCellId id = new LteCellId(heard.getEarfcn(), heard.getPci());
                            named.lte.put(id, log.getAt(), new IphoneTrace.Named(heard.getCellId(), heard.getTac(), heard.getNetwork(), heard.getBandwidthMhz()), false);
                        }
                    }
                } else if (line.startsWith("S ")) {
                    String[] parts = line.split(" ", 4);
                    if (parts.length < 4) continue;
                    long at = parseLong(parts[2]);
                    if (at <= 0) continue;
                    if (named.firstRound == 0 || at < named.firstRound) named.firstRound = at;
                    named.lastRound = Math.max(named.lastRound, at);
                    named.rounds++;
                }
            }
        }
        return named;
    }

    /** Pass two: the log itself. */
    static void write(Path lines, Named named, Timeline timeline, FieldLog fieldLog, Progress progress, double from, double to) throws IOException {
        if (fieldLog != null && !named.hasSip) {
            for (QcLogRaw sip : fieldLog.sips()) {
                if (sip.getAt() >= named.firstRound - 60_000L && sip.getAt() <= named.lastRound + 60_000L) {
                    timeline.signal(sip);
                }
            }
        }
        if (fieldLog != null) fieldLog.lines(timeline, named.firstRound, named.lastRound);
        long size = Math.max(1, Files.size(lines)), read = 0;
        Round round = new Round(named, timeline, fieldLog);
        try (BufferedReader in = Files.newBufferedReader(lines, StandardCharsets.UTF_8)) {
            for (String line; (line = in.readLine()) != null; ) {
                read += line.length() + 1;
                progress.at(from + (to - from) * Math.min(1, read / (double) size));
                if (line.startsWith("S ")) {
                    String[] parts = line.split(" ", 4);
                    if (parts.length < 4) continue;
                    int sim = (int) parseLong(parts[1]);
                    long at = parseLong(parts[2]);
                    // A round without a time (the log's clock never set) is no moment of the log.
                    if (at <= 0 || sim <= 0) continue;
                    if (at != round.at) {
                        round.flush();
                        timeline.settle(at);
                    }
                    round.at = at;
                    round.sims.put(sim, parts[3]);
                } else if (line.startsWith("L ")) {
                    for (QcLogRaw log : IphoneTrace.INSTANCE.signalling(line.substring(2))) timeline.signal(log);
                }
            }
        }
        round.flush();
    }

    /** One second's statistics of each SIM: a reading. */
    private static final class Round {
        final Named named;
        final Timeline timeline;
        final FieldLog log;
        long at = -1;
        final Map<Integer, String> sims = new LinkedHashMap<>();

        Round(Named named, Timeline timeline, FieldLog log) {
            this.named = named;
            this.timeline = timeline;
            this.log = log;
        }

        private static <K> Map<K, IphoneTrace.Named> merge(Map<K, IphoneTrace.Named> primary, Map<K, IphoneTrace.Named> fallback) {
            if (fallback.isEmpty()) return primary;
            Map<K, IphoneTrace.Named> out = new HashMap<>(primary);
            for (Map.Entry<K, IphoneTrace.Named> e : fallback.entrySet()) {
                out.put(e.getKey(), FieldLog.fill(out.get(e.getKey()), e.getValue()));
            }
            return out;
        }

        void flush() {
            if (at < 0 || sims.isEmpty()) return;
            List<SimRadio> radios = new ArrayList<>();
            Map<Integer, String> stats = new LinkedHashMap<>();
            Map<LteCellId, IphoneTrace.Named> lte = merge(named.lte.at(at), log == null ? Map.of() : log.lteFallbackAt(at));
            Map<IphoneTrace.NrCellId, IphoneTrace.Named> nr = merge(named.nr.at(at), log == null ? Map.of() : log.nrFallbackAt(at));
            for (Map.Entry<Integer, String> e : sims.entrySet()) {
                String json = IphoneTrace.INSTANCE.served(e.getValue());
                json = IphoneTrace.INSTANCE.withWidths$app(json, lte);
                SimRadio radio;
                try {
                    DiagStats parsed = DiagStats.Companion.parse(new JSONObject(json));
                    radio = IphoneTrace.INSTANCE.sim(e.getKey() - 1, parsed, lte, nr);
                } catch (Exception bad) {
                    // Android's org.json throws a checked JSONException
                    continue;
                }
                if (radio == null) continue;
                if (log != null) radio = FieldLog.enrich(radio, log, at);
                radios.add(radio);
                stats.put(e.getKey() - 1, json);
            }
            if (!radios.isEmpty()) {
                timeline.reading(new Reading.Cells(new RadioSnapshot(SourceKind.QUALCOMM, at, radios), null, null, stats));
            }
            sims.clear();
        }
    }

    static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException bad) {
            return -1;
        }
    }

    static byte[] hex(String h) {
        int n = h.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (Character.digit(h.charAt(2 * i), 16) << 4 | Character.digit(h.charAt(2 * i + 1), 16));
        return b;
    }
}
