package com.lumen.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

private fun LumenStrings.mixRefined(en: String, ru: String, fa: String, zh: String) = when (localeCode) {
    "ru" -> ru; "fa" -> fa; "zh" -> zh; else -> en
}

/** Title of the "no VPN" entry above the server list. */
val LumenStrings.mixNetRowTitle get() = mixRefined(
    "Use SIM and Wi-Fi together without VPN",
    "SIM и Wi-Fi вместе без VPN",
    "استفاده از ترکیب نت سیم‌کارت و وای‌فای بدون فیلترشکن",
    "无VPN同时使用SIM卡和Wi-Fi"
)

/** Shown under the entry title while neither network is up. */
val LumenStrings.mixNetRowIdle get() = mixRefined("No network is up", "Нет активной сети", "هیچ شبکه‌ای فعال نیست", "没有可用网络")

/**
 * The "2X" switch. When on, it names the networks that are up inside the badge: "WiFi" above
 * "SIM", only the ones that exist.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun MixNetToggle(
    enabled: Boolean,
    wifi: Boolean,
    sim: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
) {
    val container = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    val content = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier
            .size(width = 56.dp, height = 52.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(container)
            .combinedClickable(role = Role.Switch, onClick = onClick, onLongClick = onLongClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            "2X",
            color = content,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 17.sp,
            lineHeight = 18.sp,
            maxLines = 1
        )
        if (enabled && wifi) {
            Text("WiFi", color = content, fontSize = 8.sp, lineHeight = 9.sp, maxLines = 1)
        }
        if (enabled && sim) {
            Text("SIM", color = content, fontSize = 8.sp, lineHeight = 9.sp, maxLines = 1)
        }
    }
}

/** One network card of the NETWORKS panel. [speed] is bytes per second over the last second. */
data class MixNetNetCard(
    val up: Boolean = false,
    val traffic: Long = 0L,
    val speed: Long = 0L,
    val active: Int = 0,
    val total: Int = 0,
)

/** What the NETWORKS panel shows: Wi-Fi and SIM data. */
data class MixNetPanelUi(val wifi: MixNetNetCard = MixNetNetCard(), val sim: MixNetNetCard = MixNetNetCard())

/** Byte count with a unit: B, KB, MB or GB. */
fun formatMixNetBytes(b: Long): String = when {
    b < 1024 -> "$b B"
    b < 1024L * 1024 -> "%.1f KB".format(b / 1024.0)
    b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
    else -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
}

/**
 * The NETWORKS panel, opened by a long press on the 2X switch. It shows only the Wi-Fi and SIM
 * cards; the numbers come from the live MixNet counters and refresh every second.
 */
@Composable
fun MixNetNetworksDialog(panel: MixNetPanelUi, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "NETWORKS",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    letterSpacing = 1.sp,
                )
                MixNetNetCardView("Wi-Fi", panel.wifi)
                MixNetNetCardView("SIM data", panel.sim)
            }
        }
    }
}

@Composable
private fun MixNetNetCardView(title: String, card: MixNetNetCard) {
    val dot = if (card.up) Color(0xFF2E7D32) else Color(0xFFC62828)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(8.dp))
            Text(
                title,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (card.up) "Connected" else "Disconnected",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(dot)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MixNetStatTile("Traffic", formatMixNetBytes(card.traffic), Modifier.weight(1f))
            MixNetStatTile("Speed", formatMixNetBytes(card.speed) + "/s", Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MixNetStatTile("Active", card.active.toString(), Modifier.weight(1f))
            MixNetStatTile("Total", card.total.toString(), Modifier.weight(1f))
        }
    }
}

@Composable
private fun MixNetStatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        Text(value, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, fontSize = 15.sp)
    }
}

/** The "no VPN" entry, shown above the server list while the mode is on. */
@Composable
fun MixNetDirectRow(wifi: Boolean, sim: Boolean, selected: Boolean, onClick: () -> Unit) {
    val strings = LocalStrings.current
    val container = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
    val content = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    val status = when {
        wifi && sim -> "WiFi + SIM"
        wifi -> "WiFi"
        sim -> "SIM"
        else -> strings.mixNetRowIdle
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(container)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                strings.mixNetRowTitle,
                color = content,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                maxLines = 2
            )
            Text(status, color = content, fontSize = 13.sp, maxLines = 1)
        }
    }
}
