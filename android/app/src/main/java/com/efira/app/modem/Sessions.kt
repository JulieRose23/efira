package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.Nas
import com.efira.app.modem.asn1.NasLte
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/** The GUTI the network assigned, split into its parts. */
class Guti(val plmn: String, val mmeGroup: String, val mmeCode: String, val tmsi: String)

/** An EPS bearer as set up by the network. */
class Bearer(
    val identity: Int,
    /**
     * A connection's default bearer, or a dedicated one linked to bearer [linked]; null for a bearer set up before the
     * app listened and known only from a modification, which says neither (nor the APN or addresses).
     */
    val default: Boolean?,
    val linked: Int?,
    val qci: String?,
    val apn: String?,
    val ipv4: String?,
    val ipv6: String?,
    val ambrDown: String?,
    val ambrUp: String?,
    /** P-CSCF addresses from the bearer's PCO. */
    val pcscf: List<String> = emptyList(),
)

/**
 * A data connection as Android's telephony holds it (no root: its registry read as the shell user via Shizuku). Not a
 * bearer: the network's values (bearer identity, AMBR) are not included.
 */
data class DataLink(
    /** Telephony's connection id (the radio interface's context id). */
    val id: Int,
    /** "CONNECTED", "CONNECTING", "SUSPENDED", "DISCONNECTING", "DISCONNECTED". */
    val state: String,
    /** The APN, and its name in the phone's APN list. */
    val apn: String?,
    val name: String?,
    /** What the connection is for: "default", "ims", "mms"… */
    val types: List<String> = emptyList(),
    /** Bearer technology as Android names it ("LTE", "NR", "IWLAN"). */
    val network: String? = null,
    val iface: String? = null,
    val ipv4: String? = null,
    val ipv6: String? = null,
    val dns: List<String> = emptyList(),
    val pcscf: List<String> = emptyList(),
    val mtu: Int? = null,
    /** QCI (5QI in 5G) of the default bearer, where the radio interface reports it (Android 15+). */
    val qci: String? = null,
    /** Whether [qci] came as a 5G QoS (NrQos), i.e. is a 5QI; null where the source does not say. */
    val nrQos: Boolean? = null,
    /** Android's name for the failure cause; null if nothing failed. */
    val failCause: String? = null,
    /** Dedicated bearers (QoS flows in 5G), where the radio interface reports them (HAL 1.6+). */
    val flows: List<QosFlow> = emptyList(),
)

/**
 * These connections, as Android gives them to any app, with what telephony's [registry] adds to each: the APN, the
 * default QoS and whatever an app is not given. Matched by interface; a connection only the registry lists is not added.
 */
internal fun List<DataLink>.namedBy(registry: List<DataLink>): List<DataLink> = map { link ->
    val known = registry.firstOrNull { it.iface != null && it.iface == link.iface && it.state == "CONNECTED" } ?: return@map link
    link.copy(
        apn = link.apn ?: known.apn, name = link.name ?: known.name, types = link.types.ifEmpty { known.types }, network = link.network ?: known.network,
        pcscf = link.pcscf.ifEmpty { known.pcscf }, mtu = link.mtu ?: known.mtu, qci = link.qci ?: known.qci,
        nrQos = if (link.qci != null) link.nrQos else known.nrQos, flows = link.flows.ifEmpty { known.flows },
    )
}

/** A dedicated bearer (QoS flow in 5G) as the radio interface reports it: class and rates in kbit/s. */
data class QosFlow(
    val id: Int,
    /** The QCI (5QI in 5G). */
    val qci: String?,
    val maxDownKbps: Int? = null,
    val guaranteedDownKbps: Int? = null,
    val maxUpKbps: Int? = null,
    val guaranteedUpKbps: Int? = null,
    /** Whether [qci] came as a 5G QoS (NrQos), i.e. is a 5QI; null where the source does not say. */
    val nrQos: Boolean? = null,
)

