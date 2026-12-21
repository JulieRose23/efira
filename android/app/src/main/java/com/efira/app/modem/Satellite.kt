package com.efira.app.modem

/**
 * Whether a SIM is served from a satellite. An operator's direct-to-cell satellites are plain LTE cells on its own band
 * (T-Mobile US: band 25, 5 MHz), nothing in their radio tells them from a tower's, but they broadcast a network code
 * of their own, kept apart from the terrestrial one so that phones prefer towers. 3GPP's non-terrestrial cells have
 * bands of their own. From Android 15 the registration says it too (NetworkRegistrationInfo.isNonTerrestrialNetwork,
 * [AndroidNetwork.satellite]).
 */
object Satellite {
    /** MCC + MNC of networks whose cells are only satellites': operators' direct-to-cell codes, then satellite operators'. */
    internal val NETWORKS = setOf(
        "310830", // T-Mobile US, band 25
        "312190", // T-Mobile US, emergency calls without its subscription
        "302723", // Rogers, band 2
        "338110", // FLOW
        "50511", // Telstra
        "50559", "50560", // Starlink, Australia
        "53002", // Spark, band 7
        "53013", // One NZ, bands 3 and 7
        "53014", // 2degrees, band 8
        "23402", // O2 UK; its towers broadcast 234-10
        "21416", // Orange Spain
        "44055", // KDDI, band 1
        "73029", // Chile, band 2
        "72435", // Vivo, band 7
        "255707", // Kyivstar
        "90103", // Iridium
        "90105", "90106", // Thuraya
        "90108", // SpaceX
        "90110", // Omnispace
        "90111", // Inmarsat
        "90129", // Myriota
        "90130", // OQ Technology
        "90150", // EchoStar Mobile
        "90151", // Ligado
        "90157", // AST SpaceMobile
        "90170", // Bureau 1440
        "90194", // Intelsat
        "90197", // Satelio
        "90198", // Skylo
    )

    /**
     * The networks among [NETWORKS] that Starlink's satellites serve. Their cells name the serving satellite: the eNB ID
     * is the number in the satellite's catalogue name (eNB 11542: STARLINK-11542), the cell's own 8 bits label a beam of
     * it, and the TAC a fixed patch of ground. One satellite's eNB ID turns up in several countries' networks (11383:
     * 310-830, 234-02, 440-55).
     */
    private val STARLINK = setOf(
        "310830", "312190", "302723", "23402", "21416", "255707", "44055", "50511", "50559", "50560", "53002", "53013", "72435",
        "73029", "90108",
    )

    /** A Starlink satellite serving a cell, by its catalogue number, and the beam label within it. */
    data class StarlinkBeam(val satellite: Int, val beam: Int) {
        val name: String get() = "STARLINK-$satellite"
    }

    /** The satellite and beam an LTE cell of a Starlink network is; null for any other cell. */
    fun starlink(cell: RadioCell): StarlinkBeam? {
        if (cell.rat != Rat.LTE) return null
        val eci = cell.cellId ?: return null
        val mcc = cell.mcc ?: return null
        val mnc = cell.mnc ?: return null
        if (mcc + mnc !in STARLINK || eci !in 0 until (1L shl 28)) return null
        return StarlinkBeam((eci shr 8).toInt(), (eci and 0xFF).toInt())
    }

    /** NTN bands: NR n254-n256 (TS 38.101-5), LTE 255 and 256 for IoT over satellite (TS 36.102). */
    private val NTN_BANDS = 254..256

    /** [cell] is a satellite's, or Android says the SIM's [network] is non-terrestrial. */
    fun serves(cell: RadioCell?, network: AndroidNetwork?): Boolean = network?.satellite == true || cell != null && cellIs(cell)

    internal fun cellIs(cell: RadioCell): Boolean {
        val mcc = cell.mcc
        val mnc = cell.mnc
        if (mcc != null && mnc != null && mcc + mnc in NETWORKS) return true
        val band = cell.band ?: return false
        return (cell.rat == Rat.LTE || cell.rat == Rat.NR) && band in NTN_BANDS
    }
}
