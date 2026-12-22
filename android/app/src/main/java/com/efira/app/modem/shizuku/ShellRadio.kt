package com.efira.app.modem.shizuku

import android.os.IBinder
import android.telephony.AccessNetworkConstants.AccessNetworkType
import android.telephony.RadioAccessSpecifier
import com.efira.app.modem.Rat
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Access to system services and the shell with the rights to change radio settings. */
internal interface Gate {
    /** A system service's binder, called as this gate's user; null when the phone has no such service. */
    fun binder(service: String): IBinder?

    /** Runs a shell command and returns its output, stderr included; throws on failure or timeout. */
    fun shell(command: String, timeoutMs: Long = 15_000): String

    /** The package Android sees as the caller: the shell's, or "root" when Shizuku runs as root. */
    val caller: String

    /** Whether calls may pass the system a callback object. False for the root shell ([RootGate]). */
    val hears: Boolean get() = true
}

/** Calls through Shizuku as Android's shell user (or root when Shizuku was started with root). */
internal object ShizukuGate : Gate {
    /** The service binder wrapped by Shizuku, which forwards every call through Shizuku's process. */
    override fun binder(service: String): IBinder? {
        Hidden.lift()
        return SystemServiceHelper.getSystemService(service)?.let(::ShizukuBinderWrapper)
    }

    override fun shell(command: String, timeoutMs: Long): String = ShizukuShell.exec(command, timeoutMs)

    override val caller: String get() = if (ShizukuAccess.asRoot()) "root" else SHELL_PACKAGE
}

internal const val SHELL_PACKAGE = "com.android.shell"

/** Service [name] as interface [interfaceName], called through this gate; null when the phone lacks it. */
internal fun Gate.remote(name: String, interfaceName: String, calledBy: String? = null): Remote? =
    binder(name)?.let { Remote(it.asHidden(interfaceName)) { calledBy ?: caller } }

/**
 * [PhoneRadio] on telephony's hidden ITelephony interface (the phone process), reached through a [Gate]. The interface
 * changes between releases, so calls go by method name and arguments are fitted to this release's signature ([Remote]).
 */
internal class ShellRadio(private val gate: Gate) : PhoneRadio {
    private fun phone(): Remote = gate.remote("phone", TELEPHONY) ?: throw IOException("the phone has no telephony service")

    private fun has(name: String): Boolean = runCatching { phone().has(name) }.getOrDefault(false)

    private fun call(name: String, vararg given: Any?): Any? = phone().call(name, *given)

    private fun mask(read: () -> Any?): Long? = runCatching { (read() as? Number)?.toLong() }.getOrNull()?.takeIf { it >= 0 }

    // ── Network types ──

    override fun typesFor(subId: Int, reason: Int): Long? = mask { call("getAllowedNetworkTypesForReason", subId, reason) }

    override fun typesInForce(subId: Int): Long? =
        mask { call("getAllowedNetworkTypesBitmask", subId) } ?: mask { call("getEffectiveAllowedNetworkTypes", subId) }

    override fun typesOfModem(slot: Int): Long? = mask { call("getRadioAccessFamily", slot) }?.takeIf { it > 0 }

    override fun typesUnset(): Long? = runCatching {
        // The build's default preferred network mode, converted to types by telephony's own mode table.
        val built = Class.forName("com.android.internal.telephony.RILConstants").getField("PREFERRED_NETWORK_MODE").getInt(null)
        val table = Hidden.methods(Class.forName("android.telephony.RadioAccessFamily"))["getRafFromNetworkType"].orEmpty().first { it.parameterCount == 1 }
        (table.callOn(null, built) as Number).toLong()
    }.getOrNull()

    override fun setTypes(subId: Int, mask: Long): Boolean =
        if (has("setAllowedNetworkTypesForReason")) call("setAllowedNetworkTypesForReason", subId, NetworkTypes.USER, mask) == true
        else call("setAllowedNetworkTypes", subId, mask) == true

    override fun networkType(subId: Int): Int? {
        fun type(name: String) = runCatching { (call(name, subId) as? Number)?.toInt() }.getOrNull()?.takeIf { it > 0 }
        return type("getVoiceNetworkTypeForSubscriber") ?: type("getDataNetworkTypeForSubscriber")
    }

    // ── System selection ──

    override val searchable: Boolean get() = has("setSystemSelectionChannels")

    /** A read still pending. Each holds a thread in the phone process, so no new one starts until it returns. */
    @Volatile
    private var unanswered: Thread? = null

    override fun searches(subId: Int): List<Search> {
        if (unanswered?.isAlive == true) throw IOException("the radio has not answered an earlier question about its channels yet")
        var answer: Result<Any?>? = null
        // Telephony waits for the radio here without a timeout.
        val reader = thread(name = "efira-channel-read", isDaemon = true) { answer = runCatching { call("getSystemSelectionChannels", subId) } }
        reader.join(READ_WAIT_MS)
        val result = answer
        if (result == null) {
            unanswered = reader
            throw IOException("the radio did not say in time which channels it is kept to")
        }
        return (result.getOrThrow() as? List<*>).orEmpty().filterIsInstance<RadioAccessSpecifier>().mapNotNull { specifier ->
            val rat = RATS.entries.firstOrNull { it.value == specifier.radioAccessNetwork }?.key ?: return@mapNotNull null
            // A Shannon radio reports a fixed list, its unused places as 0xFFFF.
            Search(rat, specifier.bands?.toList().orEmpty(), specifier.channels?.filter { it != NO_CHANNEL }.orEmpty())
        }
    }