class SimSessions(
    val guti: Guti?,
    val bearers: List<Bearer>,
    /** 5G: the GUTI and the PDU sessions, ordered by identity. */
    val nrGuti: NrGuti? = null,
    val pduSessions: List<PduSession> = emptyList(),
    /** 2G/3G: PDP contexts in transaction order. */
    val pdp: List<PdpContext> = emptyList(),
    /**
     * Data connections as held by Android's telephony: without root, and on 5G SA with root while NAS has named no PDU
     * session.
     */
    val links: List<DataLink> = emptyList(),
    /** 5G: the PDU sessions as RRC configures them, and the 5G-GUTI the phone last named itself by in RRC. */
    val radioSessions: List<NrRadioSession> = emptyList(),
    val sentGuti: NrGuti? = null,
    /** The modem encrypts its 5G NAS logs (Snapdragon X75): [pduSessions] and [nrGuti] will stay empty. */
    val nasSilent: Boolean = false,
)

/**
 * Bearers and sessions built from NAS messages as they pass (root). LTE: attach and TAU give the GUTI, ESM messages set
 * up, modify and release bearers. 5G: registration and configuration updates give the 5G-GUTI, 5GSM does the rest,
 * per-flow QoS descriptions included. Anything agreed before the app started listening stays unknown until the phone
 * registers again (e.g. airplane mode on and off). A modem that logs no 5G NAS leaves what RRC tells ([decode] reads
 * it): session identities, bearers and flows ([NrRadioSessions]).
 */
class SessionTracker(private val decode: (L3Message) -> AsnNode? = { null }) {
    private class State {
        var guti: Guti? = null
        val bearers = LinkedHashMap<Int, Bearer>()
        var nrGuti: NrGuti? = null
        val pdu = java.util.TreeMap<Int, PduSession>()
        val pdp = java.util.TreeMap<Int, PdpContext>()
        var links: List<DataLink> = emptyList()
        val radio = NrRadioSessions()
        var sentGuti: NrGuti? = null
        /** RRC messages with 5G NAS inside, and when the first came (Qualcomm). */
        var carried = 0
        var carriedSince = 0L
        /** They went by without a NAS log. */
        var unlogged = false
    }

    private val sims = HashMap<Int, State>()

    /** The modem logs 5G NAS: it did so once, for any SIM. */
    private var nasLogged = false

    @Synchronized
    fun of(slot: Int): SimSessions? = sims[slot]?.let {
        SimSessions(
            it.guti, it.bearers.values.toList(), it.nrGuti, it.pdu.values.toList(), it.pdp.values.toList(), it.links,
            it.radio.list(), it.sentGuti, nasSilent = it.unlogged && !nasLogged,
        )
    }

    /** Updates the SIM's data connections from Android's telephony (no root); true if they changed. */
    @Synchronized
    fun on(links: com.efira.app.modem.qc.ShellLinks): Boolean {
        val state = sims.getOrPut(links.sim - 1) { State() }
        if (state.links == links.links) return false
        state.links = links.links
        return true
    }

    /** True if the message changed anything. */
    @Synchronized
    fun on(message: L3Message): Boolean {
        if (message.layer == L3Layer.NR_RRC) return radio(message)
        if (message.layer == L3Layer.NR_MM || message.layer == L3Layer.NR_SM) {
            val unsilenced = !nasLogged && sims.values.any { it.unlogged }
            nasLogged = true
            return nr(sims.getOrPut(message.sim - 1) { State() }, message.pdu) || unsilenced
        }
        if (message.layer == L3Layer.GSM_SM) return GprsSm.on(sims.getOrPut(message.sim - 1) { State() }.pdp, message.pdu)
        if (message.layer == L3Layer.GMM) {
            // A GPRS attach or detach: no PDP context outlives it.
            val type = message.pdu.getOrNull(1)?.toInt()?.and(0xFF)
            val state = sims[message.sim - 1] ?: return false
            return (type == 0x01 || type == 0x06) && state.pdp.isNotEmpty() && true.also { state.pdp.clear() }
        }
        if (message.layer != L3Layer.LTE_EMM && message.layer != L3Layer.LTE_ESM) return false
        val tree = Nas.lte(message.pdu, message.uplink) ?: return false
        val state = sims.getOrPut(message.sim - 1) { State() }
        return if (tree.name == "ESM") session(state, tree) else mobility(state, tree)
    }

