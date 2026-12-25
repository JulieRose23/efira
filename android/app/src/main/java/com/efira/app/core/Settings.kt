package com.efira.app.core

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import android.provider.Settings as SystemSettings
import com.efira.app.modem.RadioCell
import com.efira.app.modem.qc.L3FilterTemplate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Base maps the app offers; the first (OpenStreetMap) is the default. */
enum class MapStyleId(val key: String) {
    OSM("osm"),
    OPENFREEMAP("openfreemap"),
    GOOGLE_SATELLITE("satellite"),
    SATELLITE("esriSatellite"),
    TOPO("opentopomap"),
    ;

    /** True for styles with light and dark versions, where [MapVariant] applies. */
    val hasVariants: Boolean get() = this == OSM || this == OPENFREEMAP

    /** True for satellite imagery, which can take a street-label overlay. */
    val isSatellite: Boolean get() = this == GOOGLE_SATELLITE || this == SATELLITE
}

/** Which version of a base map with light and dark versions to show; AUTO follows the app's theme. */
enum class MapVariant(val key: String) { AUTO("auto"), LIGHT("light"), DARK("dark") }

class CameraPosition(val lat: Double, val lon: Double, val zoom: Double)

/** What colours the modem track: a serving-cell metric, or the cell itself. */
enum class TrackMetric(val key: String) {
    RSRP("rsrp"), RSRQ("rsrq"), SINR("sinr"), RSSI("rssi"), TX_POWER("txpower"), DOWN("down"), UP("up"), CELL("cell"),
}

/**
 * Location source for the map track and the distances to sites. ALL is Android's fused location (else GPS, with
 * network fixes only while GPS has none); SATELLITES is GPS alone; NETWORK is Wi-Fi and cells alone.
 */
enum class GpsSource(val key: String) { ALL("all"), SATELLITES("gps"), NETWORK("network") }

/**
 * How much raw modem diagnostics goes into the modem log. [level] is the value the root helpers take
 * (modemd/diag_raw.h): 0 none, 1 a standard set of logs and events plus the app's own, 2 everything the modem has
 * (Qualcomm; Shannon already gives everything at 1).
 */
enum class RawDiag(val key: String, val level: Int) { OFF("off", 0), STANDARD("standard", 1), ALL("all", 2) }

/** How often the modem is read with root. */
enum class ModemRate(val key: String, val ms: Long) { SECOND("1s", 1_000), HALF("500ms", 500), QUARTER("250ms", 250) }

/** One way metres per unit of the LTE timing advance in Android's readings: 16 Ts by default, longer on some phones. */
enum class TaStep(val key: String, val metres: Double) { STANDARD("78", RadioCell.LTE_TA_STEP_M), LONG("144", 144.0) }

/** NR cell ID formats: the whole NCI or gNB / cell, in decimal or hex. */
enum class NrCellIdFormat(val key: String, val split: Boolean, val hex: Boolean) {
    DECIMAL("dec", false, false),
    HEX("hex", false, true),
    GNB_CELL("gnb", true, false),
    GNB_CELL_HEX("gnb-hex", true, true),
}

/**
 * PCI formats: plain, hex, or with the PhyID (PCI mod 3, N_ID2 from the PSS; neighbours with the same PhyID collide)
 * after the group (PCI / 3, N_ID1 from the SSS) or after the PCI. The last pads the PCI to three digits ("081 / 0")
 * so a column lines up.
 */
enum class PciFormat(val key: String, val pair: Boolean) {
    DECIMAL("dec", false),
    HEX("hex", false),
    GROUP_PHYID("group", true),
    PCI_PHYID("pci", true);

    fun write(pci: Int): String = when (this) {
        DECIMAL -> pci.toString()
        HEX -> pci.toString(16).uppercase()
        GROUP_PHYID -> "${pci / 3} / ${pci % 3}"
        PCI_PHYID -> "${pci.toString().padStart(3, '0')} / ${pci % 3}"
    }
}

