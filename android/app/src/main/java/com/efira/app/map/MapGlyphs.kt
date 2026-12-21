package com.efira.app.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import com.efira.app.R
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The app's own font for labels on the map: answers the map's requests for glyphs of [NAME] and [PLAIN], whatever server
 * the base map has its fonts on. Letters the font lacks come from the system's, as in any text of the app.
 *
 * MapLibre draws text from signed distance fields at [SIZE] px: 256 characters a request, in a protobuf.
 */
internal object MapGlyphs : Interceptor {
    /** The number is for the map's disk cache, which keeps glyphs by name: to be raised when they are made otherwise. */
    const val NAME = "Efira Map 600 v1"
    const val PLAIN = "Efira Map 500 v1"

    private const val SIZE = 24

    /** Clear pixels around a glyph, and how far its field reaches from the edge, px: both fixed by MapLibre. */
    private const val BORDER = 3
    private const val REACH = 8f
    private const val EDGE = 0.25f

    /** From a line's top to its baseline, px, as the fonts of map servers have it: MapLibre centres text by it. */
    private const val BASELINE = 26

    /** Glyphs are drawn this much larger, and the distances measured there. */
    private const val FINER = 4

    @Volatile
    private var faces: Map<String, Typeface> = emptyMap()

    fun attach(context: Context) {
        if (faces.isEmpty()) faces = mapOf(NAME to context.resources.getFont(R.font.nunito_sans_600), PLAIN to context.resources.getFont(R.font.nunito_sans_500))
    }

    private fun face(url: HttpUrl) = url.pathSegments.let { path -> path.getOrNull(path.size - 2)?.let { faces[it] } }

    fun answers(url: HttpUrl): Boolean = face(url) != null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.pathSegments
        val face = face(request.url)
        val first = path.lastOrNull()?.substringBefore('-')?.toIntOrNull()
        if (face == null || first == null) return chain.proceed(request)
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(glyphs(path[path.size - 2], face, first).toResponseBody()).build()
    }

    private fun glyphs(name: String, face: Typeface, first: Int): ByteArray {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = face
            textSize = (SIZE * FINER).toFloat()
        }
        val stack = ProtoBytes()
        stack.block(1, name.toByteArray())
        stack.block(2, "$first-${first + 255}".toByteArray())
        for (code in first..first + 255) glyph(paint, code)?.let { stack.block(3, it) }
        return ProtoBytes().apply { block(1, stack) }.toByteArray()
    }

    private fun glyph(paint: Paint, code: Int): ProtoBytes? {
        if (!Character.isDefined(code) || Character.isISOControl(code) || Character.getType(code) == Character.SURROGATE.toInt()) return null
        val text = String(Character.toChars(code))
        if (!paint.hasGlyph(text)) return null
        val advance = (paint.measureText(text) / FINER).roundToInt()
        val ink = Rect().also { paint.getTextBounds(text, 0, text.length, it) }
        val out = ProtoBytes()
        fun field(number: Int, value: Int) {
            out.number(number shl 3)
            out.number(value)
        }
        field(1, code)
        if (ink.isEmpty) {
            for (number in 3..6) field(number, 0)
            field(7, advance)
            return out
        }
        val left = floor(ink.left.toFloat() / FINER).toInt()
        val top = floor(ink.top.toFloat() / FINER).toInt()
        val width = ceil(ink.right.toFloat() / FINER).toInt() - left
        val height = ceil(ink.bottom.toFloat() / FINER).toInt() - top
        val wide = (width + 2 * BORDER) * FINER
        val high = (height + 2 * BORDER) * FINER
        val bitmap = Bitmap.createBitmap(wide, high, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawText(text, ((BORDER - left) * FINER).toFloat(), ((BORDER - top) * FINER).toFloat(), paint)
        val pixels = IntArray(wide * high).also { bitmap.getPixels(it, 0, wide, 0, 0, wide, high) }
        bitmap.recycle()
        out.block(2, field(BooleanArray(pixels.size) { pixels[it] ushr 24 >= 128 }, wide, high))
        field(3, width)
        field(4, height)
        field(5, zigzag(left))
        field(6, zigzag(-top - BASELINE))
        field(7, advance)
        return out
    }

    private fun zigzag(value: Int): Int = (value shl 1) xor (value shr 31)

    /**
     * The distance field of [ink] ([wide] × [high]) at 1/[FINER] of its size: a byte a pixel, 191 at the ink's edge, more
     * inside.
     */
    internal fun field(ink: BooleanArray, wide: Int, high: Int): ByteArray {
        val outside = squares(ink, wide, high, to = true)
        val inside = squares(ink, wide, high, to = false)
        val out = ByteBuffer.allocate(wide / FINER * (high / FINER))
        for (y in 0 until high / FINER) for (x in 0 until wide / FINER) {
            // The middle of the larger pixel is where four small ones meet.
            var away = 0f
            for (down in -1..0) for (right in -1..0) {
                val at = (y * FINER + FINER / 2 + down) * wide + x * FINER + FINER / 2 + right
                away += if (ink[at]) 0.5f - sqrt(inside[at]) else sqrt(outside[at]) - 0.5f
            }
            out.put((255 - 255 * (away / 4 / FINER / REACH + EDGE)).roundToInt().coerceIn(0, 255).toByte())
        }
        return out.array()
    }

    /** Of each pixel, the squared distance to the nearest that is (or is not) ink (Felzenszwalb and Huttenlocher, 2012). */
    private fun squares(ink: BooleanArray, wide: Int, high: Int, to: Boolean): FloatArray {
        val grid = FloatArray(ink.size) { if (ink[it] == to) 0f else FAR }
        val longest = maxOf(wide, high)
        val line = FloatArray(longest)
        val places = IntArray(longest)
        val bounds = FloatArray(longest + 1)
        for (x in 0 until wide) squares(grid, x, wide, high, line, places, bounds)
        for (y in 0 until high) squares(grid, y * wide, 1, wide, line, places, bounds)
        return grid
    }

    /** One row or column of [squares]: the lower envelope of the parabolas standing on its values. */
    private fun squares(grid: FloatArray, start: Int, step: Int, count: Int, line: FloatArray, places: IntArray, bounds: FloatArray) {
        for (at in 0 until count) line[at] = grid[start + at * step]
        var last = 0
        places[0] = 0
        bounds[0] = -FAR
        bounds[1] = FAR
        for (at in 1 until count) {
            var meet: Float
            do {
                val low = places[last]
                meet = (line[at] - line[low] + at * at - low * low) / (2 * (at - low))
            } while (meet <= bounds[last] && --last >= 0)
            last++
            places[last] = at
            bounds[last] = meet
            bounds[last + 1] = FAR
        }
        var at = 0
        for (here in 0 until count) {
            while (bounds[at + 1] < here) at++
            val low = places[at]
            grid[start + here * step] = line[low] + (here - low) * (here - low)
        }
    }

    private const val FAR = 1e10f
}
