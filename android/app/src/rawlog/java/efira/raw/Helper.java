package efira.raw;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Running a reader built from a phone helper: its lines into a file, its «P <0..1>» (error stream) into the progress. */
final class Helper {
    private Helper() {
    }

    /** The reader running now (one at a time): stopped when the converter is told to stop. */
    static volatile Process current;

    /** Arguments a reader takes through --efira-args at the most. */
    static final int PIPED_MOST = 512;

    static void stop() {
        Process p = current;
        if (p != null) p.destroyForcibly();
    }

    static void run(List<String> command, Path lines, Progress progress, double from, double to) throws Exception {
        // A Windows command line holds at most 32K UTF-16 units, which a phone folder's parts can pass: then the
        // arguments go through the reader's stdin instead (--efira-args: a count, then each one's UTF-8 length and
        // bytes, big-endian).
        boolean piped = Open.WINDOWS && command.stream().mapToInt(s -> s.length() + 3).sum() > 24000;
        if (piped && command.size() - 1 > PIPED_MOST) throw new Open.Refused("too many log parts");
        ProcessBuilder builder = new ProcessBuilder(piped ? List.of(command.get(0), "--efira-args") : command)
                .redirectOutput(lines.toFile());
        if (!Open.WINDOWS) builder.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        Process helper = builder.start();
        current = helper;
        // On Windows the reader's stdin is a pipe: the arguments, if piped, then its end.
        if (Open.WINDOWS) {
            try (DataOutputStream args = new DataOutputStream(new BufferedOutputStream(helper.getOutputStream()))) {
                if (piped) {
                    args.writeInt(command.size() - 1);
                    for (String value : command.subList(1, command.size())) {
                        byte[] data = value.getBytes(StandardCharsets.UTF_8);
                        args.writeInt(data.length);
                        args.write(data);
                    }
                }
            } catch (IOException failed) {
                helper.destroyForcibly();
                throw failed;
            }
        }
        Thread errors = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(helper.getErrorStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.startsWith("P ")) {
                        try {
                            progress.at(from + (to - from) * Double.parseDouble(line.substring(2)));
                            continue;
                        } catch (NumberFormatException notOne) {
                            // said as it is
                        }
                    }
                    System.err.println(line);
                }
            } catch (IOException gone) {
                // the helper ended
            }
        }, "helper-errors");
        errors.setDaemon(true);
        errors.start();
        int exit = waitFor(helper);
        errors.join(2000);
        if (exit != 0) throw new Open.Refused("the raw log could not be read (" + Paths.get(command.get(0)).getFileName() + " stopped)");
    }

    /** [helper]'s exit; interrupted (the conversion stopped), the helper is killed. */
    static int waitFor(Process helper) throws java.io.InterruptedIOException {
        try {
            return helper.waitFor();
        } catch (InterruptedException stopped) {
            helper.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("stopped");
        }
    }

    /** The last [n] lines of a text file (its last 1 MB read). */
    static List<String> tail(Path file, int n) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
            long size = f.length();
            int take = (int) Math.min(size, 1 << 20);
            byte[] bytes = new byte[take];
            f.seek(size - take);
            f.readFully(bytes);
            List<String> all = new ArrayList<>(Arrays.asList(new String(bytes, StandardCharsets.UTF_8).split("\\r?\\n")));
            return all.subList(Math.max(0, all.size() - n), all.size());
        }
    }
}
