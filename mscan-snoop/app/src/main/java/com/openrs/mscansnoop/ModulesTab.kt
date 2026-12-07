package com.openrs.mscansnoop

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * MODULES: find the MS-CAN modules, scan which DIDs one answers, then compare snapshots before and after an action
 * (a heated seat press) to see which DIDs hold it. Diagnostic READS only; listening pauses meanwhile.
 */
@Composable
fun ModulesTab(link: StnLink, session: Session) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var job by remember { mutableStateOf<Job?>(null) }
    var modules by remember { mutableStateOf(session.modulesFound.toList()) }
    var selected by remember { mutableStateOf(modules.firstOrNull { it == 0x733 } ?: modules.firstOrNull()) }
    var dids by remember { mutableStateOf<Map<Int, ByteArray>>(emptyMap()) }
    var noisy by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var before by remember { mutableStateOf<Map<Int, ByteArray>?>(null) }
    var changes by remember { mutableStateOf<List<Modules.Change>?>(null) }
    var what by remember { mutableStateOf("") }
    var inDiag by remember { mutableStateOf(link.inDiagnostics) }
    var error by remember { mutableStateOf<String?>(null) }

    fun run(label: String, block: suspend () -> Unit) {
        if (busy != null) return
        busy = label; progress = 0f; error = null
        job = scope.launch {
            try {
                if (!link.inDiagnostics) { link.enterDiagnostics(); inDiag = true }
                block()
            } catch (e: Exception) { error = e.message ?: "Failed" }
            finally { busy = null; job = null }
        }
    }

    suspend fun snapshot(m: Int, list: Collection<Int>): Map<Int, ByteArray> {
        val out = HashMap<Int, ByteArray>()
        list.forEachIndexed { i, d ->
            Modules.didValue(d, link.request(m, Modules.readDid(d)))?.let { out[d] = it }
            progress = (i + 1f) / list.size.coerceAtLeast(1)
        }
        return out
    }

    Column(Modifier.fillMaxSize().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (inDiag) "Diagnostic reads on: listening is paused. Reads only, nothing is changed on the car."
            else "Reads module data the bus doesn't broadcast (seat and wheel heat, for example). Listening pauses while you use this tab.",
            color = Color(0xFFB0BEC5), fontSize = 12.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = busy == null, onClick = {
                run("Finding modules") {
                    val found = ArrayList<Int>()
                    val ids = (0x700..0x7EF).toList()
                    ids.forEachIndexed { i, req ->
                        val r = link.request(req, byteArrayOf(0x3E, 0x00), timeoutMs = 300)
                        if (r != null && r.isNotEmpty()) found += req
                        progress = (i + 1f) / ids.size
                    }
                    modules = found; session.modulesFound.clear(); session.modulesFound += found
                    selected = found.firstOrNull { it == 0x733 } ?: found.firstOrNull()
                    session.moduleLog += "Modules answering: " + found.joinToString { "%03X %s".format(it, Modules.name(it)) }
                }
            }) { Text("FIND MODULES") }
            OutlinedButton(enabled = busy == null && inDiag, onClick = {
                scope.launch { link.resumeMonitor(); inDiag = false }
            }) { Text("BACK TO LISTENING") }
        }

        if (modules.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                modules.forEach { m ->
                    FilterChip(selected = m == selected, onClick = {
                        if (m != selected) { selected = m; dids = emptyMap(); noisy = emptySet(); before = null; changes = null }
                    }, label = { Text(Modules.name(m), fontSize = 12.sp) })
                }
            }
        }

        val m = selected
        if (m != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = busy == null, onClick = {
                    run("Scanning DIDs (quick)") {
                        val found = snapshot(m, Modules.QUICK)
                        dids = found; noisy = emptySet(); before = null; changes = null
                        session.moduleLog += "%s: %d DIDs answer (quick scan)".format(Modules.name(m), found.size)
                        found.toSortedMap().forEach { (d, v) -> session.moduleLog += "  %04X  %s".format(d, Modules.hex(v)) }
                    }
                }) { Text("SCAN DIDs") }
                OutlinedButton(enabled = busy == null, onClick = {
                    run("Scanning every DID (10–20 min)") {
                        val all = Modules.full().toList()
                        val found = snapshot(m, all)
                        dids = found; noisy = emptySet(); before = null; changes = null
                        session.moduleLog += "%s: %d DIDs answer (full scan)".format(Modules.name(m), found.size)
                        found.toSortedMap().forEach { (d, v) -> session.moduleLog += "  %04X  %s".format(d, Modules.hex(v)) }
                    }
                }) { Text("FULL SCAN") }
            }
        }

        busy?.let {
            Text(it, color = Color(0xFFFFB300), fontSize = 13.sp)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { job?.cancel() }) { Text("STOP") }
        }
        error?.let { Text(it, color = Color(0xFFFF6E40), fontSize = 13.sp) }

        if (m != null && dids.isNotEmpty() && busy == null) {
            Text("${dids.size} DIDs answer on ${Modules.name(m)}.", color = Color.White, fontWeight = FontWeight.Bold)
            Text("1. Calibrate: hands off, it reads them all twice.  2. BEFORE.  3. Do the thing (seat heat once).  4. AFTER.",
                color = Color(0xFFB0BEC5), fontSize = 12.sp)
            OutlinedTextField(value = what, onValueChange = { what = it }, singleLine = true,
                label = { Text("What you'll do (e.g. driver seat heat press 1)") }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    run("Calibrating (hands off)") {
                        val a = snapshot(m, dids.keys); delay(1_000); val b = snapshot(m, dids.keys)
                        noisy = Modules.noisy(a, b)
                    }
                }) { Text(if (noisy.isEmpty()) "CALIBRATE" else "RECALIBRATE") }
                Button(onClick = { run("Reading BEFORE") { before = snapshot(m, dids.keys); changes = null } }) { Text("BEFORE") }
                Button(enabled = before != null, onClick = {
                    run("Reading AFTER") {
                        val after = snapshot(m, dids.keys)
                        val c = Modules.diff(before!!, after, noisy)
                        changes = c
                        session.moduleLog += "%s  [%s]  %d changed".format(Modules.name(m), what.ifBlank { "unnamed step" }, c.size)
                        c.forEach { session.moduleLog += "  " + it.label() }
                    }
                }) { Text("AFTER") }
            }
            if (noisy.isNotEmpty()) Text("${noisy.size} DIDs move on their own and are ignored.", color = Color(0xFF78909C), fontSize = 11.sp)
        }

        changes?.let { c ->
            Text(if (c.isEmpty()) "Nothing changed." else "Changed (best guesses first):", color = Color(0xFFB0BEC5), fontSize = 12.sp)
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(c) { ch -> Text(ch.label(), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Color(0xFFECEFF1)) }
            }
        }
    }
}
