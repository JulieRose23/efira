package com.efira.app.modem.qc

/**
 * A Qualcomm DIAG event report (not a log: the modem's notice that something happened, with a few payload bytes), as
 * the diagnostics helper passes it in the signalling ring under [DiagEvents.CODE]: its number in the modem's list and
 * its payload.
 */
class DiagEvent(override val number: Long, override val at: Long, override val sim: Int, val id: Int, val payload: ByteArray) : ModemLog {
    /** Little-endian payload fields at [offset]; null past the end. */
    fun u8(offset: Int): Int? = payload.getOrNull(offset)?.toInt()?.and(0xFF)
    fun u16(offset: Int): Int? = if (offset >= 0 && offset + 2 <= payload.size) (payload[offset].toInt() and 0xFF) or ((payload[offset + 1].toInt() and 0xFF) shl 8) else null
    fun u32(offset: Int): Long? = if (offset >= 0 && offset + 4 <= payload.size) u16(offset)!!.toLong() or (u16(offset + 2)!!.toLong() shl 16) else null
}

/**
 * Event reports the app reads, of those the helper subscribes to (modemd/efira-diagd.c, `EVENT_IDS`), by number in the
 * modem's list: those behind the app's events LTE_Cell_Selection, _Reselection, _Redirection,
 * LTE_Cell_Reselection_Attempt, LTE_Reselection_Failure, RAT_Change, WCDMA_Cell_Reselection, HS_ServCell_Handoff,
 * EVS_Codec_Detected and LTE_ESM_Timer_Expiry. Two more give the LTE radio link failure cause, which replaces the
 * reestablishment request's "other failure" in LTE_Radio_Link_Failure. The helper's one other id (2141, IMS codec
 * initialization) feeds only its own codec state.
 */
object DiagEvents {
    /** The helper's code for an event report in the ring: event number (16 bits), then payload. */
    const val CODE = 0x9300

    /** RAT_CHANGE: current technology (low 4 bits) and previous (high 4 bits), as SYS_RAT numbers. */
    const val RAT_CHANGE = 1105
    /** WCDMA_CELL_SELECTED: UARFCN, PSC (16 bits each). */
    const val WCDMA_CELL_SELECTED = 564
    /** HS_SERVING_CELL_CHANGE: old and new UARFCN, old and new PSC (16 bits each), H-RNTI changed, repoint type. */
    const val HS_SERVING_CELL_CHANGE = 1129
    /**
     * LTE_RRC_NEW_CELL_IND: cause (0 selection, 1 reselection, 2 handover, 3 redirection), EARFCN (16 bits), PCI (16).
     */
    const val LTE_NEW_CELL = 1611
    /** The same with a 32-bit EARFCN. */
    const val LTE_NEW_CELL_EXT = 2568
    /** LTE_RRC_CELL_RESEL_STARTED: EARFCN (16 bits), PCI (16); the _EXT_EARFCN one with a 32-bit EARFCN. */
    const val LTE_RESELECTION_STARTED = 2201
    const val LTE_RESELECTION_STARTED_EXT = 2572
    /** LTE_RRC_CELL_RESEL_FAILURE: EARFCN (16 bits), PCI (16), cause (8); the _EXT_EARFCN one with a 32-bit EARFCN. */
    const val LTE_RESELECTION_FAILURE = 1612
    const val LTE_RESELECTION_FAILURE_EXT = 2569
    /** LTE_ESM_TIMER_EXPIRY: the timer (8 bits). */
    const val LTE_ESM_TIMER_EXPIRY = 1638
    /**
     * VOICE_EVS_PARAMS: VSID (32 bits), then a byte each: encoder and decoder bandwidth, DTX, encoder rate,
     * channel-aware mode, FEC offset, FER rate.
     */
    const val EVS_PARAMS = 2883
    /** LTE_RRC_RADIO_LINK_FAILURE_STAT: RLF count since RRC connected, since LTE active, cause (16 bits each). */
    const val LTE_RLF_STAT = 1995
    /** Its _V2: the same, then the cell the link was lost on: EARFCN (32 bits), PCI (16), global identity (64). */
    const val LTE_RLF_STAT_V2 = 3475

    /**
     * LTE radio link failure causes as text, indexed by the cause in both RLF events (the older event's list stops at
     * 23). 2, 3 and 4 are read as TS 36.331's three RLF triggers: T310 expiry, random access problem from MAC, RLC
     * maximum retransmissions. 8 is the list's end marker, not a cause.
     */
    val RLF_CAUSES = listOf(
        "reconfiguration failure", "handover failure", "T310 expired", "RACH problem", "max RLC retransmissions",
        "integrity check failure", "SIB read failure", "other failure", null, "MIB change", "RF unavailable",
        "PDCP UL failure", "memory flow control", "RRC buffer full", "LTE resume failure", "security mode failure",
        "RACH problem (dual SIM)", "PDCP UL release", "L2 failure", "ELS", "UDC failure", "AS recovery", "NR SSR",
        "NR reconfiguration failure", "dynamic cell lock", "dual SIM inactivity timer", "PDCP DL release", "RACH failure",
    )

    /** An RLF event's cause as text: null for the end marker and past the list. */
    fun rlfCause(event: DiagEvent): String? = event.u16(4)?.let { RLF_CAUSES.getOrNull(it) }

    /** LTE reselection failure causes as text. */
    val RESELECTION_FAILURES = listOf(
        "S Failure", "SIB Read Failure", "DL Weak IND", "Cell Barred", "Non EQ PLMN", "Forbidden TA", "Aborted", "Forbidden CSG ID",
        "IRAT Resel Failure", "Freq Barred", "SIB Read Timeout",
    )

    /** ESM timers by the modem's number. */
    val ESM_TIMERS = mapOf(117 to "T3480", 118 to "T3481", 119 to "T3482", 120 to "T3492")

    /** The modem's SYS_RAT numbers. */
    val RATS = listOf("GSM", "UMTS", "LTE", "TD-SCDMA", "NR")

    /** EVS bandwidths by number. */
    val EVS_BANDWIDTHS = listOf("NB", "WB", "SWB", "FB")

    fun parse(number: Long, at: Long, sim: Int, payload: ByteArray): DiagEvent? {
        if (payload.size < 2) return null
        val id = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
        return DiagEvent(number, at, sim, id and 0x0FFF, payload.copyOfRange(2, payload.size))
    }
}
