package com.efira.app.modem.qc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Radio settings write what a Snapdragon 750G's EFS holds after each change (before/after snapshots) and send the
 * switches its modem trace carries.
 */
class RadioSettingsTest {
    private fun setting(key: String) = RadioSettings.all.first { it.key == key }
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** cap_limit_rf_mimo with the all-band limits [head] (4 bytes as hex), at the item's 44 bytes. */
    private fun mimoItem(head: String) = hex(head + "00".repeat(40))

    @Test
    fun lteCaIsTheItemAndItsSwitch() {
        val ca = setting("lte_ca")
        val path = "/nv/item_files/modem/lte/common/ca_disable"
        assertEquals(listOf(path), ca.files(0))
        assertEquals(RadioChoice.ON, ca.read(mapOf(path to null)))
        assertEquals(RadioChoice.OFF, ca.read(mapOf(path to hex("01"))))
        assertArrayEquals(hex("01"), ca.write(RadioChoice.OFF, mapOf(path to null))[path])
        assertNull(ca.write(RadioChoice.ON, mapOf(path to hex("01")))[path])
        // The switch, byte for byte: NAS 0x00B0, TLV 0x11 = 1.
        assertEquals(NasSwitch(0x00B0, hex("11010001")), ca.live!!(RadioChoice.OFF))
        assertEquals(NasSwitch(0x00B0, hex("11010000")), ca.live!!(RadioChoice.ON))
    }

    @Test
    fun uplink256QamMasksKeepTheirOtherBits() {
        val ul = setting("lte_ul_256qam")
        val (enable, disable) = ul.files(0)
        assertEquals("/nv/item_files/modem/lte/rrc/efs/lte_feature_disable", disable)
        assertEquals("/nv/item_files/modem/lte/rrc/efs/lte_feature_disable_Subscription01", ul.files(1)[1])
        // The phone's own mask before (a bit of byte 12 set) and what it becomes for off.
        val before = hex("0000000000000000000000001000000000000000000000000000000000000000")
        val writtenOff = hex("0000000000007000000000001000000000000800000000000000000000000000")
        val items = mapOf(enable to null, disable to before)
        assertEquals(RadioChoice.DEFAULT, ul.read(items))
        val off = ul.write(RadioChoice.OFF, items)
        assertArrayEquals(writtenOff, off[disable])
        assertEquals(RadioChoice.OFF, ul.read(off))
        val on = ul.write(RadioChoice.ON, off)
        assertArrayEquals(hex("0000000000007000000000000000000000000800000000000000000000000000"), on[enable])
        assertArrayEquals(before, on[disable])
        assertEquals(RadioChoice.ON, ul.read(on))
    }

    @Test
    fun nrUplink256QamIsThreeBytes() {
        val ul = setting("nr_ul_256qam")
        val path = ul.files(0).single()
        assertArrayEquals(hex("010100"), ul.write(RadioChoice.OFF, mapOf(path to null))[path])
        assertArrayEquals(hex("000000"), ul.write(RadioChoice.ON, mapOf(path to null))[path])
        assertNull(ul.write(RadioChoice.DEFAULT, mapOf(path to hex("010100")))[path])
        assertEquals(RadioChoice.OFF, ul.read(mapOf(path to hex("010100"))))
    }

    @Test
    fun nrMimoSharesOneItem() {
        val ul = setting("nr_ul_mimo")
        val dl = setting("nr_dl_mimo")
        val path = ul.files(0).single()
        // No item: both on; requesting that again writes nothing.
        assertEquals(RadioChoice.ON, ul.read(mapOf(path to null)))
        assertEquals(RadioChoice.ON, dl.read(mapOf(path to null)))
        assertNull(ul.write(RadioChoice.ON, mapOf(path to null))[path])
        assertNull(dl.write(RadioChoice.ON, mapOf(path to null))[path])
        // Each limits its own direction and leaves the other's unchanged; the item is written at its 44 bytes.
        val ulOff = ul.write(RadioChoice.OFF, mapOf(path to null))
        assertArrayEquals(mimoItem("01010000"), ulOff[path])
        assertEquals(RadioChoice.OFF, ul.read(ulOff))
        assertEquals(RadioChoice.ON, dl.read(ulOff))
        assertArrayEquals(mimoItem("01000100"), dl.write(RadioChoice.OFF, mapOf(path to null))[path])
        val bothOff = dl.write(RadioChoice.OFF, ulOff)
        assertArrayEquals(mimoItem("01010100"), bothOff[path])
        assertArrayEquals(mimoItem("01000100"), ul.write(RadioChoice.ON, bothOff)[path])
        // An item an earlier version wrote at 4 bytes reads the same and is rewritten at 44.
        assertEquals(RadioChoice.OFF, ul.read(mapOf(path to hex("01010000"))))
        assertArrayEquals(mimoItem("01010100"), dl.write(RadioChoice.OFF, mapOf(path to hex("01010000")))[path])
        // Both on again: the item is removed.
        assertNull(ul.write(RadioChoice.ON, ulOff)[path])
        assertEquals(NasSwitch(0x014B, hex("01010001")), ul.live!!(RadioChoice.OFF))
        assertEquals(NasSwitch(0x014B, hex("01010000")), ul.live!!(RadioChoice.ON))
        assertNull(dl.live)
    }

