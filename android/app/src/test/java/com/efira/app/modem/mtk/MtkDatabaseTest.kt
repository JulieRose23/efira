package com.efira.app.modem.mtk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * The modem database's name buckets and NVRAM table. Buckets as a Dimensity 8400's database has them for these names
 * (its references to MSG_ID_NVRAM_READ_REQ, MOD_NVRAM … end in these 14 bits; the empty string's is 0x3C3C).
 */
class MtkDatabaseTest {
    @Test
    fun bucketsAreTheDatabases() {
        assertEquals(5687, MtkDatabase.bucket("MSG_ID_NVRAM_READ_REQ"))
        assertEquals(12783, MtkDatabase.bucket("MSG_ID_NVRAM_READ_CNF"))
        assertEquals(13026, MtkDatabase.bucket("MOD_NVRAM"))
        assertEquals(6357, MtkDatabase.bucket("PS_NVRAM_SAP"))
        assertEquals(9620, MtkDatabase.bucket("dhl_command_type"))
        assertEquals(15420, MtkDatabase.bucket(""))
        assertEquals(5135, MtkDatabase.bucket("kal_uint8"))
        assertEquals(1576, MtkDatabase.bucket("DHL_CMD_INJECT_ILM"))
        assertEquals(15459, MtkDatabase.bucket("abcdefgh"))
    }

    private class Writer {
        val out = ByteArrayOutputStream()
        fun u8(v: Int) = apply { out.write(v) }
        fun u16(v: Int) = apply { u8(v and 0xFF); u8(v ushr 8 and 0xFF) }
        fun u32(v: Int) = apply { u16(v and 0xFFFF); u16(v ushr 16) }
        fun str(s: String) = apply { u32(s.length + 1); out.write(s.toByteArray()); u8(0) }
    }

    /** One LID as the table has it: the classmark, with byte 6's A5/1 bit described. */
    private fun table(described: Boolean): ByteArray {
        val w = Writer().u32(2)
        for ((name, lid) in listOf("NVRAM_EF_CLASSMARK_RACAP_LID" to 0xEF1D, "NVRAM_EF_UL1_HSPA_CATEGORY_LID" to 0xE504)) {
            w.str(name).u32(lid).u32(if (lid == 0xEF1D) 2 else 1).u16(3).u8(1).u8(0).u8(1).str(name).str(name.lowercase().removeSuffix("_lid") + "_struct")
            if (!described) continue
            if (lid == 0xEF1D) {
                w.u32(1).u32(6).u32(2)
                w.u8(3).u8(0).str("spare").str("").u32(0)
                w.u8(1).u8(3).str("a51").str("A5/1, 0 = supported").u32(2).u32(0).str("supported").u32(1).str("not supported")
            } else {
                w.u32(0)
            }
        }
        return w.out.toByteArray()
    }

    @Test
    fun nvramTableWithDescriptions() {
        val lids = MtkDatabase.nvramTable(table(described = true))
        assertEquals(2, lids.size)
        val classmark = lids[0]
        assertEquals("NVRAM_EF_CLASSMARK_RACAP_LID", classmark.name)
        assertEquals(0xEF1D, classmark.number)
        assertEquals(2, classmark.records)
        assertEquals("nvram_ef_classmark_racap_struct", classmark.struct)
        assertTrue(classmark.guarded)
        val a51 = classmark.bits.single().fields[1]
        assertEquals("a51", a51.name)
        assertEquals(3, a51.position)
        val record = ByteArray(23).also { it[6] = 0b1000 }
        val field = MtkDatabase(lids, null).fields(classmark, record).first { it.name == "a51" }
        assertEquals("1", field.value)
        assertEquals("not supported", field.label)
    }

    @Test
    fun olderTableWithoutDescriptions() {
        val lids = MtkDatabase.nvramTable(table(described = false))
        assertEquals(listOf(0xEF1D, 0xE504), lids.map { it.number })
        assertFalse(lids.any { it.bits.isNotEmpty() })
    }

    /** A read request's struct as a Dimensity 800U's database has it: seven members, the LID a u16 at 6. */
    @Test
    fun structMembers() {
        val value = (
            "000c000000020000000000000000000000100100000001000000000000000f942100fd849600000000001001000000010000" +
                "00010000000f94210011ef4700000000001002000000020000000200000080683700c1e93600000000001001000000010000" +
                "00040000000f942100d0bab400000000001002000000020000000600000063150000f2638600000000001002000000020000" +
                "00080000008068370057fd7700000000001002000000020000000a0000008068370042106a00"
            ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val struct = MtkDatabase.struct(value)
        assertEquals(12, struct.size)
        assertEquals(listOf(0 to 1, 1 to 1, 2 to 2, 4 to 1, 6 to 2, 8 to 2, 10 to 2), struct.members.map { it.offset to it.size })
        val names = listOf("ref_count", "lp_reserved", "msg_len", "access_id", "file_idx", "para", "rec_amount")
        assertEquals(names.map(MtkDatabase::bucket), struct.members.map { it.name and 0x3FFF })
        // Unions and structs with tags are laid out otherwise: refused, not misread.
        assertTrue(runCatching { MtkDatabase.struct(value.copyOf().also { it[0] = 4 }) }.isFailure)
        assertTrue(runCatching { MtkDatabase.struct(value.copyOf(100)) }.isFailure)
    }
}
