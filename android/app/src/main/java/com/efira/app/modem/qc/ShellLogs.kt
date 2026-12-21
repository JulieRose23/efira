package com.efira.app.modem.qc

import com.efira.app.modem.AndroidNetwork
import com.efira.app.modem.AndroidRates
import com.efira.app.modem.CarrierFacts
import com.efira.app.modem.DataLink
import com.efira.app.modem.ImsVoice
import com.efira.app.modem.Registration
import com.efira.app.modem.QosFlow
import com.efira.app.modem.ShellStats
import org.json.JSONArray
import org.json.JSONObject

/** A telephony event Android reported to the shell user for a SIM (no root, via Shizuku), by name. */
class ShellEvent(override val number: Long, override val at: Long, override val sim: Int, val title: String, val detail: String?) : ModemLog

/** A SIM's data connections as Android telephony holds them at [at] (no root, via Shizuku): the whole list. */
class ShellLinks(override val number: Long, override val at: Long, override val sim: Int, val links: List<DataLink>) : ModemLog

/** Android's link info for the shell user at [at] (no root, via Shizuku): the estimate and the modem's time. */
class ShellStatsLog(override val number: Long, override val at: Long, override val sim: Int, val stats: ShellStats) : ModemLog

/** A SIM's network info Android gives any app besides cells (no root, no Shizuku), as changed at [at]. */
class AndroidNetLog(override val number: Long, override val at: Long, override val sim: Int, val network: AndroidNetwork) : ModemLog

/** The SIM's data link at [at] as the phone sees it (traffic, Android's estimate). */
class AndroidRatesLog(override val number: Long, override val at: Long, override val sim: Int, val rates: AndroidRates) : ModemLog

/**
 * The SIM carrying mobile data ([sim], from 1; 0 none) and whether mobile data is on, at a log's start and on change,
 * whatever reads the modem. A replayed log marks that SIM, not the one the phone uses at replay time.
 */
class DataSimLog(override val number: Long, override val at: Long, override val sim: Int, val on: Boolean) : ModemLog

/** What the SIM's IMS voice is registered over ([voice]; null: not registered), at a log's start and on change, whatever reads the modem. */
class ImsVoiceLog(override val number: Long, override val at: Long, override val sim: Int, val voice: ImsVoice?) : ModemLog

/**
 * Data read as the shell user (modem/shizuku/ShellReading) and what Android gives any app besides cells
 * (modem/AndroidExtras), on their way into the log: small JSON under codes of their own, like MediaTek's random access,
 * so a replayed log decodes to the same events and sessions as live.
 */
object ShellLogs {
    const val CODE_EVENT = 0x9200
    const val CODE_LINKS = 0x9201
    const val CODE_STATS = 0x9202
    const val CODE_NETWORK = 0x9203
    const val CODE_RATES = 0x9204
    const val CODE_DATA_SIM = 0x9205
    const val CODE_IMS_VOICE = 0x9206

    fun isShell(code: Int): Boolean = code in CODE_EVENT..CODE_IMS_VOICE

    fun dataSim(number: Long, at: Long, sim: Int, on: Boolean): QcLogRaw =
        QcLogRaw(number, at, sim, CODE_DATA_SIM, JSONObject().put("on", on).toString().toByteArray())

    /** "t": ImsRegistrationImplBase's technology, -1 when not registered. */
    fun imsVoice(number: Long, at: Long, sim: Int, voice: ImsVoice?): QcLogRaw =
        QcLogRaw(number, at, sim, CODE_IMS_VOICE, JSONObject().put("t", voice?.key ?: -1).toString().toByteArray())