    @Test
    fun theModemTellsNrCaAndUlMimoItself() {
        val ca = setting("nr_ca").told!!
        val ul = setting("nr_ul_mimo").told!!
        assertEquals(0x0159, ca.get)
        assertEquals(0x014C, ul.get)
        // NR CA reported on, UL MIMO off.
        assertEquals(RadioChoice.ON, ca.read(tlvs("0204000000000010010001")))
        assertEquals(RadioChoice.OFF, ca.read(tlvs("0204000000000010010000")))
        assertEquals(RadioChoice.OFF, ul.read(tlvs("0204000000000010010001")))
        assertEquals(RadioChoice.ON, ul.read(tlvs("0204000000000010010000")))
        // A reply without it reports nothing; nothing else is reported.
        assertNull(ul.read(tlvs("02040000000000")))
        assertEquals(listOf("nr_ca", "nr_ul_mimo"), RadioSettings.all.filter { it.told != null }.map { it.key })
        // Off if either the modem or the item says so.
        assertEquals(RadioChoice.OFF, setting("nr_ul_mimo").shown(RadioChoice.ON, RadioChoice.OFF))
        assertEquals(RadioChoice.OFF, setting("nr_ul_mimo").shown(RadioChoice.OFF, RadioChoice.ON))
        assertEquals(RadioChoice.ON, setting("nr_ul_mimo").shown(RadioChoice.ON, RadioChoice.ON))
        assertEquals(RadioChoice.ON, setting("nr_ul_mimo").shown(RadioChoice.ON, null))
        // The reported state can be sent back.
        assertEquals(emptyList<String>(), RadioSettings.all.filter { it.told != null && it.live == null }.map { it.key })
    }

    @Test
    fun aRefusedSwitchWaitsForTheModemsNextStart() {
        val ul = setting("nr_ul_mimo")
        // As on an SM8550: on refused, the item gone (on), the modem reporting off; on after the restart.
        assertEquals(RadioChoice.ON, ul.waits(RadioChoice.ON, kept = RadioChoice.ON, said = RadioChoice.OFF))
        assertEquals(RadioChoice.ON, ul.shown(RadioChoice.ON, RadioChoice.OFF, waits = RadioChoice.ON))
        // No reply from the modem this time: still waiting.
        assertEquals(RadioChoice.ON, ul.waits(RadioChoice.ON, kept = RadioChoice.ON, said = null))
        // Done: the modem reports it on (after the restart).
        assertNull(ul.waits(RadioChoice.ON, kept = RadioChoice.ON, said = RadioChoice.ON))
        // The items now differ (switched off, then restored): nothing waits, and it reads off as before.
        assertNull(ul.waits(RadioChoice.ON, kept = RadioChoice.OFF, said = RadioChoice.OFF))
        assertNull(ul.waits(null, kept = RadioChoice.ON, said = RadioChoice.OFF))
        assertEquals(RadioChoice.OFF, ul.shown(RadioChoice.ON, RadioChoice.OFF, waits = null))
    }

    @Test
    fun whatWaitsIsKeptForThisStartOfThePhone() {
        val files = listOf("/nv/item_files/modem/nr5g/RRC/cap_limit_rf_mimo")
        val json = RadioWaiting(7, mapOf("nr_ul_mimo" to RadioWaiting.Entry(RadioChoice.ON, files))).toJson()
        val back = RadioWaiting.fromJson(json, 7)
        assertEquals(setOf("nr_ul_mimo"), back.settings.keys)
        assertEquals(RadioChoice.ON, back.settings.getValue("nr_ul_mimo").choice)
        assertEquals(files, back.settings.getValue("nr_ul_mimo").files)
        // The phone rebooted, so the modem restarted too.
        assertEquals(emptyMap<String, RadioWaiting.Entry>(), RadioWaiting.fromJson(json, 8).settings)
        assertEquals(emptyMap<String, RadioWaiting.Entry>(), RadioWaiting.fromJson(null, 7).settings)
        assertEquals(emptyMap<String, RadioWaiting.Entry>(), RadioWaiting.fromJson("not json", 7).settings)
    }

