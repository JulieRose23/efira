package efira.raw;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.stream.Collectors;

/**
 * What was given to open, sorted out: the raw logs by kind (each kind's parts in name order), the tracks (.gpx), a
 * .sdmraw's time anchors (.idx: the one named as it is, or the one lying beside it). A folder stands for the raw logs
 * in it (an MDLog folder's .muxz parts, a diag_mdlog folder's .qmdl2 and .qdss parts) and its tracks; its other files
 * (MediaTek's databases, the .qdb, the data path's .adplv7) are not read.
 */
final class Inputs {
    /**
     * What was given is planned here ({@link Request} sets it): a folder stands for the one folder at or below it that
     * holds raw logs ({@link WindowsInputs}), raw ZIPs and compressed parts are unpacked ({@link Archives}), a folder's
     * hidden files and links are not read. Otherwise the caller has sorted out what it gives: taken as it is.
     */
    static volatile boolean planned;

    final Map<Detect.Kind, List<Path>> raw = new TreeMap<>();
    final List<Path> tracks = new ArrayList<>();
    final List<Path> anchors = new ArrayList<>();
    final List<String> skipped = new ArrayList<>();
    /** The .trp among them, opened ({@link Open} does): its phone tells the maker. */
    Trp trp;
    /** The .log among them, its head read ({@link Open} does): it names the modem. */
    FieldLog log;

    static Inputs of(List<Path> given) throws IOException {
        Inputs inputs = new Inputs();
        for (Path path : given) {
            if (Files.isDirectory(path)) {
                try (Stream<Path> listed = Files.list(path)) {
                    for (Path file : listed.filter(Inputs::listed).sorted(BY_NAME).collect(Collectors.toList())) inputs.add(file, false);
                }
            } else {
                inputs.add(path, true);
            }
        }
        for (List<Path> parts : inputs.raw.values()) parts.sort(BY_NAME);
        // A .sdmraw's .idx beside it, named as it is.
        for (Path file : inputs.raw.getOrDefault(Detect.Kind.SDMRAW, List.of())) {
            String name = file.getFileName().toString();
            int dot = name.lastIndexOf('.');
            Path idx = file.resolveSibling((dot > 0 ? name.substring(0, dot) : name) + ".idx");
            boolean there = planned ? Files.isRegularFile(idx, LinkOption.NOFOLLOW_LINKS) : Files.isRegularFile(idx);
            if (there && !inputs.anchors.contains(idx)) inputs.anchors.add(idx);
        }
        return inputs;
    }

    /** A folder's file that is read: planned, not a hidden one nor a link. */
    static boolean listed(Path p) {
        if (!planned) return Files.isRegularFile(p);
        return !p.getFileName().toString().startsWith(".") && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS);
    }

    private void add(Path file, boolean named) throws IOException {
        Detect.Kind kind = Detect.of(file);
        if (kind.raw()) raw.computeIfAbsent(kind, k -> new ArrayList<>()).add(file);
        else if (kind == Detect.Kind.GPX) tracks.add(file);
        else if (kind == Detect.Kind.IDX) anchors.add(file);
        else if (named) skipped.add(file.getFileName() + " (" + kind.word() + ")");
    }

    /** The vendor all the raw logs are of; null when none, "mixed" when they are of more than one. */
    String vendor() {
        String vendor = null;
        for (Detect.Kind kind : raw.keySet()) {
            String v = vendor(kind);
            if (vendor == null) vendor = v;
            else if (!vendor.equals(v)) return "mixed";
        }
        return vendor;
    }

    private String vendor(Detect.Kind kind) {
        if (kind == Detect.Kind.LOG) return log != null && log.vendor != null ? log.vendor : "log";
        if (kind != Detect.Kind.TRP) return kind.vendor();
        return trp != null && trp.phone != null ? trp.phone.vendor() : "trp";
    }

    long bytes() throws IOException {
        long total = 0;
        for (List<Path> parts : raw.values()) for (Path p : parts) total += Files.size(p);
        return total;
    }

    /** The kinds, as words: "qdss+qmdl2". */
    String kinds() {
        StringBuilder out = new StringBuilder();
        for (Detect.Kind kind : raw.keySet()) out.append(out.length() == 0 ? "" : "+").append(kind.word());
        return out.toString();
    }

    Map<Detect.Kind, List<Path>> of(String vendor) {
        Map<Detect.Kind, List<Path>> out = new LinkedHashMap<>();
        raw.forEach((kind, parts) -> {
            if (vendor.equals(vendor(kind))) out.put(kind, parts);
        });
        return out;
    }

    /** A folder as Detect prints it: what raw logs are in it ("mdlog" for .muxz parts), else "folder". */
    static String folderKind(Path folder) throws IOException {
        Inputs inputs = of(List.of(folder));
        if (inputs.raw.isEmpty()) return "folder";
        if (inputs.raw.containsKey(Detect.Kind.MUXZ)) return "mdlog";
        return inputs.kinds();
    }

    static final Comparator<Path> BY_NAME = Comparator.comparing(p -> p.getFileName().toString());
}
