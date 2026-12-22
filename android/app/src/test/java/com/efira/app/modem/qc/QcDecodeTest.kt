package com.efira.app.modem.qc

import com.efira.app.modem.Blocked
import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/** A raw round (hand-built QMI replies, a fake `stats` line) through the decoding live view and log replay share. */
class QcDecodeTest {
    /** "In service" as system info encodes a technology's service status. */
    private val IN_SERVICE = 2

    private fun tlv(tag: Int, vararg value: Int) =
        byteArrayOf(tag.toByte(), (value.size and 0xFF).toByte(), (value.size shr 8).toByte()) + ByteArray(value.size) { value[it].toByte() }

    private fun frame(request: String, vararg tlvs: ByteArray): ByteArray {
        val msg = request.toInt(16)
        val body = tlv(0x02, 0, 0, 0, 0) + tlvs.fold(ByteArray(0)) { a, b -> a + b }
        return byteArrayOf(2, 1, 0, (msg and 0xFF).toByte(), (msg shr 8).toByte(), (body.size and 0xFF).toByte(), (body.size shr 8).toByte()) + body
    }

    private fun le16(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF)
    private fun le32(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF, (v ushr 24) and 0xFF)
    private fun measured(pci: Int, rsrq: Int, rsrp: Int, rssi: Int) = intArrayOf(*le16(pci), *le16(rsrq), *le16(rsrp), *le16(rssi), *le16(0))

    /** LTE on 1500 / PCI 51 with an NR leg on 636000 / PCI 469; signal info: LTE 14.2 dB, NR −92 dBm / 16.5 dB. */
    private val frames = linkedMapOf(
        QmiReads.SYS to frame(QmiReads.SYS, tlv(0x14, IN_SERVICE, IN_SERVICE), tlv(0x54, *le16(469)), tlv(0x60, *le32(636000))),
        QmiReads.SIG to frame(QmiReads.SIG, tlv(0x14, -61 and 0xFF, -10 and 0xFF, *le16(-88), *le16(142)), tlv(0x17, *le16(-92), *le16(165)), tlv(0x18, *le16(-11))),
        QmiReads.LOC to frame(
            QmiReads.LOC,
            tlv(0x13, 0, 0x52, 0xF5, 0x30, *le16(26768), *le32(113931 * 256 + 32), *le16(1500), *le16(51), 0, 0, 0, 0, 1, *measured(51, -95, -883, -612)),
        ),
        QmiReads.ARFCN to frame(QmiReads.ARFCN, tlv(0x1C, 1, *le32(636000))),
    )

    private fun sim(stats: String?, answers: Map<String, ByteArray> = frames): SimRadio {
        val reading = QcDecode.reading(QcRaw(1_000, listOf(QcSimRaw(0, 1, "Vodafone", true, answers, stats))))
        return (reading as Reading.Cells).snapshot.sims.single()
    }

    /** NR SA on 641760 / PCI 695 (Telekom.de n78); QMI names the CA's other channels, 154570 (n28) and 431070 (n1). */
    private val standalone = linkedMapOf(
        QmiReads.SYS to frame(QmiReads.SYS, tlv(0x4A, IN_SERVICE, IN_SERVICE, 0), tlv(0x54, *le16(695)), tlv(0x60, *le32(641760))),
        QmiReads.ARFCN to frame(QmiReads.ARFCN, tlv(0x1C, 3, *le32(641760), *le32(154570), *le32(431070))),
    )

    /** The helper's carriers on that CA before the modem's B823: none marked as PCell. */
    private fun unnamed(vararg carriers: String) = """{"ok":true,"ms":1000,"carriers":[],"nr":[${carriers.joinToString(",")}]}"""
    private val n78 = """{"cc":0,"pcell":null,"pci":695,"arfcn":641760,"rsrp":-74.2,"sinr":21.7,"rbs":212.5,"mods":[0,0,10,90,0]}"""
    private val n28 = """{"cc":1,"pcell":null,"pci":470,"arfcn":154570,"rsrp":-71.7}"""
    private val n1 = """{"cc":2,"pcell":null,"pci":755,"arfcn":431070,"rsrp":-80.9}"""

