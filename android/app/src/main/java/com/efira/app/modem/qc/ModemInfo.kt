package com.efira.app.modem.qc

import com.efira.app.modem.asn1.Gsm7
import com.efira.app.modem.asn1.NasLte

/**
 * Read-only QMI requests for the modem's details besides its combinations, sent through the QMI helper
 * (QualcommSource.qmiRead): the modem itself (DMS), the SIM's IMS registration (IMSA) and SIM files (UIM). Answers come
 * back raw and are decoded here: TLVs as libqmi names them (data/qmi-service-dms.json, -imsa.json, -uim.json), SIM
 * files per 3GPP TS 31.102 and 51.011.
 */
object ModemInfoReads {
    const val DMS = 0x02
    const val IMSA = 0x21
    const val UIM = 0x0B

    /** The modem: capabilities, maker, model, revision, operating mode, software images. */
    val dms: List<String> = listOf("02:0020", "02:0021", "02:0022", "02:0023", "02:002D", "02:0051")

    /** A SIM's IMS (0-based slot); the IMSA client is bound to that SIM first. */
    fun ims(slot: Int): List<String> = listOf("21:0033:" + hex(tlv(0x10, u32(slot))), "21:0020", "21:0021")

    /** USIM files read through a SIM's provisioning session, under path 3F00/7FFF. */
    val simFiles: List<Int> = listOf(EF_IMSI, EF_AD, EF_SPN, EF_UST, EF_EHPLMN, EF_OPLMNWACT, EF_FPLMN)

    /** USIM files under DF.5GS (3F00/7FFF/5FC0), read the same way. */
    val fiveGsFiles: List<Int> = listOf(EF_SUCI_CALC_INFO, EF_ROUTING_INDICATOR)

    const val EF_ICCID = 0x2FE2
    const val EF_DIR = 0x2F00
    const val EF_IMSI = 0x6F07
    const val EF_AD = 0x6FAD
    const val EF_SPN = 0x6F46
    const val EF_UST = 0x6F38
    const val EF_EHPLMN = 0x6FD9
    const val EF_OPLMNWACT = 0x6F61
    const val EF_FPLMN = 0x6F7B

    /** Emergency call codes: records in a USIM (TS 31.102 §4.2.21), one transparent list in a GSM SIM (TS 51.011 §10.3.27). */
    const val EF_ECC = 0x6FB7

    /**
     * EF.ECC records asked for over QMI. Read blind: the helper allows no file-attributes request, and asking past the
     * last record only costs an error reply.
     */
    const val ECC_RECORDS = 16

    /** DF.5GS and its files (TS 31.102 §4.4.11). */
    const val DF_5GS = 0x5FC0
    const val EF_SUCI_CALC_INFO = 0x4F07
    const val EF_ROUTING_INDICATOR = 0x4F0A

    /** QMI UIM sessions: primary and secondary provisioning (SIM 1, 2); card sessions for slots 1, 2. */
    private fun provisioning(slot: Int) = if (slot == 0) 0 else 2
    private fun card(slot: Int) = 6 + slot

    /** READ TRANSPARENT of a whole USIM file, in the USIM's root or in [under] (a DF such as [DF_5GS]). */
    fun readUsim(slot: Int, file: Int, under: List<Int> = emptyList()): String =
        "0B:0020:" + hex(session(provisioning(slot)) + file(file, listOf(0x3F00, 0x7FFF) + under) + tlv(0x03, u16(0) + u16(0)))

    /** READ RECORD of records 1…[count] of a linear USIM file, in the USIM's root. */
    fun readUsimRecords(slot: Int, file: Int, count: Int): List<String> = (1..count).map { record ->
        "0B:0021:" + hex(session(provisioning(slot)) + file(file, listOf(0x3F00, 0x7FFF)) + tlv(0x03, u16(record) + u16(0)))
    }

    /**
     * A logical channel to card application [aid] (hex) on SIM [slot]'s card: UIM 0x0042, or 0x003F on older modems;
     * the reply's TLV 0x10 is the channel.
     */
    fun openChannel(slot: Int, aid: String, older: Boolean = false): QmiRequest {
        val id = hexToBytes(aid)
        return QmiRequest(if (older) 0x003F else 0x0042, tlv(0x01, byteArrayOf((slot + 1).toByte())) + tlv(0x10, byteArrayOf(id.size.toByte()) + id))
    }

    fun closeChannel(slot: Int, channel: Int): QmiRequest =
        QmiRequest(0x003F, tlv(0x01, byteArrayOf((slot + 1).toByte())) + tlv(0x11, byteArrayOf(channel.toByte())))

    /** One command to the card on [channel] (UIM 0x003B); the reply's TLV 0x10 is a 16-bit length and the answer. */
    fun apdu(slot: Int, channel: Int, command: ByteArray): QmiRequest =
        QmiRequest(0x003B, tlv(0x01, byteArrayOf((slot + 1).toByte())) + tlv(0x02, u16(command.size) + command) + tlv(0x10, byteArrayOf(channel.toByte())))

    /** The card's own files: ICCID, then EF.DIR records 1…[records], and the ATR. */
    fun card(slot: Int, records: Int = 4): List<String> = buildList {
        add("0B:0020:" + hex(session(card(slot)) + file(EF_ICCID, listOf(0x3F00)) + tlv(0x03, u16(0) + u16(0))))
        for (record in 1..records) add("0B:0021:" + hex(session(card(slot)) + file(EF_DIR, listOf(0x3F00)) + tlv(0x03, u16(record) + u16(0))))
        add("0B:0041:" + hex(tlv(0x01, byteArrayOf((slot + 1).toByte()))))
    }

