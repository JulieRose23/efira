package com.efira.app.modem

enum class NrMode(val label: String) { BOTH("SA+NSA"), NSA("NSA"), SA("SA") }

/** The UE's usage setting (3GPP). Voice-centric leaves LTE for 3G/2G (and SA for LTE) where voice is unavailable. */
enum class UsageSetting(val label: String) { VOICE("Voice-centric"), DATA("Data-centric") }

/** A band list the modem keeps. For NR some modems keep NSA and SA lists apart; others (X52) keep one for both. */
enum class BandFamily(val title: String, val prefix: String) {
    LTE("LTE", "B"), NR("NR", "n"), NR_NSA("NR NSA", "n"), NR_SA("NR SA", "n"), WCDMA("WCDMA", "B"), GSM("GSM", ""),
    CDMA("CDMA", "BC"),
}

/** A cell lock on channel [earfcn]; [pci] (BSIC for GSM, scrambling code for 3G) −1 locks the whole channel. */
data class CellLock(val earfcn: Int, val pci: Int) {
    override fun toString(): String = if (pci < 0) "$earfcn" else "$earfcn / $pci"

    /** Formats the lock for [rat]; a GSM code is a BSIC, written by [bsicText]. */
    fun text(rat: Rat, between: String = " / "): String = if (pci < 0) "$earfcn" else earfcn.toString() + between + (if (rat == Rat.GSM) bsicText(pci) else pci.toString())

    companion object {
        /** Formats a BSIC as its NCC and BCC digits ("21" for NCC 2, BCC 1, i.e. 17). */
        fun bsicText(bsic: Int): String = "${(bsic shr 3) and 7}${bsic and 7}"

        /** Parses the [bsicText] form ("21"; "6" for NCC 0); null when invalid. */
        fun bsicOf(text: String): Int? {
            if (text.length !in 1..2 || text.any { it !in '0'..'7' }) return null
            val digits = text.padStart(2, '0')
            return (digits[0] - '0') * 8 + (digits[1] - '0')
        }
    }
}

/** Network selection; [manual] false is automatic. [mncDigits] is 3 for a three-digit MNC (310 030 vs 310 30). */
data class PlmnLock(val manual: Boolean, val mcc: Int, val mnc: Int, val mncDigits: Int = if (mnc > 99) 3 else 2) {
    override fun toString(): String = "%03d %s".format(mcc, mnc.toString().padStart(mncDigits, '0'))

    fun holds(other: PlmnLock): Boolean = manual && mcc == other.mcc && mnc == other.mnc

    companion object {
        /** Parses a manual lock from its [toString] form ("262 23", "310 030"); null when invalid. */
        fun parse(text: String): PlmnLock? {
            val (mcc, mnc) = text.trim().split(' ').takeIf { it.size == 2 } ?: return null
            if (mcc.length != 3 || mnc.length !in 2..3) return null
            return PlmnLock(true, mcc.toIntOrNull() ?: return null, mnc.toIntOrNull() ?: return null, mnc.length)
        }
    }
}

/**
 * A SIM's modem restrictions: technologies, bands per family, NR mode and cell locks. [hardware] is all the modem
 * supports; a list is forced when it leaves some of that out. The modem keeps it all across reboots until cleared.
 */
