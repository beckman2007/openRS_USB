package com.openrs.dash.kenn

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.ui.Brd
import com.openrs.dash.ui.Dim
import com.openrs.dash.ui.Frost
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.Mid
import com.openrs.dash.ui.Ok
import com.openrs.dash.ui.Orange
import com.openrs.dash.ui.Surf2
import com.openrs.dash.ui.Warn
import com.openrs.dash.ui.navBarClearance
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The KENN tab: the big voice light, what KENN is saying (or last said), the switch and a voice test, and everything
 * said since the app started, newest first.
 */
@Composable
fun KennPage(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val accent = LocalThemeAccent.current
    val speaking by Kenn.speaking.collectAsState()
    val line by Kenn.line.collectAsState()
    val history by Kenn.history.collectAsState()
    var on by remember { mutableStateOf(Kenn.enabled(ctx)) }
    val time = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    LazyColumn(
        modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("KENN", color = accent, fontSize = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = 8.sp)
                Spacer(Modifier.width(12.dp))
                Text(
                    when { !on -> "OFF"; speaking -> "SPEAKING"; else -> "LISTENING" },
                    color = if (speaking && on) accent else Dim, fontSize = 13.sp, letterSpacing = 2.sp,
                )
                Spacer(Modifier.weight(1f))
                Switch(
                    checked = on,
                    onCheckedChange = { on = it; Kenn.setEnabled(ctx, it); if (it) Kenn.sayHello() },
                    colors = SwitchDefaults.colors(checkedTrackColor = accent, checkedBorderColor = accent),
                )
            }
        }
        item {
            Column(
                Modifier.fillMaxWidth().background(Surf2, RoundedCornerShape(16.dp)).border(1.dp, Brd, RoundedCornerShape(16.dp))
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                KennBars(speaking = speaking && on, height = 150.dp, accent = if (on) accent else Dim, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.padding(top = 12.dp))
                Text(
                    line?.text ?: "Start the engine and I'll take it from there.",
                    color = if (speaking) Frost else Mid, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { Kenn.sayHello() }, enabled = on, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("TEST VOICE", color = if (on) Frost else Dim, letterSpacing = 1.sp)
                }
                Text("Warnings always speak. The rest waits while you're pushing.", color = Dim, fontSize = 12.sp)
            }
        }
        item { Text("THIS SESSION", color = Mid, fontSize = 13.sp, letterSpacing = 3.sp, modifier = Modifier.padding(top = 4.dp)) }
        if (history.isEmpty()) {
            item { Text("Nothing said yet.", color = Dim, fontSize = 14.sp) }
        }
        items(history) { e ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(time.format(Date(e.atMs)), color = Dim, fontSize = 13.sp, modifier = Modifier.width(44.dp))
                Text(e.line.tag.name, color = tagColor(e.line.tag, accent), fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp, modifier = Modifier.width(58.dp))
                Text(e.line.text, color = Frost, fontSize = 15.sp, modifier = Modifier.weight(1f))
            }
        }
        item { Spacer(Modifier.padding(bottom = navBarClearance())) }
    }
}

private fun tagColor(tag: KennTag, accent: Color): Color = when (tag) {
    KennTag.WARN, KennTag.TIRES -> Warn
    KennTag.RECORD -> Ok
    KennTag.FUN -> Orange
    KennTag.READY, KennTag.MODE -> accent
    KennTag.START -> Mid
}
