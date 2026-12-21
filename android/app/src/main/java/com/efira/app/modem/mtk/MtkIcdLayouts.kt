package com.efira.app.modem.mtk

import com.efira.app.modem.mtk.MtkNrLayouts.Field
import com.efira.app.modem.mtk.MtkNrLayouts.Layout

/**
 * Where a MediaTek modem's ICD logs keep the fields the app reads, per version, like [MtkNrLayouts] (the logcode's top
 * four bits are the technology: 2 IMS, 7 LTE, 9 NR). The versions a Dimensity 8400 writes are checked against its own
 * log (MtkNr's and MtkLte's tests mark them); the others on no phone. In that log PDCP and IP throughputs sit on whole
 * words (a 64-bit one at 64, not 40), and the physical configuration's version 33 equals 32.
 *
 * A line is "versions | fields read once | how the records repeat | a record's fields [| how its parts repeat | a
 * part's fields]", a field "name@bit+width", the bit counted from the body's first byte (the version), the first
 * record's and its first part's. Records: "count's bit+width x stride"; "* x stride" as many as the body holds;
 * "x base+part*bit+width" a stride growing with the record's own part count. A name prefix ("UL ", "DL ", "M1 ") is
 * the log section it belongs to; "S " an SCell's; "S1 " and "S2 " the serving cell's last two raw samples, the newest
 * second (version 8). Neighbours come as measuring occasions, each a 32-bit count and its cells: only the
 * first one's are laid out ("occasions" is how many; MtkNr.read walks them all).
 */
internal object MtkIcdLayouts {
    const val LTE_SERVING = 0x7001
    const val LTE_NEIGHBOUR = 0x7002
    const val LTE_UL = 0x7003
    const val LTE_RACH = 0x7006
    const val LTE_TB0 = 0x7007
    const val LTE_TB1 = 0x7008
    const val LTE_DCI = 0x700A
    const val LTE_PBCH = 0x700C
    const val LTE_PDSCH = 0x700D
    const val LTE_PUCCH = 0x7012
    const val LTE_CSF = 0x7013
    const val LTE_PUSCH = 0x7014
    const val LTE_CSF_PUSCH = 0x7016
    const val LTE_CONFIG = 0x7018
    const val LTE_RX = 0x701A
    const val LTE_MAC_DL = 0x7080
    const val LTE_MAC_UL = 0x7081
    const val LTE_RACH_LATENCY = 0x7082
    const val LTE_RLC_DL = 0x7086
    const val LTE_RLC_UL = 0x7087
    const val LTE_PDCP_DL = 0x708B
    const val LTE_IP_DL = 0x7090
    const val LTE_IP_UL = 0x7091
    const val LTE_SERVING_INFO = 0x7100
    const val LTE_SIB_READ = 0x7104
    const val LTE_CA = 0x7105
    const val LTE_RACH_TRY = 0x7581
    const val LTE_RACH_REASON = 0x7582
    const val LTE_RACH_CONFIG = 0x7585
    const val LTE_RRC_STATE = 0x7602
    const val NR_NEIGHBOUR = 0x9002
    const val NR_RACH = 0x9006
    const val NR_SRS = 0x9008
    const val NR_DCI = 0x9009
    const val NR_PDCCH = 0x900C
    const val NR_PUCCH = 0x900E
    const val NR_PUSCH = 0x9011
    const val NR_ANTENNA = 0x9013
    const val NR_CONFIG = 0x9014
    const val NR_CSIRS = 0x9016
    const val NR_DMRS = 0x9019
    const val NR_RSSI = 0x9021
    const val NR_SSB_RX = 0x9022
    const val NR_TRS_RX = 0x9023
    const val NR_TPC = 0x9025
    const val NR_TIMING_ERROR = 0x9029
    const val NR_FREQUENCY = 0x9030
    const val NR_SYNC_BEAM = 0x9033
    const val NR_PUSCH_STATS = 0x9037
    const val NR_MAC_DL = 0x9080
    const val NR_MAC_UL = 0x9081
    const val NR_RACH_LATENCY = 0x9082
    const val NR_MAC_UL_STATS = 0x9085
    const val NR_RLC_DL = 0x90AA
    const val NR_RLC_UL = 0x90AB
    const val NR_PDCP_DL = 0x90D4
    const val NR_PDCP_UL = 0x90D5
    const val NR_LTE_CELLS = 0x9102
    const val NR_HEADROOM = 0x9500
    const val NR_TIMING = 0x9506
    const val NR_RACH_START = 0x9580
    const val NR_RACH_TRY = 0x9581
    const val NR_MAC_TA = 0x9584
    const val NR_DRX = 0x9588
    const val NR_SERVING_EVENT = 0x9601
    const val NR_RRC_STATE = 0x9602
    const val NR_SCG_FAILURE = 0x960F
    const val NR_PAGING = 0x9617

    private val parsed = HashMap<Int, Map<Int, Layout>>()

    /** The layout of [code]'s [version]; null for one with no layout. */
    fun layout(code: Int, version: Int): Layout? = synchronized(parsed) { parsed.getOrPut(code) { TABLES[code]?.let(::parse).orEmpty() } }[version]

    /** Every version laid out of [code] (for the tests). */
    fun versions(code: Int): Set<Int> {
        layout(code, 0)
        return synchronized(parsed) { parsed.getValue(code).keys }
    }

    /** Every log laid out. */
    val codes: Set<Int> get() = TABLES.keys

    private fun field(text: String): Field = text.split('+').let { (bit, width) -> Field(bit.toInt(), width.toInt()) }

    private fun fields(text: String): Map<String, Field> =
        text.split(';').map { it.trim() }.filter { it.isNotEmpty() }.associate { it.substringBeforeLast('@') to field(it.substringAfterLast('@')) }

    private fun parse(table: String): Map<Int, Layout> {
        val out = HashMap<Int, Layout>()
        // The first line is the log's name.
        for (line in table.trim().lines().drop(1)) {
            val parts = line.split('|').map { it.trim() }
            val once = fields(parts.getOrElse(1) { "" })
            val records = fields(parts.getOrElse(3) { "" })
            val nested = fields(parts.getOrElse(5) { "" })
            val (counted, step) = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.split(" x") ?: listOf("", "0")
            val layout = Layout(
                once + records + nested,
                count = counted.takeIf { it.isNotEmpty() && it != "*" }?.let(::field),
                stride = step.substringBefore('+').toInt(),
                records = records.keys,
                endless = counted == "*",
                partStride = parts.getOrNull(4)?.removePrefix("y")?.toIntOrNull() ?: 0,
                partCount = step.substringAfter('*', "").takeIf { it.isNotEmpty() }?.let(::field),
                parts = nested.keys,
            )
            for (version in parts[0].split(',')) out[version.toInt()] = layout
        }
        return out
    }

