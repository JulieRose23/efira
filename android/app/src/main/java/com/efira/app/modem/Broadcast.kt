package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.RachConfig

/**
 * A cell's random access channel as SIB2 or a handover to it sets it, and the power limit of its SIB1 (dBm, dB).
 * [common] is its rach-ConfigCommon. [handoverPreamble] is the preamble the last handover to it assigned, 0 for a free
 * choice (TS 36.321 5.1.2), null before one.
 */
data class LteAccessSettings(
    val prachConfigIndex: Int? = null, val frequencyOffset: Int? = null, val rootSequence: Int? = null, val zeroCorrelationZone: Int? = null,
    val highSpeed: Boolean? = null, val msg3Offset: Int? = null, val maxPower: Int? = null, val common: RachConfig? = null,
    val handoverPreamble: Int? = null,
) {
    /** These settings where [config], the modem's own, has none. */
    fun fill(config: RachConfig): RachConfig = config.copy(
        prachConfigIndex = config.prachConfigIndex ?: prachConfigIndex, frequencyOffset = config.frequencyOffset ?: frequencyOffset,
        rootSequence = config.rootSequence ?: rootSequence, zeroCorrelationZone = config.zeroCorrelationZone ?: zeroCorrelationZone,
        highSpeed = config.highSpeed ?: highSpeed, msg3Offset = config.msg3Offset ?: msg3Offset, maxPower = config.maxPower ?: maxPower,
    )
}

/**
 * Cell properties that no measurement log carries, taken from passing signalling (root): the uplink cyclic prefix and
 * the random access settings, from SIB1, SIB2 or a handover command's target cell. In memory only, keyed per SIM.
 */
class BroadcastTracker(private val decode: (L3Message) -> AsnNode?) {
    /** Keyed by [key]; true = the extended prefix. */
    private val extended = HashMap<String, Boolean>()
    private val access = HashMap<String, LteAccessSettings>()

    /** Snapshot: [key] → whether the cell's uplink uses the extended cyclic prefix. */
    @Synchronized
    fun uplinkPrefixes(): Map<String, Boolean> = HashMap(extended)

    /** The random access settings of the SIM's cell; null while its signalling has not named any. */
    @Synchronized
    fun accessSettings(slot: Int, earfcn: Int, pci: Int): LteAccessSettings? = access[key(slot, earfcn, pci)]

    /** Whether [on] may take something from the message once its cell is known. */
    fun isCandidate(message: L3Message): Boolean = message.layer == L3Layer.LTE_RRC && message.uplink != true && message.name in READ

    /**
     * True when the message changed what is known. [serving]: the channel and PCI of the SIM's LTE cell, for a message
     * whose log does not name its cell.
     */
    @Synchronized
    fun on(message: L3Message, serving: Pair<Int, Int>? = null): Boolean {
        if (!isCandidate(message)) return false
        val slot = message.sim - 1
        val arfcn = message.arfcn ?: serving?.first
        val pci = message.pci ?: serving?.second
        return when (message.name) {
            "System Information Block Type 1" -> {
                val key = key(slot, arfcn ?: return false, pci ?: return false)
                val limit = decode(message)?.find("systemInformationBlockType1")?.child("p-Max")?.value?.toIntOrNull() ?: return false
                settle(key) { it.copy(maxPower = limit) }
            }
            "System Information" -> {
                val key = key(slot, arfcn ?: return false, pci ?: return false)
                val common = decode(message)?.find("sib2") ?: return false
                val told = common.find("ul-CyclicPrefixLength")?.value?.let { note(key, it) } ?: false
                settle(key) { it.with(common) } || told
            }
            else -> {
                val target = decode(message)?.find("mobilityControlInfo") ?: return false
                val cell = target.child("targetPhysCellId")?.value?.toIntOrNull() ?: return false
                // A handover on the same channel does not name it; the serving cell read after it is the target itself.
                val earfcn = (target.find("dl-CarrierFreq-v9e0") ?: target.find("dl-CarrierFreq"))?.value?.toIntOrNull()
                    ?: message.arfcn ?: serving?.takeIf { it.second == cell }?.first ?: return false
                val key = key(slot, earfcn, cell)
                val told = target.find("ul-CyclicPrefixLength")?.value?.let { note(key, it) } ?: false
                val common = target.find("radioResourceConfigCommon") ?: return told
                val preamble = target.find("rach-ConfigDedicated")?.find("ra-PreambleIndex")?.value?.toIntOrNull() ?: 0
                settle(key) { known ->
                    known.with(common).let { it.copy(maxPower = common.child("p-Max")?.value?.toIntOrNull() ?: it.maxPower, handoverPreamble = preamble) }
                } || told
            }
        }
    }

