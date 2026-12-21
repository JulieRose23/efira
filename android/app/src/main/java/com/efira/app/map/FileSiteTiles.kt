package com.efira.app.map

import com.efira.app.core.CellFiles
import com.efira.app.core.CellTable
import com.efira.app.core.CellTech
import com.efira.app.core.FileSite
import com.efira.app.core.LongTable
import com.efira.app.core.SiteNetwork
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh

/**
 * The sites of the enabled cell files as the map draws them, tile by tile as it asks: handed over whole, a country's
 * 166 000 sites took the map library 3 GB while it cut them up. A mark is a mast: all sites of one network there
 * ([Masts]). In a mark's feature ([tile]), `f` is the file's index in the list of files, `s` the index of the mast's first
 * site in its file, `i` the name of its image ([FileSites.image]), `o` its place in a row ([InRow.code]). The names are
 * tiles of their own ([names]): `o` again, `n`, the name in short, `m`, those of the mast's other sites, a line each, `c`,
 * whose it is ([FileSites.owner]), `p`, how far it gives way to others, and from [WHOLE_NAMES_FROM] `l` and `w`, the whole
 * ones if they are longer ([SiteLabels]). So are the petals, where the antennas look ([petals]): `c`, whose each is, `s` on those that
 * lie within a longer one.
 */
