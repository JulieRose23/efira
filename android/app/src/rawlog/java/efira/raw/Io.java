package efira.raw;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The stream and file calls of Java 9–11 the converter makes, written out: Android 9 (API 28), where the phone app runs
 * the converter itself, has none of InputStream's readNBytes, skipNBytes and readAllBytes, nor Files' readString and
 * writeString. They behave as the JDK's do.
 */
final class Io {
    private Io() {
    }

    /** Up to [n] bytes, fewer only where the stream ends; read a piece at a time, so a length read wrong costs no more. */
    static byte[] read(InputStream in, int n) throws IOException {
        if (n <= 1 << 16) {
            byte[] b = new byte[n];
            int got = read(in, b, 0, n);
            return got == n ? b : java.util.Arrays.copyOf(b, got);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 16);
        byte[] piece = new byte[1 << 16];
        int left = n;
        while (left > 0) {
            int got = in.read(piece, 0, Math.min(piece.length, left));
            if (got < 0) break;
            out.write(piece, 0, got);
            left -= got;
        }
        return out.toByteArray();
    }

    /** Reads into [b] until [len] bytes or the stream's end; how many were read. */
    static int read(InputStream in, byte[] b, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int got = in.read(b, off + total, len - total);
            if (got < 0) break;
            total += got;
        }
        return total;
    }

    /** Skips exactly [n] bytes; EOFException where the stream ends before. */
    static void skip(InputStream in, long n) throws IOException {
        while (n > 0) {
            long skipped = in.skip(n);
            if (skipped > 0) {
                n -= skipped;
            } else if (in.read() < 0) {
                throw new EOFException();
            } else {
                n--;
            }
        }
    }

    /** The rest of the stream. */
    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] piece = new byte[1 << 13];
        for (int got; (got = in.read(piece)) > 0; ) out.write(piece, 0, got);
        return out.toByteArray();
    }

    /** [file] as UTF-8 text (a byte that is no UTF-8 becomes U+FFFD). */
    static String text(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** [text] into [file] as UTF-8, in place of what it held. */
    static void write(Path file, CharSequence text) throws IOException {
        Files.write(file, text.toString().getBytes(StandardCharsets.UTF_8));
    }
}
