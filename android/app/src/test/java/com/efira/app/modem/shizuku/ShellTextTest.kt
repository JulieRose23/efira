package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.EventTracker
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SessionTracker
import com.efira.app.modem.SimRadio
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.ShellEvent
import com.efira.app.modem.qc.ShellLinks
import com.efira.app.modem.qc.ShellLogs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Telephony's text output as the shell user gets it. The Android 12 lines are real, from a Snapdragon 750G
 * (addresses changed); the others are assembled from each release's toString().
 */
class ShellTextTest {
    // ── The registry ────────────────────────────────────────────────────

    @Test
    fun android12RegistryOfAPhoneWithOneConnection() {
        val phones = RegistryDump.parse(
            """
              Phone Id=0
                mPreciseDataConnectionStates={Pair{1 [ApnSettingV7] o2 Internet, 947, 26207, internet, , http://10.81.0.7:8002, 82.113.100.5, 8080, null, -1, mms | hipri | default | xcap, IPV4V6, IPV4V6, true, 0, false, 0, 0, 0, 0, null, null, false, 0, 0, -1, -1}= state: CONNECTED, transport: WWAN, id: 0, network type: EDGE, APN Setting: [ApnSettingV7] o2 Internet, 947, 26207, internet, , http://10.81.0.7:8002, 82.113.100.5, 8080, null, -1, mms | hipri | default | xcap, IPV4V6, IPV4V6, true, 0, false, 0, 0, 0, 0, null, null, false, 0, 0, -1, -1, link properties: {InterfaceName: rmnet_data1 LinkAddresses: [ 192.0.2.153/30,2001:db8:8:9d8f:f772:5adb:f7e7:466b/64 ] DnsAddresses: [ /198.51.100.17,/198.51.100.18,/2001:db8:0:40ff::aaaa,/2001:db8:0:40ff::bbbb ] Domains: null MTU: 1500 TcpBufferSizes: 4093,26280,35040,4096,16384,35040 Routes: [ 0.0.0.0/0 -> 192.0.2.154 rmnet_data1 mtu 1500,::/0 -> fe80::e1a8:2a98:a7ec:932 rmnet_data1 mtu 1500 ]}, fail cause: NONE}
                mPhysicalChannelConfigs=[{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=20000,mCellBandwidthUplinkKhz=0,mNetworkType=UNKNOWN,mFrequencyRange=LOW,mDownlinkChannelNumber=2147483647,mUplinkChannelNumber=2147483647,mContextIds=[],mPhysicalCellId=110,mBand=0,mDownlinkFrequency=0,mUplinkFrequency=0}]
              Phone Id=1
                mPreciseDataConnectionStates={}
                mPhysicalChannelConfigs=[]
            """.trimIndent(),
        )
        assertEquals(setOf(0, 1), phones.keys)
        // A radio HAL before 1.6: width and PCI only, no RAT, channel or band.
        assertEquals(listOf(ShellCarrier(primary = true, rat = null, pci = 110, arfcn = null, band = null, bandwidthKhz = 20_000)), phones.getValue(0).carriers)
        val link = phones.getValue(0).links!!.single()
        assertEquals(0, link.id)
        assertEquals("CONNECTED", link.state)
        assertEquals("internet", link.apn)
        assertEquals("o2 Internet", link.name)
        assertEquals(listOf("mms", "hipri", "default", "xcap"), link.types)
        assertEquals("EDGE", link.network)
        assertEquals("rmnet_data1", link.iface)
        assertEquals("192.0.2.153", link.ipv4)
        assertEquals("2001:db8:8:9d8f:f772:5adb:f7e7:466b", link.ipv6)
        assertEquals(listOf("198.51.100.17", "198.51.100.18", "2001:db8:0:40ff::aaaa", "2001:db8:0:40ff::bbbb"), link.dns)
        assertEquals(1500, link.mtu)
        assertNull(link.qci)
        assertNull(link.failCause)
        assertEquals(emptyList<ShellCarrier>(), phones.getValue(1).carriers)
        assertEquals(emptyList<Any>(), phones.getValue(1).links)
    }

    @Test
    fun android16ConnectionsWithQosAndARefusedOne() {
        val apn = "[ApnSetting] IMS, 2953, 25501, ims, , null, , , , 0, ims, IPV4V6, IPV4V6, true, 2, true, 0, 0, 0, 0, 0, SPN, , false, LTE|NR, , 0, 1, -1"
        val internet = "[ApnSetting] Internet, 2951, 25501, internet, , null, , , , 0, default | supl, IPV4V6, IP, true, 0, true, 0, 0, 0, 0, 0, SPN, , false, , , 0, 1, -1"
        val links = RegistryDump.links(
            "{Pair{1 $internet}= state: CONNECTED, transport: WWAN, id: 1, netId: 105, network type: LTE_CA, APN Setting: $internet, " +
                "link properties: {InterfaceName: rmnet1 LinkAddresses: [ 192.0.2.7/29 ] DnsAddresses: [ /198.51.100.1 ] Domains: null MTU: 1410 Routes: [ 0.0.0.0/0 -> 192.0.2.1 rmnet1 mtu 1410 ] " +
                "Stacked: [[ {InterfaceName: v4-rmnet1 LinkAddresses: [ 192.0.0.4/32 ] DnsAddresses: [ ] Domains: null MTU: 0 Routes: [ ]} ]]}, " +
                "default QoS: EpsQos { qosClassId=9 downlink=Bandwidth { maxBitrateKbps=0 guaranteedBitrateKbps=0} uplink=Bandwidth { maxBitrateKbps=0 guaranteedBitrateKbps=0}}, " +
                "fail cause: NONE, network validation status: UNSUPPORTED, " +
                "Pair{1 $apn}= state: CONNECTED, transport: WWAN, id: 2, netId: 106, network type: LTE_CA, APN Setting: $apn, " +
                "link properties: {InterfaceName: rmnet2 LinkAddresses: [ 2001:db8::5/64 ] DnsAddresses: [ ] Domains: null MTU: 1500 PcscfAddresses: [ /2001:db8:1::10,/2001:db8:1::11 ] Routes: [ ]}, " +
                "default QoS: EpsQos { qosClassId=5 downlink=null uplink=null}, fail cause: NONE, network validation status: UNSUPPORTED, " +
                "Pair{1 [ApnSetting] MMS, 2952, 25501, mms, , null, , , , 0, mms, IP, IP, true, 0, true, 0, 0, 0, 0, 0, SPN, , false, , , 0, 1, -1}= state: DISCONNECTED, transport: WWAN, id: -1, netId: -1, " +
                "network type: UNKNOWN, APN Setting: [ApnSetting] MMS, 2952, 25501, mms, , null, , , , 0, mms, IP, IP, true, 0, true, 0, 0, 0, 0, 0, SPN, , false, , , 0, 1, -1, link properties: null, " +
                "default QoS: null, fail cause: SERVICE_OPTION_NOT_SUBSCRIBED, network validation status: UNSUPPORTED}",
        )
        assertEquals(listOf("internet", "ims", "mms"), links.map { it.apn })
        assertEquals(listOf("9", "5", null), links.map { it.qci })
        // Class 0 is none.
        val zero = "{Pair{1 $apn}= state: CONNECTED, transport: WWAN, id: 2, netId: 106, network type: LTE_CA, APN Setting: $apn, link properties: {InterfaceName: rmnet2 LinkAddresses: [ ] MTU: 1500 }, " +
            "default QoS: EpsQos { qosClassId=0 downlink=null uplink=null}, fail cause: NONE, network validation status: UNSUPPORTED}"
        assertNull(RegistryDump.links(zero).single().qci)
        assertEquals(listOf(false, false, null), links.map { it.nrQos })
        assertEquals(listOf("default", "supl"), links[0].types)
        // The stacked link's own name and width aren't the connection's.
        assertEquals("rmnet1", links[0].iface)
        assertEquals(1410, links[0].mtu)
        assertEquals("192.0.2.7", links[0].ipv4)
        assertEquals(listOf("2001:db8:1::10", "2001:db8:1::11"), links[1].pcscf)
        assertEquals("2001:db8::5", links[1].ipv6)
        assertEquals("DISCONNECTED", links[2].state)
        assertEquals("SERVICE_OPTION_NOT_SUBSCRIBED", links[2].failCause)
        assertNull(links[2].network)
    }

