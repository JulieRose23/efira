package efira.raw;

import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import java.util.stream.Collectors;

/** Resolve a dropped phone log directory before handing it to the existing converter.
 * Follow no nested symlinks. As in the other desktop client, stop at the first
 * directory containing raw files, not at every part below it. */
final class WindowsInputs {
    private int checked, visited;
    private final List<Path> matches = new ArrayList<>();
    private boolean exhausted() { return checked >= 400 || visited >= 400 || matches.size() >= 2; }
    private void scan(Path dir, int depth) throws IOException {
        if (exhausted()) return;
        visited++;
        List<Path> children = new ArrayList<>();
        try (Stream<Path> listed = Files.list(dir)) {
            for (Path child : listed.sorted(Inputs.BY_NAME).collect(Collectors.toList())) {
                if (exhausted()) return;
                String name = child.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.startsWith(".") || Files.isSymbolicLink(child)) continue;
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    if (depth < 4 && !name.matches(".*\\.(app|bundle|framework)$")) children.add(child);
                } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                    checked++;
                    try {
                        if (Archives.gzip(child) || Detect.of(child).raw()) { matches.add(dir); return; }
                    } catch (IOException ignored) { /* unreadable sibling */ }
                }
            }
        }
        for (Path child : children) {
            if (exhausted()) break;
            try { scan(child, depth + 1); }
            catch (AccessDeniedException ignored) { /* protected system folder */ }
        }
    }

    static String kind(Path dir) throws IOException {
        WindowsInputs found = new WindowsInputs();
        found.scan(dir, 0);
        return found.matches.size() == 1 ? Inputs.folderKind(found.matches.get(0)) : "folder";
    }

    static List<Path> resolve(List<Path> inputs) throws IOException, Open.Refused {
        List<Path> result = new ArrayList<>();
        for (Path file : inputs) {
            if (!Files.isDirectory(file)) { result.add(file); continue; }
            WindowsInputs found = new WindowsInputs();
            found.scan(file, 0);
            if (found.matches.isEmpty()) throw new Open.Refused("no raw modem log in " + file.getFileName());
            if (found.matches.size() > 1) throw new Open.Refused("several logs among the files: open them one at a time");
            result.add(found.matches.get(0));
        }
        return result;
    }
}
