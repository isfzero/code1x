package com.lumen.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
@Composable
fun MixNetToggle(enabled: Boolean, wifi: Boolean, sim: Boolean, onClick: () -> Unit) {
    val container = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    val content = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier
            .size(width = 56.dp, height = 52.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(container)
            .clickable(role = Role.Switch, onClick = onClick),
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