    @Test
    fun aConnectionNeverMadeIsLeftOut() {
        val apn = "[ApnSetting] MMS, 2952, 25501, mms, , null, , , , 0, mms, IP, IP, true, 0, true, 0, 0, 0, 0, 0, SPN, , false, , , 0, 1, -1"
        assertEquals(emptyList<Any>(), RegistryDump.links("{Pair{1 $apn}= state: DISCONNECTED, transport: WWAN, id: -1, network type: UNKNOWN, APN Setting: $apn, link properties: null, fail cause: NONE}"))
    }

    @Test
    fun android11ListsAConnectionByUseWithNumbers() {
        val apn = "[ApnSettingV7] Internet, 2951, 25501, internet, , , , , , -1, default | supl, IP, IP, true, 0, false, 0, 0, 0, 0, , , false, 0, 0, -1, -1"
        val properties = "{InterfaceName: rmnet_data0 LinkAddresses: [ 192.0.2.9/30 ] DnsAddresses: [ /198.51.100.1,/198.51.100.2 ] Domains: null MTU: 1500 Routes: [ ]}"
        val links = RegistryDump.links(
            "{17=Data Connection state: 2, Network type: 13, APN types: default|supl, APN: internet, Link properties: $properties, Fail cause: NONE, Apn Setting: $apn, " +
                "2=Data Connection state: 0, Network type: 0, APN types: mms, APN: , Link properties: null, Fail cause: NONE, Apn Setting: null}",
        )
        val link = links.single()
        assertEquals("CONNECTED", link.state)
        assertEquals("LTE", link.network)
        assertEquals("internet", link.apn)
        assertEquals("192.0.2.9", link.ipv4)
        assertEquals(listOf("default", "supl"), link.types)
    }

    @Test
    fun android10HasOneConnectionAPhone() {
        val phones = RegistryDump.parse(
            """
              Phone Id=0
                mDataConnectionState=2
                mPreciseDataConnectionState=Data Connection state: 2, Network type: 13, APN types: default|supl, APN: internet, Link properties: {InterfaceName: rmnet_data0 LinkAddresses: [ 192.0.2.9/30 ] DnsAddresses: [ /198.51.100.1 ] Domains: null MTU: 1500 Routes: [ ]}, Fail cause: NONE
              Phone Id=1
                mDataConnectionState=0
                mPreciseDataConnectionState=Data Connection state: 0, Network type: 0, APN types: , APN: , Link properties: null, Fail cause: NONE
            """.trimIndent(),
        )
        val link = phones.getValue(0).links!!.single()
        assertEquals(listOf("CONNECTED", "internet", "LTE", "192.0.2.9", "rmnet_data0"), listOf(link.state, link.apn, link.network, link.ipv4, link.iface))
        assertEquals(listOf("default", "supl"), link.types)
        assertEquals(emptyList<Any>(), phones.getValue(1).links)
    }

    @Test
    fun android8HasTheDefaultConnectionAPhoneAndTheLastChangeApart() {
        // Real lines from a Helio A22 (Android 8.1), addresses changed.
        val phones = RegistryDump.parse(
            """
              Phone Id=0
                mDataConnectionState=2
                mDataConnectionLinkProperties={InterfaceName: ccmni0 LinkAddresses: [2001:db8:b982:e0b2::2/64,]  Routes: [::/0 -> :: ccmni0,] DnsAddresses: [2001:db8:7ff:0:10:74:210:221,2001:db8:7ff:0:10:74:210:222,] Domains: null MTU: 1500 TcpBufferSizes: 2097152,4194304,8388608,262144,524288,1048576}
              Phone Id=1
                mDataConnectionState=0
                mDataConnectionLinkProperties={InterfaceName: ccmni2 LinkAddresses: [2001:db8:72ab:8c04:3a07:2725:8e66:a5d2/64,]  Routes: [::/0 -> :: ccmni2,] DnsAddresses: [] Domains: null MTU: 1500 TcpBufferSizes: 2097152,4194304,8388608,262144,524288,1048576}
              mConnectedApns=[[default], []]
              mPreciseDataConnectionState=Data Connection state: 2, Network type: 13, APN type: ims, APN: ims, Change reason: connected, Link properties: {InterfaceName: ccmni2 LinkAddresses: [2001:db8:72ab:8c04:3a07:2725:8e66:a5d2/64,]  Routes: [::/0 -> :: ccmni2,] DnsAddresses: [] Domains: null MTU: 1500 TcpBufferSizes: 2097152,4194304,8388608,262144,524288,1048576}, Fail cause: 
            """.trimIndent(),
        )
        val link = phones.getValue(0).links!!.single()
        assertEquals(listOf("CONNECTED", "ccmni0", "2001:db8:b982:e0b2::2"), listOf(link.state, link.iface, link.ipv6))
        assertEquals(listOf("2001:db8:7ff:0:10:74:210:221", "2001:db8:7ff:0:10:74:210:222"), link.dns)
        assertEquals(listOf("default"), link.types)
        assertNull(link.apn)
        // The last change, printed after the phones, belongs to none: phone 1 has no default connection.
        assertEquals(emptyList<Any>(), phones.getValue(1).links)
        assertNull(phones.getValue(0).carriers)
    }

    @Test
    fun carriersWithBandsAndChannelsAndAndroid11Names() {
        val now = RegistryDump.carriers(
            "[{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=20000,mCellBandwidthUplinkKhz=20000,mNetworkType=LTE,mFrequencyRange=MID,mDownlinkChannelNumber=1300,mUplinkChannelNumber=19300,mContextIds=[1, 2],mPhysicalCellId=429,mBand=3,mDownlinkFrequency=1815000,mUplinkFrequency=1720000}, " +
                "{mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=10000,mCellBandwidthUplinkKhz=0,mNetworkType=LTE,mFrequencyRange=MID,mDownlinkChannelNumber=3350,mUplinkChannelNumber=2147483647,mContextIds=[1],mPhysicalCellId=429,mBand=7,mDownlinkFrequency=2680000,mUplinkFrequency=0}, " +
                "{mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=80000,mCellBandwidthUplinkKhz=80000,mNetworkType=NR,mFrequencyRange=HIGH,mDownlinkChannelNumber=643296,mUplinkChannelNumber=643296,mContextIds=[1],mPhysicalCellId=77,mBand=78,mDownlinkFrequency=3649440,mUplinkFrequency=3649440}]",
        )
        assertEquals(
            listOf(
                ShellCarrier(true, Rat.LTE, 429, 1300, 3, 20_000),
                ShellCarrier(false, Rat.LTE, 429, 3350, 7, 10_000),
                ShellCarrier(false, Rat.NR, 77, 643_296, 78, 80_000),
            ),
            now,
        )
        val android11 = RegistryDump.carriers(
            "[{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=15000,mRat=LTE,mFrequencyRange=2,mChannelNumber=2147483647,mContextIds=[0],mPhysicalCellId=12}, " +
                "{mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=5000,mRat=LTE,mFrequencyRange=1,mChannelNumber=6300,mContextIds=[0],mPhysicalCellId=2147483647}]",
        )
        assertEquals(listOf(ShellCarrier(true, Rat.LTE, 12, null, null, 15_000), ShellCarrier(false, Rat.LTE, null, 6300, null, 5_000)), android11)
        // 2G and 3G carriers, and a missing list.
        assertEquals(emptyList<ShellCarrier>(), RegistryDump.carriers("[{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=5000,mNetworkType=HSPA+,mPhysicalCellId=3}]"))
        assertEquals(emptyList<ShellCarrier>(), RegistryDump.carriers("null"))
    }

    // ── The carriers beside Android's cells ─────────────────────────────

    private fun sim(vararg cells: RadioCell, mode: NetworkMode = NetworkMode.LTE) = SimRadio(1, 0, "Test", mode, cells.toList())