data class Forcing(
    val technologies: Set<Rat>,
    val bands: Map<BandFamily, Set<Int>>,
    val nrMode: NrMode,
    val hardware: Map<BandFamily, Set<Int>>,
    /** Null when the modem does not report it. */
    val lteCells: List<CellLock>?,
    /** NR cell lock as the modem names it ("pci", "arfcn"…); null when none or unknown. */
    val nrCell: String?,
    /** True when the modem keeps separate NSA and SA band lists; null when unknown. */
    val nrSeparate: Boolean? = null,
    /** Max cells of one channel in a lock (Shannon: one). [pciOptional]: a whole channel can be locked. */
    val maxCells: Int = 6,
    /** Whole LTE channels one lock may cover (Shannon through NV: the list's length); 1 where a lock is one channel. */
    val maxChannels: Int = 1,
    val pciOptional: Boolean = false,
    /** True when the NR mode differs from the modem default; null: any mode but SA+NSA counts. */
    val nrModeForced: Boolean? = null,
    /** The modem's own name for an NR mode outside [NrMode] ("Disable"). */
    val nrModeText: String? = null,
    /** NR cell or channel lock, where the app can set one; null otherwise. */
    val nrCells: List<CellLock>? = null,
    /** True when an NR lock applies to SA only (Shannon, MediaTek); false: to NR in any mode, the NSA leg too. */
    val nrLockSa: Boolean = true,
    /** Network selection (Qualcomm: the modem's; Shannon: Android's, via telephony); null if unknown or unsettable. */
    val plmn: PlmnLock? = null,
    /** True when cell locks take effect and are released only after a reboot (Shannon). */
    val lockOnRestart: Boolean = false,
    /** A cell lock was set or released since boot; it takes effect after the next reboot. */
    val lockPending: Boolean = false,
    /**
     * True when a whole-channel LTE lock takes effect only on modem start (Qualcomm SIM 2). The app then restarts the
     * modem: about a minute without service on both SIMs.
     */
    val channelRestart: Boolean = false,
    /** Whether the app can set the NR mode (without root, only through Samsung's own control). */
    val nrModeSettable: Boolean = true,
    /** False when a cell lock can only hold the channel, not a PCI (Android's radio HAL). */
    val pciLock: Boolean = true,
    /** The modem usually treats a channel lock as a band lock (Qualcomm via Android's radio HAL, without root). */
    val channelAsBand: Boolean = false,
    /** An LTE cell lock the modem reports only as text (set by another tool). */
    val lteCellText: String? = null,
    /** The access path when it is not the app's own root path ("Shizuku · Android radio HAL"). */
    val via: String? = null,
    /** [via] still reaches the modem's own settings, which it keeps like the app's root path does. */
    val viaModemMenu: Boolean = false,
    /** EN-DC state where Android can switch it (without root); null otherwise. */
    val enDc: Boolean? = null,
    /** How the modem deviates from the forcing (camped outside a band lock…), as a sentence; null when it does not. */
    val note: String? = null,
    /** Why the technologies the app set did not stick (the system restored its own), as a sentence; else null. */
    val technologiesNote: String? = null,
    /**
     * Bands this phone has been on, for families whose [hardware] is every band of the standard rather than the
     * modem's list (Android's radio HAL, without root). A family absent here has the modem's list.
     */
    val seen: Map<BandFamily, Set<Int>> = emptyMap(),
    /** NR missing from [technologies] due to the phone: MIUI keeps 5G only on the data SIM. */
    val technologiesByPhone: Boolean = false,
    /**
     * Technologies Android's settings disable on this SIM, read with root: GSM when 2G is disallowed ([AllowTwoG]).
     * Not a forcing; releasing the technologies does not restore them.
     */
    val androidOff: Set<Rat> = emptySet(),
    /**
     * Default bands where the modem lists more than it uses (a Pixel's MediaTek modem): releasing a lock restores
     * these, and any other set counts as a lock. A family absent here uses all of [hardware].
     */
    val own: Map<BandFamily, Set<Int>> = emptyMap(),
    /** The SIM's usage setting where the app can read and set it (Qualcomm; Shannon via Android 13+); else null. */
    val usage: UsageSetting? = null,
    /** The usage setting before the app changed it; null when the app has not. */
    val usageBefore: UsageSetting? = null,
    /** GSM cell (code = BSIC) or channel lock, where the app can set one (MediaTek listing 2G for locks); else null. */
    val gsmCells: List<CellLock>? = null,
    /** The same for 3G: the channel (UARFCN) and the scrambling code. */
    val wcdmaCells: List<CellLock>? = null,
    /** LTE carrier aggregation state where the modem has a switch for it (MediaTek); null otherwise. */
    val aggregation: Boolean? = null,
    /** Android's band mode page is there and helps (a Qualcomm radio without root): its «Automatic» gives back 2G and 3G. */
    val androidBandMenu: Boolean = false,
    /** Said in the 2G and 3G band editors: such a lock may not be taken back fully on this path; else null. */
    val legacyBandsNote: String? = null,
    /** Bands the modem has off with no lock on their family: the access path can't name them (GSM 1800). */
    val off: Map<BandFamily, Set<Int>> = emptyMap(),
    /**
     * Why bands and technologies can't be set: the modem's menu lacks the page the app sets them through (Shannon
     * firmware with another band menu); null otherwise. [hardware] is then empty and the NR mode stays settable.
     */
    val bandsNote: String? = null,
) {
    val modeForced: Boolean get() = nrModeForced ?: (nrMode != NrMode.BOTH)

    val modeLabel: String get() = nrModeText ?: nrMode.label

    /**
     * Band lists of this modem: one NR list unless it is known to keep two; CDMA's only while CDMA or 1xEV can be
     * chosen ([available]).
     */
    val families: List<BandFamily>
        get() = BandFamily.entries.filter { family ->
            !hardware[family].isNullOrEmpty() && when (family) {
                BandFamily.NR -> nrSeparate != true
                BandFamily.NR_NSA, BandFamily.NR_SA -> nrSeparate == true
                BandFamily.CDMA -> Rat.CDMA in available || Rat.EVDO in available
                else -> true
            }
        }

    val available: Set<Rat>
        get() = buildSet {
            if (!hardware[BandFamily.GSM].isNullOrEmpty()) add(Rat.GSM)
            if (!hardware[BandFamily.WCDMA].isNullOrEmpty()) add(Rat.WCDMA)
            if (!hardware[BandFamily.LTE].isNullOrEmpty()) add(Rat.LTE)
            if (!hardware[BandFamily.NR].isNullOrEmpty()) add(Rat.NR)
            if (Rat.CDMA in technologies && !hardware[BandFamily.CDMA].isNullOrEmpty()) add(Rat.CDMA)
            if (Rat.EVDO in technologies && !hardware[BandFamily.CDMA].isNullOrEmpty()) add(Rat.EVDO)
        }

    /** [technologies] as listed for the user: CDMA and 1xEV only where they can be chosen ([available]). */
    val shownTechnologies: Set<Rat> get() = technologies.filterTo(LinkedHashSet()) { (it != Rat.CDMA && it != Rat.EVDO) || it in available }

    val openTechnologies: Set<Rat> get() = (available - androidOff).ifEmpty { available }

    val technologiesForced: Boolean get() = !technologies.containsAll(openTechnologies) && !technologiesByPhone

    /** Allowed bands of the family that the hardware has; the modem's list may also name bands it lacks. */
    fun allowed(family: BandFamily): Set<Int> = bands[family].orEmpty() intersect hardware[family].orEmpty()

    /** The family's bands with nothing forced; releasing a lock returns to these. */
    fun open(family: BandFamily): Set<Int> = own[family] ?: hardware[family].orEmpty()

    fun forced(family: BandFamily): Boolean = allowed(family) != open(family)

    val cellForced: Boolean
        get() = !lteCells.isNullOrEmpty() || lteCellText != null || nrCell != null || !nrCells.isNullOrEmpty() || !gsmCells.isNullOrEmpty() || !wcdmaCells.isNullOrEmpty()

    fun cells(rat: Rat): List<CellLock>? = when (rat) {
        Rat.GSM -> gsmCells
        Rat.WCDMA -> wcdmaCells
        Rat.LTE -> lteCells
        Rat.NR -> nrCells
        Rat.CDMA, Rat.EVDO -> null
    }

    val plmnForced: Boolean get() = plmn?.manual == true

    /** True when the app changed it from what the phone had (tablets and modems are data-centric by default). */
    val usageForced: Boolean get() = usage != null && usageBefore != null && usage != usageBefore

    val any: Boolean get() = technologiesForced || families.any(::forced) || modeForced || cellForced || plmnForced || usageForced

    /** One-line summary of what is forced ("LTE, NR · LTE B3, B7 · cell 1300/429"); empty when nothing is. */
    fun summary(): String = buildList {
        if (technologiesForced) add(shownTechnologies.sortedBy { it.ordinal }.joinToString(", ") { it.label })
        for (family in families) {
            if (forced(family)) add("${family.title} " + allowed(family).sorted().joinToString(", ") { family.prefix + it })
        }
        if (modeForced) add("NR $modeLabel")
        lteCells?.takeIf { it.isNotEmpty() }?.let { cells -> add("cell " + cells.joinToString(", ") { if (it.pci < 0) "${it.earfcn}" else "${it.earfcn}/${it.pci}" }) }
        lteCellText?.let { add("cell ($it)") }
        nrCell?.let { add("NR cell ($it)") }
        nrCells?.takeIf { it.isNotEmpty() }?.let { cells -> add("NR cell " + cells.joinToString(", ") { if (it.pci < 0) "${it.earfcn}" else "${it.earfcn}/${it.pci}" }) }
        wcdmaCells?.takeIf { it.isNotEmpty() }?.let { cells -> add("WCDMA cell " + cells.joinToString(", ") { it.text(Rat.WCDMA, "/") }) }
        gsmCells?.takeIf { it.isNotEmpty() }?.let { cells -> add("GSM cell " + cells.joinToString(", ") { it.text(Rat.GSM, "/") }) }
        plmn?.takeIf { it.manual }?.let { add("PLMN $it") }
        usage?.takeIf { usageForced }?.let { add(it.label) }
    }.joinToString(" · ")
}

