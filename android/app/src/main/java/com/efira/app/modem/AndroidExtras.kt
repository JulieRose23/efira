package com.efira.app.modem

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.net.TrafficStats
import android.os.Build
import android.os.SystemClock
import android.telephony.CarrierConfigManager
import android.telephony.CellIdentityLte
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.ShellLogs
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Reads what Android exposes to any app besides cells (no root, no Shizuku), per SIM: registration per domain with the
 * reject cause, NR state and availability, VoPS, the bands aggregated with the anchor, the status bar icon, IMS, the
 * carrier config, and the data connections (with P-CSCF) and their traffic. Parts are hidden from the SDK
 * (ServiceState's NR state, registration details) and read by reflection on the app's own objects, with the
 * hidden-API checks lifted.
 *
 * Everything is logged under ShellLogs' codes, like the shell user's readings, so live pages and a replayed log match.
 * When the shell user reads too (Shizuku, [quiet]), events and connections come from the radio interface's log, which
 * is more accurate, and this class supplies the rest.
 */
internal class AndroidExtras(private val context: Context) {
    /** Receives the log records; set by ModemMonitor. */
    var onLogs: (List<QcLogRaw>) -> Unit = {}

    /** True while Shizuku reads events and data connections from the radio interface's log; they are skipped here. */
    var quiet: () -> Boolean = { false }

    /** Called when the service state or status bar icon changes, so a new reading can pick it up at once. */
    var onChange: () -> Unit = {}

    private val telephony: TelephonyManager? = context.getSystemService(TelephonyManager::class.java)
    private val connectivity: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    private val carrierConfig: CarrierConfigManager? = context.getSystemService(CarrierConfigManager::class.java)
    private val numbers = AtomicLong()

    /** Status bar icon by subscription, from the listener (Android has no getter for it). */
    private val icons = ConcurrentHashMap<Int, String>()

    /** Service state by subscription, from the listener: MIUI returns none through the getter. */
    private val states = ConcurrentHashMap<Int, ServiceState>()
    private val listening = HashMap<Int, Any>()
    private val configs = HashMap<Int, Pair<Long, CarrierFacts?>>()

    private val networkShown = HashMap<Int, AndroidNetwork>()
    private val ratesShown = HashMap<Int, AndroidRates>()
    private val linksShown = HashMap<Int, List<DataLink>>()
    private val events = AndroidEvents()
    private var traffic: LongArray? = null

    class Sim(val subscriptionId: Int, val slot: Int, val primary: RadioCell?)

    init {
        // Lift hidden-API checks once, for the hidden getters on ServiceState and similar objects.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { org.lsposed.hiddenapibypass.HiddenApiBypass.setHiddenApiExemptions("L") }
    }

    /**
     * Reads each SIM's network and link and logs what changed. Returns the networks by subscription (the reading uses
     * them for emergency-only state). Never throws; anything the phone does not give stays null.
     */
    @SuppressLint("MissingPermission")
    fun read(sims: List<Sim>): Map<Int, AndroidNetwork> {
        val manager = telephony ?: return emptyMap()
        listen(manager, sims.map { it.subscriptionId }.toSet())
        val now = System.currentTimeMillis()
        val quiet = quiet()
        val links = runCatching { links() }.getOrDefault(emptyMap())
        val rates = rates(links)
        val logs = ArrayList<QcLogRaw>()
        val out = HashMap<Int, AndroidNetwork>()
        for (sim in sims) {
            val own = manager.createForSubscriptionId(sim.subscriptionId)
            val state = runCatching { own.serviceState }.getOrNull() ?: states[sim.subscriptionId]
            val simLinks = links[sim.subscriptionId].orEmpty().map { it.copy(network = it.network ?: state?.let(::dataTechnology)) }
            val network = runCatching { network(own, state, sim, simLinks) }.getOrDefault(AndroidNetwork())
            out[sim.subscriptionId] = network
            val number = sim.slot + 1
            if (networkShown.put(sim.slot, network) != network) logs += ShellLogs.network(numbers.incrementAndGet(), now, number, network)
            val rate = rates[sim.subscriptionId] ?: AndroidRates()
            if (ratesShown.put(sim.slot, rate) != rate) logs += ShellLogs.rates(numbers.incrementAndGet(), now, number, rate)
            if (quiet) continue
            if (linksShown.put(sim.slot, simLinks) != simLinks) logs += ShellLogs.links(numbers.incrementAndGet(), now, number, simLinks)
            val radioOff = state?.state == ServiceState.STATE_POWER_OFF
            for ((title, detail) in events.on(sim.slot, network, radioOff, simLinks)) logs += ShellLogs.event(numbers.incrementAndGet(), now, number, title, detail)
        }
        if (logs.isNotEmpty()) onLogs(logs)
        return out
    }

    /** Unregisters the listeners and forgets what was logged, so the next reading logs everything again. */
    fun stop() {
        val manager = telephony
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            for (callback in listening.values) runCatching { manager.unregisterTelephonyCallback(callback as TelephonyCallback) }
        }
        listening.clear()
        icons.clear()
        states.clear()
        networkShown.clear()
        ratesShown.clear()
        linksShown.clear()
        events.forget()
        traffic = null
    }

    // ── The network ─────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun network(own: TelephonyManager, state: ServiceState?, sim: Sim, links: List<DataLink>): AndroidNetwork {
        val infos = state?.let { s -> (s.call("getNetworkRegistrationInfoList") as? List<*>).orEmpty().filterNotNull() }.orEmpty()
            // Cellular only (WWAN = 1); the WLAN entry is IMS over Wi-Fi.
            .filter { it.call("getTransportType") == 1 }
        val emergencyOnly = state?.call("isEmergencyOnly") as? Boolean
        fun registration(domain: Int): Registration? {
            val info = infos.firstOrNull { ((it.call("getDomain") as? Int) ?: 0) and domain != 0 } ?: return null
            val code = (info.call("getNetworkRegistrationState") ?: info.call("getRegistrationState")) as? Int
            var name = REG_STATES[code] ?: return null
            if (emergencyOnly == true && code != 1 && code != 5 && code != 6) name += ", emergency only"
            val type = info.call("getAccessNetworkTechnology") as? Int
            return Registration(
                state = name,
                technology = type?.let(::technology),
                reject = (info.call("getRejectCause") as? Int)?.takeIf { it > 0 && code == 3 },
                plmn = (info.call("getRegisteredPlmn") as? String)?.ifEmpty { null },
                services = (info.call("getAvailableServices") as? List<*>).orEmpty().mapNotNull { SERVICES[it as? Int] },
                rat = type,
            )
        }
        val packet = infos.firstOrNull { ((it.call("getDomain") as? Int) ?: 0) and DOMAIN_PS != 0 }
        val specific = packet?.call("getDataSpecificInfo")
        val vops = specific?.let { it.call("getVopsSupportInfo") ?: it.call("getLteVopsSupportInfo") }
        val lteVops = vops?.javaClass?.simpleName == "LteVopsSupportInfo"
        val nrVops = vops?.javaClass?.simpleName == "NrVopsSupportInfo"
        val anchorBands = (packet?.call("getCellIdentity") as? CellIdentityLte)?.let { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) it.bands.toList() else emptyList() }.orEmpty()
        val ownBand = sim.primary?.takeIf { it.rat == Rat.LTE }?.band
        return AndroidNetwork(
            voice = registration(DOMAIN_CS),
            data = registration(DOMAIN_PS),
            nrState = (packet?.call("getNrState") as? Int)?.let { NR_STATES[it] },
            nrRange = (state?.call("getNrFrequencyRange") as? Int)?.let { NR_RANGES[it] },
            endc = specific?.flag("isEnDcAvailable"),
            nrAvailable = specific?.flag("isNrAvailable"),
            dcnrRestricted = specific?.flag("isDcNrRestricted"),
            vops = when {
                lteVops -> (vops?.call("getVopsSupport") as? Int)?.let { if (it == 1) null else it == 2 }
                nrVops -> (vops?.call("getVopsSupport") as? Int)?.let { it != 0 }
                else -> null
            },
            emergencyBearer = when {
                lteVops -> (vops?.call("getEmcBearerSupport") as? Int)?.let { if (it == 1) null else it == 2 }
                nrVops -> (vops?.call("getEmcSupport") as? Int)?.let { it != 0 }
                else -> null
            },
            emergencyOnly = emergencyOnly,
            satellite = infos.mapNotNull(::nonTerrestrial).takeIf { it.isNotEmpty() }?.any { it },
            // Some firmware lists the anchor's whole aggregation there; most only its own band.
            caBands = anchorBands.takeIf { bands -> ownBand != null && bands.size > 1 && ownBand in bands }?.let { listOf(ownBand!!) + (it - ownBand) }.orEmpty(),
            bandwidthsKhz = state?.let { s -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) s.cellBandwidths.filter { it > 0 } else null }.orEmpty(),
            manual = state?.isManualSelection,
            icon = icons[sim.subscriptionId],
            ims = own.call("isImsRegistered") as? Boolean,
            // MMTEL marks the IMS connection used for calls from Android 14; earlier it is never set (none on an X52
            // on Android 12 with working VoLTE), so only a "yes" counts there.
            imsVoice = links.firstOrNull { "ims" in it.types }?.let { "mmtel" in it.types }?.takeIf { it || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            config = config(sim.subscriptionId),
        )
    }

    /** Carrier config facts, re-read every [CONFIG_MS]: they change with the SIM or an update. */
    private fun config(subscriptionId: Int): CarrierFacts? {
        val now = SystemClock.elapsedRealtime()
        configs[subscriptionId]?.let { (at, facts) -> if (now - at < CONFIG_MS) return facts }
        val bundle = runCatching { carrierConfig?.getConfigForSubId(subscriptionId) }.getOrNull()
        val facts = bundle?.let { b ->
            val nr = b.getIntArray("carrier_nr_availabilities_int_array")
            fun flag(key: String) = if (b.containsKey(key)) b.getBoolean(key) else null
            CarrierFacts(
                nsa = nr?.let { 1 in it }, sa = nr?.let { 2 in it },
                volte = flag("carrier_volte_available_bool"), vonr = flag("vonr_enabled_bool"), vowifi = flag("carrier_wfc_ims_available_bool"),
            )
        // MIUI returns an empty config to apps; report nothing then.
        }?.takeIf { it != CarrierFacts() }
        configs[subscriptionId] = now to facts
        return facts
    }

    private val tables = HashMap<Int, Pair<Long, List<Pair<Int, Int>>>>()

    /** Android's fallback link speeds per technology (kbit/s down, up): carrier config, else defaults (MIUI: empty). */
    private fun table(subscriptionId: Int): List<Pair<Int, Int>> {
        val now = SystemClock.elapsedRealtime()
        tables[subscriptionId]?.let { (at, table) -> if (now - at < CONFIG_MS) return table }
        val given = runCatching { carrierConfig?.getConfigForSubId(subscriptionId)?.getStringArray("bandwidth_string_array") }.getOrNull()
        val table = bandwidthTable(given).ifEmpty { bandwidthTable(DEFAULT_BANDWIDTHS) }
        tables[subscriptionId] = now to table
        return table
    }

    /** Listens to each SIM's service state and status bar icon (Android 12+); the icon is not available otherwise. */
    private fun listen(manager: TelephonyManager, subscriptions: Set<Int>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        for (gone in listening.keys - subscriptions) {
            runCatching { manager.unregisterTelephonyCallback(listening.remove(gone) as TelephonyCallback) }
            icons.remove(gone)
            states.remove(gone)
        }
        for (id in subscriptions - listening.keys) {
            val callback = object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener, TelephonyCallback.ServiceStateListener {
                override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                    val icon = icon(info.networkType, info.overrideNetworkType)
                    if (icon == null) icons.remove(id) else if (icons.put(id, icon) != icon) onChange()
                }

                override fun onServiceStateChanged(state: ServiceState) {
                    states[id] = state
                    onChange()
                }
            }
            runCatching { manager.createForSubscriptionId(id).registerTelephonyCallback(Runnable::run, callback) }
                .onSuccess { listening[id] = callback }
        }
    }

    // ── The data connections and the link ──────────────────────────────

    /**
     * Cellular data connections by subscription, as visible to any app: purpose (default, IMS…), interface, addresses,
     * DNS, P-CSCF, MTU. The IMS one has "mmtel" when calls go over it.
     */
    /** Data connections by subscription, for a source that does not read Android itself. Never throws. */
    fun connections(): Map<Int, List<DataLink>> = runCatching { links() }.getOrDefault(emptyMap())

    private fun links(): Map<Int, List<DataLink>> {
        val manager = connectivity ?: return emptyMap()
        val out = HashMap<Int, MutableList<DataLink>>()
        @Suppress("DEPRECATION")
        for (network in manager.allNetworks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue
            val subscription = subscriptionOf(caps) ?: continue
            val properties = manager.getLinkProperties(network)
            val addresses = properties?.linkAddresses.orEmpty().map { it.address }
            out.getOrPut(subscription) { ArrayList() } += DataLink(
                id = network.toString().toIntOrNull() ?: 0,
                state = "CONNECTED",
                apn = null,
                name = null,
                types = USES.filter { (capability, _) -> caps.hasCapability(capability) }.map { it.second },
                iface = properties?.interfaceName,
                ipv4 = addresses.firstOrNull { it is Inet4Address }?.hostAddress,
                ipv6 = addresses.filterIsInstance<Inet6Address>().firstOrNull { !it.isLinkLocalAddress }?.hostAddress?.substringBefore('%'),
                dns = properties?.dnsServers.orEmpty().mapNotNull { it.hostAddress?.substringBefore('%') },
                pcscf = (properties?.call("getPcscfServers") as? List<*>).orEmpty().mapNotNull { (it as? InetAddress)?.hostAddress?.substringBefore('%') },
                mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) properties?.mtu?.takeIf { it > 0 } else null,
            )
        }
        // Internet first, then IMS, as the radio interface lists them.
        return out.mapValues { (_, list) -> list.sortedBy { link -> ORDER.indexOf(ORDER.firstOrNull { it in link.types }).let { if (it < 0) ORDER.size else it } } }
    }

    private fun subscriptionOf(caps: NetworkCapabilities): Int? {
        val specifier = caps.networkSpecifier ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && specifier is TelephonyNetworkSpecifier) return specifier.subscriptionId
        // Android 10: the specifier holds the subscription id as text.
        return Regex("""(\d+)""").find(specifier.toString())?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * Mobile data throughput since the last reading, attributed to the data SIM (the other SIM's IMS traffic is small),
     * plus Android's link estimate for that SIM.
     */
    private fun rates(links: Map<Int, List<DataLink>>): Map<Int, AndroidRates> {
        val data = dataSubscription() ?: return emptyMap()
        val now = SystemClock.elapsedRealtime()
        val rx = TrafficStats.getMobileRxBytes()
        val tx = TrafficStats.getMobileTxBytes()
        val before = traffic
        traffic = if (rx >= 0 && tx >= 0) longArrayOf(now, rx, tx) else null
        val (down, up) = if (before != null && rx >= before[1] && tx >= before[2] && now > before[0]) {
            val seconds = (now - before[0]) / 1000.0
            ((rx - before[1]) * 8 / 1000.0 / seconds).toInt() to ((tx - before[2]) * 8 / 1000.0 / seconds).toInt()
        } else {
            null to null
        }
        // A per-technology table value is not a link estimate (X52: "30 / 15 Mbit/s" on any LTE cell).
        val estimate = connectivity?.let { manager -> estimateOf(manager, data) }?.takeUnless { (down, up) -> isTableEstimate(down, up, table(data)) }
        if (links[data].isNullOrEmpty() && down == null) return emptyMap()
        return mapOf(data to AndroidRates(down, up, estimate?.first, estimate?.second))
    }

    private fun estimateOf(manager: ConnectivityManager, subscription: Int): Pair<Int?, Int?>? {
        @Suppress("DEPRECATION")
        val caps = manager.allNetworks.mapNotNull { manager.getNetworkCapabilities(it) }
            .firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && subscriptionOf(it) == subscription }
            ?: return null
        val down = caps.linkDownstreamBandwidthKbps.takeIf { it > 0 }
        val up = caps.linkUpstreamBandwidthKbps.takeIf { it > 0 }
        // Uplink above downlink means a broken estimator table, not the link (X52: 90 Mbit/s down, 344 up,
        // while the modem estimated 8.5 down); drop it.
        if (down != null && up != null && up > down) return null
        return down to up
    }

    private fun dataSubscription(): Int? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) SubscriptionManager.getActiveDataSubscriptionId() else SubscriptionManager.getDefaultDataSubscriptionId()
    }.getOrNull()?.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }

    /** Technology of the SIM's data registration, for its connections. */
    private fun dataTechnology(state: ServiceState): String? =
        (state.call("getNetworkRegistrationInfoList") as? List<*>).orEmpty().filterNotNull()
            .firstOrNull { it.call("getTransportType") == 1 && ((it.call("getDomain") as? Int) ?: 0) and DOMAIN_PS != 0 }
            ?.let { (it.call("getAccessNetworkTechnology") as? Int)?.let(::technology) }

    companion object {
        private const val DOMAIN_CS = 1
        private const val DOMAIN_PS = 2

        private const val CONFIG_MS = 5 * 60_000L

        // NetworkRegistrationInfo's states (getNetworkRegistrationState, Android 14+; getRegistrationState before).
        private val REG_STATES = mapOf(0 to "Not registered", 1 to Registration.HOME, 2 to "Searching", 3 to "Denied", 4 to "Unknown", 5 to Registration.ROAMING, 6 to "Emergency")
        private val SERVICES = mapOf(1 to "Voice", 2 to "Data", 3 to "SMS", 4 to "Video", 5 to "Emergency", 6 to "MMS")
        private val NR_STATES = mapOf(
            0 to AndroidNetwork.NR_NONE, 1 to AndroidNetwork.NR_RESTRICTED, 2 to AndroidNetwork.NR_NOT_RESTRICTED, 3 to AndroidNetwork.NR_CONNECTED,
        )
        private val NR_RANGES = mapOf(1 to "Low", 2 to "Mid", 3 to "High", 4 to "mmWave")

        /** Connection purpose by capability, named as the radio interface names its types. */
        private val USES = listOf(
            NetworkCapabilities.NET_CAPABILITY_INTERNET to "default", NetworkCapabilities.NET_CAPABILITY_IMS to "ims",
            NetworkCapabilities.NET_CAPABILITY_EIMS to "emergency", NetworkCapabilities.NET_CAPABILITY_MMS to "mms",
            NetworkCapabilities.NET_CAPABILITY_SUPL to "supl", NetworkCapabilities.NET_CAPABILITY_DUN to "dun",
            NetworkCapabilities.NET_CAPABILITY_XCAP to "xcap", NetworkCapabilities.NET_CAPABILITY_FOTA to "fota",
            NetworkCapabilities.NET_CAPABILITY_CBS to "cbs", NetworkCapabilities.NET_CAPABILITY_IA to "ia",
            // NET_CAPABILITY_MMTEL (Android 12): the IMS connection used for calls.
            33 to "mmtel",
        )
        private val ORDER = listOf("default", "ims", "emergency", "mms")

        fun technology(type: Int): String? = when (type) {
            TelephonyManager.NETWORK_TYPE_GSM, TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE -> "GSM"
            TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "UMTS"
            TelephonyManager.NETWORK_TYPE_LTE, 19 -> "LTE"
            TelephonyManager.NETWORK_TYPE_NR -> "NR"
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            else -> null
        }

        /**
         * A network type's name as the hidden TelephonyManager.getNetworkTypeName gives it, matching a data
         * connection's "network type" in the registry ("EDGE", "HSPAP", "LTE_CA", "NR").
         */
        fun typeName(type: Int): String? = when (type) {
            TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
            TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
            TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
            TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
            TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
            TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
            TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPAP"
            TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
            TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD_SCDMA"
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            19 -> "LTE_CA"
            TelephonyManager.NETWORK_TYPE_NR -> "NR"
            else -> null
        }

        /** Android's defaults for [bandwidthTable] (CarrierConfigManager's bandwidth_string_array). */
        val DEFAULT_BANDWIDTHS = arrayOf(
            "GPRS:24,24", "EDGE:70,18", "UMTS:115,115", "CDMA:14,14", "1xRTT:30,30", "EvDo_0:750,48", "EvDo_A:950,550", "HSDPA:4300,620",
            "HSUPA:4300,1800", "HSPA:4300,1800", "EvDo_B:1500,550", "eHRPD:750,48", "iDEN:14,14", "LTE:30000,15000", "HSPA+:13000,3400",
            "GSM:24,24", "TD_SCDMA:115,115", "LTE_CA:30000,15000", "NR_NSA:47000,18000", "NR_NSA_MMWAVE:145000,60000", "NR_SA:145000,60000",
            "NR_SA_MMWAVE:145000,60000",
        )

        /** Parses "LTE:30000,15000" entries into (down, up) kbit/s, skipping malformed ones. */
        fun bandwidthTable(entries: Array<String>?): List<Pair<Int, Int>> = entries.orEmpty().mapNotNull { entry ->
            val speeds = entry.substringAfter(':', "").split(',')
            val down = speeds.getOrNull(0)?.trim()?.toIntOrNull() ?: return@mapNotNull null
            val up = speeds.getOrNull(1)?.trim()?.toIntOrNull() ?: return@mapNotNull null
            down to up
        }

        /**
         * True when Android's estimate is just a table entry, not the modem's or a computed one. Down and up are
         * matched separately: with NSA the uplink may be LTE's.
         */
        fun isTableEstimate(down: Int?, up: Int?, table: List<Pair<Int, Int>>): Boolean {
            if (down == null && up == null) return false
            return (down == null || table.any { it.first == down }) && (up == null || table.any { it.second == up })
        }

        /** Status bar icon from TelephonyDisplayInfo: the base technology unless an override says more. */
        fun icon(networkType: Int, override: Int): String? = when (override) {
            1 -> "LTE CA"
            2 -> "LTE Advanced Pro"
            3 -> "NR NSA"
            4 -> "NR NSA mmWave"
            5 -> "NR Advanced"
            else -> technology(networkType)
        }
    }
}