class FileSiteLayer private constructor(
    /** The same for the same files, technologies and networks. */
    val key: String,
    private val parts: List<Part>,
    all: FileSiteLayer?,
) {
    /**
     * The layer with the hidden networks too, itself if there are none. The map takes the names from it and leaves the
     * hidden ones out itself: so the names that stay are not laid out anew, and none of them moves.
     */
    val all: FileSiteLayer = all ?: this

    /** A network's mark, [hollow] for masts with only 2G and 3G, [pale] for those whose place is approximate. */
    class Mark(val network: SiteNetwork, val hollow: Boolean, val pale: Boolean)

    /** The marks drawn, by the names of their images. */
    val marks: Map<String, Mark>

    /** The networks of the masts, those with the most first; one for each [FileSites.owner]. */
    val networks: List<SiteNetwork>

    /**
     * A file's masts, each at the number of its first site: where they are on the map's square, in 2^-[WORLD_BITS] of it,
     * the zoom each appears from, and its place in a row. The other sites have [NEVER] for the zoom.
     */
    private class Part(val file: Int, val table: CellTable, private val techs: Int, hidden: Set<String>) {
        private val left = BooleanArray(table.networks.size) { table.networks[it].key in hidden }
        val xs = IntArray(table.siteCount) { onSquare((table.lon(it) + 180) / 360) }
        val ys = IntArray(table.siteCount) { onSquare(southward(table.lat(it))) }
        val from = ByteArray(table.siteCount) { if (table.mast(it) == it && shown(it)) 0 else NEVER }
        val inRow = ByteArray(table.siteCount)

        /** Image names by network, each for a full and for a hollow mark, and for both pale. */
        private val images = Array(table.networks.size * 4) { FileSites.image(table.networks[it / 4], hollow = it and 1 != 0, pale = it and 2 != 0) }

        fun image(mast: Int): String = images[table.networkId(mast) * 4 + (if (hollow(mast)) 1 else 0) + if (pale(mast)) 2 else 0]

        fun sectors(mast: Int): List<Sectors.Sector> = Sectors.ofMast(table, mast, techs)

        fun hollow(mast: Int): Boolean = table.mastTechs(mast) and CellTech.LEGACY.inv() == 0
        fun pale(mast: Int): Boolean = table.accuracy(mast) >= FileSite.ROUGH_M

        private fun shown(mast: Int): Boolean {
            if (left[table.networkId(mast)]) return false
            var any = false
            forEachOn(mast) { if (table.techs(it) and techs != 0) any = true }
            return any
        }

        /** The names of the mast's sites that are shown, and how many cells they have. */
        fun names(mast: Int): Pair<List<String>, Int> {
            val title = table.network(mast).title
            val names = ArrayList<String>(2)
            var cells = 0
            forEachOn(mast) { site ->
                if (table.techs(site) and techs == 0) return@forEachOn
                SiteLabels.plain(table.name(site), title).let { if (table.accuracy(site) >= FileSite.ROUGH_M) "~$it" else it }.let { if (it !in names) names += it }
                cells += table.firstCell(site + 1) - table.firstCell(site)
            }
            return names to cells
        }

        private inline fun forEachOn(mast: Int, visit: (Int) -> Unit) {
            var site = mast
            while (site >= 0) {
                visit(site)
                site = table.nextOnMast(site)
            }
        }

        private fun onSquare(share: Double): Int = (share * (1 shl WORLD_BITS)).toInt().coerceIn(0, (1 shl WORLD_BITS) - 1)

        /** Web Mercator: 0 at 85° north, 1 at 85° south. */
        private fun southward(lat: Double): Double {
            val sine = sin(Math.toRadians(lat))
            return 0.5 - ln((1 + sine) / (1 - sine)) / (4 * Math.PI)
        }
    }

    init {
        lineUp()
        var count = 0
        val found = HashMap<String, Mark>()
        val sizes = HashMap<String, Int>()
        val owners = HashMap<String, SiteNetwork>()
        for (part in parts) {
            val masts = IntArray(part.table.networks.size)
            for (mast in part.from.indices) if (part.from[mast] != NEVER) masts[part.table.networkId(mast)]++
            part.table.networks.forEachIndexed { index, network ->
                if (masts[index] == 0) return@forEachIndexed
                val owner = FileSites.owner(network)
                owners.getOrPut(owner) { network }
                sizes[owner] = (sizes[owner] ?: 0) + masts[index]
            }
        }
        networks = sizes.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { owners.getValue(it.key) }
        for (part in parts) for (mast in part.from.indices) {
            if (part.from[mast] == NEVER) continue
            count++
            val image = part.image(mast)
            if (image !in found) found[image] = Mark(part.table.network(mast), part.hollow(mast), part.pale(mast))
        }
        marks = found
        if (count > MOST_WHOLE) thinOut()
    }

    /** Where the map draws [site]: its place ([InRow.code] for that in a row); null if the layer does not have it. */
    internal fun spot(site: FileSite): Spot? {
        val part = parts.firstOrNull { it.table === site.table } ?: return null
        val mast = site.mast.index
        val north = Math.PI * (1 - 2.0 * part.ys[mast] / (1 shl WORLD_BITS))
        return Spot(Math.toDegrees(atan(sinh(north))), 360.0 * part.xs[mast] / (1 shl WORLD_BITS) - 180, part.inRow[mast].toInt())
    }

    internal class Spot(val lat: Double, val lon: Double, val inRow: Int)

    /** The marks in a tile as a vector tile (Mapbox Vector Tile 2.1); null if there are none. */
    fun tile(zoom: Int, x: Int, y: Int): ByteArray? = tile(zoom, x, y, listOf("f", "s", "i", "o")) { part, mast ->
        value(part.file)
        value(mast)
        value(part.image(mast))
        value(part.inRow[mast].toInt())
    }

    /** The names in a tile, from zoom [NAMES_FROM]; null if there are none. */
    fun names(zoom: Int, x: Int, y: Int): ByteArray? = if (zoom < NAMES_FROM) null else tile(zoom, x, y, listOf("o", "p", "c", "n", "m", "l", "w")) { part, mast ->
        val (names, cells) = part.names(mast)
        val short = SiteLabels.short(names)
        // Of several names the first stands out; one name's lines are all the same.
        fun first(text: String) = if (names.size > 1) text.substringBefore('\n') else text
        fun rest(text: String) = if (names.size > 1) text.substringAfter('\n', "") else ""
        value(part.inRow[mast].toInt())
        // Larger sites keep their names where there is no room for all.
        value(MOST_CELLS - cells.coerceAtMost(MOST_CELLS))
        value(FileSites.owner(part.table.network(mast)))
        value(first(short))
        value(rest(short))
        if (zoom == MAX_ZOOM) SiteLabels.whole(names).let { whole ->
            if (whole != short) {
                value(first(whole))
                value(rest(whole))
            }
        }
    }

    /**
     * The petals in a tile, from zoom [PETALS_FROM]; null if there are none. Those of masts just outside reach into it. At
     * one direction the longest are drawn first, the shorter over them; from afar the longest alone.
     */
    fun petals(zoom: Int, x: Int, y: Int): ByteArray? {
        if (zoom !in PETALS_FROM..MAX_ZOOM) return null
        val shift = WORLD_BITS - zoom
        val tile = SiteTile(NAME, EXTENT_BITS, listOf("c", "s"))
        val north = Math.PI * (1 - 2 * (y + 0.5) / (1 shl zoom))
        val metre = (1 shl WORLD_BITS) / (EQUATOR_M * cos(atan(sinh(north))))
        val reach = (Sectors.Reach.entries[0].metres * metre).toInt() + 1
        val west = x.toLong() shl shift
        val top = y.toLong() shl shift
        val wide = 1L shl shift
        val unit = (1 shl (shift - EXTENT_BITS)).toDouble()
        for (part in parts) {
            val xs = part.xs
            val ys = part.ys
            for (mast in xs.indices) {
                if (xs[mast] < west - reach || xs[mast] >= west + wide + reach || ys[mast] < top - reach || ys[mast] >= top + wide + reach || part.from[mast] > zoom) continue
                val owner = FileSites.owner(part.table.network(mast))
                for (sector in part.sectors(mast)) for (each in if (zoom < MAX_ZOOM) sector.reaches.take(1) else sector.reaches) {
                    tile.beginRing()
                    Sectors.outline(sector.azimuth, each.half, each.metres * metre) { east, south ->
                        tile.corner(((xs[mast] - west + east) / unit).roundToInt(), ((ys[mast] - top + south) / unit).roundToInt())
                    }
                    tile.value(owner)
                    if (each != sector.reaches[0]) tile.value(1)
                    tile.end()
                }
            }
        }
        return tile.bytes()
    }

    private inline fun tile(zoom: Int, x: Int, y: Int, keys: List<String>, write: SiteTile.(Part, Int) -> Unit): ByteArray? {
        if (zoom !in 0..MAX_ZOOM) return null
        val shift = WORLD_BITS - zoom
        val tile = SiteTile(NAME, EXTENT_BITS, keys)
        for (part in parts) {
            val xs = part.xs
            val ys = part.ys
            for (mast in xs.indices) {
                if (xs[mast] shr shift != x || ys[mast] shr shift != y || part.from[mast] > zoom) continue
                val inside = (1 shl shift) - 1
                tile.begin((xs[mast] and inside) shr (shift - EXTENT_BITS), (ys[mast] and inside) shr (shift - EXTENT_BITS))
                tile.write(part, mast)
                tile.end()
            }
        }
        return tile.bytes()
    }

    /**
     * Masts at one place, of several networks or files, would hide each other at any zoom: they stand in a row there, the
     * network with the most masts first. At one place are those whose marks would overlap still at [APART_ZOOM].
     */
    private fun lineUp() {
        val sizes = HashMap<String, Int>()
        // The first mast at a place, as the part and the mast, and the row that place has once there is a second.
        val squares = LongTable()
        val firsts = ArrayList<Pair<Part, Int>>()
        val rows = HashMap<Int, ArrayList<Pair<Part, Int>>>()
        for (part in parts) for (mast in part.from.indices) {
            if (part.from[mast] == NEVER) continue
            sizes.merge(part.table.network(mast).key, 1, Int::plus)
            val column = part.xs[mast] / APART
            val line = part.ys[mast] / APART
            var place = -1
            for (atLine in line - 1..line + 1) for (atColumn in column - 1..column + 1) {
                val near = squares[(atLine.toLong() shl 32) or (atColumn.toLong() and 0xFFFFFFFFL)]
                if (near < 0 || place >= 0) continue
                val (there, first) = firsts[near]
                if (abs(there.xs[first] - part.xs[mast]) < APART && abs(there.ys[first] - part.ys[mast]) < APART) place = near
            }
            if (place < 0) {
                squares[(line.toLong() shl 32) or (column.toLong() and 0xFFFFFFFFL)] = firsts.size
                firsts += part to mast
            } else rows.getOrPut(place) { arrayListOf(firsts[place]) } += part to mast
        }
        val order = compareByDescending<Pair<Part, Int>> { (part, mast) -> sizes[part.table.network(mast).key] }.thenBy { (part, mast) -> part.table.network(mast).key }
        for (row in rows.values) {
            val (there, first) = row[0]
            val x = there.xs[first]
            val y = there.ys[first]
            row.sortWith(order)
            row.forEachIndexed { at, (part, mast) ->
                part.xs[mast] = x
                part.ys[mast] = y
                part.inRow[mast] = InRow.of(at, row.size).code.toByte()
            }
        }
    }

    /**
     * Over [MOST_WHOLE] masts, far-out views leave some out: at every zoom one to a square of [STEP_DP] appears, from
     * [ALL_FROM] all have. The map lays out and places every icon of its tiles, and that far out they overlap anyway.
     * The masts take their turn in an order unrelated to the files', where each network is a block of its own: so every
     * network is left in its proportion.
     */
    private fun thinOut() {
        for (part in parts) for (site in part.from.indices) if (part.from[site] != NEVER) part.from[site] = ALL_FROM
        val count = parts.sumOf { it.from.size }
        val stride = STRIDES.first { count % it != 0 }
        fun inTurn(visit: (Part, Int) -> Unit) {
            var at = 0
            repeat(count) {
                at = ((at.toLong() + stride) % count).toInt()
                var site = at
                for (part in parts) if (site < part.from.size) {
                    visit(part, site)
                    break
                } else site -= part.from.size
            }
        }
        for (zoom in 0 until ALL_FROM) {
            // The world is 512 dp wide at zoom 0.
            val step = (1 shl WORLD_BITS) / ((512 shl zoom) / STEP_DP)
            val taken = LongTable()
            fun square(part: Part, site: Int) = ((part.xs[site] / step).toLong() shl 32) or (part.ys[site] / step).toLong()
            for (part in parts) for (site in part.from.indices) if (part.from[site] < zoom) taken[square(part, site)] = 0
            inTurn { part, site ->
                if (part.from[site] != ALL_FROM) return@inTurn
                val square = square(part, site)
                if (taken[square] >= 0) return@inTurn
                taken[square] = 0
                part.from[site] = zoom.toByte()
            }
        }
    }

    /** A mark's place in a row: [shift] from its middle, in halves of a mark, and at which [end] it is, if at one. */
    internal class InRow private constructor(val shift: Int, val end: End) {
        enum class End { ALONE, LEFT, MIDDLE, RIGHT }

        /** Both as a number from 0, which is a mark alone. */
        val code: Int get() = if (end == End.ALONE) 0 else (shift + MOST) * End.entries.size + end.ordinal

        companion object {
            /** Longer rows have their further marks over the last. */
            private const val MOST = 8

            /** Of [size] marks, the one [at]. */
            fun of(at: Int, size: Int): InRow {
                val row = size.coerceAtMost(MOST)
                val place = at.coerceAtMost(row - 1)
                return InRow(2 * place - (row - 1), if (row == 1) End.ALONE else if (place == 0) End.LEFT else if (place == row - 1) End.RIGHT else End.MIDDLE)
            }

            /** Every place there can be in a row. */
            val ALL: List<InRow> = (2..MOST).flatMap { size -> (0 until size).map { of(it, size) } }.distinctBy { it.code }

            fun ofCode(code: Int): InRow = ALL.firstOrNull { it.code == code } ?: of(0, 1)
        }
    }

    companion object {
        /** The tiles' only layer. */
        const val NAME = "sites"

        /** The last zoom with tiles of its own; closer views enlarge them. A tile's step is 0.3 m then. */
        const val MAX_ZOOM = 14
        private const val EXTENT_BITS = 13
        private const val WORLD_BITS = 30

        /** A mark's width at zoom 17, 5 m in Europe. */
        private const val APART_ZOOM = 17
        private const val APART = (1 shl (WORLD_BITS - APART_ZOOM)) / 512 * 13

        private const val MOST_WHOLE = 20_000
        private const val STEP_DP = 5.0
        private const val ALL_FROM: Byte = 12
        private const val NEVER: Byte = Byte.MAX_VALUE

        /** Primes: one that does not divide the count visits every site once. */
        private val STRIDES = intArrayOf(104_729, 1_299_709, 15_485_863, 7)

        /** Petals are 12 to 24 px long then. */
        const val PETALS_FROM = 13
        private const val EQUATOR_M = 40_075_017.0

        const val NAMES_FROM = 13
        const val WHOLE_NAMES_FROM = 15
        private const val MOST_CELLS = 40

        /**
         * Sites of enabled [files] that have any of [techs], but for the networks [hidden] (by their keys); null if there
         * are none but the hidden. [last]: the layer before, for what stays of it. Call off the main thread.
         */
        fun of(files: List<CellFiles.Entry>, techs: Int, hidden: Set<String> = emptySet(), last: FileSiteLayer? = null): FileSiteLayer? {
            val shown = files.withIndex().filter { (_, entry) -> entry.enabled && (entry.data?.table?.siteCount ?: 0) > 0 }
            fun make(hidden: Set<String>, all: FileSiteLayer?): FileSiteLayer {
                val key = UUID.nameUUIDFromBytes("$techs/${hidden.sorted()}/${shown.joinToString("/") { (index, entry) -> "$index:${entry.data!!.table.serial}" }}".toByteArray()).toString()
                if (last != null && hidden.isEmpty() && last.all.key == key) return last.all
                return FileSiteLayer(key, shown.map { (index, entry) -> Part(index, entry.data!!.table, techs, hidden) }, all)
            }
            val all = make(emptySet(), null)
            val left = hidden.intersect(all.marks.values.map { it.network.key }.toSet())
            return (if (left.isEmpty()) all else make(left, all)).takeIf { it.marks.isNotEmpty() }
        }
    }
}