    /** With what [common], a SIB2 or a handover's radioResourceConfigCommon, names (TS 36.331 PRACH-Config; steps of 2 dB). */
    private fun LteAccessSettings.with(common: AsnNode): LteAccessSettings {
        val prach = common.find("prach-Config")
        val info = prach?.find("prach-ConfigInfo")
        fun number(of: AsnNode?, name: String) = of?.child(name)?.value?.toIntOrNull()
        return copy(
            prachConfigIndex = number(info, "prach-ConfigIndex") ?: prachConfigIndex, frequencyOffset = number(info, "prach-FreqOffset") ?: frequencyOffset,
            rootSequence = number(prach, "rootSequenceIndex") ?: rootSequence, zeroCorrelationZone = number(info, "zeroCorrelationZoneConfig") ?: zeroCorrelationZone,
            common = common.find("rach-ConfigCommon")?.let(::rachConfig) ?: this.common,
            highSpeed = info?.child("highSpeedFlag")?.value?.toBooleanStrictOrNull() ?: highSpeed,
            msg3Offset = number(common.find("uplinkPowerControlCommon"), "deltaPreambleMsg3")?.let { it * 2 } ?: msg3Offset,
        )
    }

    /** TS 36.331 RACH-ConfigCommon ("n52", "dBm-104", "sf64"); without group A every preamble is of it. */
    private fun rachConfig(node: AsnNode): RachConfig? {
        fun number(name: String) = node.find(name)?.value?.let { NUMBER.find(it) }?.value?.toIntOrNull()
        val preambles = number("numberOfRA-Preambles") ?: return null
        return RachConfig(
            targetPower = number("preambleInitialReceivedTargetPower") ?: return null, rampingStep = number("powerRampingStep") ?: return null,
            groupASize = number("sizeOfRA-PreamblesGroupA") ?: preambles, preambles = preambles, maxPreambles = number("preambleTransMax") ?: return null,
            contentionTimerMs = number("mac-ContentionResolutionTimer") ?: return null, groupAMessageBytes = number("messageSizeGroupA")?.div(8),
            maxPower = null, msg3Offset = null, prachConfigIndex = null, zeroCorrelationZone = null, rootSequence = null, frequencyOffset = null, highSpeed = null,
            maxMsg3Transmissions = number("maxHARQ-Msg3Tx") ?: return null, responseWindow = number("ra-ResponseWindowSize") ?: return null,
        )
    }

    private fun settle(key: String, change: (LteAccessSettings) -> LteAccessSettings): Boolean {
        val before = access[key]
        val after = change(before ?: LteAccessSettings())
        if (after == (before ?: LteAccessSettings())) return false
        if (before == null && access.size >= KEPT) access.clear()
        access[key] = after
        return true
    }

    /** "len1" is the normal prefix, "len2" the extended one (TS 36.331, UL-CyclicPrefixLength). */
    private fun note(key: String, length: String): Boolean {
        val value = when (length) {
            "len1" -> false
            "len2" -> true
            else -> return false
        }
        if (extended.size >= KEPT && key !in extended) extended.clear()
        return extended.put(key, value) != value
    }

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    companion object {
        private const val KEPT = 200
        private val NUMBER = Regex("-?\\d+")
        private val READ = setOf("System Information Block Type 1", "System Information", "RRC Connection Reconfiguration")

        fun key(slot: Int, earfcn: Int, pci: Int): String = "$slot/$earfcn/$pci"
    }
}
