package ad.neko.cardbal.android.nfc

import android.nfc.tech.NfcF
import ad.neko.cardbal.android.util.hexString

class FeliCaTransceiver(private val nfc: NfcF) : AutoCloseable {
    internal val protocol = FeliCaProtocol(nfc.tag.id) {
        // A card answers polling within milliseconds; only a system it lacks runs into the timeout.
        nfc.timeout = if (it[1] == 0.toByte()) 300 else 1500
        nfc.transceive(it)
    }
    val idm: ByteArray get() = protocol.idm
    val idmHex: String get() = idm.hexString()

    fun connect() {
        if (!nfc.isConnected) nfc.connect()
    }

    /** Every system on the card, from the one found at discovery; empty when the card does not say. */
    fun listedSystemCodes(): List<String> = protocol.listedSystemCodes(nfc.systemCode?.hexString()?.uppercase().orEmpty())

    fun requestSystemCodes(): List<String> = protocol.requestSystemCodes()

    fun polling(systemCodeHex: String): Boolean = protocol.polling(systemCodeHex)

    fun readWithoutEncryption(serviceCodeLittleEndianHex: String, blockIndex: Int): ByteArray? =
        protocol.readWithoutEncryption(serviceCodeLittleEndianHex, blockIndex)

    fun requestService(nodeCodesLittleEndianHex: List<String>): List<Int>? =
        protocol.requestService(nodeCodesLittleEndianHex)

    internal fun exchangeOnline(command: ByteArray): ByteArray = protocol.exchangeOnline(command)

    override fun close() {
        runCatching { nfc.close() }
    }
}
