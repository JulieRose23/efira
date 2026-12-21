package com.efira.app.modem.sec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UeCapMappingTest {
    @Test
    fun plmnCodecMatchesPixel9Entries() {
        assertEquals(0x62F210, UeCapMapping.encodePlmn("262", "01"))
        assertEquals(0x62F220, UeCapMapping.encodePlmn("262", "02"))
        assertEquals(0x130061, UeCapMapping.encodePlmn("310", "160"))
        assertEquals(0x02F601, UeCapMapping.encodePlmn("206", "10"))
        assertEquals(0x03F2FF, UeCapMapping.encodePlmn("302", "*"))
        assertEquals(0x99F999, UeCapMapping.encodePlmn("999", "99"))
        assertNull(UeCapMapping.encodePlmn("26", "02"))
        assertNull(UeCapMapping.encodePlmn("262", "2"))

        assertEquals("262-01", UeCapMapping.decodePlmn(0x62F210))
        assertEquals("262-02", UeCapMapping.decodePlmn(0x62F220))
        assertEquals("310-160", UeCapMapping.decodePlmn(0x130061))
        assertEquals("206-10", UeCapMapping.decodePlmn(0x02F601))
        assertEquals("302-*", UeCapMapping.decodePlmn(0x03F2FF))
        assertEquals("999-99", UeCapMapping.decodePlmn(0x99F999))
    }

    @Test
    fun platformStubAndForCarrierRoundTrip() {
        val stub = UeCapMapping.platformForAll()
        assertEquals(24, stub.size)
        val parsed = UeCapMapping.parse(stub)
        assertEquals(listOf(UeCapMapping.Entry(listOf(0x99F999), 66, "TEST_FIELD_NA")), parsed)

        val vf = UeCapMapping.encodePlmn("262", "02")!!
        val patched = UeCapMapping.forCarrier(stub, listOf(vf), 17, "VF_DE")
        val entries = UeCapMapping.parse(patched)
        assertEquals(2, entries.size)
        assertEquals(UeCapMapping.Entry(listOf(vf), 17, "VF_DE"), entries[0])
        assertEquals(UeCapMapping.Entry(listOf(0x99F999), 66, "TEST_FIELD_NA"), entries[1])

        // Re-mapping back to PLATFORM removes the PLMN cleanly.
        val unmapped = UeCapMapping.forCarrier(patched, listOf(vf), 0, "PLATFORM")
        assertEquals(listOf(UeCapMapping.Entry(listOf(0x99F999), 66, "TEST_FIELD_NA")), UeCapMapping.parse(unmapped))
        assertTrue(UeCapMapping.forCarrier(stub, listOf(0x99F999), 0, "PLATFORM").contentEquals(stub))
    }

    @Test
    fun resolveExactWildcardPrecedenceAndEdgeCases() {
        val vfExact = UeCapMapping.encodePlmn("262", "02")!!
        val deWild = UeCapMapping.encodePlmn("262", "*")!!
        val eeWild = UeCapMapping.encodePlmn("248", "*")!!
        val map = UeCapMapping.encode(
            listOf(
                UeCapMapping.Entry(listOf(deWild, eeWild), 60, "EU_COMMON"),
                UeCapMapping.Entry(listOf(vfExact), 17, "VF_DE"),
            ),
        )
        assertEquals("VF_DE", UeCapMapping.resolve(map, listOf("262-02")))
        assertEquals("EU_COMMON", UeCapMapping.resolve(map, listOf("262-01")))
        assertEquals("EU_COMMON", UeCapMapping.resolve(map, listOf("248-03")))
        assertEquals("PLATFORM", UeCapMapping.resolve(map, listOf("310-160")))

        val stub = UeCapMapping.platformForAll()
        assertEquals("PLATFORM", UeCapMapping.resolve(stub, listOf("262-02")))

        assertNull(UeCapMapping.resolve(map, emptyList()))
        assertNull(UeCapMapping.resolve(map, listOf("bad", "26-02", "262-2")))
        assertNull(UeCapMapping.resolve(ByteArray(0), listOf("262-02")))
    }
}
