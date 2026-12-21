package com.efira.app.speedtest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * The public LibreSpeed servers as librespeed.org lists them for its page and CLI: address, download, upload and ping
 * paths, and sponsor.
 */
internal object LibreSpeedDirectory {
    const val LIST = "https://librespeed.org/backend-servers/servers.php"

    suspend fun servers(client: OkHttpClient): List<SpeedServer> {
        val body = client.newCall(Request.Builder().url(LIST).build()).read { response ->
            if (!response.isSuccessful) throw IOException("LibreSpeed list: HTTP ${response.code}")
            response.body.string()
        }
        return withContext(Dispatchers.Default) { parseServers(body) }
    }

    /**
     * Keeps only servers usable like any LibreSpeed backend: `garbage.php` and `empty.php` in one folder (at the root
     * or under `backend/`), over https.
     */
    internal fun parseServers(body: String): List<SpeedServer> {
        val items = try {
            Json.parseToJsonElement(body) as? JsonArray
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid LibreSpeed list", e)
        } ?: throw IOException("Invalid LibreSpeed list")

        return items.mapNotNull { item ->
            val entry = item as? JsonObject ?: return@mapNotNull null
            val id = entry.text("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val address = entry.text("server")?.let { if (it.startsWith("//")) "https:$it" else it } ?: return@mapNotNull null
            val root = address.toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return@mapNotNull null
            val download = entry.text("dlURL") ?: return@mapNotNull null
            if (!download.endsWith(GARBAGE)) return@mapNotNull null
            val folder = download.removeSuffix(GARBAGE)
            if (entry.text("ulURL") != folder + EMPTY) return@mapNotNull null
            if (folder.isNotEmpty() && (folder.startsWith("/") || ".." in folder || "?" in folder || "#" in folder)) return@mapNotNull null
            val directory = if (root.encodedPath.endsWith("/")) root else root.newBuilder().encodedPath(root.encodedPath + "/").build()
            val base = directory.resolve(folder)?.newBuilder()?.query(null)?.fragment(null)?.build() ?: return@mapNotNull null
            if (base.host != root.host) return@mapNotNull null
            val sponsor = entry.text("sponsorName")
            val name = entry.text("name")
            // "Amsterdam, Netherlands (Clouvider)": the bracket goes when it only repeats the sponsor, which is shown
            // as the server name.
            val location = name?.let { if (sponsor != null) it.removeSuffix("($sponsor)").trim() else it }?.ifEmpty { null }
            SpeedServer(SpeedServer.LIBRESPEED_PREFIX + id, sponsor ?: name ?: base.host, ServerKind.LIBRESPEED, base, location)
        }.distinctBy { it.id }
    }

    private const val GARBAGE = "garbage.php"
    private const val EMPTY = "empty.php"

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}