    @Test
    fun theSecondSimHasItsOwnCopies() {
        // Every item but ca_disable has a copy per SIM, as the LTE RRC, ML1 and NR RRC items of an X52 come in pairs.
        for (setting in RadioSettings.all) {
            val shared = setting.key == "lte_ca"
            assertEquals(setting.key, if (shared) setting.files(0) else setting.files(0).map { it + "_Subscription01" }, setting.files(1))
        }
        assertEquals(listOf("/nv/item_files/modem/lte/ML1/rx_select_Subscription01"), setting("lte_rx").files(1))
        // Read and written under the second SIM's paths.
        val ca = setting("nr_ca")
        val path = ca.files(1).single()
        assertEquals("/nv/item_files/modem/nr5g/RRC/cap_nrca_downgrade_1cc_Subscription01", path)
        assertArrayEquals(hex("01"), ca.write(RadioChoice.OFF, mapOf(path to null))[path])
        assertEquals(RadioChoice.OFF, ca.read(mapOf(path to hex("01"))))
        val dl = setting("nr_dl_256qam")
        val dlPath = dl.files(1).single()
        assertArrayEquals(hex("000000"), dl.write(RadioChoice.OFF, mapOf(dlPath to null))[dlPath])
        assertEquals(RadioChoice.ON, dl.read(mapOf(dlPath to hex("010100"))))
        // The second SIM's reported states and waiting entries are kept under their own keys.
        assertEquals("nr_ca", RadioControl.slotKey("nr_ca", 0))
        assertEquals("nr_ca@sim2", RadioControl.slotKey("nr_ca", 1))
        val told = mapOf("nr_ca" to RadioChoice.ON, RadioControl.slotKey("nr_ca", 1) to RadioChoice.OFF)
        assertEquals(told, RadioBackup.fromJson(RadioBackup(emptyMap(), told).toJson()).told)
    }

    @Test
    fun theBackupRoundTrips() {
        val backup = RadioBackup(mapOf("/a" to RadioBackup.Saved(null, true), "/b" to RadioBackup.Saved(hex("0102"), false)))
        val back = RadioBackup.fromJson(backup.toJson())
        assertNull(back.items.getValue("/a").content)
        assertArrayEquals(hex("0102"), back.items.getValue("/b").content)
        assertEquals(false, back.items.getValue("/b").item)
        assertEquals(emptyMap<String, RadioChoice>(), back.told)
        // With the reported state alone: no item was written.
        val told = mapOf("nr_ca" to RadioChoice.ON, "nr_ul_mimo" to RadioChoice.OFF)
        val both = RadioBackup.fromJson(RadioBackup(backup.items, told).toJson())
        assertEquals(told, both.told)
        assertEquals(setOf("/a", "/b"), both.items.keys)
        assertEquals(false, RadioBackup.fromJson(RadioBackup(emptyMap(), told).toJson()).empty)
        assertEquals(true, RadioBackup.fromJson("{}").empty)
    }

    private fun switch(key: String) = RadioSettings.switches.first { it.key == key }

    /** TLVs of a NAS reply from a Snapdragon 750G's modem, without the frame header. */
    private fun tlvs(hex: String): Map<Int, ByteArray> = QmiReply.parse(hexToBytes("020100" + "0000" + "%02x00".format(hex.length / 2) + hex)).values

    @Test
    fun theModemKeptSwitchesReadWhatTheModemTells() {
        // EN-DC on (0x00E8), Voice over NR off (0x010C), EN-DC on the other SIM off (0x0119).
        assertEquals(true, switch("endc").read(tlvs("020400000000001001000111010000")))
        assertEquals(false, switch("endc").read(tlvs("020400000000001001000011010000")))
        assertEquals(false, switch("vonr").read(tlvs("0204000000000010040000000000")))
        assertEquals(true, switch("vonr").read(tlvs("0204000000000010040001000000")))
        assertEquals(false, switch("endc_other_sim").read(tlvs("0204000000000010010000")))
        // That modem's system selection preference lacks NR-DC: the setting is unavailable.
        assertEquals(null, switch("nr_dc").read(tlvs("0204000000000010010000" + "2b040000000000")))
        assertEquals(true, switch("nr_dc").read(tlvs("02040000000000" + "2f040001000000")))
    }

    @Test
    fun theDsdaPairIsOneRequestWithBothValues() {
        // Reported by 0x0139: TLV 0x10 EN-DC, 0x11 NR-DC, read as non-zero = suppressed (unconfirmed); unsupported: neither.
        assertEquals(true, switch("endc_dsda").read(tlvs("02040000000000" + "10010000" + "11010001")))
        assertEquals(false, switch("nrdc_dsda").read(tlvs("02040000000000" + "10010000" + "11010001")))
        assertEquals(null, switch("endc_dsda").read(tlvs("02040001004700")))
        // The request, byte for byte: 0x0138, 0x10 and 0x11 1 for off, 0x12 and 0x13 1.
        fun sent(request: NasSwitch) = "%04x:".format(request.message) + request.hex
        assertEquals("0138:10010001" + "11010000" + "12010001" + "13010001", sent(switch("endc_dsda").set(false)))
        // Switching one keeps the other as the modem reported it.
        assertEquals("0138:10010000" + "11010001" + "12010001" + "13010001", sent(switch("endc_dsda").setWith!!(true, mapOf("nrdc_dsda" to false))))
        assertEquals("0138:10010001" + "11010001" + "12010001" + "13010001", sent(switch("nrdc_dsda").setWith!!(false, mapOf("endc_dsda" to false))))
    }

