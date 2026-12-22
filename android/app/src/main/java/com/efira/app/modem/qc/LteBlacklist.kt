package com.efira.app.modem.qc

/**
 * LTE channels a SIM must not camp on, in a Qualcomm modem's NV item `blacklist_freq_list`: u32 EARFCNs, an item per
 * SIM, read when the modem starts. The network may still use such a channel as a secondary carrier.
 *
 * Only newer firmware reads the item. The modem's own list of the items its LTE RRC takes (`lte_rrc.conf`) names it
 * there; an X52's doesn't, and that modem camped on a listed channel after a restart all the same. So the list decides
 * whether the app offers it.
 */
internal class LteBlacklist(private val files: OlderLocks.Files) {
    @Volatile private var supported: Boolean? = null

    /** The channels of the SIM in [slot]; null where the firmware has no such list. */
    fun held(slot: Int): List<Int>? {
        val known = supported ?: (files.read(CONF, CONF_MAX)?.let(::names) == true).also { supported = it }
        if (!known) return null
        return files.read(OlderLocks.item(ITEM, slot), READ_MAX)?.let(::channelsOf).orEmpty()
    }

    /** Writes the SIM's channels (empty: none), in force after the modem's next start. */
    fun write(slot: Int, channels: List<Int>) {
        require(channels.size <= MAX) { "the list takes up to $MAX LTE channels" }
        channels.firstOrNull { lteBandForEarfcn(it) == null }?.let { throw IllegalArgumentException("EARFCN $it is in no LTE band") }
        val path = OlderLocks.item(ITEM, slot)
        if (channels.isNotEmpty()) files.write(path, bytesOf(channels)) else if (files.read(path, READ_MAX) != null) files.delete(path)
    }

    companion object {
        const val ITEM = "/nv/item_files/modem/lte/rrc/efs/blacklist_freq_list"
        const val CONF = "/nv/item_files/conf/lte_rrc.conf"

        /** Channels the app writes. */
        const val MAX = 6
        private const val READ_MAX = 256
        private const val CONF_MAX = 131_072

        /** Whether [conf], a line per item path, names the list. */
        fun names(conf: ByteArray): Boolean = String(conf, Charsets.ISO_8859_1).lineSequence().any { it.trim() == ITEM }

        fun channelsOf(bytes: ByteArray): List<Int> = (0 until bytes.size / 4)
            .map { i -> (0 until 4).fold(0L) { sum, b -> sum or ((bytes[i * 4 + b].toLong() and 0xFF) shl (8 * b)) } }
            .filter { it in 0..262_143 }.map { it.toInt() }.distinct()

        fun bytesOf(channels: List<Int>): ByteArray = ByteArray(channels.size * 4) { (channels[it / 4] shr (8 * (it % 4))).toByte() }
    }
}