/** Decimal or hex, for plain identities (TAC, LAC, GSM cell identity). */
enum class NumberFormat(val key: String) {
    DECIMAL("dec"),
    HEX("hex");

    fun write(value: Long): String = if (this == HEX) value.toString(16).uppercase() else value.toString()
}

/**
 * LTE and WCDMA cell identity formats: whole, or split into station / cell (ECI: eNB and the last 8 bits; UC-Id: RNC
 * and the last 16 bits), in decimal or hex.
 */
enum class CellIdFormat(val key: String, val split: Boolean, val hex: Boolean) {
    DECIMAL("dec", false, false),
    HEX("hex", false, true),
    SPLIT("split", true, false),
    SPLIT_HEX("split-hex", true, true);

    /** Writes [id] in this format; split formats take its last [cellBits] bits as the cell. */
    fun write(id: Long, cellBits: Int): String {
        fun write(value: Long) = if (hex) value.toString(16).uppercase() else value.toString()
        return if (split) "${write(id ushr cellBits)} / ${write(id and ((1L shl cellBits) - 1))}" else write(id)
    }
}

/** Layout of the serving-carrier header over the LTE cell table; OFF hides it over every cell table. */
enum class CellsHead(val key: String) { CENTRED("centre"), WIDE("wide"), TILES("tiles"), COMPACT("compact"), OFF("off") }

/** Carrier layout of the LTE CA matrix (DL). */
enum class CaLayout(val key: String) { ONE_BLOCK("block"), TWO_COLUMNS("columns2"), TABLES("tables"), CARDS("cards") }

/** Where value names go on the modem pages: next to the values, or at the card's left edge. */
enum class NamesSide(val key: String) { VALUES("values"), LEFT("left") }

/** Throughput chart line between readings: straight, or level until the next one (steps). */
enum class ChartLine(val key: String) { STRAIGHT("straight"), STEPS("steps") }

/** Where the newest signalling messages and events go: on top, or at the bottom as in a log. */
enum class ListOrder(val key: String) { NEWEST_ON_TOP("top"), NEWEST_AT_BOTTOM("bottom") }

/** What a signalling message opens on: its overview (where it has one) or its decoded fields. */
enum class MessagePane(val key: String) { OVERVIEW("overview"), FIELDS("fields") }

/**
 * One stored preference: read once, exposed as a flow, written through on every change. Equal values are skipped
 * (a slider sends many).
 */
class Stored<T> internal constructor(initial: T, private val write: (T) -> Unit) {
    private val flow = MutableStateFlow(initial)
    val state: StateFlow<T> = flow
    val value: T get() = flow.value

    fun set(value: T) {
        if (flow.value == value) return
        flow.value = value
        write(value)
    }
}

/**
 * A choice with a value for all SIMs ([all]) and optional per-SIM overrides by slot (0, 1). A SIM uses its own
 * value, else [all]; slots past the second always use [all].
 */
class SimScoped<T> internal constructor(
    /** Preference key; per-SIM values use `<key>@sim1` and `<key>@sim2` (SettingsFile relies on this). */
    val key: String,
    val all: Stored<T>,
    private val own: List<Stored<T?>>,
) {
    /** The override for the SIM in [slot]; null means it uses [all]. */
    fun own(slot: Int): Stored<T?> = own[slot.coerceIn(0, SLOTS - 1)]

    /** Sets the value for all SIMs ([scope] null) or the override for slot [scope]. */
    fun set(scope: Int?, value: T) {
        if (scope == null) all.set(value) else if (scope in 0 until SLOTS) own[scope].set(value)
    }

    /** Removes the override for [slot], so the SIM uses [all] again. */
    fun clear(slot: Int) {
        if (slot in 0 until SLOTS) own[slot].set(null)
    }

    companion object {
        /** SIM slots that can have overrides (dual SIM). */
        const val SLOTS = 2
    }
}

