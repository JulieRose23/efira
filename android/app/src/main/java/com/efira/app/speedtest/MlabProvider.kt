package com.efira.app.speedtest

import android.content.Context
import com.efira.app.R
import com.efira.app.modem.SearchWords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * M-Lab's servers (measurementlab.net, a research platform that publishes every test as open data): the nearest at the
 * start, or a city from its list ([MlabDirectory]), measured by its multi-stream throughput protocol ([MsakProtocol]).
 */
internal object MlabProvider : SpeedProvider {
    override val kind = ServerKind("mlab", provider = this)
    override val label = R.string.speed_kind_mlab
    override val listError = R.string.speed_mlab_error
    override val savedKey = "mlabServer"
    override val countsLoss = false
    override val note = R.string.speed_mlab_note
    override val consent = R.string.speed_mlab_consent
    override val consentLink = "https://www.measurementlab.net/privacy/"

    /** M-Lab's Acceptable Use Policy: at most 40 tests a day from a person; automated clients 4, at random times. */
    override val testsPerDay = 40
    override val afterLibreSpeed = true
    override val inScripts = false
    override val mostStreams = MsakProtocol.MOST_STREAMS
    override val longestSeconds = MsakProtocol.LONGEST_SECONDS

    override suspend fun servers(context: Context, search: String): List<SpeedServer> = MlabDirectory.servers(context, search)

    override fun protocol(client: OkHttpClient, server: SpeedServer): Protocol = MsakProtocol(client, server)
}

/** A machine Locate gave for a test, with its URLs (each carries an access token valid for a minute). */
internal class MlabTarget(val machine: String, val hostname: String, val city: String?, val country: String?, private val urls: Map<String, String>) {
    /** The site in Locate's machine name: `mlab1-prg05.mlab-oti.…` → `prg05`. */
    val site: String get() = machine.substringBefore('.').substringAfter('-')

    /** A direction's WebSocket URL (as an HTTP URL, `wss` → `https`); null if Locate gave none. */
    fun url(upload: Boolean): HttpUrl? {
        val path = if (upload) MsakProtocol.UPLOAD_PATH else MsakProtocol.DOWNLOAD_PATH
        val ws = urls["wss://$path"] ?: urls["ws://$path"] ?: return null
        return httpUrl(ws)
    }

    /** The machine's root, answered at once with a few bytes (404): its response time is the ping. */
    val root: HttpUrl? get() = url(upload = false)?.newBuilder()?.encodedPath("/")?.query(null)?.build()

    companion object {
        /** `ws(s)://` as `http(s)://`, the form OkHttp parses. */
        internal fun httpUrl(ws: String): HttpUrl? = when {
            ws.startsWith("wss://") -> "https://${ws.removePrefix("wss://")}"
            ws.startsWith("ws://") -> "http://${ws.removePrefix("ws://")}"
            else -> ws
        }.toHttpUrlOrNull()
    }
}

/**
 * M-Lab's Locate service: the machine for a test, nearest to the network asking (or at the sites asked for), with the
 * access token its server checks. Locate limits requests from an IP address (and app) per hour and answers 429 past it.
 */
internal object MlabLocate {
    /** The nearest machines that run the throughput test. */
    val NEAREST: HttpUrl = "https://locate.measurementlab.net/v2/nearest/msak/throughput1".toHttpUrl()

    /** [base] limited to [sites] (Locate's `site` parameter, repeated). */
    fun atSites(base: HttpUrl, sites: List<String>): HttpUrl =
        base.newBuilder().removeAllQueryParameters("site").apply { sites.forEach { addQueryParameter("site", it) } }.build()

    /**
     * Machines from Locate over [client], best first. Locate copies the `client_*` parameters into each URL, so the
     * server records which app measured. Throws [HttpStatus] for an error status (429: limited).
     */
    suspend fun targets(client: OkHttpClient, base: HttpUrl): List<MlabTarget> {
        val agent = SpeedTests.USER_AGENT
        val url = base.newBuilder()
            .setQueryParameter("client_name", agent.substringBefore('/'))
            .setQueryParameter("client_version", agent.substringAfter('/', ""))
            .setQueryParameter("client_library_name", LIBRARY)
            .setQueryParameter("client_library_version", LIBRARY_VERSION)
            .setQueryParameter("client_os", "android")
            .build()
        client.newCall(Request.Builder().url(url).build()).await().use { response ->
            if (!response.isSuccessful) throw HttpStatus(response.code)
            return parse(response.body.string())
        }
    }

    /** Locate's answer: `results`, each with `machine`, `hostname`, `location` and `urls`; empty if none. */
    internal fun parse(text: String): List<MlabTarget> {
        if (text.isBlank()) return emptyList()
        val root = Json.parseToJsonElement(text).jsonObject
        val results = root["results"] as? JsonArray ?: return emptyList()
        return results.mapNotNull { element ->
            val result = element as? JsonObject ?: return@mapNotNull null
            val machine = result.text("machine") ?: return@mapNotNull null
            val hostname = result.text("hostname") ?: return@mapNotNull null
            val location = result["location"] as? JsonObject
            val urls = (result["urls"] as? JsonObject)?.mapNotNull { (key, value) -> runCatching { key to value.jsonPrimitive.content }.getOrNull() }?.toMap().orEmpty()
            MlabTarget(machine, hostname, location?.text("city"), location?.text("country"), urls).takeIf { it.url(false) != null && it.url(true) != null }
        }
    }

    private fun JsonObject.text(name: String): String? = runCatching { this[name]?.jsonPrimitive?.content }.getOrNull()?.ifBlank { null }

    /** How this app's measuring code is named to the server (with the app's own name and version). */
    private const val LIBRARY = "efira-msak"
    private const val LIBRARY_VERSION = "1"
}

