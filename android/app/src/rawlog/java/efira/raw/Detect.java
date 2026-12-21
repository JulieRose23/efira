package efira.raw;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/**
 * What a file is, by its first bytes (the first 64 KB), not by its name: a modem log of Efira's own, or one of the raw
 * logs the converter reads. The Mac app mirrors this table in Swift; keep the two the same.
 *
 * <pre>
 *   "UKMLOG"                                   mlog     Efira's own modem log (opened as it is, not converted)
 *   21 4E 53 47, as it is or gzipped           log      a .log with modem packets ({@link FieldLog})
 *   1F 8B, a Qualcomm log inside               that log's kind (read as it is, packed)
 *   1F 8B (any other)                          gzip     an iPhone sysdiagnose (its own opener)
 *   "EFIRADG1"                                 ediag    Efira's DIAG trace container (the iPhone path's)
 *   "MUZ" 1A                                   muxz     MediaTek's own modem log (an MDLog folder's parts)
 *   AC CA EF 10, len, kind, xor of the three   muxraw   MediaTek logger frames (Efira's export of a Dimensity)
 *   AE CD E8 F4 AC CA                          mdmon    md_monitor traps (Efira's export of a Helio without the agent)
 *   u32 L (16 B…64 KB), byte 4 in 1…8, "modem" in the head, no whole HDLC frame at byte 0 (a .qmdl of two SIMs begins
 *     98 01 00 00 and the SIM, and its first packet can say "modem"), then
 *     HDLC frames with good CRCs               qmdl2    Qualcomm diag_mdlog
 *     anything else                            qdss     Qualcomm diag_mdlog's QDSS trace (CoreSight frames)
 *   7F [u16 l1] 0 [u16 l2 = l1 − 3] … 7E, A0/A1 at 8, three in a row
 *                                              sdmraw   Shannon DM port frames
 *   [u16 len][39 7F]…, three records in a row  sdm      Samsung's own Shannon log (48-bit wall time per record)
 *   HDLC frames with good CRCs (or 7E 01 len … 7E)
 *                                              qmdl     Qualcomm DIAG
 *   [u16 len ≥ 12][u16 code][u64 DIAG time of 2015…2040, or 0], one after another, four with a time
 *                                              dlf      Qualcomm DIAG records without framing
 *   "PK" 03 04, named .trp                     trp      a package with its phones' modem packets ({@link Trp})
 *   by name only: .isf (not readable: closed format), .hdf (Qualcomm, read by its records' own two lengths)
 *   text: "&lt;gpx" → gpx (places); "&lt;seconds&gt;.&lt;ms&gt; &lt;offset&gt;" lines → idx (a .sdmraw's time anchors)
 * </pre>
 *
 * {@code java -cp efira-raw.jar efira.raw.Detect <file>…}: prints the kind of each ("unknown" when none). Planned
 * ({@link Inputs#planned}), a folder is told by the one folder at or below it with raw logs, and a .zip of raw logs
 * is "rawzip".
 */
public final class Detect {
    private Detect() {
    }

    public enum Kind {
        MLOG, GZIP, EDIAG, MUXZ, MUXRAW, MDMON, QMDL2, QDSS, SDMRAW, SDM, QMDL, DLF, HDF, TRP, LOG, ISF, GPX, IDX, UNKNOWN;

        public String word() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** Whose modem writes it; null for what tells no maker by itself (a .trp: its phone's, {@link Inputs#trp}; a .log: its head's). */
        public String vendor() {
            return switch (this) {
                case QMDL, QMDL2, QDSS, DLF, HDF, EDIAG, ISF -> "qualcomm";
                case SDMRAW, SDM -> "shannon";
                case MUXZ, MUXRAW, MDMON -> "mediatek";
                default -> null;
            };
        }

        /** A raw modem log the converter makes a modem log of. */
        public boolean raw() {
            return switch (this) {
                case QMDL, QMDL2, QDSS, DLF, HDF, TRP, LOG, SDMRAW, SDM, MUXZ, MUXRAW, MDMON -> true;
                default -> false;
            };
        }
    }

