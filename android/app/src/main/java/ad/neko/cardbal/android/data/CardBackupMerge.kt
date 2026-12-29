package ad.neko.cardbal.android.data

/** [cards] with a backup's cards added, and how many of those were already saved. */
internal fun mergingBackupCards(cards: List<SavedCardRecord>, backup: List<SavedCardRecord>): Pair<List<SavedCardRecord>, Int> {
    val result = cards.toMutableList()
    var merged = 0
    for (saved in backup) {
        // iPhone's text for a card without a readable balance.
        val card = if (saved.balanceText == "N/A") saved.copy(balanceText = null) else saved
        val exact = result.indexOfFirst { it.id == card.id }
        val aliases = card.identityAliases
        val index = if (exact >= 0) exact else result.indexOfFirst { it.identityAliases.any(aliases::contains) }
        if (index < 0) {
            result.add(card)
        } else {
            result[index] = result[index].mergingBackup(card)
            merged += 1
        }
    }
    return result to merged
}

/**
 * This saved card with [backup]'s copy of it added. Every record of both is kept, and the newer
 * reading supplies the balance and details. The saved card keeps its id, place, name and look;
 * the backup fills in only what was never set.
 */
internal fun SavedCardRecord.mergingBackup(backup: SavedCardRecord): SavedCardRecord {
    val newer = if (backup.scannedAt > scannedAt) backup else this
    val older = if (newer === this) backup else this
    val look = if (hasDefaultLook) backup else this
    val base = newer.copy(
        id = id,
        order = order,
        isPinned = isPinned ?: backup.isPinned,
        customTitle = customTitle ?: backup.customTitle,
        customDisplaySerialNumber = customDisplaySerialNumber ?: backup.customDisplaySerialNumber,
        // The printed 17-character number is entered by hand; a scan reads only the chip's own.
        realSerialNumber = listOf(newer, older).firstNotNullOfOrNull { card -> card.realSerialNumber?.takeIf { it.length == 17 } }
            ?: newer.realSerialNumber?.ifBlank { null } ?: older.realSerialNumber,
        balanceText = newer.balanceText ?: older.balanceText,
        balanceDetail = if (newer.balanceText == null) older.balanceDetail else newer.balanceDetail,
        pmm = newer.pmm ?: older.pmm,
        region = newer.region ?: older.region,
        markerSymbolName = look.markerSymbolName,
        markerColor = look.markerColor,
        markerOuterColor = look.markerOuterColor,
        markerShape = look.markerShape,
        isUsingImage = look.isUsingImage,
        hideTitleOnImage = look.hideTitleOnImage,
        hideSerialNumber = look.hideSerialNumber,
        frostedHeader = look.frostedHeader,
        imageFaceEnhancer = look.imageFaceEnhancer,
        autoImageTextColors = look.autoImageTextColors,
        autoTitleTextColor = look.autoTitleTextColor,
        autoBalanceTextColor = look.autoBalanceTextColor,
        titleTextColorOverride = look.titleTextColorOverride,
        balanceTextColorOverride = look.balanceTextColorOverride,
        color = look.color,
        design = look.design,
        faceImageFileName = look.faceImageFileName,
    )
    if (newer.applications.isNullOrEmpty() && older.applications.isNullOrEmpty()) {
        fun history(records: (SavedCardRecord) -> List<String>) =
            chronological(newer, mergeCardHistory(newer.cardFamily, records(older), records(newer)))
        return base.copy(
            rawTransactions = history { it.rawTransactions },
            rawTransitHistory = mergeCardHistory(newer.cardFamily, older.rawTransitHistory, newer.rawTransitHistory),
        )
    }
    val applications = TransitApplication.merge(older.applicationsBeside(newer), newer.applicationsBeside(older))
    val combined = base.withApplications(applications)
    val primary = TransitApplication.primary(applications) ?: return combined
    // The newer reading can be of one side only: describe the card by its primary application.
    val details = listOf(newer, older).firstOrNull { it.selectedAID == primary.selectedAID && it.systemCode == primary.systemCode }
        ?: listOf(newer, older).firstOrNull { it.selectedAID == primary.selectedAID } ?: newer
    return combined.copy(
        identifierLabel = details.identifierLabel,
        identifierValue = details.identifierValue,
        rawIdentifierValue = details.rawIdentifierValue,
        pmm = details.pmm,
        systemCode = details.systemCode,
        region = primary.region ?: details.region ?: base.region,
        // A missing Octopus balance never takes the other purse's amount.
        balanceText = if (primary.isOctopus) primary.balanceText else combined.balanceText,
        resultFields = if (applications.size > 1) primary.fields else details.resultFields,
        issuingCity = details.issuingCity,
        cardTypeStr = details.cardTypeStr,
        issueDateStr = details.issueDateStr,
        expiryDateStr = details.expiryDateStr,
    )
}

/** Never customised: a first scan's look, which a backup's may replace. */
private val SavedCardRecord.hasDefaultLook: Boolean
    get() = faceImageFileName == null && isUsingImage == null && markerSymbolName == null &&
        design == SavedCardDesign.classic && color == SavedCardColor.defaultFor(cardFamily)

/**
 * This card's applications, to merge with [other]'s. A card saved before applications were kept
 * gets one built from its flat history, matched to [other]'s only application so that they join.
 */
private fun SavedCardRecord.applicationsBeside(other: SavedCardRecord): List<TransitApplication> {
    applications?.takeIf { it.isNotEmpty() }?.let { return it }
    val others = other.applications.orEmpty()
    val saved = others.flatMapTo(mutableSetOf()) { app -> app.records.map { it.kind to it.hex.uppercase() } }
    val own = TransitApplication.fromSaved(this)
    val match = others.singleOrNull()?.takeIf { it.technology == technology }
    return listOf(own.copy(
        cardFamily = match?.cardFamily ?: own.cardFamily,
        selectedAID = match?.selectedAID ?: own.selectedAID,
        systemCode = match?.systemCode ?: own.systemCode,
        // The flat history has no file numbers, so the same record could otherwise be kept twice.
        records = own.records.filterNot { (it.kind to it.hex.uppercase()) in saved },
    ))
}

/**
 * Newest first. Japanese cards store only balances, so each amount is the difference from the
 * record after it: histories of two phones must be interleaved, not joined end to end.
 */
private fun chronological(card: SavedCardRecord, records: List<String>): List<String> {
    if (card.technology != "FeliCa") return records
    val family = card.cardFamily.lowercase()
    if (family == "hanica") return records.sortedByDescending { it.uppercase().take(10) }
    val otherFormat = family == "ryuto" || family == "kmt" || family == "kartu multi trip" ||
        listOf("octopus", "edy", "nanaco", "waon").any(family::contains)
    if (otherFormat || records.any { it.length != 32 }) return records
    // Date in bytes 4-5, then the card's own counter in bytes 13-14.
    return records.sortedByDescending { it.uppercase().let { hex -> hex.substring(8, 12) + hex.substring(26, 30) } }
}
