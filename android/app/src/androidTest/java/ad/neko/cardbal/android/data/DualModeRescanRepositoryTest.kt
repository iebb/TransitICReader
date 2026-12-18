package ad.neko.cardbal.android.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID
import kotlin.time.Duration.Companion.hours

class DualModeRescanRepositoryTest {
    @Test fun alternatingSingleProtocolRescansSurviveWalletReloads() {
        // Redirect SQLiteOpenHelper to a disposable database, not the real or development wallet.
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
        fun wallet() = CardWalletRepository(context, sampleWallet = true)
        fun TransitCardSnapshot.oneSide() = copy(applications = listOf(TransitApplication.from(this)))

        val first = Instant.parse("2026-11-01T08:00:00Z")
        val octopus = TransitCardSnapshot(
            technology = "FeliCa", cardFamily = "Octopus", systemCode = "8008", identifierLabel = "IDm",
            identifierValue = "0102 0304 0506 0708", rawIdentifierValue = "0102030405060708",
            balanceText = "HK$50.0", scannedAt = first,
        )
        val tUnion = TransitCardSnapshot(
            technology = "ISO7816", cardFamily = "China T-Union", selectedAID = "A000000632010105",
            identifierLabel = "UID", identifierValue = "04A1B2C3", rawIdentifierValue = "04A1B2C3",
            realSerialNumber = "3100000000000000001", balanceText = "CNY 42.00", scannedAt = first,
            rawTransactions = listOf("11".repeat(23)),
        )
        try {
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
        } finally {
            target.deleteDatabase(database)
        }
    }
}
