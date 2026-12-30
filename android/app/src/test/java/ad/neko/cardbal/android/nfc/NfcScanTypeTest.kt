package ad.neko.cardbal.android.nfc

import ad.neko.cardbal.android.data.TransitCardSnapshot
import ad.neko.cardbal.android.util.hexString
import ad.neko.cardbal.android.util.hexToBytes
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

    @Test fun staleExchangeCannotOverlapTheNextOneOrPublishAfterPause() {
        val initial = reader.register()!!
        lateinit var fresh: CardBalNfcReader.Registration
        reader.readTag(initial, a) {
            assertTrue(reader.isReading.value)
            reader.selectType(NfcScanType.FeliCa) { fail("Changed in the middle of the exchange") }
            assertEquals(NfcScanType.All, reader.scanType.value)
            assertTrue(attempts(initial, a).isEmpty())
            reader.pause()
            assertTrue(reader.isReading.value)
            fresh = reader.register()!!
            assertTrue(attempts(fresh, a).isEmpty())
            success.copy(cardFamily = "Stale")
        }
        assertNull(reader.latestSnapshot.value)
        assertEquals("Ready for NFC.", reader.status.value)
        assertFalse(reader.isReading.value)
        assertTrue(reader.isScanning.value)
        reader.readTag(fresh, f) { success }
        assertEquals("Suica", reader.latestSnapshot.value?.cardFamily)
        assertEquals("Read successful: Suica", reader.status.value)
    }

    private fun syntheticAccess() = ChineseLocalProtocol.SuzhouPIN(ByteArray(30) { 1 }, ByteArray(3))

    @Test fun switchingClearsPinAndOffRadioTagsCannotConsumeAnEligiblePin() {
        val initial = reader.register(syntheticAccess())!!
        assertTrue(attempts(initial, f).isEmpty())
        assertEquals(listOf(ChineseLocalDecoder::class.java), attempts(initial, a))
        assertEquals(decoders.size, attempts(initial, a).size)
        val armed = reader.register(syntheticAccess())!!
        var current = armed
        reader.selectType(NfcScanType.FeliCa) { current = reader.register()!! }
        assertNull(reader.register(syntheticAccess()))
        assertTrue(attempts(armed, a).isEmpty())
        assertEquals(listOf(JapaneseICDecoder::class.java), attempts(current, mixed))
        reader.selectType(NfcScanType.Iso14443) { current = reader.register()!! }
        assertTrue(attempts(current, a).size > 1)
    }

    @Test fun pinTimeoutDoesNotDependOnTimerDelivery() {
        var now = 0L
        val initial = reader.register(syntheticAccess()) { now }!!
        now = 60_000_000_000L
        assertEquals(decoders.size, attempts(initial, a).size)
    }

    @Test fun automaticSuzhouVerificationStopsOnPauseAndWorksOnLaterTaps() {
        val registration = reader.register()!!
        var checks = 0
        repeat(3) { tap ->
            reader.readTag(registration, a) { decoder ->
                if (decoder !is ChineseLocalDecoder) return@readTag null
                var verified = false
                decoder.readConnected("01020304", success.scannedAt) { command ->
                    when (command.hexString()) {
                        "00A404000B535558494E2E444446303100" -> "9000".hexToBytes()
                        "00B0950000" -> ByteArray(30) { 1 } + "9000".hexToBytes()
                        "805C000104" -> {
                            if (tap == 2) reader.pause()
                            (if (verified) "000000009000" else "6982").hexToBytes()
                        }
                        "0020000003123456" -> { checks++; verified = true; "9000".hexToBytes() }
                        else -> "6A82".hexToBytes()
                    }
                }
            }
            assertEquals(minOf(tap + 1, 2), checks)
        }
    }

    @Test fun interruptedOneShotNeverVerifiesOrReplaysAndAnUninterruptedControlVerifiesOnce() {
        for (interruption in listOf("pause", "unavailable", "expired", "none")) {
            val session = CardBalNfcReader()
            var now = 0L
            val pending = session.register(syntheticAccess()) { now }!!
            var active = pending
            var interrupted = false
            var checks = 0
            var overlap = 0
            var resumed = false
            session.readTag(pending, a) { decoder ->
                (decoder as ChineseLocalDecoder).readConnected("01020304", success.scannedAt) { command ->
                    when {
                        command[1].toInt() == 0x20 -> { checks++; "63C2".hexToBytes() }
                        command.hexString() == "00A404000B535558494E2E444446303100" -> "9000".hexToBytes()
                        command.hexString() == "00B0950000" -> ByteArray(30) { 1 } + "9000".hexToBytes()
                        command.hexString() == "805C000104" -> {
                            if (interruption == "expired") {
                                now = 60_000_000_000L
                            } else if (interruption != "none") {
                                interrupted = true
                                // The next exchange would be VERIFY. Invalidate the registration
                                // before returning the protected-balance response to the decoder.
                                if (interruption == "pause") session.pause() else session.unavailable()
                                session.selectType(NfcScanType.FeliCa) { overlap++ }
                                active = session.register()!!
                                resumed = true
                                session.readTag(active, mixed) { overlap++; null }
                            }
                            "6982".hexToBytes()
                        }
                        else -> "6A82".hexToBytes()
                    }
                }
            }
            assertEquals(interruption == "pause" || interruption == "unavailable", interrupted)
            assertEquals(interrupted, resumed)
            assertEquals(if (interruption == "none") 1 else 0, checks)
            assertEquals(0, overlap)
            assertFalse(session.isReading.value)
            assertEquals(NfcScanType.All, session.scanType.value)
            if (interrupted) assertNull(session.latestSnapshot.value)
            val candidates = mutableListOf<TransitCardDecoder>()
            session.readTag(active, a) { candidates.add(it); null }
            assertEquals(decoders.size, candidates.size)
            session.selectType(NfcScanType.FeliCa) { active = session.register()!! }
            assertEquals(NfcScanType.FeliCa, active.type)
            assertEquals(active.type, session.scanType.value)
            session.readTag(active, f) { success }
            assertEquals(success, session.latestSnapshot.value)
        }
    }
}
