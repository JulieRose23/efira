package com.efira.app.modem.qc

/** A raw item from the DIAG helper, in the modem's logging order: a signalling message or a RACH log. */
sealed interface ModemLog {
    /** The helper's sequence number for the log. */
    val number: Long

    /** System.currentTimeMillis() when the helper received it. */
    val at: Long

    /** The modem's subscription, 1 or 2. */
    val sim: Int
}

/** A time on the cell's clock: radio frame (0–1023) and subframe (0–9, 1 ms each). */
data class RadioTick(val frame: Int, val subframe: Int) {
    /** Milliseconds from [earlier] to this one, across the clock's wrap (every 10.24 s). */
    fun since(earlier: RadioTick): Int = ((frame * 10 + subframe) - (earlier.frame * 10 + earlier.subframe)).mod(10_240)

    override fun toString(): String = "$frame.$subframe"
}

/** The cell's random access settings (SIB2) as the modem's MAC applied them. */
data class RachConfig(
    /** preambleInitialReceivedTargetPower, dBm. */
    val targetPower: Int,
    /** powerRampingStep, dB. */
    val rampingStep: Int,
    /** sizeOfRA-PreamblesGroupA and numberOfRA-Preambles. */
    val groupASize: Int,
    val preambles: Int,
    /** preambleTransMax: preambles sent before the access gives up. */
    val maxPreambles: Int,
    /** mac-ContentionResolutionTimer, ms. */
    val contentionTimerMs: Int,
    /**
     * messageSizeGroupA, bytes. Fields from here to [highSpeed] are null where the modem doesn't log them (Shannon:
     * only the MAC's preamble, power ramping and supervision settings).
     */
    val groupAMessageBytes: Int?,
    /** The phone's power limit on the cell, dBm. */
    val maxPower: Int?,
    /** deltaPreambleMsg3, dB. */
    val msg3Offset: Int?,
    val prachConfigIndex: Int?,
    val zeroCorrelationZone: Int?,
    val rootSequence: Int?,
    val frequencyOffset: Int?,
    val highSpeed: Boolean?,
    /** maxHARQ-Msg3Tx. */
    val maxMsg3Transmissions: Int,
    /** ra-ResponseWindowSize, subframes. */
    val responseWindow: Int,
)

/**
 * A random access response's uplink grant, as TS 36.213 §6.2 packs it into 20 bits, without its resource blocks: those
 * depend on the carrier bandwidth, which the log lacks ([Msg3Blocks] with it), and Qualcomm's own Msg3 log gives them
 * directly.
 */
data class RachGrant(val hopping: Boolean, val mcs: Int, val tpcDb: Int, val delayed: Boolean, val csiRequest: Boolean)

/**
 * The modem's LTE random access logs: the trigger, the four messages and how each try ended. A field is null when the
 * log version's layout isn't known; the log still counts as an event. Nothing identifying the subscriber is kept: the
 * contention identity (part of the S-TMSI) is skipped.
 */
sealed class RachLog : ModemLog

/**
 * Msg3's resource blocks, and its size in bytes where the table has it, from a response's 20-bit grant [bits] on an
 * uplink [width] blocks wide: a resource indication value (TS 36.213 §8.1.1). Null with frequency hopping, whose blocks
 * take part of the value, or for one that does not fit the carrier.
 */
data class Msg3Blocks(val start: Int, val count: Int, val bytes: Int?) {
    companion object {
        fun of(bits: Int, width: Int): Msg3Blocks? {
            if (width <= 0 || bits and 0x80000 != 0) return null
            val value = (bits shr 9) and 0x3FF
            var count = value / width + 1
            var start = value % width
            if (start + count > width) {
                count = width - count + 2
                start = width - 1 - start
            }
            if (count < 1 || start < 0 || start + count > width) return null
            return Msg3Blocks(start, count, BLOCK_BITS.getOrNull((bits shr 5) and 0xF)?.getOrNull(count - 1)?.div(8))
        }

        /** Transport block bits by MCS 0–10 (the same I_TBS, TS 36.213 Table 8.6.1-1) and 1–6 blocks (Table 7.1.7.2.1-1). */
        private val BLOCK_BITS = listOf(
            intArrayOf(16, 32, 56, 88, 120, 152), intArrayOf(24, 56, 88, 144, 176, 208), intArrayOf(32, 72, 144, 176, 208, 256),
            intArrayOf(40, 104, 176, 208, 256, 328), intArrayOf(56, 120, 208, 256, 328, 408), intArrayOf(72, 144, 224, 328, 424, 504),
            intArrayOf(328, 176, 256, 392, 504, 600), intArrayOf(104, 224, 328, 472, 584, 712), intArrayOf(120, 256, 392, 536, 680, 808),
            intArrayOf(136, 296, 456, 616, 776, 936), intArrayOf(144, 328, 504, 680, 872, 1032),
        )
    }
}

/** 0xB061: the MAC starts an access. */
class RachTrigger(
    override val number: Long, override val at: Long, override val sim: Int,
    /** 0 connection request, 1 radio link failure, 2 uplink data, 3 downlink data, 4 handover. */
    val reason: Int?,
    val contention: Boolean?,
    /** Path loss the preamble power is computed from, dB. */
    val pathLoss: Int?,
    val config: RachConfig?,
    /** Another try of the access whose last try just failed (Shannon tells of each preamble alike). */
    val retry: Boolean = false,
) : RachLog()

