package com.openrs.dash.kenn

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/**
 * KENN's voice light: 43 bars, tallest in the middle, pulsing while KENN speaks, with the line under them.
 * Shown over the bottom of the screen only while speaking.
 */
@Composable
fun KennVoiceLight(modifier: Modifier = Modifier, accent: Color = Color(0xFF0091EA)) {
    val speaking by Kenn.speaking.collectAsState()
    val line by Kenn.line.collectAsState()
    AnimatedVisibility(visible = speaking, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        Column(
            Modifier.fillMaxWidth().padding(12.dp).background(Color(0xE60A0D12), RoundedCornerShape(16.dp)).padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val wave = rememberInfiniteTransition(label = "kenn")
            Row(Modifier.height(64.dp), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                for (i in 0 until BARS) {
                    val d = abs(i - MID).toFloat() / MID
                    val phase by wave.animateFloat(
                        initialValue = 0.25f, targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(420 + (i * 37) % 300), RepeatMode.Reverse), label = "bar$i",
                    )
                    Box(Modifier.width(4.dp).height((12 + 52 * (1 - d * d) * phase).dp)
                        .background(accent.copy(alpha = 1f - d * 0.6f), RoundedCornerShape(2.dp)))
                }
            }
            line?.let {
                Text(it.text, color = Color(0xFFE8F4FF), fontSize = 16.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

private const val BARS = 43
private const val MID = 21
