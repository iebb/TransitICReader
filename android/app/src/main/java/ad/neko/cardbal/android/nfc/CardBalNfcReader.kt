package ad.neko.cardbal.android.nfc

import android.app.Activity
import android.content.SharedPreferences
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import androidx.lifecycle.ViewModel
import ad.neko.cardbal.android.data.DebugLog
import ad.neko.cardbal.android.data.TransitCardSnapshot
import ad.neko.cardbal.android.data.TransitApplication
import ad.neko.cardbal.android.data.ClipperTransitCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.Clock
import ad.neko.cardbal.android.util.hexToBytes

/** The iOS Developer Mode setting, with the same key and default. */
object DeveloperModePreferences {
    const val PREFERENCES = "general"
    const val ENABLED_KEY = "developerModeEnabled"
}

class CardBalNfcReader : ViewModel() {
    private var clipperLookup: ClipperLookup = ClipperLookup.Numeric
    private var octopusStore: OctopusMetadataStore? = null
    private var generalPreferences: SharedPreferences? = null
    private var madridPreferences: SharedPreferences? = null
    private val decoders: List<TransitCardDecoder>
        get() = orderedDecoders(clipperLookup, octopusStore,
            developerMode = generalPreferences?.getBoolean(DeveloperModePreferences.ENABLED_KEY, false) == true,
            madridPreferences = madridPreferences)
    private val _latestSnapshot = MutableStateFlow<TransitCardSnapshot?>(null)
    private val _status = MutableStateFlow("Ready to scan.")
    private val _isScanning = MutableStateFlow(false)
    private val _scanType = MutableStateFlow(NfcScanType.All)
    private val _isReading = MutableStateFlow(false)
    val scanType: StateFlow<NfcScanType> = _scanType
    val isReading: StateFlow<Boolean> = _isReading

    // Each enableReaderMode call gets a fresh identity. Tag callbacks run on a binder thread;
    // protect only state transitions, never hold this lock over NFC, network or system calls.
    internal class Registration(val type: NfcScanType, private val clock: () -> Long) {
        private val started = clock()
        private var verificationStarted = false
        fun expired() = clock() - started >= 60_000_000_000L

        // Called under the same lock as pause/stop. An accepted VERIFY has begun and
        // cannot be retried or overlapped; a cancelled registration cannot start one.
        fun beginVerification(): Boolean {
            if (verificationStarted || expired()) return false
            verificationStarted = true
            return true
        }
    }
    private var current: Registration? = null
    private var pendingPIN: ChineseLocalProtocol.SuzhouPIN? = null

    val latestSnapshot: StateFlow<TransitCardSnapshot?> = _latestSnapshot
    val status: StateFlow<String> = _status
    val isScanning: StateFlow<Boolean> = _isScanning
    /** Set once scanning has started, so returning to the app resumes it even when Scan on Launch is off. */
    var hasStarted = false
        private set

    fun selectType(activity: Activity, type: NfcScanType) = selectType(type) {
        disableReader(activity)
        start(activity)
    }

    internal fun selectType(type: NfcScanType, restart: () -> Unit) {
        val active = synchronized(this) {
            if (type == _scanType.value || _isReading.value) return
            _scanType.value = type
            val listening = current != null
            invalidate()
            listening
        }
        // Merely choosing a type must not override Scan on Launch being off.
        if (active) restart()
    }

    fun start(activity: Activity) = start(activity, null)

    private fun start(activity: Activity, pin: ChineseLocalProtocol.SuzhouPIN?) {
        clipperLookup = ClipperTransitCatalog.get(activity)
        octopusStore = OctopusMetadataStore(activity.applicationContext.getSharedPreferences(OctopusMetadataStore.PREFERENCES, 0))
        generalPreferences = activity.applicationContext.getSharedPreferences(DeveloperModePreferences.PREFERENCES, 0)
        madridPreferences = activity.applicationContext.getSharedPreferences(MadridTtpPreferences.PREFERENCES, 0)
        val adapter = NfcAdapter.getDefaultAdapter(activity)
        if (adapter == null || !adapter.isEnabled) {
            unavailable()
            return
        }
        // Tapping the hero or chip again must not restart a read or lose a pending PIN.
        if (pin == null && _isScanning.value) return
        val registration = register(pin) ?: return
        try {
            adapter.enableReaderMode(activity, { tag -> onTagDiscovered(activity, registration, tag) }, registration.type.flags, null)
            hasStarted = true
            DebugLog.log("Scan", "Reader mode on: ${registration.type}")
        } catch (failure: RuntimeException) {
            // NFC settings and Activity transitions can race the adapter check.
            if (failure !is UnsupportedOperationException && failure !is IllegalStateException && failure !is SecurityException) throw failure
            unavailable()
        }
    }

