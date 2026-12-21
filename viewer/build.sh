#!/bin/bash
# Builds efira-mlog.jar (one file, everything in it): the service (src/), its page (page.html), the app's own compiled
# code — the classes of the last `:app:compileDebugKotlin` — the
# libraries of the app's versions from the Gradle cache, the ASN.1 schemas (app/src/main/assets/asn1) and the facts'
# texts (facts.properties, from ui/modem/SignallingFacts.kt and res/values/strings.xml).
#
# Also the page's static files (static/ in the jar, served by the service itself when it runs on its own: view.js,
# MapLibre, fonts, icons) and, where a C compiler is, the iPhone trace reader efira-qdss beside the jar.
#
# Build from a clean checkout: the page, src/, the schemas and the facts are taken from beside this script, the classes
# are whatever its tree held when they were compiled.
#   CLASSES=<classes dir> ./build.sh       # another checkout's classes (a git worktree at HEAD)
# Out: build/efira-mlog.jar (run it: java -jar build/efira-mlog.jar), and beside it what it runs: build/efira-raw.jar
# and the readers build/efira-qdss, build/efira-sdmread and build/efira-muxread.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
# The app beside this folder (viewer/ next to android/), or two folders up.
if [ -z "${ANDROID_DIR:-}" ]; then
  if [ -d "$here/../android/app" ]; then android=$here/../android; else android=$here/../../android; fi
else
  android=$ANDROID_DIR
fi
# The page's other files: static/ beside this script, else the site's web/ two up.
if [ -d "$here/static" ]; then web=$here/static; else web=$here/../../web; fi
app=$android/app/src/main
classes=${CLASSES:-$android/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes}
jdk=${JDK:-${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}}
[ -x "$jdk/bin/javac" ] || { echo "no JDK at $jdk: set JAVA_HOME (JDK 17 or newer)" >&2; exit 1; }
cache=${GRADLE_CACHE:-$HOME/.gradle/caches/modules-2/files-2.1}
out=$here/build

[ -d "$classes/com/efira/app/modem" ] || { echo "no app classes in $classes: build them first (./gradlew :app:compileDebugKotlin)" >&2; exit 1; }

# The app's versions (app/build.gradle.kts, the Kotlin plugin's in build.gradle.kts).
libs=(
  org.jetbrains.kotlin/kotlin-stdlib/2.4.21
  org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.11.0
  org.jetbrains.kotlinx/kotlinx-serialization-core-jvm/1.13.0
  org.jetbrains.kotlinx/kotlinx-serialization-json-jvm/1.13.0
  org.tukaani/xz/1.10
  org.json/json/20240303
)
# org.json is the app's for unit tests only (Android has its own), so compiling the app does not fetch it: missing from
# the cache, it comes from Maven Central and must match this SHA-256.
# (A case, not an associative array: macOS still has bash 3.2.)
pinned() {
  case $1 in
    org.json/json/20240303) echo 3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed ;;
  esac
}
fetched=${XDG_CACHE_HOME:-$HOME/.cache}/efira-viewer
jars=()
for lib in "${libs[@]}"; do
  group=${lib%%/*}; rest=${lib#*/}; name=${rest%%/*}; version=${rest#*/}
  jar=$(find "$cache/$group/$name/$version" -name "$name-$version.jar" 2>/dev/null | head -1 || true)
  want=$(pinned "$lib")
  if [ -z "$jar" ] && [ -n "$want" ]; then
    jar=$fetched/$name-$version.jar
    if [ ! -f "$jar" ]; then
      mkdir -p "$fetched"
      curl -fsSL -o "$jar.part" "https://repo1.maven.org/maven2/${group//.//}/$name/$version/$name-$version.jar"
      got=$( (sha256sum "$jar.part" 2>/dev/null || shasum -a 256 "$jar.part") | cut -c1-64)
      [ "$got" = "$want" ] || { rm -f "$jar.part"; echo "$name $version from Maven Central: wrong SHA-256" >&2; exit 1; }
      mv "$jar.part" "$jar"
    fi
  fi
  [ -n "$jar" ] || { echo "$name $version is not in the Gradle cache ($cache): build the app once" >&2; exit 1; }
  jars+=("$jar")
done
path=$(IFS=:; echo "$classes:${jars[*]}")

rm -rf "$out"
mkdir -p "$out/classes" "$out/jar"
# The raw log converter (efira.raw), in a jar of its own beside the service's: a .log, and a .trp of a Samsung modem or
# without modem packets, go through it (Iphone.java, in its own JVM). Not in efira-mlog.jar, where it would hide the
# desktop viewers' copy.
raw=$android/app/src/rawlog/java
[ -d "$raw/efira/raw" ] || raw=$here/../../shared/engine/raw/src
if [ -d "$raw/efira/raw" ]; then
  mkdir -p "$out/raw"
  "$jdk/bin/javac" --release 17 -encoding UTF-8 -Xlint:-options -implicit:class -cp "$path" -sourcepath "$raw" -d "$out/raw" "$raw/efira/raw/Open.java"
  "$jdk/bin/jar" --create --file "$out/efira-raw.jar" -C "$out/raw" .
  echo "$out/efira-raw.jar"