    private fun session(type: Int) = tlv(0x01, byteArrayOf(type.toByte(), 0))

    private fun file(id: Int, path: List<Int>): ByteArray = tlv(0x02, u16(id) + byteArrayOf((path.size * 2).toByte()) + path.fold(ByteArray(0)) { all, part -> all + u16(part) })

    private fun tlv(type: Int, value: ByteArray): ByteArray = byteArrayOf(type.toByte()) + u16(value.size) + value
    private fun u16(v: Int) = byteArrayOf((v and 0xFF).toByte(), (v shr 8 and 0xFF).toByte())
    private fun u32(v: Int) = u16(v and 0xFFFF) + u16(v ushr 16)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}

/** The modem's self-description (QMI DMS). */
data class DmsInfo(
    val manufacturer: String?,
    val model: String?,
    val revision: String?,
    /** Software images and their builds: "MPSS" to "MPSS.HI.2.5.1.c1-00006-…". */
    val images: List<Pair<String, String>>,
    /** Supported radio technologies: "GSM", "UMTS", "LTE", "5G NR". */
    val radios: List<String>,
    /** DMS's data service capability: 1 CS only … 4 CS and PS one at a time. */
    val dataCapability: Int?,
    /** 0 online, 1 low power… (DMS operating mode). */
    val operatingMode: Int?,
) {
    /** Modem firmware: the MPSS image's build, else the revision. */
    val firmware: String? get() = images.firstOrNull { it.first == "MPSS" }?.second ?: revision

    companion object {
        /** Parses the answers to [ModemInfoReads.dms] by message id; null if none came back valid. */
        fun of(frames: Map<Int, QmiReply>): DmsInfo? {
            if (frames.values.none { it.ok }) return null
            val caps = frames[0x0020]?.takeIf { it.ok }?.value(0x01)
            var data: Int? = null
            val radios = ArrayList<String>()
            if (caps != null && caps.size >= 11) {
                data = caps[8].toInt() and 0xFF
                val count = caps[10].toInt() and 0xFF
                for (i in 0 until count) {
                    val code = caps.getOrNull(11 + i)?.toInt()?.and(0xFF) ?: break
                    radios += RADIOS[code] ?: "0x%02x".format(code)
                }
            }
            return DmsInfo(
                manufacturer = text(frames[0x0021]),
                model = text(frames[0x0022]),
                revision = text(frames[0x0023]),
                images = frames[0x0051]?.takeIf { it.ok }?.value(0x10)?.let(::images).orEmpty(),
                radios = radios,
                dataCapability = data,
                operatingMode = frames[0x002D]?.takeIf { it.ok }?.value(0x01)?.firstOrNull()?.toInt()?.and(0xFF),
            )
        }

        private val RADIOS = mapOf(1 to "CDMA", 2 to "1xEV", 4 to "GSM", 5 to "UMTS", 8 to "LTE", 9 to "TD-SCDMA", 10 to "5G NR")

        private fun text(frame: QmiReply?): String? =
            frame?.takeIf { it.ok }?.value(0x01)?.let { clean(String(it, Charsets.ISO_8859_1)) }?.ifEmpty { null }

        /** The image list: a count, then per image a 32-bit number, a length and its build ("MPSS.HI.…:bitra…"). */
        private fun images(value: ByteArray): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            val count = value.firstOrNull()?.toInt()?.and(0xFF) ?: return out
            var o = 1
            repeat(count) {
                if (o + 5 > value.size) return out
                val length = value[o + 4].toInt() and 0xFF
                if (o + 5 + length > value.size) return out
                val build = clean(String(value, o + 5, length, Charsets.ISO_8859_1)).substringBefore(':').trim()
                o += 5 + length
                if (build.isEmpty()) return@repeat
                // The images name their processor first ("MPSS.HI…", "ADSP.VT…"); the phone's own Android build
                // ("SKQ1.211006.001") does not.
                val head = build.substringBefore('.')
                out += (if (head.isNotEmpty() && head.all { it in 'A'..'Z' }) head else "APPS") to build
            }
            return out
        }

        private fun clean(text: String): String = text.filter { it >= ' ' }.trim()
    }
}

/** One IMS service (voice, SMS, video…): status 0 unavailable, 1 limited, 2 available; and its technology. */
data class ImsService(val name: String, val status: Int, val technology: Int?)

/** A SIM's IMS state (QMI IMSA): registration and services. The SIM's own address (IMPU) is not kept. */
data class ImsStatus(
    /** 0 not registered, 1 registering, 2 registered, 3 limited. */
    val registration: Int?,
    /** 0 Wi-Fi, 1 mobile network, 2 Wi-Fi via the operator (ePDG). */
    val technology: Int?,
    val errorCode: Int?,
    val services: List<ImsService>,
) {
    companion object {
        /** QMI's [technology] for Wi-Fi via the operator; the three below come from Android's IMS service. */
        const val TECH_EPDG = 2

        /** From Android's IMS service, not QMI: the mobile network by type, or the other SIM's data. */
        const val TECH_LTE = 10
        const val TECH_NR = 11
        const val TECH_CROSS_SIM = 12

        /** Parses the answers to [ModemInfoReads.ims]; null if IMSA didn't answer (bind failed: no such SIM). */
        fun of(frames: Map<Int, QmiReply>): ImsStatus? {
            if (frames[0x0033]?.ok != true) return null
            val registration = frames[0x0020]?.takeIf { it.ok }
            val services = frames[0x0021]?.takeIf { it.ok }
            if (registration == null && services == null) return null
            val list = ArrayList<ImsService>()
            if (services != null) {
                for ((name, status, technology) in SERVICES) {
                    val value = u32(services.value(status)) ?: continue
                    list += ImsService(name, value, u32(services.value(technology)))
                }
            }
            return ImsStatus(
                registration = u32(registration?.value(0x12)),
                technology = u32(registration?.value(0x14)),
                errorCode = registration?.value(0x11)?.takeIf { it.size >= 2 }?.let { (it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8) },
                services = list,
            )
        }

        /** Services in "Get IMS Services Status" (libqmi): status TLV and technology TLV. */
        private val SERVICES = listOf(
            Triple("Voice", 0x11, 0x14), Triple("SMS", 0x10, 0x13), Triple("Video", 0x12, 0x15),
            Triple("UT", 0x16, 0x17), Triple("Video share", 0x18, 0x19),
        )

        private fun u32(value: ByteArray?): Int? {
            if (value == null || value.size < 4) return null
            return (value[0].toInt() and 0xFF) or ((value[1].toInt() and 0xFF) shl 8) or ((value[2].toInt() and 0xFF) shl 16) or ((value[3].toInt() and 0xFF) shl 24)
        }
    }
}

