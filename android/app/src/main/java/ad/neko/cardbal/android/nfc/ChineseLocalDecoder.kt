package ad.neko.cardbal.android.nfc

import android.nfc.Tag
import android.nfc.tech.IsoDep
import ad.neko.cardbal.android.data.*
import ad.neko.cardbal.android.util.hexString
import ad.neko.cardbal.android.util.hexToBytes
import kotlinx.datetime.Instant
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.ZoneId

/** Independent implementation of public PBOC wire facts. See docs/decoding/china-local.md. */
internal object ChineseLocalProtocol {
    class SuzhouPIN(val cardInfo: ByteArray, val digits: ByteArray)
    enum class Kind(val aids: List<String>, val family: String, val city: String?) {
        // Specific names before Beijing's generic short ones.
        Shenzhen(listOf("5041592E535A54"), "Shenzhen Tong", "Shenzhen"),
        Wuhan(listOf("4150312E5748435443"), "Wuhan Tong", "Wuhan"),
        // The purse is PAY.TICL; PAY.APPY holds the card details (and is tried for the purse when TICL is absent).
        Lingnan(listOf(LINGNAN_PURSE_AID, LINGNAN_INFO_AID), "Lingnan Pass", "Guangzhou"),
        Suzhou(listOf("535558494E2E4444463031"), "Suzhou Citizen Card", "Suzhou"),
        Beijing(listOf("4F43", "50424F43"), "Beijing Yikatong", "Beijing"),
        // A purse found by file ID whose application gives no name that identifies the issuer.
        Unnamed(emptyList(), "Mainland Transit Card", null);
        companion object { fun from(family: String) = entries.firstOrNull { it.family.equals(family, true) } }
    }
    const val LINGNAN_PURSE_AID = "5041592E5449434C" // PAY.TICL
    const val LINGNAN_INFO_AID = "5041592E41505059" // PAY.APPY
    /** The standard purse directory (DF 1001 of the master file), reported as the AID of a purse read there. */
    const val PURSE_DF = "1001"
    private const val TIANFU_AID = "D156000015B9ABB9B2D3A6D3C3"
    /** Applications with their own readers. On such a card DF 1001 is not another purse. */
    private val otherPurses = listOf("A000000632010105", "A00000000386980701", MacauPassDecoder.APPLICATION_AID, TIANFU_AID)
    /** Lingnan Pass member cards by issuer code (byte 49 of the PAY.APPY details) to card name and issuing city, as Trip Reader names them. */
    val lingnanIssuers = mapOf(
        1 to ("羊城通" to "广州市"), 17 to ("广佛通" to "佛山市"), 48 to ("红海通" to "汕尾市"), 53 to ("五邑通" to "江门市"),
        64 to ("肇庆通" to "肇庆市"), 72 to ("惠州通" to "惠州市"), 80 to ("湛江通" to "湛江市"), 82 to ("韶州通" to "韶关市"),
        83 to ("河源通" to "河源市"), 84 to ("漠江通" to "阳江市"), 85 to ("广达通" to "清远市"), 86 to ("茂名通" to "茂名市"),
        87 to ("嘉应通" to "梅州市"), 89 to ("榕江通" to "揭阳市"), 96 to ("云浮通" to "云浮市"), 97 to ("潮州通" to "潮州市"),
    )
    /** The city of a Lingnan Pass ledger record, from the leading terminal bytes 10-12. */
    fun lingnanRecordCity(bytes: ByteArray): String? {
        if (bytes.size != 23) return null
        return when (bytes[10].toInt() and 255) {
            0x01 -> if (bytes[12] == 0.toByte()) "广州市" else "广东省"
            0x88 -> lingnanIssuers[bytes[11].toInt() and 255]?.second
            else -> null
        }
    }
    data class File(val sfi: Int, val data: ByteArray)
    data class Record(val number: Int, val data: ByteArray)
    data class Result(val kind: Kind, val aid: String, val selection: ByteArray, val balance: ByteArray?, val balanceMinor: Long?,
        val serial: String?, val issueDate: String?, val expiryDate: String?, val files: List<File>, val records: List<Record>,
        /** Another application of the card that supplied its details (Lingnan Pass: PAY.APPY). */
        val infoAid: String? = null, val infoSelection: ByteArray? = null,
        /** Lingnan Pass issuer code; [lingnanIssuers] names the known ones. */
        val issuer: Int? = null, val balanceAccess: String? = null)
    data class History(val date: Instant, val amountMinor: Long?, val type: Int, val terminal: String, val counter: Int)