/** 0xB167 / 0xB240: a preamble sent (LTE, Cat-M1, or NB-IoT). */
class RachMsg1(
    override val number: Long, override val at: Long, override val sim: Int,
    val preamble: Int?,
    /** Zadoff–Chu root and cyclic shift of the preamble (or NB-IoT subcarrier index / offset). */
    val root: Int?,
    val cyclicShift: Int?,
    /** Power asked for by the cell's settings and path loss, and power actually sent, dBm. */
    val txPower: Int?,
    val actualTxPower: Int?,
    val sent: RadioTick?,
    /** The response window. */
    val windowStart: RadioTick?,
    val windowEnd: RadioTick?,
    val raRnti: Int?,
    /** Cat-M1 / NB-IoT coverage enhancement level (0–3 for Cat-M1, 0–2 for NB-IoT) and PRACH repetitions. */
    val ceLevel: Int? = null,
    val repetitions: Int? = null,
    val catM1: Boolean = false,
    val nbiot: Boolean = false,
    /** NB-IoT v3 actual TX power in tenths of a dBm when fractional. */
    val powerTenths: Int? = null,
) : RachLog()

/** 0xB168: the random access response. */
class RachMsg2(
    override val number: Long, override val at: Long, override val sim: Int,
    val received: RadioTick?,
    /** In steps of 16 Ts, 78 m each. */
    val timingAdvance: Int?,
    val temporaryRnti: Int?,
) : RachLog()

/** 0xB169 / 0xB242: the phone's first scheduled transmission (Msg3). */
class RachMsg3(
    override val number: Long, override val at: Long, override val sim: Int,
    val sent: RadioTick?,
    val rbStart: Int?,
    val rbCount: Int?,
    val mcs: Int?,
    val harq: Int?,
    /** Cat-M1 (0xB169 v2/v3) or NB-IoT (0xB242) Msg3 repetitions. */
    val repetitions: Int? = null,
    val nbiot: Boolean = false,
) : RachLog()

/** 0xB16A: contention resolution. */
class RachMsg4(
    override val number: Long, override val at: Long, override val sim: Int,
    val received: RadioTick?,
    val passed: Boolean?,
) : RachLog()

/** 0xB062: one access try ended. */
class RachAttemptEnd(
    override val number: Long, override val at: Long, override val sim: Int,
    /** Try number, from 1. */
    val counter: Int?,
    /** 0 success, 1 no response (Msg2), 2 contention timer expired, 3 contention lost, 4 aborted. */
    val result: Int?,
    val contention: Boolean?,
    val preamble: Int?,
    /** PREAMBLE_RECEIVED_TARGET_POWER of this try, dBm: the cell's target plus ramping so far. */
    val targetPower: Int?,
    val backoffMs: Int?,
    val temporaryRnti: Int?,
    val timingAdvance: Int?,
    val grant: RachGrant?,
    /** Msg3 size, bytes. */
    val grantBytes: Int?,
    val uplinkEarfcn: Int?,
    /**
     * Where the modem logs the try in one record (Shannon 0x17): the power asked for by settings and path loss, the
     * power sent (dBm), and the RA-RNTI. Qualcomm's come with Msg1.
     */
    val txPower: Int? = null,
    val actualTxPower: Int? = null,
    val raRnti: Int? = null,
    /**
     * The cell's settings and path loss when they arrive only after the trigger (Shannon sends them during connection
     * setup); the access uses them when its trigger had none.
     */
    val config: RachConfig? = null,
    val pathLoss: Int? = null,
    /** The try's cell, where the record names it (Shannon 0x17). */
    val earfcn: Int? = null,
    val pci: Int? = null,
    /** Msg3's blocks, where only the grant names them (Shannon); Qualcomm's come with Msg3. */
    val rbStart: Int? = null,
    val rbCount: Int? = null,
    /**
     * A success told at the response, before contention resolution (Shannon): should that fail, another end with the same
     * temporary C-RNTI says so.
     */
    val early: Boolean = false,
) : RachLog()

/** A step of an NR random access try (Shannon 0xF1 20, its last byte). */
enum class NrRachStep {
    /** Preamble sent. */
    MSG1,
    /** No response within the window: the next try follows, or the access gives up. */
    NO_RESPONSE,
    /** RAR received for the preamble; it carries the timing advance. */
    RESPONSE,
    /** Contention resolved. */
    RESOLVED,
    SUCCESS,
    /** The access gave up: the cell's maximum number of preambles went unanswered. */
    FAILURE,
}

/**
 * One step of an NR random access try (Shannon 0xF1 20, one record per step): the try number within the access, the
 * preamble, the target SSB and its level, and the RAR's timing advance once received.
 */
class NrRachRecord(
    override val number: Long, override val at: Long, override val sim: Int,
    val step: NrRachStep,
    val counter: Int?,
    val preamble: Int?,
    val ssb: Int?,
    /** The SSB's RSRP as measured for the try, dBm. */
    val ssbRsrp: Int?,
    val timingAdvance: Int?,
) : RachLog()

/**
 * The PRACH as the physical layer sent it (Shannon 0xF1 12): the cell's configuration index and the power, 0.1 dBm.
 * The modem logs it without a SIM ([sim] 0); it belongs to the access in progress.
 */
class NrPrachSent(
    override val number: Long, override val at: Long, override val sim: Int,
    val configIndex: Int?,
    val powerTenths: Int?,
    /** Try number within the access and preamble, matching an [NrRachRecord] try. */
    val counter: Int?,
    val preamble: Int?,
) : RachLog()

/** The C-RNTI the NR connection got from its access; null once it ends (Shannon 0xF2 62). */
class NrConnectionRnti(
    override val number: Long, override val at: Long, override val sim: Int,
    val rnti: Int?,
) : RachLog()

