package efira.raw;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The DIAG packets of a QDSS trace (a diag_mdlog .qdss after its head; an iPhone's baseband trace), read as it streams
 * by — the Mac app's QdssTrace.packets (and the website's qdssPackets) step for step, without the whole trace in memory:
 *
 * <ol>
 *   <li>CoreSight formatter frames (16 bytes: 15 data or ID bytes and the aux byte) → the bytes of trace ID 50;</li>
 *   <li>those in 16-byte units, the first byte [channel:3][start:1][type:4] (3 data); where the units start is the
 *       offset whose every 16th byte is most often a unit's head, over the stream's first 4 MB;</li>
 *   <li>a start unit is [hdr][flags][u16 length][12 bytes], the packet length + 4 bytes + as many as flags 0x40, 0x20,
 *       0x10 say; while 240 or more remain, groups of 15 units [hdr][15 bytes] whose first byte is displaced into a
 *       16th unit; then units of 12 bytes after three zeros, and a last one under 12 with its 4-byte words in reverse.
 *       Flags & 7: 1 a whole packet, 3 / 4 / 5 its first, middle, last part. A packet whose first word is not zero is a
 *       text trace, left out.</li>
 * </ol>
 * Kept: logs (0x10), events (0x60) and async logs (0x9E), each with its SIM header (0x98…) in front where it has one.
 */
final class Qdss implements QcPackets.Source {
    private static final int DIAG_ID = 50;
    private static final int SCAN = 4_000_000;

    private final InputStream in;
    private final byte[] frames = new byte[1 << 20];
    /** The ID-50 stream not yet taken in units. */
    private byte[] st = new byte[SCAN + (1 << 21)];
    private int stFrom, stTo;
    private int cur;
    private int offset = -1;
    private boolean ended;
    private final ArrayDeque<byte[]> out = new ArrayDeque<>();
    private final Map<Integer, Packet> state = new HashMap<>();
    private final Map<Integer, List<byte[]>> pieces = new HashMap<>();

    Qdss(InputStream in) {
        this.in = in;
    }

    @Override
    public byte[] next() throws IOException {
        while (out.isEmpty()) {
            if (ended) return null;
            fill();
        }
        return out.poll();
    }

    /** A megabyte of frames more, taken apart as far as whole units go. */
    private void fill() throws IOException {
        int n = Io.read(in, frames, 0, frames.length);
        if (n < 16) ended = true;
        int whole = n - n % 16;
        if (stTo + whole + 16 > st.length) {
            // Slide what is left to the front, or grow (only while the offset is not known yet).
            if (stFrom > 0) {
                System.arraycopy(st, stFrom, st, 0, stTo - stFrom);
                stTo -= stFrom;
                stFrom = 0;
            }
            if (stTo + whole + 16 > st.length) st = java.util.Arrays.copyOf(st, Math.max(st.length * 2, stTo + whole + 16));
        }
        for (int k = 0; k + 16 <= whole; k += 16) deformat(k);
        if (offset < 0) {
            if (stTo - stFrom < SCAN && !ended) return;
            offset = alignment();
            stFrom += offset;
        }
        units();
    }

    private void deformat(int k) {
        byte[] f = frames;
        int aux = f[k + 15] & 0xFF;
        for (int i = 0; i < 8; i++) {
            int even = f[k + 2 * i] & 0xFF;
            byte odd = i < 7 ? f[k + 2 * i + 1] : 0;
            if ((even & 1) != 0) {
                int id = even >> 1;
                if ((aux >> i & 1) != 0) {
                    if (i < 7 && cur == DIAG_ID) st[stTo++] = odd;
                    cur = id;
                } else {
                    cur = id;
                    if (i < 7 && cur == DIAG_ID) st[stTo++] = odd;
                }
            } else {
                if (cur == DIAG_ID) st[stTo++] = (byte) (even | (aux >> i & 1));
                if (i < 7 && cur == DIAG_ID) st[stTo++] = odd;
            }
        }
    }

