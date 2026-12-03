package com.lumen.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.lumen.ui.screens.LocalStrings
import com.lumen.ui.screens.addSubscriptionTile
import com.lumen.ui.screens.subscriptionCancel
import com.lumen.ui.screens.subscriptionConfirm
import com.lumen.ui.screens.subscriptionDialogTitle
import com.lumen.ui.screens.subscriptionNameLabel
import com.lumen.ui.screens.subscriptionUrlInvalid
import com.lumen.ui.screens.subscriptionUrlLabel
import com.lumen.ui.theme.expressivePalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddServerSheet(onDismissRequest: () -> Unit, onImportClipboard: () -> Unit,
    onImportQr: () -> Unit, onImportFile: () -> Unit,
    // Kept for existing callers; the manual tile is now the subscription form.
    onAddManualNode: () -> Unit = {},
    // Receives the trimmed name and a validated http(s) URL from the subscription form.
    onAddSubscription: (name: String, url: String) -> Unit = { _, _ -> }) {
    val s = LocalStrings.current
    val art = expressivePalette()
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showSubscriptionForm by remember { mutableStateOf(false) }
    fun run(action: () -> Unit) { onDismissRequest(); action() }
    ModalBottomSheet(onDismissRequest = onDismissRequest, sheetState = state,
        containerColor = MaterialTheme.colorScheme.background,
        shape = RoundedCornerShape(topStart = 36.dp, topEnd = 36.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(s.add, style = MaterialTheme.typography.headlineLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismissRequest, modifier = Modifier.size(48.dp)
                    .clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainer)) {
                    Icon(Icons.Default.Close, s.close)
                }
            }
            Text(s.addServerOrSubscription, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 20.dp))
            Row(Modifier.fillMaxWidth().height(172.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ExpressiveNavigationTile(s.importFromClipboard, "", Icons.Default.ContentPaste, "01",
                    art.stage, art.onStage, art.onStage, Motif.Pebble,
                    { run(onImportClipboard) }, Modifier.weight(1.12f).fillMaxHeight())
                ExpressiveNavigationTile(s.importQrCode, "", Icons.Default.QrCodeScanner, "02",
                    art.lime, art.onLime, art.onLime, Motif.Clover,
                    { run(onImportQr) }, Modifier.weight(.88f).fillMaxHeight())
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth().height(144.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ExpressiveNavigationTile(s.importFromFile, "", Icons.Default.UploadFile, "03",
                    art.lavender, art.onLavender, art.onLavender, Motif.Fan,
                    { run(onImportFile) }, Modifier.weight(.88f).fillMaxHeight())
                // The subscription form stays inside the sheet: closing the sheet would drop the form.
                ExpressiveNavigationTile(s.addSubscriptionTile, "", Icons.Default.Add, "04",
                    art.coral, art.onCoral, art.onCoral, Motif.Sun,
                    { showSubscriptionForm = true }, Modifier.weight(1.12f).fillMaxHeight())
            }
        }
    }
    if (showSubscriptionForm) {
        SubscriptionFormDialog(
            onDismiss = { showSubscriptionForm = false },
            onConfirm = { name, url ->
                showSubscriptionForm = false
                onAddSubscription(name, url)
                onDismissRequest()
            })
    }
}

/** Name and http(s) URL of a user subscription. Blank name falls back to the URL's host. */
@Composable
private fun SubscriptionFormDialog(onDismiss: () -> Unit, onConfirm: (name: String, url: String) -> Unit) {
    val s = LocalStrings.current
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val trimmedUrl = url.trim()
    val urlValid = trimmedUrl.length > 10 && (trimmedUrl.startsWith("https://", true) || trimmedUrl.startsWith("http://", true))
    val showError = url.isNotBlank() && !urlValid
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.subscriptionDialogTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true,
                    label = { Text(s.subscriptionNameLabel) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = url, onValueChange = { url = it }, singleLine = true,
                    label = { Text(s.subscriptionUrlLabel) }, isError = showError,
                    supportingText = if (showError) ({ Text(s.subscriptionUrlInvalid) }) else null,
                    modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(enabled = urlValid, onClick = {
                val host = runCatching { java.net.URI(trimmedUrl).host }.getOrNull().orEmpty()
                val finalName = name.trim().ifBlank { host.ifBlank { trimmedUrl } }
                onConfirm(finalName, trimmedUrl)
            }) { Text(s.subscriptionConfirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.subscriptionCancel) } })
}
