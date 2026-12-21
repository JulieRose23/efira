package com.efira.app.map

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import org.maplibre.android.MapLibre

/**
 * The map's requests while the phone has no network. MapLibre holds all of them then, with those for the tiles and
 * glyphs made in the app ([FileSiteTiles], [MapGlyphs]), so it is told there always is one, and the rest are held here
 * until it comes: it does not repeat a tile that failed.
 */
internal object MapOnline {
    private val waiting = LinkedHashSet<Held>()

    @Volatile
    private var online = true
    private var started = false

    /** On the main thread, after MapLibre.getInstance and before the map asks for anything. */
    fun start(context: Context) {
        if (started) return
        started = true
        MapLibre.setConnected(true)
        val networks = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        // For the life of the process. Some firmware refuses a callback past its limit: then nothing is held.
        runCatching {
            networks.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = turn(true)
                override fun onLost(network: Network) = turn(false)
            })
            // Without a network the callback says nothing at first.
            if (networks.activeNetwork == null) turn(false)
        }
    }

    internal fun turn(on: Boolean) {
        val ready = synchronized(waiting) {
            online = on
            if (on) waiting.toList().also { waiting.clear() } else emptyList()
        }
        ready.forEach(Held::send)
    }

    private fun answered(url: HttpUrl): Boolean = FileSiteTiles.answers(url) || MapGlyphs.answers(url)

    /** [client]'s calls, those to the network held while there is none. */
    fun held(client: Call.Factory): Call.Factory = Call.Factory { request ->
        client.newCall(request).let { if (answered(request.url)) it else Held(it) }
    }

    private class Held(private val call: Call) : Call by call {
        private lateinit var callback: Callback

        override fun enqueue(responseCallback: Callback) {
            callback = responseCallback
            if (!synchronized(waiting) { !online && waiting.add(this) }) send()
        }

        fun send() = call.enqueue(callback)

        override fun cancel() {
            call.cancel()
            // A cancelled call fails as soon as it is sent.
            if (synchronized(waiting) { waiting.remove(this) }) send()
        }

        override fun clone(): Call = Held(call.clone())
    }
}