    @Test
    fun theModemKeptSwitchesSendTheirBytes() {
        fun sent(key: String, on: Boolean) = switch(key).set(on).let { "%04x:".format(it.message) + it.hex }
        assertEquals("00e7:01010001" + "10010001", sent("endc", true))
        assertEquals("00e7:01010000" + "10010001", sent("endc", false))
        assertEquals("0118:01010001", sent("endc_other_sim", true))
        assertEquals("0118:370400" + "01000000", sent("nr_dc", true))
        assertEquals("010b:010400" + "00000000", sent("vonr", false))
        // Each has its place in a group and a key distinct from the NV settings'.
        assertEquals(listOf(RadioGroup.NSA, RadioGroup.NSA, RadioGroup.NSA, RadioGroup.NR, RadioGroup.NR, RadioGroup.NR), RadioSettings.switches.map { it.group })
        assertEquals(RadioSettings.switches.size + RadioSettings.all.size, (RadioSettings.switches.map { it.key } + RadioSettings.all.map { it.key }).toSet().size)
        assertEquals(RadioGroup.LTE, RadioSettings.all.first { it.key == "lte_ca" }.group)
        assertEquals(RadioGroup.NR, RadioSettings.all.first { it.key == "nr_ul_mimo" }.group)
    }

    @Test
    fun theCombosFilterIsTypedFreelyAndSentAsTheModemKeepsIt() {
        // An example, and the text a Snapdragon 750G's modem stored and reported back.
        assertEquals("7C4C-3C4-1A4-mAll;", CaFilter.toModem("7c4c 3c4 1a4"))
        assertEquals("3A4A-1A4-mAll;", CaFilter.toModem(" 3a4a  1a4 ;"))
        assertEquals("3A4A-1A4-mAll;7A4A-0;41C4-m3;", CaFilter.toModem("3a4a 1a4; 7a4a 0\n41c4 m3"))
        assertEquals("3A4A-1A4-mAll;", CaFilter.toModem("3A4A-1A4-mAll;"))
        assertEquals("3a4a 1a4; 7a4a 0", CaFilter.toText("3A4A-1A4-mAll;7A4A-0;"))
        assertEquals("3A4A-1A4-mAll;7A4A-0;", CaFilter.toModem(CaFilter.toText("3A4A-1A4-mAll;7A4A-0;")))
        assertEquals("", CaFilter.toModem("  ;"))
        // Not combinations: a band without its class, a word.
        assertNull(CaFilter.toModem("3 1a4"))
        assertNull(CaFilter.toModem("b3 b7"))
    }

    @Test
    fun uplinkCaAndDownlink256QamAreOneLteCategory() {
        fun sent(uplinkCa: Boolean, dl256: Boolean) = RadioSettings.lteCategory(uplinkCa, dl256).let { "%04x:".format(it.message) + it.hex }
        // 9 with neither, 10 with UL CA, 11 with DL 256-QAM, 0 for no limit.
        assertEquals("00b0:100400" + "09000000", sent(uplinkCa = false, dl256 = false))
        assertEquals("00b0:100400" + "0a000000", sent(uplinkCa = true, dl256 = false))
        assertEquals("00b0:100400" + "0b000000", sent(uplinkCa = false, dl256 = true))
        assertEquals("00b0:100400" + "00000000", sent(uplinkCa = true, dl256 = true))
        assertEquals(listOf(452, 452, 603), listOf(9, 10, 11).map(RadioSettings::lteCategoryDownlink))
    }

    @Test
    fun aCapabilityIsTakenAwayByItsItemsAndGivenBackWithoutThem() {
        val tt = setting("nr_nsa_ca_tt")
        val (mrdc, nr) = tt.files(0)
        assertEquals("/nv/item_files/modem/nr5g/RRC/cap_control_mrdc_t_plus_t_band_combos", mrdc)
        assertEquals("/nv/item_files/modem/nr5g/RRC/cap_control_nr_t_plus_t_band_combos_Subscription01", tt.files(1)[1])
        assertEquals(listOf(RadioChoice.DEFAULT, RadioChoice.OFF), tt.choices)
        assertEquals(RadioChoice.DEFAULT, tt.read(mapOf(mrdc to null, nr to null)))
        val off = tt.write(RadioChoice.OFF, mapOf(mrdc to null, nr to null))
        assertArrayEquals(hex("000000"), off[mrdc])
        assertArrayEquals(hex("0000"), off[nr])
        assertEquals(RadioChoice.OFF, tt.read(off))
        // One of the two items, or other content: the phone's own, as without them.
        assertEquals(RadioChoice.DEFAULT, tt.read(mapOf(mrdc to hex("000000"), nr to null)))
        assertEquals(RadioChoice.DEFAULT, tt.read(mapOf(mrdc to hex("000001"), nr to hex("0000"))))
        assertEquals(mapOf(mrdc to null, nr to null), tt.write(RadioChoice.DEFAULT, off))
        // An X52 holds cap_dss_control as 01 00 00 00 (default); switched off it keeps 4 bytes and reads off.
        val dss = setting("nr_dss")
        val item = dss.files(0).single()
        assertEquals(RadioChoice.DEFAULT, dss.read(mapOf(item to hex("01000000"))))
        val dssOff = dss.write(RadioChoice.OFF, mapOf(item to hex("01000000")))
        assertArrayEquals(hex("00000000"), dssOff[item])
        assertEquals(RadioChoice.OFF, dss.read(dssOff))
        assertEquals(RadioChoice.OFF, dss.read(mapOf(item to hex("0000"))))
        assertArrayEquals(hex("0000"), dss.write(RadioChoice.OFF, mapOf(item to null))[item])
        assertEquals(RadioChoice.DEFAULT, dss.read(mapOf(item to hex("00"))))
        assertArrayEquals(hex("07"), setting("nr_nsa_ca_tf").write(RadioChoice.OFF, emptyMap<String, ByteArray?>().plus(setting("nr_nsa_ca_tf").files(0).map { it to null })).values.last())
        assertEquals(24, setting("nr_ul_tx_switch_r17").write(RadioChoice.OFF, mapOf(setting("nr_ul_tx_switch_r17").files(0).single() to null)).values.single()!!.size)
        // Every new item-only setting belongs to the NR group.
        assertEquals(12, RadioSettings.all.count { it.check == RadioCheck.UNCHECKED && it.key.startsWith("nr_") && it.live == null && it.told == null } - 1)
    }