    private val TABLES: Map<Int, String> = mapOf(
        0x7001 to """
            EL1 Serving Cell Measurement
            1 | PCI@8+9; Carrier type@17+3; EARFCN@32+16 | 59+5 x192 | RSRP@96+16; RSRP RX0@112+16; RSRP RX1@128+16; RSRQ@144+8; RSRQ RX0@152+8; RSRQ RX1@160+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; RSSI@176+16
            2 | PCI@8+9; Carrier type@17+3; EARFCN@32+16 | 59+5 x256 | RSRP@96+16; RSRP RX0@112+16; RSRP RX1@128+16; RSRQ@144+8; RSRQ RX0@152+8; RSRQ RX1@160+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; RSSI@176+16
            3 | PCI@8+9; Carrier type@17+3; EARFCN@32+17 | 59+5 x256 | RSRP@96+16; RSRP RX0@112+16; RSRP RX1@128+16; RSRQ@144+8; RSRQ RX0@152+8; RSRQ RX1@160+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; RSSI@176+16
            4 | PCI@8+9; Carrier type@17+3; EARFCN@32+17 | 59+5 x256 | RSRP@96+16; RSRP RX0@112+16; RSRP RX1@128+16; RSRQ@144+8; RSRQ RX0@152+8; RSRQ RX1@160+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; Dl Bandwidth@91+3; RSSI@176+16
            5 | PCI@8+9; Carrier type@17+3; EARFCN@32+17 | 59+5 x288 | RSRP@96+16; RSRP RX0@112+16; RSRP RX1@128+16; RSRQ@144+8; RSRQ RX0@152+8; RSRQ RX1@160+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; Dl Bandwidth@91+3; RSSI@176+16
            6 | PCI@8+9; Carrier type@17+3; EARFCN@32+17 | 59+5 x352 | RSRP@96+16; RSRP RX0@112+16; RSRP RX1@128+16; RSRQ@144+8; RSRQ RX0@152+8; RSRQ RX1@160+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; Dl Bandwidth@91+3; RSSI@176+16
            7 | PCI@8+9; Carrier type@17+3; EARFCN@32+17 | 59+5 x352 | RSRP@128+16; RSRP RX0@144+16; RSRP RX1@160+16; RSRQ@104+8; RSRQ RX0@112+8; RSRQ RX1@120+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; Dl Bandwidth@88+3; RSSI@176+16
            8 | PCI@8+9; Carrier type@17+3; EARFCN@32+17 | 59+5 x768 | RSRP@128+16; RSRP RX0@144+16; RSRP RX1@160+16; RSRQ@104+8; RSRQ RX0@112+8; RSRQ RX1@120+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; Dl Bandwidth@88+3; RSSI@176+16; S1 RSRP@464+16; S1 SINR@592+8; S1 SINR RX0@600+8; S1 SINR RX1@608+8; S2 RSRP@672+16; S2 SINR@800+8; S2 SINR RX0@808+8; S2 SINR RX1@816+8
            9,10 | PCI@8+9; Carrier type@17+3; EARFCN@32+17 | 59+5 x768 | RSRP@128+16; RSRP RX0@144+16; RSRP RX1@160+16; RSRQ@104+8; RSRQ RX0@112+8; RSRQ RX1@120+8; SINR@224+8; SINR RX0@232+8; SINR RX1@240+8; BAND@248+8; Dl Bandwidth@88+3; RSSI@176+16; S1 RSRP@464+16; S1 SINR@592+8; S1 SINR RX0@600+8; S1 SINR RX1@608+8; S2 RSRP@672+16; S2 SINR@800+8; S2 SINR RX0@808+8; S2 SINR RX1@816+8
        """,
        0x7002 to """
            EL1 Neighbor Cell Measurement
            1 | EARFCN@8+16; occasions@32+5 | 64+3 x160 | PCI@96+9; RSRP@128+16; RSRQ@176+8
            2 | EARFCN@8+17; occasions@32+5 | 64+3 x160 | PCI@96+9; RSRP@128+16; RSRQ@176+8
            3 | EARFCN@8+17; occasions@32+5 | 64+3 x192 | PCI@96+9; RSRP@128+16; RSRQ@176+8; SNR@264+8
            4,5 | EARFCN@8+17; occasions@32+5 | 64+3 x256 | PCI@96+9; RSRP@128+16; RSRQ@176+8; SNR@264+8
            6 | EARFCN@8+17; occasions@32+5 | 64+3 x480 | PCI@96+9; RSRP@128+16; RSRQ@176+8; SNR@264+8
        """,
        0x7003 to """
            EL1 UL Throughput
            1,2 | Serving Cell Index@22+3; UL throughput@32+32
            3,4,5 | Serving Cell Index@22+3; UL throughput@32+32; UL BLER@64+7
        """,
        0x7006 to """
            EL1 RACH Info
            1 | M1 Msg1 valid@32+1; M1 ZadOff Sequence Number@33+10; M1 Cyclic Shift@43+10; M1 PRACH TX power Actual@64+16; M1 Prach Config@80+6; M2 Msg2 valid@96+1; M2 RNTI Value@99+16; M2 Timing_Advance_valid@115+1; M2 Timing Advance Value@116+11; M3 Msg3 valid@160+1; M3 MCS@161+5; M3 Start RB@168+7; M3 Number of RB@175+7; M3 Msg3 SFN@198+10; M3 Msg3 subframe number@208+4; M3 HARQ ID@212+3; M4 Msg4 valid@224+1; M4 Contention decoding result@225+1
            2 | M1 Msg1 valid@32+1; M1 ZadOff Sequence Number@33+10; M1 Cyclic Shift@43+10; M1 PRACH TX power Actual@64+16; M1 Prach Config@80+6; M1 Prach SFN@96+10; M1 Prach subframe number@106+6; M2 Msg2 valid@128+1; M2 RNTI Value@131+16; M2 Timing_Advance_valid@147+1; M2 Timing Advance Value@148+11; M2 msg2 SFN@174+10; M2 msg2 subframe number@184+3; M3 Msg3 valid@192+1; M3 MCS@193+5; M3 Start RB@200+7; M3 Number of RB@207+7; M3 Msg3 SFN@230+10; M3 Msg3 subframe number@240+4; M3 HARQ ID@244+3; M4 Msg4 valid@256+1; M4 Contention decoding result@257+1; M4 msg4 SFN@258+10; M4 msg4 subframe number@268+3
            3 | M1 Msg1 valid@32+1; M1 ZadOff Sequence Number@33+10; M1 Cyclic Shift@43+10; M1 PRACH TX power Actual@64+16; M1 Prach Config@80+6; M1 Prach SFN@96+10; M1 Prach subframe number@106+6; M1 Pathloss@120+8; M2 Msg2 valid@128+1; M2 RNTI Value@131+16; M2 Timing_Advance_valid@147+1; M2 Timing Advance Value@148+11; M2 msg2 SFN@174+10; M2 msg2 subframe number@184+3; M3 Msg3 valid@192+1; M3 MCS@193+5; M3 Start RB@200+7; M3 Number of RB@207+7; M3 Msg3 SFN@230+10; M3 Msg3 subframe number@240+4; M3 HARQ ID@244+3; M4 Msg4 valid@256+1; M4 Contention decoding result@257+1; M4 msg4 SFN@258+10; M4 msg4 subframe number@268+3
            4 | M1 Msg1 valid@32+1; M1 ZadOff Sequence Number@33+10; M1 Cyclic Shift@43+10; M1 PRACH TX power Actual@64+16; M1 Prach Config@80+6; M1 Prach SFN@96+10; M1 Prach subframe number@106+6; M1 Pathloss@120+8; M2 Msg2 valid@128+1; M2 RNTI Value@131+16; M2 Timing_Advance_valid@147+1; M2 Timing Advance Value@148+11; M2 msg2 SFN@174+10; M2 msg2 subframe number@184+4; M3 Msg3 valid@192+1; M3 MCS@193+5; M3 Start RB@200+7; M3 Number of RB@207+7; M3 Msg3 SFN@230+10; M3 Msg3 subframe number@240+4; M3 HARQ ID@244+3; M4 Msg4 valid@256+1; M4 Contention decoding result@257+1; M4 msg4 SFN@258+10; M4 msg4 subframe number@268+4
            5 | M1 Msg1 valid@32+1; M1 ZadOff Sequence Number@33+10; M1 Cyclic Shift@43+10; M1 PRACH TX power Actual@64+16; M1 PRACH TX power Target@80+16; M1 Prach Config@96+6; M1 Prach SFN@112+10; M1 Prach subframe number@122+6; M1 Pathloss@136+8; M2 Msg2 valid@160+1; M2 RNTI Value@163+16; M2 Timing_Advance_valid@179+1; M2 Timing Advance Value@180+11; M2 msg2 SFN@206+10; M2 msg2 subframe number@216+4; M3 Msg3 valid@224+1; M3 MCS@225+5; M3 Start RB@232+7; M3 Number of RB@239+7; M3 Msg3 SFN@262+10; M3 Msg3 subframe number@272+4; M3 HARQ ID@276+3; M4 Msg4 valid@320+1; M4 Contention decoding result@321+1; M4 msg4 SFN@322+10; M4 msg4 subframe number@332+4
        """,
        0x7007 to """
            EL1 MIMO PDSCH Throughput TB0
            1 | Serving Cell Index@22+3; MIMO PDSCH Throughput0@32+32
            2 | Serving Cell Index@22+3; MIMO PDSCH Throughput0@32+32; DL BLER0@64+7; DL TB Number0@71+10
            3,4 | Serving Cell Index@22+3; MIMO PDSCH Throughput0@32+32; DL BLER0@64+7; DL TB Number0@78+10
        """,
        0x7008 to """
            EL1 MIMO PDSCH Throughput TB1
            1 | Serving Cell Index@22+3; MIMO PDSCH Throughput1@32+32
            2 | Serving Cell Index@22+3; MIMO PDSCH Throughput1@32+32; DL BLER1@64+7; DL TB Number1@71+10
            3,4 | Serving Cell Index@22+3; MIMO PDSCH Throughput1@32+32; DL BLER1@64+7; DL TB Number1@78+10
        """,
        0x700A to """
            EL1 DCI Info
            1 |  | 8+5 x224 | Serving Cell Index@49+3; UL UL Grant Valid@64+1; UL MCS IDX@65+5; UL NUM RB@79+7; UL Modulation type@86+2; UL TBS Size@99+15; UL Hopping flag@114+1
            2,3 |  | 8+5 x256 | Serving Cell Index@49+3; UL UL Grant Valid@96+1; UL MCS IDX@97+5; UL NUM RB@111+7; UL Modulation type@118+2; UL TBS Size@131+15; UL Hopping flag@146+1
        """,
        0x700C to """
            EL1 PBCH Decoding Results
            1,2 | | 27+5 x64 | Serving Cell ID@32+9; CRC Result@41+1; Transmit Antenna Config@50+3
            3 | | 27+5 x96 | Serving Cell ID@32+9; CRC Result@41+1; Transmit Antenna Config@50+3
            4 | | 27+5 x96 | Serving Cell ID@32+9; CRC Result@41+1; Transmit Antenna Config@51+3
        """,
        0x700D to """
            EL1 PDSCH Decoding Results
            1 | Serving Cell ID@11+9; TM@25+4 | 32+5 x64+96*126+2 | Carrier Index@78+3; Number of RBs@85+7; RNTI Type@96+3 | y96 | CRC Result@128+1; TB Size@132+16; MCS@148+5; Codeword Index@177+1; ReTx Number@193+3
            2 | Serving Cell ID@11+9; TM@25+4 | 32+5 x64+96*126+2 | Carrier Index@78+3; Number of RBs@85+7; RNTI Type@96+3 | y96 | CRC Result@128+1; TB Size@132+16; MCS@148+5; Modulation Scheme@196+2; Codeword Index@177+1; ReTx Number@193+3
            3,4 | Serving Cell ID@11+9; TM@25+4 | 32+5 x64+96*126+2 | Carrier Index@78+3; Number of RBs@85+7; RNTI Type@96+3; DL Layer@115+3 | y96 | CRC Result@128+1; TB Size@132+16; MCS@148+5; Modulation Scheme@196+2; Codeword Index@177+1; ReTx Number@193+3
            5,6 | Serving Cell ID@11+9; TM@25+4 | 32+5 x64+96*116+2 | Carrier Index@78+3; Number of RBs@85+7; RNTI Type@92+3; DL Layer@112+3 | y96 | CRC Result@128+1; TB Size@132+16; MCS@148+5; Modulation Scheme@196+2; Codeword Index@177+1; ReTx Number@193+3
        """,
        0x7012 to """
            EL1 PUCCH Power Control
            1 | Carrier Index@17+3 | 27+5 x0 | Power@96+8; Path Loss@56+8
            2,3 | Carrier Index@17+3 | 27+5 x0 | Power@96+8; Path Loss@64+8
        """,
        0x7013 to """
            EL1 PUCCH CSF
            1,2 |  | 8+5 x64 | Reporting Type@48+3; Rank Indicator@61+2; CQI Codeword 0@64+4; CQI Codeword 1@68+4; Wideband PMI@72+4; Carrier Index@76+3
        """,
        0x7014 to """
            EL1 PUSCH Report
            1 | Serving Cell ID@8+9; Carrier Index@17+3 | 27+5 x160 | Modulation Order@46+2; TB Size@48+16; Number of RBs@106+7; Power@160+8; Path Loss@64+8; ReTx Index@128+5; Frequency Hopping@78+2
            2 | Serving Cell ID@8+9; Carrier Index@17+3 | 27+5 x160 | Modulation Order@46+2; TB Size@48+16; Number of RBs@106+7; Power@160+8; Path Loss@64+8; ReTx Index@128+5; Frequency Hopping@78+2; UL Layer@133+1
            3,4 | Serving Cell ID@8+9; Carrier Index@17+3 | 27+5 x192 | Modulation Order@46+2; TB Size@48+16; Number of RBs@106+7; Power@160+8; Path Loss@64+8; ReTx Index@128+5; Frequency Hopping@78+2; UL Layer@133+1
            5 | Serving Cell ID@8+9; Carrier Index@17+3 | 27+5 x176 | Modulation Order@46+2; TB Size@48+16; Number of RBs@112+7; IMCS@136+5; Power@144+8; Path Loss@64+8; ReTx Index@128+5; Frequency Hopping@78+2; UL Layer@133+1
        """,
        0x7016 to """
            EL1 PUSCH CSF
            1 |  | 8+5 x256 | Rank Indicator@49+2; Wideband CQI Codeword 0@51+4; Wideband CQI Codeword 1@55+4; Carrier Index@84+3
        """,
        0x7018 to """
            EL1 Physical Configuration
            1 | Serving Cell ID@13+9; EARFCN@32+16; Downlink Bandwidth@48+3; Carrier Index@51+3; Transmission Mode@192+4
            2 | Serving Cell ID@13+9; EARFCN@32+16; Downlink Bandwidth@48+3; Carrier Index@51+3; Transmission Mode@224+4
            3,4,5,6 | Serving Cell ID@13+9; EARFCN@32+17; Downlink Bandwidth@49+3; Carrier Index@52+3; Transmission Mode@224+4
        """,
        0x701A to """
            EL1 Measurement MIMO Rx Avg Information
            1 | Carrier type@8+3; DL RSRP RX0@32+16; DL RSRP RX1@48+16; DL RSRP RX2@64+16; DL RSRP RX3@80+16; DL SINR RX0@160+16; DL SINR RX1@176+16; DL SINR RX2@192+16; DL SINR RX3@208+16; DL RSRQ RX0@224+16; DL RSRQ RX1@240+16; DL RSRQ RX2@256+16; DL RSRQ RX3@272+16
            2 | Carrier type@8+3; DL RSRP RX0@32+16; DL RSRP RX1@48+16; DL RSRP RX2@64+16; DL RSRP RX3@80+16; DL SINR RX0@176+16; DL SINR RX1@192+16; DL SINR RX2@208+16; DL SINR RX3@224+16; DL RSRQ RX0@256+16; DL RSRQ RX1@272+16; DL RSRQ RX2@288+16; DL RSRQ RX3@304+16
        """,
        0x7080 to """
            EL2 MAC Throughput DL
            1,2,3 | EMAC Throughput DL@32+32
        """,
        0x7081 to """
            EL2 MAC Throughput UL
            1,2,3 | EMAC Throughput UL@32+32
        """,
        0x7082 to """
            EL2 MAC RACH Latency
            1 | Msg2 Latency@32+32; Rach Delay@64+32
        """,
        0x7086 to """
            EL2 RLC Throughput DL
            1 | DL RB Rcv Bits@32+32
        """,
        0x7087 to """
            EL2 RLC Throughput UL
            1 | UL RB Tx Bits@32+32
        """,
        0x708B to """
            EL2 PDCP Throughput DL
            1,2 | PDCP Throughput DL@32+32
        """,
        0x7090 to """
            EL2 IP Throughput DL
            1 | IP Throughput DL@32+32
            2 | IP Throughput DL@64+64
        """,
        0x7091 to """
            EL2 IP Throughput UL
            1 | IP Throughput UL@32+32
        """,
        0x7100 to """
            ERRC Serving Cell Info
            1,2,3,4 | ServIndex@8+8; Freq Band Indicator@16+16; Serv Earfcn@32+32; MCC@64+16; MNC@80+16; NUM of MNC Digits@96+8; DL Bandwidth@104+8; Tracking Area Code@144+16; Cell ID@224+32
            5,7,8,9,10 | ServIndex@8+8; Freq Band Indicator@16+16; Serv Earfcn@32+32; MCC@64+16; MNC@80+16; NUM of MNC Digits@96+8; DL Bandwidth@104+8; Tracking Area Code@144+16; Cell ID@224+32; PCI@256+16
            6 | ServIndex@8+8; Freq Band Indicator@16+16; Serv Earfcn@32+32; DL Bandwidth@64+8; Tracking Area Code@112+16; Cell ID@192+32; PCI@224+16; MCC@288+16; MNC@304+16; NUM of MNC Digits@320+8
        """,
        0x7105 to """
            ERRC CA Config Info
            1 | Enable@8+8 | 24+8 x96 | Earfcn@128+32; Physical Cell ID@160+16; Freq Band Indicator@176+16; DL Bandwidth@192+8; DL State@200+8
            2 | Enable@8+8 | 24+8 x160 | Earfcn@160+32; Physical Cell ID@192+16; Freq Band Indicator@208+16; DL Bandwidth@224+8; DL State@232+8; UL Earfcn@128+32
            3 | Enable@8+8 | 24+8 x192 | Earfcn@160+32; Physical Cell ID@192+16; Freq Band Indicator@208+16; DL Bandwidth@224+8; DL State@232+8; scell index@320+8; UL Earfcn@288+32
        """,
        0x7581 to """
            EL2 MAC RACH Attempt Event
            1,2 | Rach Attempt Counter@8+8; Rach Result@16+3; Contention Based@19+1; Preamble Index@22+6; Msg3 Grant@32+20; TA Value@52+11; RAR Success@63+1; Temporary CRNTI@64+16; Physical Cell ID@80+16; Earfcn@96+16; Backoff Time@112+10; RA RNTI@122+6; Msg3 Grant Size@240+16
        """,
        0x7582 to """
            EL2 MAC RACH Attempt Reason Event
            1 | UE CRNTI@8+16; Reason@28+3; Contention@31+1
        """,
        0x7585 to """
            EL2 MAC RACH Configuration Event
            1 | Pmax@32+8; Step Power@16+8; Max Preamble Attempts@24+8; Preamble Initial Power@8+8; Delta Preamble Power Msg 3@40+8; Contention Resolution Timer Value@48+7; Max Retx Msg3@60+4; Group A Preamble Index@64+6; Group B Preamble Index@70+6; Rar Window Size@82+4
            2 | Pmax@8+8; Step Power@16+8; Max Preamble Attempts@24+8; Preamble Initial Power@32+8; Delta Preamble Power Msg 3@40+8; Contention Resolution Timer Value@48+7; Max Retx Msg3@60+4; Group A Preamble Index@64+6; Group B Preamble Index@70+6; Rar Window Size@82+4
        """,
        0x7602 to """
            ERRC State Change Event
            1,2,3,4 | RRC State@8+8; RRC State Change Cause@16+8
        """,
        0x9002 to """
            NL1 Neighbor Cell Measurement
            1,2,3 | NARFCN@8+22; occasions@42+5 | 64+5 x224 | PCI@96+10; SSB Index@106+8; RSRP@128+16; RSRQ@192+8; SINR@288+8
            4 | NARFCN@8+22; occasions@42+5 | 64+5 x224 | PCI@96+10; SSB Index@106+8; Band@114+9; RSRP@128+16; RSRQ@192+8; SINR@288+8
            5 | NARFCN@8+22; occasions@43+5 | 64+5 x224 | PCI@96+10; SSB Index@106+8; Band@114+9; RSRP@128+16; RSRQ@192+8; SINR@288+8
            6 | NARFCN@8+22; occasions@43+5 | 64+5 x320 | PCI@96+10; SSB Index@106+8; Band@114+9; RSRP@128+16; RSRQ@192+8; SINR@288+8
        """,
        0x9006 to """
            NL1 RACH Info
            1,2 | Carrier Index@28+3; ssb index@32+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@107+8; M1 PRACH TX power@128+16; M2 Msg2 valid@160+1; M2 RAR SFN@161+10; M2 RAR Subframe@171+4; M2 RNTI Type@179+1; M2 RNTI Value@192+16; M2 Timing_Advance_valid@208+1; M2 Timing Advance Value@209+11
            3 | Carrier Index@28+3; ssb index@32+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@107+8; M1 PRACH TX power@128+16; M2 Msg2 valid@160+1; M2 RAR SFN@161+10; M2 RAR Subframe@171+4; M2 RNTI Type@179+1; M2 RNTI Value@192+16; M2 Timing_Advance_valid@208+1; M2 Timing Advance Value@209+12
            4 | Carrier Index@28+3; ssb index@32+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@107+8; M1 PRACH TX power@128+16; M1 Pathloss@144+8; M2 Msg2 valid@160+1; M2 RAR SFN@161+10; M2 RAR Subframe@171+4; M2 RNTI Type@179+1; M2 RNTI Value@192+16; M2 Timing_Advance_valid@208+1; M2 Timing Advance Value@209+12
            5 | Carrier Index@28+3; ssb index@32+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@107+8; M1 PRACH TX power@128+16; M1 Pathloss@144+8; M2 Msg2 valid@192+1; M2 RAR SFN@193+10; M2 RAR Subframe@203+4; M2 RNTI Type@211+1; M2 RNTI Value@224+16; M2 Timing_Advance_valid@240+1; M2 Timing Advance Value@241+12
            6 | Carrier Index@28+4; ssb index@32+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@107+8; M1 PRACH TX power@128+8; M1 PRACH Real Power@136+8; M1 Pathloss@152+8; M2 Msg2 valid@160+1; M2 RAR SFN@161+10; M2 RAR Subframe@171+4; M2 RNTI Type@179+1; M2 RNTI Value@192+16; M2 Timing_Advance_valid@208+1; M2 Timing Advance Value@209+12
            7,8 | Carrier Index@28+4; ssb index@32+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@106+9; M1 PRACH TX power@128+8; M1 PRACH Real Power@136+8; M1 Pathloss@152+8; M2 Msg2 valid@160+1; M2 RAR SFN@161+10; M2 RAR Subframe@171+4; M2 RNTI Type@179+1; M2 RNTI Value@192+16; M2 Timing_Advance_valid@208+1; M2 Timing Advance Value@209+12
            9,10,11 | Carrier Index@28+4; ssb index@32+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@106+9; M1 PRACH TX power@128+8; M1 PRACH Real Power@136+8; M1 Pathloss@152+8; M2 Msg2 valid@192+1; M2 RAR SFN@193+10; M2 RAR Subframe@203+4; M2 RNTI Type@211+1; M2 RNTI Value@224+16; M2 Timing_Advance_valid@240+1; M2 Timing Advance Value@241+12
            12,13,14 | Carrier Index@28+4; ssb index@32+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@106+9; M1 PRACH TX power@128+8; M1 PRACH Real Power@136+8; M1 Pathloss@152+8; M2 Msg2 valid@192+1; M2 RAR SFN@193+10; M2 RAR Subframe@203+4; M2 RNTI Type@257+1; M2 RNTI Value@258+16; M2 Timing_Advance_valid@274+1; M2 Timing Advance Value@275+12
            15 | Carrier Index@28+4; ssb index@36+6; M1 Msg1 valid@64+1; M1 Preamble SFN@65+10; M1 Preamble Subframe@75+4; M1 ZadOff Sequence Number@86+10; M1 Prach Config@106+9; M1 PRACH TX power@128+8; M1 PRACH Real Power@136+8; M1 Pathloss@152+8; M2 Msg2 valid@192+1; M2 RAR SFN@193+10; M2 RAR Subframe@203+4; M2 RNTI Type@257+1; M2 RNTI Value@258+16; M2 Timing_Advance_valid@274+1; M2 Timing Advance Value@275+12
        """,
        0x9008 to """
            NL1 SRS TX Info
            1,2 | Carrier Index@17+3 | 27+5 x128 | SRS TX pwer@128+16
            3 | Carrier Index@18+3 | 27+5 x128 | SRS TX pwer@128+16
            4 | Carrier Index@18+3 | 27+5 x160 | SRS real power@160+16; SRS TX pwer@128+16
            5 | Carrier Index@19+4 | 27+5 x160 | SRS real power@160+16; SRS TX pwer@128+16
            6 | Carrier Index@20+4 | 27+5 x160 | SRS real power@160+16; SRS TX pwer@128+16
            7,8 | Carrier Index@20+4 | 27+5 x192 | SRS real power@160+16; SRS TX pwer@128+16
            9,10 | Carrier Index@20+4 | 27+5 x224 | SRS real power@160+16; SRS TX pwer@128+16
        """,
        0x9009 to """
            NL1 DCI Info
            1,2 | Phys Cell ID@8+10; Carrier Index@18+3 | 21+5 x256 | UL UL Grant Valid@64+1; UL NUM RB@76+9; UL Modulation type@101+3; UL MCS index@104+5; UL Number of layers@135+1; UL Frequency hopping flag@100+1; DL DL DCI valid@160+1; DL NUM RB@172+9; DL MCS type 1@200+2; DL MCS index 1@256+5; DL Num of layers@254+2
            3,4,5,6,7,8,9 | Phys Cell ID@8+10; Carrier Index@18+3 | 21+5 x224 | UL UL Grant Valid@64+1; UL NUM RB@76+9; UL Modulation type@101+3; UL MCS index@104+5; UL Number of layers@125+2; UL Frequency hopping flag@100+1; DL DL DCI valid@160+1; DL NUM RB@172+9; DL MCS type 1@200+2; DL MCS index 1@236+5; DL Num of layers@222+2
            10 | Phys Cell ID@8+10; Carrier Index@18+4 | 22+5 x224 | UL UL Grant Valid@64+1; UL NUM RB@76+9; UL Modulation type@101+3; UL MCS index@104+5; UL Number of layers@125+2; UL Frequency hopping flag@100+1; DL DL DCI valid@160+1; DL NUM RB@172+9; DL MCS type 1@200+2; DL MCS index 1@236+5; DL Num of layers@222+2
            11,12,13 | Phys Cell ID@8+10; Carrier Index@18+4 | 22+5 x224 | UL UL Grant Valid@64+1; UL NUM RB@76+9; UL Modulation type@101+3; UL MCS index@104+5; UL Number of layers@125+2; UL Frequency hopping flag@100+1; DL DL DCI valid@160+1; DL NUM RB@172+9; DL MCS type 1@200+3; DL MCS index 1@236+5; DL Num of layers@221+2
        """,
        0x900C to """
            NL1 PDCCH Decoding Results
            1 | Carrier Index@18+3 | 21+5 x32 | Decoding result@49+1; Aggregation Level@50+3; DCI Format@53+3; RNTI Type@56+2
            2,3 | Carrier Index@19+4 | 23+5 x32 | Decoding result@49+1; Aggregation Level@50+3; DCI Format@53+3; RNTI Type@56+2
        """,
        0x900E to """
            NL1 PUCCH Power Control
            1,2 | Carrier Index@17+3 | 27+5 x96 | Power@96+8; Path Loss@64+8
            3 | Carrier Index@18+3 | 27+5 x96 | Power@96+8; Path Loss@64+8
            4 | Carrier Index@18+3 | 27+5 x96 | Transmitted Power@104+8; Power@96+8; Path Loss@64+8
            5,6 | Carrier Index@19+4 | 27+5 x96 | Transmitted Power@104+8; Power@96+8; Path Loss@64+8
            7,8 | Carrier Index@19+4 | 27+5 x128 | Transmitted Power@104+8; Power@96+8; Path Loss@64+8
            9 | Carrier Index@19+4 | 27+5 x160 | Transmitted Power@104+8; Power@96+8; Path Loss@64+8
            10,11 | Carrier Index@19+4 | 27+5 x160 | Transmitted Power@112+8; Power@104+8; Path Loss@64+8
            12 | Carrier Index@19+4 | 27+5 x224 | Transmitted Power@112+8; Power@104+8; Path Loss@64+8
        """,
        0x9011 to """
            NL1 PUSCH Power Control
            1 | Carrier Index@17+3 | 27+5 x96 | Power@96+8; Path Loss@49+8
            2,3 | Carrier Index@17+3 | 27+5 x128 | Power@128+8; Path Loss@49+8
            4 | Carrier Index@18+3 | 27+5 x128 | Power@128+8; Path Loss@49+8
            5 | Carrier Index@18+3 | 27+5 x160 | Power@128+8; Path Loss@49+8
            6 | Carrier Index@18+3 | 27+5 x160 | Transmitted Power@176+8; Power@128+8; Path Loss@49+8
            7,8 | Carrier Index@19+4 | 27+5 x160 | Transmitted Power@176+8; Power@128+8; Path Loss@49+8; Pcmax@184+8
            9 | Carrier Index@19+4 | 27+5 x192 | Transmitted Power@152+8; Power@144+8; Path Loss@80+8; Pcmax@128+8
            10 | Carrier Index@19+4 | 27+5 x192 | Transmitted Power@168+8; Power Sum@160+8; Power@144+8; Path Loss@80+8; Pcmax@128+8
            11,12 | Carrier Index@19+4 | 27+5 x224 | Transmitted Power@152+8; Power Sum@144+8; Power@128+8; Path Loss@96+8; Pcmax@112+8
            13 | Carrier Index@19+4 | 27+5 x256 | Transmitted Power@152+8; Power Sum@144+8; Power@128+8; Path Loss@96+8; Pcmax@112+8
            14 | Carrier Index@19+4 | 27+5 x288 | Transmitted Power@152+8; Power Sum@144+8; Power@128+8; Path Loss@96+8; Pcmax@112+8
        """,
        0x9013 to """
            NL1 TAS Info
            1 | Carrier Index@64+3; Tx Index 0@67+4
            2 | Carrier Index@34+3; Tx Index 0@37+5
            3 | Carrier Index@34+3; Tx Index 0@40+8
            4,5,6 | Carrier Index@35+4; Tx Index 0@40+8
            7 | Carrier Index@92+4; Tx Index 0@36+4; Tx Index 1@40+4; Tx1 Valid Ant Bmp@112+16
            8,9,10,11,12 | Carrier Index@92+4; Tx Index 0@37+4; Tx Index 1@41+4; Tx1 Valid Ant Bmp@112+16
        """,
        0x9014 to """
            NL1 Physical Configuration
            6 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@57+7; UL NARFCN@192+22; DL BWP Id@1472+3; DL BWP size@1484+9; DL BWP SCS@1493+3; Max Rank@676+2; UL Max Rank@357+2
            7 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@57+7; UL NARFCN@192+22; DL BWP Id@1504+3; DL BWP size@1516+9; DL BWP SCS@1525+3; Max Rank@676+2; UL Max Rank@357+2
            8 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@57+7; UL NARFCN@192+22; DL BWP Id@1504+3; DL BWP size@1516+9; DL BWP SCS@1525+3; Max Rank@676+2; UL Max Rank@357+2 | * x768 | S PCI@1856+10; S NARFCN@1866+22; S Band@1888+7; S Cell Index@1895+4; S BWP Id@2528+3; S BWP size@2540+9; S BWP SCS@2549+3; S Max Rank@2404+2; S UL Max Rank@2085+2
            9 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+7; UL NARFCN@192+22; DL BWP Id@1760+3; DL BWP size@1772+9; DL BWP SCS@1781+3; DL BWP Bandwidth@1784+4; Max Rank@932+2; UL Max Rank@357+2 | * x768 | S PCI@2112+10; S NARFCN@2122+22; S Band@2144+7; S Cell Index@2151+4; S BWP Id@2784+3; S BWP size@2796+9; S BWP SCS@2805+3; S Max Rank@2660+2; S UL Max Rank@2341+2
            10 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+7; UL NARFCN@192+22; DL BWP Id@1760+3; DL BWP size@1772+9; DL BWP SCS@1781+3; DL BWP Bandwidth@1784+4; Max Rank@932+2; UL Max Rank@357+2 | * x768 | S PCI@2176+10; S NARFCN@2186+22; S Band@2208+7; S Cell Index@2215+4; S BWP Id@2848+3; S BWP size@2860+9; S BWP SCS@2869+3; S Max Rank@2724+2; S UL Max Rank@2405+2
            11 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+7; UL NARFCN@192+22; DL BWP Id@1760+3; DL BWP size@1772+9; DL BWP SCS@1781+3; DL BWP Bandwidth@1784+4; Max Rank@932+3; UL Max Rank@357+2; DL Center Frequency@2208+32; UL Center Frequency@2176+32 | * x1152 | S PCI@2240+10; S NARFCN@2250+22; S Band@2272+7; S Cell Index@2279+4; S BWP Id@3168+3; S BWP size@3180+9; S BWP SCS@3189+3; S BWP Bandwidth@3192+4; S Max Rank@3044+2; S UL Max Rank@2469+2; S DL Center Frequency@3296+32; S UL Center Frequency@3264+32
            12 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+8; UL NARFCN@192+22; DL BWP Id@1792+3; DL BWP size@1804+9; DL BWP SCS@1813+3; DL BWP Bandwidth@1816+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2240+32; UL Center Frequency@2208+32 | * x1152 | S PCI@2336+10; S NARFCN@2346+22; S Band@2368+8; S Cell Index@2376+4; S BWP Id@3264+3; S BWP size@3276+9; S BWP SCS@3285+3; S BWP Bandwidth@3288+4; S Max Rank@3140+3; S UL Max Rank@2565+2; S DL Center Frequency@3392+32; S UL Center Frequency@3360+32
            13 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+8; UL NARFCN@192+22; DL BWP Id@1824+3; DL BWP size@1836+9; DL BWP SCS@1845+3; DL BWP Bandwidth@1848+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2272+32; UL Center Frequency@2240+32 | * x1152 | S PCI@3040+10; S NARFCN@3050+22; S Band@3072+8; S Cell Index@3080+4; S BWP Id@3968+3; S BWP size@3980+9; S BWP SCS@3989+3; S BWP Bandwidth@3992+4; S Max Rank@3844+3; S UL Max Rank@3269+2; S DL Center Frequency@4096+32; S UL Center Frequency@4064+32
            14 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@1952+3; DL BWP size@1964+9; DL BWP SCS@1973+3; DL BWP Bandwidth@1976+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2400+32; UL Center Frequency@2368+32 | * x1280 | S PCI@3168+10; S NARFCN@3178+22; S Band@3200+9; S Cell Index@3209+4; S BWP Id@4224+3; S BWP size@4236+9; S BWP SCS@4245+3; S BWP Bandwidth@4248+4; S Max Rank@3972+3; S UL Max Rank@3397+2; S DL Center Frequency@4352+32; S UL Center Frequency@4320+32
            15,16,17,18,19,20 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@1952+3; DL BWP size@1964+9; DL BWP SCS@1973+3; DL BWP Bandwidth@1976+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2400+32; UL Center Frequency@2368+32 | * x1952 | S PCI@3168+10; S NARFCN@3178+22; S Band@3200+9; S Cell Index@3209+4; S BWP Id@4224+3; S BWP size@4236+9; S BWP SCS@4245+3; S BWP Bandwidth@4248+4; S Max Rank@3972+3; S UL Max Rank@3397+2; S DL Center Frequency@4352+32; S UL Center Frequency@4320+32
            21 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+8; UL NARFCN@192+22; DL BWP Id@1824+3; DL BWP size@1836+9; DL BWP SCS@1845+3; DL BWP Bandwidth@1848+4; DL Carrier Bandwidth@1700+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2272+32; UL Center Frequency@2240+32 | * x1152 | S PCI@3040+10; S NARFCN@3050+22; S Band@3072+8; S Cell Index@3080+4; S BWP Id@3968+3; S BWP size@3980+9; S BWP SCS@3989+3; S BWP Bandwidth@3992+4; S Max Rank@3844+3; S UL Max Rank@3269+2; S DL Center Frequency@4096+32; S UL Center Frequency@4064+32
            22 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@1952+3; DL BWP size@1964+9; DL BWP SCS@1973+3; DL BWP Bandwidth@1976+4; DL Carrier Bandwidth@1829+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2400+32; UL Center Frequency@2368+32 | * x1952 | S PCI@3168+10; S NARFCN@3178+22; S Band@3200+9; S Cell Index@3209+4; S BWP Id@4224+3; S BWP size@4236+9; S BWP SCS@4245+3; S BWP Bandwidth@4248+4; S Max Rank@3972+3; S UL Max Rank@3397+2; S DL Center Frequency@4352+32; S UL Center Frequency@4320+32
            23 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@1952+3; DL BWP size@1964+9; DL BWP SCS@1973+3; DL BWP Bandwidth@1976+4; DL Carrier Bandwidth@1829+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2432+32; UL Center Frequency@2400+32 | * x1984 | S PCI@3232+10; S NARFCN@3242+22; S Band@3264+9; S Cell Index@3273+4; S BWP Id@4288+3; S BWP size@4300+9; S BWP SCS@4309+3; S BWP Bandwidth@4312+4; S Max Rank@4036+3; S UL Max Rank@3461+2; S DL Center Frequency@4416+32; S UL Center Frequency@4384+32
            24,26 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@1952+3; DL BWP size@1964+9; DL BWP SCS@1973+3; DL BWP Bandwidth@1976+4; DL Carrier Bandwidth@1829+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2432+32; UL Center Frequency@2400+32 | * x1984 | S PCI@3296+10; S NARFCN@3306+22; S Band@3328+9; S Cell Index@3337+4; S BWP Id@4352+3; S BWP size@4364+9; S BWP SCS@4373+3; S BWP Bandwidth@4376+4; S Max Rank@4100+3; S UL Max Rank@3525+2; S DL Center Frequency@4480+32; S UL Center Frequency@4448+32
            25 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+8; UL NARFCN@192+22; DL BWP Id@1824+3; DL BWP size@1836+9; DL BWP SCS@1845+3; DL BWP Bandwidth@1848+4; DL Carrier Bandwidth@1700+4; Max Rank@964+3; UL Max Rank@389+2; DL Center Frequency@2272+32; UL Center Frequency@2240+32 | * x1536 | S PCI@3072+10; S NARFCN@3082+22; S Band@3104+8; S Cell Index@3112+4; S BWP Id@4000+3; S BWP size@4012+9; S BWP SCS@4021+3; S BWP Bandwidth@4024+4; S Max Rank@3876+3; S UL Max Rank@3301+2; S DL Center Frequency@4128+32; S UL Center Frequency@4096+32
            27 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@1952+3; DL BWP size@1964+9; DL BWP SCS@1973+3; DL BWP Bandwidth@1976+4; DL Carrier Bandwidth@1833+4; Max Rank@965+3; UL Max Rank@390+2; DL Center Frequency@2432+32; UL Center Frequency@2400+32 | * x1984 | S PCI@3296+10; S NARFCN@3306+22; S Band@3328+9; S Cell Index@3337+4; S BWP Id@4352+3; S BWP size@4364+9; S BWP SCS@4373+3; S BWP Bandwidth@4376+4; S Max Rank@4101+3; S UL Max Rank@3526+2; S DL Center Frequency@4480+32; S UL Center Frequency@4448+32
            28 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@1952+3; DL BWP size@1964+9; DL BWP SCS@1973+3; DL BWP Bandwidth@1976+4; DL Carrier Bandwidth@1833+4; Max Rank@965+3; UL Max Rank@390+2; DL Center Frequency@2432+32; UL Center Frequency@2400+32 | * x1984 | S PCI@3424+10; S NARFCN@3434+22; S Band@3456+9; S Cell Index@3465+4; S BWP Id@4480+3; S BWP size@4492+9; S BWP SCS@4501+3; S BWP Bandwidth@4504+4; S Max Rank@4229+3; S UL Max Rank@3654+2; S DL Center Frequency@4608+32; S UL Center Frequency@4576+32
            29,30,31,32,33 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@1952+3; DL BWP size@1964+9; DL BWP SCS@1973+3; DL BWP Bandwidth@1976+5; DL Carrier Bandwidth@1834+5; Max Rank@965+3; UL Max Rank@390+2; DL Center Frequency@2432+32; UL Center Frequency@2400+32 | * x2048 | S PCI@3488+10; S NARFCN@3498+22; S Band@3520+9; S Cell Index@3529+4; S BWP Id@4544+3; S BWP size@4556+9; S BWP SCS@4565+3; S BWP Bandwidth@4568+5; S Max Rank@4293+3; S UL Max Rank@3718+2; S DL Center Frequency@4672+32; S UL Center Frequency@4640+32
            34,35 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@2528+3; DL BWP size@2540+9; DL BWP SCS@2549+3; DL BWP Bandwidth@2552+5; DL Carrier Bandwidth@2410+5; Max Rank@965+3; UL Max Rank@390+2; DL Center Frequency@3008+32; UL Center Frequency@2976+32 | * x2624 | S PCI@4064+10; S NARFCN@4074+22; S Band@4096+9; S Cell Index@4105+4; S BWP Id@5120+3; S BWP size@5132+9; S BWP SCS@5141+3; S BWP Bandwidth@5144+5; S Max Rank@4869+3; S UL Max Rank@4294+2; S DL Center Frequency@5248+32; S UL Center Frequency@5216+32
            36 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@2656+3; DL BWP size@2668+9; DL BWP SCS@2677+3; DL BWP Bandwidth@2680+5; DL Carrier Bandwidth@2538+5; Max Rank@965+3; UL Max Rank@390+2; DL Center Frequency@3136+32; UL Center Frequency@3104+32 | * x2816 | S PCI@4256+10; S NARFCN@4266+22; S Band@4288+9; S Cell Index@4297+4; S BWP Id@5312+3; S BWP size@5324+9; S BWP SCS@5333+3; S BWP Bandwidth@5336+5; S Max Rank@5061+3; S UL Max Rank@4486+2; S DL Center Frequency@5440+32; S UL Center Frequency@5408+32
            37 | Physical Cell ID@13+10; DL NARFCN@32+22; DL Frequency Band@54+9; UL NARFCN@192+22; DL BWP Id@2688+3; DL BWP size@2700+9; DL BWP SCS@2709+3; DL BWP Bandwidth@2712+5; DL Carrier Bandwidth@2570+5; Max Rank@997+3; UL Max Rank@422+2; DL Center Frequency@3168+32; UL Center Frequency@3136+32 | * x2816 | S PCI@4320+10; S NARFCN@4330+22; S Band@4352+9; S Cell Index@4361+4; S BWP Id@5376+3; S BWP size@5388+9; S BWP SCS@5397+3; S BWP Bandwidth@5400+5; S Max Rank@5125+3; S UL Max Rank@4550+2; S DL Center Frequency@5504+32; S UL Center Frequency@5472+32
        """,
        0x9016 to """
            NL1 Serving Cell CSIRS Measurement
            1 | RSRP@64+16; SINR@320+8
            2,3,4 | RSRP@96+16; SINR@352+8
            5 | RSRP@96+16; SINR@288+8
        """,
        0x9019 to """
            NL1 PDSCH DMRS Measurement
            1 | PCI@8+10 | 18+5 x96 | SNR RX0@64+8; SNR RX1@72+8; SNR RX2@80+8; SNR RX3@88+8
            2 | PCI@8+10 | 18+5 x96 | Carrier Index@50+4; SNR RX0@64+8; SNR RX1@72+8; SNR RX2@80+8; SNR RX3@88+8
        """,
        0x9021 to """
            NL1 Serving Cell RSSI
            1,2 | RSSI@32+16
            3 | Carrier index@112+3; RSSI@32+16
            4 | Carrier index@8+4; RSSI@32+16
            5,6,7 | Carrier index@9+4; RSSI@32+16
        """,
        0x9022 to """
            NL1 Sync SSB Measurement
            1 | PCI@8+10; Carrier index@23+3 | 18+5 x96 | Sync SSB SNR RX0@32+16; Sync SSB SNR RX1@48+16; Sync SSB SNR RX2@64+16; Sync SSB SNR RX3@80+16; Sync SSB SNR avarage@96+16
            2 | PCI@8+10; Carrier index@23+3 | 18+5 x192 | Sync SSB SNR RX0@32+16; Sync SSB SNR RX1@48+16; Sync SSB SNR RX2@64+16; Sync SSB SNR RX3@80+16; Sync SSB SNR avarage@96+16; Sync SSB RSRP RX0@112+16; Sync SSB RSRP RX1@128+16; Sync SSB RSRP RX2@144+16; Sync SSB RSRP RX3@160+16; Sync SSB RSRP avarage@176+16; SSB beam index@192+8
            3,4 | PCI@8+10; Carrier index@24+4 | 18+5 x192 | Sync SSB SNR RX0@32+16; Sync SSB SNR RX1@48+16; Sync SSB SNR RX2@64+16; Sync SSB SNR RX3@80+16; Sync SSB SNR avarage@96+16; Sync SSB RSRP RX0@112+16; Sync SSB RSRP RX1@128+16; Sync SSB RSRP RX2@144+16; Sync SSB RSRP RX3@160+16; Sync SSB RSRP avarage@176+16; SSB beam index@192+8
            5 | PCI@8+10; Carrier index@24+4 | 18+5 x320 | Sync SSB SNR RX0@32+16; Sync SSB SNR RX1@48+16; Sync SSB SNR RX2@64+16; Sync SSB SNR RX3@80+16; Sync SSB SNR avarage@96+16; Sync SSB RSRP RX0@112+16; Sync SSB RSRP RX1@128+16; Sync SSB RSRP RX2@144+16; Sync SSB RSRP RX3@160+16; Sync SSB RSRP avarage@176+16; SSB beam index@192+8
        """,
        0x9023 to """
            NL1 Sync TRS Measurement
            1 | PCI@8+10; Carrier index@23+3 | 18+5 x96 | Sync TRS SNR RX0@32+16; Sync TRS SNR RX1@48+16; Sync TRS SNR RX2@64+16; Sync TRS SNR RX3@80+16; Sync TRS SNR avarage@96+16
            2 | PCI@8+10; Carrier index@23+3 | 18+5 x192 | Sync TRS SNR RX0@32+16; Sync TRS SNR RX1@48+16; Sync TRS SNR RX2@64+16; Sync TRS SNR RX3@80+16; Sync TRS SNR avarage@96+16; Sync TRS RSRP RX0@112+16; Sync TRS RSRP RX1@128+16; Sync TRS RSRP RX2@144+16; Sync TRS RSRP RX3@160+16; Sync TRS RSRP avarage@176+16; TRS beam index@192+8
            3,4 | PCI@8+10; Carrier index@24+4 | 18+5 x192 | Sync TRS SNR RX0@32+16; Sync TRS SNR RX1@48+16; Sync TRS SNR RX2@64+16; Sync TRS SNR RX3@80+16; Sync TRS SNR avarage@96+16; Sync TRS RSRP RX0@112+16; Sync TRS RSRP RX1@128+16; Sync TRS RSRP RX2@144+16; Sync TRS RSRP RX3@160+16; Sync TRS RSRP avarage@176+16; TRS beam index@192+8
            5 | PCI@8+10; Carrier index@24+4 | 18+5 x320 | Sync TRS SNR RX0@32+16; Sync TRS SNR RX1@48+16; Sync TRS SNR RX2@64+16; Sync TRS SNR RX3@80+16; Sync TRS SNR avarage@96+16; Sync TRS RSRP RX0@112+16; Sync TRS RSRP RX1@128+16; Sync TRS RSRP RX2@144+16; Sync TRS RSRP RX3@160+16; Sync TRS RSRP avarage@176+16; TRS beam index@192+8
        """,
        0x9025 to """
            NL1 TPC Report
            1,2,3,4 | PA Mode@11+2
            5 | PA Mode@11+2; RF Temperature@336+16
            6,7 | PA Mode@11+2; RF Temperature@192+16
            8,9,10 | PA Mode@11+2; RF Temperature@208+16
        """,
        0x9029 to """
            NL1 Timing Info
            1,2 | Carrier Index@9+4 | 13+5 x192 | RX0 Timing Offset@32+16; RX1 Timing Offset@48+16; RX2 Timing Offset@64+16; RX3 Timing Offset@80+16; RX0 Timing Error@96+32; RX1 Timing Error@128+32; RX2 Timing Error@160+32; RX3 Timing Error@192+32
        """,
        0x9030 to """
            NL1 Frequency Error Info
            1,2 | Carrier Index@9+4 | 13+5 x32 | Freq Error@32+32
        """,
        0x9033 to """
            NL1 Sync Serving Beam Measurement
            1 | Carrier index@23+4 | 18+5 x160 | SNR average@128+16; RSRP average@208+16
            2,3 | Carrier index@24+4 | 18+5 x160 | SNR average@128+16; RSRP average@208+16
            4 | Carrier index@24+4 | 18+5 x192 | SNR average@128+16; RSRP average@208+16
            5 | Carrier index@24+4 | 18+5 x352 | SNR average@128+16; RSRP average@208+16
        """,
        0x9037 to """
            NL1 PUSCH Stats
            1,2 | Cell Index@26+3; Avg Configure Power@64+8; Physical Cell ID@96+10; NARFCN@106+22
            3,4 | Cell Index@50+3; Avg Configure Power@64+8; Physical Cell ID@96+10; NARFCN@106+22
            5,6 | Cell Index@50+4; Avg Configure Power@64+8; Physical Cell ID@96+10; NARFCN@106+22
            7 | Cell Index@50+4; Avg Configure Power@64+8; Physical Cell ID@96+10; NARFCN@106+22; Band@168+9
        """,
        0x9080 to """
            NL2 MAC Throughput DL
            1,2,3 | NMAC Throughput DL@32+32
            4 | NMAC Throughput DL@64+64
        """,
        0x9081 to """
            NL2 MAC Throughput UL
            1,2,3,4 | NMAC Throughput UL@32+32
        """,
        0x9082 to """
            NL2 MAC RACH Latency
            1 | Msg2 Latency@32+32; Rach Delay@64+32
            2 | Cell group ID@8+1; Msg2 Latency@32+32; Rach Delay@64+32
        """,
        0x9085 to """
            NL2 MAC UL TX Statistics
            1 | Num Received Grants@8+12; Received Grant Bytes@160+32; Used Grant Bytes@192+32
            2 | Cell group ID@8+1; Num Received Grants@9+12; Received Grant Bytes@160+32; Used Grant Bytes@192+32
            3 | Cell group ID@8+1; Num Received Grants@9+12; Received Grant Bytes@160+32; Used Grant Bytes@192+32; Num Received Grants New Tx@224+32
            4,5,6 | Cell group ID@8+1; Num Received Grants@9+12; Received Grant Bytes@160+32; Used Grant Bytes@192+32; Uplink pending data@320+32
        """,
        0x90AA to """
            NL2 RLC Throughput DL
            1 | RLC Throughput DL@32+32
            2 | RLC Throughput DL@64+64
        """,
        0x90AB to """
            NL2 RLC Throughput UL
            1 | RLC Throughput UL@32+32
        """,
        0x90D4 to """
            NL2 PDCP Throughput DL
            1 | PDCP Throughput DL@32+32
            2,3 | PDCP Throughput DL@64+64
        """,
        0x90D5 to """
            NL2 PDCP Throughput UL
            1,2 | PDCP Throughput UL@32+32
        """,
        0x9500 to """
            NL1 TxPower Headroom Event
            1 | TX power headroom@8+8
            2 | TX power headroom@8+8; UL Cc Index@32+2
            3,4 | TX power headroom@8+8; UL Cc Index@32+4
        """,
        0x9506 to """
            NL1 Timing Update Event
            1 | TAG ID@8+2; Reference UL SCS@27+2; NTA@32+22
            2 | TAG ID@8+2; Reference UL SCS@27+2; NTA@32+32
            3,4 | TAG ID@8+2; TA Type@28+2; NTA@32+32
        """,
        0x9580 to """
            NL2 MAC RACH Attempt Start Event
            1 | UE CRNTI@8+16; Reason@28+3; Contention@31+1; Preamble Initial Power@104+8; Step Power@112+8; Max Preamble Attempts@120+8
            2 | UE CRNTI@8+16; Reason@28+3; Contention@31+1; Preamble Initial Power@112+16; Step Power@104+8; Max Preamble Attempts@128+8
            3 | UE CRNTI@9+16; Reason@29+3; Contention@32+1; Preamble Initial Power@128+16; Step Power@120+8; Max Preamble Attempts@144+8
            4 | UE CRNTI@9+16; Reason@29+3; Contention@32+1; Preamble Initial Power@128+16; Step Power@120+8; Max Preamble Attempts@144+8
        """,
        0x9581 to """
            NL2 MAC RACH Attempt Complete Event
            1 | Rach Attempt Counter@8+8; Rach Result@16+3; Contention Based@19+1; Rach Message@20+2; Preamble Index@22+6; TA Value@64+11; RAR Success@75+1; Temporary CRNTI@76+16; NR arfcn@96+32; Physical Cell ID@128+16; RA RNTI@160+16
            2 | Rach Attempt Counter@9+8; Rach Result@17+3; Contention Based@20+1; Rach Message@21+2; Preamble Index@23+6; TA Value@64+11; RAR Success@75+1; Temporary CRNTI@76+16; NR arfcn@96+32; Physical Cell ID@128+16; RA RNTI@160+16
            3,4 | Rach Attempt Counter@9+8; Rach Result@17+3; Contention Based@20+1; Rach Message@21+3; Preamble Index@24+6; TA Value@64+12; RAR Success@77+1; Temporary CRNTI@78+16; NR arfcn@96+32; Physical Cell ID@128+16; RA RNTI@160+16
        """,
        0x9584 to """
            NL2 MAC Timing Advance Event
            1 | Timer Value@8+14; Timing Advance@22+6; Subframe@28+4; SFN@32+10
            2 | Cell group ID@8+1; Timer Value@9+14; Timing Advance@23+6; Subframe@32+4; SFN@36+10
            3 | Cell group ID@8+1; Timer Value@9+14; Timing Advance@23+6; TAG ID@29+2; Subframe@32+4; SFN@36+10; Slot@46+4
        """,
        0x9588 to """
            NL2 MAC DRX Status Event
            1 | SFN@8+10; Subframe@18+4; Status Valid@32+1; Status@33+1
            2 | SFN@8+10; Subframe@18+4; Status Valid@32+1; Status@33+1; Configured@64+8; On Duration Unit@96+8; On Duration@112+16; Short Cycle Valid@128+8; Short Cycle Timer@136+8; Short Cycle@144+16; Inactivity@160+16; Retransmission DL@176+16; Retransmission UL@192+16; Long Cycle@208+16
            3,4,5,6 | SFN@9+10; Subframe@19+4; Status Valid@32+1; Status@33+1; Configured@64+8; On Duration Unit@96+8; On Duration@112+16; Short Cycle Valid@128+8; Short Cycle Timer@136+8; Short Cycle@144+16; Inactivity@160+16; Retransmission DL@176+16; Retransmission UL@192+16; Long Cycle@208+16
        """,
        0x9601 to """
            NRRC Serving Cell Event
            1 | Cell group ID@8+8; Tracking Area Code@64+24; Cell ID@96+40; ServCellIndex@160+8; DL Frequency band@176+16; DL NRarfcn@224+32; Physical Cell ID@320+16
            2 | Cell group ID@8+8; Tracking Area Code@64+24; Cell ID@88+36; ServCellIndex@128+8; DL Frequency band@144+16; DL NRarfcn@192+32; Physical Cell ID@288+16
            4 | Cell group ID@8+8; Information valid@16+8; Tracking Area Code@64+24; Cell ID@88+36; ServCellIndex@128+8; DL Frequency band@144+16; DL NRarfcn@192+32; Physical Cell ID@288+16
            3,5,6,7 | Cell group ID@8+8; Information valid@16+8; MCC@32+16; NUM of MNC Digits@104+8; MNC@112+16; Tracking Area Code@128+24; Cell ID@152+36; ServCellIndex@192+8; DL Frequency band@208+16; DL NRarfcn@256+32; Physical Cell ID@352+16
            8,9,10,11,12,13,14 | Cell group ID@8+8; Information valid@16+8; MCC@32+16; NUM of MNC Digits@104+8; MNC@112+16; Tracking Area Code@128+24; Cell ID@152+36; ServCellIndex@192+8; DL Frequency band@208+16; DL NRarfcn@256+32; Physical Cell ID@352+16; carrier bw mhz@448+16
        """,
        0x9602 to """
            NRRC State Change Event
            1,2,3,4,5,6,7,8,9 | RRC State@8+8
        """,
        0x960F to """
            NRRC SCG Failure Event
            1,2 | SCG Failure Cause@16+8
            3,4,5 | SCG Failure Type@16+8
        """,
        0x7104 to """
            ERRC SIB Read Info
            1,2,3 | MIBSIB Read Result@8+8; Physical Cell ID@16+16; Freq@32+32; Antennas@64+8; Bandwidth@72+8
        """,
        0x9617 to """
            NRRC Paging Event
            1 | Paging Record Match@8+8 | 16+8 x32 | Paging UE Identity@32+8
            2 | sfn@16+16; sf@32+8; slot@40+8; Paging Record Match@48+8 | 56+8 x32 | Paging UE Identity@64+8
        """,
    )
}
