package ad.neko.cardbal.android.ui

import ad.neko.cardbal.android.BuildConfig
import ad.neko.cardbal.android.data.CardWalletRepository
import ad.neko.cardbal.android.data.DebugLog
import ad.neko.cardbal.android.data.ImportErrors
import ad.neko.cardbal.android.data.KoreanTripCrowdsourcingPreferences
import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.data.TripReaderBackup
import ad.neko.cardbal.android.nfc.MadridTtpPreferences
import ad.neko.cardbal.android.nfc.OctopusMetadataStore
import ad.neko.cardbal.android.nfc.OctopusOnlineDecoder
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Feedback
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings, grouped into pages as on iPhone: the first page holds what people change most. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(cards: List<SavedCardRecord>, repository: CardWalletRepository) {
    val context = LocalContext.current
    var showsFaceLibrary by rememberSaveable { mutableStateOf(false) }
    if (showsFaceLibrary) {
        CardFaceLibraryScreen(cards = cards, onBack = { showsFaceLibrary = false })
        return
    }
    var page by rememberSaveable { mutableStateOf(SettingsPage.Main) }
    BackHandler(enabled = page != SettingsPage.Main) { page = page.parent }
    var showsFeedback by rememberSaveable { mutableStateOf(false) }
    if (showsFeedback) {
        FeedbackScreen(onBack = { showsFeedback = false })
        return
    }
    val octopusPreferences = remember(context) { context.getSharedPreferences("octopus", 0) }
    var octopusOnlineEnabled by remember { mutableStateOf(octopusPreferences.getBoolean("octopusOnlineEnabled", true)) }
    var octopusCardUpdatesEnabled by remember { mutableStateOf(octopusPreferences.getBoolean("octopusCardUpdatesEnabled", false)) }
    val madridPreferences = remember(context) { context.getSharedPreferences(MadridTtpPreferences.PREFERENCES, 0) }
    var madridOnlineEnabled by remember { mutableStateOf(madridPreferences.getBoolean(MadridTtpPreferences.ENABLED_KEY, true)) }
    val koreanTripPreferences = remember(context) {
        context.getSharedPreferences(KoreanTripCrowdsourcingPreferences.PREFERENCES, 0)
    }
    var koreanTripCrowdsourcingEnabled by remember {
        mutableStateOf(koreanTripPreferences.getBoolean(KoreanTripCrowdsourcingPreferences.ENABLED_KEY, true))
    }
    var showsKoreanTripDetails by rememberSaveable { mutableStateOf(false) }
    // Scans may have added lines since Settings was last shown.
    var debugLogIsEmpty by remember { mutableStateOf(DebugLog.shared.isEmpty) }
    var debugLogMessage by remember { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use { output ->
                output.write(repository.exportBackup())
            } ?: error("Unable to open export destination")
        }.onSuccess {
            Toast.makeText(context, context.tr("CardBal backup exported"), Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, context.tr("Export failed: ${it.localizedMessage}"), Toast.LENGTH_LONG).show()
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                input.readBytes()
            } ?: error("Unable to open selected backup")
            repository.importBackup(bytes)
        }.onSuccess { result ->
            Toast.makeText(
                context,
                context.tr("Imported ${result.imported} cards (${result.merged} merged)"),
                Toast.LENGTH_LONG,
            ).show()
        }.onFailure {
            val message = if (ImportErrors.isFileAccessDenied(it)) context.tr(ImportErrors.FILE_ACCESS_DENIED)
                else context.tr("Import failed: ${it.localizedMessage}")
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
    val scope = rememberCoroutineScope()
    var isImportingTripReader by remember { mutableStateOf(false) }
    val tripReaderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        isImportingTripReader = true
        scope.launch {
            val message = runCatching {
                val plan = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { TripReaderBackup.importPlan(context, it) }
                        ?: error("Unable to open selected backup")
                }
                if (plan.snapshots.isEmpty()) {
                    "No China T-Union or City Union cards were found in this Trip Reader backup."
                } else {
                    repository.importSnapshots(plan.snapshots)
                    val skipped = if (plan.skippedCards > 0) " " + context.tr("Skipped ${plan.skippedCards} cards of other types.") else ""
                    context.tr("Imported ${plan.snapshots.size} cards and ${plan.recordCount} records from Trip Reader.") + skipped
                }
            }.getOrElse {
                if (ImportErrors.isFileAccessDenied(it)) ImportErrors.FILE_ACCESS_DENIED else "Import failed: ${it.localizedMessage}"
            }
            isImportingTripReader = false
            Toast.makeText(context, context.tr(message), Toast.LENGTH_LONG).show()
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (page != SettingsPage.Main) {
            TopAppBar(
                title = { Text(tr(page.title)) },
                navigationIcon = {
                    IconButton(onClick = { page = page.parent }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("Back"))
                    }
                },
            )
        }
        // Each page starts at its own top.
        key(page) {
            LazyColumn(
                Modifier.align(Alignment.CenterHorizontally).widthIn(max = 640.dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                if (page == SettingsPage.Main) item { Text(tr("Settings"), style = MaterialTheme.typography.headlineLarge) }
                when (page) {
                    SettingsPage.Main -> {
                        item { SettingsGroup() {
                            SettingsSwitchRow("Scan on Launch", GeneralSettings.scanOnLaunch, GeneralSettings::updateScanOnLaunch)
                            SettingsPageRow("Display", Icons.Filled.Tune) { page = SettingsPage.Display }
                            SettingsPageRow("Card Faces", Icons.Filled.PhotoLibrary) { showsFaceLibrary = true }
                        } }
                        item { SettingsGroup() {
                            SettingsPageRow("Backup", Icons.Filled.Backup) { page = SettingsPage.Backup }
                            SettingsPageRow("Privacy", Icons.Filled.Lock) { page = SettingsPage.Privacy }
                        } }
                        item { SettingsGroup() {
                            SettingsPageRow("Advanced", Icons.Filled.Build) { page = SettingsPage.Advanced }
                            SettingsPageRow("About", Icons.Filled.Info) { page = SettingsPage.About }
                        } }
                        // Always shown: the log stays on this device and is copied only when the person taps Copy.
                        item { SettingsGroup(title = "Troubleshooting") {
                            SettingsActionRow(
                                label = "Copy Debug Log",
                                icon = Icons.Filled.ContentCopy,
                                enabled = !debugLogIsEmpty,
                                onClick = {
                                    val octopus = OctopusMetadataStore(context.getSharedPreferences(OctopusMetadataStore.PREFERENCES, 0))
                                    val text = DebugLog.shared.exportText(debugEnvironment(), listOf(OctopusOnlineDecoder.debugSummary(octopus), "Madrid Online: ${if (madridOnlineEnabled) "on" else "off"}"))
                                    context.getSystemService(ClipboardManager::class.java)
                                        ?.setPrimaryClip(ClipData.newPlainText(DebugLog.TITLE, text))
                                    debugLogMessage = "Debug log copied."
                                },
                            )
                            SettingsActionRow(
                                label = "Clear Debug Log",
                                icon = Icons.Filled.Delete,
                                enabled = !debugLogIsEmpty,
                                destructive = true,
                                onClick = {
                                    DebugLog.shared.clear()
                                    debugLogIsEmpty = true
                                    debugLogMessage = "Debug log cleared."
                                },
                            )
                            (debugLogMessage ?: "No scans recorded yet.".takeIf { debugLogIsEmpty })?.let {
                                Text(tr(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            SettingsNote("Records recent scan steps on this device to help fix reading problems. It's copied only when you tap Copy, and card numbers are shortened.")
                        } }
                        item { SettingsGroup(title = "Feedback") {
                            SettingsActionRow(label = "Send Feedback", icon = Icons.Filled.Feedback, enabled = true, onClick = { showsFeedback = true })
                            SettingsNote("Report a problem or share an idea, with screenshots if you like. CardBal also sends crash reports automatically.")
                        } }
                        item { SettingsGroup(title = "Community") {
                            SettingsLinkRow("Support", "cardb.al/support", "https://cardb.al/support/")
                            SettingsLinkRow("GitHub", "iebb/TransitICReader", "https://github.com/iebb/TransitICReader")
                            SettingsLinkRow("Telegram Group", "t.me/cardbal", "https://t.me/cardbal")
                        } }
                    }
                    SettingsPage.Display -> {
                        item { SettingsGroup() {
                            SettingsChoiceRow(
                                label = "Date Format",
                                options = DisplaySettings.dateFormats,
                                selected = DisplaySettings.dateFormat,
                                onSelect = DisplaySettings::updateDateFormat,
                            )
                            SettingsChoiceRow(
                                label = "Card Time Zone",
                                options = listOf(true to "Card Issuer's Time Zone", false to "Current Time Zone"),
                                selected = DisplaySettings.usesIssuerTimeZone,
                                onSelect = DisplaySettings::updateUsesIssuerTimeZone,
                            )
                            SettingsNote("China T-Union uses China Standard Time, Korean cards use Korea Standard Time, and U-Money uses Ulaanbaatar time when issuer time is selected.")
                        } }
                    }
                    SettingsPage.Backup -> {
                        item { SettingsGroup(title = "File Backup") {
                            SettingsActionRow(
                                label = "Export Backup",
                                icon = Icons.Filled.Upload,
                                enabled = cards.isNotEmpty() && !isImportingTripReader,
                                onClick = { exportLauncher.launch("cardbal-backup.json") },
                            )
                            SettingsActionRow(
                                label = "Import Backup",
                                icon = Icons.Filled.Download,
                                enabled = !isImportingTripReader,
                                onClick = { importLauncher.launch(arrayOf("application/json", "application/octet-stream", "*/*")) },
                            )
                            SettingsActionRow(
                                label = if (isImportingTripReader) "Importing..." else "Import Trip Reader Backup",
                                icon = Icons.Filled.Download,
                                enabled = !isImportingTripReader,
                                onClick = {
                                    tripReaderLauncher.launch(arrayOf("application/x-sqlite3", "application/vnd.sqlite3", "application/octet-stream", "*/*"))
                                },
                            )
                        } }
                        item { SettingsGroup(title = "Device Backup") {
                            SettingsNote("When device backup is on in Android Settings, it includes your cards, imported card faces and settings.")
                        } }
                    }
                    SettingsPage.Privacy -> {
                        item { SettingsGroup() {
                            SettingsChoiceRow(
                                label = "Serial Number Display",
                                options = listOf(0 to "Full", 1 to "Masked (Last Digits)", 2 to "Hidden"),
                                selected = DisplaySettings.serialNumberMode,
                                onSelect = DisplaySettings::updateSerialNumberMode,
                            )
                        } }
                        // Builds without an enquiry endpoint do not offer Octopus Online at all.
                        if (BuildConfig.OCTOPUS_ENQUIRY_BASE_URL.isNotBlank()) item { SettingsGroup() {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(tr("Octopus Online"), modifier = Modifier.weight(1f))
                                Switch(
                                    checked = octopusOnlineEnabled,
                                    onCheckedChange = {
                                        octopusOnlineEnabled = it
                                        octopusPreferences.edit().putBoolean("octopusOnlineEnabled", it).apply()
                                    },
                                    modifier = Modifier.semantics { contentDescription = context.tr("Octopus Online") },
                                )
                            }
                            SettingsNote("Use online enquiry to save the card number and balance offset. Saved information remains available offline.")
                            if (octopusOnlineEnabled) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(tr("Allow Card Updates"), modifier = Modifier.weight(1f))
                                    Switch(
                                        checked = octopusCardUpdatesEnabled,
                                        onCheckedChange = {
                                            octopusCardUpdatesEnabled = it
                                            octopusPreferences.edit().putBoolean("octopusCardUpdatesEnabled", it).apply()
                                        },
                                        modifier = Modifier.semantics { contentDescription = context.tr("Allow Card Updates") },
                                    )
                                }
                                SettingsNote("Lets Octopus Online change information stored on your card, such as exchange rates. CardBal can't see or undo these changes. When this is off, Octopus Online only reads your card.")
                            }
                        } }
                        item { SettingsGroup() {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(tr("Madrid Online"), modifier = Modifier.weight(1f))
                                Switch(
                                    checked = madridOnlineEnabled,
                                    onCheckedChange = {
                                        madridOnlineEnabled = it
                                        madridPreferences.edit().putBoolean(MadridTtpPreferences.ENABLED_KEY, it).apply()
                                    },
                                    modifier = Modifier.semantics { contentDescription = context.tr("Madrid Online") },
                                )
                            }
                            SettingsNote("Reads Tarjeta Transporte Público tickets through CRTM, the Madrid transport consortium. Each read sends the card's replies to CRTM.")
                        } }
                        item { SettingsGroup() {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(tr("Help Improve Korean Cards"), modifier = Modifier.weight(1f))
                                Switch(
                                    checked = koreanTripCrowdsourcingEnabled,
                                    onCheckedChange = {
                                        koreanTripCrowdsourcingEnabled = it
                                        koreanTripPreferences.edit().putBoolean(KoreanTripCrowdsourcingPreferences.ENABLED_KEY, it).apply()
                                    },
                                    modifier = Modifier.semantics { contentDescription = context.tr("Help Improve Korean Cards") },
                                )
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.Button) { showsKoreanTripDetails = !showsKoreanTripDetails }
                                    .heightIn(min = 48.dp)
                                    .semantics { stateDescription = context.tr(if (showsKoreanTripDetails) "Expanded" else "Collapsed") },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(tr("What is shared?"), modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
                                Icon(
                                    if (showsKoreanTripDetails) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            if (showsKoreanTripDetails) {
                                SettingsNote("When enabled, eligible T-money and EZL/Cashbee scans upload technical trip records for format analysis. Uploaded fields are a dedup hash of card ID plus raw bytes, a hashed card ID, the last 4 characters of the card ID, bytes 0x05-0x08, bytes 0x09-0x0A, and the full raw bytes. Uploads use HTTPS and you can disable this at any time.")
                            }
                            SettingsNote("Optional. Share Korean card records to help improve decoding.")
                        } }
                    }
                    SettingsPage.Advanced -> {
                        item { SettingsGroup() {
                            SettingsSwitchRow("Developer Mode", GeneralSettings.developerModeEnabled, GeneralSettings::updateDeveloperMode)
                            SettingsNote("When enabled, KS X 6924 scans probe all SFIs with read-only APDUs and preserve every readable record and short-EF binary block in Raw Data. Scans take longer.")
                        } }
                    }
                    SettingsPage.About -> {
                        item { SettingsGroup() {
                            SettingsInfoRow("App", "CardBal Android")
                            SettingsInfoRow("Version", BuildConfig.VERSION_NAME)
                            Text(
                                tr("Unofficial transit card reader."),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                tr("Sources: JPStationCodes, station_database, Trip Reader and © OpenStreetMap contributors."),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            SettingsPageRow("Credits", Icons.Filled.Favorite) { page = SettingsPage.Credits }
                        } }
                    }
                    SettingsPage.Credits -> {
                        item { SettingsGroup() {
                            Text(tr("Macau Pass decoding is adapted from TU-Reader (MIT), copyright 2026 HaoTian22."),
                                style = MaterialTheme.typography.bodySmall)
                            SettingsLinkRow("TU-Reader source and licence", "HaoTian22/TU-Reader", "https://github.com/HaoTian22/TU-Reader")
                            Text(tr("Clipper decoding is adapted from FareBot and Metrodroid (GPL-3.0-or-later)."),
                                style = MaterialTheme.typography.bodySmall)
                            SettingsLinkRow("FareBot source and licence", "codebutler/farebot", "https://github.com/codebutler/farebot")
                            Text(tr("Clipper station data attributions"), style = MaterialTheme.typography.titleSmall)
                            Text(remember(context) { ad.neko.cardbal.android.data.ClipperTransitCatalog.get(context).notice },
                                style = MaterialTheme.typography.bodySmall)
                            Text(tr("East Asia city and province boundaries use geoBoundaries gbOpen data under CC BY 4.0. Japanese boundaries include OpenStreetMap-derived geometry under ODbL 1.0; supported Chinese city boundaries also use OpenStreetMap."),
                                style = MaterialTheme.typography.bodySmall)
                            SettingsLinkRow("Open geoBoundaries", "geoboundaries.org", "https://www.geoboundaries.org/")
                        } }
                    }
                }
            }
        }
    }
}