    @Test
    fun aSharedItemKeepsTheOtherCapabilitiesFlags() {
        val ul = setting("nr_ul_ca")
        val (two, three, four, fourV2, ff) = ul.files(0)
        val none = ul.files(0).associateWith<String, ByteArray?> { null }
        // No items: downlink CA stays on, uplink goes.
        val fresh = ul.write(RadioChoice.OFF, none)
        assertArrayEquals(hex("00"), fresh[two])
        assertArrayEquals(hex("010101010000"), fresh[three])
        assertArrayEquals(hex("000101"), fresh[four])
        assertArrayEquals(hex("000101000101"), fresh[fourV2])
        assertArrayEquals(hex("0000"), fresh[ff])
        assertEquals(RadioChoice.OFF, ul.read(fresh))
        assertTrue(ul.write(RadioChoice.DEFAULT, fresh).values.all { it == null })
        // The phone has some downlink CA off, and a longer item: both stay so.
        val held = none + mapOf(three to hex("010000000101"), four to hex("01000107"))
        assertEquals(RadioChoice.DEFAULT, ul.read(held))
        val off = ul.contentFor(RadioChoice.OFF, held, before = emptyMap())
        assertArrayEquals(hex("010000000000"), off[three])
        assertArrayEquals(hex("00000107"), off[four])
        assertEquals(RadioChoice.OFF, ul.read(off))
        val back = ul.contentFor(RadioChoice.DEFAULT, off, before = held)
        assertArrayEquals(held[three], back[three])
        assertArrayEquals(held[four], back[four])
        assertNull(back[two])
        // Shipped with uplink CA off: turned on, it gets its flags and the others stay.
        val on = ul.contentFor(RadioChoice.DEFAULT, off, before = off)
        assertArrayEquals(hex("010000000101"), on[three])
        assertArrayEquals(hex("01000107"), on[four])
        assertEquals(RadioChoice.DEFAULT, ul.read(on))
        // The TDD + FDD item is bits: only EN-DC's goes.
        val tf = setting("nr_nsa_ca_tf")
        val (mrdc, bits) = tf.files(0)
        assertArrayEquals(hex("05"), tf.write(RadioChoice.OFF, mapOf(mrdc to null, bits to hex("0d")))[bits])
        assertArrayEquals(hex("0d"), tf.write(RadioChoice.DEFAULT, mapOf(mrdc to hex("00"), bits to hex("05")))[bits])
    }

    @Test
    fun bandLimitsShareTheMimoItemsTable() {
        val tdd = setting("nr_ul_mimo_tdd")
        val low = setting("nr_4rx_low")
        val ul = setting("nr_ul_mimo")
        val path = tdd.files(0).single()
        assertEquals(ul.files(0).single(), path)
        assertEquals(path + "_Subscription01", tdd.files(1).single())
        assertEquals(RadioChoice.ON, tdd.read(mapOf(path to null)))
        // Eight TDD bands, one UL layer: the table's count, then band (2 bytes), UL, DL; 44 bytes in all.
        val off = tdd.write(RadioChoice.OFF, mapOf(path to null))
        assertArrayEquals(hex("00000008" + "26000100" + "28000100" + "29000100" + "30000100" + "4d000100" + "4e000100" + "4f000100" + "68000100" + "0000000000000000"), off[path])
        assertEquals(RadioChoice.OFF, tdd.read(off))
        assertEquals(RadioChoice.ON, low.read(off))
        assertEquals(RadioChoice.ON, ul.read(off))                      // the table is not the limit for every band
        // The five low bands don't fit beside the eight: they replace the table.
        val lowOff = low.write(RadioChoice.OFF, off)
        assertArrayEquals(hex("00000005" + "08000002" + "14000002" + "1a000002" + "1c000002" + "47000002" + "0000000000000000000000000000000000000000"), lowOff[path])
        assertEquals(RadioChoice.ON, tdd.read(lowOff))
        assertEquals(RadioChoice.OFF, low.read(lowOff))
        // Another setting's band stays in the table while there is room, and the item goes with its last band.
        val foreign = mapOf(path to hex("00000001" + "03000101" + "00".repeat(36)))
        val both = low.write(RadioChoice.OFF, foreign)
        assertEquals(6, both[path]!![3].toInt())
        assertArrayEquals(hex("03000101"), both[path]!!.copyOfRange(4, 8))
        assertArrayEquals(foreign[path], low.write(RadioChoice.ON, both)[path])
        assertNull(low.write(RadioChoice.ON, lowOff)[path])
        // The all-band limit removes the table, as before; both forms have the same length.
        assertArrayEquals(mimoItem("01010000"), ul.write(RadioChoice.OFF, lowOff)[path])
        assertEquals(lowOff[path]!!.size, ul.write(RadioChoice.OFF, lowOff)[path]!!.size)
    }

