package com.efira.app.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import com.efira.app.core.SiteLook
import com.efira.app.core.SiteNetwork
import kotlin.math.ceil

/** The marks of the cell files' sites on the modem map ([FileSiteLayer]). */
object FileSites {
    /** Half a diamond, in dp: the unit of [com.efira.app.core.SiteShape.corners]; and of the selected site's mark. */
    private const val UNIT = 6.3f
    private const val UNIT_SELECTED = 9.8f

    /** The farthest corner of any shape, in units, and the room for the ring around it, dp. */
    private const val REACH = 1.17f
    private const val RING_ROOM = 1.4f

    /**
     * The map's name for the image of a network's mark: the same whatever look is chosen for it, so a new look is a new
     * image under the old name. [hollow]: a site with only 2G and 3G; [pale]: one whose place is approximate.
     */
    fun image(network: SiteNetwork, hollow: Boolean, pale: Boolean, selected: Boolean = false): String =
        "file-site:" + (if (selected) "sel:" else "") + (if (hollow) "old:" else "") + (if (pale) "pale:" else "") + id(network)

    /** Whose a site's name is, for the map to leave out a network's. */
    fun owner(network: SiteNetwork): String = id(network)

    /** Networks of one name may look different by themselves: a brand's colour is taken in another country. */
    private fun id(network: SiteNetwork): String = "${network.ownLook.shape.key}${network.ownLook.hex}:${network.key}"

    /** A mark in a white ring; [hollow] has a dark centre in a ring of the colour, [pale] lets the map through. */
    fun draw(look: SiteLook, hollow: Boolean, pale: Boolean, selected: Boolean, density: Float): Bitmap {
        val unit = (if (selected) UNIT_SELECTED else UNIT) * density
        val side = ceil(2 * (unit * REACH + RING_ROOM * density)).toInt()
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val middle = side / 2f
        val path = Path()
        val corners = look.shape.corners
        for (at in corners.indices step 2) {
            val x = middle + corners[at] * unit
            val y = middle + corners[at + 1] * unit
            if (at == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        val color = Color.BLACK or look.rgb
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = if (hollow) 0xE60B0F12.toInt() else color }
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeWidth = (if (hollow) 2.6f else 1.6f) * density
            this.color = if (hollow) color else Color.WHITE
        }
        if (pale) fill.alpha = fill.alpha * 2 / 5
        canvas.drawPath(path, fill)
        canvas.drawPath(path, ring)
        return bitmap
    }
}
