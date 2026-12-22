package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import java.util.TreeMap

/** A data radio bearer of a PDU session and the QoS flows mapped onto it. */
data class NrRadioBearer(val drb: Int, val qfis: List<Int>)

/**
 * A PDU session as NR RRC configures it (TS 38.331, SDAP-Config). Without [bearers] it has none at the moment: they go
 * with the connection or for inactivity while the session stays, and RRC does not say when the session itself ends.
 */
data class NrRadioSession(val identity: Int, val bearers: List<NrRadioBearer>)

/**
 * One SIM's PDU sessions from RRC alone, for a modem that logs no 5G NAS: identities, bearers and QFIs. RRC is logged
 * deciphered even where the NAS inside it is not.
 */
internal class NrRadioSessions {
    /** PDU session → DRB → QFIs. */
    private val sessions = TreeMap<Int, TreeMap<Int, List<Int>>>()

    fun list(): List<NrRadioSession> = sessions.map { (identity, bearers) -> NrRadioSession(identity, bearers.map { (drb, qfis) -> NrRadioBearer(drb, qfis) }) }

    /** A new registration ends every session. */
    fun clear() = sessions.clear()

    /** Takes in the RRC message [name] decoded as [tree]; the caller compares [list]. */
    fun on(name: String, tree: AsnNode) {
        when (name) {
            // A new connection starts without data bearers; a release into RRC_INACTIVE only suspends them.
            "RRC Setup" -> dropBearers()
            "RRC Release" -> if (tree.find("suspendConfig") == null) dropBearers()
            "RRC Reconfiguration" -> reconfigure(tree, "rrcReconfiguration")
            "RRC Resume" -> reconfigure(tree, "rrcResume")
        }
    }

    private fun dropBearers() = sessions.values.forEach { it.clear() }

    /**
     * Only the message's own bearer configurations: a conditional handover carries whole reconfigurations for other
     * cells, not applied when received.
     */
    private fun reconfigure(tree: AsnNode, message: String) {
        val body = tree.find(message)?.child("criticalExtensions")?.child(message) ?: return
        val levels = generateSequence(body) { it.child("nonCriticalExtension") }.toList()
        // Full configuration releases every bearer it does not set up again.
        if (levels.any { it.child("fullConfig") != null }) dropBearers()
        for (level in levels) {
            level.child("radioBearerConfig")?.let(::configure)
            level.child("radioBearerConfig2")?.let(::configure)
        }
    }

    private fun configure(config: AsnNode) {
        for (released in config.find("drb-ToReleaseList")?.children.orEmpty()) {
            val drb = released.value?.toIntOrNull() ?: continue
            sessions.values.forEach { it.remove(drb) }
        }
        for (item in config.find("drb-ToAddModList")?.children.orEmpty()) {
            val drb = item.child("drb-Identity")?.value?.toIntOrNull() ?: continue
            // Absent when only the bearer's PDCP changes: its flows stay.
            val sdap = item.find("sdap-Config") ?: continue
            val identity = sdap.child("pdu-Session")?.value?.toIntOrNull() ?: continue
            fun flows(name: String) = sdap.child(name)?.children.orEmpty().mapNotNull { it.value?.toIntOrNull() }
            val added = flows("mappedQoS-FlowsToAdd")
            for ((other, bearers) in sessions) if (other != identity) bearers.remove(drb)
            val own = sessions.getOrPut(identity) { TreeMap() }
            // A flow is on one bearer of its session at a time.
            for (entry in own.entries) if (entry.key != drb) entry.setValue(entry.value - added.toSet())
            own[drb] = (own[drb].orEmpty() - flows("mappedQoS-FlowsToRelease").toSet() + added).distinct().sorted()
        }
    }

    companion object {
        /** NR RRC messages that set up or release bearers, or carry NAS. */
        val MESSAGES = setOf(
            "RRC Setup", "RRC Release", "RRC Resume", "RRC Reconfiguration", "RRC Setup Complete", "RRC Resume Complete",
            "DL Information Transfer", "UL Information Transfer",
        )

        /**
         * The 5G-GUTI a readable NAS message inside RRC names the phone by: whole in a Registration or Deregistration
         * Request; a Service Request has only its S-TMSI part, completed from [known] of the same AMF. [known] stays
         * for other messages; null when the phone uses another one that is not known whole.
         */
        fun sentGuti(nas: AsnNode, known: NrGuti?): NrGuti? {
            val message = nas.child("message") ?: nas
            val identity = message.child("mobileIdentity") ?: message.child("sTmsi") ?: return known
            fun part(name: String) = identity.child(name)?.value
            val set = part("amfSetId")?.toIntOrNull() ?: return known
            val pointer = part("amfPointer")?.toIntOrNull() ?: return known
            val tmsi = part("tmsi")?.toLongOrNull(16) ?: return known
            val plmn = part("plmn")?.split('-')
            val region = part("amfRegionId")?.toIntOrNull()
            if (plmn?.size == 2 && region != null) return NrGuti(plmn[0], plmn[1], region, set, pointer, tmsi)
            return known?.takeIf { it.amfSet == set && it.amfPointer == pointer }?.copy(tmsi = tmsi)
        }

        /** Whether a readable NAS message inside RRC is an initial or emergency Registration Request: no PDU session outlives it. */
        fun registersAnew(nas: AsnNode): Boolean {
            val message = nas.child("message") ?: nas
            return message.child("messageType")?.value == "0x41" && message.child("registrationType")?.value?.firstOrNull() in setOf('1', '4')
        }
    }
}

private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }
