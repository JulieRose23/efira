package efira.raw;

import com.efira.app.modem.LatLon;
import com.efira.app.modem.Reading;
import com.efira.app.modem.log.LogRecord;
import com.efira.app.modem.log.ModemSession;
import com.efira.app.modem.qc.QcLogRaw;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * What goes into the log, put in time order on the way: the helper's signalling and the readings come nearly in order
 * (a message is stamped when the helper took it, a reading when its round ended), so they wait here until the readings
 * have gone [SETTLE_MS] past them, and go in sorted by time — at one moment a place first, then the signalling, then the
 * reading, as IphoneTrace.write puts them. Consecutive signalling goes in as one batch, as a live session takes a
 * helper round's.
 *
 * <p>The track's fixes ([Places]) go in over the readings' time only, and the last one before the first reading if it is
 * under a minute old (the map places a reading at the fix before it, up to a minute old): a day's track beyond the log
 * is not its.
 */
final class Timeline implements AutoCloseable {
    static final long SETTLE_MS = 10_000;
    private static final long PLACE_LEAD_MS = 60_000;

    private static final class Event {
        final long at;
        final int order;
        final QcLogRaw signal;
        final LogRecord record;
        final Reading reading;
        final Consumer<ModemSession> line;

        Event(long at, int order, QcLogRaw signal, LogRecord record, Reading reading, Consumer<ModemSession> line) {
            this.at = at;
            this.order = order;
            this.signal = signal;
            this.record = record;
            this.reading = reading;
            this.line = line;
        }
    }

    private final ModemSession session;
    private final List<Places.Fix> fixes;
    private int fixAt;
    private List<Event> pending = new ArrayList<>();
    private final List<QcLogRaw> batch = new ArrayList<>();
    int readings, messages, places;
    /** The log could not be written whole (the disk full): known once closed. */
    boolean writeFailed;

    Timeline(ModemSession session, List<Places.Fix> fixes, long firstReading, long lastReading) {
        this.session = session;
        // The last fix before the first reading (under a minute old), then those over the readings' time.
        List<Places.Fix> kept = new ArrayList<>();
        Places.Fix lead = null;
        for (Places.Fix fix : fixes) {
            if (fix.ms() >= firstReading - PLACE_LEAD_MS && fix.ms() <= firstReading) lead = fix;
            else if (fix.ms() > firstReading && fix.ms() <= lastReading) kept.add(fix);
        }
        if (lead != null) kept.add(0, lead);
        this.fixes = kept;
    }

    void signal(QcLogRaw raw) {
        if (raw.getAt() <= 0) return;
        pending.add(new Event(raw.getAt(), 0, raw, null, null, null));
    }

    /** A script step's line or, with [forcing], a change to the modem's settings, of the SIM in [slot] (−1: of none). */
    void line(long at, int slot, String text, boolean forcing) {
        pending.add(new Event(at, 0, null, null, null, forcing ? s -> s.addNote(at, slot, text) : s -> s.addApp(at, slot, text)));
    }

    void reading(long at, LogRecord record, Reading reading) {
        pending.add(new Event(at, 1, null, record, reading, null));
    }

    void reading(Reading.Cells cells) {
        pending.add(new Event(cells.getSnapshot().getTakenAt(), 1, null, null, cells, null));
    }

    /** Everything up to [now] − [SETTLE_MS] goes in. */
    void settle(long now) {
        if (pending.size() < 256) return;
        emit(now - SETTLE_MS);
    }

    private void emit(long upTo) {
        pending.sort((a, b) -> a.at != b.at ? Long.compare(a.at, b.at) : Integer.compare(a.order, b.order));
        int i = 0;
        for (; i < pending.size(); i++) {
            Event e = pending.get(i);
            if (e.at > upTo) break;
            put(e);
        }
        if (i > 0) pending = new ArrayList<>(pending.subList(i, pending.size()));
    }

    private void put(Event e) {
        while (fixAt < fixes.size() && fixes.get(fixAt).ms() <= e.at) {
            flushSignals();
            Places.Fix fix = fixes.get(fixAt++);
            session.addPlace(fix.ms(), new LatLon(fix.lat(), fix.lon()));
            places++;
        }
        if (e.signal != null) {
            batch.add(e.signal);
            messages++;
            return;
        }
        flushSignals();
        if (e.line != null) {
            e.line.accept(session);
            return;
        }
        if (e.record != null) session.addReading(e.record, e.reading);
        else session.addReading((Reading.Cells) e.reading);
        readings++;
        // The session packs and writes its chunks on a thread of its own, which a log read from a file outruns (a live
        // one comes a second at a time): the records wait in memory for it — a log of hours has millions of items,
        // past 2 GB. Waited for now and then, it keeps up, and close() has little left to write.
        if (readings % DRAIN_EVERY == 0) session.drain$app();
    }

    /** Readings between two waits for the session's writer. */
    private static final int DRAIN_EVERY = 200;

    private void flushSignals() {
        if (batch.isEmpty()) return;
        session.addSignals(new ArrayList<>(batch));
        batch.clear();
    }

    @Override
    public void close() {
        try {
            emit(Long.MAX_VALUE);
            flushSignals();
            while (fixAt < fixes.size()) {
                Places.Fix fix = fixes.get(fixAt++);
                session.addPlace(fix.ms(), new LatLon(fix.lat(), fix.lon()));
                places++;
            }
        } finally {
            session.close();
            writeFailed = session.getWriteFailed();
        }
    }
}
