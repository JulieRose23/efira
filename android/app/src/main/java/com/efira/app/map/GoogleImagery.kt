package com.efira.app.map

import android.os.Handler
import android.os.Looper
import com.efira.app.BuildConfig
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.maplibre.android.module.http.HttpRequestUtil
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Source and attribution of the map's Google imagery ([googleImagery], GoogleImageryChoice.kt). */
internal interface GoogleImagery {
    /** Whether the base map is offered at all. */
    val available: Boolean

    /** Imagery tile URL templates ({z}/{x}/{y}). */
    fun satellite(): List<String>

    /** Tile URL templates of the labels (roads, places) drawn over it. */
    fun labels(): List<String>

    /** Tile for the base map picker thumbnail (a city view at zoom 13). */
    fun thumbnail(): String

    /** Maximum zoom of the imagery, and with its labels. */
    val maxZoom: Int
    val labelsMaxZoom: Int

    /** Style attribution for the imagery and for its labels (listed under the attribution button). */
    val credit: String
    val labelsCredit: String

    /**
     * True if the attribution must stay visible at all times ([keptCredit]: the name and the copyright line for the
     * view); false: it may collapse into the attribution button like other base maps'.
     */
    val creditKept: Boolean

    /**
     * The always-visible attribution, with the view's copyright line ([viewportCopyright]) once known. "Google Maps" as
     * text, not the logo: the Map Tiles API policies accept the text where space is limited, and the logo's least
     * height (16 dp) is more than a legend row.
     */
    fun keptCredit(copyright: String?): String = listOfNotNull("Google Maps", copyright?.trim()?.takeIf { it.isNotEmpty() }).joinToString(" · ")

    /** The extra header a request to [url] needs, or null. */
    fun header(url: String): Pair<String, String>? = null

    /** True if its requests carry a [header]; MapLibre's tiles then go through [GoogleImageryHeaders]. */
    val signsRequests: Boolean get() = false

    /** The imagery copyright line for the map's view, passed to [done] on the main thread (null: none). */
    fun viewportCopyright(zoom: Int, north: Double, south: Double, east: Double, west: Double, done: (String?) -> Unit) = done(null)
}

/** Adds [GoogleImagery.header] to the imagery's requests from the map (MapLibre) and image loading (Coil). */
internal object GoogleImageryHeaders : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val header = googleImagery.header(request.url.toString()) ?: return chain.proceed(request)
        return chain.proceed(request.newBuilder().header(header.first, header.second).build())
    }

    /**
     * Routes MapLibre's requests through the app's client: with [FileSiteTiles], with this interceptor where the build's
     * imagery needs it and with [OsmTileAgent.own] where the build has its own OSM tile agent. The dispatcher is as in
     * MapLibre's own client (20 requests per host).
     */
    @Volatile
    private var installed = false

    /** Call after MapLibre.getInstance (MapEngine): MapLibre's HTTP layer must be initialised. */
    fun install() {
        if (installed) return
        installed = true
        val dispatcher = Dispatcher().apply { maxRequestsPerHost = 20 }
        val client = OkHttpClient.Builder().dispatcher(dispatcher).addInterceptor(FileSiteTiles).addInterceptor(MapGlyphs)
        if (googleImagery.signsRequests) client.addInterceptor(GoogleImageryHeaders)
        OsmTileAgent.own?.let(client::addInterceptor)
        HttpRequestUtil.setOkHttpClient(MapOnline.held(client.build()))
    }
}

/**
 * Tiles through efira.app/tiles/ (BuildConfig.TILES_BASE): the server fetches them from Google with its own key and
 * caches them; the app never holds a key. Every request carries X-Efira-Tiles: "<signature>,<until>", where until is
 * the start of the day after next (UTC) and the signature is the base64url MD5 of "<until> <secret>" with
 * BuildConfig.TILES_SECRET (local.properties efira.tilesSecret, never in git). A header rather
 * than the URL, so a tile's URL never changes and the map cache keeps it. Builds without the secret don't offer this
 * base map.
 *
 * Google requires its imagery to be credited visibly at all times: "Google" and the copyright line for the visible
 * area, which the server fetches from Google ([viewportCopyright]).
 */
internal object EfiraGoogleImagery : GoogleImagery {
    private const val HEADER = "X-Efira-Tiles"
    private const val DAY_S = 86_400L

    private val base: String get() = BuildConfig.TILES_BASE

    override val available: Boolean get() = BuildConfig.TILES_SECRET.isNotEmpty()

    override fun satellite(): List<String> = listOf(base + "satellite/{z}/{x}/{y}")

    override fun labels(): List<String> = listOf(base + "labels/{z}/{x}/{y}")

    override fun thumbnail(): String = base + "satellite/13/4790/2761"

    override val maxZoom = 20
    override val labelsMaxZoom = 18
    override val credit = "© Google"
    override val labelsCredit = "Labels © Google"
    override val creditKept = true
    override val signsRequests: Boolean get() = available

    override fun header(url: String): Pair<String, String>? = if (available && url.startsWith(base)) HEADER to value() else null

    /** The header value for the day ([nowS], unix seconds), computed once a day. */
    @Volatile
    private var made: Pair<Long, String>? = null

    internal fun value(nowS: Long = System.currentTimeMillis() / 1000, secret: String = BuildConfig.TILES_SECRET): String {
        val until = (nowS / DAY_S + 2) * DAY_S
        made?.let { (at, text) -> if (at == until && secret == BuildConfig.TILES_SECRET) return text }
        val digest = MessageDigest.getInstance("MD5").digest("$until $secret".toByteArray(Charsets.UTF_8))
        val text = Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + ",$until"
        if (secret == BuildConfig.TILES_SECRET) made = until to text
        return text
    }

    private val http by lazy { OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).addInterceptor(GoogleImageryHeaders).build() }
    private val main by lazy { Handler(Looper.getMainLooper()) }

    override fun viewportCopyright(zoom: Int, north: Double, south: Double, east: Double, west: Double, done: (String?) -> Unit) {
        if (!available) return done(null)
        val url = base + "viewport?zoom=$zoom&north=${fmt(north, 85.0)}&south=${fmt(south, 85.0)}&east=${fmt(east, 180.0)}&west=${fmt(west, 180.0)}"
        http.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                main.post { done(null) }
            }

            override fun onResponse(call: Call, response: Response) {
                val text = response.use { answer ->
                    if (!answer.isSuccessful) null
                    else runCatching { JSONObject(answer.body.string()).optString("copyright").trim().ifEmpty { null } }.getOrNull()
                }
                main.post { done(text) }
            }
        })
    }

    /** Two decimals (about 1 km: the line covers a region, and the server caches answers by them), within ±[limit]. */
    private fun fmt(value: Double, limit: Double) = String.format(Locale.US, "%.2f", value.coerceIn(-limit, limit))
}
