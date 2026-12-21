package efira.raw;

import java.io.PrintStream;
import java.util.Locale;

/** «P <0..1>» lines on the converter's output: at most every 100 ms, and only when the number moved. */
final class Progress {
    private final PrintStream out;
    private double told = -1;
    private long toldAt;

    Progress(PrintStream out) {
        this.out = out;
    }

    synchronized void at(double fraction) {
        double f = Math.max(0, Math.min(1, fraction));
        if (f < told + 0.001) return;
        long now = System.nanoTime();
        if (told >= 0 && f < 1 && now - toldAt < 100_000_000L) return;
        told = f;
        toldAt = now;
        out.printf(Locale.ROOT, "P %.3f%n", f);
        out.flush();
    }
}