    fun network(number: Long, at: Long, sim: Int, network: AndroidNetwork): QcLogRaw {
        fun registration(r: Registration) = JSONObject().put("s", r.state).also { o ->
            r.technology?.let { o.put("t", it) }
            r.reject?.let { o.put("r", it) }
            r.plmn?.let { o.put("p", it) }
            if (r.services.isNotEmpty()) o.put("sv", JSONArray(r.services))
            r.rat?.let { o.put("rt", it) }
        }
        val o = JSONObject()
        network.voice?.let { o.put("v", registration(it)) }
        network.data?.let { o.put("d", registration(it)) }
        network.nrState?.let { o.put("nr", it) }
        network.nrRange?.let { o.put("fr", it) }
        network.endc?.let { o.put("endc", it) }
        network.nrAvailable?.let { o.put("nra", it) }
        network.dcnrRestricted?.let { o.put("dcnr", it) }
        network.vops?.let { o.put("vops", it) }
        network.emergencyBearer?.let { o.put("emc", it) }
        network.emergencyOnly?.let { o.put("eo", it) }
        network.satellite?.let { o.put("ntn", it) }
        if (network.caBands.isNotEmpty()) o.put("ca", JSONArray(network.caBands))
        if (network.bandwidthsKhz.isNotEmpty()) o.put("bw", JSONArray(network.bandwidthsKhz))
        network.manual?.let { o.put("man", it) }
        network.icon?.let { o.put("icon", it) }
        network.ims?.let { o.put("ims", it) }
        network.imsVoice?.let { o.put("imsv", it) }
        network.config?.let { c ->
            val config = JSONObject()
            c.nsa?.let { config.put("nsa", it) }
            c.sa?.let { config.put("sa", it) }
            c.volte?.let { config.put("volte", it) }
            c.vonr?.let { config.put("vonr", it) }
            c.vowifi?.let { config.put("wfc", it) }
            o.put("cfg", config)
        }
        return QcLogRaw(number, at, sim, CODE_NETWORK, o.toString().toByteArray())
    }

    fun rates(number: Long, at: Long, sim: Int, rates: AndroidRates): QcLogRaw {
        val o = JSONObject()
        rates.downKbps?.let { o.put("d", it) }
        rates.upKbps?.let { o.put("u", it) }
        rates.estimateDownKbps?.let { o.put("ed", it) }
        rates.estimateUpKbps?.let { o.put("eu", it) }
        return QcLogRaw(number, at, sim, CODE_RATES, o.toString().toByteArray())
    }

    fun stats(number: Long, at: Long, sim: Int, stats: ShellStats): QcLogRaw {
        val o = JSONObject()
        stats.downKbps?.let { o.put("down", it) }
        stats.upKbps?.let { o.put("up", it) }
        if (stats.txMs.isNotEmpty()) o.put("tx", JSONArray(stats.txMs))
        stats.rxMs?.let { o.put("rx", it) }
        stats.idleMs?.let { o.put("idle", it) }
        stats.sleepMs?.let { o.put("sleep", it) }
        stats.wallMs?.let { o.put("wall", it) }
        return QcLogRaw(number, at, sim, CODE_STATS, o.toString().toByteArray())
    }

    fun event(number: Long, at: Long, sim: Int, title: String, detail: String?): QcLogRaw {
        val json = JSONObject().put("t", title)
        if (detail != null) json.put("d", detail)
        return QcLogRaw(number, at, sim, CODE_EVENT, json.toString().toByteArray())
    }

    fun links(number: Long, at: Long, sim: Int, links: List<DataLink>): QcLogRaw {
        val list = JSONArray()
        for (link in links) {
            val o = JSONObject().put("id", link.id).put("state", link.state)
            fun text(key: String, value: String?) { if (value != null) o.put(key, value) }
            fun list(key: String, values: List<String>) { if (values.isNotEmpty()) o.put(key, JSONArray(values)) }
            text("apn", link.apn)
            text("name", link.name)
            list("types", link.types)
            text("network", link.network)
            text("iface", link.iface)
            text("v4", link.ipv4)
            text("v6", link.ipv6)
            list("dns", link.dns)
            list("pcscf", link.pcscf)
            link.mtu?.let { o.put("mtu", it) }
            text("qci", link.qci)
            link.nrQos?.let { o.put("nr", it) }
            text("cause", link.failCause)
            if (link.flows.isNotEmpty()) o.put("flows", JSONArray().also { flows ->
                for (flow in link.flows) {
                    val f = JSONObject().put("id", flow.id)
                    flow.qci?.let { f.put("qci", it) }
                    flow.maxDownKbps?.let { f.put("down", it) }
                    flow.guaranteedDownKbps?.let { f.put("gdown", it) }
                    flow.maxUpKbps?.let { f.put("up", it) }
                    flow.guaranteedUpKbps?.let { f.put("gup", it) }
                    flow.nrQos?.let { f.put("nr", it) }
                    flows.put(f)
                }
            })
            list.put(o)
        }
        return QcLogRaw(number, at, sim, CODE_LINKS, list.toString().toByteArray())
    }

