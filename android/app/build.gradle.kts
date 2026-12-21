import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing lives outside git: android/keystore.properties points at the keystore. Without it, release builds
// are unsigned.
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

// The keystore password: storePassword / keyPassword in keystore.properties, or on macOS the login keychain item named
// by keychainService there (`security add-generic-password -s <name> -a <account> -T /usr/bin/security -w`; -T lets
// Gradle read it without a prompt), so the file itself need not hold a password.
val keychainService: String? = keystoreProperties.getProperty("keychainService")?.trim()?.ifEmpty { null }

/** The keystore password from the login keychain; null if there is none. */
fun keychainPassword(service: String): String? = runCatching {
    providers.exec {
        commandLine("security", "find-generic-password", "-s", service, "-w")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().ifEmpty { null }
}.getOrNull()

// The commit a build is made from, written into its modem logs so a log from another phone names its build. "+" marks
// uncommitted changes in android/; "unknown" without git.
fun git(vararg args: String): String? = runCatching {
    providers.exec {
        workingDir = rootProject.projectDir
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrNull()
val buildCommit: String = git("rev-parse", "--short=8", "HEAD")?.takeIf { it.isNotEmpty() }
    ?.let { it + if (git("status", "--porcelain", "--", ".").isNullOrEmpty()) "" else "+" } ?: "unknown"

// versionLabel is the user-visible version, changed by hand for a new release line. versionCode is the commit count,
// so every release from a newer commit is newer to the updater (which compares it with version.json) whatever the
// name. A published source snapshot has a single commit, so it stores the count in version.properties (build=<n>).
val snapshotBuild: Int? = rootProject.file("version.properties").takeIf { it.isFile }
    ?.let { file -> Properties().apply { file.inputStream().use { load(it) } }.getProperty("build")?.trim()?.toIntOrNull() }
val commitCount: Int = snapshotBuild ?: git("rev-list", "--count", "HEAD")?.toIntOrNull() ?: 1
val versionLabel = "1.7-beta"

// Machine-local values, never in git: the SDK path and the efira.* keys below.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

// Updates: a release build takes them from its channel's folder (below); a debug build only when built for the debug
// channel (-PdebugChannel=true), from its own folder. A plain debug build takes none, so a published build never
// replaces it on a test phone.
val debugChannel = providers.gradleProperty("debugChannel").orNull == "true"
// The debug channel's folder, efira.app/android/debug/<name>/, has a hard-to-guess name (the server lists no folders).
// Set only in local.properties (efira.debugChannel), never in git; building for the channel without it fails.
val debugFolder: String? = localProperties.getProperty("efira.debugChannel")?.trim()?.takeIf { it.matches(Regex("[a-z0-9]{16,}")) }
if (debugChannel && debugFolder == null) error("-PdebugChannel=true: no efira.debugChannel=<folder> (16+ of a-z, 0-9) in local.properties")

// Google imagery on the map goes through efira.app/tiles/ (map/GoogleImagery.kt): the server holds the key, and the app
// signs requests with efira.tilesSecret (local.properties: 32+ hex digits, never in git). -PtilesViaEfira=true builds
// with the secret; without it that base map is not offered.
// efira.tilesBase: another server, for testing.
val tilesViaEfira = providers.gradleProperty("tilesViaEfira").orNull == "true"
val tilesSecret: String = localProperties.getProperty("efira.tilesSecret")?.trim()?.takeIf { tilesViaEfira && it.matches(Regex("[0-9a-f]{32,}")) }.orEmpty()
val tilesBase: String = localProperties.getProperty("efira.tilesBase")?.trim()?.takeIf { it.startsWith("http") && it.endsWith("/") } ?: "https://efira.app/tiles/"
if (tilesViaEfira && tilesSecret.isEmpty()) error("-PtilesViaEfira=true: no efira.tilesSecret=<32+ of 0-9a-f> in local.properties")

// Release builds take updates from efira.app/android/<name>/, a hard-to-guess name set only in local.properties
// (efira.updateFolder), never in git. Without it a release build takes no updates, so a build of this source made
// elsewhere never replaces itself with someone else's.
val updateFolder: String? = localProperties.getProperty("efira.updateFolder")?.trim()?.takeIf { it.matches(Regex("[a-z0-9]{16,}")) }

// -PprofileCapture=<versionCode of the app it replaces on the phone>: a build for recording the Baseline Profile, never
// published. A release build, not minified (recorded names must be the source's), without profileinstaller's
// initializer (it would merge the whole Baseline Profile into the phone's own profile). The APK still carries the
// profile in assets/dexopt: remove it before installing (MIUI merges it into the phone's profile).
val profileCapture: Int? = providers.gradleProperty("profileCapture").orNull?.toInt()

// -Papi26Test=true: an opt-in debug APK with minSdk 26 for bringing up MediaTek Helio phones on Android 8. The normal
// app keeps API 28 (Android 9). Never valid for release.
val api26Test = providers.gradleProperty("api26Test").orNull == "true"
if (api26Test && gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }) {
    error("api26Test is debug-only")
}

android {
    namespace = "com.efira.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.efira.app"
        minSdk = if (api26Test) 26 else 28
        targetSdk = 37
        versionCode = profileCapture ?: commitCount
        versionName = versionLabel

        buildConfigField("String", "COMMIT", "\"$buildCommit\"")
        buildConfigField("boolean", "TILES_VIA_EFIRA", "$tilesViaEfira")
        buildConfigField("String", "TILES_SECRET", "\"$tilesSecret\"")
        buildConfigField("String", "TILES_BASE", "\"$tilesBase\"")

        // ARM only: every phone the app targets is ARM, and emulator images on Apple silicon are arm64 too. MapLibre's
        // x86 libraries (27 MB, for Intel emulators and Chromebooks) were 43 % of the APK.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // English only: drop the libraries' other translations too.
    androidResources.localeFilters += "en"

    signingConfigs {
        if (keystoreProperties.containsKey("storeFile")) {
            create("release") {
                val password = keystoreProperties.getProperty("storePassword") ?: keychainService?.let { keychainPassword(it) }
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = password
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword") ?: password
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            val channel = if (debugChannel) "debug" else ""
            buildConfigField("String", "UPDATE_CHANNEL", "\"$channel\"")
            buildConfigField("String", "UPDATE_BASE", "\"${if (debugChannel) "https://efira.app/android/debug/$debugFolder/" else ""}\"")
            manifestPlaceholders["updateChannel"] = channel
        }
        release {
            val channel = if (updateFolder != null) "release" else ""
            buildConfigField("String", "UPDATE_CHANNEL", "\"$channel\"")
            buildConfigField("String", "UPDATE_BASE", "\"${if (updateFolder != null) "https://efira.app/android/$updateFolder/" else ""}\"")
            manifestPlaceholders["updateChannel"] = channel
            isMinifyEnabled = profileCapture == null
            isShrinkResources = profileCapture == null
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**", "DebugProbesKt.bin", "META-INF/{AL2.0,LGPL2.1}")
        // Compress native libraries in the APK (MapLibre 13 → 4.5 MB on arm64): the APK is shared as a file, so the
        // download size matters. Android extracts the phone's ABI at install, using about the space uncompressed
        // libraries of both ABIs would take inside the APK.
        jniLibs.useLegacyPackaging = true
    }
}

// The root helpers (modemd/, C), built with the NDK into the APK's assets as modem/<name>.
val modemdOut = layout.buildDirectory.dir("generated/modemd")
val buildModemd by tasks.registering(Exec::class) {
    val source = rootProject.file("modemd")
    inputs.files(fileTree(source) { include("*.c", "*.h", "build.sh", "eng/**/*.java") })
    outputs.dir(modemdOut)
    // The whole folder goes into the APK: a helper left by an earlier build under another name must not ride along.
    val made = modemdOut.get().asFile
    doFirst { made.deleteRecursively() }
    environment("ANDROID_HOME", localProperties.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME").orEmpty())
    commandLine("sh", File(source, "build.sh").absolutePath, modemdOut.get().dir("modem").asFile.absolutePath)
}
android.sourceSets.getByName("main").assets.srcDir(modemdOut.get().asFile)
if (profileCapture != null) {
    android.sourceSets.getByName("release").manifest.srcFile("src/profileCapture/AndroidManifest.xml")
}
// The raw log readers (modemd/build-readers.sh: efira-qdss, efira-sdmread, efira-muxread), as native libraries: the app
// runs them itself, without root, to make a modem log of a raw one (modem/log/RawImport.kt). Android runs an app's own
// programs only from its native library folder.
val readersOut = layout.buildDirectory.dir("generated/readers")
val buildReaders by tasks.registering(Exec::class) {
    val source = rootProject.file("modemd")
    inputs.files(fileTree(source) { include("*.c", "*.h", "build-readers.sh", "read/*.c", "read.paths") })
    // Where read/ does not hold the mains, read.paths says where they live.
    val paths = File(source, "read.paths")
    if (paths.isFile) inputs.files(paths.readLines().filter { !it.startsWith("#") && ' ' in it }.map { File(source, it.substringAfter(' ').trim()) })
    outputs.dir(readersOut)
    val made = readersOut.get().asFile
    doFirst { made.deleteRecursively() }
    environment("ANDROID_HOME", localProperties.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME").orEmpty())
    commandLine("sh", File(source, "build-readers.sh").absolutePath, made.absolutePath)
}
android.sourceSets.getByName("main").jniLibs.srcDir(readersOut.get().asFile)
// -PnoModemd=true: the app's classes without the phone's root helpers (no NDK needed) — what the log viewer builds from.
if (providers.gradleProperty("noModemd").orNull != "true") tasks.named("preBuild") { dependsOn(buildModemd, buildReaders) }

// The raw log converter (efira.raw, Java), the desktop viewers' own: the app runs it to open a raw modem log. Its
// command-line entries for the desktop (a track added to a log, a log exported, the Windows request) are left out.
val rawEngine = file("src/rawlog/java").takeIf { it.isDirectory } ?: rootProject.file("../shared/engine/raw/src")
android.sourceSets.getByName("main").java.srcDir(rawEngine)
tasks.withType<JavaCompile>().configureEach {
    exclude("efira/raw/AddTrack.java", "efira/raw/Export.java", "efira/raw/ReadTrack.java", "efira/raw/Request.java")
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.core:core-splashscreen:1.2.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Map: MapLibre (native).
    implementation("org.maplibre.gl:android-sdk:13.7.1")

    // HTTP (speed tests and more), and JSON read as a tree (no code generation).
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    // Image loading for base map previews.
    implementation("io.coil-kt.coil3:coil-compose:3.6.3")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.6.3")

    // Modem readings without root: Android telephony via NetMonster Core (Apache 2.0), which validates and fixes what
    // each vendor's RIL returns.
    implementation("app.netmonster:core:1.4.0")

    // Forcing without root: telephony calls as the shell user via Shizuku (Apache 2.0); hidden telephony and activity
    // APIs via HiddenApiBypass (Apache 2.0).
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")

    // Baseline Profile of a downloaded update, for the installer (update/DexMetadata.kt). Compose pulls it in anyway to
    // install the app's own profile.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    // Modem logs are compressed with LZMA2 (XZ for Java, public domain / 0BSD): tighter than built-in Deflate.
    implementation("org.tukaani:xz:1.10")

    testImplementation("junit:junit:4.13.2")
    // The real org.json for unit tests: the Android jar they run against has only stubs of it.
    testImplementation("org.json:json:20240303")
}