/** A card application (EF.DIR): AID and label. */
data class SimApp(val aid: String, val label: String?) {
    /** Application type from the AID's RID and application code: "USIM", "ISIM", "CSIM". */
    val kind: String?
        get() = when {
            aid.startsWith("a0000000871002", ignoreCase = true) -> "USIM"
            aid.startsWith("a0000000871004", ignoreCase = true) -> "ISIM"
            aid.startsWith("a0000003431002", ignoreCase = true) -> "CSIM"
            aid.startsWith("a0000000090001", ignoreCase = true) -> "SIM"
            else -> null
        }
}

/** A PLMN from a SIM list, with its access technologies where the list has them. */
data class SimPlmn(val mcc: String, val mnc: String, val technologies: List<String> = emptyList()) {
    override fun toString(): String = "$mcc $mnc"
}

/**
 * The SIM's last registration per domain as stored on the card (EF.LOCI, EF.PSLOCI, EF.EPSLOCI, EF.5GS3GPPLOCI). The
 * phone writes these when it chooses (often only on leaving the network), so they can lag behind the network.
 */
data class SimLocation(
    /** "CS", "PS", "EPS", "5GS". */
    val domain: String,
    /** The temporary identity the network assigned: TMSI, P-TMSI, GUTI or 5G-GUTI. */
    val identity: String?,
    /** The area it was assigned in: "262 03 · LAC 22011". */
    val area: String?,
    /** "updated", "not updated", "PLMN not allowed"… */
    val status: String?,
)

/** Where the SUCI is calculated, from the USIM service table. */
enum class Suci { OFF, BY_PHONE, BY_SIM }

/** A SUCI protection scheme from the card (TS 33.501 Annex C) and its home network public key identifier. */
data class SuciScheme(val scheme: Int, val key: Int?) {
    companion object {
        const val NULL = 0
        const val PROFILE_A = 1
        const val PROFILE_B = 2
    }
}

/**
 * An emergency call code from EF.ECC: the number, the card's name for it, and its service category (24.008
 * §10.5.4.33 bits; null in a GSM SIM's list, which has none).
 */
data class SimEmergencyNumber(val number: String, val label: String?, val category: Int?) {
    /** "police", "ambulance"…; empty when the card gives no category. */
    val services: List<String> get() = category?.let(NasLte::emergencyServices).orEmpty()
}