private enum class SettingsPage(val title: String) {
    Main("Settings"), Display("Display"), Backup("Backup"), Privacy("Privacy"), Advanced("Advanced"), About("About"), Credits("Credits");

    val parent get() = if (this == Credits) About else Main
}

@Composable
private fun SettingsGroup(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) {
            Text(tr(title), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
        }
    }
}

@Composable
private fun SettingsNote(text: String) {
    Text(tr(text), Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SettingsPageRow(label: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        Text(tr(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SettingsActionRow(label: String, icon: ImageVector, enabled: Boolean, destructive: Boolean = false, onClick: () -> Unit) {
    val color = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        destructive -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    }
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).heightIn(min = 48.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
        Text(tr(label), color = color, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun SettingsSwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(label), modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = context.tr(label) },
        )
    }
}

/** The copied log's App, System and Device lines: the device model only, no identifiers. */
private fun debugEnvironment(): List<String> = listOf(
    "App: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
    "System: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
    "Device: ${Build.MANUFACTURER} ${Build.MODEL}",
)

@Composable
private fun <T> SettingsChoiceRow(label: String, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second.orEmpty()
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { expanded = true }
                .heightIn(min = 48.dp)
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(tr(label), style = MaterialTheme.typography.bodyLarge)
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr(selectedLabel),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(Icons.Filled.ExpandMore, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.align(Alignment.TopEnd)) {
            options.forEach { (value, optionLabel) ->
                DropdownMenuItem(
                    text = { Text(tr(optionLabel)) },
                    onClick = {
                        expanded = false
                        onSelect(value)
                    },
                )
            }
        }
    }
}

@Composable
private fun SettingsLinkRow(label: String, value: String, url: String) {
    val uriHandler = LocalUriHandler.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { runCatching { uriHandler.openUri(url) } }
            .heightIn(min = 48.dp)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(tr(label), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr(value),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.size(6.dp))
            Icon(
                Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun SettingsInfoRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(tr(label), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Text(
            tr(value),
            modifier = Modifier.padding(start = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