    static final int HEAD = 64 << 10;

    public static Kind of(Path file) throws IOException {
        if (Files.isDirectory(file)) return Kind.UNKNOWN;
        byte[] b;
        try (InputStream in = Files.newInputStream(file)) {
            b = Io.read(in, HEAD);
        }
        return of(b, Files.size(file), file.getFileName().toString());
    }

    /** [b]: the file's first bytes (up to 64 KB); [size]: the whole file's; [name]: for the kinds told by name only. */
    public static Kind of(byte[] b, long size, String name) {
        int n = b.length;
        String lower = name.toLowerCase(Locale.ROOT);
        if (starts(b, "UKMLOG")) return Kind.MLOG;
        if (FieldLog.is(b, n)) return Kind.LOG;
        if (n >= 2 && u8(b, 0) == 0x1F && u8(b, 1) == 0x8B) return packed(b, lower);
        if (starts(b, "EFIRADG1")) return Kind.EDIAG;
        if (lower.endsWith(".trp") && n >= 4 && u32(b, 0) == 0x04034B50L) return Kind.TRP;
        if (n >= 4 && b[0] == 'M' && b[1] == 'U' && b[2] == 'Z' && b[3] == 0x1A) return Kind.MUXZ;
        if (n >= 16 && u32(b, 0) == 0x10EFCAACL && (u32(b, 0) ^ u32(b, 4) ^ u32(b, 8)) == u32(b, 12)) return Kind.MUXRAW;
        if (n >= 6 && u32(b, 0) == 0xF4E8CDAEL && u16(b, 4) == 0xCAAC) return Kind.MDMON;
        if (n >= 16) {
            long head = u32(b, 0);
            if (head >= 16 && head <= 65536 && head <= size && u8(b, 4) >= 1 && u8(b, 4) <= 8 && contains(b, (int) Math.min(head, n), "modem")
                    && !frameFirst(b, n)) {
                if (head < n && hdlc(b, (int) head, n, 3, n == size)) return Kind.QMDL2;
                return Kind.QDSS;
            }
        }
        if (sdmrawAt(b, n) >= 0) return Kind.SDMRAW;
        if (sdmAt(b, n) >= 0) return Kind.SDM;
        if (hdlc(b, 0, n, 3, n == size) || plainFrames(b, 0, n, 3)) return Kind.QMDL;
        if (dlf(b, 0, n, 4)) return Kind.DLF;
        if (lower.endsWith(".isf")) return Kind.ISF;
        if (lower.endsWith(".hdf")) return Kind.HDF;
        String text = new String(b, 0, Math.min(n, 4096), StandardCharsets.ISO_8859_1);
        if (text.contains("<gpx")) return Kind.GPX;
        if (text.matches("(?s)\\s*\\d{9,11}(\\.\\d{1,6})? \\d+\\r?\\n.*")) return Kind.IDX;
        return Kind.UNKNOWN;
    }