/** A SIM's decoded files (QMI UIM). The identities are personal data. */
data class SimFiles(
    val atr: String?,
    val iccid: String?,
    val apps: List<SimApp>,
    val imsi: String?,
    /** MNC length from EF.AD, 2 or 3. */
    val mncLength: Int?,
    val spn: String?,
    /** EF.SPN's display condition byte. */
    val spnCondition: Int?,
    /** USIM services the card offers (EF.UST, numbered as in TS 31.102 §4.2.8). */
    val services: Set<Int>,
    val ehplmn: List<SimPlmn>,
    val oplmn: List<SimPlmn>,
    val fplmn: List<SimPlmn>,
    /** The card's last-registration records (read without root; the QMI read omits them). */
    val locations: List<SimLocation> = emptyList(),
    /**
     * EF.SUCI_Calc_Info's protection schemes, highest priority first; null when the file couldn't be read (absent, or
     * withheld from the phone, as usual when the USIM calculates the SUCI itself).
     */
    val suciSchemes: List<SuciScheme>? = null,
    /** EF.Routing_Indicator's 1–4 digits, which go into the SUCI. */
    val routingIndicator: String? = null,
    /** The scheme of a SUCI the card calculated itself when asked ([cardSuci]); only where the card calculates it. */
    val cardSuci: SuciScheme? = null,
    /** EF.ECC: numbers the phone treats as emergency calls with this card, in the card's order. */
    val emergency: List<SimEmergencyNumber> = emptyList(),
) {
    /**
     * Who conceals the subscription identity in 5G registration (TS 31.102 §4.2.8, services 124 and 125); null when the
     * service table wasn't read.
     */
    val suci: Suci?
        get() = when {
            services.isEmpty() -> null
            124 !in services -> Suci.OFF
            125 in services -> Suci.BY_SIM
            else -> Suci.BY_PHONE
        }

    /**
     * Whether the subscriber number leaves concealed: false when SUCI is off or the card's preferred scheme is the null
     * scheme (an empty list too: no key provisioned means the null scheme, TS 33.501 §6.12.2); null when that can't be
     * known.
     */
    val suciConcealed: Boolean?
        get() = when (suci) {
            null -> null
            Suci.OFF -> false
            else -> cardSuci?.let { it.scheme != SuciScheme.NULL } ?: suciSchemes?.let { list -> list.firstOrNull()?.let { it.scheme != SuciScheme.NULL } ?: false }
        }

    /** The home network from the IMSI and MNC length: "262 07". */
    val home: SimPlmn?
        get() {
            val digits = imsi ?: return null
            if (digits.length < 6) return null
            val length = mncLength?.takeIf { it == 2 || it == 3 } ?: 2
            return SimPlmn(digits.take(3), digits.substring(3, 3 + length))
        }

    companion object {
        /**
         * Parses the card answers ([ModemInfoReads.card]: ICCID, EF.DIR records, ATR, in that order), the USIM
         * files by file id and EF.ECC's records; null if nothing could be read.
         */
        fun of(card: List<QmiReply?>, usim: Map<Int, QmiReply?>, ecc: List<QmiReply?> = emptyList()): SimFiles? {
            val atr = card.lastOrNull()?.takeIf { it.ok }?.value(0x10)?.let { value ->
                val length = value.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                value.copyOfRange(1, minOf(value.size, 1 + length)).joinToString("") { "%02X".format(it) }
            }
            return ofContents(content(card.firstOrNull()), card.drop(1).dropLast(1).mapNotNull(::content), atr, usim.mapValues { content(it.value) }, ecc = ecc.mapNotNull(::content))
        }

        /**
         * Decodes the files' raw bytes, however they were read: EF.ICCID, EF.DIR records, the ATR in hex, USIM files
         * by file id, the last-registration records and EF.ECC ([emergencyNumbers]); null if nothing could be read.
         */
        fun ofContents(
            iccidFile: ByteArray?,
            dir: List<ByteArray>,
            atr: String?,
            usim: Map<Int, ByteArray?>,
            locations: List<SimLocation> = emptyList(),
            ecc: List<ByteArray> = emptyList(),
        ): SimFiles? {
            val iccid = iccidFile?.let(::bcd)
            val apps = dir.mapNotNull(::dirRecord)
            val imsi = usim[ModemInfoReads.EF_IMSI]?.let(::imsi)
            val ad = usim[ModemInfoReads.EF_AD]
            val spn = usim[ModemInfoReads.EF_SPN]
            val ust = usim[ModemInfoReads.EF_UST]
            if (iccid == null && imsi == null && atr == null && apps.isEmpty()) return null
            return SimFiles(
                atr = atr,
                iccid = iccid,
                apps = apps,
                imsi = imsi,
                mncLength = ad?.takeIf { it.size >= 4 }?.let { it[3].toInt() and 0x0F }?.takeIf { it == 2 || it == 3 },
                spn = spn?.takeIf { it.size > 1 }?.let { text(it.copyOfRange(1, it.size)) }?.ifEmpty { null },
                spnCondition = spn?.firstOrNull()?.toInt()?.and(0xFF),
                services = ust?.let(::bits).orEmpty(),
                ehplmn = usim[ModemInfoReads.EF_EHPLMN]?.let { plmns(it, 3) }.orEmpty(),
                oplmn = usim[ModemInfoReads.EF_OPLMNWACT]?.let { plmns(it, 5) }.orEmpty(),
                fplmn = usim[ModemInfoReads.EF_FPLMN]?.let { plmns(it, 3) }.orEmpty(),
                locations = locations,
                suciSchemes = usim[ModemInfoReads.EF_SUCI_CALC_INFO]?.let(::suciSchemes),
                routingIndicator = usim[ModemInfoReads.EF_ROUTING_INDICATOR]?.takeIf { it.size >= 2 }?.let { bcd(it.copyOfRange(0, 2)) }?.ifEmpty { null },
                emergency = emergencyNumbers(ecc),
            )
        }

        /**
         * EF.ECC: a USIM record is the code (3 bytes of BCD, F-filled), an alpha identifier, and the service category
         * as its last byte (TS 31.102 §4.2.21); a GSM SIM's list holds bare 3-byte codes, passed here one by one
         * (TS 51.011 §10.3.27). Unused records (code FF FF FF) are skipped, and so are repeats.
         */
        internal fun emergencyNumbers(records: List<ByteArray>): List<SimEmergencyNumber> = records.mapNotNull { record ->
            if (record.size < 3) return@mapNotNull null
            val number = bcd(record.copyOfRange(0, 3)).ifEmpty { return@mapNotNull null }
            if (record.size < 4) return@mapNotNull SimEmergencyNumber(number, null, null)
            // An unwritten category byte (FF) is taken as none.
            val category = (record.last().toInt() and 0xFF).takeIf { it != 0xFF }?.and(0x7F)
            SimEmergencyNumber(number, alpha(record.copyOfRange(3, record.size - 1)).ifEmpty { null }, category)
        }.distinct()

        /**
         * An alpha identifier (TS 102 221 Annex A): the GSM default alphabet one character a byte, or UCS2 in full
         * (80), or as offsets from a base (81: 8-bit base for bits 15–8; 82: 16-bit base), where a byte with bit 8
         * clear is still a GSM character. FF fills the rest.
         */
        internal fun alpha(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            fun u8(o: Int) = bytes[o].toInt() and 0xFF
            val text = when (u8(0)) {
                0x80 -> {
                    var end = 1
                    while (end + 1 < bytes.size && !(u8(end) == 0xFF && u8(end + 1) == 0xFF)) end += 2
                    String(bytes, 1, end - 1, Charsets.UTF_16BE)
                }
                0x81, 0x82 -> {
                    val head = if (u8(0) == 0x81) 3 else 4
                    if (bytes.size < head) return ""
                    val base = if (u8(0) == 0x81) u8(2) shl 7 else (u8(2) shl 8) or u8(3)
                    buildString {
                        for (o in head until minOf(bytes.size, head + u8(1))) {
                            append(if (u8(o) and 0x80 != 0) (base + (u8(o) and 0x7F)).toChar() else Gsm7.char(u8(o)))
                        }
                    }
                }
                else -> Gsm7.unpacked(bytes)
            }
            return text.filter { it >= ' ' }.trim()
        }

        /**
         * EF.SUCI_Calc_Info (TS 31.102 §4.4.11.8): A0 holds (scheme, key index) pairs in priority order, A1 the home
         * network public keys as 80 (identifier) and 81 (key) pairs; key index n is the n-th key, 0 none. Null when
         * the list object is missing; an unwritten file (all FF) is null too.
         */
        internal fun suciSchemes(bytes: ByteArray): List<SuciScheme>? {
            val objects = berTlv(bytes, 0, bytes.size)
            val list = objects.firstOrNull { it.first == 0xA0 }?.second ?: return null
            val keys = objects.firstOrNull { it.first == 0xA1 }?.second?.let { berTlv(it, 0, it.size) }.orEmpty()
                .filter { it.first == 0x80 }.map { it.second.firstOrNull()?.toInt()?.and(0xFF) }
            return (0 until list.size / 2).map { index ->
                val keyIndex = list[index * 2 + 1].toInt() and 0xFF
                SuciScheme(list[index * 2].toInt() and 0xFF, if (keyIndex == 0) null else keys.getOrNull(keyIndex - 1))
            }
        }

        /**
         * Asks the card for a SUCI (GET IDENTITY in SUCI context, TS 31.102 §7.5.2: CLA 80, INS 78, P1 00, P2 01, Le
         * 00) through [send] (CLA, INS, P1, P2, P3; the answer ends with the status bytes) and returns its scheme. 61 xx
         * is fetched with GET RESPONSE, 6C xx asked again with that length. The card refuses (69 85) unless it
         * calculates the SUCI itself. Null when it gave none.
         */
        fun cardSuci(send: (cla: Int, ins: Int, p1: Int, p2: Int, p3: Int) -> ByteArray?): SuciScheme? {
            var answer = send(0x80, 0x78, 0x00, 0x01, 0x00) ?: return null
            repeat(3) {
                if (answer.size < 2) return null
                val sw1 = answer[answer.size - 2].toInt() and 0xFF
                val sw2 = answer[answer.size - 1].toInt() and 0xFF
                answer = when (sw1) {
                    0x90, 0x91 -> return identityScheme(answer.copyOfRange(0, answer.size - 2))
                    0x61 -> send(0x00, 0xC0, 0x00, 0x00, sw2) ?: return null
                    0x6C -> send(0x80, 0x78, 0x00, 0x01, sw2) ?: return null
                    else -> return null
                }
            }
            return null
        }

        /**
         * The scheme in GET IDENTITY's answer: tag A1 around a SUCI coded as the 5GS mobile identity from its octet 4
         * (TS 31.102 §7.5.2.1, TS 24.501 §9.11.3.4): type and SUPI format, MCC MNC (3), routing indicator (2),
         * protection scheme (low 4 bits), home network public key identifier, then the scheme output, which is not
         * kept (the null scheme puts the subscriber number there). Only the IMSI form is read.
         */
        internal fun identityScheme(bytes: ByteArray): SuciScheme? {
            val suci = berTlv(bytes, 0, bytes.size).firstOrNull { it.first == 0xA1 }?.second ?: return null
            if (suci.size < 8) return null
            val head = suci[0].toInt() and 0xFF
            // Type of identity 1 (SUCI), SUPI format 0 (IMSI).
            if (head and 0x07 != 1 || (head shr 4) and 0x07 != 0) return null
            val scheme = suci[6].toInt() and 0x0F
            return SuciScheme(scheme, if (scheme == SuciScheme.NULL) null else suci[7].toInt() and 0xFF)
        }

        /** BER-TLV objects with one-byte tags (lengths up to 82 xx xx) until the end or FF filler. */
        private fun berTlv(bytes: ByteArray, from: Int, to: Int): List<Pair<Int, ByteArray>> = buildList {
            var o = from
            while (o + 2 <= to) {
                val tag = bytes[o].toInt() and 0xFF
                if (tag == 0xFF || tag == 0x00) break
                var length = bytes[o + 1].toInt() and 0xFF
                var head = 2
                if (length == 0x81 || length == 0x82) {
                    val count = length - 0x80
                    if (o + 2 + count > to) break
                    length = (0 until count).fold(0) { value, index -> (value shl 8) or (bytes[o + 2 + index].toInt() and 0xFF) }
                    head += count
                } else if (length > 0x7F) {
                    break
                }
                if (o + head + length > to) break
                add(tag to bytes.copyOfRange(o + head, o + head + length))
                o += head + length
            }
        }

        /**
         * Last registrations from the card's location files (TS 31.102 §4.2.17, 4.2.23, 4.2.91, 4.4.11.2); a domain
         * whose file is empty (all FF, never registered there) is skipped.
         */
        fun locations(loci: ByteArray?, psLoci: ByteArray?, epsLoci: ByteArray?, nrLoci: ByteArray?): List<SimLocation> = buildList {
            fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
            fun hex(b: ByteArray, from: Int, count: Int) = (from until from + count).joinToString("") { "%02X".format(b[it]) }
            fun blank(b: ByteArray, from: Int, count: Int) = (from until from + count).all { u8(b, it) == 0xFF }
            fun area(b: ByteArray, o: Int, name: String, bytes: Int): String? {
                val plmn = plmns(b.copyOfRange(o, o + 3), 3).firstOrNull() ?: return null
                val code = (0 until bytes).fold(0) { value, index -> (value shl 8) or u8(b, o + 3 + index) }
                return "$plmn · $name $code"
            }
            // TMSI 4, LAI 5, 1 spare, status.
            loci?.takeIf { it.size >= 11 }?.let { b ->
                val tmsi = if (blank(b, 0, 4)) null else "H:" + hex(b, 0, 4)
                val lai = area(b, 4, "LAC", 2)
                if (tmsi != null || lai != null) add(SimLocation("CS", tmsi, lai, STATUS_LOCI[u8(b, 10) and 0x07]))
            }
            // P-TMSI 4, P-TMSI signature 3, RAI 6 (last byte the RAC), status.
            psLoci?.takeIf { it.size >= 14 }?.let { b ->
                val ptmsi = if (blank(b, 0, 4)) null else "H:" + hex(b, 0, 4)
                val rai = area(b, 7, "LAC", 2)?.let { "$it · RAC ${u8(b, 12)}" }
                if (ptmsi != null || rai != null) add(SimLocation("PS", ptmsi, rai, STATUS_PSLOCI[u8(b, 13) and 0x07]))
            }
            // GUTI as an EPS mobile identity from its length (0B F6, PLMN, MME group and code, M-TMSI), TAI, status.
            epsLoci?.takeIf { it.size >= 18 }?.let { b ->
                val guti = if (u8(b, 0) != 0x0B || blank(b, 2, 10)) null else plmns(b.copyOfRange(2, 5), 3).firstOrNull()?.let { plmn ->
                    "$plmn ${(u8(b, 5) shl 8) or u8(b, 6)} ${u8(b, 7)} H:${hex(b, 8, 4)}"
                }
                val tai = area(b, 12, "TAC", 2)
                if (guti != null || tai != null) add(SimLocation("EPS", guti, tai, STATUS_EPSLOCI[u8(b, 17) and 0x07]))
            }
            // 5G-GUTI as a 5GS mobile identity from its length (00 0B F2, PLMN, AMF region, set and pointer, 5G-TMSI),
            // TAI, status.
            nrLoci?.takeIf { it.size >= 20 }?.let { b ->
                val guti = if (u8(b, 1) != 0x0B || blank(b, 3, 10)) null else plmns(b.copyOfRange(3, 6), 3).firstOrNull()?.let { plmn ->
                    val set = (u8(b, 7) shl 2) or (u8(b, 8) shr 6)
                    "$plmn %02X %03X %02X H:%s".format(u8(b, 6), set, u8(b, 8) and 0x3F, hex(b, 9, 4))
                }
                val tai = area(b, 13, "TAC", 3)
                if (guti != null || tai != null) add(SimLocation("5GS", guti, tai, STATUS_EPSLOCI[u8(b, 19) and 0x07]))
            }
        }

        private val STATUS_LOCI = mapOf(0 to "updated", 1 to "not updated", 2 to "PLMN not allowed", 3 to "location area not allowed")
        private val STATUS_PSLOCI = mapOf(0 to "updated", 1 to "not updated", 2 to "PLMN not allowed", 3 to "routing area not allowed")
        private val STATUS_EPSLOCI = mapOf(0 to "updated", 1 to "not updated", 2 to "roaming not allowed")

        /** File bytes from a READ TRANSPARENT / READ RECORD answer: TLV 0x11, a length and the content; SW 90 00. */
        private fun content(frame: QmiReply?): ByteArray? {
            if (frame == null || !frame.ok) return null
            val sw = frame.value(0x10)
            if (sw != null && sw.size >= 2 && (sw[0].toInt() and 0xFF) != 0x90 && (sw[0].toInt() and 0xFF) != 0x91) return null
            val value = frame.value(0x11) ?: return null
            if (value.size < 2) return null
            val length = (value[0].toInt() and 0xFF) or ((value[1].toInt() and 0xFF) shl 8)
            return value.copyOfRange(2, minOf(value.size, 2 + length))
        }

        /** Swapped-nibble BCD (ICCID), up to the first filler. */
        private fun bcd(bytes: ByteArray): String = buildString {
            for (b in bytes) {
                val low = b.toInt() and 0x0F
                val high = (b.toInt() shr 4) and 0x0F
                if (low > 9) break
                append(low)
                if (high > 9) break
                append(high)
            }
        }

        /** EF.IMSI: a length, then the parity nibble and digits (TS 31.102 §4.2.2). */
        private fun imsi(bytes: ByteArray): String? {
            if (bytes.size < 2) return null
            val length = bytes[0].toInt() and 0xFF
            if (length < 1 || length > 8 || bytes.size < 1 + length) return null
            val digits = bcd(bytes.copyOfRange(1, 1 + length))
            return digits.drop(1).takeIf { it.length >= 6 }
        }

        /** An EF.DIR record: template 61 holding the AID (4F) and a label (50). */
        private fun dirRecord(bytes: ByteArray): SimApp? {
            if (bytes.size < 2 || (bytes[0].toInt() and 0xFF) != 0x61) return null
            var o = 2
            val end = minOf(bytes.size, 2 + (bytes[1].toInt() and 0xFF))
            var aid: String? = null
            var label: String? = null
            while (o + 2 <= end) {
                val tag = bytes[o].toInt() and 0xFF
                val length = bytes[o + 1].toInt() and 0xFF
                if (o + 2 + length > end) break
                val value = bytes.copyOfRange(o + 2, o + 2 + length)
                if (tag == 0x4F) aid = value.joinToString("") { "%02x".format(it) }
                if (tag == 0x50) label = text(value)
                o += 2 + length
            }
            return aid?.let { SimApp(it, label?.ifEmpty { null }) }
        }

        /** Service tables: bit n (from 1) set means service n is available. */
        private fun bits(bytes: ByteArray): Set<Int> = buildSet {
            bytes.forEachIndexed { index, b -> for (bit in 0 until 8) if ((b.toInt() shr bit) and 1 == 1) add(index * 8 + bit + 1) }
        }

        /** PLMN lists: 3 bytes per PLMN (TS 24.008 order), plus 2 of access technologies in the "with ACT" files. */
        private fun plmns(bytes: ByteArray, stride: Int): List<SimPlmn> = (0 until bytes.size / stride).mapNotNull { index ->
            val o = index * stride
            if ((bytes[o].toInt() and 0xFF) == 0xFF) return@mapNotNull null
            val d = IntArray(6)
            d[0] = bytes[o].toInt() and 0x0F; d[1] = (bytes[o].toInt() shr 4) and 0x0F
            d[2] = bytes[o + 1].toInt() and 0x0F; d[5] = (bytes[o + 1].toInt() shr 4) and 0x0F
            d[3] = bytes[o + 2].toInt() and 0x0F; d[4] = (bytes[o + 2].toInt() shr 4) and 0x0F
            if (d.take(5).any { it > 9 }) return@mapNotNull null
            val mcc = "${d[0]}${d[1]}${d[2]}"
            val mnc = "${d[3]}${d[4]}" + if (d[5] <= 9) "${d[5]}" else ""
            val technologies = if (stride == 5) access((bytes[o + 3].toInt() and 0xFF) shl 8 or (bytes[o + 4].toInt() and 0xFF)) else emptyList()
            SimPlmn(mcc, mnc, technologies)
        }

        /** Access technology bits (TS 31.102 §4.2.5): UTRAN, E-UTRAN, NG-RAN, GSM. */
        private fun access(bits: Int): List<String> = buildList {
            if (bits and 0x8000 != 0) add("UMTS")
            if (bits and 0x4000 != 0) add("LTE")
            if (bits and 0x0800 != 0) add("NR")
            if (bits and 0x0080 != 0) add("GSM")
        }

        private fun text(bytes: ByteArray): String = String(bytes.filter { (it.toInt() and 0xFF) != 0xFF }.toByteArray(), Charsets.ISO_8859_1).filter { it >= ' ' }.trim()

        /** USIM services by number (TS 31.102 V20.1.0 §4.2.8); 26, 33, 50 and 98 have no function, and 33 must be set. */
        val SERVICE_NAMES: Map<Int, String> = mapOf(
            1 to "Local Phone Book", 2 to "Fixed Dialling Numbers", 3 to "Extension 2", 4 to "Service Dialling Numbers",
            5 to "Extension 3", 6 to "Barred Dialling Numbers", 7 to "Extension 4", 8 to "Outgoing Call Information",
            9 to "Incoming Call Information", 10 to "Short Message Storage", 11 to "Short Message Status Reports",
            12 to "Short Message Service Parameters", 13 to "Advice of Charge", 14 to "Capability Configuration Parameters 2",
            15 to "Cell Broadcast Message Identifier", 16 to "Cell Broadcast Message Identifier Ranges", 17 to "Group Identifier Level 1",
            18 to "Group Identifier Level 2", 19 to "Service Provider Name", 20 to "User controlled PLMN selector with Access Technology",
            21 to "MSISDN", 22 to "Image", 23 to "Localised Service Areas", 24 to "eMLPP", 25 to "Automatic Answer for eMLPP",
            26 to "Reserved", 27 to "GSM Access", 28 to "Data download via SMS-PP", 29 to "Data download via SMS-CB", 30 to "Call Control by USIM",
            31 to "MO-SMS Control by USIM", 32 to "RUN AT COMMAND", 33 to "Reserved (always 1)", 34 to "Enabled Services Table",
            35 to "APN Control List", 36 to "Depersonalisation Control Keys", 37 to "Co-operative Network List", 38 to "GSM security context",
            39 to "CPBCCH Information", 40 to "Investigation Scan", 41 to "MExE", 42 to "Operator controlled PLMN selector with Access Technology",
            43 to "HPLMN selector with Access Technology", 44 to "Extension 5", 45 to "PLMN Network Name", 46 to "Operator PLMN List",
            47 to "Mailbox Dialling Numbers", 48 to "Message Waiting Indication Status", 49 to "Call Forwarding Indication Status",
            50 to "Reserved", 51 to "Service Provider Display Information", 52 to "MMS", 53 to "Extension 8", 54 to "Call control on GPRS by USIM",
            55 to "MMS User Connectivity Parameters", 56 to "Network's indication of alerting", 57 to "VGCS Group Identifier List",
            58 to "VBS Group Identifier List", 59 to "Pseudonym", 60 to "User controlled PLMN selector for I-WLAN",
            61 to "Operator controlled PLMN selector for I-WLAN", 62 to "User controlled WSID list", 63 to "Operator controlled WSID list",
            64 to "VGCS security", 65 to "VBS security", 66 to "WLAN Reauthentication Identity", 67 to "Multimedia Messages Storage",
            68 to "Generic Bootstrapping Architecture", 69 to "MBMS security", 70 to "Data download via USSD", 71 to "Equivalent HPLMN",
            72 to "Additional TERMINAL PROFILE", 73 to "Equivalent HPLMN Presentation Indication", 74 to "Last RPLMN Selection Indication",
            75 to "OMA BCAST Smart Card Profile", 76 to "GBA-based Local Key Establishment", 77 to "Terminal Applications",
            78 to "Service Provider Name Icon", 79 to "PLMN Network Name Icon", 80 to "Connectivity Parameters for USIM IP connections",
            81 to "Home I-WLAN Specific Identifier List", 82 to "I-WLAN Equivalent HPLMN Presentation Indication",
            83 to "I-WLAN HPLMN Priority Indication", 84 to "I-WLAN Last Registered PLMN", 85 to "EPS Mobility Management Information",
            86 to "Allowed CSG Lists", 87 to "Call control on EPS PDN connection by USIM", 88 to "HPLMN Direct Access", 89 to "eCall Data",
            90 to "Operator CSG Lists", 91 to "SM over IP", 92 to "CSG Display Control", 93 to "Communication Control for IMS by USIM",
            94 to "Extended Terminal Applications", 95 to "UICC access to IMS", 96 to "NAS configuration by USIM",
            97 to "PWS configuration by USIM", 98 to "Reserved", 99 to "URI support by UICC", 100 to "Extended EARFCN support", 101 to "ProSe",
            102 to "USAT Application Pairing", 103 to "Media Type support", 104 to "IMS call disconnection cause",
            105 to "URI support for MO SHORT MESSAGE CONTROL", 106 to "ePDG configuration Information support",
            107 to "ePDG configuration Information configured", 108 to "ACDC support", 109 to "Mission Critical Services",
            110 to "ePDG configuration for Emergency Service support", 111 to "ePDG configuration for Emergency Service configured",
            112 to "eCall Data over IMS", 113 to "URI support for SMS-PP DOWNLOAD", 114 to "From Preferred", 115 to "IMS configuration data",
            116 to "TV configuration", 117 to "3GPP PS Data Off", 118 to "3GPP PS Data Off Service List", 119 to "V2X",
            120 to "XCAP Configuration Data", 121 to "EARFCN list for MTC/NB-IoT UEs", 122 to "5GS Mobility Management Information",
            123 to "5G Security Parameters", 124 to "Subscription identifier privacy support", 125 to "SUCI calculation by the USIM",
            126 to "UAC Access Identities support", 127 to "Control plane-based steering of UE in VPLMN", 128 to "Call control on PDU Session by USIM",
            129 to "5GS Operator PLMN List", 130 to "SUPI of type NSI, GLI or GCI", 131 to "3GPP PS Data Off separate Home and Roaming lists",
            132 to "URSP by USIM", 133 to "5G Security Parameters extended", 134 to "MuD and MiD configuration data",
            135 to "Trusted non-3GPP access networks by USIM", 136 to "Multiple records of NAS security context",
            137 to "Pre-configured CAG information list", 138 to "SOR-CMCI storage in USIM", 139 to "5G ProSe",
            140 to "Disaster roaming information in USIM", 141 to "Pre-configured eDRX parameters", 142 to "5G NSWO support",
            143 to "PWS configuration for SNPN in USIM",
            144 to "Multiplier Coefficient for Higher Priority PLMN search via NG-RAN satellite access",
            145 to "KAUSF derivation configuration", 146 to "Network Identifier for SNPN",
            147 to "5MBS UE pre-configuration", 148 to "Operator controlled signal threshold per access technology",
            149 to "A2X", 150 to "IMS Data Channel Indication", 151 to "Operator controlled Lower Selection-priority PLMN (LSP)",
            152 to "Periodic PLMN search timer for non-LSP",
        )
    }
}