/**
 * 0xB889 (Qualcomm): the NR MAC starts an access. Reason in the MAC's numbering: 0 connection request, 1 radio link
 * failure, 2 handover, 3 uplink data, 4 downlink data, 6 beam failure, 7 system information request, 8 resume, 9 back
 * in service, 10 DRX cycle clash, 11 timing out of range. Also: whether it has a dedicated preamble (contention free;
 * null where the modem leaves it to the try), the target C-RNTI, and the contention kind (0 contention free,
 * 1 resolved by a downlink MAC CE, 2 by an uplink grant, 3 by a PDCCH to the C-RNTI, 4 mixed).
 */
class NrRachTrigger(
    override val number: Long, override val at: Long, override val sim: Int,
    val reason: Int?,
    val contentionFree: Boolean?,
    val cRnti: Int?,
    val contentionKind: Int? = null,
) : RachLog()

/**
 * 0xB88A (Qualcomm): one NR random access try as the MAC summarizes it at its end: try number, target SSB, [result]
 * (modem numbering: 0 success; 1 no response in the window, 2 response for another preamble, 3 pruned, 4 backoff only,
 * i.e. the four with no response for this preamble; 5 contention timer expired, 6 contention lost, 7 aborted), the
 * cell's PRACH configuration, the preamble with its root and RA-RNTI, the preamble's and response's times on the
 * cell's clock (frame, subframe), and the response's temporary C-RNTI and timing advance. Unknown versions give the
 * log without fields.
 */
class NrRachTry(
    override val number: Long, override val at: Long, override val sim: Int,
    val counter: Int?,
    val ssb: Int?,
    val result: Int?,
    val contentionFree: Boolean?,
    /** The try got the response (Msg2) and the contention resolution (Msg4). */
    val answered: Boolean,
    val resolved: Boolean,
    val prachConfig: Int?,
    val preamble: Int?,
    val root: Int?,
    val raRnti: Int?,
    val sentAt: RadioTick?,
    val answeredAt: RadioTick?,
    val temporaryRnti: Int?,
    val timingAdvance: Int?,
    /** The preamble power, dBm, and its cell (MediaTek logs them with the try). */
    val txPower: Int? = null,
    val pci: Int? = null,
) : RachLog()

/** How long the access that just ended took, as the modem measured it (MediaTek): [ms], on NR ([nr]) or LTE. */
class RachDelay(
    override val number: Long, override val at: Long, override val sim: Int,
    val nr: Boolean,
    val ms: Int,
) : RachLog()

/**
 * Reads the random access logs the DIAG helper passes on (modemd/efira-diagd.c). The layouts come from a Snapdragon
 * 750G (X52): preamble, temporary RNTI and timing advance each appear in two logs; Msg3 goes six subframes after Msg2
 * and the ACK four after Msg4; the cyclic shift is the preamble number times the cell's zone. Other log versions give
 * the log without fields.
 * The X105's MAC subpackets (SM8975: settings 9, reason 5, try 7) agree with both cells' SIB2 (setup and handover with
 * a dedicated preamble) and the phone's Msg2 and Msg3 logs; try 50 (X65 to X75) agrees with the same phones' Msg1–Msg3
 * logs, Msg3 24 (MSM8937) with try 3 (MCS and HARQ process). The rest have no log seen: their fields by width.
 */
object RachLogs {
    const val MAC_TRIGGER = 0xB061
    const val MAC_ATTEMPT = 0xB062
    const val ML1_MSG1 = 0xB167
    const val ML1_MSG2 = 0xB168
    const val ML1_MSG3 = 0xB169
    const val ML1_MSG4 = 0xB16A
    const val NB_ML1_MSG1 = 0xB240
    const val NB_ML1_MSG2 = 0xB241
    const val NB_ML1_MSG3 = 0xB242
    const val NB_ML1_MSG4 = 0xB243
    const val NR_MAC_TRIGGER = 0xB889
    const val NR_MAC_ATTEMPT = 0xB88A

    fun parse(number: Long, at: Long, sim: Int, code: Int, p: ByteArray): RachLog? = when (code) {
        MAC_TRIGGER -> trigger(number, at, sim, p)
        MAC_ATTEMPT -> attempt(number, at, sim, p)
        ML1_MSG1 -> msg1(number, at, sim, p)
        ML1_MSG2 -> msg2(number, at, sim, p)
        ML1_MSG3 -> msg3(number, at, sim, p)
        ML1_MSG4 -> msg4(number, at, sim, p)
        NB_ML1_MSG1 -> nbMsg1(number, at, sim, p)
        NB_ML1_MSG2 -> nbMsg2(number, at, sim, p)
        NB_ML1_MSG3 -> nbMsg3(number, at, sim, p)
        NB_ML1_MSG4 -> nbMsg4(number, at, sim, p)
        NR_MAC_TRIGGER -> nrTrigger(number, at, sim, p)
        NR_MAC_ATTEMPT -> nrAttempt(number, at, sim, p)
        else -> null
    }

    // ── NR MAC logs (Qualcomm): version (minor, major: 16 bits each), then fixed fields ──

    private fun nrVersion(p: ByteArray): Int = if (p.size >= 4) u16(p, 2) shl 16 or u16(p, 0) else -1

