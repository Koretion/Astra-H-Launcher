package com.ts10.inspector.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ts10.inspector.R
import com.ts10.inspector.ui.DashboardAssetIcon
import com.ts10.inspector.ui.DashboardColors
import com.ts10.inspector.ui.LauncherLayout
import com.ts10.inspector.ui.rememberDisplayFormats
import com.ts10.inspector.vehicle.CoolingStatus
import com.ts10.inspector.vehicle.EngineCoolingMonitor

@Composable
internal fun EngineCoolingPopup(layout: LauncherLayout, colors: DashboardColors) {
    val cooling by EngineCoolingMonitor.state.collectAsStateWithLifecycle()
    val temperature = cooling.temperatureCelsius
    if (!cooling.popupVisible || temperature == null) return
    val formats = rememberDisplayFormats()
    val hot = cooling.status == CoolingStatus.OVERHEATING
    val accent = when {
        hot -> if (colors.dark) Color(0xFFFF5A5F) else Color(0xFFD51F2A)
        else -> if (colors.dark) Color(0xFF5AA9F0) else Color(0xFF2F80D0)
    }
    val background = when {
        hot -> if (colors.dark) Color(0xF02A090C) else Color(0xF0FFF0F0)
        else -> if (colors.dark) Color(0xF0091A2A) else Color(0xF0EEF6FF)
    }
    Row(
        modifier = Modifier
            .offset(layout.dp(25), layout.dp(161))
            .width(layout.dp(258))
            .heightIn(min = layout.dp(78))
            .background(background, RoundedCornerShape(layout.dp(12)))
            .border(layout.dp(2), accent, RoundedCornerShape(layout.dp(12)))
            .padding(horizontal = layout.dp(12), vertical = layout.dp(8)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(layout.dp(9)),
    ) {
        DashboardAssetIcon(
            drawable = R.drawable.icon_coolant,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(layout.dp(31)),
        )
        Column {
            Text(
                stringResource(if (hot) R.string.cooling_hot_title else R.string.cooling_cold_title, formats.temperatureText(temperature)),
                color = accent,
                fontSize = layout.sp(12),
                lineHeight = layout.sp(14),
                fontWeight = FontWeight.Bold,
            )
            Text(
                stringResource(if (hot) R.string.cooling_hot_text else R.string.cooling_cold_text),
                color = colors.primary,
                fontSize = layout.sp(9),
                lineHeight = layout.sp(11),
            )
        }
    }
}