    fun balanceMinor(bytes: ByteArray): Long? {
        if (bytes.size != 4 || bytes.all { it == 0xFF.toByte() }) return null
        // Bit 31 is a flag; the remaining 31 bits include a sign bit for overdrafts.
        val value = uint(bytes) and 0x7FFFFFFF
        return if (value and 0x40000000 == 0L) value else value - 0x80000000
    }
    fun history(bytes: ByteArray, kind: Kind? = null): History? {
        if (bytes.size != 23) return null
        val date = bcdDate(bytes.copyOfRange(16, 23)) ?: return null
        val amount = uint(bytes.copyOfRange(if (kind == Kind.Suzhou) 6 else 5, 9))
        if (amount > Int.MAX_VALUE) return null
        val type = bytes[9].toInt() and 255
        return History(date, when (type) { 2 -> amount; 6, 9 -> -amount; else -> null },
            type, bytes.copyOfRange(10, 16).hexString(), uint(bytes.copyOfRange(0, 2)).toInt())
    }
    fun read(suzhouPIN: SuzhouPIN? = null, exchange: (ByteArray) -> ByteArray): Result? {
        var status: Int? = null
        fun command(request: ByteArray): ByteArray? {
            var current = request; val output = ByteArrayOutputStream(); var corrected = false
            repeat(16) {
                status = null
                val response = runCatching { exchange(current) }.getOrNull() ?: return null
                if (response.size < 2) return null
                val sw1 = response[response.size - 2].toInt() and 255; val sw2 = response.last().toInt() and 255
                status = (sw1 shl 8) or sw2
                if (sw1 == 0x6C && !corrected) {
                    current = current.clone().also { it[it.lastIndex] = sw2.toByte() }; corrected = true
                } else {
                    if (!(sw1 == 0x90 && sw2 == 0) && sw1 != 0x61) return null
                    if (output.size() + response.size - 2 > 2048) return null
                    output.write(response, 0, response.size - 2)
                    if (sw1 == 0x90) return output.toByteArray()
                    current = byteArrayOf(0, 0xC0.toByte(), 0, 0, sw2.toByte()); corrected = false
                }
            }
            return null
        }
        fun select(aid: String) = command(Iso7816Protocol.selectCommand(aid))
        /** Ledger records from the current application, or [first] if its record 1 was already read. */
        fun ledger(recordP2: Int, first: ByteArray?): List<Record> = buildList {
            for (number in 1..30) {
                val bytes = (if (number == 1) first else command(byteArrayOf(0, 0xB2.toByte(), number.toByte(), recordP2.toByte(), 23))) ?: break
                if (bytes.size != 23 || bytes.all { it == 0.toByte() || it == 0xFF.toByte() }) break
                add(Record(number, bytes))
            }
        }
        var named: Kind? = null
        /**
         * The purse of a card that answers by file ID rather than by application name: master file
         * 3F00, then DF 1001. Beijing cards keep their details in the master file.
         */
        fun readByFileID(): Result? {
            if (named != null && named != Kind.Shenzhen && named != Kind.Beijing) return null
            if (otherPurses.any { select(it) != null }) return null
            if (command("00A40000023F0000".hexToBytes()) == null && select("315041592E5359532E4444463031") == null) return null
            fun file(sfi: Int) = command(byteArrayOf(0, 0xB0.toByte(), (0x80 or sfi).toByte(), 0, 0))
            val beijingInfo = file(4)
            val beijing = metadata(Kind.Beijing, beijingInfo, null, null, byteArrayOf()).takeIf { it.first != null && it.second != null && it.third != null }
            val selection = command("00A4000002100100".hexToBytes()) ?: return null
            val dfName = tlv(0x84, selection)?.hexString()?.uppercase()
            val kind = when {
                beijing != null -> Kind.Beijing
                named == Kind.Shenzhen || dfName in Kind.Shenzhen.aids -> Kind.Shenzhen
                else -> Kind.Unnamed
            }
            val files = mutableListOf<File>()
            val info = if (kind == Kind.Beijing) beijingInfo else file(0x15)
            info?.let { files.add(File(if (kind == Kind.Beijing) 4 else 0x15, it)) }
            val metadata = beijing ?: metadata(kind, info, null, null, selection)
            // DF 1001 is common to many PBOC cards, so an unnamed one needs a complete details file.
            if (kind == Kind.Unnamed && (metadata.first == null || metadata.second == null || metadata.third == null)) return null
            val balance = command("805C000204".hexToBytes()) ?: return null
            val minor = balanceMinor(balance) ?: return null
            val first = command("00B201C417".hexToBytes()) ?: command("00B201C400".hexToBytes())
            return Result(kind, PURSE_DF, selection, balance, minor, metadata.first, metadata.second, metadata.third, files, ledger(0xC4, first))
        }
        for (kind in Kind.entries) {
            // Lingnan Pass keeps its details in PAY.APPY: SFI 15 (Trip Reader reads all 70 bytes), else the
            // shorter FCI tag 9F0C copy that NFSee reads.
            var lingnanInfo: Pair<ByteArray, ByteArray?>? = null
            if (kind == Kind.Lingnan) select(LINGNAN_INFO_AID)?.let { fci ->
                lingnanInfo = fci to (command("00B0950000".hexToBytes()) ?: tlv(0x9F0C, fci))
            }
            for (aid in kind.aids) {
                if (kind == Kind.Lingnan && aid == LINGNAN_INFO_AID && lingnanInfo == null) continue // Already tried above.
                val selection = select(aid) ?: continue
                if (named == null) named = kind
                var usesPurseDF = false
                val suzhouInfo = if (kind == Kind.Suzhou) command("00B0950000".hexToBytes()) else null
                val balanceCommand = (if (kind == Kind.Suzhou) "805C000104" else "805C000204").hexToBytes()
                var balance = command(balanceCommand)
                if (kind == Kind.Suzhou && status == 0x6A86) {
                    balanceCommand[3] = 2
                    balance = command(balanceCommand)
                }
                var balanceAccess: String? = null
                if (kind == Kind.Suzhou && status == 0x6982) {
                    balanceAccess = "Wallet PIN required"
                    if (suzhouPIN != null && suzhouPIN.digits.size == 3 && suzhouInfo?.size == 30 && suzhouInfo.contentEquals(suzhouPIN.cardInfo)) {
                        val verification = runCatching { exchange("0020000003".hexToBytes() + suzhouPIN.digits) }.getOrNull()
                        when (verification?.hexString()) {
                            "9000" -> {
                                balanceAccess = null
                                balance = command(balanceCommand)
                            }
                            "6983", "63C0" -> balanceAccess = "Wallet PIN blocked"
                            else -> balanceAccess = "Wallet PIN verification failed"
                        }
                    }
                }
                if (balance == null && kind == Kind.Beijing && command("00A4000002100100".hexToBytes()) != null) {
                    usesPurseDF = true
                    balance = command("805C000204".hexToBytes())
                }
                val minor = balance?.let(::balanceMinor)
                if (minor == null && kind != Kind.Suzhou) continue
                fun file(sfi: Int): ByteArray? {
                    select(aid)
                    command(byteArrayOf(0, 0xB0.toByte(), (0x80 or sfi).toByte(), 0, 0))?.let { return it }
                    for (path in listOf(byteArrayOf(0x10, 1, 0, sfi.toByte()), byteArrayOf(0, sfi.toByte()))) {
                        select(aid)
                        if (command(byteArrayOf(0, 0xA4.toByte(), 8, 0, path.size.toByte()) + path + byteArrayOf(0)) != null)
                            command("00B0000000".hexToBytes())?.let { return it }
                    }
                    if (kind != Kind.Shenzhen && kind != Kind.Lingnan && command("00A40000023F0000".hexToBytes()) != null)
                        return command(byteArrayOf(0, 0xB0.toByte(), (0x80 or sfi).toByte(), 0, 0))
                    return null
                }
                val infoSfi = when (kind) { Kind.Beijing -> 4; Kind.Wuhan -> 5; else -> 0x15 }
                val files = mutableListOf<File>()
                val info = when (kind) {
                    Kind.Suzhou -> suzhouInfo
                    Kind.Lingnan -> lingnanInfo?.second ?: file(infoSfi)
                    else -> file(infoSfi)
                }?.also { files.add(File(infoSfi, it)) }
                if (kind == Kind.Suzhou && minor == null &&
                    (info == null || info.size != 30 || info.none { it != 0.toByte() && it != 0xFF.toByte() })) continue
                val serialFile = if (kind == Kind.Wuhan) file(10)?.also { files.add(File(10, it)) } else null
                val validityFile = if (kind == Kind.Shenzhen) file(0x1A)?.also { files.add(File(0x1A, it)) } else null
                val metadata = metadata(kind, info, serialFile, validityFile, selection)
                // Short generic PBOC names require corroborating Beijing metadata.
                if (kind == Kind.Beijing && (metadata.first == null || metadata.second == null || metadata.third == null)) continue
                if (kind != Kind.Suzhou) select(aid)
                if (usesPurseDF) command("00A4000002100100".hexToBytes())
                var recordP2 = 0xC4
                var firstRecord = command(byteArrayOf(0, 0xB2.toByte(), 1, recordP2.toByte(), 23))
                if (firstRecord == null && kind != Kind.Suzhou) {
                    for (path in listOf("10010018", "0018")) {
                        select(aid)
                        val bytes = path.hexToBytes()
                        if (command(byteArrayOf(0, 0xA4.toByte(), 8, 0, bytes.size.toByte()) + bytes + byteArrayOf(0)) != null) {
                            recordP2 = 4
                            firstRecord = command(byteArrayOf(0, 0xB2.toByte(), 1, recordP2.toByte(), 23))
                            if (firstRecord != null) break
                        }
                    }
                }
                val records = ledger(recordP2, firstRecord)
                val details = lingnanInfo?.takeIf { kind == Kind.Lingnan && aid != LINGNAN_INFO_AID }
                return Result(kind, aid, selection, balance.takeIf { minor != null }, minor, metadata.first, metadata.second, metadata.third, files, records,
                    details?.let { LINGNAN_INFO_AID }, details?.first,
                    info?.takeIf { kind == Kind.Lingnan && it.size > 49 }?.let { it[49].toInt() and 255 }, balanceAccess)
            }
        }
        return readByFileID()
    }
    private fun metadata(kind: Kind, data: ByteArray?, serialFile: ByteArray?, validityFile: ByteArray?, selection: ByteArray): Triple<String?, String?, String?> {
        val info = data ?: if (kind == Kind.Shenzhen) tlv(0x8C, selection) else null
        fun date(offset: Int, file: ByteArray? = info): String? {
            val bytes = file?.takeIf { it.size >= offset + 4 }?.copyOfRange(offset, offset + 4) ?: return null
            if (bcdDate(bytes + byteArrayOf(0, 0, 0)) == null) return null
            val text = bytes.hexString()
            return "${text.substring(0, 4)}-${text.substring(4, 6)}-${text.substring(6)}"
        }
        val serial = when (kind) {
            Kind.Suzhou -> info?.takeIf { it.size == 30 }?.copyOfRange(10, 20)?.takeIf(::validSerial)?.hexString()?.takeIf { number -> number.all { it in '0'..'9' } }
            Kind.Shenzhen -> info?.takeIf { it.size >= 20 }?.copyOfRange(16, 20)?.takeIf(::validSerial)?.let {
                val value = uint(it.reversedArray()); val sum = value.toString().sumOf { digit -> digit.digitToInt() }
                "$value(${(10 - sum % 10) % 10})"
            }
            Kind.Wuhan -> serialFile?.takeIf { it.size >= 5 }?.copyOfRange(0, 5)?.takeIf(::validSerial)?.hexString()
            Kind.Beijing -> info?.takeIf { it.size >= 32 }?.copyOfRange(0, 8)?.takeIf(::validSerial)?.hexString()
            // The whole card-number field; how an unknown issuer prints it is not known.
            Kind.Unnamed -> info?.takeIf { it.size >= 28 }?.copyOfRange(10, 20)?.takeIf(::validSerial)?.hexString()
            // Card number: bytes 11-15 of the details (NFSee, Trip Reader).
            Kind.Lingnan -> info?.takeIf { it.size >= 16 }?.copyOfRange(11, 16)?.takeIf(::validSerial)?.hexString()
        }
        // Trip Reader reads only an expiry date for Lingnan Pass, at bytes 27-30.
        if (kind == Kind.Lingnan) return Triple(serial, null, date(27))
        val issue = date(if (kind == Kind.Beijing) 24 else 20)
        // Trip Reader takes the Shenzhen Tong expiry from SFI 1A bytes 4-7 when the card has that file.
        val expiry = (if (kind == Kind.Shenzhen) date(4, validityFile) else null) ?: date(when (kind) { Kind.Beijing -> 28; Kind.Wuhan -> 16; else -> 24 })
        return if (issue != null && expiry != null && issue > expiry) Triple(serial, null, null) else Triple(serial, issue, expiry)
    }
    private fun validSerial(bytes: ByteArray) = bytes.any { it != 0.toByte() } && bytes.any { it != 0xFF.toByte() }
    private fun bcdDate(bytes: ByteArray): Instant? {
        if (bytes.size != 7 || bytes.any { (it.toInt() and 15) > 9 || (it.toInt() ushr 4 and 15) > 9 }) return null
        val n = bytes.map { (it.toInt() ushr 4 and 15) * 10 + (it.toInt() and 15) }
        val year = n[0] * 100 + n[1]
        if (year !in 1900..2200) return null
        val local = runCatching { LocalDateTime.of(year, n[2], n[3], n[4], n[5], n[6]) }.getOrNull() ?: return null
        val offset = ZoneId.of("Asia/Shanghai").rules.getValidOffsets(local).singleOrNull() ?: return null
        return Instant.fromEpochSeconds(local.toEpochSecond(offset))
    }
    /** [wanted] is the whole tag: 0x8C, or 0x9F0C for a two-byte tag. */
    private fun tlv(wanted: Int, bytes: ByteArray, depth: Int = 0): ByteArray? {
        if (depth >= 8) return null
        var position = 0
        while (position + 2 <= bytes.size) {
            val first = bytes[position++].toInt() and 255
            var tag = first
            if (first and 31 == 31) do {
                if (position >= bytes.size || tag > 0xFFFFFF) return null
                tag = (tag shl 8) or (bytes[position].toInt() and 255)
            } while (bytes[position++].toInt() and 128 != 0)
            if (position >= bytes.size) return null
            var length = bytes[position++].toInt() and 255
            if (length and 128 != 0) {
                val count = length and 127
                if (count !in 1..2 || position + count > bytes.size) return null
                length = uint(bytes.copyOfRange(position, position + count)).toInt(); position += count
            }
            if (position + length > bytes.size) return null
            val body = bytes.copyOfRange(position, position + length); position += length
            if (tag == wanted) return body
            if (first and 32 != 0) tlv(wanted, body, depth + 1)?.let { return it }
        }
        return null
    }
    private fun uint(bytes: ByteArray) = bytes.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 255) }
}