    /**
     * Where 0xB889 holds the C-RNTI, reason and contention kind in each version. 2.1 is from an X52; 3.14 reads an
     * SM8850's (X85) accesses whole (a handover's C-RNTI is its try's temporary one). From 3.8 the reason has seven
     * bits (the values fit either way). The contention kind is 0 for a dedicated preamble, 4 for mixed (the try then
     * says which). 5.0 and 5.1 come from an SM8975 (X105); 5.2 is 5.1 with the L1/L2-triggered mobility part appended.
     */
    private val NR_TRIGGER: Map<Int, IntArray> = buildMap {
        fun versions(major: Int, minors: IntRange, cRnti: Int, reason: Int, contention: Int) {
            for (minor in minors) put(major shl 16 or minor, intArrayOf(cRnti, reason, contention))
        }
        versions(1, 0..0, 16, 18, 20); versions(1, 1..2, 16, 18, 21)
        versions(2, 0..0, 16, 18, 20); versions(2, 1..1, 16, 18, 21); versions(2, 2..3, 20, 22, 25); versions(2, 4..4, 20, 22, 29)
        versions(3, 0..1, 8, 10, 13); versions(3, 2..5, 12, 14, 17); versions(3, 6..6, 12, 14, 25)
        versions(3, 7..11, 12, 14, 22); versions(3, 12..14, 12, 14, 26)
        versions(4, 0..0, 12, 14, 22); versions(4, 1..2, 12, 14, 20)
        versions(5, 0..2, 12, 14, 30)
    }

    private fun nrTrigger(number: Long, at: Long, sim: Int, p: ByteArray): NrRachTrigger {
        val where = NR_TRIGGER[nrVersion(p)]?.takeIf { p.size > it[2] } ?: return NrRachTrigger(number, at, sim, null, null, null)
        val contention = u8(p, where[2])
        return NrRachTrigger(
            number, at, sim, reason = u8(p, where[1]) and 0x7F,
            contentionFree = if (contention == NR_MIXED) null else contention == 0, cRnti = u16(p, where[0]).takeIf { it != 0 },
            contentionKind = contention,
        )
    }

    /** Contention kind "mixed mode": the access may go either way. */
    private const val NR_MIXED = 4

    /**
     * One version's offsets in 0xB88A: the head fields, where Msg1's part starts and its layout ([shape]), where the
     * response's part starts and whether its grant precedes the temporary C-RNTI ([grant]).
     */
    private class NrTryLayout(
        val counter: Int, val ssb: Int, val result: Int, val contention: Int, val mask: Int,
        val msg1: Int, val shape: Int, val msg2: Int, val grant: Boolean,
    ) {
        /** The last byte read with the response; a shorter payload is not this version. */
        val size: Int get() = msg2 + if (grant) 14 else 10
    }

    /**
     * 0xB88A by version. After the head (try number, SSB, result, contention kind, and messages reached: bit 0 Msg1,
     * 1 Msg2, 2 Msg3, 3 Msg4) comes Msg1's part: its time (frame in the low 10 bits of 16, subframe in the top 6), then
     * by [NrTryLayout.shape]: 0 PRACH configuration (8 bits at +5), preamble (+7), root (16 bits at +10), RA-RNTI
     * (+14); 1 configuration in 9 bits at +6, preamble at +8, RA-RNTI at +14 (the root may be 7 bits there: not read);
     * 2 configuration, root, preamble and RA-RNTI at +6, +8, +10, +16. The response's part: its time, then temporary
     * C-RNTI and timing advance at +6 and +8, or +10 and +12 when the grant comes first. Checked: 2.7 on a Snapdragon
     * 750G (X52) and 3.19 on an SM8850 (X85) against the cell's settings (RA-RNTI = 1 + first symbol + 14 ×
     * the preamble's subframe, TS 38.321; TS 38.211 gives the format from the configuration); 2.7, 3.8, 3.10, 3.14,
     * 3.18 and 3.19 against the helper's timing advance offsets (efira-diagd.c, B88A_TA). 1.1 to 2.2 (not seen from a
     * modem yet) have the 2.x head and no subcarrier spacings before Msg1's part; 0 and 1.0 give the log without fields.
     */
    private val NR_TRY: Map<Int, NrTryLayout> = buildMap {
        fun versions(major: Int, minors: IntRange, head: IntArray, msg1: Int, shape: Int, msg2: Int, grant: Boolean = false) {
            for (minor in minors) put(major shl 16 or minor, NrTryLayout(head[0], head[1], head[2], head[3], head[4], msg1, shape, msg2, grant))
        }
        val zero = intArrayOf(8, -1, 17, 18, 19)
        versions(0, 0..0, zero, 20, -1, 44)
        val one = intArrayOf(16, 18, 21, 22, 23)
        versions(1, 0..0, one, 24, 0, 52); versions(1, 1..2, one, 24, 0, 56)
        val two = intArrayOf(16, 18, 21, 22, 23)
        versions(2, 0..2, two, 24, 0, 56)
        versions(2, 3..7, two, 28, 0, 56); versions(2, 8..9, two, 28, 1, 56); versions(2, 10..11, two, 28, 2, 64)
        val three = intArrayOf(8, 10, 13, 14, 15)
        versions(3, 0..0, three, 20, 0, 48); versions(3, 1..1, three, 20, 1, 48)
        val later = intArrayOf(8, 10, 14, 15, 16)
        versions(3, 2..5, later, 24, 2, 60); versions(3, 6..6, later, 24, 2, 64); versions(3, 7..7, later, 60, 2, 100)
        versions(3, 8..8, later, 52, 2, 96); versions(3, 9..9, later, 56, 2, 100)
        // With the power ramping count after the try number.
        val ramped = intArrayOf(8, 11, 15, 18, 19)
        versions(3, 10..10, ramped, 68, 2, 112); versions(3, 11..12, ramped, 84, 2, 128); versions(3, 13..15, ramped, 84, 2, 128, grant = true)
        versions(3, 16..17, ramped, 92, 2, 136, grant = true); versions(3, 18..18, ramped, 120, 2, 164, grant = true)
        versions(3, 19..19, ramped, 128, 2, 172, grant = true)
        versions(4, 0..0, ramped, 28, 2, 64, grant = true); versions(4, 1..1, ramped, 84, 2, 128, grant = true)
        // 5.0–5.4 (not seen from a modem yet): 5.0 and 5.1 are laid out as 3.19; from 5.2, four more bytes before
        // Msg1's part (5.3 and 5.4 use two for the L1/L2-triggered mobility flags) and the response's part 12 later.
        versions(5, 0..1, ramped, 128, 2, 172, grant = true); versions(5, 2..4, ramped, 132, 2, 184, grant = true)
    }