/** One of M-Lab's cities (its metro code) and its sites there. */
internal class MlabMetro(val code: String, val city: String, val country: String, val sites: List<String>) {
    /** As a server: the Locate request for a machine of this city. */
    fun server(locale: Locale): SpeedServer =
        SpeedServer("${MlabDirectory.ID_PREFIX}$code", city, MlabProvider.kind, MlabLocate.atSites(MlabLocate.NEAREST, sites), countryName(locale))

    fun countryName(locale: Locale): String = Locale("", country).getDisplayCountry(locale).ifBlank { country }

    fun matches(query: String, locale: Locale): Boolean =
        SearchWords.inAny(query, city, country, code, countryName(locale), *sites.toTypedArray())
}

/**
 * M-Lab's cities that run the throughput test, from Locate's list of registered machines (it costs nothing against the
 * hourly limit): the ones nearest by Locate's order for the current network first, then the rest by name. A pick keeps
 * the Locate request for that city; the test asks it when it starts, for a fresh token.
 */
internal object MlabDirectory {
    /** Server id prefix, followed by the metro code; [NEAREST_ID] is the nearest at the start. */
    const val ID_PREFIX = "mlab:"
    const val NEAREST_ID = "${ID_PREFIX}nearest"

    private val SITES = "https://locate.measurementlab.net/v2/siteinfo/registrations?exp=msak".toHttpUrl()

    /** Its own client: the list comes gzipped (16 KB instead of 330), which the test clients ask not to get. */
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", SpeedTests.USER_AGENT).build()) }
            .build()
    }

    @Volatile
    private var metros: Pair<Long, List<MlabMetro>>? = null

    @Volatile
    private var near: Pair<Long, List<String>>? = null

    /** The nearest at the start first, then the cities matching [search] (all when empty). */
    suspend fun servers(context: Context, search: String): List<SpeedServer> = withContext(Dispatchers.IO) {
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val all = metros()
        val nearby = nearby()
        val ordered = all.sortedWith(compareBy<MlabMetro> { metro -> nearby.indexOf(metro.code).let { if (it < 0) Int.MAX_VALUE else it } }.thenBy { it.city })
        val query = search.trim()
        val found = (if (query.isEmpty()) ordered else ordered.filter { it.matches(query, locale) }).map { it.server(locale) }
        if (query.isEmpty()) listOf(nearest(context)) + found else found
    }

    /** The nearest machine at the start, wherever the phone is then. */
    fun nearest(context: Context): SpeedServer =
        SpeedServer(NEAREST_ID, context.getString(R.string.speed_mlab_nearest), MlabProvider.kind, MlabLocate.NEAREST, context.getString(R.string.speed_mlab_nearest_detail))

    /** The cities, kept for [KEPT_MS]. */
    private suspend fun metros(): List<MlabMetro> {
        val now = System.currentTimeMillis()
        metros?.let { (at, list) -> if (now - at in 0 until KEPT_MS) return list }
        val list = http.newCall(Request.Builder().url(SITES).build()).await().use { response ->
            if (!response.isSuccessful) throw HttpStatus(response.code)
            try {
                parseSites(response.body.string())
            } catch (e: IllegalArgumentException) {
                throw IOException("M-Lab's list: ${e.message}")
            }
        }
        if (list.isEmpty()) throw IOException("M-Lab's list is empty")
        metros = now to list
        return list
    }

    /** Metro codes of the machines Locate finds nearest over the default network, best first; empty if it would not say. */
    private suspend fun nearby(): List<String> {
        val now = System.currentTimeMillis()
        near?.let { (at, codes) -> if (now - at in 0 until KEPT_MS) return codes }
        val codes = try {
            MlabLocate.targets(http, MlabLocate.NEAREST).map { metroOf(it.site) }.distinct()
        } catch (e: IOException) {
            return emptyList()
        } catch (e: IllegalArgumentException) {
            return emptyList()
        }
        near = now to codes
        return codes
    }

    /** The metro of a site: its letters (`prg05` → `prg`). */
    internal fun metroOf(site: String): String = site.takeWhile { it.isLetter() }

    /**
     * Locate's registered machines (hostname → `Health`, `Registration`) as cities: healthy machines that run the
     * throughput test, grouped by `Metro`, sorted by city.
     */
    internal fun parseSites(text: String): List<MlabMetro> {
        val root = Json.parseToJsonElement(text).jsonObject
        val sites = LinkedHashMap<String, Triple<String, String, MutableSet<String>>>()
        for ((_, value) in root) {
            val entry = value as? JsonObject ?: continue
            val health = (entry["Health"] as? JsonObject)?.get("Score")?.let { runCatching { it.jsonPrimitive.doubleOrNull }.getOrNull() } ?: 0.0
            if (health <= 0) continue
            val registration = entry["Registration"] as? JsonObject ?: continue
            val services = registration["Services"] as? JsonObject ?: continue
            if (SERVICE !in services) continue
            fun text(name: String) = runCatching { registration[name]?.jsonPrimitive?.content }.getOrNull()?.ifBlank { null }
            val site = text("Site") ?: continue
            val metro = text("Metro") ?: metroOf(site)
            val city = text("City") ?: continue
            val country = text("CountryCode") ?: continue
            sites.getOrPut(metro) { Triple(city, country, sortedSetOf()) }.third += site
        }
        return sites.map { (metro, info) -> MlabMetro(metro, info.first, info.second, info.third.toList()) }.sortedBy { it.city }
    }

    private const val SERVICE = "msak/throughput1"

    /** The list and the nearest are kept this long, ms. */
    private const val KEPT_MS = 60 * 60_000L
}