class ChineseLocalDecoder internal constructor(
    private val access: ChineseLocalProtocol.SuzhouPIN? = null,
    private val beginCommand: (verify: Boolean) -> Boolean = { true },
) : TransitCardDecoder {
    override fun canDecode(tag: Tag) = IsoDep.get(tag) != null
    override fun decode(tag: Tag, scannedAt: Instant): TransitCardSnapshot? {
        val technology = IsoDep.get(tag) ?: return null
        return runCatching {
            technology.use { iso ->
                iso.connect(); iso.timeout = 2500
                readConnected(tag.id.hexString(), scannedAt, iso::transceive)
            }
        }.getOrNull()
    }

    // A PIN is claimed before checking the card identity. If the Activity pauses or NFC
    // goes away during those probes, do not send the next command (in particular VERIFY).
    internal fun readConnected(uid: String, scannedAt: Instant, exchange: (ByteArray) -> ByteArray): TransitCardSnapshot? {
        return read(uid, scannedAt, access) { request ->
            check(beginCommand(request.getOrNull(1)?.toInt() == 0x20)) { "Read cancelled" }
            exchange(request)
        }
    }

    companion object {
        internal fun read(uid: String, scannedAt: Instant, exchange: (ByteArray) -> ByteArray): TransitCardSnapshot? =
            read(uid, scannedAt, null, exchange)

        private fun read(uid: String, scannedAt: Instant, access: ChineseLocalProtocol.SuzhouPIN?, exchange: (ByteArray) -> ByteArray): TransitCardSnapshot? {
            val result = ChineseLocalProtocol.read(access, exchange) ?: return null
            if (uid.isBlank() && result.serial == null) return null
            // A Lingnan Pass member card (羊城通, 广佛通, …) is named like a T-Union city card.
            val issuer = result.issuer?.let { ChineseLocalProtocol.lingnanIssuers[it] }
            val fields = listOfNotNull(ResultField("Brand", issuer?.first ?: result.kind.family),
                (issuer?.second ?: result.kind.city)?.let { ResultField("Issuing City", it) }, ResultField("Currency", "CNY")).toMutableList()
            result.serial?.let { fields.add(ResultField("Card Number", it)) }
            result.issueDate?.let { fields.add(ResultField("Issue Date", it)) }
            result.expiryDate?.let { fields.add(ResultField("Expiry Date", it)) }
            if (result.balanceMinor == null) fields.add(ResultField("Balance", result.balanceAccess ?: "Unavailable"))
            val records = result.records.map { TransitApplicationRecord("transaction", 0x18, it.number, it.data.hexString()) }
            val snapshot = TransitCardSnapshot(
                technology = "ISO7816", cardFamily = result.kind.family, identifierLabel = "UID", identifierValue = uid, rawIdentifierValue = uid,
                selectedAID = result.aid, balanceText = result.balanceMinor?.let { formatCardMoney(it, "CNY", 2) },
                realSerialNumber = result.serial, region = issuer?.first ?: result.kind.city, resultFields = fields,
                rawSections = listOf(RawDataSection("Application", listOf(RawDataField("AID", result.aid),
                    RawDataField("SELECT", result.selection.hexString())) + listOfNotNull(result.balance?.let { RawDataField("Balance", it.hexString()) }) +
                    (result.infoAid?.let { listOf(RawDataField("AID", it), RawDataField("SELECT", result.infoSelection?.hexString().orEmpty())) } ?: emptyList()))) +
                    result.files.map { RawDataSection("SFI %02X".format(it.sfi), listOf(RawDataField("Payload", it.data.hexString()))) },
                rawTransactions = records.map { it.hex }, rawTransitHistory = emptyList(), scannedAt = scannedAt,
            )
            return snapshot.copy(applications = listOf(TransitApplication.from(snapshot, records)))
        }
        /** [cityUnionStation] resolves a City Union ("5180…") or Lingnan Pass ("0100…") terminal to its station. */
        internal fun decodeRecord(bytes: ByteArray, kind: ChineseLocalProtocol.Kind? = null,
                         cityUnionStation: (String) -> StationDatabase.ChineseLocation? = { null }): TransitTransaction? {
            val h = ChineseLocalProtocol.history(bytes, kind) ?: return null
            val local = java.time.Instant.ofEpochSecond(h.date.epochSeconds).atZone(ZoneId.of("Asia/Shanghai"))
            val (city, station) = when (kind) {
                // As Trip Reader does, a Shenzhen Tong terminal resolves like a Shenzhen City Union one: 5180 + its last four bytes.
                ChineseLocalProtocol.Kind.Shenzhen -> "深圳市" to (if (h.type == 6 || h.type == 9) cityUnionStation("5180" + h.terminal.takeLast(8)) else null)
                ChineseLocalProtocol.Kind.Lingnan -> ChineseLocalProtocol.lingnanRecordCity(bytes) to (if (h.type == 6 || h.type == 9) cityUnionStation(h.terminal) else null)
                else -> null to null
            }
            val bus = station?.type in setOf("BRT", "公交", "bus")
            return TransitTransaction(date = h.date, time = local.toLocalTime().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")),
                amount = h.amountMinor ?: 0, terminalID = h.terminal, recordNumber = h.counter,
                type = if (h.type == 2) "Top-up" else if (h.amountMinor != null) "Payment" else "Transaction 0x%02X".format(h.type),
                category = if (station != null) { if (bus) TransactionCategory.bus else TransactionCategory.train }
                    else if (h.type == 2) TransactionCategory.topUp else if (h.amountMinor != null) TransactionCategory.payment else TransactionCategory.unknown,
                location = city?.let { "$it • ${station?.name ?: "Terminal ${h.terminal}"}" },
                rawData = bytes.hexString(), currencyCode = "CNY", fractionDigits = 2, issuerTimeZone = "Asia/Shanghai",
                amountKnown = h.amountMinor != null, amountIsSigned = true)
        }
    }
}
