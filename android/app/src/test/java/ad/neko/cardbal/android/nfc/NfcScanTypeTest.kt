package ad.neko.cardbal.android.nfc

import ad.neko.cardbal.android.data.TransitCardSnapshot
import android.nfc.NfcAdapter
import kotlinx.datetime.Instant
import org.junit.Assert.*
import org.junit.Test

/** Fake discoveries go through the same registration, decoder gate and publication as a Tag. */
class NfcScanTypeTest {
    private val reader = CardBalNfcReader()
    private val f = arrayOf("android.nfc.tech.NfcF")
    private val a = arrayOf("android.nfc.tech.NfcA", "android.nfc.tech.IsoDep")
    private val b = arrayOf("android.nfc.tech.NfcB", "android.nfc.tech.IsoDep")
    private val mixed = a + f
    private val success = TransitCardSnapshot(
        technology = "FeliCa", cardFamily = "Suica", identifierLabel = "IDm", identifierValue = "0102030405060708",
        rawIdentifierValue = "0102030405060708", scannedAt = Instant.fromEpochSeconds(100),
    )
    private val decoders = CardBalNfcReader.orderedDecoders(ClipperLookup.Numeric, null)
    private fun attempts(registration: CardBalNfcReader.Registration, technologies: Array<String>): List<Class<*>> {
        val seen = mutableListOf<Class<*>>()
        reader.readTag(registration, technologies) { seen.add(it.javaClass); null }
        return seen
    }

    @Test fun masksRestrictDiscoveryBeforeAnyDecoding() {
        val ab = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B
        val skip = NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
        assertEquals(ab or NfcAdapter.FLAG_READER_NFC_F or skip, NfcScanType.All.flags)
        assertEquals(NfcAdapter.FLAG_READER_NFC_F or skip, NfcScanType.FeliCa.flags)
        assertEquals(ab or skip, NfcScanType.Iso14443.flags)
    }

    @Test fun idleChoiceDoesNotStartListeningAndANewReaderResetsToAll() {
        assertEquals(NfcScanType.All, reader.scanType.value)
        reader.selectType(NfcScanType.FeliCa) { fail("Idle reader unexpectedly started") }
        assertFalse(reader.isScanning.value)
        assertFalse(reader.hasStarted)
        assertEquals("Ready to scan.", reader.status.value)
        assertEquals(NfcScanType.FeliCa, reader.register()!!.type)
        reader.pause()
        assertFalse(reader.isScanning.value)
        assertEquals(NfcScanType.FeliCa, reader.register()!!.type)
        assertEquals(NfcScanType.All, CardBalNfcReader().scanType.value)
    }

    @Test fun activeSwitchRearmsExactlyOnceAndMixedTagNeverFallsBack() {
        val original = reader.register()!!
        val all = decoders.map { it.javaClass }
        assertEquals(all, attempts(original, mixed))
        val registrations = mutableListOf<CardBalNfcReader.Registration>()
        fun select(type: NfcScanType) = reader.selectType(type) { registrations.add(reader.register()!!) }
        select(NfcScanType.FeliCa)
        select(NfcScanType.FeliCa)
        val onlyF = registrations.single()
        assertEquals(NfcScanType.FeliCa, onlyF.type)
        assertTrue(attempts(original, mixed).isEmpty())
        assertTrue(attempts(onlyF, a).isEmpty())
        assertEquals("Ready for NFC.", reader.status.value)
        repeat(2) { assertEquals(listOf(JapaneseICDecoder::class.java), attempts(onlyF, mixed)) }
        assertNull(reader.latestSnapshot.value)
        assertEquals("Unsupported card type.", reader.status.value)
        select(NfcScanType.Iso14443)
        val onlyIso = registrations.last()
        assertTrue(attempts(onlyIso, f).isEmpty())
        for (tech in listOf(mixed, a, b, arrayOf("android.nfc.tech.MifareClassic"), arrayOf("android.nfc.tech.MifareUltralight"))) {
            val eligible = attempts(onlyIso, tech)
            assertEquals(all.filterNot { it == JapaneseICDecoder::class.java }, eligible)
            assertTrue(CharlieCardDecoder::class.java in eligible && ClipperUltralightDecoder::class.java in eligible)
        }
        select(NfcScanType.All)
        assertEquals(3, registrations.size)
        assertEquals(all, attempts(registrations.last(), mixed))
        assertTrue(reader.isScanning.value)
    }

    @Test fun unavailableAndPausedReadersRejectOldCallbacksEvenAfterReturningToTheSameType() {
        val old = reader.register()!!
        reader.unavailable()
        assertFalse(reader.isScanning.value)
        reader.selectType(NfcScanType.FeliCa) { fail("NFC unavailable") }
        assertEquals("NFC is not available.", reader.status.value)
        reader.selectType(NfcScanType.All) { fail("No implicit start") }
        val resumed = reader.register()!!
        assertTrue(attempts(old, mixed).isEmpty())
        reader.pause()
        assertTrue(attempts(resumed, mixed).isEmpty())
        assertFalse(reader.isScanning.value)
        assertNull(reader.latestSnapshot.value)
    }

    @Test fun inFlightReadCannotSwitchAndLateCompletionCannotReplaceNewerResult() {
        val initial = reader.register()!!
        reader.readTag(initial, a) {
            assertTrue(reader.isReading.value)
            reader.selectType(NfcScanType.FeliCa) { fail("Changed in the middle of the exchange") }
            assertEquals(NfcScanType.All, reader.scanType.value)
            assertTrue(attempts(initial, a).isEmpty())
            reader.pause()
            reader.selectType(NfcScanType.FeliCa) { fail("Paused") }
            val fresh = reader.register()!!
            reader.readTag(fresh, f) { success }
            success.copy(cardFamily = "Stale")
        }
        assertFalse(reader.isReading.value)
        assertTrue(reader.isScanning.value)
        assertEquals("Suica", reader.latestSnapshot.value?.cardFamily)
        assertEquals("Read successful: Suica", reader.status.value)
    }

    @Test fun switchingClearsPinAndOffRadioTagsCannotConsumeAnEligiblePin() {
        val pin = ChineseLocalDecoder()
        val initial = reader.register(pin)!!
        assertTrue(attempts(initial, f).isEmpty())
        val claimed = mutableListOf<TransitCardDecoder>()
        reader.readTag(initial, a) { claimed.add(it); null }
        assertSame(pin, claimed.single())
        assertEquals(decoders.size, attempts(initial, a).size)
        val armed = reader.register(pin)!!
        var current = armed
        reader.selectType(NfcScanType.FeliCa) { current = reader.register()!! }
        assertNull(reader.register(pin))
        assertTrue(attempts(armed, a).isEmpty())
        assertEquals(listOf(JapaneseICDecoder::class.java), attempts(current, mixed))
        reader.selectType(NfcScanType.Iso14443) { current = reader.register()!! }
        reader.readTag(current, a) { assertNotSame(pin, it); null }
        assertTrue(attempts(current, a).size > 1)
    }
}
