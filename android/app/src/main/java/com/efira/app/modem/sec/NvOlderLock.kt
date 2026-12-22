package com.efira.app.modem.sec

import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.GsmCellId
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.OlderLockRules
import com.efira.app.modem.Rat
import com.efira.app.modem.qc.wcdmaBandForUarfcn
import java.io.IOException

/**
 * GSM and 3G locks through NV, on a Pixel, per SIM (SIM 2's items with a `DS_` / `ds_` prefix):
 *
 * - GSM: the modem keeps to the ARFCN of `GL3.CellLockingFreq` (u16; all bits set: none) while `GL3.CellLocking` is 1.
 *   A channel, no BSIC. Taken and let go when the SIM's radio comes on. Seen on an Exynos 5400: the lock moved the SIM
 *   to a cell 18 dB weaker than its neighbour and held it there; on a channel that is not on air the SIM has no service.
 * - 3G: `UL3.Etc.FixedUarfcn` (u16; 0: none) and the scrambling code of `UL3.Etc.FixedCpich` (u16; all bits set: any).
 *   Set and released here with a modem restart: the radio's start is not known to be enough for it.
 *
 * The menu's "GSM / WCDMA Cell Locking" forms write the same items, and so does the RIL's release. The RIL's record
 * ([EngMenu.lock]) reads one technology's of them. Writes go through [ShannonNv], which journals each element's value
 * before the app's first write.
 */
internal class NvOlderLock(private val nv: ShannonNv) {
    /** The locks of a SIM; [lock] null: none of that technology. */
    data class Held(val gsm: CellLock?, val wcdma: CellLock?) {
        val any: Boolean get() = gsm != null || wcdma != null

        fun of(rat: Rat): CellLock? = if (rat == Rat.GSM) gsm else wcdma
    }

    /** Null when the firmware lacks the items for the SIM in [slot]. */
    fun held(slot: Int): Held? {
        val names = Names.of(slot) ?: return null
        val values = nv.read(names.all)
        fun first(name: String) = values[name]?.elements?.firstOrNull()
        return Held(
            gsm(first(names.gsmSwitch) ?: return null, first(names.gsmChannel) ?: return null),
            wcdma(first(names.wcdmaChannel) ?: return null, first(names.wcdmaCode) ?: return null),
        )
    }

    /** Locks the SIM in [slot] to [channel] of [rat], and for 3G to [code] (null: any). */
    fun lock(slot: Int, rat: Rat, channel: Int, code: Int?) {
        val names = Names.of(slot) ?: throw IOException("this modem has no ${rat.label} lock for SIM ${slot + 1}")
        written(nv.write(lockWrites(names, rat, channel, code), requireAll = true), "take the ${rat.label} lock")
        ModemJournal.add("${rat.label} lock through NV: channel $channel" + (code?.let { ", code $it" } ?: ""), slot)
    }

    fun release(slot: Int, rat: Rat) {
        val names = Names.of(slot) ?: return
        written(nv.write(releaseWrites(names, rat)), "let go of the ${rat.label} lock")
        ModemJournal.add("${rat.label} lock through NV released", slot)
    }

    private fun written(result: NvWriteResult, what: String) {
        if (result.failed.isEmpty() && result.absent.isEmpty()) return
        val why = if (result.intercepted) "; another app holds the modem's AT channel" else ""
        throw IOException("the modem did not $what (${(result.failed + result.absent).distinct().joinToString(", ")})$why")
    }

    class Names(gsm: String, wcdma: String) {
        val gsmSwitch = "${gsm}GL3.CellLocking"
        val gsmChannel = "${gsm}GL3.CellLockingFreq"
        val wcdmaChannel = "${wcdma}UL3.Etc.FixedUarfcn"
        val wcdmaCode = "${wcdma}UL3.Etc.FixedCpich"
        val all = listOf(gsmSwitch, gsmChannel, wcdmaChannel, wcdmaCode)

        companion object {
            /** SIM [slot] from 0; null beyond SIM 2. */
            fun of(slot: Int): Names? = when (slot) {
                0 -> Names("", "")
                1 -> Names("DS_", "ds_")
                else -> null
            }
        }
    }

    companion object {
        /** A GSM lock takes no BSIC; a 3G one is taken with the modem's restart. */
        val RULES = OlderLockRules(codes = setOf(Rat.WCDMA), restart = setOf(Rat.WCDMA), narrows = true)

        private const val MAX_PSC = 511
        private val NONE = byteArrayOf(0xFF.toByte(), 0xFF.toByte())

        fun gsm(switch: ByteArray, channel: ByteArray): CellLock? {
            if (switch.isEmpty() || switch[0].toInt() != 1) return null
            return ShannonNv.numberOf(channel).takeIf { it in 0..GsmCellId.MAX_ARFCN }?.let { CellLock(it.toInt(), -1) }
        }

        fun wcdma(channel: ByteArray, code: ByteArray): CellLock? {
            val number = ShannonNv.numberOf(channel).takeIf { it in 1..0xFFFE } ?: return null
            return CellLock(number.toInt(), ShannonNv.numberOf(code).takeIf { it in 0..MAX_PSC }?.toInt() ?: -1)
        }

        /** The item that turns a lock on comes last, over a complete lock. */
        fun lockWrites(names: Names, rat: Rat, channel: Int, code: Int?): List<NvWrite> = when (rat) {
            Rat.GSM -> {
                if (channel !in 0..GsmCellId.MAX_ARFCN) throw IOException("ARFCN $channel is out of range")
                listOf(NvWrite(names.gsmChannel, 0, ShannonNv.bytesOf(channel.toLong(), 2)), NvWrite(names.gsmSwitch, 0, byteArrayOf(1)))
            }
            Rat.WCDMA -> {
                if (wcdmaBandForUarfcn(channel) == null) throw IOException("UARFCN $channel is in no 3G band")
                if (code != null && code !in 0..MAX_PSC) throw IOException("scrambling code $code is out of range")
                listOf(
                    NvWrite(names.wcdmaCode, 0, code?.let { ShannonNv.bytesOf(it.toLong(), 2) } ?: NONE),
                    NvWrite(names.wcdmaChannel, 0, ShannonNv.bytesOf(channel.toLong(), 2)),
                )
            }
            else -> throw IOException("Shannon: ${rat.label} has a lock of its own")
        }

        fun releaseWrites(names: Names, rat: Rat): List<NvWrite> = when (rat) {
            Rat.GSM -> listOf(NvWrite(names.gsmSwitch, 0, byteArrayOf(0)), NvWrite(names.gsmChannel, 0, NONE))
            Rat.WCDMA -> listOf(NvWrite(names.wcdmaChannel, 0, byteArrayOf(0, 0)), NvWrite(names.wcdmaCode, 0, NONE))
            else -> emptyList()
        }

        /** The band choice that holds a SIM to [rat]: every band of it ([own]), none of the others. */
        fun onlyBands(rat: Rat, own: Map<BandFamily, Set<Int>>): Map<BandFamily, Set<Int>> {
            val family = if (rat == Rat.GSM) BandFamily.GSM else BandFamily.WCDMA
            return listOf(BandFamily.NR_SA, BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM)
                .associateWith { if (it == family) own[it].orEmpty() else emptySet() }
        }
    }
}
