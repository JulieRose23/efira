package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Test

class FieldSearchTest {
    private val lines = listOf(
        "cellAccessRelatedInfo", "  plmn-IdentityList", "    trackingAreaCode : '0110100010010000'B", "    cellIdentity : 201134 / 13",
        "  q-RxLevMin : -65", "  physCellId : 245", "  q-QualMin : 65", "  dl-CarrierFreq : 1300", "  pci-Range : 24",
    )

    private fun found(query: String, max: Int = 100): List<String> {
        val out = ArrayList<String>()
        FieldSearch(query).find(lines.size, { lines[it] }, max) { line, start, end -> out += lines[line].substring(start, end) }
        return out
    }

    @Test
    fun asTypedFirst() {
        assertEquals(listOf("q-RxLevMin"), found("Q-RXLEVMIN"))
        assertEquals(listOf("65", "65"), found("65"))
        // "cell" as typed, so nothing looser.
        assertEquals(listOf("cell", "cell", "Cell"), found("cell"))
        assertEquals(emptyList<String>(), found("  "))
        assertEquals(listOf("65"), found("65", max = 1))
    }

    @Test
    fun separatorsAside() {
        assertEquals(listOf("q-RxLevMin"), found("qrxlevmin"))
        assertEquals(listOf("q-RxLevMin"), found("q rx lev min"))
        assertEquals(listOf("q-RxLevMin : -65"), found("q-RxLevMin -65"))
        assertEquals(emptyList<String>(), found("q-QualMin -65"))
        assertEquals(listOf("q-QualMin : 65"), found("qqualmin 65"))
        assertEquals(listOf("plmn-Identity"), found("plmn identity"))
        assertEquals(emptyList<String>(), found("20 11 34"))
        assertEquals(emptyList<String>(), found("nothing"))
    }

    @Test
    fun shortNamesOfFields() {
        assertEquals(listOf("trackingAreaCode"), found("TAC"))
        // With what is written so itself.
        assertEquals(listOf("physCellId", "pci"), found("pci"))
        assertEquals(listOf("physCellId : 245"), found("pci 245"))
        assertEquals(listOf("cellIdentity"), found("nci"))
        assertEquals(listOf("CarrierFreq : 1300"), found("earfcn 1300"))
    }
}