/** Answers the map's requests for the tiles of [layers] from memory: they never reach the network. */
internal object FileSiteTiles : Interceptor {
    /** A name that never resolves (RFC 2606). */
    private const val HOST = "file-sites.invalid"

    /** The layer on the map, and while it takes the place of another, that one; and whose names are there ([FileSiteLayer.all]). */
    @Volatile
    var layers: List<FileSiteLayer> = emptyList()

    fun template(layer: FileSiteLayer): String = "https://$HOST/${layer.key}/marks/{z}/{x}/{y}"
    fun namesTemplate(layer: FileSiteLayer): String = "https://$HOST/${layer.key}/names/{z}/{x}/{y}"
    fun petalsTemplate(layer: FileSiteLayer): String = "https://$HOST/${layer.key}/petals/{z}/{x}/{y}"

    fun answers(url: HttpUrl): Boolean = url.host == HOST

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!answers(request.url)) return chain.proceed(request)
        val (key, kind, zoom, x, y) = request.url.pathSegments
        val layer = layers.firstOrNull { it.key == key }
        val tile = when (kind) {
            "names" -> layer?.names(zoom.toInt(), x.toInt(), y.toInt())
            "petals" -> layer?.petals(zoom.toInt(), x.toInt(), y.toInt())
            else -> layer?.tile(zoom.toInt(), x.toInt(), y.toInt())
        }
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (tile != null) 200 else 204).message("OK").body((tile ?: ByteArray(0)).toResponseBody()).build()
    }
}

