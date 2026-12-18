package ad.neko.cardbal.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import ad.neko.cardbal.android.R
import ad.neko.cardbal.android.nfc.NfcScanType

@Composable
internal fun nfcTypeLabel(type: NfcScanType): String = when (type) {
    NfcScanType.All -> tr("All Protocols")
    NfcScanType.FeliCa -> stringResource(R.string.nfc_felica_only)
    NfcScanType.Iso14443 -> stringResource(R.string.nfc_iso14443_only)
}

@Composable
internal fun NfcTypeSelector(type: NfcScanType, enabled: Boolean, onSelect: (NfcScanType) -> Unit) {
    // Starting a read closes an open menu; finishing it must not reopen the menu.
    var expanded by remember(enabled) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("nfc-type")
                .clip(MaterialTheme.shapes.medium)
                .background(colors.surfaceContainerHigh)
                .clickable(enabled = enabled, role = Role.DropdownList) { expanded = true }
                .alpha(if (enabled) 1f else 0.6f)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.nfc_type), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Text(nfcTypeLabel(type), style = MaterialTheme.typography.titleMedium, color = colors.primary)
            }
            Icon(
                if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = colors.primary,
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.width(maxWidth),
        ) {
            NfcScanType.entries.forEach { option ->
                DropdownMenuItem(
                    modifier = Modifier.testTag("nfc-type-${option.name}").semantics { selected = option == type },
                    text = { Text(nfcTypeLabel(option)) },
                    trailingIcon = {
                        if (option == type) Icon(Icons.Filled.Check, contentDescription = null, tint = colors.primary)
                    },
                    enabled = enabled,
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}