sealed class ForcingCommand {
    data class Technologies(val technologies: Set<Rat>) : ForcingCommand()
    data class Bands(val family: BandFamily, val bands: Set<Int>) : ForcingCommand()
    data class Mode(val mode: NrMode) : ForcingCommand()

    /**
     * Locks to these cells of one channel; no PCIs locks the whole channel. [more]: further whole channels, where
     * [Forcing.maxChannels] allows them (then without PCIs).
     */
    data class LockCells(val earfcn: Int, val pcis: List<Int>, val more: List<Int> = emptyList()) : ForcingCommand()
    data object ReleaseCells : ForcingCommand()

    /** Locks to one NR cell, or to its whole channel without a PCI; [arfcn] is the SSB's. */
    data class LockNrCell(val arfcn: Int, val pci: Int?) : ForcingCommand()
    data object ReleaseNrCell : ForcingCommand()

    /**
     * Locks to one GSM or 3G cell, or to its whole channel without [code] (BSIC or scrambling code). [pcs1900]: the
     * channel is in the 1900 MHz band, since ARFCNs 512–810 exist in 1800 too. The modem holds one cell lock across
     * technologies, so [ReleaseCells] releases this one too.
     */
    data class LockCellOf(val rat: Rat, val channel: Int, val code: Int?, val pcs1900: Boolean = false) : ForcingCommand()