    @Test
    fun the1024QamByteLeavesTheRestOfTheMap() {
        val qam = setting("nr_dl_1024qam_tdd")
        val path = qam.files(0).single()
        assertEquals(RadioChoice.DEFAULT, qam.read(mapOf(path to null)))
        assertNull(qam.write(RadioChoice.DEFAULT, mapOf(path to null))[path])
        val made = qam.write(RadioChoice.OFF, mapOf(path to null))[path]!!
        assertEquals(32, made.size)
        assertEquals(31, made.count { it == 0xFF.toByte() })
        assertEquals(0, made[29].toInt())
        val held = ByteArray(40) { it.toByte() }
        val off = qam.write(RadioChoice.OFF, mapOf(path to held))
        assertEquals(RadioChoice.OFF, qam.read(off))
        assertArrayEquals(held.copyOf().also { it[29] = 0 }, off[path])
        assertEquals(RadioChoice.DEFAULT, qam.read(mapOf(path to held)))  // the phone's own part of the bands
        assertEquals(RadioChoice.DEFAULT, qam.read(qam.write(RadioChoice.DEFAULT, off)))
        // A map that ends before the byte: its own bits stay, the rest is filled with ones.
        val short = hex("f0ff0f")
        assertEquals(RadioChoice.DEFAULT, qam.read(mapOf(path to short)))
        val filled = qam.write(RadioChoice.OFF, mapOf(path to short))
        assertArrayEquals(short + ByteArray(29) { if (it + 3 == 29) 0 else 0xFF.toByte() }, filled[path])
        assertEquals(RadioChoice.OFF, qam.read(filled))
        assertArrayEquals(short, qam.write(RadioChoice.DEFAULT, mapOf(path to short))[path])
    }

    @Test
    fun theModemsOwnGivesBackWhatThePhoneHeld() {
        // The X52's cap_dss_control: off, then back to default restores the item as the phone had it, not removed.
        val dss = setting("nr_dss")
        val item = dss.files(0).single()
        val own = hex("01000000")
        val off = dss.contentFor(RadioChoice.OFF, mapOf(item to own), before = emptyMap())
        assertArrayEquals(hex("00000000"), off[item])
        assertArrayEquals(own, dss.contentFor(RadioChoice.DEFAULT, off, before = mapOf(item to own))[item])
        // Nothing saved from before (switched off by another tool): the items are removed.
        assertNull(dss.contentFor(RadioChoice.DEFAULT, off, before = emptyMap())[item])
        // Saved as absent: removed again.
        assertNull(dss.contentFor(RadioChoice.DEFAULT, off, before = mapOf(item to null))[item])
        // One of two items saved, the other never changed: each as the phone has it.
        val tf = setting("nr_nsa_ca_tf")
        val (mrdc, tPlusF) = tf.files(0)
        val tfOff = tf.contentFor(RadioChoice.OFF, mapOf(mrdc to null, tPlusF to hex("03")), before = emptyMap())
        assertEquals(RadioChoice.OFF, tf.read(tfOff))
        val back = tf.contentFor(RadioChoice.DEFAULT, tfOff, before = mapOf(mrdc to null, tPlusF to hex("03")))
        assertNull(back[mrdc])
        assertArrayEquals(hex("03"), back[tPlusF])
        // A setting whose saved content was one of its own choices (on) doesn't get it back: default removes it.
        val dl = setting("nr_dl_256qam")
        val dlItem = dl.files(0).single()
        assertNull(dl.contentFor(RadioChoice.DEFAULT, mapOf(dlItem to hex("000000")), before = mapOf(dlItem to hex("010100")))[dlItem])
        // Every setting reads every content as one of its choices.
        for (setting in RadioSettings.all) {
            val anything = setting.files(0).associateWith { hex("05") }
            assertTrue(setting.key, setting.read(anything) in setting.choices)
        }
    }