    /** NR RRC: the bearers it configures, and the NAS message inside as far as it is readable. */
    private fun radio(message: L3Message): Boolean {
        val state = sims.getOrPut(message.sim - 1) { State() }
        val silenced = !nasLogged && !state.unlogged && state.carried >= SILENT_MESSAGES && message.at - state.carriedSince >= SILENT_MS
        if (silenced) state.unlogged = true
        if (message.name !in NrRadioSessions.MESSAGES) return silenced
        val tree = decode(message) ?: return silenced
        val before = state.radio.list()
        val guti = state.sentGuti
        val nas = tree.find("dedicatedNAS-Message")
        if (nas != null) {
            if (NrRadioSessions.registersAnew(nas)) state.radio.clear()
            state.sentGuti = NrRadioSessions.sentGuti(nas, guti)
        }
        if (message.log == L3.NR_RRC && (nas ?: tree.find("dedicatedNAS-MessageList")) != null && state.carried++ == 0) state.carriedSince = message.at
        state.radio.on(message.name, tree)
        return silenced || guti != state.sentGuti || before != state.radio.list()
    }

    /** Plain 5G NAS: 5GMM gives the GUTI and clears sessions on (de)registration; 5GSM sets them up. */
    private fun nr(state: State, m: ByteArray): Boolean {
        if (m.firstOrNull()?.toInt()?.and(0xFF) == Nas5g.SM) return nrSession(state, m)
        val type = Nas5g.mmType(m) ?: return false
        var changed = false
        when (type) {
            // A new registration (initial or emergency) or a deregistration ends all sessions.
            0x41 -> if (m.size > 3 && (m[3].toInt() and 0x07) in setOf(1, 4) && state.pdu.isNotEmpty()) { state.pdu.clear(); changed = true }
            0x45, 0x47 -> if (state.pdu.isNotEmpty()) { state.pdu.clear(); changed = true }
        }
        Nas5g.gutiOf(m)?.let { state.nrGuti = it; changed = true }
        // For modems that log only the transport, not the 5GSM message itself.
        Nas5g.carried(m)?.let { if (nrSession(state, it)) changed = true }
        return changed
    }

    private fun nrSession(state: State, m: ByteArray): Boolean {
        if (m.size < 4) return false
        val identity = m[1].toInt() and 0xFF
        when (m[3].toInt() and 0xFF) {
            0xC2 -> state.pdu[identity] = Nas5g.accepted(m) ?: return false
            0xCB -> {
                val known = state.pdu[identity]
                val mod = Nas5g.modified(m) ?: return false
                val flows = if (mod.flowOps.isNotEmpty() || mod.defaultQfi != null) {
                    Nas5g.applyFlowOps(known?.qosFlows.orEmpty(), mod.flowOps, mod.defaultQfi)
                } else {
                    known?.qosFlows.orEmpty()
                }
                val fiveQi = flows.firstOrNull { it.default }?.fiveQi ?: known?.fiveQi
                // A session set up before the app listened: only its rates and/or QoS flows are known.
                state.pdu[identity] = if (known == null) {
                    PduSession(identity, fiveQi, null, null, null, mod.ambrDown, mod.ambrUp, null, null, emptyList(), flows)
                } else {
                    PduSession(
                        identity, fiveQi, known.dnn, known.ipv4, known.ipv6,
                        mod.ambrDown ?: known.ambrDown, mod.ambrUp ?: known.ambrUp,
                        known.sst, known.sd, known.pcscf, flows,
                    )
                }
            }
            0xD3 -> if (state.pdu.remove(identity) == null) return false
            else -> return false
        }
        return true
    }

