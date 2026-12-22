# Efira Viewer

Modem logs from Efira (`.mlog`), iPhone baseband traces from a sysdiagnose, and field-test logs (`.trp`, `.log`, `.log.gz`)
in the browser — on your own computer.
The logs are read by the app's own decoders, so the viewer shows what the phone showed: every page of the modem,
signalling decoded field by field, charts, events and the drive on the map, played back second by second.

Everything stays on your machine: the viewer listens on `127.0.0.1` only, and an open log's copy is deleted after five
minutes without use. The map's tiles come from their public servers (OpenStreetMap, OpenFreeMap,
Esri, OpenTopoMap).

## Run it

**Docker** — the ready image, for x86-64 and ARM (Apple Silicon, a 64-bit Raspberry Pi):

```bash
docker run -d --name efira-viewer -p 127.0.0.1:8792:8792 ghcr.io/reyzzxx/efira-viewer
```

`latest` is the newest build; every version has its own tag too, such as `0.7-alpha`. To update, `docker pull` the image,
`docker rm -f efira-viewer` and run it again. In a clone, `cd viewer && docker compose up` starts the same image, and
`docker compose up --build` builds it from the source, with nothing else to install. That first build takes a few minutes
on x86-64 Linux and 10–30 minutes on Apple Silicon, where the Android build runs emulated.

**From source** — with JDK 21 (`java` on the `PATH`, or `JAVA_HOME`), Python 3 and the Android SDK (`ANDROID_HOME` or
`android/local.properties`); the first build downloads Gradle and the app's libraries:

```bash
viewer/run.sh                       # builds once, then starts it; --rebuild after you pulled new code
```

Then open http://127.0.0.1:8792/viewer and drop a `.mlog`, `.trp` or `.log` file — or an iPhone's sysdiagnose — on the page. The built
jar runs on Java 17 or newer: `java -jar viewer/build/efira-mlog.jar` (`--no-browser` only prints the address).

## Settings

| Variable | Default | |
|---|---|---|
| `EFIRA_MLOG_PORT` | `8792` | The port |
| `EFIRA_MLOG_HOST` | `127.0.0.1` | `0.0.0.0` to reach it from other machines (no password on the page: only on a network you trust); in Docker, `-p 8792:8792` instead |
| `EFIRA_MLOG_BUDGET_MB` | `3072` | Memory for open logs together; a log takes about nine times its size while it is read |
| `EFIRA_MLOG_TRACE_SECONDS` | `90` | How long an iPhone trace or a field-test log may take to read; more on a slow computer |
| `EFIRA_MLOG_BROWSER` | | `0`: do not open the browser |

Its files are in `~/.efira-viewer`: open logs in `open/`, deleted when they are closed or the viewer is stopped. A log
that could not be read leaves nothing there (`test_leftovers.py` checks it on the built jar).

## iPhone traces and field-test logs

Raw modem packets go through the phone helpers' own C readers: `build.sh` builds them (`efira-qdss`, `efira-sdmread`,
`efira-muxread`) beside the jar when a C compiler is there (on a Mac, the Xcode Command Line Tools). Without it, `.mlog`
files open as usual and these logs are refused.

## How it is made

| | |
|---|---|
| `src/` | The service (Java, the JDK's own HTTP server): one process per open log runs the app's `ModemSession` on it |
| `page.html`, `view.js` | The page and its script |
| `maplibre/` | MapLibre GL JS (BSD-3-Clause, its `LICENSE.txt` beside it), for the vector base map |
| `static/` | Fonts (OFL, licences beside them), icons and the launch animation the page loads |
| `qdss/` | The iPhone trace reader |
| `build.sh` | The raw log readers, and one jar: the app's compiled classes, their libraries, the service, the page and its files |