/** Writes a vector tile of one layer of points or rings, each with values for the first of [keys], as many as it has. */
private class SiteTile(private val name: String, private val extentBits: Int, private val keys: List<String>) {
    private val features = ProtoBytes()
    private val values = ProtoBytes()
    private val numbers = LongTable()
    private val texts = HashMap<String, Int>()
    private var valueCount = 0

    private val feature = ProtoBytes()
    private val tags = ProtoBytes()
    private val place = ProtoBytes()
    private var key = 0
    private val corners = ProtoBytes()
    private var cornerCount = 0
    private var lastX = 0
    private var lastY = 0

    fun begin(x: Int, y: Int) {
        tags.clear()
        place.clear()
        key = 0
        cornerCount = 0
        // MoveTo, once; both coordinates are zigzag-coded.
        place.number(9)
        place.number(x shl 1)
        place.number(y shl 1)
    }

    /** A polygon instead of a point: its [corner]s follow, clockwise. */
    fun beginRing() {
        tags.clear()
        corners.clear()
        key = 0
        cornerCount = 0
        lastX = 0
        lastY = 0
    }

    fun corner(x: Int, y: Int) {
        corners.number(zigzag(x - lastX))
        corners.number(zigzag(y - lastY))
        lastX = x
        lastY = y
        // The first is where the line begins: MoveTo, once; the others are its LineTo, their count not known yet.
        if (cornerCount++ == 0) {
            place.clear()
            place.number(9)
            place.append(corners)
            corners.clear()
        }
    }