    private fun mobility(state: State, tree: AsnNode): Boolean {
        // A protected message keeps its fields one level down.
        val body = tree.children.firstOrNull { it.name == "message" } ?: tree
        val type = body.children.firstOrNull { it.name == "messageType" }?.value
        var changed = false
        when (type) {
            // An attach or detach request ends all bearers.
            "0x41" -> if (state.bearers.isNotEmpty()) { state.bearers.clear(); changed = true }
            "0x45" -> { state.bearers.clear(); changed = true }
        }
        val given = body.children.firstOrNull { it.name == "guti" } ?: body.children.firstOrNull { it.name == "oldGuti" || it.name == "epsMobileIdentity" }?.takeIf { state.guti == null }
        guti(given)?.let { state.guti = it; changed = true }
        body.children.firstOrNull { it.name == "esmMessageContainer" }?.let { if (session(state, it)) changed = true }
        return changed
    }

    private fun guti(node: AsnNode?): Guti? {
        if (node == null || node.children.firstOrNull { it.name == "type" }?.value != "GUTI") return null
        fun part(name: String) = node.children.firstOrNull { it.name == name }?.value
        return Guti(part("plmn") ?: return null, part("mmeGroupId") ?: return null, part("mmeCode") ?: return null, part("m-TMSI") ?: return null)
    }

    private fun session(state: State, tree: AsnNode): Boolean {
        fun part(name: String) = tree.children.firstOrNull { it.name == name }
        val identity = part("epsBearerIdentity")?.value?.toIntOrNull() ?: return false
        val known = state.bearers[identity]
        val ambr = NasLte.apnAmbr(tree)
        when (part("messageType")?.value) {
            "0xc1" -> {
                val address = part("pdnAddress")
                state.bearers[identity] = Bearer(
                    identity, default = true, linked = null, qci = part("epsQos")?.find("qci")?.value, apn = part("accessPointName")?.value,
                    ipv4 = address?.find("ipv4")?.value, ipv6 = address?.find("ipv6InterfaceIdentifier")?.value,
                    ambrDown = ambr?.first, ambrUp = ambr?.second,
                    pcscf = (Pco.pcscf(part("protocolConfigurationOptions")) + Pco.pcscf(part("extendedProtocolConfigurationOptions"))).distinct(),
                )
            }
            "0xc5" -> state.bearers[identity] = Bearer(
                identity, default = false, linked = part("linkedEpsBearerIdentity")?.value?.toIntOrNull(), qci = part("epsQos")?.find("qci")?.value,
                apn = null, ipv4 = null, ipv6 = null, ambrDown = null, ambrUp = null,
            )
            "0xc9" -> {
                val qci = part("newEpsQos")?.find("qci")?.value
                val pcscf = (Pco.pcscf(part("protocolConfigurationOptions")) + Pco.pcscf(part("extendedProtocolConfigurationOptions"))).distinct()
                state.bearers[identity] = if (known == null) {
                    if (qci == null && ambr == null && pcscf.isEmpty()) return false
                    Bearer(identity, default = null, linked = null, qci, apn = null, ipv4 = null, ipv6 = null, ambr?.first, ambr?.second, pcscf)
                } else {
                    Bearer(
                        identity, known.default, known.linked, qci ?: known.qci, known.apn, known.ipv4, known.ipv6,
                        ambr?.first ?: known.ambrDown, ambr?.second ?: known.ambrUp, pcscf.ifEmpty { known.pcscf },
                    )
                }
            }
            "0xcd" -> if (state.bearers.remove(identity) == null) return false
            else -> return false
        }
        return true
    }

    private companion object {
        /**
         * RRC messages with 5G NAS, and the time since the first, after which no NAS log means a Qualcomm modem encrypts
         * them: it logs every such message, at the latest 10 s after the RRC (X85). Shannon leaves Service Requests out.
         */
        const val SILENT_MESSAGES = 2
        const val SILENT_MS = 12_000L
    }
}