    data class Aggregation(val on: Boolean) : ForcingCommand()

    data class LockPlmn(val mcc: Int, val mnc: Int, val mncDigits: Int = if (mnc > 99) 3 else 2) : ForcingCommand()
    data object ReleasePlmn : ForcingCommand()

    data class Usage(val usage: UsageSetting) : ForcingCommand()

    /**
     * Clears everything: all technologies and bands, no cell or network lock, NR mode back to SA+NSA if forced (a mode
     * the phone set itself stays), and the original usage setting.
     */
    data class ClearAll(val state: Forcing) : ForcingCommand()

    /** One line for the log. */
    fun describe(): String = when (this) {
        is Technologies -> "Network type " + technologies.sortedBy { it.ordinal }.joinToString(" + ") { it.label }
        is Bands -> family.title + " bands " + (if (bands.isEmpty()) "all" else bands.sorted().joinToString(", "))
        is Mode -> "NR " + mode.label
        is LockCells -> if (pcis.isEmpty()) "Frequency lock " + (listOf(earfcn) + more).joinToString(", ") else "Cell lock " + pcis.joinToString(", ") { "$earfcn/$it" }
        ReleaseCells -> "Cell lock released"
        is LockNrCell -> "NR cell lock " + (pci?.let { "$arfcn/$it" } ?: "$arfcn")
        ReleaseNrCell -> "NR cell lock released"
        is LockCellOf -> (if (rat == Rat.GSM) "GSM" else "WCDMA") + " cell lock " + CellLock(channel, code ?: -1).text(rat, "/")
        is Aggregation -> "Carrier aggregation " + if (on) "on" else "off"
        is LockPlmn -> "PLMN lock " + PlmnLock(true, mcc, mnc, mncDigits)
        ReleasePlmn -> "PLMN lock released"
        is Usage -> "Usage setting " + usage.label.lowercase()
        is ClearAll -> "Clear all forcings"
    }
}

/**
 * Result of a command: the modem state after it, an error if any, and a note from the access path (without root:
 * what the radio accepted and what it did not).
 */
class ForcingResult(val state: Forcing?, val error: String?, val note: String? = null)
