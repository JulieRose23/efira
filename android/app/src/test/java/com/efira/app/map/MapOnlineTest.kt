package com.efira.app.map

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MapOnlineTest {
    private val told = LinkedBlockingQueue<String>()
    private val client = MapOnline.held(
        OkHttpClient.Builder().addInterceptor(FileSiteTiles).addInterceptor(
            Interceptor { chain -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(ByteArray(0).toResponseBody()).build() },
        ).build(),
    )

    private fun ask(url: String): Call = client.newCall(Request.Builder().url(url).build()).apply {
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { told += "$url ${e.message}" }
            override fun onResponse(call: Call, response: Response) { told += "$url ${response.code}" }
        })
    }

    private fun next(ms: Long = 3000): String? = told.poll(ms, TimeUnit.MILLISECONDS)

    @After
    fun back() = MapOnline.turn(true)

    @Test
    fun theBaseMapWaitsForANetworkAndOwnTilesDoNot() {
        ask("https://tiles.example/1")
        assertEquals("https://tiles.example/1 200", next())
        MapOnline.turn(false)
        ask("https://tiles.example/2")
        val unwanted = ask("https://tiles.example/3")
        ask("https://file-sites.invalid/none/marks/0/0/0")
        assertEquals("the app's own at once", "https://file-sites.invalid/none/marks/0/0/0 204", next())
        unwanted.cancel()
        assertEquals("https://tiles.example/3 Canceled", next())
        assertEquals("the other still waits", null, next(200))
        MapOnline.turn(true)
        assertEquals("https://tiles.example/2 200", next())
        assertEquals("each once", null, next(200))
    }
}