    @Test
    fun theServingNrCellIsThePcellWhereTheHelperNamesNone() {
        // Telekom.de SA n78 + n28 + n1, app started mid-connection: the helper marks no PCell.
        val sa = sim(unnamed(n78, n28, n1), standalone)
        assertEquals(NetworkMode.NR_SA, sa.mode)
        assertEquals(listOf(true, false, false), sa.diag!!.nr.map { it.pcell })
        // The history has the PCell's RBs and modulations from the first second, not from the next handover.
        val sample = com.efira.app.modem.sampleOf(1_000, sa)!!
        assertEquals(212.5, sample.rbs!!, 1e-9)
        assertEquals(listOf(0L, 0L, 10L, 90L, 0L), sample.mods)
        // By the cell QMI serves on, not by the helper's order.
        val reordered = sim(unnamed(n28, n1, n78), standalone).diag!!.nr
        assertEquals(listOf(470 to false, 755 to false, 695 to true), reordered.map { it.pci to it.pcell })
        // A helper that marked one is left as is.
        val named = sim(unnamed(n78.replace("\"pcell\":null", "\"pcell\":true"), n28.replace("null", "false")), standalone).diag!!.nr
        assertEquals(listOf(true, false), named.map { it.pcell })
    }

    @Test
    fun theServingNrCellsBandIsTheModemsWhereTheChannelLeavesTwo() {
        // SM8850 on Verizon SA: 647328 is in n77 and n78, B825 says n77; the channel alone gives n78.
        val verizon = linkedMapOf(
            QmiReads.SYS to frame(QmiReads.SYS, tlv(0x4A, IN_SERVICE, IN_SERVICE, 0), tlv(0x54, *le16(522)), tlv(0x60, *le32(647328))),
            QmiReads.ARFCN to frame(QmiReads.ARFCN, tlv(0x1C, 1, *le32(647328))),
        )
        val carrier = """{"cc":0,"pcell":true,"pci":522,"arfcn":647328,"dl_arfcn":650006,"band":77,"bw":100,"rsrp":-77.3}"""
        assertEquals(77, sim(unnamed(carrier), verizon).cells.single { it.role == CellRole.PRIMARY }.band)
        // Without the modem's word, none: the channel alone does not say; a band that doesn't hold it is ignored.
        assertNull(sim(null, verizon).cells.single { it.role == CellRole.PRIMARY }.band)
        assertNull(sim(unnamed(carrier.replace("\"band\":77", "\"band\":41")), verizon).cells.single { it.role == CellRole.PRIMARY }.band)
    }

    @Test
    fun thePrimaryCarrierTakesTheSignalInfosSinrWhereNoneIsMeasured() {
        // An X105: the SINR log comes enciphered, so the PCell takes the signal info's 15.5 dB.
        val held = standalone + (QmiReads.SIG to frame(QmiReads.SIG, tlv(0x17, *le16(-99), *le16(155))))
        val bare = n78.replace(""","sinr":21.7""", "")
        val sa = sim(unnamed(bare, n28, n1), held)
        assertEquals(listOf(15.5, null, null), sa.diag!!.nr.map { it.sinr })
        assertEquals(15.5, sa.cells.single { it.role == CellRole.PRIMARY }.sinr!!, 1e-9)
        // A measured one stays.
        assertEquals(21.7, sim(unnamed(n78, n28, n1), held).diag!!.nr.first().sinr!!, 1e-9)
        // Beside LTE, the leg's primary carrier takes the leg's.
        val leg = """{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":469,"arfcn":636000,"rsrp":-93.4},{"cc":1,"pcell":false,"pci":625,"arfcn":156510}]}"""
        assertEquals(listOf(16.5, null), sim(leg).diag!!.nr.map { it.sinr })
        // Only for the carrier QMI serves on: before a handover the helper still names the old cell.
        val other = """{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":470,"arfcn":636000,"rsrp":-93.4}]}"""
        assertNull(sim(other).diag!!.nr.single().sinr)
    }