    @Test
    fun perBandMimoTableRoundTripsAndCapsAtTen() {
        assertEquals(emptyList<NrMimoBand>(), RadioSettings.readMimoTable(null))
        assertEquals(emptyList<NrMimoBand>(), RadioSettings.readMimoTable(mimoItem("01010000")))
        assertTrue(RadioSettings.allBandMimoLimited(mimoItem("01010000")))
        assertTrue(RadioSettings.allBandMimoLimited(mimoItem("01000100")))
        assertEquals(false, RadioSettings.allBandMimoLimited(mimoItem("00000000")))
        assertEquals(false, RadioSettings.allBandMimoLimited(null))

        val rows = listOf(
            NrMimoBand(78, 1, 2),
            NrMimoBand(257, 0, 1),
            NrMimoBand(78, 0, 2), // duplicate band keeps last
            NrMimoBand(41, 0, 0), // zero limits dropped
            NrMimoBand(999, 1, 1), // out of range dropped
        )
        val encoded = RadioSettings.writeMimoTable(rows)!!
        assertEquals(44, encoded.size)
        assertEquals(listOf(NrMimoBand(78, 0, 2), NrMimoBand(257, 0, 1)), RadioSettings.readMimoTable(encoded))
        assertNull(RadioSettings.writeMimoTable(emptyList()))
        assertNull(RadioSettings.writeMimoTable(listOf(NrMimoBand(3, 0, 0))))

        val twelve = (1..12).map { NrMimoBand(it, 1, 0) }
        val capped = RadioSettings.writeMimoTable(twelve)!!
        assertEquals(10, RadioSettings.readMimoTable(capped).size)
    }

    @Test
    fun rxMaskReadsAndRefusesZero() {
        assertNull(RadioSettings.readRxMask(null))
        assertNull(RadioSettings.readRxMask(byteArrayOf()))
        assertEquals(0x03, RadioSettings.readRxMask(hex("03")))
        assertEquals(0x0B, RadioSettings.readRxMask(hex("FB")))
        assertNull(RadioSettings.writeRxMask(null))
        assertArrayEquals(hex("03"), RadioSettings.writeRxMask(0x03))
        assertArrayEquals(hex("0F"), RadioSettings.writeRxMask(0x0F))
        assertArrayEquals(hex("01"), RadioSettings.writeRxMask(0x11))
        val zeroFailed = runCatching { RadioSettings.writeRxMask(0) }.isFailure
        assertTrue(zeroFailed)
        assertEquals("/nv/item_files/modem/lte/ML1/rx_select", RadioSettings.rxSelectPath(0))
        assertEquals("/nv/item_files/modem/lte/ML1/rx_select_Subscription01", RadioSettings.rxSelectPath(1))
    }

    @Test
    fun lteFeatureSwitchesPreserveVendorAndSiblingBits() {
        val ul64 = setting("lte_ul_64qam")
        val dl4x4 = setting("lte_dl_4x4")
        val dl1024 = setting("lte_dl_1024qam")
        val (enable, disable) = ul64.files(0)
        assertEquals("/nv/item_files/modem/lte/rrc/efs/lte_feature_enable_Subscription01", ul64.files(1)[0])
        assertEquals("/nv/item_files/modem/lte/rrc/efs/lte_feature_disable_Subscription01", dl4x4.files(1)[1])
        assertEquals("/nv/item_files/modem/lte/rrc/efs/lte_feature_disable_Subscription01", dl1024.files(1)[1])

        // Vendor mask with byte 12 = 0x10 (bit 101: "Logged measurement").
        val vendor = hex("0000000000000000000000001000000000000000000000000000000000000000")
        val start = mapOf(enable to null, disable to vendor)
        assertEquals(RadioChoice.DEFAULT, ul64.read(start))
        assertEquals(RadioChoice.DEFAULT, dl4x4.read(start))
        assertEquals(RadioChoice.DEFAULT, dl1024.read(start))

        // Turn all three off together: bits 6/30, 14/15/19/21/34, 124 set, byte 12 = 0x10 kept.
        val s1 = ul64.write(RadioChoice.OFF, start)
        assertEquals(0x20, s1[disable]!![0].toInt() and 0xFF)
        assertEquals(0x20, s1[disable]!![3].toInt() and 0xFF)
        assertEquals(0x10, s1[disable]!![12].toInt() and 0xFF)
        val s2 = dl4x4.write(RadioChoice.OFF, s1)
        assertEquals(0x60, s2[disable]!![1].toInt() and 0xFF)
        assertEquals(0x14, s2[disable]!![2].toInt() and 0xFF)
        assertEquals(0x02, s2[disable]!![4].toInt() and 0xFF)
        val s3 = dl1024.write(RadioChoice.OFF, s2)
        assertEquals(0x08, s3[disable]!![15].toInt() and 0xFF)
        assertEquals(RadioChoice.OFF, ul64.read(s3))
        assertEquals(RadioChoice.OFF, dl4x4.read(s3))
        assertEquals(RadioChoice.OFF, dl1024.read(s3))

        // Returning ul64 to DEFAULT via contentFor keeps sibling bits (dl4x4, dl1024) and vendor byte 12.
        val backUl64 = ul64.contentFor(RadioChoice.DEFAULT, s3, before = mapOf(enable to null, disable to vendor))
        assertNull(backUl64[enable])
        assertEquals(0x00, backUl64[disable]!![0].toInt() and 0xFF)
        assertEquals(0x00, backUl64[disable]!![3].toInt() and 0xFF)
        assertEquals(0x10, backUl64[disable]!![12].toInt() and 0xFF)
        assertEquals(RadioChoice.DEFAULT, ul64.read(backUl64))
        assertEquals(RadioChoice.OFF, dl4x4.read(backUl64))
        assertEquals(RadioChoice.OFF, dl1024.read(backUl64))

        // Turning a single switch ON then back to DEFAULT removes the newly created all-zero enable mask.
        val on1024 = dl1024.contentFor(RadioChoice.ON, start, before = mapOf(enable to null, disable to vendor))
        assertEquals(RadioChoice.ON, dl1024.read(on1024))
        val cleared1024 = dl1024.contentFor(RadioChoice.DEFAULT, on1024, before = mapOf(enable to null, disable to vendor))
        assertNull(cleared1024[enable])
        assertArrayEquals(vendor, cleared1024[disable])

        // Disable takes precedence over enable when a bit is set in both masks.
        val both = mapOf(enable to on1024[enable], disable to s3[disable])
        assertEquals(RadioChoice.OFF, dl1024.read(both))

        // Short (< 32 byte) masks preserve existing bytes on write, keep size on clear, and read bits within range.
        val shortDisable = hex("2004002000000000") // 8 bytes: bits 6 & 30 set + vendor bit in byte 1 (0x04)
        assertEquals(RadioChoice.OFF, ul64.read(mapOf(enable to null, disable to shortDisable)))
        val clearedShort = ul64.write(RadioChoice.DEFAULT, mapOf(enable to null, disable to shortDisable))
        assertArrayEquals(hex("0004000000000000"), clearedShort[disable])
        val extended = dl1024.write(RadioChoice.OFF, mapOf(enable to null, disable to shortDisable))
        assertEquals(32, extended[disable]!!.size)
        assertEquals(0x20, extended[disable]!![0].toInt() and 0xFF)
        assertEquals(0x04, extended[disable]!![1].toInt() and 0xFF)
        assertEquals(0x20, extended[disable]!![3].toInt() and 0xFF)
        assertEquals(0x08, extended[disable]!![15].toInt() and 0xFF)
    }