/**
 * Derives events per SIM from what Android exposes: registration changes per domain (with the network's cause), radio
 * off/on, IMS registration, data connections set up and torn down. The first reading only sets the baseline.
 */
internal class AndroidEvents {
    private class Known(var voice: String?, var data: String?, var radioOff: Boolean, var ims: Boolean?, var links: Map<String, String?>)

    private val sims = HashMap<Int, Known>()

    fun forget() = sims.clear()

    fun on(slot: Int, network: AndroidNetwork, radioOff: Boolean, links: List<DataLink>): List<Pair<String, String?>> {
        val now = links.associate { link -> (link.types.firstOrNull { it in MAIN } ?: link.types.firstOrNull() ?: "data") to link.iface }
        val known = sims[slot]
        if (known == null) {
            sims[slot] = Known(network.voice?.text, network.data?.text, radioOff, network.ims, now)
            return emptyList()
        }
        val out = ArrayList<Pair<String, String?>>()
        if (radioOff != known.radioOff) out += (if (radioOff) "Radio_Off" else "Radio_On") to null
        network.voice?.text?.let { if (it != known.voice) out += "CS_Registration" to it }
        network.data?.text?.let { if (it != known.data) out += "PS_Registration" to it }
        val ims = network.ims
        if (ims != null && known.ims != null && ims != known.ims) out += (if (ims) "IMS_Registered" else "IMS_Deregistered") to null
        for ((use, iface) in now) if (use !in known.links) out += "Data_Call_Setup" to listOfNotNull(use, iface).joinToString(", ")
        for ((use, iface) in known.links) if (use !in now) out += "Data_Call_Deactivation" to listOfNotNull(use, iface).joinToString(", ")
        known.voice = network.voice?.text ?: known.voice
        known.data = network.data?.text ?: known.data
        known.radioOff = radioOff
        known.ims = ims ?: known.ims
        known.links = now
        return out
    }

