package com.openrs.mscansnoop

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    /** How long before START counts as "before": long enough to hold slow messages (some send every 1–2 s). */
    private val BASELINE_MS = 5_000L
    private val SETTLE_MS = 1_500L

    private var link: StnLink? = null
    private var session by mutableStateOf<Session?>(null)
    private var status by mutableStateOf("Plug in the OBDLink, ignition on, then tap CONNECT.")
    private var connected by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFF101214)) { App() }
            }
        }
    }

    override fun onDestroy() {
        link?.close()
        super.onDestroy()
    }

    private fun connect() {
        if (connected) return
        val s = Session()
        val l = StnLink(this, onFrame = { id, data, at -> s.add(id, data, at) }, log = { msg ->
            s.events += "%.1f s  %s".format(s.nowMs() / 1000.0, msg)
            runOnUiThread { status = msg }
        })
        l.onClosed = { runOnUiThread { connected = false; status = "Adapter disconnected. Tap CONNECT to start again." } }
        status = "Connecting…"
        lifecycleScope.launch {
            try {
                l.open()
                link = l; session = s; connected = true
            } catch (e: Exception) {
                status = e.message ?: "Could not connect"
                l.close()
            }
        }
    }

    @Composable
    private fun App() {
        var tab by remember { mutableIntStateOf(0) }
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("MS-CAN Snoop", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(Modifier.weight(1f))
                if (!connected) Button(onClick = { connect() }) { Text("CONNECT") }
                else Text("● LIVE · read-only", color = Color(0xFF4CAF50), fontSize = 12.sp)
            }
            Text(status, color = Color(0xFFB0BEC5), fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
            TabRow(selectedTabIndex = tab) {
                listOf("LIVE", "GUIDED", "MODULES", "FINDINGS").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
            }
            val s = session
            if (s == null) {
                Spacer(Modifier.height(24.dp))
                Text("How it works: the app listens silently. It records everything on MS-CAN, then walks you through switches, " +
                    "doors and lights one at a time and shows which bytes changed when you did each one. Ignition on (engine " +
                    "off is fine), parked.", color = Color(0xFFCFD8DC))
                return@Column
            }
            when (tab) {
                0 -> LiveTab(s)
                1 -> GuidedTab(s)
                2 -> link?.let { ModulesTab(it, s) }
                else -> FindingsTab(s)
            }
        }
    }

    @Composable
    private fun LiveTab(s: Session) {
        var rows by remember { mutableStateOf(s.snapshot()) }
        var now by remember { mutableLongStateOf(s.nowMs()) }
        LaunchedEffect(s) { while (true) { delay(250); rows = s.snapshot(); now = s.nowMs() } }
        Text("${rows.size} IDs · ${s.frameCount()} frames · amber = changed in the last 2 s", color = Color(0xFF90A4AE), fontSize = 11.sp)
        LazyColumn(Modifier.fillMaxSize()) {
            items(rows, key = { it.id }) { r ->
                val secs = ((r.lastT - r.firstT).coerceAtLeast(1)) / 1000.0
                val text = buildAnnotatedString {
                    withStyle(SpanStyle(color = Color(0xFF80CBC4))) { append("%03X ".format(r.id)) }
                    r.last.forEachIndexed { i, b ->
                        val hot = i < 8 && r.byteChangedAt[i] >= 0 && now - r.byteChangedAt[i] < 2_000 && r.count > 1
                        withStyle(SpanStyle(color = if (hot) Color(0xFFFFB300) else Color(0xFFECEFF1),
                            fontWeight = if (hot) FontWeight.Bold else FontWeight.Normal)) { append("%02X ".format(b.toInt() and 0xFF)) }
                    }
                    withStyle(SpanStyle(color = Color(0xFF78909C))) { append(" %.1f Hz".format(r.count / secs)) }
                }
                Text(text, fontFamily = FontFamily.Monospace, fontSize = 14.sp, modifier = Modifier.padding(vertical = 2.dp))
            }
        }
    }

    @Composable
    private fun GuidedTab(s: Session) {
        var calibrated by remember { mutableStateOf(s.noisy.isNotEmpty() || s.results.isNotEmpty()) }
        var index by remember { mutableIntStateOf(0) }
        var phase by remember { mutableStateOf("ready") }          // ready | calibrating | acting | done
        var startedAt by remember { mutableLongStateOf(0L) }
        var countdown by remember { mutableIntStateOf(0) }
        var last by remember { mutableStateOf<List<Candidate>>(emptyList()) }
        var groups by remember { mutableStateOf(GuidedSteps.GROUPS.toSet()) }
        val steps = GuidedSteps.ALL.filter { it.group in groups }
        val scope = rememberCoroutineScope()

        Column(Modifier.fillMaxSize().padding(top = 8.dp)) {
            if (!calibrated) {
                Text("Step 0: calibrate", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Color.White)
                Text("Leave everything alone for ${GuidedSteps.CALIBRATE_SECONDS} seconds: no doors, switches or pedals. " +
                    "This finds the bytes that change on their own (counters, sensors) so they are ignored later.",
                    color = Color(0xFFCFD8DC), modifier = Modifier.padding(vertical = 8.dp))
                if (phase == "calibrating") Text("Hands off… $countdown s", color = Color(0xFFFFB300), fontSize = 22.sp)
                else Button(onClick = {
                    phase = "calibrating"
                    scope.launch {
                        val from = s.nowMs()
                        for (i in GuidedSteps.CALIBRATE_SECONDS downTo 1) { countdown = i; delay(1_000) }
                        s.noisy = Analyzer.noisyBits(s.window(from, s.nowMs()))
                        calibrated = true; phase = "ready"
                    }
                }) { Text("START CALIBRATION") }
                return@Column
            }

            // Which groups to walk through: tap a chip to leave a group out
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GuidedSteps.GROUPS.forEach { g ->
                    val n = GuidedSteps.ALL.count { it.group == g }
                    val done = GuidedSteps.ALL.count { it.group == g && s.results.any { r -> r.first == it.title } }
                    FilterChip(selected = g in groups, onClick = {
                        groups = if (g in groups) groups - g else groups + g
                        index = 0; phase = "ready"
                    }, label = { Text("$g $done/$n") })
                }
            }
            val step = steps.getOrNull(index)
            if (step == null) {
                Text("All steps done. Open FINDINGS to save the results.", color = Color.White)
                Button(onClick = { index = 0 }) { Text("START OVER") }
                return@Column
            }
            Text("${index + 1} / ${steps.size} · ${step.group}", color = Color(0xFF90A4AE), fontSize = 12.sp)
            Text(step.title, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = Color.White)
            Text(step.how, color = Color(0xFFCFD8DC), modifier = Modifier.padding(vertical = 6.dp))

            when (phase) {
                "ready" -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        // The 5 s before START are this step's "before"; everything from START to DONE is "during"
                        startedAt = s.nowMs(); phase = "acting"
                    }) { Text("START, then do it") }
                    OutlinedButton(onClick = { index++ }) { Text("SKIP") }
                }
                "acting" -> {
                    Text("Wait 5 s before START with hands off. Then do it, and tap DONE once it has happened.", color = Color(0xFFFFB300))
                    Button(onClick = {
                        // Keep watching 1.5 s after DONE: some modules report a change a moment later
                        phase = "settling"
                        scope.launch {
                            delay(SETTLE_MS)
                            val end = s.nowMs()
                            val before = s.window((startedAt - BASELINE_MS).coerceAtLeast(0), startedAt)
                            val during = s.window(startedAt, end)
                            last = Analyzer.analyzeAll(before, during, s.noisy)
                            s.results.removeAll { it.first == step.title }
                            s.results += step.title to last
                            phase = "done"
                        }
                    }, modifier = Modifier.padding(top = 6.dp)) { Text("DONE") }
                }
                "settling" -> Text("Watching 1.5 s more…", color = Color(0xFFFFB300))
                "done" -> {
                    Text(if (last.isEmpty()) "Nothing changed. Try again, hold it longer, or skip." else "What changed (best guesses first):",
                        color = Color(0xFFB0BEC5), fontSize = 12.sp)
                    LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 320.dp)) {
                        items(last.take(12)) { c ->
                            Text(c.label(), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Color(0xFFECEFF1),
                                modifier = Modifier.padding(vertical = 2.dp))
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                        Button(onClick = { index++; phase = "ready" }) { Text("NEXT") }
                        OutlinedButton(onClick = { phase = "ready" }) { Text("REDO") }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Text("Jump to:", color = Color(0xFF78909C), fontSize = 11.sp)
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                items(steps.withIndex().toList()) { (i, st) ->
                    val done = s.results.any { it.first == st.title }
                    Text((if (done) "✓ " else "   ") + st.title, fontSize = 13.sp,
                        color = if (i == index) Color(0xFF80CBC4) else Color(0xFFB0BEC5),
                        modifier = Modifier.fillMaxWidth().clickable { index = i; phase = "ready" }.padding(vertical = 3.dp))
                }
            }
        }
    }

    @Composable
    private fun FindingsTab(s: Session) {
        var saved by remember { mutableStateOf<String?>(null) }
        Column(Modifier.fillMaxSize().padding(top = 8.dp)) {
            Button(onClick = {
                saved = try { "Saved to " + s.export(this@MainActivity) } catch (e: Exception) { "Save failed: ${e.message}" }
            }) { Text("SAVE CAPTURE + FINDINGS") }
            saved?.let { Text(it, color = Color(0xFF4CAF50), fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp)) }
            Text("Saves the full capture (candump .log, opens in SavvyCAN) and a findings text file. Send both to Claude " +
                "to turn them into decoders.", color = Color(0xFF90A4AE), fontSize = 11.sp)
            LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
                items(s.results.toList()) { (title, cands) ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).background(Color(0xFF1A1D21)).padding(8.dp)) {
                        Text(title, fontWeight = FontWeight.Bold, color = Color.White)
                        if (cands.isEmpty()) Text("nothing changed", color = Color(0xFF78909C), fontSize = 12.sp)
                        cands.take(5).forEach {
                            Text(it.label(), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color(0xFFECEFF1))
                        }
                    }
                }
            }
        }
    }
}