    @Test
    fun aNeighbourTheRadioAggregatesBecomesASecondaryCellWithItsLevels() {
        val serving = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 429, arfcn = 1300, rsrp = -90.0)
        val neighbour = RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 429, arfcn = 3350, rsrp = -97.0)
        val other = RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 12, arfcn = 1300, rsrp = -101.0)
        val merged = sim(serving, neighbour, other).withCarriers(
            listOf(ShellCarrier(true, Rat.LTE, 429, 1300, 3, 20_000), ShellCarrier(false, Rat.LTE, 429, 3350, 7, 10_000), ShellCarrier(false, Rat.NR, 77, 643_296, 78, 80_000)),
        )
        assertEquals(NetworkMode.NR_NSA, merged.mode)
        assertEquals(20_000, merged.primary!!.bandwidthKhz)
        assertEquals(3, merged.primary!!.band)
        val (lte, nr) = merged.secondary.partition { it.rat == Rat.LTE }
        assertEquals(RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 429, arfcn = 3350, band = 7, bandwidthKhz = 10_000, rsrp = -97.0), lte.single())
        assertEquals(RadioCell(Rat.NR, CellRole.SECONDARY, pci = 77, arfcn = 643_296, band = 78, bandwidthKhz = 80_000), nr.single())
        assertEquals(listOf(other), merged.neighbours)
    }

    @Test
    fun aRadioThatNamesNoTechnologyAggregatesTheServingOne() {
        val serving = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 110, arfcn = 1444, bandwidthKhz = 15_000)
        val merged = sim(serving).withCarriers(listOf(ShellCarrier(true, null, 110, null, null, 20_000), ShellCarrier(false, null, 47, null, null, 10_000)))
        assertEquals(NetworkMode.LTE_CA, merged.mode)
        // Android's own serving-cell width stays.
        assertEquals(15_000, merged.primary!!.bandwidthKhz)
        assertEquals(listOf(RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 47, bandwidthKhz = 10_000)), merged.secondary)
    }

    @Test
    fun carriersLeftFromAnotherTechnologyChangeNothing() {
        val gsm = sim(RadioCell(Rat.GSM, CellRole.PRIMARY, pci = 31, arfcn = 1020), mode = NetworkMode.GSM)
        assertEquals(gsm, gsm.withCarriers(listOf(ShellCarrier(true, null, 110, null, null, 20_000), ShellCarrier(false, null, 47, null, null, 10_000))))
        val lte = sim(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 110, arfcn = 1444))
        assertEquals(lte, lte.withCarriers(emptyList()))
        assertEquals(lte, lte.withCarriers(null))
    }

    @Test
    fun aCarrierOfWidthAloneIsTheSecondaryCellAndroidHasAlready() {
        val serving = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 110, arfcn = 1444)
        val known = RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 47, arfcn = 3350, rsrp = -99.0)
        val merged = sim(serving, known, mode = NetworkMode.LTE_CA).withCarriers(listOf(ShellCarrier(true, Rat.LTE, null, null, null, 20_000), ShellCarrier(false, Rat.LTE, null, null, null, 10_000)))
        assertEquals(listOf(known.copy(bandwidthKhz = 10_000)), merged.secondary)
        assertEquals(20_000, merged.primary!!.bandwidthKhz)
    }

    @Test
    fun aCarrierOfZerosIsTheNrLegAndroidHasAlready() {
        // SM8550, Android 15, NSA (real line): the radio lists the NR leg as zeros, Android's cell list names it.
        val carriers = RegistryDump.carriers(
            "[{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=10000,mCellBandwidthUplinkKhz=0,mNetworkType=LTE_CA,mFrequencyRange=UNKNOWN,mDownlinkChannelNumber=0,mUplinkChannelNumber=0,mContextIds=[0, 1],mPhysicalCellId=273,mBand=0,mDownlinkFrequency=0,mUplinkFrequency=0}, " +
                "{mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=0,mCellBandwidthUplinkKhz=0,mNetworkType=NR,mFrequencyRange=UNKNOWN,mDownlinkChannelNumber=0,mUplinkChannelNumber=0,mContextIds=[1],mPhysicalCellId=0,mBand=0,mDownlinkFrequency=0,mUplinkFrequency=0}]",
        )
        assertEquals(listOf(ShellCarrier(true, Rat.LTE, 273, null, null, 10_000), ShellCarrier(false, Rat.NR, null, null, null, null)), carriers)
        val serving = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 273, arfcn = 1602, band = 3, rsrp = -80.0)
        val leg = RadioCell(Rat.NR, CellRole.SECONDARY, pci = 983, arfcn = 474_250, band = 40, rsrp = -96.0)
        val merged = sim(serving, leg, mode = NetworkMode.NR_NSA).withCarriers(carriers)
        assertEquals(listOf(leg), merged.secondary)
        // Without the leg in Android's list the blank still marks one: a cell with nothing known, not cell 0.
        val alone = sim(serving).withCarriers(carriers)
        assertEquals(NetworkMode.NR_NSA, alone.mode)
        assertEquals(listOf(RadioCell(Rat.NR, CellRole.SECONDARY)), alone.secondary)
        // With a width, PCI 0 is cell 0.
        assertEquals(
            listOf(ShellCarrier(false, Rat.NR, 0, null, null, 20_000)),
            RegistryDump.carriers("[{mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=20000,mNetworkType=NR,mDownlinkChannelNumber=0,mPhysicalCellId=0,mBand=0}]"),
        )
    }

    @Test
    fun shannonsNrCarrierByItsCentreIsTheCellAndroidHasBySsb() {
        // Pixel 9, Telekom NSA: the registry names n78 by the carrier centre (643666), Android's cell list names the NR
        // leg's primary by its SSB (641760).
        val carriers = RegistryDump.carriers(
            "[{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=20000,mCellBandwidthUplinkKhz=20000,mNetworkType=LTE,mFrequencyRange=MID,mDownlinkChannelNumber=1300,mUplinkChannelNumber=19300,mContextIds=[17, 18],mPhysicalCellId=429,mBand=3,mDownlinkFrequency=1815000,mUplinkFrequency=1720000}, " +
                "{mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=10000,mCellBandwidthUplinkKhz=10000,mNetworkType=NR,mFrequencyRange=LOW,mDownlinkChannelNumber=154570,mUplinkChannelNumber=143600,mContextIds=[17, 18],mPhysicalCellId=220,mBand=28,mDownlinkFrequency=772850,mUplinkFrequency=718000}, " +
                "{mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=20000,mCellBandwidthUplinkKhz=0,mNetworkType=NR,mFrequencyRange=MID,mDownlinkChannelNumber=432000,mUplinkChannelNumber=0,mContextIds=[17, 18],mPhysicalCellId=85,mBand=1,mDownlinkFrequency=2160000,mUplinkFrequency=0}, " +
                "{mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=90000,mCellBandwidthUplinkKhz=0,mNetworkType=NR,mFrequencyRange=HIGH,mDownlinkChannelNumber=643666,mUplinkChannelNumber=0,mContextIds=[17, 18],mPhysicalCellId=748,mBand=78,mDownlinkFrequency=3654990,mUplinkFrequency=0}]",
        )
        val serving = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 429, arfcn = 1300, band = 3, rsrp = -99.0)
        val leg = RadioCell(Rat.NR, CellRole.SECONDARY, pci = 748, arfcn = 641_760, band = 78, rsrp = -115.0)
        val merged = sim(serving, leg, mode = NetworkMode.NR_NSA).withCarriers(carriers)
        val nr = merged.secondary.filter { it.rat == Rat.NR }
        assertEquals(listOf(748, 220, 85), nr.map { it.pci })
        // The SSB channel stays (the frequency and GSCN shown are the SSB's); the width is the radio's.
        assertEquals(leg.copy(bandwidthKhz = 90_000), nr.first())
        // Another PCI's carrier on the same channel, and a neighbour with this PCI in another band, are other cells.
        val other = sim(serving, leg.copy(pci = 12), mode = NetworkMode.NR_NSA).withCarriers(carriers)
        assertEquals(4, other.secondary.count { it.rat == Rat.NR })
        val n1 = RadioCell(Rat.NR, CellRole.NEIGHBOUR, pci = 748, arfcn = 431_070, band = 1, rsrp = -110.0)
        val alone = sim(serving, n1, mode = NetworkMode.NR_NSA).withCarriers(carriers)
        assertEquals(n1, alone.neighbours.single())
        assertEquals(setOf(748, 220, 85), alone.secondary.filter { it.rat == Rat.NR }.map { it.pci }.toSet())
    }

    @Test
    fun aCarrierTheCellListDoesNotAggregateIsNotAdded() {
        // Pixel 9, Telekom, under load: root read B3 + B7 3050/146 + B8 3749/140 + B20 6400/55 and n1 85. Android's
        // cell list had the same LTE cells as SECONDARY_SERVING; the radio's carriers had B3 1444/386 instead of B7.
        val serving = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 429, arfcn = 1300, band = 3, rsrp = -97.0)
        val b7 = RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 146, arfcn = 3050, band = 7, bandwidthKhz = 20_000, rsrp = -123.0)
        val b8 = RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 140, arfcn = 3749, rsrp = -98.0)
        val b20 = RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 55, arfcn = 6400, rsrp = -104.0)
        val heard = RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 386, arfcn = 1444, rsrp = -112.0)
        val leg = RadioCell(Rat.NR, CellRole.SECONDARY, pci = 85, arfcn = 431_070, rsrp = -110.0)
        val merged = sim(serving, b7, b8, b20, heard, leg, mode = NetworkMode.NR_NSA).withCarriers(
            listOf(
                ShellCarrier(true, Rat.LTE, 429, 1300, 3, 20_000),
                ShellCarrier(false, Rat.LTE, 386, 1444, 3, 10_000),
                ShellCarrier(false, Rat.LTE, 140, 3749, 8, 10_000),
                ShellCarrier(false, Rat.LTE, 55, 6400, 20, 10_000),
                ShellCarrier(false, Rat.NR, 85, 431_070, 1, 20_000),
            ),
        )
        val (lte, nr) = merged.secondary.partition { it.rat == Rat.LTE }
        assertEquals(setOf(146, 140, 55), lte.map { it.pci }.toSet())
        assertEquals(b8.copy(band = 8, bandwidthKhz = 10_000), lte.single { it.pci == 140 })
        assertEquals(listOf(heard), merged.neighbours)
        assertEquals(listOf(leg.copy(band = 1, bandwidthKhz = 20_000)), nr)
        // A list without its own aggregated LTE cells (Snapdragon 750G): the radio's carriers define the aggregation.
        val bare = sim(serving, heard, mode = NetworkMode.LTE).withCarriers(listOf(ShellCarrier(true, Rat.LTE, 429, 1300, 3, 20_000), ShellCarrier(false, Rat.LTE, 386, 1444, 3, 10_000)))
        assertEquals(listOf(heard.copy(role = CellRole.SECONDARY, band = 3, bandwidthKhz = 10_000)), bare.secondary)
    }

    // ── The radio interface's log ───────────────────────────────────────

    private fun events(vararg lines: String): List<String> {
        val tracker = RadioLogEvents()
        return lines.flatMap { line -> tracker.on(RadioLog.parse(line)!!) }.map { "${it.phone} ${it.title}" + (it.detail?.let { detail -> ": $detail" } ?: "") }
    }

    @Test
    fun aLineOfAQualcommPhoneAndOfAndroidsOwnCode() {
        val qualcomm = RadioLog.parse("         1794955750.744  3011  3159 D RILJ    :  [1][UNSL]< UNSOL_NITZ_TIME_RECEIVED 26/11/17,21:57:47+04,00 [SUB1]")!!
        assertEquals(1_794_955_750_744, qualcomm.at)
        assertEquals(1, qualcomm.phone)
        assertFalse(qualcomm.request)
        assertEquals("UNSOL_NITZ_TIME_RECEIVED", qualcomm.name)
        assertEquals("26/11/17,21:57:47+04,00", qualcomm.rest)
        val own = RadioLog.parse("         1794955750.001  1820  1820 D RILJ    : [0585]> DEACTIVATE_DATA_CALL cid = 1 reason = 1 [PHONE0]")!!
        assertEquals(0, own.phone)
        assertTrue(own.request)
        assertEquals("cid = 1 reason = 1", own.rest)
        val request = RadioLog.parse("         1794955750.001  3011  3011 D RILJ    :  [0][0309]> SETUP_DATA_CALL,accessNetworkType=EUTRAN,isRoaming=false [SUB0]")!!
        assertEquals("SETUP_DATA_CALL", request.name)
        assertNull(RadioLog.parse("         1794955750.001  3011  3011 D RILJ    : setCellInfoListRate: 2147483647 [PHONE0]"))
        assertNull(RadioLog.parse("--------- beginning of radio"))
    }

    @Test
    fun theCarriersAsTheLogNamesThem() {
        // The Snapdragon 750G's real line; Android 11's registry has no carriers, so there the log is the only source.
        val line = RadioLog.parse(
            "         1794955750.744  3011  3159 D RILJ    :  [0][UNSL]< UNSOL_PHYSICAL_CHANNEL_CONFIG [{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=20000," +
                "mCellBandwidthUplinkKhz=0,mNetworkType=UNKNOWN,mFrequencyRange=LOW,mDownlinkChannelNumber=2147483647,mUplinkChannelNumber=2147483647,mContextIds=[0, 1]," +
                "mPhysicalCellId=110,mBand=0,mDownlinkFrequency=0,mUplinkFrequency=0}] [SUB0]",
        )!!
        assertEquals("UNSOL_PHYSICAL_CHANNEL_CONFIG", line.name)
        assertEquals(listOf(ShellCarrier(true, null, 110, null, null, 20_000)), RegistryDump.carriers(line.rest))
        val none = RadioLog.parse("         1794955750.744  1820  1903 D RILJ    : [UNSL]< UNSOL_PHYSICAL_CHANNEL_CONFIG [] [PHONE1]")!!
        assertEquals(1, none.phone)
        assertEquals(emptyList<ShellCarrier>(), RegistryDump.carriers(none.rest))
    }

    @Test
    fun theMisOwnAggregationBecomesASecondaryCell() {
        // o2: 20 MHz plus 10 MHz; the radio HAL (1.5) names neither band nor channel.
        val line = RadioLog.parse(
            "         1794952606.883  3011  3159 D RILJ    :  [0][UNSL]< UNSOL_PHYSICAL_CHANNEL_CONFIG [{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=20000," +
                "mCellBandwidthUplinkKhz=0,mNetworkType=LTE_CA,mFrequencyRange=MID,mDownlinkChannelNumber=2147483647,mUplinkChannelNumber=2147483647,mContextIds=[0, 1]," +
                "mPhysicalCellId=110,mBand=0,mDownlinkFrequency=0,mUplinkFrequency=0}, {mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=10000,mCellBandwidthUplinkKhz=0," +
                "mNetworkType=LTE_CA,mFrequencyRange=MID,mDownlinkChannelNumber=2147483647,mUplinkChannelNumber=2147483647,mContextIds=[0, 1],mPhysicalCellId=287,mBand=0," +
                "mDownlinkFrequency=0,mUplinkFrequency=0}] [SUB0]",
        )!!
        val carriers = RegistryDump.carriers(line.rest)
        assertEquals(listOf(ShellCarrier(true, Rat.LTE, 110, null, null, 20_000), ShellCarrier(false, Rat.LTE, 287, null, null, 10_000)), carriers)
        // Android lists the other carrier's cell as a neighbour on its own channel; the PCI makes it the SCell.
        val serving = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 110, arfcn = 1600, bandwidthKhz = 20_000, rsrp = -89.0)
        val same = RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 72, arfcn = 1600, rsrp = -99.0)
        val other = RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 287, arfcn = 6300, rsrp = -95.0)
        val merged = sim(serving, same, other).withCarriers(carriers)
        assertEquals(NetworkMode.LTE_CA, merged.mode)
        assertEquals(listOf(other.copy(role = CellRole.SECONDARY, bandwidthKhz = 10_000)), merged.secondary)
        assertEquals(listOf(same), merged.neighbours)
        // Not among Android's cells: the carrier as the radio describes it.
        assertEquals(listOf(RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 287, bandwidthKhz = 10_000)), sim(serving, same).withCarriers(carriers).secondary)
    }

    @Test
    fun registrationIsAnEventWhenItChanges() {
        fun reg(name: String, state: String, phone: Int = 0) =
            "         1794955750.744  3011  3159 D RILJ    :  [$phone][0171]< ${name}_REGISTRATION_STATE {.regState = $state, .rat = 14, .reasonForDenial = 0, .registeredPlmn = 26203, .cellIdentity = {...}} [SUB$phone]"
        assertEquals(
            listOf("0 PS_Registration: Searching", "0 PS_Registration: Home", "1 CS_Registration: Home"),
            events(
                // The first response only sets the state: no event. The request itself says nothing.
                reg("DATA", "REG_HOME"),
                "         1794955750.744  3011  3159 D RILJ    :  [0][0172]> DATA_REGISTRATION_STATE [SUB0]",
                reg("DATA", "REG_HOME"),
                reg("VOICE", "REG_HOME"),
                reg("DATA", "NOT_REG_MT_SEARCHING_OP"),
                reg("DATA", "REG_HOME"),
                reg("VOICE", "NOT_REG_MT_SEARCHING_OP", phone = 1),
                reg("VOICE", "REG_HOME", phone = 1),
            ),
        )
    }

    @Test
    fun aRefusalNamesTheNetworksCauseInBothInterfacesWords() {
        // Android 13+ (AIDL): numbers, "name: value".
        fun aidl(state: Int, denial: Int) =
            "         1794955750.744  1820  1903 D RILJ    : [0171]< DATA_REGISTRATION_STATE RegStateResult{regState: $state, rat: 14, reasonForDenial: $denial, cellIdentity: CellIdentity{}, registeredPlmn: 25501} [PHONE0]"
        assertEquals(
            listOf("0 PS_Registration: Denied, cause 15 (no suitable cells in tracking area)", "0 PS_Registration: Roaming"),
            events(aidl(1, 0), aidl(3, 15), aidl(5, 0)),
        )
        assertEquals(
            listOf("0 Registration_Failure: cause 11 (PLMN not allowed), PLMN 25503"),
            events("         1794955750.744  1820  1903 D RILJ    : [UNSL]< UNSOL_REGISTRATION_FAILED CellIdentityLte:{...} chosenPlmn=25503 domain=2 causeCode=11 additionalCauseCode=2147483647 [PHONE0]"),
        )
    }

    @Test
    fun dataCallsSetUpRefusedAndTakenDown() {
        val head = "         1794955750.744  3011  3159 D RILJ    : "
        assertEquals(
            listOf(
                "0 Data_Call_Setup: cid 0",
                "0 Data_Call_Setup: cid 3, rmnet_data3",
                "0 Data_Call_Setup_Failure: 33 (service option not subscribed)",
                "0 Data_Call_Setup_Failure: service option not subscribed",
                "0 Data_Call_Setup_Failure: RIL error 2",
                "0 Data_Call_Deactivation: cid 1",
                "0 Data_Call_Deactivation: cid 2, radio off",
            ),
            events(
                // The Snapdragon 750G's real line: addresses masked and run into the interface name.
                "$head [0][0795]< SETUP_DATA_CALL DataCallResponse: { cause=0 retry=-1 cid=0 linkStatus=2 protocolType=0 ifname=rmnet_data11x.12x.10x.15x/30] dnses=[/6x.10x.12x.1x gateways=[/192.0.2.154] pcscf=[] mtu=1500} [SUB0]",
                "$head[0796]< SETUP_DATA_CALL DataCallResponse: { cause=NONE retry=-1 cid=3 linkStatus=2 protocolType=0 ifname=rmnet_data3 addresses=[192.0.2.9/30] dnses=[] gateways=[] pcscf=[] mtu=1500} [PHONE0]",
                "$head[0797]< SETUP_DATA_CALL DataCallResponse: { cause=33 retry=-1 cid=-1 linkStatus=0 protocolType=0 ifname= addresses=[] dnses=[] gateways=[] pcscf=[] mtu=0} [PHONE0]",
                "$head[0798]< SETUP_DATA_CALL DataCallResponse: { cause=SERVICE_OPTION_NOT_SUBSCRIBED retry=-1 cid=-1 linkStatus=0 protocolType=0 ifname= addresses=[]} [PHONE0]",
                "$head[0799]< SETUP_DATA_CALL error 2 [PHONE0]",
                "$head[0800]> SETUP_DATA_CALL,accessNetworkType=EUTRAN,isRoaming=false,allowRoaming=true [PHONE0]",
                "$head [0][0585]> DEACTIVATE_DATA_CALL cid = 1 reason = 1 [SUB0]",
                "$head [0][0585]< DEACTIVATE_DATA_CALL  [SUB0]",
                "$head[0586]> DEACTIVATE_DATA_CALL cid = 2 reason = 2 [PHONE0]",
            ),
        )
    }

    @Test
    fun theRadioTheNetworksTimeAndTheModem() {
        val head = "         1794955750.744  3011  3159 D RILJ    :  [0][UNSL]<"
        assertEquals(
            listOf("0 Radio_Off", "0 Radio_On", "0 NITZ: 26/11/17,21:57:47+04,00", "0 Modem_Restart: Modem Reset", "0 IMS_Deregistered", "0 IMS_Registered"),
            events(
                "$head UNSOL_RESPONSE_RADIO_STATE_CHANGED radioStateChanged: 10 [SUB0]",
                "$head UNSOL_RESPONSE_RADIO_STATE_CHANGED radioStateChanged: 0 [SUB0]",
                "$head UNSOL_RESPONSE_RADIO_STATE_CHANGED radioStateChanged: 10 [SUB0]",
                "$head UNSOL_NITZ_TIME_RECEIVED 26/11/17,21:57:47+04,00 [SUB0]",
                "$head UNSOL_MODEM_RESTART Modem Reset [SUB0]",
                "         1794955750.744  3011  3159 D RILJ    :  [0][0210]< IMS_REGISTRATION_STATE {1, 1} [SUB0]",
                "         1794955750.744  3011  3159 D RILJ    :  [0][0211]< IMS_REGISTRATION_STATE {0, 1} [SUB0]",
                "         1794955750.744  3011  3159 D RILJ    :  [0][0212]< IMS_REGISTRATION_STATE {1, 1} [SUB0]",
            ),
        )
        // Every parsed kind has its name in the follower's quick filter.
        for (name in listOf("DATA_REGISTRATION_STATE", "VOICE_REGISTRATION_STATE", "IMS_REGISTRATION_STATE", "SETUP_DATA_CALL", "DEACTIVATE_DATA_CALL")) {
            assertTrue(name, RadioLogEvents.NAMES.any { it in name })
        }
    }

    // ── A Pixel's radio interface (AIDL, Android 17) ─────────────────────

    @Test
    fun aPixelsImsConnectionOnAndroid17() {
        // The Pixel 9's real entry (Android 17), addresses changed.
        val apn = "[ApnSetting] ims, 2103, 26202, ims, , null, , null, null, 0, ims, IPV4V6, IPV4V6, true, 0, false, 0, 0, 0, 0, 0, null, , false, LTE|IWLAN|LTE_CA|NR, UNKNOWN, 0, -1, -1, false, 3, 961, false, UNEDITED"
        val link = RegistryDump.links(
            "{Pair{1 $apn}= state: CONNECTED, transport: WWAN, id: 2, netId: 274, network type: LTE, APN Setting: $apn, link properties: {InterfaceName: rmnet1 " +
                "LinkAddresses: [ 2001:db8:736b:9038:7666:9628:d47d:255a/64 ] DnsAddresses: [ ] PcscfAddresses: [ /2001:db8:400:524::1f,/2001:db8:400:567::1c ] Domains: null MTU: 1500 " +
                "TcpBufferSizes: 2097152,6291456,16777216,512000,2097152,8388608 Routes: [ ::/0 -> :: rmnet1 mtu 1500 ]}, default QoS: EpsQos { qosClassId=5 downlink=Bandwidth { " +
                "maxBitrateKbps=-1 guaranteedBitrateKbps=-1} uplink=Bandwidth { maxBitrateKbps=-1 guaranteedBitrateKbps=-1}}, fail cause: NONE(0x0), network validation status: UNSUPPORTED}",
        ).single()
        assertEquals(listOf("ims", "5", "LTE", "rmnet1", "2001:db8:736b:9038:7666:9628:d47d:255a"), listOf(link.apn, link.qci, link.network, link.iface, link.ipv6))
        assertEquals(false, link.nrQos)
        assertEquals(listOf("ims"), link.types)
        assertEquals(listOf("2001:db8:400:524::1f", "2001:db8:400:567::1c"), link.pcscf)
        assertNull(link.failCause)
    }

    @Test
    fun aPixelsInternetConnectionOnSaCarriesA5qi() {
        // Android 17's QoS text in SA as the registry prints it; the APN and addresses are made up.
        val apn = "[ApnSetting] Internet, 2101, 00101, internet, , null, , null, null, 0, default | supl, IPV4V6, IPV4V6, true, 0, false, 0, 0, 0, 0, 0, null, , false, LTE|NR, UNKNOWN, 0, -1, -1, false, 3, 961, false, UNEDITED"
        val link = RegistryDump.links(
            "{Pair{1 $apn}= state: CONNECTED, transport: WWAN, id: 1, netId: 273, network type: NR, APN Setting: $apn, link properties: {InterfaceName: rmnet0 " +
                "LinkAddresses: [ 2001:db8:64d0:511c::1/64,192.0.2.15/32 ] DnsAddresses: [ /2001:db8:0:300::53 ] Domains: null MTU: 1500 Routes: [ ]}, " +
                "default QoS: NrQos { fiveQi=9 downlink=Bandwidth { maxBitrateKbps=-1 guaranteedBitrateKbps=-1} uplink=Bandwidth { maxBitrateKbps=-1 guaranteedBitrateKbps=-1} " +
                "qosFlowId=9 averagingWindowMs=0}, fail cause: NONE(0x0), network validation status: UNSUPPORTED}",
        ).single()
        assertEquals(listOf("internet", "9", "NR"), listOf(link.apn, link.qci, link.network))
        assertEquals(true, link.nrQos)
    }

    @Test
    fun aPixelsRegistrationAndItsRefusalByName() {
        // The Pixel 9's real lines, cell identity truncated.
        fun reg(state: String, denial: String) =
            "         1794986689.186  2524  2715 D RILJ    : [8996]< DATA_REGISTRATION_STATE RegStateResult{regState: $state, rat: LTE, reasonForDenial: $denial, " +
                "cellIdentity: CellIdentity.lte(CellIdentityLte{mcc: 262, mnc: 01, ci: 26881280, pci: 429, tac: 1498, earfcn: 1300, bandwidth: 20000}), registeredPlmn: 26201} [PHONE1]"
        assertEquals(
            listOf("1 PS_Registration: Denied, PLMN not allowed", "1 PS_Registration: Home"),
            events(reg("REG_HOME", "NONE"), reg("REG_DENIED", "PLMN_NOT_ALLOWED"), reg("REG_HOME", "NONE")),
        )
    }

    @Test
    fun aPixelsDataCallsAndTheirQualityOfService() {
        val head = "         1794986518.101  2524  3045 D RILJ    : "
        val call = "SetupDataCallResult{cause: NONE, suggestedRetryTime: -1, cid: 18, active: 2, type: IPV6, ifname: rmnet17, addresses: [LinkAddress{address: 2001:db8:9303:a02c::2/64, " +
            "addressProperties: 0, deprecationTime: -1, expirationTime: -1}], dnses: [2001:db8:7ff:0:10:74:210:221], gateways: [::], pcscf: [2001:db8:403:3007::10], mtuV4: 1500, mtuV6: 1500, " +
            "defaultQos: Qos.eps(EpsQos{qci: 5, downlink: QosBandwidth{maxBitrateKbps: -1, guaranteedBitrateKbps: -1}, uplink: QosBandwidth{maxBitrateKbps: -1, guaranteedBitrateKbps: -1}}), " +
            "qosSessions: [QosSession{qosSessionId: 7, qos: Qos.eps(EpsQos{qci: 1, downlink: QosBandwidth{maxBitrateKbps: 64, guaranteedBitrateKbps: 41}, uplink: QosBandwidth{maxBitrateKbps: 64, " +
            "guaranteedBitrateKbps: 41}}), qosFilters: []}], handoverFailureMode: 2, pduSessionId: 6, sliceInfo: null, trafficDescriptors: []}"
        val calls = DataCallQos.parse("[$call] [convertToString]")
        assertEquals(listOf(18), calls.map { it.cid })
        assertEquals("5", calls.single().qci)
        assertEquals(false, calls.single().nrQos)
        assertEquals(listOf(com.efira.app.modem.QosFlow(7, "1", 64, 41, 64, 41, nrQos = false)), calls.single().flows)
        val nr = DataCallQos.parse("[SetupDataCallResult{cause: NONE, cid: 3, defaultQos: Qos.nr(NrQos{fiveQi: 9, downlink: QosBandwidth{maxBitrateKbps: 0, guaranteedBitrateKbps: 0}}), qosSessions: []}]")
        assertEquals("9", nr.single().qci)
        assertEquals(true, nr.single().nrQos)
        // A Galaxy's radio names no class for some connections and writes 0.
        val none = DataCallQos.parse("[SetupDataCallResult{cause: NONE, cid: 4, defaultQos: Qos.eps(EpsQos{qci: 0, downlink: QosBandwidth{maxBitrateKbps: 0, guaranteedBitrateKbps: 0}}), qosSessions: []}]")
        assertNull(none.single().qci)
        assertNull(none.single().nrQos)
        assertEquals(
            listOf("1 Data_Call_Setup: cid 18, rmnet17", "1 Data_Call_Setup_Failure: service option not subscribed"),
            events(
                "$head[9001]< SETUP_DATA_CALL $call [PHONE1]",
                "$head[9002]< SETUP_DATA_CALL SetupDataCallResult{cause: SERVICE_OPTION_NOT_SUBSCRIBED, suggestedRetryTime: -1, cid: -1, active: 0, type: IP, ifname: , addresses: []} [PHONE1]",
            ),
        )
    }

    // ── Link estimate, modem activity, QoS ──────────────────────────────

    @Test
    fun theModemsEstimateOfTheLink() {
        // The Snapdragon 750G's real line.
        assertEquals(21_320 to 13, RegistryDump.capacity("[{mType=2, mDownlinkCapacityKbps=21320, mUplinkCapacityKbps=13}]"))
        // The whole link's figure wins over the primary group's; an unestimated side is null.
        assertEquals(90_000 to null, RegistryDump.capacity("[{mType=0, mDownlinkCapacityKbps=50000, mUplinkCapacityKbps=7000}, {mType=2, mDownlinkCapacityKbps=90000, mUplinkCapacityKbps=-1}]"))
        assertNull(RegistryDump.capacity("[]"))
        assertNull(RegistryDump.capacity("[{mType=2, mDownlinkCapacityKbps=-1, mUplinkCapacityKbps=-1}]"))
        val phones = RegistryDump.parse("Phone Id=0\n  mLinkCapacityEstimateList=[{mType=2, mDownlinkCapacityKbps=21320, mUplinkCapacityKbps=13}]\nPhone Id=1\n  mLinkCapacityEstimateList=[]")
        assertEquals(21_320 to 13, phones.getValue(0).capacity)
        assertNull(phones.getValue(1).capacity)
    }

    @Test
    fun theWholeLinksEstimateBesideNr() {
        // The Pixel 9's (radio AIDL): Android reports the LTE group as the whole minus NR, and NR separately.
        assertEquals(
            119_737 to 248_000,
            RegistryDump.capacity("[{mType=0, mDownlinkCapacityKbps=119737, mUplinkCapacityKbps=4800}, {mType=1, mDownlinkCapacityKbps=0, mUplinkCapacityKbps=243200}]"),
        )
        assertEquals(36_683 to 14_400, RegistryDump.capacity("[{mType=0, mDownlinkCapacityKbps=36683, mUplinkCapacityKbps=14400}, {mType=1, mDownlinkCapacityKbps=0, mUplinkCapacityKbps=0}]"))
        // NR not estimated: the primary's is the whole; the whole not estimated: nothing was split off.
        assertEquals(50_000 to 7_000, RegistryDump.capacity("[{mType=0, mDownlinkCapacityKbps=50000, mUplinkCapacityKbps=7000}, {mType=1, mDownlinkCapacityKbps=-1, mUplinkCapacityKbps=-1}]"))
        assertEquals(null to 7_000, RegistryDump.capacity("[{mType=0, mDownlinkCapacityKbps=-1, mUplinkCapacityKbps=7000}, {mType=1, mDownlinkCapacityKbps=30000, mUplinkCapacityKbps=0}]"))
    }

    @Test
    fun theEstimateComesInTheRadioLogToo() {
        val line = RadioLog.parse(
            "         1795011481.779  2524  3045 D RILJ    : [UNSL]< UNSOL_LCE_INFO_RECV [{mType=0, mDownlinkCapacityKbps=119737, mUplinkCapacityKbps=4800}, " +
                "{mType=1, mDownlinkCapacityKbps=0, mUplinkCapacityKbps=243200}] [PHONE1]",
        )!!
        assertEquals(1, line.phone)
        assertEquals(119_737 to 248_000, RegistryDump.capacity(line.rest))
    }

    @Test
    fun anEstimateIsOnlyASimsWhoseDataIsOn() {
        // The Pixel 9's dump with mobile data moved to SIM 2: SIM 1 keeps its last estimate in the registry.
        val phones = RegistryDump.parse(
            """
              Phone Id=0
                mDataConnectionState=0
                mLinkCapacityEstimateList=[{mType=0, mDownlinkCapacityKbps=36683, mUplinkCapacityKbps=14400}, {mType=1, mDownlinkCapacityKbps=0, mUplinkCapacityKbps=0}]
              Phone Id=1
                mDataConnectionState=2
                mLinkCapacityEstimateList=[{mType=0, mDownlinkCapacityKbps=52149, mUplinkCapacityKbps=4800}, {mType=1, mDownlinkCapacityKbps=0, mUplinkCapacityKbps=0}]
            """.trimIndent(),
        )
        assertEquals(false, phones.getValue(0).dataOn)
        assertEquals(true, phones.getValue(1).dataOn)
        val estimates = LinkEstimates()
        phones.forEach { (phone, state) -> estimates.registry(phone, state) }
        assertNull(estimates[0])
        assertEquals(52_149 to 4_800, estimates[1])
        // A log line for SIM 1 while its data is off doesn't bring it back.
        estimates.log(0, "[{mType=0, mDownlinkCapacityKbps=1000, mUplinkCapacityKbps=100}]")
        assertNull(estimates[0])
        // The dump omits the connection state (as older releases do): the estimate is taken.
        estimates.registry(2, ShellPhone(null, null, 5_000 to 500))
        assertEquals(5_000 to 500, estimates[2])
    }

    @Test
    fun anEstimateLeftFromBeforeWaitsForTheModemsNext() {
        val estimates = LinkEstimates()
        val old = 36_683 to 14_400
        estimates.registry(0, ShellPhone(null, null, old, dataOn = false))
        // Data returns to the SIM: the registry still has the old figure, which isn't taken.
        estimates.registry(0, ShellPhone(null, null, old, dataOn = true))
        assertNull(estimates[0])
        estimates.registry(0, ShellPhone(null, null, old, dataOn = true))
        assertNull(estimates[0])
        // The modem's next figure, from the registry or the log.
        estimates.registry(0, ShellPhone(null, null, 40_000 to 9_600, dataOn = true))
        assertEquals(40_000 to 9_600, estimates[0])
        estimates.registry(0, ShellPhone(null, null, old, dataOn = false))
        estimates.registry(0, ShellPhone(null, null, old, dataOn = true))
        assertNull(estimates[0])
        estimates.log(0, "[{mType=0, mDownlinkCapacityKbps=36683, mUplinkCapacityKbps=14400}]")
        assertEquals(old, estimates[0])
        // A connection already up when reading starts: its figure is all there is.
        val fresh = LinkEstimates()
        fresh.registry(1, ShellPhone(null, null, old, dataOn = true))
        assertEquals(old, fresh[1])
    }

    @Test
    fun theModemsAccountOfItsTime() {
        // The Snapdragon 750G's real answer (Android 12), and Android 13's, which counts per RAT.
        val mi = ModemActivity.parse("ModemActivityInfo{ mTimestamp=882431 mSleepTimeMs=6634 mIdleTimeMs=5032 mTxTimeMs[]=[0, 0, 0, 1194, 2] mRxTimeMs=5565}")!!
        assertEquals(listOf(0L, 0L, 0L, 1194L, 2L), mi.txMs)
        assertEquals(listOf(5565L, 5032L, 6634L), listOf(mi.rxMs, mi.idleMs, mi.sleepMs))
        val later = ModemActivity.parse(
            "ModemActivityInfo{ mTimestamp=900000 mSleepTimeMs=9000 mIdleTimeMs=6000 mActivityStatsTechSpecificInfo=[{mRat=UNKNOWN,mFrequencyRange=UNKNOWN,mTxTimeMs[]=[0, 0, 100, 1200, 2],mRxTimeMs=5600}, " +
                "{mRat=NR,mFrequencyRange=MID,mTxTimeMs[]=[10, 0, 0, 300, 0],mRxTimeMs=400}]}",
        )!!
        assertEquals(listOf(10L, 0L, 100L, 1500L, 2L), later.txMs)
        assertEquals(6000L, later.rxMs)
        // Counted from boot: the difference is the modem's activity in between.
        val span = ModemActivity.between(mi, later)!!
        assertEquals(listOf(10L, 0L, 100L, 306L, 0L), span.txMs)
        assertEquals(listOf(435L, 968L, 2366L), listOf(span.rxMs, span.idleMs, span.sleepMs))
        // An answer that restarted counting is the span itself; no earlier answer, or no time passed, gives none.
        assertEquals(mi.txMs, ModemActivity.between(later, mi)!!.txMs)
        assertNull(ModemActivity.between(null, mi))
        assertNull(ModemActivity.between(mi, mi))
        assertNull(ModemActivity.parse("ModemActivityInfo{ mTimestamp=1 }"))
    }

    @Test
    fun theQualityOfServiceOfEachDataCall() {
        val calls = DataCallQos.parse(
            "[DataCallResponse: { cause=NONE retry=-1 cid=1 linkStatus=2 protocolType=2 ifname=rmnet1 addresses=[192.0.2.7/29] dnses=[] gateways=[] pcscf=[] mtu=1410 mtuV4=1410 mtuV6=1410 " +
                "handoverFailureMode=legacy pduSessionId=0 defaultQos=EpsQos { qosClassId=9 downlink=Bandwidth { maxBitrateKbps=0 guaranteedBitrateKbps=0} uplink=Bandwidth { maxBitrateKbps=0 guaranteedBitrateKbps=0}} " +
                "qosBearerSessions=[] sliceInfo=null trafficDescriptors=[]}, " +
                "DataCallResponse: { cause=NONE retry=-1 cid=2 linkStatus=2 protocolType=2 ifname=rmnet2 addresses=[2001:db8::5/64] dnses=[] gateways=[] pcscf=[2001:db8:1::10] mtu=1500 mtuV4=0 mtuV6=1500 " +
                "handoverFailureMode=legacy pduSessionId=0 defaultQos=EpsQos { qosClassId=5 downlink=Bandwidth { maxBitrateKbps=0 guaranteedBitrateKbps=0} uplink=Bandwidth { maxBitrateKbps=0 guaranteedBitrateKbps=0}} " +
                "qosBearerSessions=[QosBearerSession{ qosBearerSessionId=7 qos=EpsQos { qosClassId=1 downlink=Bandwidth { maxBitrateKbps=64 guaranteedBitrateKbps=41} uplink=Bandwidth { maxBitrateKbps=64 guaranteedBitrateKbps=41}} " +
                "qosBearerFilterList=[QosBearerFilter{ localAddresses=[2001:db8::5/128] remoteAddresses=[] localPort=PortRange { start=50010 end=50010} precedence=10}]}] sliceInfo=null trafficDescriptors=[]}, " +
                "DataCallResponse: { cause=NONE retry=-1 cid=3 linkStatus=2 protocolType=2 ifname=rmnet3 addresses=[] dnses=[] gateways=[] pcscf=[] mtu=1500 mtuV4=1500 mtuV6=1500 handoverFailureMode=legacy " +
                "pduSessionId=1 defaultQos=NrQos { fiveQi=9 downlink=Bandwidth { maxBitrateKbps=0 guaranteedBitrateKbps=0} uplink=Bandwidth { maxBitrateKbps=0 guaranteedBitrateKbps=0} qosFlowId=1 averagingWindowMs=0} " +
                "qosBearerSessions=[] sliceInfo=null trafficDescriptors=[]}]",
        )
        assertEquals(listOf(1, 2, 3), calls.map { it.cid })
        assertEquals(listOf("9", "5", "9"), calls.map { it.qci })
        assertEquals(listOf(false, false, true), calls.map { it.nrQos })
        assertEquals(listOf(com.efira.app.modem.QosFlow(7, "1", 64, 41, 64, 41, nrQos = false)), calls[1].flows)
        assertEquals(emptyList<Any>(), calls[0].flows)
        // A radio HAL before 1.6 (the Snapdragon 750G's real line): the calls, without a QCI.
        val old = DataCallQos.parse("[DataCallResponse: { cause=0 retry=-1 cid=1 linkStatus=2 protocolType=1 ifname=rmnet_data1 mtu=1500 handoverFailureMode=legacy pduSessionId=0 defaultQos=null qosBearerSessions=[] sliceInfo=null}]")
        assertEquals(listOf(1), old.map { it.cid })
        assertNull(old.single().qci)
        assertNull(old.single().nrQos)
        assertEquals(emptyList<Any>(), DataCallQos.parse("cid = 1 reason = 1"))
    }

    // ── Into the log and back ───────────────────────────────────────────

    @Test
    fun theLinksStatisticsAndABearersFlowsGoThroughTheLogsRecords() {
        val stats = com.efira.app.modem.ShellStats(21_320, 13, listOf(0, 0, 100, 306, 0), 435, 968, 2366)
        assertEquals(stats, (QcDecode.log(ShellLogs.stats(1, 5_000, 1, stats)) as com.efira.app.modem.qc.ShellStatsLog).stats)
        assertEquals(4175L, stats.spanMs)
        val bare = com.efira.app.modem.ShellStats(downKbps = 90_000)
        assertEquals(bare, (QcDecode.log(ShellLogs.stats(2, 5_000, 2, bare)) as com.efira.app.modem.qc.ShellStatsLog).stats)
        val link = com.efira.app.modem.DataLink(2, "CONNECTED", "ims", "IMS", qci = "5", flows = listOf(com.efira.app.modem.QosFlow(7, "1", 64, 41, 64, 41), com.efira.app.modem.QosFlow(8, "2")))
        assertEquals(listOf(link), (QcDecode.log(ShellLogs.links(3, 6_000, 1, listOf(link))) as ShellLinks).links)
        // Whether a class is a 5QI goes through as well; unknown stays unknown.
        val sa = link.copy(qci = "9", nrQos = true, flows = listOf(com.efira.app.modem.QosFlow(7, "1", 64, 41, 64, 41, nrQos = true), com.efira.app.modem.QosFlow(8, "2", nrQos = false)))
        assertEquals(listOf(sa), (QcDecode.log(ShellLogs.links(4, 6_000, 1, listOf(sa))) as ShellLinks).links)
        // The processor keeps each SIM's newest and reports it once.
        val processor = com.efira.app.modem.ModemProcessor(com.efira.app.modem.asn1.MessageDecoder { throw java.io.IOException() })
        val changes = processor.onLogs(listOfNotNull(QcDecode.log(ShellLogs.stats(4, 7_000, 1, stats)), QcDecode.log(ShellLogs.stats(5, 7_000, 2, bare))))
        assertEquals(mapOf(0 to stats, 1 to bare), changes.shell)
        assertNull(processor.onLogs(listOfNotNull(QcDecode.log(ShellLogs.event(6, 8_000, 1, "NITZ", null)))).shell)
    }

    @Test
    fun anEventAndTheConnectionsGoThroughTheLogsRecords() {
        val event = QcDecode.log(ShellLogs.event(7, 5_000, 2, "PS_Registration", "Denied, cause 15")) as ShellEvent
        assertEquals(7L, event.number)
        assertEquals(5_000L, event.at)
        assertEquals(2, event.sim)
        val shown = EventTracker { null }.on(event).single()
        assertEquals(listOf<Any?>(1, "PS_Registration", "Denied, cause 15"), listOf(shown.slot, shown.title, shown.detail))
        assertNull((QcDecode.log(ShellLogs.event(8, 5_000, 1, "Radio_Off", null)) as ShellEvent).detail)

        val links = RegistryDump.links(
            "{Pair{1 [ApnSetting] IMS, 2953, 25501, ims, , null, , , , 0, ims, IPV4V6, IPV4V6, true}= state: CONNECTED, transport: WWAN, id: 2, network type: LTE, " +
                "APN Setting: [ApnSetting] IMS, 2953, 25501, ims, , null, , , , 0, ims, IPV4V6, IPV4V6, true, link properties: {InterfaceName: rmnet2 LinkAddresses: [ 2001:db8::5/64 ] " +
                "DnsAddresses: [ ] Domains: null MTU: 1500 PcscfAddresses: [ /2001:db8:1::10 ] Routes: [ ]}, default QoS: EpsQos { qosClassId=5 downlink=null uplink=null}, fail cause: NONE}",
        )
        val back = QcDecode.log(ShellLogs.links(9, 6_000, 1, links)) as ShellLinks
        assertEquals(links, back.links)
        val tracker = SessionTracker()
        assertTrue(tracker.on(back))
        // The same list again is no change.
        assertFalse(tracker.on(back))
        assertEquals(links, tracker.of(0)!!.links)
        assertTrue(tracker.on(QcDecode.log(ShellLogs.links(10, 7_000, 1, emptyList())) as ShellLinks))
        assertEquals(emptyList<Any>(), tracker.of(0)!!.links)
    }

    @Test
    fun phoneDumpCarriersFallbackAndLocalLogsStop() {
        val dump = """
            Phone 0:
              mPhoneId=0
              mPhysicalChannelConfigs=[{connectionStatus=1, networkType=13, earfcn=1300, pci=123, band=3, bandwidth=20}, {connectionStatus=2, networkType=20, nrArfcn=641760, pci=42, band=78, cellBandwidthDownlinkKhz=100000}]
            Phone 1:
              mPhoneId=1
              mPhysicalChannelConfigs=[]
            Local Logs:
              Phone 0:
              mPhysicalChannelConfigs=[{connectionStatus=1, networkType=13, earfcn=9999, pci=99, band=1, bandwidth=5}]
        """.trimIndent()
        val parsed = PhoneDump.parseCarriers(dump)
        assertEquals(setOf(0, 1), parsed.keys)
        assertEquals(
            listOf(
                ShellCarrier(primary = true, rat = Rat.LTE, pci = 123, arfcn = 1300, band = 3, bandwidthKhz = 20_000),
                ShellCarrier(primary = false, rat = Rat.NR, pci = 42, arfcn = 641760, band = 78, bandwidthKhz = 100_000),
            ),
            parsed[0],
        )
        assertEquals(emptyList<ShellCarrier>(), parsed[1])
    }
}