    @Synchronized
    internal fun register(pin: ChineseLocalProtocol.SuzhouPIN? = null, clock: () -> Long = System::nanoTime): Registration? {
        // After pause, allow the system to re-arm the same radio while a cancelled read
        // drains. Its callbacks cannot start a new read until the previous one exits.
        if (_isReading.value && (current != null || pin != null)) return null
        if (pin != null && _scanType.value == NfcScanType.FeliCa) return null
        val registration = Registration(_scanType.value, clock)
        current = registration
        pendingPIN = pin
        _status.value = "Ready for NFC."
        _isScanning.value = true
        return registration
    }

    private fun invalidate() {
        current = null
        pendingPIN = null
        // Only the in-flight callback's finally block can release the exchange slot.
        _isScanning.value = false
    }

    @Synchronized
    internal fun unavailable() {
        invalidate()
        if (_status.value != "NFC is not available.") DebugLog.log("Scan", "Scan not started: NFC reading is not available")
        _status.value = "NFC is not available."
    }

    @Synchronized
    internal fun pause() {
        invalidate()
        _status.value = "Ready to scan."
    }

    fun stop(activity: Activity) {
        pause()
        disableReader(activity)
    }

    private fun disableReader(activity: Activity) {
        // Clear the Activity's callback even if the radio was just switched off.
        try {
            NfcAdapter.getDefaultAdapter(activity)?.disableReaderMode(activity)
        } catch (failure: RuntimeException) {
            if (failure !is UnsupportedOperationException && failure !is IllegalStateException && failure !is SecurityException) throw failure
            // The registration is already invalid; a late callback cannot publish a read.
        }
    }

    fun readSuzhouWithPIN(activity: Activity, cardInfo: String, pin: String) {
        if (scanType.value == NfcScanType.FeliCa || cardInfo.length != 60 || pin.length != 6 || pin.any { it !in '0'..'9' }) return
        val access = ChineseLocalProtocol.SuzhouPIN(cardInfo.hexToBytes(), pin.hexToBytes())
        start(activity, access)
        val registration = synchronized(this) { current?.takeIf { pendingPIN === access } } ?: return
        // The timer retains only a registration, not the PIN or its decoder.
        android.os.Handler(activity.mainLooper).postDelayed({
            synchronized(this) { if (current === registration) pendingPIN = null }
        }, 60_000)
    }

    /** Until when a phone found by a restarted scan is the one that was just tried. */
    @Volatile private var phoneHandledUntil = 0L

    private fun onTagDiscovered(activity: Activity, registration: Registration, tag: Tag): Boolean {
        val isPhone = registration.type == NfcScanType.All && isPhoneWithoutTransitCard(tag.id, tag.techList)
        // Left alone, it stays connected until it is lifted, so it is not found over and over.
        if (isPhone && System.nanoTime() - phoneHandledUntil < 0) return false
        val scannedAt = Clock.System.now()
        val declined = mutableListOf<String>()
        val read = readTag(registration, tag.techList) { decoder ->
            val name = decoder.javaClass.simpleName
            runCatching {
                if (!decoder.canDecode(tag)) return@readTag null
                decoder.decode(tag, scannedAt)
            }
                .onSuccess { snapshot -> if (snapshot == null) declined.add(name) else DebugLog.log("Scan", "$name: read ${snapshot.cardFamily}") }
                .onFailure { DebugLog.log("Scan", "$name: " + DebugLog.describe(it)) }
                .getOrNull()
        }
        if (declined.isNotEmpty()) DebugLog.log("Scan", "Not for this tag: " + declined.joinToString(", "))
        if (!read && isPhone) lookForFeliCa(activity, registration)
        return read
    }

