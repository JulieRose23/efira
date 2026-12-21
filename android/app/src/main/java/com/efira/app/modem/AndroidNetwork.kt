package com.efira.app.modem

/**
 * A SIM's registration in one domain (CS: calls and SMS; PS: data) from Android's ServiceState, readable by any app
 * with the location and phone permissions.
 */
data class Registration(
    /** "Home", "Roaming", "Searching", "Denied", "Not registered", "Unknown" or "Emergency". */
    val state: String,
    /** Android's technology name: "LTE", "NR", "UMTS", "GSM", "IWLAN". */
    val technology: String? = null,
    /** The network's reject cause (TS 24.301 annex A); null when not rejected. */
    val reject: Int? = null,
    /** Registered network, MCC and MNC concatenated. */
    val plmn: String? = null,
    /** Available services: "Voice", "SMS", "Video", "Data", "MMS", "Emergency". */
    val services: List<String> = emptyList(),
    /** TelephonyManager.NETWORK_TYPE_*; tells GPRS from EDGE, which [technology] does not. */
    val rat: Int? = null,
) {
    /** Short form for events: "Home", "Denied, cause 15 (no suitable cells in tracking area)". */
    val text: String get() = if (reject != null && reject > 0) "$state, ${RejectCauses.text(reject)}" else state

    val registered: Boolean get() = state == HOME || state == ROAMING

    companion object {
        const val HOME = "Home"
        const val ROAMING = "Roaming"
    }
}

/** What the carrier config on this phone (CarrierConfigManager) allows the SIM; the phone obeys it. */
data class CarrierFacts(
    val nsa: Boolean? = null,
    val sa: Boolean? = null,
    val volte: Boolean? = null,
    val vonr: Boolean? = null,
    val vowifi: Boolean? = null,
)

/**
 * Network state Android gives any app besides cells (no root): per-domain registration, NR availability and state,
 * VoPS, the anchor's CA bands, the status bar network type, IMS and the carrier config. Null fields are not reported
 * by this phone.
 */
data class AndroidNetwork(
    val voice: Registration? = null,
    val data: Registration? = null,
    /** NR next to the LTE anchor: "None", "Restricted", "Not restricted", "Connected". */
    val nrState: String? = null,
    /** NR frequency range in use: "Low", "Mid", "High", "mmWave". */
    val nrRange: String? = null,
    /** The cell allows EN-DC (SIB2 upperLayerIndication). */
    val endc: Boolean? = null,
    val nrAvailable: Boolean? = null,
    /** The network forbids EN-DC for this SIM (restrictDCNR). */
    val dcnrRestricted: Boolean? = null,
    /** Network support for IMS voice over PS (VoPS) and for an emergency bearer. */
    val vops: Boolean? = null,
    val emergencyBearer: Boolean? = null,
    /** Not registered: emergency calls only. */
    val emergencyOnly: Boolean? = null,
    /** Registered through a satellite (NetworkRegistrationInfo.isNonTerrestrialNetwork, Android 15+). */
    val satellite: Boolean? = null,
    /** LTE bands aggregated with the anchor, anchor first (some firmware reports them; most only the anchor's). */
    val caBands: List<Int> = emptyList(),
    /** Each carrier's bandwidth as last reported, kHz (in connected mode; an idle SIM keeps the last). */
    val bandwidthsKhz: List<Int> = emptyList(),
    /** The network was selected manually. */
    val manual: Boolean? = null,
    /** Status bar network type as Android chose it: "LTE", "LTE+", "LTE A Pro", "5G", "5G+". */
    val icon: String? = null,
    /** Registered with IMS, and with its voice service (MMTEL) that VoLTE / VoNR calls use. */
    val ims: Boolean? = null,
    val imsVoice: Boolean? = null,
    val config: CarrierFacts? = null,
) {
    val empty: Boolean get() = this == AndroidNetwork()

    companion object {
        /** [nrState] values for NetworkRegistrationInfo.NR_STATE_* 0–3. */
        const val NR_NONE = "None"
        const val NR_RESTRICTED = "Restricted"
        const val NR_NOT_RESTRICTED = "Not restricted"
        const val NR_CONNECTED = "Connected"
    }
}

/** The mobile data link: traffic of the last seconds and Android's capacity estimate. */
data class AndroidRates(
    val downKbps: Int? = null,
    val upKbps: Int? = null,
    /** Telephony's link estimate (the modem's own when given, else per technology), kbit/s. */
    val estimateDownKbps: Int? = null,
    val estimateUpKbps: Int? = null,
)

/**
 * A SIM's Android-side network and link state at one moment, whether mobile data used this SIM
 * ([com.efira.app.modem.qc.DataSimLog]; null when the log does not say) and what its IMS voice is registered over
 * ([com.efira.app.modem.qc.ImsVoiceLog]; null when not registered or not logged).
 */
data class AndroidSide(val network: AndroidNetwork? = null, val rates: AndroidRates? = null, val data: Boolean? = null, val ims: ImsVoice? = null) {
    /**
     * Mobile data used this SIM: from the log, else (older logs) wherever Android's traffic counters were, since they
     * are attributed to that SIM alone (AndroidExtras, without root and on MediaTek).
     */
    val carries: Boolean get() = data ?: (rates?.downKbps != null)
}

/** Common EMM reject causes (TS 24.008 annex G, TS 24.301 annex A). */
object RejectCauses {
    private val NAMES = mapOf(
        2 to "IMSI unknown in HSS", 3 to "illegal UE", 6 to "illegal ME", 7 to "EPS services not allowed", 8 to "EPS and non-EPS services not allowed",
        9 to "UE identity cannot be derived by the network", 10 to "implicitly detached", 11 to "PLMN not allowed", 12 to "tracking area not allowed",
        13 to "roaming not allowed in this tracking area", 14 to "EPS services not allowed in this PLMN", 15 to "no suitable cells in tracking area",
        17 to "network failure", 19 to "ESM failure", 22 to "congestion", 111 to "protocol error",
    )

    fun text(code: Int): String = NAMES[code]?.let { "cause $code ($it)" } ?: "cause $code"
}