    private fun nrAttempt(number: Long, at: Long, sim: Int, p: ByteArray): NrRachTry {
        val ver = nrVersion(p)
        if (ver == 0 && p.size >= 80) {
            val mask = u8(p, 19)
            val answered = mask and 2 != 0
            fun v0Tick(off: Int): RadioTick? = tick((u16(p, off) shr 6) and 0x3FF, u16(p, off) and 0x3F)
            return NrRachTry(
                number, at, sim,
                counter = u16(p, 8), ssb = null, result = u8(p, 17), contentionFree = u8(p, 18) == 0,
                answered = answered, resolved = mask and 8 != 0,
                prachConfig = u8(p, 24), preamble = u8(p, 28), root = u8(p, 26), raRnti = u16(p, 32),
                sentAt = v0Tick(20), answeredAt = if (answered) v0Tick(44) else null,
                temporaryRnti = if (answered) u16(p, 48) else null,
                timingAdvance = if (answered) u16(p, 50).takeIf { it <= 3846 } else null,
            )
        }
        val l = NR_TRY[ver]?.takeIf { p.size >= it.size } ?: return NrRachTry(
            number, at, sim, null, null, null, null, answered = false, resolved = false, prachConfig = null, preamble = null,
            root = null, raRnti = null, sentAt = null, answeredAt = null, temporaryRnti = null, timingAdvance = null,
        )
        val mask = u8(p, l.mask)
        val answered = mask and 2 != 0
        val first = l.msg1
        val answer = l.msg2 + if (l.grant) 10 else 6
        return NrRachTry(
            number, at, sim,
            counter = u16(p, l.counter), ssb = u8(p, l.ssb), result = u8(p, l.result), contentionFree = u8(p, l.contention) == 0,
            answered = answered, resolved = mask and 8 != 0,
            prachConfig = when (l.shape) { 0 -> u8(p, first + 5); 1 -> u16(p, first + 6) and 0x1FF; else -> u16(p, first + 6) },
            preamble = u8(p, first + when (l.shape) { 0 -> 7; 1 -> 8; else -> 10 }),
            root = when (l.shape) { 0 -> u16(p, first + 10); 1 -> null; else -> u16(p, first + 8) },
            raRnti = u16(p, first + if (l.shape == 2) 16 else 14),
            sentAt = nrTick(u16(p, first)), answeredAt = if (answered) nrTick(u16(p, l.msg2)) else null,
            temporaryRnti = if (answered) u16(p, answer) else null,
            timingAdvance = if (answered) u16(p, answer + 2).takeIf { it <= 3846 } else null,
        )
    }

    /** NR time: frame in the low 10 bits, subframe in the top 6. */
    private fun nrTick(value: Int): RadioTick? = tick(value and 0x3FF, value shr 10)

    // ── MAC logs: version, count, then subpackets (id, version, size including these 4 bytes, payload) ──

    private class Subpacket(val id: Int, val version: Int, val start: Int, val size: Int)

    private fun subpackets(p: ByteArray): List<Subpacket> {
        if (p.size < 4) return emptyList()
        val out = ArrayList<Subpacket>()
        var at = 4
        repeat(u8(p, 1)) {
            if (at + 4 > p.size) return out
            val size = u16(p, at + 2)
            if (size < 4 || at + size > p.size) return out
            out += Subpacket(u8(p, at), u8(p, at + 1), at + 4, size - 4)
            at += size
        }
        return out
    }

    private const val SUB_CONFIG = 3
    private const val SUB_REASON = 5
    private const val SUB_ATTEMPT = 6

    /**
     * Where the settings subpacket's fields start, by version: 1, 2 and 5 at its first byte, 3 after a sub and a cell
     * id, 4, 8 and 9 one byte later. 9 has no power limit: the fields after it come 2 bytes earlier. 6 and 7 hold NB-IoT
     * settings: not read.
     */
    private val CONFIG_AT = mapOf(1 to 0, 2 to 0, 5 to 0, 3 to 2, 4 to 3, 8 to 3, 9 to 3)

    /** The reason subpacket by version: where the reason is (the contention flag is 7 bytes on) and the path loss. */
    private val REASON_AT = mapOf(
        1 to intArrayOf(0, 12), 3 to intArrayOf(0, 12), 4 to intArrayOf(0, 12), 2 to intArrayOf(2, 14), 5 to intArrayOf(2, 13),
    )