    private int alignment() {
        int best = -1, at = 0;
        int scan = Math.min(stTo - stFrom, SCAN);
        for (int r = 0; r < 16; r++) {
            int good = 0;
            for (int j = stFrom + r; j < stFrom + scan; j += 16) {
                int t = st[j] & 15;
                if (t == 2 || t == 3) good++;
            }
            if (good > best) {
                best = good;
                at = r;
            }
        }
        return at;
    }

    private static final class Packet {
        final int flag, total;
        final byte[] data;
        int len;
        /** The held units' 15 bytes each, until the 16th unit brings their displaced first bytes. */
        final List<byte[]> group = new ArrayList<>(15);

        Packet(int flag, int total) {
            this.flag = flag;
            this.total = total;
            this.data = new byte[total + 16];
        }

        void add(byte[] from, int at, int count) {
            int room = Math.max(0, Math.min(count, data.length - len));
            if (room > 0) System.arraycopy(from, at, data, len, room);
            len += count;
        }
    }

    private void units() {
        int u = stFrom;
        for (; u + 16 <= stTo; u += 16) {
            int h = st[u] & 0xFF;
            if ((h & 15) != 3) continue;
            int ch = h >> 5;
            Packet s;
            if ((h & 0x10) != 0) {
                int flag = st[u + 1] & 0xFF;
                int size = Detect.u16(st, u + 2) + 4 + (flag >> 4 & 7);
                s = new Packet(flag, size);
                s.add(st, u + 4, 12);
                state.put(ch, s);
            } else {
                s = state.get(ch);
                if (s == null) continue;
                if (!s.group.isEmpty() || s.total - s.len >= 240) {
                    if (s.group.size() < 15) {
                        s.group.add(java.util.Arrays.copyOfRange(st, u + 1, u + 16));
                    } else {
                        for (int i = 0; i < 15; i++) {
                            if (s.len < s.data.length) s.data[s.len] = st[u + 1 + i];
                            s.len++;
                            s.add(s.group.get(i), 0, 15);
                        }
                        s.group.clear();
                    }
                } else if (s.total - s.len < 12) {
                    int left = s.total - s.len;
                    int words = (left + 3) >> 2;
                    byte[] turned = new byte[words * 4];
                    for (int i = 0; i < words; i++) {
                        for (int b = 0; b < 4; b++) turned[(words - 1 - i) * 4 + b] = st[u + 4 + 4 * i + b];
                    }
                    s.add(turned, 0, left);
                } else {
                    s.add(st, u + 4, 12);
                }
            }
            if (s.len < s.total || !s.group.isEmpty()) continue;
            state.remove(ch);
            if (s.data[0] != 0 || s.data[1] != 0 || s.data[2] != 0 || s.data[3] != 0) continue;
            int skip = 4 + (s.flag >> 4 & 7);
            byte[] data = skip < s.total ? java.util.Arrays.copyOfRange(s.data, skip, s.total) : new byte[0];
            switch (s.flag & 7) {
                case 1 -> keep(data);
                case 3 -> {
                    List<byte[]> parts = new ArrayList<>();
                    parts.add(data);
                    pieces.put(ch, parts);
                }
                case 4, 5 -> {
                    List<byte[]> parts = pieces.get(ch);
                    if (parts == null) break;
                    parts.add(data);
                    if ((s.flag & 7) == 5) {
                        pieces.remove(ch);
                        int total = 0;
                        for (byte[] p : parts) total += p.length;
                        byte[] joined = new byte[total];
                        int at = 0;
                        for (byte[] p : parts) {
                            System.arraycopy(p, 0, joined, at, p.length);
                            at += p.length;
                        }
                        keep(joined);
                    }
                }
                default -> {
                }
            }
        }
        stFrom = u;
    }

    private void keep(byte[] d) {
        int q = d.length >= 8 && (d[0] & 0xFF) == 0x98 ? 8 : 0;
        if (d.length <= q) return;
        int c = d[q] & 0xFF;
        if (c == 0x10 || c == 0x60 || c == 0x9E) out.add(d);
    }
}
