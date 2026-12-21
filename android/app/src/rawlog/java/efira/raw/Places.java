package efira.raw;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where the phone was, for a raw log that has no places of its own: the fixes of GPX tracks (any tracker's), each a
 * point with a time — {@code <trkpt lat lon>} (also {@code rtept}, {@code wpt}) with its {@code <time>}. A point
 * without a time, or off the Earth, or at 0, 0, is left out. Read with plain text matching: the Mac's Java runtime has
 * no XML module.
 */
final class Places {
    record Fix(long ms, double lat, double lon) {
    }

    private static final Pattern POINT = Pattern.compile("<(trkpt|rtept|wpt)\\b([^>]*)>(.*?)</\\1>", Pattern.DOTALL);
    private static final Pattern LAT = Pattern.compile("\\blat\\s*=\\s*[\"']([-+0-9.eE]+)[\"']");
    private static final Pattern LON = Pattern.compile("\\blon\\s*=\\s*[\"']([-+0-9.eE]+)[\"']");
    private static final Pattern TIME = Pattern.compile("<time>\\s*([^<\\s]+)\\s*</time>");

    static List<Fix> read(List<Path> tracks) throws IOException {
        List<Fix> out = new ArrayList<>();
        for (Path track : tracks) out.addAll(of(Io.text(track)));
        out.sort((a, b) -> Long.compare(a.ms, b.ms));
        return out;
    }

    /** The fixes of one track's [text], in time order. */
    static List<Fix> of(String text) {
        List<Fix> out = new ArrayList<>();
        Matcher point = POINT.matcher(text);
        while (point.find()) {
            Matcher lat = LAT.matcher(point.group(2));
            Matcher lon = LON.matcher(point.group(2));
            Matcher time = TIME.matcher(point.group(3));
            if (!lat.find() || !lon.find() || !time.find()) continue;
            try {
                double la = Double.parseDouble(lat.group(1));
                double lo = Double.parseDouble(lon.group(1));
                if (!Double.isFinite(la) || !Double.isFinite(lo) || Math.abs(la) > 90 || Math.abs(lo) > 180) continue;
                if (la == 0 && lo == 0) continue;
                long ms = OffsetDateTime.parse(time.group(1)).toInstant().toEpochMilli();
                out.add(new Fix(ms, la, lo));
            } catch (NumberFormatException | DateTimeParseException bad) {
                // not a fix
            }
        }
        out.sort((a, b) -> Long.compare(a.ms, b.ms));
        return out;
    }
}
