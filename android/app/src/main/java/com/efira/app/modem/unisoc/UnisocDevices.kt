package com.efira.app.modem.unisoc

/**
 * The modem nodes a UNISOC phone declares in its vendor properties: `ro.vendor.modem.support` is "1", and
 * `ro.vendor.modem.diag`, `.log` and `.tty` name the diagnostic node, the log node and the AT rings' prefix
 * (`/dev/sdiag_lte`, `/dev/slog_lte`, `/dev/stty_lte` on a 4G modem, `_nr` on a 5G one). Apps cannot read these
 * properties, so they are read as root. The helper opens nothing else.
 */
internal data class UnisocDevices(val diag: String?, val log: String?, val tty: String?) {
    /** The helper's arguments: only the declared nodes that exist. */
    fun arguments(): String =
        listOfNotNull(diag?.let { "-diag $it" }, log?.let { "-log $it" }, tty?.let { "-tty $it" }).joinToString(" ")

    companion object {
        /** One root shell call; each property comes back as `key=value` on a line of its own. */
        const val QUERY = "for k in support diag log tty; do echo \"\$k=\$(getprop ro.vendor.modem.\$k)\"; done"

        // Same rules as unisoc_declared_ok in modemd/unisoc_proto.h: nothing else reaches a shell or the helper.
        private val DIAG = Regex("/dev/sdiag_[a-z0-9]+")
        private val LOG = Regex("/dev/slog_[a-z0-9]+")
        private val TTY = Regex("/dev/stty_[a-z0-9]+")
        private const val LONGEST = 32

        /**
         * The declared nodes from [QUERY]'s [lines]; [exists] is asked only for names that passed the rules above (the
         * tty prefix by its ring 0). Null when the phone declares no UNISOC modem or none of its nodes exists.
         */
        fun from(lines: List<String>, exists: (String) -> Boolean): UnisocDevices? {
            val said = lines.mapNotNull { line ->
                val at = line.indexOf('=')
                if (at <= 0) null else line.substring(0, at).trim() to line.substring(at + 1).trim()
            }.toMap()
            if (said["support"] != "1") return null
            fun kept(key: String, pattern: Regex, probe: (String) -> String = { it }): String? =
                said[key]?.takeIf { it.length <= LONGEST && pattern.matches(it) }?.takeIf { exists(probe(it)) }
            val found = UnisocDevices(kept("diag", DIAG), kept("log", LOG), kept("tty", TTY) { "${it}0" })
            return found.takeIf { it.diag != null || it.log != null || it.tty != null }
        }
    }
}