    private fun zigzag(value: Int): Int = (value shl 1) xor (value shr 31)

    fun value(number: Int) {
        val known = numbers[number.toLong()]
        tag(if (known >= 0) known else newValue { number(5 shl 3); number(number) }.also { numbers[number.toLong()] = it })
    }

    fun value(text: String) = tag(texts.getOrPut(text) { newValue { block(1, text.toByteArray()) } })

    private fun newValue(write: ProtoBytes.() -> Unit): Int {
        values.block(4, ProtoBytes().apply(write))
        return valueCount++
    }

    private fun tag(value: Int) {
        tags.number(key++)
        tags.number(value)
    }

    fun end() {
        val ring = cornerCount > 0
        if (ring) {
            place.number((cornerCount - 1) shl 3 or 2)
            place.append(corners)
            // ClosePath.
            place.number(15)
        }
        feature.clear()
        feature.block(2, tags)
        feature.number(3 shl 3)
        feature.number(if (ring) 3 else 1)
        feature.block(4, place)
        features.block(2, feature)
    }

    fun bytes(): ByteArray? {
        if (valueCount == 0) return null
        val layer = ProtoBytes()
        layer.number(15 shl 3)
        layer.number(2)
        layer.block(1, name.toByteArray())
        layer.append(features)
        for (name in keys) layer.block(3, name.toByteArray())
        layer.append(values)
        layer.number(5 shl 3)
        layer.number(1 shl extentBits)
        return ProtoBytes().apply { block(3, layer) }.toByteArray()
    }
}

/** A growing protobuf message. */
internal class ProtoBytes {
    private var bytes = ByteArray(64)
    private var size = 0

    fun clear() {
        size = 0
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)

    /** A varint: a field's key and wire type, or a value. */
    fun number(value: Int) {
        room(5)
        var left = value
        while (left and 0x7F.inv() != 0) {
            bytes[size++] = (left and 0x7F or 0x80).toByte()
            left = left ushr 7
        }
        bytes[size++] = left.toByte()
    }

    /** A field of bytes. */
    fun block(field: Int, content: ByteArray) = block(field, content, content.size)
    fun block(field: Int, content: ProtoBytes) = block(field, content.bytes, content.size)

    private fun block(field: Int, content: ByteArray, length: Int) {
        number(field shl 3 or 2)
        number(length)
        append(content, length)
    }

    fun append(other: ProtoBytes) = append(other.bytes, other.size)

    private fun append(content: ByteArray, length: Int) {
        room(length)
        content.copyInto(bytes, size, 0, length)
        size += length
    }

    private fun room(more: Int) {
        if (size + more > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + more))
    }
}