    private fun trigger(number: Long, at: Long, sim: Int, p: ByteArray): RachTrigger {
        var config: RachConfig? = null
        var reason: Int? = null
        var contention: Boolean? = null
        var pathLoss: Int? = null
        for (sub in subpackets(p)) {
            val s = sub.start
            val base = CONFIG_AT[sub.version]
            // Some firmware writes an all-zero config (preambles == 0).
            if (sub.id == SUB_CONFIG && base != null) {
                val power = sub.version != 9
                val b = s + base
                val tail = b + if (power) 13 else 11
                if (sub.size >= base + if (power) 23 else 21) {
                    if (u8(p, b + 4) > 0) config = RachConfig(
                        targetPower = s16(p, b), rampingStep = u8(p, b + 2), groupASize = u8(p, b + 3), preambles = u8(p, b + 4),
                        maxPreambles = u8(p, b + 5), contentionTimerMs = u16(p, b + 6), groupAMessageBytes = u16(p, b + 8),
                        maxPower = if (power) s16(p, b + 11) else null, msg3Offset = s16(p, tail), prachConfigIndex = u8(p, tail + 2),
                        zeroCorrelationZone = u8(p, tail + 3), rootSequence = u16(p, tail + 4), frequencyOffset = u8(p, tail + 6),
                        highSpeed = u8(p, tail + 7) != 0, maxMsg3Transmissions = u8(p, tail + 8), responseWindow = u8(p, tail + 9),
                    )
                }
            }
            // The six bytes after the reason are the contention identity (from the S-TMSI): not read.
            val r = REASON_AT[sub.version]
            if (sub.id == SUB_REASON && r != null && sub.size > r[1]) {
                reason = u8(p, s + r[0])
                contention = u8(p, s + r[0] + 7) != 0
                pathLoss = u8(p, s + r[1])
            }
        }
        return RachTrigger(number, at, sim, reason, contention, pathLoss, config)
    }

    /**
     * Where a version of the try subpacket keeps its parts: the try number (the result and the contention kind follow
     * it), the bits of messages reached, Msg1's part and its length (preamble, mask, target power, then in 6, 7 and 50
     * the power limit and the group); Msg2's part (7 bytes: backoff, a RAR-matched flag, temporary C-RNTI, TA) and Msg3's
     * (17: grant, Msg3 size, HARQ, 10 bytes with the contention identity) follow it. [bigEndian]: Msg3's grant is the 20
     * bits as sent over the air in its bytes 1–3, else the low 20 bits of its first 32. [earfcn]: the uplink EARFCN.
     */
    private class TryLayout(val counter: Int, val mask: Int, val msg1: Int, val msg1Size: Int, val bigEndian: Boolean, val earfcn: Int?) {
        /** A log this long has every part in place, reached or not (and the EARFCN); a shorter one only those reached. */
        val full: Int get() = earfcn?.plus(4) ?: (msg1 + msg1Size + 7 + 17)
    }

    private val TRY: Map<Int, TryLayout> = mapOf(
        1 to TryLayout(0, 3, 4, 4, false, null), 2 to TryLayout(0, 3, 4, 4, false, null),
        3 to TryLayout(2, 5, 6, 4, false, null),
        4 to TryLayout(0, 3, 4, 5, false, null), 5 to TryLayout(0, 3, 4, 6, false, null),
        6 to TryLayout(2, 18, 19, 7, true, 50), 7 to TryLayout(2, 19, 20, 7, true, 51),
        48 to TryLayout(2, 5, 6, 4, false, 34), 49 to TryLayout(2, 5, 6, 4, false, 34), 50 to TryLayout(2, 5, 6, 7, true, 37),
    )

    private fun attempt(number: Long, at: Long, sim: Int, p: ByteArray): RachAttemptEnd {
        val sub = subpackets(p).firstOrNull { it.id == SUB_ATTEMPT && TRY[it.version]?.let { l -> it.size > l.mask } == true }
            ?: return RachAttemptEnd(number, at, sim, null, null, null, null, null, null, null, null, null, null, null)
        val l = TRY.getValue(sub.version)
        val s = sub.start
        val end = s + sub.size
        // One bit per message reached; they come in order, so the count says how far the try got.
        val reached = Integer.bitCount(u8(p, s + l.mask) and 0x07)
        val full = sub.size >= l.full
        var cursor = s + l.msg1
        fun part(order: Int, size: Int): Int? {
            val present = reached >= order
            if (!present && !full) return null
            val start = cursor
            cursor += size
            return if (present && cursor <= end) start else null
        }
        val first = part(1, l.msg1Size)
        val second = part(2, 7)
        val third = part(3, 7)
        // When unmatched (failure at Msg2) the RNTI and TA hold uninitialized/0xFFFF sentinels.
        val answered = second?.takeIf { u8(p, it + 2) != 0 }
        val earfcn = if (full && l.earfcn != null) u32(p, s + l.earfcn) else null
        return RachAttemptEnd(
            number, at, sim,
            counter = u8(p, s + l.counter), result = u8(p, s + l.counter + 1), contention = u8(p, s + l.counter + 2) != 0,
            preamble = first?.let { u8(p, it) }?.takeIf { it < 64 }, targetPower = first?.let { s16(p, it + 2) },
            backoffMs = second?.let { u16(p, it) }, temporaryRnti = answered?.let { u16(p, it + 3) },
            timingAdvance = answered?.let { u16(p, it + 5) }?.takeIf { it <= 1282 },
            grant = third?.let { grant(grantBits(p, it, l.bigEndian)) }, grantBytes = third?.let { u16(p, it + 4) },
            uplinkEarfcn = earfcn?.takeIf { it in 1..0x3FFFF },
        )
    }

    private fun grantBits(p: ByteArray, at: Int, bigEndian: Boolean): Int =
        if (bigEndian) ((u8(p, at + 1) shl 16) or (u8(p, at + 2) shl 8) or u8(p, at + 3)) and 0xFFFFF else u32(p, at) and 0xFFFFF

    private val TPC_DB = intArrayOf(-6, -4, -2, 0, 2, 4, 6, 8)