/**
 * An EFS entry as the diagnostics helper lists it: [type] (0 file, 1 directory, 2 link, 15 NV item), [size], [mode]
 * (file kind in the top bits; 0 from helpers that don't report it), last write time ([modified], seconds; 0 where the
 * modem keeps none) and, for a link, its target.
 */
data class EfsEntry(val name: String, val type: Int, val size: Int, val mode: Int = 0, val modified: Long = 0, val link: String? = null) {
    val directory: Boolean get() = type == 1

    /** An NV item file: a setting the modem keeps outside its defaults. */
    val item: Boolean get() = type == 15 || mode and KIND == ITEM

    val linked: Boolean get() = type == 2 || mode and KIND == LINK || link != null

    /** Permission bits: the mode without the kind; -1 where no mode was reported. */
    val permissions: Int get() = if (mode == 0) -1 else mode and PERMISSIONS

    companion object {
        const val KIND = 0xF000
        const val PERMISSIONS = 0xFFF
        const val ITEM = 0xE000
        const val LINK = 0xA000
        const val FOLDER = 0x4000

        /** The time a modem gives an undated file: the first second of GPS time. */
        const val UNDATED = 315_964_800L
    }
}

/** A directory's entries; [cut] if the modem stopped answering before the end. */
class EfsListing(val entries: List<EfsEntry>, val cut: Boolean)

/** The modem's stat of one path: mode, size, time, and the target if it is a link. */
class EfsStat(val mode: Int, val size: Int, val modified: Long, val link: String?) {
    val directory: Boolean get() = mode and EfsEntry.KIND == EfsEntry.FOLDER
    val item: Boolean get() = mode and EfsEntry.KIND == EfsEntry.ITEM

    /** Permission bits: the mode without the kind. */
    val permissions: Int get() = mode and EfsEntry.PERMISSIONS
}

/** EFS capacity in bytes: total and free. */
class EfsSpace(val total: Long, val left: Long)

/** A numbered NV item as the modem returns it: [status] 0 with its 128 bytes, 5 never set, 6 no such item. */
class NvItem(val status: Int, val content: ByteArray)
