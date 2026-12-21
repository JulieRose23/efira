package efira.raw;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.stream.Collectors;

/**
 * Raw logs packed, for the planned inputs ({@link Inputs#planned}): a ZIP of one log's raw files and their sidecars
 * (.idx, .gpx), or a folder's parts compressed one by one (.qmdl2.gz…), unpacked into folders of their own and removed
 * on close. A ZIP with anything else in it (an iPhone's sysdiagnose or log archive, other files) is not a raw one.
 * The files keep their own names, made safe here: what tells one log's numbered parts from several logs is in them
 * (ShannonRaw.oneLog). No member's path is ever used as one.
 */
final class Archives implements AutoCloseable {
    private static final Pattern RAW = Pattern.compile(".*\\.(qmdl2?|qdss|sdm(?:raw)?|muxz|muxraw|dlf|hdf|isf)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SIDE = Pattern.compile(".*\\.(idx|gpx)$", Pattern.CASE_INSENSITIVE);
    /** Windows' device names: a file may not be called so, whatever follows a dot («con.qmdl», «LPT1 .idx»). */
    private static final Pattern DEVICE = Pattern.compile("(?i)(con|prn|aux|nul|com[0-9\u00b9\u00b2\u00b3]|lpt[0-9\u00b9\u00b2\u00b3]) *(\\..*)?");
    /** Characters no Windows file name has (besides the controls). */
    private static final String RESERVED = "<>:\"/\\|?*";
    /** A file name here at the most, with its extension: well under any file system's 255. */
    static final int NAME_MOST = 120;
    private static final String LIMIT = "not enough space to unpack the raw logs, or they exceed 64 GiB";
    private static final long MAX = 64L << 30;
    private static final int MAX_ENTRIES = 4096;
    private final List<Path> work = new ArrayList<>();
    private final byte[] buffer = new byte[128 * 1024];
    private long remaining = MAX;
    private final Path tempParent;

    Archives(Path tempParent) { this.tempParent = tempParent; }

    static boolean gzip(Path p) {
        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".gz") && RAW.matcher(name.substring(0, name.length() - 3)).matches();
    }

    /**
     * The ZIP with its names in UTF-8 (flagged so, or as most archivers write them); else read as single bytes. A name
     * in an older archiver's code page (CP866, CP437) is no UTF-8, and Java then refuses the whole file as it opens it
     * («invalid CEN header (bad entry name)»). Read as ISO-8859-1 such a name is garbled but its ASCII — the
     * extension — stays; flagged UTF-8 names stay UTF-8 either way.
     */
    static ZipFile open(Path p) throws IOException {
        try {
            return new ZipFile(p.toFile());
        } catch (ZipException notUtf8) {
            return new ZipFile(p.toFile(), StandardCharsets.ISO_8859_1);
        }
    }

    private static List<ZipEntry> select(ZipFile zip) {
        if (zip.size() > MAX_ENTRIES) return List.of();
        boolean hasRaw = false;
        List<ZipEntry> selected = new ArrayList<>();
        for (var it = zip.entries(); it.hasMoreElements();) {
            ZipEntry e = it.nextElement();
            String path = e.getName().replace('\\','/').toLowerCase(Locale.ROOT);
            if (path.startsWith("__macosx/") || path.endsWith(".ds_store")) continue;
            // System archives must go to the iPhone opener, even with embedded .qdss files.
            if (path.contains("sysdiagnose") || path.contains("baseband") || path.contains("logarchive")
                    || path.contains("log-bb-") || path.contains("tracev3")) return List.of();
            if (e.isDirectory()) continue;
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (name.startsWith("._")) continue;
            boolean primary = RAW.matcher(name).matches();
            if (!primary && !SIDE.matcher(name).matches()) return List.of();
            hasRaw |= primary;
            selected.add(e);
        }
        selected.sort(Comparator.comparing(ZipEntry::getName));
        return hasRaw ? selected : List.of();
    }