    /** Hopping flag, resource block assignment (10 bits), truncated MCS (4), power command (3), delay, CSI. */
    internal fun grant(bits: Int): RachGrant = RachGrant(
        hopping = bits and 0x80000 != 0, mcs = (bits shr 5) and 0xF, tpcDb = TPC_DB[(bits shr 2) and 0x7],
        delayed = bits and 0x2 != 0, csiRequest = bits and 0x1 != 0,
    )

    // ── Layer 1 logs: packed bit fields after a version byte ──────────────

    /**
     * 0xB167 by version: the shortest log, the preamble's bit (the root follows 6 bits on, the cyclic shift 16 on, of
     * [shiftBits]), the byte of the three ticks (sent, window start and end, 16 bits each; the RA-RNTI follows), and
     * the actual power's bit (8 bits, signed; null: none). The power asked for is byte 8 in all. 6 and 7 start with a
     * CAT-M1 bit, 24 on with the carrier (3 bits).
     */
    private class Msg1Layout(val size: Int, val preamble: Int, val shiftBits: Int, val ticks: Int, val actual: Int?)

    private val MSG1: Map<Int, Msg1Layout> = mapOf(
        2 to Msg1Layout(22, 32, 9, 12, null), 3 to Msg1Layout(22, 32, 10, 12, null), 4 to Msg1Layout(24, 32, 10, 14, null),
        5 to Msg1Layout(28, 32, 10, 14, 192), 6 to Msg1Layout(28, 33, 10, 14, 192), 7 to Msg1Layout(28, 33, 10, 14, 178),
        24 to Msg1Layout(28, 35, 10, 14, 192), 25 to Msg1Layout(32, 35, 10, 14, 192), 32 to Msg1Layout(36, 35, 10, 14, 192),
        40 to Msg1Layout(32, 35, 10, 14, 192),
    )

    private fun msg1(number: Long, at: Long, sim: Int, p: ByteArray): RachMsg1 {
        val version = if (p.isNotEmpty()) u8(p, 0) else -1
        val l = MSG1[version]?.takeIf { p.size >= it.size }
            ?: return RachMsg1(number, at, sim, null, null, null, null, null, null, null, null, null)
        val catM1 = (version == 6 || version == 7) && bits(p, 32, 1) == 1
        val ceLevel = if (catM1) bits(p, 176, 2) else null
        val reps = if (catM1) (if (version == 6) bits(p, 178, 7) else bits(p, 192, 8)).takeIf { it > 0 } else null
        return RachMsg1(
            number, at, sim,
            preamble = bits(p, l.preamble, 6), root = bits(p, l.preamble + 6, 10), cyclicShift = bits(p, l.preamble + 16, l.shiftBits),
            txPower = p[8].toInt(), actualTxPower = l.actual?.let { bits(p, it, 8).toByte().toInt() },
            sent = wideTick(u16(p, l.ticks)), windowStart = wideTick(u16(p, l.ticks + 2)), windowEnd = wideTick(u16(p, l.ticks + 4)),
            raRnti = u16(p, l.ticks + 6),
            ceLevel = ceLevel, repetitions = reps, catM1 = catM1,
        )
    }

    /** 0xB168: version 1 keeps the frame at byte 4, TA at bit 48 (when bit 64 is set) and RNTI at 72; 24 at byte 8, bits 80 (when 58 set) and 42. */
    private fun msg2(number: Long, at: Long, sim: Int, p: ByteArray): RachMsg2 = when {
        p.size >= 11 && u8(p, 0) == 1 ->
            RachMsg2(
                number, at, sim,
                received = wideTick(u16(p, 4)),
                timingAdvance = if (bits(p, 64, 1) == 1) bits(p, 48, 11) else null,
                temporaryRnti = bits(p, 72, 16),
            )
        p.size >= 12 && u8(p, 0) == 24 ->
            RachMsg2(
                number, at, sim,
                received = wideTick(u16(p, 8)),
                timingAdvance = if (bits(p, 58, 1) == 1) bits(p, 80, 11) else null,
                temporaryRnti = bits(p, 42, 16),
            )
        else -> RachMsg2(number, at, sim, null, null, null)
    }

    /**
     * 0xB169 by version: the shortest log and the bits of the MCS, the frame (10 bits; the subframe is bit 64 in all),
     * the first RB (7; the count follows) and the HARQ process. 1–3 have no carrier field (2–3 add Cat-M1 repetitions at
     * bit 96), 24 on start with it.
     */
    private class Msg3Layout(val size: Int, val mcs: Int, val frame: Int, val rb: Int, val harq: Int, val harqBits: Int)

    private val MSG3: Map<Int, Msg3Layout> = mapOf(
        1 to Msg3Layout(12, 35, 52, 68, 91, 3), 2 to Msg3Layout(16, 35, 52, 68, 91, 3), 3 to Msg3Layout(16, 35, 52, 68, 91, 3),
        24 to Msg3Layout(12, 38, 54, 69, 92, 3), 32 to Msg3Layout(16, 38, 54, 69, 92, 4), 40 to Msg3Layout(12, 38, 54, 69, 91, 3),
    )

    private fun msg3(number: Long, at: Long, sim: Int, p: ByteArray): RachMsg3 {
        val version = if (p.isNotEmpty()) u8(p, 0) else -1
        val l = MSG3[version]?.takeIf { p.size >= it.size }
            ?: return RachMsg3(number, at, sim, null, null, null, null, null)
        val reps = if (version == 2 || version == 3) bits(p, 96, 12).takeIf { it > 0 } else null
        return RachMsg3(
            number, at, sim,
            sent = tick(bits(p, l.frame, 10), bits(p, 64, 4)), rbStart = bits(p, l.rb, 7), rbCount = bits(p, l.rb + 7, 7),
            mcs = bits(p, l.mcs, 4), harq = bits(p, l.harq, l.harqBits),
            repetitions = reps,
        )
    }

