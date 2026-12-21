package efira.raw;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The HTTP and FTP tests the recorder ran while it recorded, as the events its own scripts write
 * ({@code ModemJournal.SCRIPT_EVENT}: Http_Get_Start, _Connect, _FirstData, _Success, _Failure…). Its log tells a test's
 * state as it changes:
 *
 * <pre>
 *   type 0x21    [u32 the test's type][JSON: type-string, id, state, url, received-byte or sent-byte, code, cause…]
 *                states: begin, connected, activated (its first data), downloading or uploading once a second,
 *                downloaded or uploaded, end
 *   type 0x11 (get) and 0x12 (post) of group 1, older logs
 *                [len + name][u32 version][i32 iteration][i32 total][i32 id][i32 state][i32 code][i64 sent][i64 received]
 *                [f32 ×2][i32 seconds], from version 2 on 12 bytes more, then [len + url]
 *                states by number: 1 begin, 8 connected, 9 its first data, 4 and 6 once a second, 5 and 7 done, 2 end;
 *                version 1 tells neither 8 nor 9
 * </pre>
 *
 * The speed told is the bytes moved over the time from the first data to the last by the recorder's clock. The log's own
 * average-bitrate divides them by the time the test was set to run, so it is too low for one stopped before.
 */
final class TestSteps {
    /** An event at [ms] since 1970, «Title: detail». */
    record Step(long ms, String text) {
    }

    private static final class Run {
        long beganUs, dataUs, doneUs, bytes;
        boolean connected;
    }

    private final Map<String, Run> runs = new HashMap<>();
    final List<Step> steps = new ArrayList<>();

    /** A record of type 0x21: its [n] bytes in [d], at [us] since 1970. */
    void json(long us, byte[] d, int n) {
        JSONObject said;
        try {
            said = new JSONObject(new String(d, 4, n - 4, StandardCharsets.UTF_8));
        } catch (JSONException bad) {
            return;
        }
        String title = switch (said.optString("type-string")) {
            case "get-http" -> "Http_Get";
            case "post-http" -> "Http_Post";
            case "download-ftp" -> "Ftp_Download";
            case "upload-ftp" -> "Ftp_Upload";
            default -> null;
        };
        if (title == null) return;
        String state = said.optString("state");
        long bytes = Math.max(said.optLong("received-byte"), said.optLong("sent-byte"));
        int code = said.optInt("code");
        String cause = said.optString("cause");
        int from = cause.indexOf("Exception:");
        if (from >= 0) cause = cause.substring(from + 10).trim();
        step(us, title, said.optLong("id"), state.equals("uploaded") ? "downloaded" : state, target(said.optJSONArray("url")), bytes,
                code != 0, cause.isEmpty() ? "code " + code : cause);
    }

    /** A record of type 0x11 or, with [post], 0x12, of group 1. */
    void binary(long us, boolean post, byte[] d, int n) {
        int at = 1 + (d[0] & 0xFF);
        if (at + 52 > n) return;
        long version = Detect.u32(d, at);
        int url = at + (version >= 2 ? 64 : 52);
        if (url >= n || url + 1 + (d[url] & 0xFF) > n) return;
        String state = switch ((int) Detect.u32(d, at + 16)) {
            case 1 -> "begin";
            case 8 -> "connected";
            case 9 -> "activated";
            case 5, 7 -> "downloaded";
            case 2 -> "end";
            default -> "";
        };
        int code = (int) Detect.u32(d, at + 20);
        long bytes = Math.max(0, Detect.u64(d, at + (post ? 24 : 32)));
        // Below 0 it is no error: a test under way or stopped by hand.
        step(us, post ? "Http_Post" : "Http_Get", Detect.u32(d, at + 12), state,
                host(new String(d, url + 1, d[url] & 0xFF, StandardCharsets.UTF_8)), bytes, code > 0, "code " + code);
    }

    private void step(long us, String title, long id, String state, String target, long bytes, boolean failed, String cause) {
        String key = title + id;
        if (state.equals("begin")) {
            Run run = new Run();
            run.beganUs = us;
            runs.put(key, run);
            say(us, title + "_Start", target);
            return;
        }
        Run run = runs.get(key);
        // A test under way when the log began: when it did is not known.
        if (run == null) return;
        run.bytes = Math.max(run.bytes, bytes);
        switch (state) {
            case "connected" -> {
                run.connected = true;
                say(us, title + "_Connect", (us - run.beganUs) / 1000 + " ms");
            }
            case "activated" -> {
                run.dataUs = us;
                say(us, title + "_FirstData", (us - run.beganUs) / 1000 + " ms");
            }
            case "downloaded" -> run.doneUs = us;
            case "end" -> {
                runs.remove(key);
                String moved = moved(run);
                if (failed) say(us, title + "_Failure", moved == null ? cause : cause + ", " + moved);
                else if (moved != null) say(us, title + "_Success", moved);
                else say(us, title + "_Failure", run.connected ? "no data" : "no connection");
            }
            default -> {
                // once a second while it runs
            }
        }
    }

    private void say(long us, String title, String detail) {
        steps.add(new Step(Math.floorDiv(us, 1000L), detail == null || detail.isEmpty() ? title : title + ": " + detail));
    }

    /** «12.3 Mbit/s, 45.6 MB», as the recorder's scripts say it; null when nothing came. */
    private static String moved(Run run) {
        if (run.bytes <= 0) return null;
        String megabytes = String.format(Locale.US, "%.1f MB", run.bytes / 1e6);
        long us = run.doneUs - (run.dataUs > 0 ? run.dataUs : run.beganUs);
        return us <= 0 ? megabytes : String.format(Locale.US, "%.1f Mbit/s, ", run.bytes * 8.0 / us) + megabytes;
    }

    /** The first address's host, and how many more there are. */
    private static String target(JSONArray urls) {
        if (urls == null || urls.length() == 0) return null;
        String host = host(urls.optString(0));
        return urls.length() > 1 ? host + " +" + (urls.length() - 1) : host;
    }

    private static String host(String url) {
        String rest = url.substring(url.indexOf("://") < 0 ? 0 : url.indexOf("://") + 3);
        int end = rest.indexOf('/');
        String host = end < 0 ? rest : rest.substring(0, end);
        // A login before the host ("user:password@") is not shown.
        return host.substring(host.lastIndexOf('@') + 1);
    }
}