/** Preferences, kept between runs. */
class Settings(private val context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _theme = MutableStateFlow(ThemeMode.entries.firstOrNull { it.name == prefs.getString("theme", null) } ?: ThemeMode.SYSTEM)
    val theme: StateFlow<ThemeMode> = _theme

    /** Glass panels; on by default unless the system asks for less transparency. */
    private val _glass = MutableStateFlow(prefs.getBoolean("glass", !reduceTransparency()))
    val glass: StateFlow<Boolean> = _glass

    private val _mapStyle = MutableStateFlow(MapStyleId.entries.firstOrNull { it.key == prefs.getString("mapStyle", null) } ?: MapStyleId.entries.first())
    val mapStyle: StateFlow<MapStyleId> = _mapStyle


    val mapVariant: Stored<MapVariant> = enumValue("mapVariant", MapVariant.AUTO, MapVariant.entries) { it.key }
    /** City and street labels over satellite imagery. */
    val mapSatelliteLabels: Stored<Boolean> = boolValue("mapSatelliteLabels", false)
    /** Map lines from the phone to the sites (from imported cell files) its cells are named after. */
    val modemOnMap: Stored<Boolean> = boolValue("modemOnMap", true)
    val modemDimStale: Stored<Boolean> = boolValue("modemDimStale", true)
    /** Automatic download of new versions; off, the app only checks for them. */
    val autoUpdate: Stored<Boolean> = boolValue("autoUpdate", true)
    /** With root, installs a downloaded build right away rather than at the next start. Default off. */
    val autoInstall: Stored<Boolean> = boolValue("autoInstall", false)
    /** Full launch animation; off shows just the tilde, fading out. Default on. */
    val splashAnimation: Stored<Boolean> = boolValue("splashAnimation", true)
    /** Modem logs shared as anonymised copies; the last choice is remembered. */
    val modemShareAnonymous: Stored<Boolean> = boolValue("modemShareAnonymous", true)
    /** Start/stop button of the speed test and script bars on the right. Default off. */
    val barButtonRight: Stored<Boolean> = boolValue("barButtonRight", false)
    // Hide cell IDs for screenshots (ui/settings/HiddenIds.kt); default off.
    val hiddenIds: Stored<Boolean> = boolValue("hiddenIds", false)
    // Cover cell IDs in screenshots only (ui/settings/ScreenshotCover.kt); default off.
    val hiddenIdsInScreenshots: Stored<Boolean> = boolValue("hiddenIdsInScreenshots", false)
    /** The battery-optimisation prompt was shown once (ModemAccessPage). */
    val modemBatteryAsked: Stored<Boolean> = boolValue("modemBatteryAsked", false)
    /** Set once the permissions page (ModemAccessPage) has been shown; it then stays closed at start. */
    val modemAccessShown: Stored<Boolean> = boolValue("modemAccessShown", false)
    /** The hold lock marks the moment it holds in the log being recorded. Default off. */
    val modemMarkOnHold: Stored<Boolean> = boolValue("modemMarkOnHold", false)
    /** Handover marks on the modem map's track. Default on. */
    val modemMapHandovers: Stored<Boolean> = boolValue("modemMapHandovers", true)
    /** DL / UL speeds beside the modem map's track (TrackLabels). Default off. */
    val modemMapSpeedDown: Stored<Boolean> = boolValue("modemMapSpeedDown", false)
    val modemMapSpeedUp: Stored<Boolean> = boolValue("modemMapSpeedUp", false)
    /** The track's colouring value (or cell name) beside it. Default off. */
    val modemMapValues: Stored<Boolean> = boolValue("modemMapValues", false)
    /** The phone's speed on the modem map. Default on. */
    val modemMapMotion: Stored<Boolean> = boolValue("modemMapMotion", true)
    /** In NSA, colour the track by the NR leg, not the LTE anchor. Default on. */
    val modemMapNsaLeg: Stored<Boolean> = boolValue("modemMapNsaLeg", true)
    /** Only readings with NR on the modem map's track (ModemTrack.hasNr), NSA coloured by the leg. Default off. */
    val modemMapNrOnly: Stored<Boolean> = boolValue("modemMapNrOnly", false)
    /** What colours the modem map's track. */
    val modemMapMetric: Stored<TrackMetric> = enumValue("modemMapMetric", TrackMetric.RSRP, TrackMetric.entries) { it.key }
    /** Numbered pins on the indoor floor plan. Default on. */
    val indoorPins: Stored<Boolean> = boolValue("indoorPins", true)
    /**
     * Request location all the time the modem is monitored, in the background too (track, distances to sites); off,
     * only while a map is on screen (MapPresence), to save battery. Default on.
     */
    val locationAlways: Stored<Boolean> = boolValue("locationAlways", true)
    // Keep the screen on while the app is in front (MainActivity); default off.
    val keepScreenOn: Stored<Boolean> = boolValue("keepScreenOn", false)
    // The app's own screenshot button (ui/shot); default off.
    val screenshotButton: Stored<Boolean> = boolValue("screenshotButton", false)
    // Own screenshots take the whole page at once, not only from the preview; default off.
    val screenshotFullPage: Stored<Boolean> = boolValue("screenshotFullPage", false)
    // Own screenshots end just below the content (ui/shot/ShotScroll.kt blankFoot); default on.
    val screenshotTrim: Stored<Boolean> = boolValue("screenshotTrim", true)
    // Logo, phone and time caption under own screenshots (ui/shot/ShotCaption.kt); default off.
    val screenshotCaption: Stored<Boolean> = boolValue("screenshotCaption", false)
    // Pop-up bars own screenshots leave out (ui/shot/ShotPopups.kt): log timeline and script by default.
    val screenshotHideReplay: Stored<Boolean> = boolValue("screenshotHideReplay", true)
    val screenshotHideSpeedTest: Stored<Boolean> = boolValue("screenshotHideSpeedTest", false)
    val screenshotHideScript: Stored<Boolean> = boolValue("screenshotHideScript", true)
    /**
     * Qualcomm with root: DIAG via memory-device mode for the built-in modem while no other app uses that mode; off,
     * via DCI alongside other diagnostic apps. External modems always use memory-device mode. Default off.
     */
    val modemDiagMemoryDevice: Stored<Boolean> = boolValue("modemDiagMemoryDevice", false)
    /**
     * Raw DIAG level ([RawDiag]) with root on Qualcomm, Shannon or MediaTek: the helpers' raw stream goes into the
     * modem log as received (MediaTek: its records, or every byte of the logger port), to be saved as QMDL, sdmraw or
     * muxraw. Logs grow many times larger, so it defaults to off.
     */
    val modemRawDiag: Stored<RawDiag> = enumValue("modemRawDiagLevel", RawDiag.OFF, RawDiag.entries) { it.key }
    /**
     * Shannon with root: Forcing and the engineering menu drive the modem's own menu over its diagnostic port instead
     * of the vendor's engineering HAL, which Galaxy phones lack. No cell locks that way. Default off; offered only where
     * that HAL is missing, and on a Pixel in debug builds (ShannonForcing.portOffered).
     */
    val shannonMenuOverPort: Stored<Boolean> = boolValue("shannonMenuOverPort", false)
    /** Samsung without root: the `*#0011#` service mode is read in a background window (ServiceModeWindow). Default off. */
    val samsungServiceMode: Stored<Boolean> = boolValue("samsungServiceMode", false)
    /**
     * The SIM it reads: 1, 2, or 0 for the one on the pages (ServiceModeWindow.AUTO). Under a new key: the old one,
     * samsungServiceModeSim, holds a SIM picked when there was no Auto.
     */
    val samsungServiceModeSim: Stored<Int> = intValue("samsungServiceModeReads", 0)
    /** Location source ([GpsSource]). */
    val modemGps: Stored<GpsSource> = enumValue("modemGps", GpsSource.ALL, GpsSource.entries) { it.key }
    /** Checks GPS fixes for spoofing and uses network location while they are spoofed (PhonePlace). Default on. */
    val gpsGuard: Stored<Boolean> = boolValue("gpsGuard", true)
    /** Floating bar hidden over the modem pages; kept between runs, reset on leaving the pages. */
    val modemBarHidden: Stored<Boolean> = boolValue("modemBarHidden", false)
    /**
     * The hint on bringing the floating bar back was shown (BarHint), once per install. Decided and stored at the first
     * start that knows the key: settings already there mean an updated install, which counts as shown.
     */
    val modemBarHintShown: Stored<Boolean> = "modemBarHintShown".let { key ->
        if (!prefs.contains(key)) prefs.edit().putBoolean(key, prefs.all.isNotEmpty()).apply()
        boolValue(key, false)
    }
    /** Scale of the modem panel and pages; 1 = as designed. 0.9 unless set: at 1 they read large on a phone. */
    val modemScale: Stored<Float> = floatValue("modemScale", 0.9f)
    /** Car mode: announce handovers and lost / regained service aloud. Default off. */
    val carVoice: Stored<Boolean> = boolValue("carVoice", false)
    /** Car mode: levels over the modem map rather than alone (remembered as last left). Default off. */
    val carMap: Stored<Boolean> = boolValue("carMap", false)
    /** Car mode options: serving site, bands and PCI, both SIMs, course-up map, marks, drive summary; default on. */
    val carStation: Stored<Boolean> = boolValue("carStation", true)
    val carBands: Stored<Boolean> = boolValue("carBands", true)
    val carBothSims: Stored<Boolean> = boolValue("carBothSims", true)
    val carCourseUp: Stored<Boolean> = boolValue("carCourseUp", true)
    val carMark: Stored<Boolean> = boolValue("carMark", true)
    val carSummary: Stored<Boolean> = boolValue("carSummary", true)
    /** Signalling message text zoom; 1 = 12 sp. */
    val modemMessageZoom: Stored<Float> = floatValue("modemMessageZoom", 1f)
    /** Shows the bytes under a signalling message's fields; folded by default. */
    val modemMessageBytes: Stored<Boolean> = boolValue("modemMessageBytes", false)
    /** Signalling kinds the filter hides (modem.qc.L3Filter ids); empty shows all. */
    val modemSignallingHidden: Stored<Set<String>> = run {
        Stored(prefs.getStringSet("modemSignallingHidden", null)?.toSet().orEmpty()) { prefs.edit().putStringSet("modemSignallingHidden", it).apply() }
    }
    /** Saved signalling filter templates; none by default. */
    val modemSignallingTemplates: Stored<List<L3FilterTemplate>> = run {
        Stored(L3FilterTemplate.read(prefs.getString("modemSignallingTemplates", null))) {
            prefs.edit().putString("modemSignallingTemplates", L3FilterTemplate.write(it)).apply()
        }
    }
    /** Root read rate, for the screen and the log alike. */
    val modemRate: Stored<ModemRate> = enumValue("modemRate", ModemRate.SECOND, ModemRate.entries) { it.key }
    /** LTE timing advance unit without root ([TaStep]); the modem's own values keep the standard one. */
    val modemTaStep: Stored<TaStep> = enumValue("modemTaStep", TaStep.STANDARD, TaStep.entries) { it.key }

    // Per-SIM choices: a value for all SIMs plus optional SIM 1 / SIM 2 overrides (SimScoped).

    /** NR cell ID format; default gNB / cell. */
    val nrCellIdFormat: SimScoped<NrCellIdFormat> = scopedEnum("nrCellIdFormat", NrCellIdFormat.GNB_CELL, NrCellIdFormat.entries) { it.key }
    /** PCI format, for LTE and NR cells; default PCI with PhyID. */
    val pciFormat: SimScoped<PciFormat> = scopedEnum("pciFormat", PciFormat.PCI_PHYID, PciFormat.entries) { it.key }
    /** LTE and NR TAC format; default decimal. */
    val tacFormat: SimScoped<NumberFormat> = scopedEnum("tacFormat", NumberFormat.DECIMAL, NumberFormat.entries) { it.key }
    /** LTE cell identity format; default eNB / cell. */
    val lteCellIdFormat: SimScoped<CellIdFormat> = scopedEnum("lteCellIdFormat", CellIdFormat.SPLIT, CellIdFormat.entries) { it.key }
    /** WCDMA / TD-SCDMA LAC format; default decimal. */
    val wcdmaLacFormat: SimScoped<NumberFormat> = scopedEnum("wcdmaLacFormat", NumberFormat.DECIMAL, NumberFormat.entries) { it.key }
    /** WCDMA / TD-SCDMA cell identity format; default RNC / cell. */
    val wcdmaCellIdFormat: SimScoped<CellIdFormat> = scopedEnum("wcdmaCellIdFormat", CellIdFormat.SPLIT, CellIdFormat.entries) { it.key }
    /** GSM LAC format; default decimal. */
    val gsmLacFormat: SimScoped<NumberFormat> = scopedEnum("gsmLacFormat", NumberFormat.DECIMAL, NumberFormat.entries) { it.key }
    /** GSM cell identity format; default decimal. */
    val gsmCellIdFormat: SimScoped<NumberFormat> = scopedEnum("gsmCellIdFormat", NumberFormat.DECIMAL, NumberFormat.entries) { it.key }
    /** gNB ID length for splitting an NCI, 22–32 bits; [GNB_LENGTH_AUTO] uses each network's learned length. */
    val gnbLength: SimScoped<Int> = scopedInt("gnbLength", GNB_LENGTH_AUTO)
    /** LTE cell table header layout ([CellsHead]); default centred. */
    val modemCellsHead: SimScoped<CellsHead> = scopedEnum("modemCellsHead", CellsHead.CENTRED, CellsHead.entries) { it.key }
    /** LTE CA matrix (DL) layout ([CaLayout]); default one block. */
    val modemCaLayout: SimScoped<CaLayout> = scopedEnum("modemCaLayout", CaLayout.ONE_BLOCK, CaLayout.entries) { it.key }
    /** Where pages put value names ([NamesSide]); default next to the values. */
    val modemNamesSide: SimScoped<NamesSide> = scopedEnum("modemNamesSide", NamesSide.VALUES, NamesSide.entries) { it.key }
    /** Dense page rows: 1 dp above and below each instead of 4. Default off. */
    val modemDensePages: SimScoped<Boolean> = scopedBool("modemDensePages", false)
    /** What IMS voice is registered over (VoLTE, VoNR, VoWiFi) after the network name in the title. Default off. */
    val modemTitleVoice: SimScoped<Boolean> = scopedBool("modemTitleVoice", false)
    /** SCell colours on the CA matrices and tables; default one step of the app's gradient each. */
    val modemSccInk: SimScoped<SccColors> = run {
        val all = Stored(SccColors.parse(prefs.getString("modemSccInk", null)) ?: SccColors()) {
            prefs.edit().putString("modemSccInk", it.key).apply()
        }
        scoped("modemSccInk", all, { SccColors.parse(prefs.getString(it, null)) }) { own, value -> putString(own, value.key) }
    }
    /** Bands and carriers shown in their own colours ([Highlights]); none by default. */
    val modemHighlights: SimScoped<Highlights> = run {
        val all = Stored(Highlights.parse(prefs.getString("modemHighlights", null)) ?: Highlights()) {
            prefs.edit().putString("modemHighlights", it.key).apply()
        }
        scoped("modemHighlights", all, { Highlights.parse(prefs.getString(it, null)) }) { own, value -> putString(own, value.key) }
    }
    /** Where the highlights show, a switch per place ([HighlightPlace]); all on by default. */
    private val highlightPlaces: Map<HighlightPlace, SimScoped<Boolean>> = HighlightPlace.entries.associateWith { scopedBool(it.key, true) }
    fun highlightPlace(place: HighlightPlace): SimScoped<Boolean> = highlightPlaces.getValue(place)
    /** Row limit per cell table, serving cells included; 0 shows every cell. */
    val modemRowsNrNsa: SimScoped<Int> = scopedInt("modemRowsNrNsa", 6)
    val modemRowsNrSa: SimScoped<Int> = scopedInt("modemRowsNrSa", 8)
    val modemRowsLte: SimScoped<Int> = scopedInt("modemRowsLte", 8)
    val modemRowsOlder: SimScoped<Int> = scopedInt("modemRowsOlder", 8)
    /** Dense cell table rows: no dividers, little padding. Default off. */
    val modemDenseRows: SimScoped<Boolean> = scopedBool("modemDenseRows", false)
    /** Shading for the cells in use (P, S1, S2…) in the cell tables. Default off. */
    val modemServingShade: SimScoped<Boolean> = scopedBool("modemServingShade", false)
    /** NR: the PCI of a cell in use tinted on its row and its other beams' rows. Default off. */
    val modemSameCellBeams: SimScoped<Boolean> = scopedBool("modemSameCellBeams", false)
    /** Line of every modem chart ([ChartLine]); default straight. */
    val modemChartLine: SimScoped<ChartLine> = scopedEnum("modemChartLine", ChartLine.STRAIGHT, ChartLine.entries) { it.key }
    /** Fills the area under the throughput chart lines. Default off. */
    val modemChartFill: SimScoped<Boolean> = scopedBool("modemChartFill", false)
    /** Chart time span, ms; 0 uses each chart's own (two minutes, less with steps). */
    val modemChartSpan: Stored<Long> = run {
        Stored(prefs.getLong("modemChartSpan", 0L)) { prefs.edit().putLong("modemChartSpan", it).apply() }
    }
    /** Signalling and event list order ([ListOrder]); default newest on top. */
    val modemListOrder: SimScoped<ListOrder> = scopedEnum("modemListOrder", ListOrder.NEWEST_ON_TOP, ListOrder.entries) { it.key }
    /** Hints on what each signalling message means (MessageFacts). Default on. */
    val modemSignallingHints: SimScoped<Boolean> = scopedBool("modemSignallingHints", true)
    /** The log's own header above a signalling message's fields (MessageHeaders). Default off. */
    val modemSignallingHeaders: SimScoped<Boolean> = scopedBool("modemSignallingHeaders", false)
    /** In a log or held moment, closing a signalling message moves the page to its moment. Default off. */
    val modemSignallingFollow: SimScoped<Boolean> = scopedBool("modemSignallingFollow", false)
    /** What a signalling message opens on; default overview (fields if it has none). */
    val modemMessagePane: SimScoped<MessagePane> = scopedEnum("modemMessagePane", MessagePane.OVERVIEW, MessagePane.entries) { it.key }
    /** Swipe page order per mode; "" is the default order everywhere. */
    val modemPageOrder: Stored<String> = run {
        Stored(prefs.getString("modemPageOrder", null).orEmpty()) { prefs.edit().putString("modemPageOrder", it).apply() }
    }
    /** Changed colour legends as JSON, "" for defaults; a SIM's override holds only its own changes. */
    val modemLegends: SimScoped<String> = run {
        val all = Stored(prefs.getString("modemLegends", null).orEmpty()) { prefs.edit().putString("modemLegends", it).apply() }
        scoped("modemLegends", all, { prefs.getString(it, null) }) { own, value -> putString(own, value) }
    }
    /** Every choice with per-SIM overrides, so a SIM's overrides can be reset together. */
    val simScoped: List<SimScoped<*>> = listOf(
        nrCellIdFormat, pciFormat, tacFormat, lteCellIdFormat, wcdmaLacFormat, wcdmaCellIdFormat, gsmLacFormat, gsmCellIdFormat, gnbLength,
        modemNamesSide, modemDensePages, modemTitleVoice, modemCellsHead, modemCaLayout, modemSccInk, modemHighlights, modemRowsNrNsa, modemRowsNrSa, modemRowsLte, modemRowsOlder, modemDenseRows, modemServingShade, modemSameCellBeams, modemChartLine, modemChartFill,
        modemListOrder, modemSignallingHints, modemSignallingHeaders, modemSignallingFollow, modemMessagePane, modemLegends,
    ) + highlightPlaces.values

    private fun boolValue(key: String, default: Boolean) =
        Stored(prefs.getBoolean(key, default)) { prefs.edit().putBoolean(key, it).apply() }

    private fun intValue(key: String, default: Int) =
        Stored(prefs.getInt(key, default)) { prefs.edit().putInt(key, it).apply() }

    private fun floatValue(key: String, default: Float) =
        Stored(prefs.getFloat(key, default)) { prefs.edit().putFloat(key, it).apply() }

    private fun <E> enumValue(key: String, default: E, entries: List<E>, keyOf: (E) -> String): Stored<E> {
        val stored = prefs.getString(key, null)
        return Stored(entries.firstOrNull { keyOf(it) == stored } ?: default) { prefs.edit().putString(key, keyOf(it)).apply() }
    }

    /** [all] plus per-SIM values under `<key>@sim1`, `<key>@sim2`; a missing key means the SIM uses [all]. */
    private fun <T> scoped(key: String, all: Stored<T>, read: (String) -> T?, write: android.content.SharedPreferences.Editor.(String, T) -> Unit): SimScoped<T> =
        SimScoped(key, all, List(SimScoped.SLOTS) { slot ->
            val own = "$key@sim${slot + 1}"
            Stored(if (prefs.contains(own)) read(own) else null) { value ->
                prefs.edit().apply { if (value == null) remove(own) else write(own, value) }.apply()
            }
        })

    private fun <E> scopedEnum(key: String, default: E, entries: List<E>, keyOf: (E) -> String): SimScoped<E> =
        scoped(key, enumValue(key, default, entries, keyOf), { own -> prefs.getString(own, null)?.let { stored -> entries.firstOrNull { keyOf(it) == stored } } }) { own, value ->
            putString(own, keyOf(value))
        }

    private fun scopedInt(key: String, default: Int): SimScoped<Int> =
        scoped(key, intValue(key, default), { prefs.getInt(it, default) }) { own, value -> putInt(own, value) }

    private fun scopedBool(key: String, default: Boolean): SimScoped<Boolean> =
        scoped(key, boolValue(key, default), { prefs.getBoolean(it, default) }) { own, value -> putBoolean(own, value) }

    fun setTheme(value: ThemeMode) {
        _theme.value = value
        prefs.edit().putString("theme", value.name).apply()
        applyNightMode()
    }

    /**
     * Tells Android 12+ the app's theme, which it persists, so the launch screen the system draws uses the app's light
     * or dark mode rather than the system's.
     */
    fun applyNightMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val mode = when (_theme.value) {
            ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
            ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
            ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
        }
        runCatching { context.getSystemService(UiModeManager::class.java)?.setApplicationNightMode(mode) }
    }

    fun setGlass(value: Boolean) {
        _glass.value = value
        prefs.edit().putBoolean("glass", value).apply()
    }

    fun setMapStyle(value: MapStyleId) {
        _mapStyle.value = value
        prefs.edit().putString("mapStyle", value.key).apply()
    }

    /** Last map position; a zoomed-out world view on first start. */
    var camera: CameraPosition
        get() = CameraPosition(
            prefs.getFloat("cameraLat", 30f).toDouble(),
            prefs.getFloat("cameraLon", 10f).toDouble(),
            prefs.getFloat("cameraZoom", 4f).toDouble(),
        )
        set(value) {
            prefs.edit().putFloat("cameraLat", value.lat.toFloat()).putFloat("cameraLon", value.lon.toFloat()).putFloat("cameraZoom", value.zoom.toFloat()).apply()
        }

    companion object {
        /** [gnbLength] value for no fixed length: each network's learned one (modem.GnbLengths). */
        const val GNB_LENGTH_AUTO = 0
    }

    private fun reduceTransparency(): Boolean = runCatching {
        // Android has no "reduce transparency"; its closest is the high-contrast text switch.
        SystemSettings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1
    }.getOrDefault(false)
}
