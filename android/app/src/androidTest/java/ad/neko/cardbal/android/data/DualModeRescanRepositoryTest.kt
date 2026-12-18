package ad.neko.cardbal.android.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID
import kotlin.time.Duration.Companion.hours

class DualModeRescanRepositoryTest {
    @Test fun alternatingSingleProtocolRescansSurviveWalletReloads() {
        // Redirect SQLiteOpenHelper to a fresh disposable database for each round trip.
        fun withIsolatedWallet(block: (() -> CardWalletRepository) -> Unit) {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val database = "rescan-${UUID.randomUUID()}.sqlite"
            val context = object : ContextWrapper(target) {
                override fun getApplicationContext(): Context = this
                override fun getDatabasePath(name: String) = target.getDatabasePath(database)

                // Android 8 opens by name rather than calling getDatabasePath.
                override fun openOrCreateDatabase(
                    name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?,
                ) = target.openOrCreateDatabase(database, mode, factory, errorHandler)
            }
            try {
                block { CardWalletRepository(context, sampleWallet = true) }
            } finally {
                target.deleteDatabase(database)
            }
        }

        fun TransitCardSnapshot.oneSide() = copy(applications = listOf(TransitApplication.from(this)))

        val first = Instant.parse("2026-11-01T08:00:00Z")
        val octopus = TransitCardSnapshot(
            technology = "FeliCa", cardFamily = "Octopus", systemCode = "8008", identifierLabel = "IDm",
            identifierValue = "0102 0304 0506 0708", rawIdentifierValue = "0102030405060708",
            balanceText = "HK$50.0", scannedAt = first,
        )
        val tUnionSerial = "3100000000000000001"
        val tUnion = TransitCardSnapshot(
            technology = "ISO7816", cardFamily = "China T-Union", selectedAID = "A000000632010105",
            identifierLabel = "UID", identifierValue = "04A1B2C3", rawIdentifierValue = "04A1B2C3",
            realSerialNumber = tUnionSerial, balanceText = "CNY 42.00", scannedAt = first,
            rawTransactions = listOf("11".repeat(23)),
        )
        withIsolatedWallet { wallet ->
            val combined = TransitApplication.combine(listOf(tUnion, octopus))!!
            val initial = wallet()
            initial.upsert(combined)
            initial.rename(combined.storageIdentifier, "Travel card")

            // A partial T-Union read still matches by UID and retains the saved serial and history.
            val isoOnly = tUnion.copy(realSerialNumber = null, balanceText = "CNY 35.00",
                rawTransactions = listOf("22".repeat(23)), scannedAt = first + 1.hours)
            wallet().upsert(isoOnly.oneSide())
            val reopened = wallet()
            val apps = reopened.cards.value.single().applications!!
            assertEquals(TransitApplication.from(octopus), apps.single { it.isOctopus })
            val mainland = apps.single { it.isTUnion }
            assertEquals(tUnion.realSerialNumber, mainland.serialNumber)
            assertEquals(isoOnly.balanceText, mainland.balanceText)
            assertEquals(isoOnly.rawTransactions + tUnion.rawTransactions, mainland.records.map { it.hex })

            val felicaOnly = octopus.copy(balanceText = "HK$40.0", scannedAt = first + 2.hours)
            reopened.upsert(felicaOnly.oneSide())
            val saved = wallet().cards.value.single()
            assertEquals(combined.storageIdentifier, saved.id)
            assertEquals("Travel card", saved.customTitle)
            assertEquals("Octopus + China T-Union", saved.cardFamily)
            assertEquals(felicaOnly.balanceText, saved.balanceText)
            val finalApps = saved.applications!!
            assertEquals(2, finalApps.size)
            assertEquals(mainland, finalApps.single { it.isTUnion })
            assertEquals(TransitApplication.from(felicaOnly), finalApps.single { it.isOctopus })
        }

        withIsolatedWallet { wallet ->
            // An uncalibrated Octopus must not borrow the T-Union balance or serial.
            val uncalibrated = octopus.copy(balanceText = null, realSerialNumber = null)
            val combined = TransitApplication.combine(listOf(tUnion, uncalibrated))!!
            val initial = wallet()
            initial.upsert(combined)
            initial.customize(combined.storageIdentifier) {
                it.copy(customTitle = "Cross-border card", hideSerialNumber = true)
            }

            val isoOnly = tUnion.copy(
                realSerialNumber = tUnionSerial, balanceText = "CNY 35.00", scannedAt = first + 1.hours,
            )
            fun assertReloaded(expectedOctopus: TransitCardSnapshot) {
                val saved = wallet().cards.value.single()
                assertEquals(uncalibrated.storageIdentifier, saved.id)
                assertEquals("Cross-border card", saved.customTitle)
                assertEquals(true, saved.hideSerialNumber)
                assertEquals("Dual Mode", saved.technology)
                assertEquals("Octopus + China T-Union", saved.cardFamily)
                assertEquals(uncalibrated.systemCode, saved.systemCode)
                assertEquals(uncalibrated.rawIdentifierValue, saved.rawIdentifierValue)
                assertEquals(uncalibrated.identifierValue, saved.displayedSerialNumber)
                assertNull(saved.realSerialNumber)
                assertNull(saved.balanceText)
                assertEquals(maxOf(isoOnly.scannedAt, expectedOctopus.scannedAt), saved.scannedAt)
                val apps = saved.applications!!
                assertEquals(2, apps.size)
                assertEquals(TransitApplication.from(expectedOctopus), apps.single { it.isOctopus })
                assertEquals(TransitApplication.from(isoOnly), apps.single { it.isTUnion })
            }

            wallet().upsert(isoOnly.oneSide())
            assertReloaded(uncalibrated)

            val felicaOnly = uncalibrated.copy(scannedAt = first + 2.hours)
            wallet().upsert(felicaOnly.oneSide())
            assertReloaded(felicaOnly)
        }
    }
}
