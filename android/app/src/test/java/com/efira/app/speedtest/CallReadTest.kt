package com.efira.app.speedtest

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** [read] takes the body off the caller's thread, and cancelling it ends a read that waits on a stalled body. */
class CallReadTest {
    private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
    private val client = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()

    /** Answers each request with [sent] of a [length]-byte body, then holds the connection open. */
    private fun answer(length: Int, sent: String) = thread(isDaemon = true) {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            val input = socket.getInputStream().bufferedReader()
            do {
                val line = input.readLine()
            } while (!line.isNullOrEmpty())
            socket.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Length: $length\r\n\r\n$sent".toByteArray())
                flush()
            }
        }
    }

    private fun request() = Request.Builder().url("http://127.0.0.1:${server.localPort}/").build()

    @After
    fun close() {
        server.close()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    @Test
    fun readsOffTheCallersThread() {
        answer(2, "ok")
        val caller = Executors.newSingleThreadExecutor()
        try {
            runBlocking(caller.asCoroutineDispatcher()) {
                val callerThread = Thread.currentThread()
                val (text, reader) = client.newCall(request()).read { it.body.string() to Thread.currentThread() }
                assertEquals("ok", text)
                assertNotSame(callerThread, reader)
            }
        } finally {
            caller.shutdownNow()
        }
    }

    @Test
    fun cancellingEndsAStalledBody() = runBlocking {
        answer(100_000, "first bytes")
        val started = System.nanoTime()
        val body = withTimeoutOrNull(500) { client.newCall(request()).read { it.body.bytes() } }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertNull(body)
        assertTrue("took $ms ms", ms < 5_000)
    }
}
