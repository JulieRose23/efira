package com.efira.app.modem.asn1

import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * A phone's place, speed and GNSS time in measurement reports: LPP types in RRC octet strings, and their numbers in
 * degrees, metres and km/h. UPER-encoded from made-up values: 48.1374° N 11.5755° E, 33.8568° S 70.6483° W.
 */
class PlaceValuesTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun report(layer: L3Layer, hex: String) =
        decoder.decode(L3Message(1, 1, 1, layer, true, "UL-DCCH", "Measurement Report", null, null, null, bytes(hex), "UL-DCCH-Message"))!!

    private fun AsnNode.lines() = ReadableTree.of(this).children.map { "${it.name} : ${it.value}" }

    @Test
    fun anLteReportsPlaceReads() {
        val tree = report(L3Layer.LTE_RRC, "082446344a00437820e0d44764a883b410207080cb4427003870530034b5a1c01068121c14c02000")
        assertEquals(
            listOf(
                "latitudeSign : north", "degreesLatitude : 4486730 (48.13739° N)", "degreesLongitude : 539457 (11.57549° E)", "altitudeDirection : height",
                "altitude : 519 (519 m)", "uncertaintySemiMajor : 4 (4.6 m)", "uncertaintySemiMinor : 3 (3.3 m)", "orientationMajorAxis : 45 (45°)",
                "uncertaintyAltitude : 8 (9.8 m)", "confidence : 39 (39 %)",
            ),
            tree.find("ellipsoidPointWithAltitudeAndUncertaintyEllipsoid-r11")!!.lines(),
        )
        assertEquals(listOf("bearing : 270 (270°)", "horizontalSpeed : 83 (83 km/h)"), tree.find("horizontalVelocity-r10")!!.lines())
        assertEquals(
            listOf("bearing : 270 (270°)", "horizontalSpeed : 83 (83 km/h)", "verticalDirection : upward", "verticalSpeed : 1 (1 km/h)"),
            tree.find("verticalVelocity-r15")!!.lines(),
        )
        val time = tree.find("gnss-TOD-msec-r10")!!
        assertEquals("1234567", time.value)
        assertEquals("1234567 (20:34.567 past the hour)", ReadableTree.of(time).value)
    }

    @Test
    fun octetsThatAreNoPlaceStayAsSent() {
        val tree = report(L3Layer.LTE_RRC, "082446344a0013100c04080c0ffffffc")
        assertEquals("010203", tree.find("ellipsoid-Point-r10")!!.value)
        assertEquals("ffffff", ReadableTree.of(tree.find("gnss-TOD-msec-r10")!!).value)
    }

    @Test
    fun anNrReportsPlaceReads() {
        val tree = report(L3Layer.NR_RRC, "008200000420ba11581a5ad0e040d8137126e16f1400124400222d032ff0")
        assertEquals(
            listOf("latitudeSign : south", "degreesLatitude : 3155682 (33.85679° S)", "degreesLongitude : -3292450 (70.64831° W)", "uncertainty : 20 (57.3 m)"),
            tree.find("locationCoordinate-r16")!!.children.single().lines(),
        )
        assertEquals(listOf("bearing : 90 (90°)", "horizontalSpeed : 50 (50 km/h)", "uncertaintySpeed : 255 (not specified)"), tree.find("velocityEstimate-r16")!!.children.single().lines())
        assertEquals("1234567", tree.find("gnss-TOD-msec-r16")!!.value)
        // A type that is one value, not fields.
        assertEquals("'10001'B (a-gnss, sensor)", ReadableTree.of(tree.find("locationSource-r16")!!).value)
    }

    @Test
    fun aHighAccuracyPlaceHasItsOwnSteps() {
        val place = report(L3Layer.NR_RRC, "0082000004208a104074006623b256fc41da0b30a052d440").find("locationCoordinate-r16")!!.children.single()
        assertEquals(
            listOf(
                "degreesLatitude-r15 : 1148603103 (48.13739996° N)", "degreesLongitude-r15 : 138101094 (11.57549998° E)", "uncertaintySemiMajor-r15 : 20 (0.15 m)",
                "uncertaintySemiMinor-r15 : 10 (0.07 m)", "orientationMajorAxis-r15 : 90 (90°)", "confidence-r15 : 68 (68 %)",
            ),
            place.lines(),
        )
    }

    @Test
    fun aLoggedMeasurementsTimeIsADate() {
        fun shown(value: String) = ReadableTree.of(AsnNode("absoluteTimeInfo-r10", value, emptyList())).value
        assertEquals("2026-06-09 16:47:40", shown("260609164740 (48 bits)"))
        // Zeroed in an anonymous copy; digits past nine.
        assertEquals("000000000000 (48 bits)", shown("000000000000 (48 bits)"))
        assertEquals("26060916474a (48 bits)", shown("26060916474a (48 bits)"))
    }

    @Test
    fun theWordsAloneSayNothing() {
        // "altitude" and "confidence" outside a place, and a place's field without its latitude.
        val other = AsnNode("other", null, listOf(AsnNode("altitude", "519", emptyList()), AsnNode("confidence", "39", emptyList())))
        assertNull(PlaceValues.of(other))
        assertEquals(listOf("altitude : 519", "confidence : 39"), other.lines())
        assertNotNull(PlaceValues.fix("gnss-TOD-msec", "0"))
        assertNull(PlaceValues.fix("gnss-TOD-unc", "0"))
    }
}