    private fun msg4(number: Long, at: Long, sim: Int, p: ByteArray): RachMsg4 {
        if (p.size < 8 || u8(p, 0) != 1) return RachMsg4(number, at, sim, null, null)
        return RachMsg4(number, at, sim, received = tick(bits(p, 32, 10), bits(p, 42, 4)), passed = bits(p, 46, 1) == 1)
    }

    // ── NB-IoT Layer 1 RACH logs (0xB240..0xB243) ───────────────────────

    /** 0xB240 (v1..v3, 24 bytes): NB-IoT NPRACH preamble (MSG1). */
    private fun nbMsg1(number: Long, at: Long, sim: Int, p: ByteArray): RachMsg1 {
        val version = if (p.isNotEmpty()) u8(p, 0) else -1
        if (version !in 1..3 || p.size < 24) return RachMsg1(number, at, sim, null, null, null, null, null, null, null, null, null, nbiot = true)
        val scIndex = bits(p, 64, 6)
        val scOffset = bits(p, 70, 6)
        val ecl = bits(p, 56, 3)
        val reps = bits(p, 84, 7) + 1
        val tx: Int
        val actual: Int
        val tenths: Int?
        if (version <= 2) {
            tx = bits(p, 76, 8).toByte().toInt()
            actual = p[20].toInt()
            tenths = null
        } else {
            val reqTenths = s16(p, 20)
            val actTenths = s16(p, 22)
            tx = Math.floorDiv(reqTenths + 5, 10)
            actual = Math.floorDiv(actTenths + 5, 10)
            tenths = actTenths
        }
        return RachMsg1(
            number, at, sim,
            preamble = scIndex, root = scIndex, cyclicShift = scOffset,
            txPower = tx, actualTxPower = actual,
            sent = wideTick(u16(p, 14)), windowStart = wideTick(u16(p, 16)), windowEnd = wideTick(u16(p, 18)),
            raRnti = u16(p, 12),
            ceLevel = ecl, repetitions = reps, nbiot = true, powerTenths = tenths,
        )
    }

    /** 0xB241 (v1, 12 bytes): NB-IoT Random Access Response (MSG2). */
    private fun nbMsg2(number: Long, at: Long, sim: Int, p: ByteArray): RachMsg2 {
        if (p.size < 12 || u8(p, 0) != 1) return RachMsg2(number, at, sim, null, null, null)
        val ta = if (bits(p, 54, 1) == 1) u16(p, 8).takeIf { it <= 1282 } else null
        return RachMsg2(number, at, sim, received = wideTick(u16(p, 10)), timingAdvance = ta, temporaryRnti = bits(p, 38, 16))
    }

    /** 0xB242 (v1..v2, 10 bytes): NB-IoT UE Identification Message (MSG3). */
    private fun nbMsg3(number: Long, at: Long, sim: Int, p: ByteArray): RachMsg3 {
        val version = if (p.isNotEmpty()) u8(p, 0) else -1
        if (version !in 1..2 || p.size < 10) return RachMsg3(number, at, sim, null, null, null, null, null, nbiot = true)
        val repIdx = bits(p, 51, 3)
        val reps = 1 shl repIdx
        return RachMsg3(
            number, at, sim,
            sent = tick(bits(p, 64, 10), bits(p, 74, 4)),
            rbStart = bits(p, 43, 6), rbCount = bits(p, 39, 4),
            mcs = bits(p, 54, 3), harq = null,
            repetitions = reps, nbiot = true,
        )
    }

    /** 0xB243 (v1: 8 bytes, v2..v3: 12 bytes): NB-IoT Contention Resolution (MSG4). */
    private fun nbMsg4(number: Long, at: Long, sim: Int, p: ByteArray): RachMsg4 {
        val version = if (p.isNotEmpty()) u8(p, 0) else -1
        if (version == 1 && p.size >= 8) {
            return RachMsg4(number, at, sim, received = tick(bits(p, 32, 10), bits(p, 42, 4)), passed = bits(p, 46, 1) == 1)
        }
        if ((version == 2 || version == 3) && p.size >= 12) {
            return RachMsg4(number, at, sim, received = tick(bits(p, 42, 10), bits(p, 52, 4)), passed = bits(p, 56, 1) == 1)
        }
        return RachMsg4(number, at, sim, null, null)
    }

    /** Frame in the low 10 bits of 16, subframe in the top 4. */
    private fun wideTick(value: Int): RadioTick? = tick(value and 0x3FF, value shr 12)

    private fun tick(frame: Int, subframe: Int): RadioTick? = if (subframe <= 9) RadioTick(frame, subframe) else null

    /** [count] bits from bit [from] of the packet, read as one little-endian number. */
    private fun bits(p: ByteArray, from: Int, count: Int): Int {
        var value = 0
        for (index in 0 until count) {
            val bit = from + index
            value = value or (((p[bit ushr 3].toInt() shr (bit and 7)) and 1) shl index)
        }
        return value
    }

    private fun u8(b: ByteArray, at: Int) = b[at].toInt() and 0xFF
    private fun u16(b: ByteArray, at: Int) = u8(b, at) or (u8(b, at + 1) shl 8)
    private fun s16(b: ByteArray, at: Int) = u16(b, at).toShort().toInt()
    private fun u32(b: ByteArray, at: Int) = u16(b, at) or (u16(b, at + 2) shl 16)
}
