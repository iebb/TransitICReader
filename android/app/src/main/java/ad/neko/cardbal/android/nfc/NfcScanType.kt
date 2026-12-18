package ad.neko.cardbal.android.nfc

import android.nfc.NfcAdapter
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import android.nfc.tech.NfcA
import android.nfc.tech.NfcB
import android.nfc.tech.NfcF

/** A discovery technology, not the name of an issuer or of a saved application. */
enum class NfcScanType(pollingFlags: Int) {
    All(NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F),
    FeliCa(NfcAdapter.FLAG_READER_NFC_F),
    Iso14443(NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B);

    internal val flags = pollingFlags or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK

    // Some devices report several technologies in a single callback. A stale, wrong-radio
    // callback must not consume the next PIN read or turn a previous result into an error.
    internal fun accepts(technologies: Array<String>): Boolean = when (this) {
        All -> true
        FeliCa -> NfcF::class.java.name in technologies
        Iso14443 -> technologies.any { it in isoTechnologies }
    }

    internal fun allows(decoder: TransitCardDecoder): Boolean = when (this) {
        All -> true
        FeliCa -> decoder is JapaneseICDecoder
        Iso14443 -> decoder !is JapaneseICDecoder
    }

    private companion object {
        val isoTechnologies = setOf(
            NfcA::class.java.name, NfcB::class.java.name, IsoDep::class.java.name,
            MifareClassic::class.java.name, MifareUltralight::class.java.name,
        )
    }
}