    @Test
    fun radioLimitsSummarizesActiveRestrictions() {
        val items = mapOf(
            RadioLimits.LTE_RRC + "lte_feature_disable" to hex("0000000000000000000000001000000000000000000000000000000000000000"),
            RadioLimits.LTE_RRC + "disable_4l_per_band" to hex("04"), // B3
            RadioLimits.LTE_RRC + "max_cc_supported" to hex("0201"),
            RadioLimits.NR_RRC + "cap_limit_bw" to hex("0001"),
            RadioLimits.NR_RRC + "cap_per_plmn_limit_bw" to hex("010203"),
            RadioSettings.mimoItemPath(0) to mimoItem("01010000"),
            RadioLimits.LTE_COMMON + "ca_disable" to hex("01"),
            RadioLimits.NR_RRC + "cap_nrca_downgrade_1cc" to hex("01"),
        )
        val prunes = mapOf(
            RadioLimits.LTE_CAP + "prune_ca_combos" to hex("010002"),
            RadioLimits.NR_RRC + "cap_prune_nr" to hex("0102"),
        )
        val summary = RadioLimits.summarize(0, items, prunes).associateBy { it.name }
        assertEquals(10, summary.size)
        assertEquals("Logged measurement", summary.getValue("lte_feature_disable").summary)
        assertEquals("4×4 disabled: B3", summary.getValue("disable_4l_per_band").summary)
        assertEquals("02 01", summary.getValue("max_cc_supported").summary)
        assertEquals("2 B · 00 01", summary.getValue("cap_limit_bw").summary)
        assertEquals("3 B · 01 02 03", summary.getValue("cap_per_plmn_limit_bw").summary)
        assertEquals("All NR bands: UL 1L", summary.getValue("cap_limit_rf_mimo").summary)
        assertEquals("LTE CA disabled", summary.getValue("ca_disable").summary)
        assertEquals("NR CA downgraded to 1 CC", summary.getValue("cap_nrca_downgrade_1cc").summary)
        assertEquals("3 B · 01 00 02", summary.getValue("prune_ca_combos").summary)
        assertEquals("2 B · 01 02", summary.getValue("cap_prune_nr").summary)

        // Blank disable_4l_per_band and per-band mimo table.
        val perBand = RadioLimits.summarize(
            0,
            mapOf(
                RadioLimits.LTE_RRC + "disable_4l_per_band" to hex("00000000"),
                RadioSettings.mimoItemPath(0) to RadioSettings.writeMimoTable(listOf(NrMimoBand(78, 1, 2)))!!,
            ),
        )
        assertEquals(1, perBand.size)
        assertEquals("n78 (UL 1L/DL 2L)", perBand.single().summary)
    }
}
