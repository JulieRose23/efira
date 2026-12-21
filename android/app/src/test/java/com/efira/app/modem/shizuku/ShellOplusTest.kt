package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellOplusTest {

    @Test
    fun parsesLegacyAndModemTsRadioAtomTrackerLines() {
        val legacyLte = "1700000001.250  2100  2145 D RadioAtomTracker: CellularQosInfo1{4G, 1300/429, Band=3, DLBW=6, Snr=14, DLBler=3, ULBler=1, CalcPower=185, Mtpl=230}"
        val lte = OplusLogParser.parseQos(legacyLte)!!
        assertEquals(1, lte.subId)
        assertEquals(Rat.LTE, lte.rat)
        assertEquals(1300, lte.arfcn)
        assertEquals(429, lte.pci)
        assertEquals(3, lte.band)
        assertEquals(1_700_000_001_250L, lte.atMs)

        val legacyNr = "1700000002.500  2100  2145 D RadioAtomTracker: CellularQosInfo1{5G, 641760/748, Band=78, DLBW=13, Snr=19, DLBler=2, ULBler=0, CalcPower=120, Mtpl=260}"
        val nr = OplusLogParser.parseQos(legacyNr)!!
        assertEquals(Rat.NR, nr.rat)
        assertEquals(641_760, nr.arfcn)
        assertEquals(748, nr.pci)
        assertEquals(78, nr.band)

        // Newer ModemTs format.
        val modemTsLte = "1700000003.040  2100  2145 D RadioAtomTracker: CellularQosInfo2{ModemTs=991234, 4G, 3350/110, Band=7, DLBW=15, Snr=-4, DLBler=12, ULBler=5, CalcPower=-52, Mtpl=230}"
        val parsedTs = OplusLogParser.parseQos(modemTsLte)!!
        assertEquals(2, parsedTs.subId)
        assertEquals(7, parsedTs.band)
    }

    @Test
    fun snrWidthBlerAndPowerOfAQosLineAreNotRead() {
        // Snr, DLBW in either format, BLER, CalcPower and Mtpl have no established unit or meaning: none reaches a reading.
        val now = 1_700_000_010_000L
        val reader = ShellOplus(clock = { now })
        reader.onLine("1700000009.000  2100  2145 D RadioAtomTracker: CellularQosInfo1{4G, 1300/429, Band=3, DLBW=6, Snr=14, DLBler=3, ULBler=1, CalcPower=185, Mtpl=230}")
        reader.onLine("1700000009.000  2100  2145 D RadioAtomTracker: CellularQosInfo1{ModemTs=991234, 5G, 641760/748, Band=78, DLBW=100, Snr=19, DLBler=2, ULBler=0, CalcPower=120, Mtpl=260}")
        val reading = Reading.Cells(
            snapshot = RadioSnapshot(
                source = SourceKind.SHIZUKU,
                takenAt = now,
                sims = listOf(
                    SimRadio(
                        subscriptionId = 1, slot = 0, carrier = "Test", mode = NetworkMode.NR_NSA,
                        cells = listOf(
                            RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 429, arfcn = 1300),
                            RadioCell(Rat.NR, CellRole.SECONDARY, pci = 748, arfcn = 641_760),
                        ),
                    ),
                ),
            ),
        )
        val sim = reader.apply(reading).snapshot.sims.single()
        assertNull(sim.primary!!.bandwidthKhz)
        assertNull(sim.secondary.single().bandwidthKhz)
        assertNull(sim.primary!!.sinr)
        assertNull(sim.secondary.single().sinr)
        assertEquals(3, sim.primary!!.band)
        assertEquals(78, sim.secondary.single().band)
        // Nothing beyond the cells' own figures: no modem statistics are made up from the line.
        assertNull(sim.diag)
    }

    @Test
    fun parsesOplusSignalSmoothRawSinrForLteAndNr() {
        val line = "1700000004.750  2100  2199 D OplusSignalSmooth: OplusSignalSmooth/0: mOrigSignalStrength: SignalStrength:{mLte=CellSignalStrengthLte: rssi=-61 rsrp=-91 rsrq=-10 rssnr=16 cqi=11 level=4,mNr=CellSignalStrengthNr:{ ssRsrp = -88 ssRsrq = -9 ssSinr = 12 level = 4 }}"
        val parsed = OplusLogParser.parseSmooth(line)!!
        assertEquals(0, parsed.slot)
        assertEquals(16.0, parsed.lteSinrDb!!, 0.01)
        assertEquals(12.0, parsed.nrSinrDb!!, 0.01)
        assertEquals(1_700_000_004_750L, parsed.atMs)

        // UNAVAILABLE (2147483647) is ignored cleanly.
        val unavailable = "1700000004.800  2100  2199 D OplusSignalSmooth: OplusSignalSmooth/1: mOrigSignalStrength: SignalStrength:{mLte=CellSignalStrengthLte: rssnr=2147483647,mNr=CellSignalStrengthNr:{ ssSinr = 2147483647 }}"
        assertNull(OplusLogParser.parseSmooth(unavailable))
    }

    @Test
    fun mergesQosAndRawSinrIntoNsaReadingAndExpiresStaleSamples() {
        var now = 1_700_000_010_000L
        val reader = ShellOplus(clock = { now })

        // Feed fresh LTE + NR QoS for subId=2 and smooth raw LTE SINR for slot=0.
        reader.onLine("1700000008.000  2100  2145 D RadioAtomTracker: CellularQosInfo2{4G, 1300/429, Band=3, DLBW=6, DLBler=4, ULBler=2, CalcPower=175, Mtpl=230}")
        reader.onLine("1700000009.000  2100  2145 D RadioAtomTracker: CellularQosInfo2{5G, 641760/748, Band=78, DLBW=13, Snr=21, DLBler=1, ULBler=3, CalcPower=145, Mtpl=260}")
        reader.onLine("1700000009.500  2100  2199 D OplusSignalSmooth: OplusSignalSmooth/0: mOrigSignalStrength: SignalStrength:{mLte=CellSignalStrengthLte: rsrp=-89 rssnr=15 level=4}")

        assertEquals("OPlus telemetry: B3+n78", reader.status)

        val lteCell = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 429, arfcn = 1300, rsrp = -89.0, rsrq = -9.0, sinr = 7.0, sinrReported = true)
        val nrCell = RadioCell(Rat.NR, CellRole.SECONDARY, pci = 748, rsrp = -95.0, rsrq = -11.0)
        val reading = Reading.Cells(
            snapshot = RadioSnapshot(
                source = SourceKind.SHIZUKU,
                takenAt = now,
                sims = listOf(SimRadio(subscriptionId = 2, slot = 0, carrier = "Test", mode = NetworkMode.NR_NSA, cells = listOf(lteCell, nrCell))),
            ),
        )

        val merged = reader.apply(reading)
        val sim = merged.snapshot.sims.single()

        // LTE cell got band and unsmoothed SINR from OplusSignalSmooth (replacing reported SINR).
        val pcell = sim.primary!!
        assertEquals(3, pcell.band)
        assertNull(pcell.bandwidthKhz)
        assertEquals(15.0, pcell.sinr!!, 0.01)
        assertFalse(pcell.sinrReported)

        // NR secondary cell got ARFCN and band from RadioAtomTracker; its Snr is not read.
        val nr = sim.secondary.single()
        assertEquals(641_760, nr.arfcn)
        assertEquals(78, nr.band)
        assertNull(nr.bandwidthKhz)
        assertNull(nr.sinr)

        assertNull(sim.diag)
        assertTrue(merged.stats.isEmpty())

        // Advance clock past FRESH_MS: samples expire cleanly.
        now += ShellOplus.FRESH_MS + 1_000L
        assertNull(reader.status)
        val expiredReading = reading.copy(snapshot = reading.snapshot.copy(takenAt = now))
        assertEquals(expiredReading, reader.apply(expiredReading))
    }

    @Test
    fun smoothSinrAloneDoesNotFabricateEmptyDiagStatsAndRespectsSubIdAndCellMatch() {
        val now = 1_700_000_010_000L
        val reader = ShellOplus(clock = { now })

        // Smooth SINR for slot 0, and QoS for subId=9 (a different SIM) + mismatched PCI for subId=1.
        reader.onLine("1700000009.000  2100  2199 D OplusSignalSmooth: OplusSignalSmooth/0: mOrigSignalStrength: SignalStrength:{mLte=CellSignalStrengthLte: rssnr=11}")
        reader.onLine("1700000009.000  2100  2145 D RadioAtomTracker: CellularQosInfo9{4G, 1300/429, Band=3, DLBler=5, CalcPower=100}")
        reader.onLine("1700000009.000  2100  2145 D RadioAtomTracker: CellularQosInfo1{4G, 1300/99, Band=3, DLBler=5, CalcPower=100}")

        val reading = Reading.Cells(
            snapshot = RadioSnapshot(
                source = SourceKind.SHIZUKU,
                takenAt = now,
                sims = listOf(
                    SimRadio(
                        subscriptionId = 1,
                        slot = 0,
                        carrier = "Test",
                        mode = NetworkMode.LTE,
                        cells = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 429, arfcn = 1300)),
                    ),
                ),
            ),
        )

        val merged = reader.apply(reading)
        val sim = merged.snapshot.sims.single()
        assertEquals(11.0, sim.primary!!.sinr!!, 0.01)
        assertNull(sim.diag)
        assertTrue(merged.stats.isEmpty())
    }

    @Test
    fun oplusAndRilNrTogetherFillTheNrCellWithoutStatistics() {
        val now = 1_700_000_010_000L
        val oplus = ShellOplus(clock = { now })
        oplus.onLine("1700000009.000  2100  2145 D RadioAtomTracker: CellularQosInfo1{5G, 641760/748, Band=78, DLBW=13, Snr=18, DLBler=2, ULBler=1, CalcPower=160, Mtpl=260}")
        val ril = ShellRilNr.parse(
            """
            [ril.5ginfo_0.nr_arfcn]: [641760]
            [ril.5ginfo_0.nr_pci]: [748]
            [ril.5ginfo_0.bandwidth]: [100]
            [ril.5ginfo_0.band]: [n78]
            [ril.5ginfo_0.nr_scs]: [1]
            """.trimIndent(),
        )
        val base = Reading.Cells(
            snapshot = RadioSnapshot(
                source = SourceKind.SHIZUKU,
                takenAt = now,
                sims = listOf(
                    SimRadio(
                        subscriptionId = 1,
                        slot = 0,
                        carrier = "Test",
                        mode = NetworkMode.NR_NSA,
                        cells = listOf(
                            RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 429, arfcn = 1300),
                            RadioCell(Rat.NR, CellRole.SECONDARY, pci = 748, arfcn = 641_760),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(30, ril[0]!!.scsKhz)
        val combined = ShellRilNr.mergeInto(oplus.apply(base), ril)
        val sim = combined.snapshot.sims.single()
        val nr = sim.secondary.single()
        assertEquals(78, nr.band)
        assertNull(nr.sinr)
        assertNull(nr.bandwidthKhz)
        assertNull(sim.diag)
    }

    @Test
    fun matchesNonFirstNrCarrierInMultiCarrierNsa() {
        val now = 1_700_000_010_000L
        val oplus = ShellOplus(clock = { now })
        oplus.onLine("1700000009.000  2100  2145 D RadioAtomTracker: CellularQosInfo3{5G, 631968/386, Band=78, DLBW=11, Snr=21, DLBler=3, ULBler=1, CalcPower=135, Mtpl=260}")
        val reading = Reading.Cells(
            snapshot = RadioSnapshot(
                source = SourceKind.SHIZUKU,
                takenAt = now,
                sims = listOf(
                    SimRadio(
                        subscriptionId = 3,
                        slot = 0,
                        carrier = "Test",
                        mode = NetworkMode.NR_NSA,
                        cells = listOf(
                            RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 477, arfcn = 100),
                            RadioCell(Rat.NR, CellRole.SECONDARY, pci = 424, arfcn = 156_600, band = 28),
                            RadioCell(Rat.NR, CellRole.SECONDARY, pci = 386, arfcn = 631_968),
                        ),
                    ),
                ),
            ),
        )
        val merged = oplus.apply(reading)
        val sim = merged.snapshot.sims.single()
        val n78 = sim.secondary.single { it.pci == 386 }
        assertEquals(78, n78.band)
        assertNull(n78.bandwidthKhz)
        assertEquals(28, sim.secondary.single { it.pci == 424 }.band)
    }
}