    /**
     * A phone or watch answers NFC-A first with its payment cards; a Suica or PASMO in the same
     * wallet answers only FeliCa polling. Polls FeliCa alone for a moment, then everything again.
     */
    private fun lookForFeliCa(activity: Activity, registration: Registration) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        val handler = android.os.Handler(activity.mainLooper)
        fun isCurrent() = synchronized(this) { current === registration }
        fun setStatus(from: String, to: String) = synchronized(this) {
            if (current === registration && _status.value == from) _status.value = to
        }
        // Changing the flags alone waits until the present phone leaves; stopping first lets go of it.
        fun poll(flags: Int, pause: Long, callback: (Tag) -> Unit) {
            if (!isCurrent()) return
            runCatching { adapter.disableReaderMode(activity) }
            handler.postDelayed({
                if (isCurrent()) runCatching { adapter.enableReaderMode(activity, { callback(it) }, flags, null) }
                    .onFailure { DebugLog.log("Scan", "Polling not changed: " + DebugLog.describe(it)) }
            }, pause)
        }
        val found = java.util.concurrent.atomic.AtomicBoolean()
        fun everything() {
            phoneHandledUntil = System.nanoTime() + 2_000_000_000
            poll(registration.type.flags, 0) { onTagDiscovered(activity, registration, it) }
        }
        fun attempt(number: Int) {
            if (found.get() || !isCurrent()) return
            if (number == FELICA_ATTEMPTS) {
                setStatus("Reading card...", "Unsupported card type.")
                return everything()
            }
            // Some phones change to the transit card only after the reader seemed to go away.
            poll(NfcScanType.FeliCa.flags, if (number == 0) 0 else 300) { tag ->
                if (!found.compareAndSet(false, true)) return@poll
                // Its payment cards would answer NFC-A again, so wait until the phone is lifted.
                if (onTagDiscovered(activity, registration, tag)) waitUntilLifted(tag, ::isCurrent)
                handler.post(::everything)
            }
            handler.postDelayed({ attempt(number + 1) }, 1_500)
        }
        setStatus("Unsupported card type.", "Reading card...")
        DebugLog.log("Scan", "Phone or watch: looking for a FeliCa card")
        handler.post { attempt(0) }
    }

    private fun waitUntilLifted(tag: Tag, stillScanning: () -> Boolean) {
        runCatching {
            android.nfc.tech.NfcF.get(tag)?.use { card ->
                card.connect()
                while (stillScanning() && card.isConnected) Thread.sleep(300)
            }
        }
    }

    internal fun readTag(registration: Registration, technologies: Array<String>, attempt: (TransitCardDecoder) -> TransitCardSnapshot?): Boolean {
        val pin = synchronized(this) {
            if (current !== registration || _isReading.value || !registration.type.accepts(technologies)) return false
            if (pendingPIN != null && registration.expired()) pendingPIN = null
            if (pendingPIN != null && IsoDep::class.java.name !in technologies) return false
            _isReading.value = true
            _status.value = "Reading card..."
            pendingPIN.also { pendingPIN = null }
        }
        try {
            DebugLog.log("Scan", "Tag detected: ${technologies.joinToString(", ") { it.substringAfterLast('.') }}")
            val candidates = if (pin == null) decoders.filter(registration.type::allows)
            else listOf(ChineseLocalDecoder(pin) { verify ->
                synchronized(this) { current === registration && (!verify || registration.beginVerification()) }
            })
            val snapshot = TransitApplication.combine(read(candidates) { decoder ->
                if (synchronized(this) { current === registration }) attempt(decoder) else null
            })
            synchronized(this) {
                if (current !== registration) return false
                if (snapshot == null) {
                    _status.value = "Unsupported card type."
                    DebugLog.log("Scan", "Failed: Unsupported card type.")
                } else {
                    _latestSnapshot.value = snapshot
                    _status.value = "Read successful: ${snapshot.cardFamily}"
                    DebugLog.log("Scan", "Finished: ${snapshot.cardFamily}, ${snapshot.applications.orEmpty().size.coerceAtLeast(1)} application(s), " +
                        "${snapshot.rawTransactions.size} transactions, ${snapshot.rawTransitHistory.size} trips")
                }
            }
            return snapshot != null
        } finally {
            synchronized(this) { _isReading.value = false }
        }
    }

    internal companion object {
        private const val FELICA_ATTEMPTS = 4

        /** Phones and watches use a random four-byte identifier, which starts with 08. */
        internal fun isPhoneWithoutTransitCard(id: ByteArray, technologies: Array<String>) =
            id.size == 4 && id[0] == 8.toByte() && IsoDep::class.java.name in technologies

        // City Union / T-Union (Iso7816Decoder) are read before the local reader, whose
        // SELECTs ran first in 2.6.0 and left City Union-only cards unreadable.
        // Madrid cards are read online, after the public DESFire layouts.
        internal fun orderedDecoders(clipperLookup: ClipperLookup, octopusStore: OctopusMetadataStore?, developerMode: Boolean = false,
                                     madridPreferences: SharedPreferences? = null): List<TransitCardDecoder> = listOf(
            CEPASDecoder(), MacauPassDecoder(), ClipperDecoder(clipperLookup), ClipperUltralightDecoder(clipperLookup),
            StoredValueDecoder(), MadridTtpDecoder(madridPreferences), CalypsoDecoder(), Iso7816Decoder(developerMode), ChineseLocalDecoder(), CharlieCardDecoder(), JapaneseICDecoder(octopusStore),
        )

        /** Reads in order until one decoder succeeds. After a City Union / T-Union read, the local
         *  application and the Octopus side of the same card are still read as extra applications;
         *  after a Macau Pass read, only the local application. */
        internal fun read(decoders: List<TransitCardDecoder>, attempt: (TransitCardDecoder) -> TransitCardSnapshot?): List<TransitCardSnapshot> {
            val results=mutableListOf<TransitCardSnapshot>()
            for(decoder in decoders) {
                if(results.isNotEmpty()) {
                    // Lingnan Pass pairs like T-Union: older 岭南通·八达通 cards carry it beside Octopus.
                    val mainland=results.any { s -> s.applications.orEmpty().any { it.isTUnion || it.isCityUnion || it.isLingnan } }
                    val macau=results.any { s -> s.applications.orEmpty().any { it.isMacauPass } }
                    if(macau) { if(decoder !is ChineseLocalDecoder) continue }
                    else if(!mainland || (decoder !is JapaneseICDecoder && decoder !is ChineseLocalDecoder)) continue
                }
                attempt(decoder)?.let(results::add)
            }
            return results
        }
    }
}