    /** The radio's yes or no arrives on telephony's hidden boolean consumer type, implemented by an [Ear]. */
    override fun search(subId: Int, searches: List<Search>): Taken {
        val request = searches.map { RadioAccessSpecifier(RATS.getValue(it.rat), it.bands.toIntArray(), it.channels.toIntArray()) }
        if (!gate.hears) {
            // No callback possible: send without one, as Android's own settings do. Only telephony's acceptance is
            // known then; the radio's result shows in where the phone camps, which is watched after every lock.
            call("setSystemSelectionChannels", request, subId, null)
            return Taken.YES
        }
        val verdicts = ArrayBlockingQueue<Boolean>(1)
        val ear = Ear(Class.forName(CONSUMER)) { _, carried -> verdicts.offer(carried.firstOrNull() == true) }
        call("setSystemSelectionChannels", request, subId, ear.listener)
        return when (verdicts.poll(ANSWER_WAIT_MS, TimeUnit.MILLISECONDS)) {
            true -> Taken.YES
            false -> Taken.NO
            null -> Taken.SILENT
        }
    }

    // ── Network selection ──

    override fun chosenNetwork(subId: Int): String? {
        if ((call("getNetworkSelectionMode", subId) as? Number)?.toInt() != MANUAL_SELECTION) return null
        return runCatching { call("getManualNetworkSelectionPlmn", subId) as? String }.getOrNull().orEmpty()
    }

    override fun chooseNetwork(subId: Int, plmn: String): Boolean {
        // A network built from the PLMN code alone (the names are cosmetic) matches it on whatever RAT the modem finds.
        val network = Class.forName(NETWORK).getConstructor(*Array(3) { String::class.java }).newInstance(plmn, plmn, plmn)
        return call("setNetworkSelectionModeManual", subId, network, true) == true
    }

    override fun chooseAutomatically(subId: Int) {
        call("setNetworkSelectionModeAutomatic", subId)
    }

    // ── Usage setting ──

    override fun setUsage(subId: Int, usage: Int): Boolean {
        val subscriptions = gate.remote("isub", SUBSCRIPTIONS) ?: throw IOException("the phone has no subscription service")
        return ((subscriptions.call("setUsageSetting", usage, subId) as? Number)?.toInt() ?: 0) > 0
    }

    // ── NR beside LTE ──

    override val dualConnectivitySwitch: Boolean
        get() = runCatching { call("isRadioInterfaceCapabilitySupported", DUAL_CONNECTIVITY) == true }
            // Releases without the query: assume support when the setter exists.
            .getOrElse { has("setNrDualConnectivityState") }

    override fun dualConnectivity(subId: Int): Boolean? = runCatching { call("isNrDualConnectivityEnabled", subId) as? Boolean }.getOrNull()

    override fun setDualConnectivity(subId: Int, on: Boolean): Int =
        (call("setNrDualConnectivityState", subId, if (on) DUAL_ON else DUAL_OFF) as Number).toInt()

    // ── Restarts ──

    override fun rebootModem(slot: Int): Boolean = try {
        call("rebootModem", slot) == true
    } catch (_: UnsupportedOperationException) {
        false
    }

    override fun radioOn(subId: Int): Boolean? {
        if (!has("setRadioForSubscriber")) return null
        // The older method takes the caller; the newer one also takes a feature.
        val asked = listOf("isRadioOnForSubscriber", "isRadioOnForSubscriberWithFeature").firstOrNull(::has) ?: return null
        return call(asked, subId) as? Boolean
    }

    override fun setRadio(subId: Int, on: Boolean) {
        call("setRadioForSubscriber", subId, on)
    }

    override fun setAirplaneMode(on: Boolean) {
        gate.shell("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}")
    }

    private companion object {
        const val TELEPHONY = "com.android.internal.telephony.ITelephony"
        const val SUBSCRIPTIONS = "com.android.internal.telephony.ISub"
        const val CONSUMER = "com.android.internal.telephony.IBooleanConsumer"
        const val NETWORK = "com.android.internal.telephony.OperatorInfo"
        const val DUAL_CONNECTIVITY = "CAPABILITY_NR_DUAL_CONNECTIVITY_CONFIGURATION_AVAILABLE"

        /** TelephonyManager.NR_DUAL_CONNECTIVITY_ENABLE / _DISABLE. */
        const val DUAL_ON = 1
        const val DUAL_OFF = 2

        /** TelephonyManager.NETWORK_SELECTION_MODE_MANUAL. */
        const val MANUAL_SELECTION = 2

        val RATS = mapOf(Rat.GSM to AccessNetworkType.GERAN, Rat.WCDMA to AccessNetworkType.UTRAN, Rat.LTE to AccessNetworkType.EUTRAN, Rat.NR to AccessNetworkType.NGRAN)

        /** No channel of any technology. */
        const val NO_CHANNEL = 0xFFFF

        const val READ_WAIT_MS = 3_000L

        /** How long the radio has to accept or reject a search request. */
        const val ANSWER_WAIT_MS = 8_000L
    }
}