    /**
     * A gzipped file by what its head [b] inflates to: a Qualcomm log has its own kind, {@link QcPackets} inflates it as it
     * reads. All else is GZIP: a tar (an iPhone's sysdiagnose), and the other modems' logs, whose readers are programs
     * that take the file itself.
     */
    private static Kind packed(byte[] b, String name) {
        byte[] head = new byte[HEAD];
        int n = 0;
        boolean whole = false;
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(b), 4096)) {
            while (n < HEAD) {
                int got = in.read(head, n, HEAD - n);
                if (got < 0) {
                    whole = true;
                    break;
                }
                n += got;
            }
        } catch (IOException cut) {
            // [b] ends within the packed stream: what came out of it is enough, or it is no gzip
        }
        if (n >= 262 && new String(head, 257, 5, StandardCharsets.ISO_8859_1).equals("ustar")) return Kind.GZIP;
        Kind kind = of(Arrays.copyOf(head, n), whole ? n : Long.MAX_VALUE, name.endsWith(".gz") ? name.substring(0, name.length() - 3) : name);
        return switch (kind) {
            case QMDL, QMDL2, QDSS, DLF, HDF -> kind;
            default -> Kind.GZIP;
        };
    }

    // ── Qualcomm ──────────────────────────────────────────────────────────

    /** CRC-16/X.25 (DIAG's HDLC frames), table-driven. */
    static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i;
            for (int k = 0; k < 8; k++) c = (c & 1) != 0 ? (c >>> 1) ^ 0x8408 : c >>> 1;
            CRC[i] = c;
        }
    }

    static int crc(byte[] b, int from, int to) {
        int c = 0xFFFF;
        for (int i = from; i < to; i++) c = (c >>> 8) ^ CRC[(c ^ b[i]) & 0xFF];
        return ~c & 0xFFFF;
    }

    /** Whether [b] begins with a whole HDLC frame with a good CRC. */
    static boolean frameFirst(byte[] b, int n) {
        byte[] frame = new byte[n];
        int len = 0;
        for (int i = 0; i < n; i++) {
            int x = b[i] & 0xFF;
            if (x == 0x7E) return len >= 3 && crc(frame, 0, len - 2) == ((frame[len - 2] & 0xFF) | (frame[len - 1] & 0xFF) << 8);
            if (x == 0x7D && i + 1 < n) x = b[++i] & 0xFF ^ 0x20;
            frame[len++] = (byte) x;
        }
        return false;
    }

    /**
     * [count] HDLC frames in a row with good CRCs starting within the first 4 KB from [from] (empty frames between
     * them skipped; a file may begin with one or more partial or corrupt frames cut off before capture settled).
     */
    static boolean hdlc(byte[] b, int from, int to, int count, boolean whole) {
        byte[] frame = new byte[70_000];
        int limit = Math.min(to, from + 4096);
        int good = 0, bad = 0, len = 0;
        boolean escape = false;
        for (int i = from; i < to; i++) {
            int x = b[i] & 0xFF;
            if (x == 0x7E) {
                if (len == 0) continue;
                boolean ok = len >= 3 && crc(frame, 0, len - 2) == ((frame[len - 2] & 0xFF) | (frame[len - 1] & 0xFF) << 8);
                len = 0;
                escape = false;
                if (ok) {
                    if (++good >= count) return true;
                } else {
                    good = 0;
                    bad++;
                    if (bad > 1 && i + 1 >= limit) return false;
                }
                continue;
            }
            if (escape) {
                x ^= 0x20;
                escape = false;
            } else if (x == 0x7D) {
                escape = true;
                continue;
            }
            if (len == frame.length) {
                len = 0;
                escape = false;
                good = 0;
                bad++;
                if (bad > 1 && i + 1 >= limit) return false;
                continue;
            }
            frame[len++] = (byte) x;
        }
        // The bytes ran out first: a short file of whole frames is one too (at most one cut-off piece at the start).
        return good > 0 && whole && bad <= 1;
    }

    /** DIAG without HDLC: [7E][01][u16 length][packet][7E], [count] in a row. */
    static boolean plainFrames(byte[] b, int from, int to, int count) {
        int at = from;
        for (int k = 0; k < count; k++) {
            if (at + 4 > to || u8(b, at) != 0x7E || u8(b, at + 1) != 1) return false;
            int length = u16(b, at + 2);
            if (at + 4 + length + 1 > to || u8(b, at + 4 + length) != 0x7E) return false;
            at += 4 + length + 1;
        }
        return true;
    }

    static final long GPS_EPOCH_MS = 315_964_800_000L;
    static final long Y2015 = 1_420_070_400_000L, Y2040 = 2_208_988_800_000L;

    static long diagMs(long ts) {
        return GPS_EPOCH_MS + ((ts >>> 16) * 5 / 4);
    }

    /**
     * A DLF: records [u16 length ≥ 12][u16 code][u64 time] one after another from [from], their times of 2015…2040 or 0
     * (the recorder's own at a file's start, 0x1FEA…0x1FFD, and some of the modem's have none), until [count] had one.
     */
    static boolean dlf(byte[] b, int from, int to, int count) {
        int at = from;
        for (int timed = 0; timed < count; ) {
            if (at + 12 > to) return false;
            int length = u16(b, at);
            if (length < 12) return false;
            long ts = u64(b, at + 4);
            if (ts != 0) {
                long ms = diagMs(ts);
                if (ms < Y2015 || ms > Y2040) return false;
                timed++;
            }
            at += length;
        }
        return true;
    }

    // ── Shannon ───────────────────────────────────────────────────────────

    /** Where the first of three DM frames in a row starts within the first 4 KB; −1 when none. */
    static int sdmrawAt(byte[] b, int n) {
        for (int p = 0; p < Math.min(n, 4096); p++) {
            if (u8(b, p) != 0x7F) continue;
            int at = p, good = 0;
            while (good < 3) {
                int len = sdmFrame(b, at, n);
                if (len < 0) break;
                at += len;
                good++;
            }
            if (good >= 3 || good >= 1 && at == n) return p;
        }
        return -1;
    }

    /** A DM frame's length at [at] (7F … 7E), −1 when there is none. */
    static int sdmFrame(byte[] b, int at, int n) {
        if (at + 15 > n || u8(b, at) != 0x7F) return -1;
        int len1 = u16(b, at + 1), len2 = u16(b, at + 4);
        if (len1 < 13 || len2 + 3 != len1 || at + len1 + 2 > n) return -1;
        if (u8(b, at + 1 + len1) != 0x7E) return -1;
        int dir = u8(b, at + 8);
        if (dir != 0xA0 && dir != 0xA1) return -1;
        return len1 + 2;
    }

    /** Where the first of three Samsung log records in a row starts within the first 4 KB; −1 when none. */
    static int sdmAt(byte[] b, int n) {
        for (int p = 0; p + 4 <= Math.min(n, 4096); p++) {
            int at = p, good = 0;
            while (good < 3 && at + 4 <= n) {
                int len = u16(b, at);
                if (len < 17 || u16(b, at + 2) != 0x7F39) break;
                at += 2 + len;
                good++;
            }
            if (good >= 3 && at <= n || good >= 1 && at == n) return p;
        }
        return -1;
    }

    // ── Bytes ─────────────────────────────────────────────────────────────

    static boolean starts(byte[] b, String magic) {
        if (b.length < magic.length()) return false;
        for (int i = 0; i < magic.length(); i++) if (b[i] != (byte) magic.charAt(i)) return false;
        return true;
    }

    static boolean contains(byte[] b, int to, String text) {
        byte[] t = text.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int i = 0; i + t.length <= to; i++) {
            for (int k = 0; k < t.length; k++) if (b[i + k] != t[k]) continue outer;
            return true;
        }
        return false;
    }

    static int u8(byte[] b, int at) {
        return b[at] & 0xFF;
    }

    static int u16(byte[] b, int at) {
        return (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8;
    }

    static long u32(byte[] b, int at) {
        return (b[at] & 0xFFL) | (b[at + 1] & 0xFFL) << 8 | (b[at + 2] & 0xFFL) << 16 | (b[at + 3] & 0xFFL) << 24;
    }

    static long u64(byte[] b, int at) {
        return u32(b, at) | u32(b, at + 4) << 32;
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            System.err.println("usage: efira.raw.Detect <file>…");
            System.exit(2);
        }
        for (String name : args) {
            Path file = Paths.get(name);
            String kind;
            try {
                if (Files.isDirectory(file)) kind = Inputs.planned ? WindowsInputs.kind(file) : Inputs.folderKind(file);
                else if (Inputs.planned && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
                    kind = Archives.rawZip(file) ? "rawzip" : "unknown";
                else kind = of(file).word();
            } catch (IOException unreadable) {
                kind = "unreadable";
            }
            System.out.println(args.length == 1 ? kind : kind + "\t" + name);
        }
    }
}