fi
"$jdk/bin/javac" --release 17 -encoding UTF-8 -Xlint:-options -cp "$path" -d "$out/classes" "$here"/src/efira/mlog/*.java

# The facts in the app's own English: FactKind → R.string.fact_* as SignallingFacts.kt pairs them, the text as strings.xml has it.
python3 -I - "$app/java/com/efira/app/ui/modem/SignallingFacts.kt" "$app/res/values/strings.xml" "$out/jar/facts.properties" <<'EOF'
import html, re, sys
kt, xml, target = sys.argv[1:4]
source = open(kt, encoding='utf-8').read()
strings = {}
for name, value in re.findall(r'<string name="([^"]+)"[^>]*>(.*?)</string>', open(xml, encoding='utf-8').read(), re.S):
    value = re.sub(r'<[^>]+>', '', value)
    value = html.unescape(value).replace("\\'", "'").replace('\\"', '"').replace('\\n', '\n').replace('\\@', '@').replace('\\?', '?')
    if len(value) >= 2 and value[0] == value[-1] == '"':
        value = value[1:-1]
    strings[name] = value
pairs = 0
with open(target, 'w', encoding='utf-8') as out:
    for kinds, string in re.findall(r'^\s*((?:FactKind\.\w+\s*,\s*)*FactKind\.\w+)\s*->\s*R\.string\.(\w+)', source, re.M):
        text = strings.get(string)
        if text is None:
            continue
        for kind in re.findall(r'FactKind\.(\w+)', kinds):
            escaped = text.replace('\\', '\\\\').replace('\n', '\\n').replace('=', '\\=').replace(':', '\\:')
            out.write(f'{kind}={escaped}\n')
            pairs += 1
if pairs < 50:
    sys.exit(f'only {pairs} facts found in {kt}: has FactKind.text() moved?')
print(f'{pairs} facts')
EOF

# One jar: the libraries, the app's classes (all of them — the modem's code reaches into other packages here and
# there; what the server never touches is never loaded), the service, the schemas, the page.
(cd "$out/jar" && for jar in "${jars[@]}"; do "$jdk/bin/jar" xf "$jar"; done)
rm -rf "$out/jar/META-INF"
cp -R "$classes/." "$out/jar/"
cp -R "$out/classes/." "$out/jar/"
mkdir -p "$out/jar/asn1"
cp "$app/assets/asn1/"*.schema "$out/jar/asn1/"
cp "$here/page.html" "$out/jar/page.html"
mkdir -p "$out/jar/static/maplibre" "$out/jar/static/fonts"
cp "$here/view.js" "$out/jar/static/view.js"
cp "$here/maplibre/"*.mjs "$out/jar/static/maplibre/"
for file in fonts/newsreader-450.woff2 fonts/nunito-sans.woff2 splash.js favicon.ico favicon.svg apple-touch-icon.png; do
  [ -f "$web/$file" ] && cp "$web/$file" "$out/jar/static/$file"
done
printf 'Main-Class: efira.mlog.Server\n' > "$out/manifest.txt"
"$jdk/bin/jar" --create --file "$out/efira-mlog.jar" --manifest "$out/manifest.txt" -C "$out/jar" .
rm -rf "$out/jar" "$out/classes" "$out/raw" "$out/manifest.txt"
echo "$out/efira-mlog.jar: $(du -h "$out/efira-mlog.jar" | cut -f1)"

# The readers of iPhone traces, .trp and .log: the phone helpers' own C sources built for this computer.
if command -v cc >/dev/null 2>&1; then
  if cc -O2 -w -I "$android/modemd" -I "$android/modemd/test/host" -o "$out/efira-qdss" "$here/qdss/efira-qdss.c" -lm -lpthread; then
    echo "$out/efira-qdss"
  else
    echo "efira-qdss not built: iPhone traces and Qualcomm .trp and .log will not open" >&2
  fi
  # [name] [its source elsewhere] [what does not open without it]
  reader() {
    local source=$android/modemd/read/$1.c
    [ -f "$source" ] || source=$here/../../$2
    if cc -O2 -w -D_GNU_SOURCE -I "$android/modemd" -I "$android/modemd/test/host" -o "$out/$1" "$source" -lm -lpthread; then
      echo "$out/$1"
    else
      echo "$1 not built: $3 will not open" >&2
    fi
  }
  reader efira-sdmread mac/engine/sdm/efira-sdmread.c ".trp and .log of Samsung modems"
  reader efira-muxread mac/engine/mtk/efira-muxread.c ".log of MediaTek modems"
else
  echo "no C compiler: the readers not built, iPhone traces, .trp and .log will not open" >&2
fi
