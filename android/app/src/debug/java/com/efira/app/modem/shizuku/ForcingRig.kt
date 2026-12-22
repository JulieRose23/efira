package com.efira.app.modem.shizuku

import android.os.IBinder
import com.efira.app.modem.Rat
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Debug tool: runs non-root forcing from a computer, without Shizuku or a screen, as the shell user via app_process.
 *
 *     adb shell 'CLASSPATH=$(pm path com.efira.app.debug | sed s/package://) app_process /system/bin \
 *         com.efira.app.modem.shizuku.ForcingRig read 0'
 *
 * Where the app is not installed, point CLASSPATH at an APK pushed to /data/local/tmp. Slots count from 0.
 *
 *     read <slot>                        telephony's view of the SIM, and the kept locks
 *     types <slot> <GSM,WCDMA,LTE,NR>    allowed network types
 *     bands <slot> <LTE|NR|…> <3,7|all>  band lock, or its release
 *     channel <slot> <LTE|NR> <channel>  channel lock          free <slot>   release every lock
 *     channel <slot> <GSM|WCDMA> <6,77>  the same for 2G and 3G; the SIM has to be on them already
 *     network <slot> <26201|auto>        manual network selection
 *     endc <slot> <on|off>               EN-DC                 restart <slot>   the modem, else the SIM's radio
 *     at <slot> <command>                AT command through the vendor's telephony ([OemAt])
 *     mask <slot> <hex>                  raw network type mask (to restore a phone exactly)
 *     forget                             clear the rig's kept locks and radio facts
 *     ask <slot> <LTE|NR|…> <3,7|all>    one raw request to the radio, and its reply
 *     calls <slot>                       VoLTE, Wi-Fi calling and VoNR switches, read by `service call` with this
 *                                        Android's transaction numbers; changes nothing
 *
 * No cell list: locks go out as if no cell were in sight and are not watched. State is kept in [MEMORY].
 */
object ForcingRig {
    private object Direct : Gate {
        override fun binder(service: String): IBinder? =
            Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, service) as? IBinder

        override fun shell(command: String, timeoutMs: Long): String {
            val process = ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            return output.trim()
        }