    @Test
    fun besideLteTheLegsPrimaryCellIsThePcellWhereTheHelperNamesNone() {
        // QMI names only the leg's primary cell (636000 / PCI 469); its SCell (n28) comes from DIAG.
        val stats = """{"ok":true,"ms":1000,"carriers":[{"slot":0,"earfcn":1500,"pci":51,"state":2}],
            "nr":[{"cc":0,"pcell":null,"pci":625,"arfcn":156510,"rsrp":-104.1},{"cc":1,"pcell":null,"pci":469,"arfcn":636000,"rsrp":-93.4}]}"""
        val nsa = sim(stats)
        assertEquals(listOf(625 to false, 469 to true), nsa.diag!!.nr.map { it.pci to it.pcell })
        assertEquals(listOf(469, 625), nsa.cells.filter { it.rat == Rat.NR && it.role == CellRole.SECONDARY }.map { it.pci })
    }

    @Test
    fun aNewLegComesFromTheHelperBeforeQmiNamesIt() {
        // The first round after the secondary group was added (X105, vodafone.de): QMI still LTE only, the helper has
        // the RRC-configured n3 leg (PSCell, uplink) and its n78 SCell, carrier 0 being the SCell here.
        val lteOnly = linkedMapOf(
            QmiReads.SYS to frame(QmiReads.SYS, tlv(0x14, IN_SERVICE, IN_SERVICE)),
            QmiReads.SIG to frame(QmiReads.SIG, tlv(0x14, -61 and 0xFF, -10 and 0xFF, *le16(-88), *le16(142))),
            QmiReads.LOC to frames.getValue(QmiReads.LOC),
        )
        val n78 = """{"cc":0,"pcell":null,"pci":625,"arfcn":628800,"dl_arfcn":630000,"band":78,"bw":80,"rsrp":-119.8,"sinr":1.67}"""
        val n3 = """{"cc":1,"pcell":null,"pci":598,"arfcn":372750,"dl_arfcn":373020,"ul_arfcn":354020,"band":3,"bw":20,"rsrp":-107.7,"sinr":8.8,"ssb":2,"tb":0,"mbps":0.0,"ul_mbps":0.003,"ul_tb":5}"""
        val anchor = """{"slot":0,"earfcn":1500,"pci":51,"state":2,"tb":16,"cqi0":10.6,"ul_pucch":-0.69}"""
        fun round(lte: String = anchor, nr: String = "$n78,$n3", rrc: String = "CONNECTED") =
            """{"ok":true,"ms":1000,"nr_rrc":"$rrc","carriers":[$lte],"nr":[$nr]}"""

        val added = sim(round(), lteOnly)
        assertEquals(NetworkMode.NR_NSA, added.mode)
        val legs = added.cells.filter { it.rat == Rat.NR && it.role == CellRole.SECONDARY }
        assertEquals(listOf(598 to 372750, 625 to 628800), legs.map { it.pci to it.arfcn })
        assertEquals(-107.7, legs[0].rsrp!!, 1e-9)
        assertEquals(20_000, legs[0].bandwidthKhz)
        assertEquals(listOf(625 to false, 598 to true), added.diag!!.nr.map { it.pci to it.pcell })
        // Without an uplink to tell, the lowest carrier index.
        assertEquals(625, sim(round(nr = "$n78,${n3.replace(""""ul_arfcn":354020,""", "")}"), lteOnly).cells.first { it.rat == Rat.NR }.pci)

        fun lteAlone(sim: SimRadio) {
            assertEquals(NetworkMode.LTE, sim.mode)
            assertTrue(sim.cells.none { it.rat == Rat.NR && it.role != CellRole.NEIGHBOUR })
        }
        // QMI's cell location marks LTE idle within 0.3 s of a release, before the helper's next B825 drops the carriers.
        val idle = LinkedHashMap(lteOnly).apply {
            put(QmiReads.LOC, frame(
                QmiReads.LOC,
                tlv(0x13, 1, 0x52, 0xF5, 0x30, *le16(26768), *le32(113931 * 256 + 32), *le16(1500), *le16(51), 0, 0, 0, 0, 1, *measured(51, -95, -883, -612)),
            ))
        }
        lteAlone(sim(round(), idle))
        // Without QMI's word, an anchor that sent no PUCCH is idle: after LTE idle → NR SA the helper has the SA cell
        // a second before QMI names it.
        val unlocated = LinkedHashMap(lteOnly).apply {
            remove(QmiReads.LOC)
            put(QmiReads.CA, frame(QmiReads.CA, tlv(0x13, *le16(51), *le16(1500), *le32(5), *le16(120))))
        }
        assertEquals(NetworkMode.NR_NSA, sim(round(), unlocated).mode)
        lteAlone(sim(round(lte = anchor.replace(""","ul_pucch":-0.69""", "")), unlocated))
        // Released, or carriers RRC never configured (no B825).
        lteAlone(sim(round(rrc = "IDLE"), lteOnly))
        lteAlone(sim(round(nr = """{"cc":0,"pcell":null,"pci":598,"arfcn":372750,"rsrp":-107.7}"""), lteOnly))
        lteAlone(sim(round(nr = ""), lteOnly))
        // A 5G modem of its own beside the chip's (X50) serves on a cell only as a leg: in use, it needs no B825.
        fun beside(more: String) = round(nr = """{"cc":0,"pcell":null,"pci":41,"arfcn":636000,"rsrp":-87.2$more}""").dropLast(1) +
            ""","nr_modem":{"name":"SDX50M","sim":1,"md":"on: processor 1 over /dev/diag","dci":false,"logs":[900,0,3],"shift":-831,"lost":0,"chip_nr":false}}"""
        assertEquals(listOf(41), sim(beside(""","cqi":13,"ri":3"""), lteOnly).cells.filter { it.rat == Rat.NR }.map { it.pci })
        assertEquals(NetworkMode.NR_NSA, sim(beside(""","cqi":13,"ri":3"""), lteOnly).mode)
        lteAlone(sim(beside(""), lteOnly))
        lteAlone(sim(beside(""","cqi":13,"ri":3"""), idle))
        // A leg gone with an LTE handover that B825 still names as CONNECTED (SM8550): first the helper's held levels
        // without a block or a channel report, then the configured cell alone. Neither stays among the diagnostics'
        // carriers, which the pages read NSA from. A channel report alone is a live leg.
        for (gone in listOf(
            """{"cc":0,"pcell":null,"pci":917,"arfcn":466090,"dl_arfcn":466000,"ul_arfcn":466000,"band":40,"bw":20,"rsrp":-112.36,"sinr":3.08,"ssb":0,"tb":0,"mbps":0.0,"ul_pucch":23.0}""",
            """{"cc":7,"pcell":null,"pci":917,"arfcn":466090,"dl_arfcn":466000,"ul_arfcn":466000,"band":40,"bw":20,"tb":0,"mbps":0.0}""",
        )) {
            val lte = sim(round(nr = gone), lteOnly)
            lteAlone(lte)
            assertTrue(lte.diag!!.nr.isEmpty())
        }
        assertEquals(NetworkMode.NR_NSA, sim(round(nr = """{"cc":0,"pcell":true,"pci":517,"arfcn":431070,"dl_arfcn":432000,"band":1,"rsrp":-77.56,"cqi":15,"ri":2,"tb":0,"mbps":0.0}"""), lteOnly).mode)
    }

    @Test
    fun anLteNeighbourShowsNoSinrEvenWhereTheHelperMeasuredOne() {
        // The cell list with a neighbour beside the serving cell, both on 1500.
        val withNeighbour = LinkedHashMap(frames).apply {
            put(QmiReads.LOC, frame(
                QmiReads.LOC,
                tlv(0x13, 0, 0x52, 0xF5, 0x30, *le16(26768), *le32(113931 * 256 + 32), *le16(1500), *le16(51), 0, 0, 0, 0, 2,
                    *measured(51, -95, -883, -612), *measured(52, -166, -814, -612)),
            ))
        }
        // The X85's record: B193's neighbour SNR 21.8 dB beside its RSRQ of −16.6.
        val stats = """{"ok":true,"ms":1000,"carriers":[{"slot":0,"earfcn":1500,"pci":51,"state":2,"rsrp":-87.6,"sinr":11.3}],
            "lte_nb":[[1500,52,-81.4,-16.6,21.8]]}"""
        val lte = sim(stats, withNeighbour).cells.filter { it.rat == Rat.LTE }
        assertEquals(11.3, lte.single { it.role == CellRole.PRIMARY }.sinr!!, 1e-9)
        val neighbour = lte.single { it.role == CellRole.NEIGHBOUR }
        assertEquals(52, neighbour.pci)
        assertEquals(-81.4, neighbour.rsrp!!, 1e-9)
        assertNull(neighbour.sinr)
    }

    @Test
    fun theMeasuredSinrStandsOverTheHeldOne() {
        val stats = """{"ok":true,"ms":1000,"carriers":[{"slot":0,"earfcn":1500,"pci":51,"state":2,"rsrp":-87.6,"rsrq":-9.1,"sinr":16.4,"cqi0":10.6}],
            "nr":[{"cc":0,"pcell":true,"pci":469,"arfcn":636000,"rsrp":-93.4,"rsrq":-11.6,"sinr":9.1}]}"""
        val cells = sim(stats).cells
        val lte = cells.single { it.rat == Rat.LTE && it.role == CellRole.PRIMARY }
        assertEquals(16.4, lte.sinr!!, 1e-9)
        assertEquals(11, lte.cqi)
        // RSRP and RSRQ stay the cell list's: fresh every 250 ms, to 0.1 dB.
        assertEquals(-88.3, lte.rsrp!!, 1e-9)
        assertEquals(-9.5, lte.rsrq!!, 1e-9)
        // The NR leg's levels: measured values replace each one from QMI's signal info.
        val leg = cells.single { it.rat == Rat.NR }
        assertEquals(-93.4, leg.rsrp!!, 1e-9)
        assertEquals(-11.6, leg.rsrq!!, 1e-9)
        assertEquals(9.1, leg.sinr!!, 1e-9)
    }

    @Test
    fun anScellOfTheNrLegsOwnAggregationJoinsTheCells() {
        // Beside LTE, QMI names only the leg's primary cell; DIAG has both carriers of its CA.
        val stats = """{"ok":true,"ms":1000,"carriers":[{"slot":0,"earfcn":1500,"pci":51,"state":2}],
            "nr":[{"cc":0,"pcell":true,"pci":469,"arfcn":636000,"bw":80,"rsrp":-93.4,"sinr":9.1},
                  {"cc":1,"pcell":false,"pci":625,"arfcn":156510,"band":28,"bw":10,"rsrp":-104.1,"rsrq":-12.0,"sinr":10.6,"ssb":2}],
            "nr_nb":[[636000,443,3,-101.0,-13.0]]}"""
        val nr = sim(stats).cells.filter { it.rat == Rat.NR }
        assertEquals(listOf(469, 625, 443), nr.map { it.pci })
        // The leg's own width comes from DIAG too (QMI gives NR cells none), so widths don't depend on which cells
        // DIAG had to add.
        assertEquals(listOf(80_000, 10_000, null), nr.map { it.bandwidthKhz })
        assertEquals(listOf(CellRole.SECONDARY, CellRole.SECONDARY, CellRole.NEIGHBOUR), nr.map { it.role })
        val scell = nr[1]
        assertEquals(156510, scell.arfcn)
        assertEquals(28, scell.band)
        assertEquals(10_000, scell.bandwidthKhz)
        assertEquals(-104.1, scell.rsrp!!, 1e-9)
        assertEquals(10.6, scell.sinr!!, 1e-9)
        assertEquals(2, scell.beam)
        // Each carrier has its own rates on Qualcomm.
        assertTrue(sim(stats).diag!!.nrRatesByCarrier)
    }

    @Test
    fun theUplinkChannelIsWorkedOutWhereTheModemNamesNone() {
        // n3 is paired 95 MHz apart (19000 steps of 5 kHz); n78 is TDD; n20's uplink lies above.
        assertEquals(352_570L, nrUplinkArfcn(3, 371_570))
        assertEquals(628_800L, nrUplinkArfcn(78, 628_800))
        assertEquals(166_400L, nrUplinkArfcn(20, 158_200))
        assertNull(nrUplinkArfcn(75, 290_000))
        val stats = """{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":469,"arfcn":636000,"dl_arfcn":371570,"band":3},
            {"cc":1,"pcell":false,"pci":625,"arfcn":628800,"dl_arfcn":630000,"band":78,"ul_arfcn":630024}]}"""
        val carriers = DiagStats.parse(org.json.JSONObject(stats)).nr
        assertEquals(352_570L, carriers[0].uplinkArfcn)
        assertEquals(630_024L, carriers[1].uplinkArfcn)
    }

    @Test
    fun nrNeighbourBeamsAndTheServingBeamJoinTheCells() {
        val stats = """{"ok":true,"ms":1000,"carriers":[{"slot":0,"earfcn":1500,"pci":51,"state":2}],
            "nr":[{"cc":0,"pcell":true,"pci":469,"arfcn":636000,"rsrp":-93.4,"ssb":3}],
            "nr_nb":[[636000,469,5,-98.25,-12.5],[636000,212,0,-101.0,-14.75]]}"""
        val nr = sim(stats).cells.filter { it.rat == Rat.NR }
        val leg = nr.single { it.role != CellRole.NEIGHBOUR }
        assertEquals(3, leg.beam)
        // A row per beam in the helper's order (strongest first): the serving cell's other beam, then another cell's.
        val heard = nr.filter { it.role == CellRole.NEIGHBOUR }
        assertEquals(listOf(Triple(469, 5, -98.25), Triple(212, 0, -101.0)), heard.map { Triple(it.pci, it.beam, it.rsrp) })
        assertEquals(listOf(636000, 636000), heard.map { it.arfcn })
        assertEquals(-14.75, heard[1].rsrq!!, 1e-9)
        // 636000 is n77 and n78, and nothing names the band: none.
        assertNull(heard[1].bandName)
    }

    @Test
    fun withoutAMeasurementTheSignalInfoStays() {
        // No DIAG (the SIM not being read), or DIAG for another carrier without SINR this window.
        for (stats in listOf(null, """{"ok":true,"ms":1000,"carriers":[{"slot":0,"earfcn":1500,"pci":51,"state":2,"rsrp":-87.6}],
                "nr":[{"cc":0,"pcell":true,"pci":470,"arfcn":636000,"rsrp":-93.4,"sinr":9.1}]}""")) {
            val cells = sim(stats).cells
            assertEquals(14.2, cells.single { it.rat == Rat.LTE && it.role == CellRole.PRIMARY }.sinr!!, 1e-9)
            val leg = cells.single { it.rat == Rat.NR }
            assertEquals(-92.0, leg.rsrp!!, 1e-9)
            assertEquals(16.5, leg.sinr!!, 1e-9)
        }
    }

    @Test
    fun aListedSimTheModemDoesNotAnswerForStaysWithoutService() {
        // SIM 1 locked to a band with no cell: no reply for it; SIM 2's round as usual.
        val reading = QcDecode.reading(QcRaw(1_000, listOf(QcSimRaw(0, 1, "", true, emptyMap(), null), QcSimRaw(1, 2, "Vodafone", true, frames, null))))
        val sims = (reading as Reading.Cells).snapshot.sims
        assertEquals(listOf(0, 1), sims.map { it.slot })
        assertEquals(NetworkMode.NONE, sims[0].mode)
        assertTrue(sims[0].cells.isEmpty())
        assertEquals(NetworkMode.NR_NSA, sims[1].mode)
    }

    @Test
    fun aSlotThePhoneDoesNotListOrNoAnswerAtAllShowsNoSim() {
        // A slot tried blindly (MIUI's empty SIM list) with no reply is not a SIM.
        val blind = QcDecode.reading(QcRaw(1_000, listOf(QcSimRaw(0, 1, "", false, emptyMap(), null), QcSimRaw(1, 2, "Vodafone", true, frames, null))))
        assertEquals(listOf(1), (blind as Reading.Cells).snapshot.sims.map { it.slot })
        // No reply for any SIM (the modem restarting): no SIM.
        val none = QcDecode.reading(QcRaw(1_000, listOf(QcSimRaw(0, 1, "", true, emptyMap(), null), QcSimRaw(1, 2, "", true, emptyMap(), null))))
        assertEquals(Reading.Stopped(Blocked.NO_SIM), none)
    }
}
