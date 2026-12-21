package com.efira.app.modem.sec

import com.efira.app.modem.sec.UeCapWire.bytes
import com.efira.app.modem.sec.UeCapWire.number
import java.io.ByteArrayOutputStream

/**
 * Codec for `ap_plmn_mapping.binarypb`, which maps PLMNs to Shannon UE capability carrier profiles.
 * Wire layout: `repeated Entry (1) { repeated uint32 plmn = 1; required uint32 conf_id = 2; required string name = 3; }`.
 * Each PLMN is 3-byte BCD packed big-endian into the low 24 bits: `(b2 shl 16) or (b1 shl 8) or b0`.
 */
object UeCapMapping {
    const val FILE_NAME = "ap_plmn_mapping.binarypb"

    /** Sentinel entry matching no real network, routing all PLMNs to `PLATFORM`. */
    private const val STUB_PLMN = 0x99F999
    private const val STUB_CONF_ID = 66
    private const val STUB_NAME = "TEST_FIELD_NA"

    data class Entry(val plmns: List<Int>, val confId: Int, val name: String)

    data class Profile(val name: String, val confId: Int, val fileName: String, val sizeBytes: Long)

    /** Encodes a 3-digit MCC and 2- or 3-digit MNC (or "*" for wildcard MNC) into the 24-bit BCD integer. */
    fun encodePlmn(mcc: String, mnc: String): Int? {
        if (mcc.length != 3 || mcc.any { !it.isDigit() }) return null
        val d = mcc.map { it - '0' }
        val (m1, m2, m3) = when {
            mnc == "*" -> Triple(0xF, 0xF, 0xF)
            mnc.length == 2 && mnc.all { it.isDigit() } -> Triple(mnc[0] - '0', mnc[1] - '0', 0xF)
            mnc.length == 3 && mnc.all { it.isDigit() } -> Triple(mnc[0] - '0', mnc[1] - '0', mnc[2] - '0')
            else -> return null
        }
        val b2 = (d[1] shl 4) or d[0]
        val b1 = (m3 shl 4) or d[2]
        val b0 = (m2 shl 4) or m1
        return (b2 shl 16) or (b1 shl 8) or b0
    }

    /** Decodes a 24-bit BCD PLMN integer to `"MCC-MNC"` (e.g. `"262-02"`, `"310-160"`, `"302-*"`). */
    fun decodePlmn(raw: Int): String {
        val b0 = raw and 0xFF
        val b1 = (raw ushr 8) and 0xFF
        val b2 = (raw ushr 16) and 0xFF
        fun nib(n: Int) = if (n == 0xF) "*" else n.toString()
        val mcc = "${nib(b2 and 0xF)}${nib((b2 ushr 4) and 0xF)}${nib(b1 and 0xF)}"
        val m1 = b0 and 0xF
        val m2 = (b0 ushr 4) and 0xF
        val m3 = (b1 ushr 4) and 0xF
        val mnc = when {
            m1 == 0xF && m2 == 0xF && m3 == 0xF -> "*"
            m3 == 0xF -> "${nib(m1)}${nib(m2)}"
            else -> "${nib(m1)}${nib(m2)}${nib(m3)}"
        }
        return "$mcc-$mnc"
    }

    fun parse(bytes: ByteArray): List<Entry> = runCatching {
        val out = ArrayList<Entry>()
        for (top in UeCapWire.fields(bytes)) {
            if (top.field != 1 || top.wire != 2) continue
            val plmns = ArrayList<Int>()
            var confId: Int? = null
            var name: String? = null
            for (f in UeCapWire.fields(bytes, top.from, top.to)) {
                when {
                    f.field == 1 -> plmns += UeCapWire.numbers(bytes, f).map { it.toInt() }
                    f.field == 2 && f.wire == 0 -> confId = f.value.toInt()
                    f.field == 3 && f.wire == 2 -> name = String(f.payload(bytes), Charsets.UTF_8)
                }
            }
            if (confId != null && name != null) out += Entry(plmns, confId, name)
        }
        out
    }.getOrDefault(emptyList())

    fun encode(entries: List<Entry>): ByteArray = ByteArrayOutputStream().apply {
        for (entry in entries) {
            bytes(1, UeCapWire.message {
                for (plmn in entry.plmns) number(1, plmn.toLong() and 0xFFFFFFFFL)
                number(2, entry.confId.toLong() and 0xFFFFFFFFL)
                bytes(3, entry.name.toByteArray(Charsets.UTF_8))
            })
        }
    }.toByteArray()

    /**
     * Resolves the carrier profile name selected by [bytes] for [simPlmns] (exact MCC-MNC before MCC-* wildcard).
     * Returns `"PLATFORM"` when valid PLMNs match no entry, or `null` if [bytes] or [simPlmns] are empty/invalid.
     */
    fun resolve(bytes: ByteArray, simPlmns: List<String>): String? {
        val entries = parse(bytes)
        if (entries.isEmpty()) return null
        val pairs = simPlmns.mapNotNull { plmn ->
            val parts = plmn.split('-')
            if (parts.size == 2 && encodePlmn(parts[0], parts[1]) != null) parts[0] to parts[1] else null
        }
        if (pairs.isEmpty()) return null
        for ((mcc, mnc) in pairs) {
            val exact = encodePlmn(mcc, mnc) ?: continue
            entries.firstOrNull { exact in it.plmns }?.let { return it.name }
            val wild = encodePlmn(mcc, "*") ?: continue
            entries.firstOrNull { wild in it.plmns }?.let { return it.name }
        }
        return "PLATFORM"
    }

    /** 24-byte stub that leaves all real PLMNs unmapped so the modem loads `PLATFORM`. */
    fun platformForAll(): ByteArray = encode(listOf(Entry(listOf(STUB_PLMN), STUB_CONF_ID, STUB_NAME)))

    /**
     * Patches [base] so [plmns] map to [confId]/[name] (removing them from any existing entry).
     * When [confId] is 0 or [name] is `PLATFORM`, [plmns] are unmapped; if nothing remains, returns [platformForAll].
     */
    fun forCarrier(base: ByteArray, plmns: List<Int>, confId: Int, name: String): ByteArray {
        val target = plmns.toSet()
        val kept = parse(base).mapNotNull { entry ->
            val rest = entry.plmns.filter { it !in target }
            if (rest.isEmpty()) null else entry.copy(plmns = rest)
        }.toMutableList()
        if (confId != 0 && name != "PLATFORM" && target.isNotEmpty()) {
            val idx = kept.indexOfFirst { it.confId == confId && it.name == name }
            if (idx >= 0) {
                val merged = (plmns + kept[idx].plmns).distinct()
                kept[idx] = kept[idx].copy(plmns = merged)
            } else {
                kept.add(0, Entry(plmns.distinct(), confId, name))
            }
        }
        return if (kept.isEmpty()) platformForAll() else encode(kept)
    }
}