    static boolean rawZip(Path p) {
        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".zip") || name.contains("sysdiagnose")) return false;
        try (ZipFile zip = open(p)) { return !select(zip).isEmpty(); }
        catch (IOException | IllegalArgumentException bad) { return false; }
    }

    /**
     * A member's own file name, as it can be one here: control and reserved characters (separators, «:», «*»…) as «_»,
     * a Windows device name with «_» before it, no dot or space at the end, at most [NAME_MOST] characters with the
     * end kept (a part's number is there). The extension the patterns matched stays.
     */
    static String fileName(String member) {
        StringBuilder safe = new StringBuilder(member.length());
        member.codePoints().forEach(c -> safe.appendCodePoint(c < 0x20 || (c >= 0x7F && c <= 0x9F) || RESERVED.indexOf(c) >= 0 ? '_' : c));
        String name = safe.toString().replaceAll("[. ]+$", "");
        if (DEVICE.matcher(name).matches()) name = "_" + name;
        if (name.length() > NAME_MOST) {
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 && name.length() - dot <= 16 ? name.substring(dot) : "";
            String stem = name.substring(0, name.length() - ext.length());
            int from = stem.length() - (NAME_MOST - ext.length());
            if (Character.isLowSurrogate(stem.charAt(from))) from++;
            name = stem.substring(from) + ext;
        }
        return name.isEmpty() || name.equals(".") || name.equals("..") ? "_" : name;
    }

    /** [name], else «name (2)», «name (3)»… before the extension: the first not taken yet, case aside. */
    static String unique(String name, Set<String> taken) {
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        String candidate = name;
        for (int n = 2; !taken.add(candidate.toLowerCase(Locale.ROOT)); n++) candidate = stem + " (" + n + ")" + ext;
        return candidate;
    }

    private Path workspace() throws IOException {
        Path dir = Files.createTempDirectory(tempParent, "efira-archive-");
        work.add(dir);
        long usable = Files.getFileStore(dir).getUsableSpace();
        if (usable > 0) remaining = Math.min(remaining, Math.max(0, usable - (256L << 20)));
        return dir;
    }

    private void copy(InputStream input, Path output, FileTime mtime, ZipEntry entry) throws Exception {
        CRC32 crc = new CRC32();
        long size = 0;
        if (entry != null && entry.getSize() > remaining) throw new Open.Refused(LIMIT);
        try (OutputStream out = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW)) {
            for (int n; (n = input.read(buffer)) != -1;) {
                if ((remaining -= n) < 0) throw new Open.Refused(LIMIT);
                if (entry != null) crc.update(buffer, 0, n);
                size += n;
                out.write(buffer,0,n);
            }
        }
        if (entry != null && (size != entry.getSize() || crc.getValue() != entry.getCrc()))
            throw new Open.Refused("invalid raw ZIP: checksum or length mismatch");
        if (mtime != null) Files.setLastModifiedTime(output, mtime);
    }

    private void unzip(Path archive, List<Path> result) throws Exception {
        try (ZipFile zip = open(archive)) {
            List<ZipEntry> selected = select(zip);
            if (selected.isEmpty()) throw new Open.Refused("invalid raw ZIP: expected a single raw log and its sidecars");
            String folder = null;
            Set<String> members = new HashSet<>();
            Set<String> taken = new HashSet<>();
            Path dir = workspace();
            for (ZipEntry e : selected) {
                String full = e.getName().replace('\\','/');
                if (full.startsWith("/") || full.contains(":") || full.indexOf('\0') >= 0 ||
                    Arrays.asList(full.split("/")).contains(".."))
                    throw new Open.Refused("invalid raw ZIP: unsafe member name");
                int sep = full.lastIndexOf('/');
                String member = full.substring(sep + 1);
                if (RAW.matcher(member).matches()) {
                    String parent = full.substring(0,sep+1);
                    if (folder != null && !folder.equals(parent)) throw new Open.Refused(ShannonRaw.SEVERAL);
                    folder = parent;
                }
                if (!members.add(full.toLowerCase(Locale.ROOT))) throw new Open.Refused("invalid raw ZIP: duplicate member name");
                Path out = dir.resolve(unique(fileName(member), taken));
                // One name in this folder, never a path: not above it, not a stream, drive or link.
                if (!dir.equals(out.getParent()) || !out.normalize().equals(out)) throw new Open.Refused("invalid raw ZIP: unsafe member name");
                try (var in = zip.getInputStream(e)) { copy(in, out, e.getLastModifiedTime(), e); }
                result.add(out);
            }
        } catch (ZipException | EOFException | IllegalArgumentException bad) {
            throw new Open.Refused("invalid raw ZIP: corrupt or incomplete data");
        }
    }

    List<Path> expand(List<Path> inputs) throws Exception {
        List<Path> result = new ArrayList<>();
        for (Path file : inputs) {
            if (Files.isDirectory(file)) {
                List<Path> files;
                try (var listed = Files.list(file)) {
                    files = listed.filter(Inputs::listed).sorted(Inputs.BY_NAME).collect(Collectors.toList());
                }
                if (files.stream().noneMatch(Archives::gzip)) { result.add(file); continue; }
                for (Path child : files) {
                    if (gzip(child)) {
                        String original = child.getFileName().toString();
                        Path out = workspace().resolve(original.substring(0, original.length()-3));
                        try (var stream = Files.newInputStream(child); var in = new GZIPInputStream(stream, 65536)) {
                            copy(in, out, Files.getLastModifiedTime(child), null);
                        } catch (ZipException | EOFException bad) {
                            throw new Open.Refused("invalid raw gzip: corrupt or incomplete data");
                        }
                        result.add(out);
                    } else {
                        Detect.Kind type = Detect.of(child);
                        if (type.raw() || type == Detect.Kind.IDX || type == Detect.Kind.GPX) result.add(child);
                    }
                }
            } else if (rawZip(file)) unzip(file, result);
            else result.add(file);
        }
        return new ArrayList<>(new LinkedHashSet<>(result));
    }

    @Override public void close() {
        for (Path dir : work) Open.deleteTree(dir);
    }
}
