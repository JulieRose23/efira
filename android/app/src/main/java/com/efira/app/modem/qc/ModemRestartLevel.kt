package com.efira.app.modem.qc

/**
 * Whether the kernel restarts the modem alone after it crashes (subsystem restart), as the modem restart over DIAG
 * needs. Kernels before 5.10 say it in msm_subsys (`restart_level` RELATED or SYSTEM), later ones in the modem's
 * remoteproc (`recovery` enabled or disabled). Under SYSTEM the crash takes the whole phone down; with recovery
 * disabled the modem stays down, or the kernel panics where it is set to collect a RAM dump. A phone that says
 * neither (an external modem under esoc, a remoteproc without a modem name, root unreadable) is refused too.
 */
internal object ModemRestartLevel {
    /** Outcome of reading the kernel's modem recovery mode: [refusal] if unsafe (null if safe) and a short [label]. */
    data class Check(val refusal: String?, val label: String?)

    /** Prints `subsys <name> <restart_level>` and `rproc <name> <recovery>` lines; run as root. */
    const val PROBE = "for d in /sys/bus/msm_subsys/devices/*; do echo \"subsys \$(cat \$d/name) \$(cat \$d/restart_level)\"; done 2>/dev/null; " +
        "for d in /sys/class/remoteproc/*; do echo \"rproc \$(cat \$d/name) \$(cat \$d/recovery)\"; done 2>/dev/null"

    /** Null when the kernel restarts the modem alone, by [out] of [PROBE] (null: not run); else why not. */
    fun refusal(out: String?): String? = check(out).refusal

    /** Parses [out] of [PROBE] into both safety decision and display label. */
    fun check(out: String?): Check {
        val rows = out.orEmpty().lines().map { it.trim().split(Regex("\\s+")) }.filter { it.size == 3 }
        rows.firstOrNull { it[0] == "subsys" && it[1] == "modem" }?.let { (_, _, level) ->
            val refusal = if (level.equals("RELATED", ignoreCase = true)) null else "the modem's restart level is $level, so the whole phone would restart"
            return Check(refusal, "msm_subsys: $level")
        }
        rows.firstOrNull { it[0] == "rproc" && modemName(it[1]) }?.let { (_, name, recovery) ->
            val refusal = if (recovery.equals("enabled", ignoreCase = true)) null else "the kernel's recovery of the modem is $recovery, so the modem would not come back until the phone restarts"
            return Check(refusal, "${name.substringAfterLast('.')}: $recovery")
        }
        return Check("the kernel doesn't say whether it restarts the modem alone, so the whole phone could restart", null)
    }

    /** Remoteproc names of the modem: `4080000.remoteproc-mss` on Qualcomm kernels, bare `mss` / `modem` elsewhere. */
    private fun modemName(name: String): Boolean = name.substringAfterLast('-').substringAfterLast('.').lowercase() in setOf("mss", "mpss", "modem")
}
