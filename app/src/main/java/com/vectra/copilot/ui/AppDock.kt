package com.vectra.copilot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vectra.copilot.admin.DockApp

/** Fila de accesos grandes, pensada para tocar con guantes. */
@Composable
fun AppDock(
    apps: List<DockApp>,
    onLaunch: (DockApp) -> Unit,
    modifier: Modifier = Modifier,
    columns: Int = 4
) {
  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
    apps.chunked(columns).forEach { rowApps ->
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        rowApps.forEach { app ->
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(84.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (app.installed) Color(0xFF16202A) else Color(0xFF101418))
                    .clickable(enabled = app.installed) { onLaunch(app) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (app.installed) app.label else "${app.label}\nsin instalar",
                    color = if (app.installed) Color(0xFFE6EDF3) else Color(0xFF5B6670),
                    fontSize = if (app.installed) 15.sp else 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
    }
  }
}

/** Reemplaza a la barra de Android: hora, batería y brillo, dentro de la app. */
@Composable
fun RideStatusStrip(
    readBattery: () -> Int,
    readBrightness: () -> Int,
    onStepBrightness: (Int) -> Int,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    var time by remember { mutableStateOf("") }
    var battery by remember { mutableIntStateOf(readBattery()) }
    var brightness by remember { mutableIntStateOf(readBrightness()) }
    LaunchedEffect(Unit) {
        val format = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            time = format.format(Date())
            battery = readBattery()
            delay(15_000)
        }
    }
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(text = time, color = Color(0xFFE6EDF3), fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = if (battery >= 0) "Batería $battery%" else "",
            color = if (battery in 0..15) Color(0xFFFF6B6B) else Color(0xFF8A949E),
            fontSize = 15.sp
        )
        Spacer(modifier = Modifier.weight(1f))
        StripButton("−") { brightness = onStepBrightness(-15) }
        Text(
            text = if (compact) "$brightness%" else "Brillo $brightness%",
            color = Color(0xFF8A949E),
            fontSize = 13.sp,
            modifier = Modifier.width(if (compact) 48.dp else 92.dp),
            textAlign = TextAlign.Center
        )
        StripButton("+") { brightness = onStepBrightness(15) }
    }
}

@Composable
private fun StripButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Color(0xFF16202A))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text = label, color = Color(0xFFE6EDF3), fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
    }
}