    fun log(raw: QcLogRaw): ModemLog? = runCatching {
        val text = String(raw.payload)
        when (raw.code) {
            CODE_EVENT -> JSONObject(text).let { ShellEvent(raw.number, raw.at, raw.sim, it.getString("t"), it.optString("d").ifEmpty { null }) }
            CODE_LINKS -> {
                val list = JSONArray(text)
                ShellLinks(raw.number, raw.at, raw.sim, (0 until list.length()).map { index ->
                    val o = list.getJSONObject(index)
                    fun text(key: String) = o.optString(key).ifEmpty { null }
                    fun list(key: String) = o.optJSONArray(key)?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()
                    // "nr" is absent in records written before it was kept.
                    fun nr(of: JSONObject) = if (of.has("nr")) of.optBoolean("nr") else null
                    DataLink(
                        id = o.optInt("id"), state = o.optString("state"), apn = text("apn"), name = text("name"), types = list("types"),
                        network = text("network"), iface = text("iface"), ipv4 = text("v4"), ipv6 = text("v6"), dns = list("dns"), pcscf = list("pcscf"),
                        mtu = if (o.has("mtu")) o.optInt("mtu") else null, qci = text("qci"), nrQos = nr(o), failCause = text("cause"),
                        flows = o.optJSONArray("flows")?.let { flows ->
                            (0 until flows.length()).map { number ->
                                val f = flows.getJSONObject(number)
                                fun rate(key: String) = if (f.has(key)) f.optInt(key) else null
                                QosFlow(f.optInt("id"), f.optString("qci").ifEmpty { null }, rate("down"), rate("gdown"), rate("up"), rate("gup"), nr(f))
                            }
                        }.orEmpty(),
                    )
                })
            }
            CODE_NETWORK -> JSONObject(text).let { o ->
                fun flag(key: String) = if (o.has(key)) o.optBoolean(key) else null
                fun ints(key: String) = o.optJSONArray(key)?.let { array -> (0 until array.length()).map(array::getInt) }.orEmpty()
                fun registration(key: String) = o.optJSONObject(key)?.let { r ->
                    Registration(
                        state = r.optString("s"), technology = r.optString("t").ifEmpty { null }, reject = if (r.has("r")) r.optInt("r") else null,
                        plmn = r.optString("p").ifEmpty { null }, services = r.optJSONArray("sv")?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty(),
                        rat = if (r.has("rt")) r.optInt("rt") else null,
                    )
                }
                AndroidNetLog(raw.number, raw.at, raw.sim, AndroidNetwork(
                    voice = registration("v"), data = registration("d"), nrState = o.optString("nr").ifEmpty { null }, nrRange = o.optString("fr").ifEmpty { null },
                    endc = flag("endc"), nrAvailable = flag("nra"), dcnrRestricted = flag("dcnr"), vops = flag("vops"), emergencyBearer = flag("emc"),
                    emergencyOnly = flag("eo"), satellite = flag("ntn"), caBands = ints("ca"), bandwidthsKhz = ints("bw"), manual = flag("man"), icon = o.optString("icon").ifEmpty { null },
                    ims = flag("ims"), imsVoice = flag("imsv"),
                    config = o.optJSONObject("cfg")?.let { c ->
                        fun on(key: String) = if (c.has(key)) c.optBoolean(key) else null
                        CarrierFacts(nsa = on("nsa"), sa = on("sa"), volte = on("volte"), vonr = on("vonr"), vowifi = on("wfc"))
                    },
                ))
            }
            CODE_DATA_SIM -> DataSimLog(raw.number, raw.at, raw.sim, JSONObject(text).optBoolean("on", true))
            CODE_IMS_VOICE -> ImsVoiceLog(raw.number, raw.at, raw.sim, ImsVoice.of(JSONObject(text).optInt("t", -1)))
            CODE_RATES -> JSONObject(text).let { o ->
                fun rate(key: String) = if (o.has(key)) o.optInt(key) else null
                AndroidRatesLog(raw.number, raw.at, raw.sim, AndroidRates(rate("d"), rate("u"), rate("ed"), rate("eu")))
            }
            CODE_STATS -> JSONObject(text).let { o ->
                fun count(key: String) = if (o.has(key)) o.optLong(key) else null
                ShellStatsLog(raw.number, raw.at, raw.sim, ShellStats(
                    downKbps = count("down")?.toInt(), upKbps = count("up")?.toInt(),
                    txMs = o.optJSONArray("tx")?.let { tx -> (0 until tx.length()).map(tx::getLong) }.orEmpty(),
                    rxMs = count("rx"), idleMs = count("idle"), sleepMs = count("sleep"), wallMs = count("wall"),
                ))
            }
            else -> null
        }
    }.getOrNull()
}