    private companion object {
        val MAIN = listOf("default", "ims", "emergency", "mms")
    }
}

/**
 * The technology a data connection runs over now: on cellular, the SIM's data registration ([dataRat]), since the
 * registry keeps the one the connection was made on (an X52 back on LTE still reports EDGE). Over Wi-Fi (IWLAN)
 * or without a registration, the connection's own.
 */
internal fun DataLink.ratNow(dataRat: Int?): String? =
    if (network == "IWLAN" || dataRat == null) network else AndroidExtras.typeName(dataRat) ?: network

/** Calls a hidden or public getter by name; null when this Android version lacks it. */
private fun Any.call(name: String): Any? = runCatching { javaClass.getMethod(name).invoke(this) }.getOrNull()

/** A registration's satellite flag: public from Android 15; Android 14 has it hidden, but its text form names it. */
private fun nonTerrestrial(info: Any): Boolean? = info.call("isNonTerrestrialNetwork") as? Boolean
    ?: Regex("isNonTerrestrialNetwork ?= ?(true|false)").find(info.toString())?.groupValues?.get(1)?.toBooleanStrict()

/** Reads a boolean field or getter of a hidden class by name, falling back to its toString(). */
private fun Any.flag(name: String): Boolean? =
    runCatching { javaClass.getField(name).getBoolean(this) }.getOrNull() ?: (call(name) as? Boolean)
        ?: Regex("""\b$name\s*=\s*(true|false)""").find(toString())?.groupValues?.get(1)?.toBoolean()
