package ad.neko.cardbal.android.ui

import java.util.Locale
import java.util.TimeZone
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class DisplaySettingsTest {
    /** A Japanese card stores only the day: abroad it must not become the evening before. */
    @Test fun dayOnlyRecordsKeepTheirDayInEveryTimeZone() {
        val saved = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            fun shown(text: String) = DisplaySettings.formatDateTime(Instant.parse(text), "Asia/Tokyo", Locale.US)
            assertEquals("2026-11-09", shown("2026-11-08T15:00:00Z"))
            assertEquals("2026-11-17 21:05", shown("2026-11-17T12:05:00Z"))
        } finally {
            TimeZone.setDefault(saved)
        }
    }
}