        override val caller: String get() = SHELL_PACKAGE
    }

    /** State kept between runs: a release must know what was locked. */
    private class FileMemory(private val file: java.io.File) : Memory {
        private val kept = LinkedHashMap<String, String>().apply {
            if (file.exists()) for (line in file.readLines()) line.split('\t', limit = 2).takeIf { it.size == 2 }?.let { put(it[0], it[1]) }
        }

        override fun get(key: String): String? = kept[key]
        override fun set(key: String, value: String?) {
            if (value == null) kept.remove(key) else kept[key] = value
            file.writeText(kept.entries.joinToString("") { "${it.key}\t${it.value}\n" })
        }

        override fun keys(): Set<String> = kept.keys.toSet()
    }

    private fun subscription(slot: Int): Int {
        val subscriptions = Direct.remote("isub", "com.android.internal.telephony.ISub") ?: return -1
        val asked = listOf("getSubIds", "getSubId").firstOrNull { subscriptions.has(it, 1) } ?: return -1
        return when (val answer = subscriptions.call(asked, slot)) {
            is IntArray -> answer.firstOrNull() ?: -1
            is Int -> answer
            else -> -1
        }
    }

    private const val MEMORY = "/data/local/tmp/efira-rig-memory.txt"

    private val known = mapOf(
        Rat.LTE to listOf(1, 2, 3, 4, 5, 7, 8, 12, 13, 17, 18, 19, 20, 25, 26, 28, 32, 34, 38, 39, 40, 41, 42, 43, 66, 71),
        Rat.NR to listOf(1, 3, 5, 7, 8, 20, 28, 38, 40, 41, 77, 78, 79),
        Rat.WCDMA to listOf(1, 2, 4, 5, 8),
        Rat.GSM to listOf(850, 900, 1800, 1900),
    )

    @JvmStatic
    fun main(args: Array<String>) {
        val code = try {
            run(args.toList())
            0
        } catch (failure: Throwable) {
            val cause = (failure as? java.lang.reflect.InvocationTargetException)?.targetException ?: failure
            println("failed: " + ((cause as? Refusal)?.let { "${it.remark} ${it.detail.orEmpty()}" } ?: cause.toString()))
            1
        }
        // Threads waiting on the radio must not keep the process.
        exitProcess(code)
    }

    private fun run(args: List<String>) {
        val slot = args.getOrNull(1)?.toIntOrNull() ?: 0
        val sim = Sim(slot, subscription(slot))
        println("uid ${android.os.Process.myUid()}, SIM ${sim.number}: subscription ${sim.subId}")
        val radio = ShellRadio(Direct)
        val memory = FileMemory(java.io.File(MEMORY))
        val hints = (Direct.shell("getprop ro.soc.manufacturer; getprop ro.hardware; getprop ro.board.platform; getprop gsm.version.ril-impl") + " " + android.os.Build.HARDWARE).lowercase().replace('\n', ' ')
        val chip = ShizukuForcing.chipOf(hints, com.efira.app.modem.unisoc.UnisocSource.likely())
        val restart = RadioRestart(radio, ::println)
        val phone = Phone(chip == "Qualcomm", chip == "MediaTek", "rig").apply { fewNrBands = listOf(1, 3, 28, 78, 7, 8, 20, 38) }
        val searches = SearchForcing(radio, memory, phone, sight = { _, _ -> null }, restartRadio = { restart.simRadio(it); null }, log = ::println, pause = { })
        val types = TypeForcing(radio)
        fun said(notes: List<Remark>) = println(if (notes.isEmpty()) "done" else "done: $notes")
        fun rats(text: String) = text.split(',').map { Rat.valueOf(it.trim().uppercase()) }
        when (args.firstOrNull()) {
            "read" -> {
                println("chip: $chip ($hints)")
                val state = types.read(sim)
                println("types: ${state.masks}; allowed ${state.allowed?.let(NetworkTypes::rats)}; missing ${state.missing}; held back ${state.heldBack}")
                println("unset: ${radio.typesUnset()?.let { "0x%X".format(it) }}; on network type ${radio.networkType(sim.subId)}")
                println("system selection: ${radio.searchable}; the radio holds: " + runCatching { radio.searches(sim.subId).toString() }.getOrElse { "(${it.message})" })
                println("network chosen by hand: ${radio.chosenNetwork(sim.subId)}")
                println("EN-DC: switch ${radio.dualConnectivitySwitch}, on ${radio.dualConnectivity(sim.subId)}")
                println("SIM's radio on: ${runCatching { radio.radioOn(sim.subId) }.getOrElse { it.message }}")
                println("Samsung NR mode: ${SamsungNrMode(Direct).available}")
                if (chip == "MediaTek" || chip == "Unisoc") println("AT through telephony: ${OemAt(Direct, chip == "MediaTek", ::subscription, ::println).name}")
            }
            "types" -> said(runBlocking { types.set(sim, rats(args[2]).toSet()) })
            "mask" -> println("taken: " + radio.setTypes(sim.subId, args[2].removePrefix("0x").toLong(16)))
            "forget" -> println("forgotten: " + java.io.File(MEMORY).delete())
            "bands" -> {
                val rat = Rat.valueOf(args[2].uppercase())
                said(runBlocking { if (args[3] == "all") searches.freeBands(sim, rat, known) else searches.lockBands(sim, rat, args[3].split(',').map { it.trim().toInt() }, known) })
                println("the radio holds: " + runCatching { radio.searches(sim.subId).toString() }.getOrElse { "(${it.message})" })
            }
            "channel" -> {
                val rat = Rat.valueOf(args[2].uppercase())
                if (rat == Rat.GSM || rat == Rat.WCDMA) {
                    said(runBlocking { searches.lockOlder(sim, rat, args[3].split(',').map { it.trim().toInt() }, pcs1900 = false, known) })
                    return println("the radio holds: " + runCatching { radio.searches(sim.subId).toString() }.getOrElse { "(${it.message})" })
                }
                val channel = args[3].toInt()
                val band = (if (rat == Rat.LTE) com.efira.app.modem.qc.lteBandForEarfcn(channel) else com.efira.app.modem.qc.nrBandForArfcn(channel.toLong())) ?: error("no band for $channel")
                said(runBlocking { searches.lockChannel(sim, rat, channel, band, pciAsked = false, known) })
                println("the radio holds: " + runCatching { radio.searches(sim.subId).toString() }.getOrElse { "(${it.message})" })
            }
            "free" -> {
                said(runBlocking { searches.freeAll(sim, known) })
                println("the radio holds: " + runCatching { radio.searches(sim.subId).toString() }.getOrElse { "(${it.message})" })
            }
            "network" -> if (args[2] == "auto") radio.chooseAutomatically(sim.subId) else println("registered: " + radio.chooseNetwork(sim.subId, args[2]))
            "endc" -> println("answer: " + radio.setDualConnectivity(sim.subId, args[2] == "on"))
            "restart" -> println(runBlocking { restart.modem(sim) }?.toString() ?: "the modem was restarted")
            "ask" -> println("the radio said: " + radio.search(sim.subId, if (args[3] == "all") emptyList() else listOf(Search(Rat.valueOf(args[2].uppercase()), args[3].split(',').map { it.trim().toInt() }))))
            "calls" -> for (kind in com.efira.app.modem.SimControl.CallKind.entries) {
                val stub = "com.android.internal.telephony.ITelephony"
                val asked = runCatching { Hidden.number(stub, kind.asked) }.getOrNull()
                val set = runCatching { Hidden.number(stub, kind.set) }.getOrNull()
                val answer = asked?.let { Direct.shell("service call phone $it i32 ${sim.subId}", 10_000).trim() }
                val words = answer?.let(com.efira.app.modem.SimControl::parcelWords)
                val said = when {
                    asked == null -> "this Android has no such call"
                    words == null -> "no answer ($answer)"
                    words.firstOrNull() != 0 -> "refused: " + (com.efira.app.modem.SimControl.exceptionMessage(words) ?: "exception ${words.firstOrNull()}")
                    else -> if (words.getOrNull(1) != 0) "on" else "off"
                }
                println("${kind.label}: $said (asked by call $asked, set by call $set)")
            }
            "at" -> println(OemAt(Direct, chip == "MediaTek", ::subscription, ::println).send(slot, args.drop(2).joinToString(" ")))
            else -> println("usage: read | types | mask | bands | channel | free | network | endc | restart | at | forget | ask | calls — see the file's head")
        }
    }
}
