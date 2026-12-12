package com.vish4lg.tripstops

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.IOException

class MainActivity : ComponentActivity() {
    companion object { const val EXTRA_SHARE = "share" }

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (TripState.trip == null) TripState.load(this)
        askPerms()
        handle(intent)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    val ui by TripState.ui.collectAsState()
                    if (ui.active) TripScreen(ui) else SetupScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    private fun handle(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_SHARE, false) == true) { i.removeExtra(EXTRA_SHARE); share() }
    }

    private fun hasLoc() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

    private fun askPerms() {
        val p = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
        if (p.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) perms.launch(p.toTypedArray())
    }

    @SuppressLint("MissingPermission")
    private suspend fun here(): LatLon? {
        if (!hasLoc()) { askPerms(); return null }
        val l = LocationServices.getFusedLocationProviderClient(this)
            .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null).await()
        return l?.let { LatLon(it.latitude, it.longitude) }
    }

    private fun openMaps(d: LatLon) {
        val uri = Uri.parse("google.navigation:q=${d.lat},${d.lon}")
        try { startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps")) }
        catch (e: ActivityNotFoundException) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) } }
    }

    private fun share() {
        val text = TripState.shareText()
        if (text.isBlank()) return
        val base = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        try { startActivity(Intent(base).setPackage("com.whatsapp")) }
        catch (e: ActivityNotFoundException) { startActivity(Intent.createChooser(base, "Share trip status")) }
    }

    @Composable
    private fun SetupScreen() {
        val scope = rememberCoroutineScope()
        val prefs = remember { getSharedPreferences("settings", MODE_PRIVATE) }
        var query by remember { mutableStateOf("") }
        var results by remember { mutableStateOf(emptyList<RouteRepo.Place>()) }
        var options by remember { mutableStateOf(emptyList<RouteRepo.RouteOption>()) }
        var picked by remember { mutableStateOf<RouteRepo.Place?>(null) }
        var villages by remember { mutableStateOf(prefs.getBoolean("villages", false)) }
        var busy by remember { mutableStateOf(false) }
        var msg by remember { mutableStateOf("") }

        suspend fun begin(p: RouteRepo.Place, o: RouteRepo.RouteOption) {
            msg = "Finding towns on your route…"
            val trip = RouteRepo.buildTrip(o, p.name, p.pos, villages)
            TripState.start(this@MainActivity, trip, keepHistory = false)
            ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, TripService::class.java))
            openMaps(p.pos)
        }

        Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp)) {
            Text("Trip Stops", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("Destination") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = !busy && query.isNotBlank(), onClick = {
                    scope.launch {
                        busy = true; msg = ""; options = emptyList(); picked = null
                        try {
                            results = RouteRepo.search(query.trim())
                            if (results.isEmpty()) msg = "No places found"
                        } catch (e: Exception) { msg = "Search failed: ${e.message}" }
                        busy = false
                    }
                }) { Text("Search") }
                Spacer(Modifier.weight(1f))
                Text("Villages too")
                Spacer(Modifier.width(8.dp))
                Switch(checked = villages, onCheckedChange = {
                    villages = it; prefs.edit().putBoolean("villages", it).apply()
                })
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
            if (msg.isNotBlank()) Text(msg, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 8.dp))

            if (options.isNotEmpty()) {
                Text("Choose route to ${picked?.name?.substringBefore(",")}", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                LazyColumn {
                    items(options.size) { i ->
                        val o = options[i]
                        Column(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                            scope.launch {
                                busy = true
                                try { begin(picked!!, o) } catch (e: Exception) { msg = "Failed: ${e.message}" }
                                busy = false
                            }
                        }.padding(vertical = 12.dp)) {
                            Text("Route ${i + 1}${if (i == 0) " (fastest)" else ""} · ${fmtKm(o.distance)} · ${fmtDur(o.duration)}",
                                fontWeight = FontWeight.Bold)
                            Text("via ${o.via}")
                        }
                        HorizontalDivider()
                    }
                    item { TextButton(onClick = { options = emptyList(); picked = null; msg = "" }) { Text("← Change destination") } }
                }
            } else {
                LazyColumn {
                    items(results) { p ->
                        Text(p.name, modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) {
                            scope.launch {
                                busy = true; msg = "Getting your location…"
                                try {
                                    val start = here() ?: throw IOException("Location unavailable — allow location and turn on GPS")
                                    msg = "Finding routes…"
                                    val opts = RouteRepo.routes(start, p.pos)
                                    if (opts.size == 1) begin(p, opts[0]) else { picked = p; options = opts; msg = "" }
                                } catch (e: Exception) { msg = "Failed: ${e.message}" }
                                busy = false
                            }
                        }.padding(vertical = 12.dp))
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    @Composable
    private fun TripScreen(ui: UiState) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp)) {
            Text(ui.header, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (ui.status.isNotBlank()) Text(ui.status, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(16.dp))
            if (ui.rows.isEmpty()) Text("Waiting for GPS…")
            ui.rows.forEach { r ->
                Text(r.label,
                    style = if (r.kind == Kind.NEAR) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                    fontWeight = if (r.big || r.kind == Kind.NEAR) FontWeight.Bold else FontWeight.Normal,
                    color = if (r.kind == Kind.PASSED) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(vertical = 6.dp))
            }
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { share() }, modifier = Modifier.weight(1f)) { Text("Share") }
                OutlinedButton(onClick = { TripState.trip?.let { openMaps(it.dest) } }) { Text("Maps") }
                OutlinedButton(onClick = {
                    startService(Intent(this@MainActivity, TripService::class.java).setAction(TripService.ACTION_STOP))
                }) { Text("Stop") }
            }
        }
    }
}