package com.vish4lg.tripstops

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

object TripState {
    private const val FILE = "trip.bin"
    val ui = MutableStateFlow(UiState())
    @Volatile var trip: Trip? = null
        private set
    private val passed = mutableListOf<String>()
    private var lastLoc: LatLon? = null
    private var lastIdx = 0
    private var offCount = 0
    private var traveled = 0.0

    private class Saved(val trip: Trip, val passed: ArrayList<String>) : Serializable

    fun start(ctx: Context, t: Trip, keepHistory: Boolean) {
        trip = t
        if (!keepHistory) passed.clear()
        lastIdx = 0; offCount = 0; traveled = 0.0
        save(ctx)
        refresh(if (t.stops.isEmpty()) "No towns found near this route" else "")
    }

    /** Returns true when we seem to be off the route. */
    fun onLocation(ctx: Context, loc: LatLon, accuracy: Float): Boolean {
        val t = trip ?: return false
        lastLoc = loc
        var best = Double.MAX_VALUE; var bi = lastIdx
        for (j in max(0, lastIdx - 100) until t.route.size) {
            val d = haversine(loc, t.route[j]); if (d < best) { best = d; bi = j }
        }
        if (best <= 500) { lastIdx = bi; traveled = t.cum[bi]; offCount = 0 }
        else if (accuracy < 100) offCount++
        var changed = false
        for (s in t.stops) if (s.along < traveled - 1000 && s.name !in passed) { passed.add(s.name); changed = true }
        if (changed) save(ctx)
        refresh()
        return offCount >= 3
    }

    fun resetOff() { offCount = 0 }

    fun refresh(status: String = ui.value.status) {
        val t = trip ?: run { ui.value = UiState(status = status); return }
        val total = t.cum.last().coerceAtLeast(1.0)
        val remain = (total - traveled).coerceAtLeast(0.0)
        val short = t.destName.substringBefore(",")
        val header = if (remain < 300) "🏁 Arrived at $short" else {
            val eta = SimpleDateFormat("h:mm a", Locale.getDefault())
                .format(Date(System.currentTimeMillis() + (t.durationSec * remain / total * 1000).toLong()))
            "🏁 $short — ${fmtKm(remain)} · ETA $eta"
        }
        val rows = mutableListOf<Row>()
        passed.takeLast(2).forEach { rows.add(Row("✓ $it", Kind.PASSED)) }
        val near = t.stops.firstOrNull { it.name !in passed && it.along in (traveled - 1000)..(traveled + 1500) }
        near?.let { rows.add(Row("📍 Near ${it.name}", Kind.NEAR, it.type == "city")) }
        t.stops.filter { it.along > traveled && it != near && it.name !in passed }.take(4)
            .forEach { rows.add(Row("→ ${it.name} (${fmtKm(it.along - traveled)})", Kind.NEXT, it.type == "city")) }
        ui.value = UiState(true, header, rows, status)
    }

    fun shareText(): String {
        val s = ui.value
        if (!s.active) return ""
        val loc = lastLoc?.let { "\n📌 https://maps.google.com/?q=${it.lat},${it.lon}" } ?: ""
        return "🚗 Trip update\n${s.header}\n" + s.rows.joinToString("\n") { it.label } + loc
    }

    fun save(ctx: Context) {
        val t = trip ?: return
        runCatching {
            ObjectOutputStream(FileOutputStream(File(ctx.filesDir, FILE))).use { it.writeObject(Saved(t, ArrayList(passed))) }
        }
    }

    fun load(ctx: Context) {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) return
        runCatching { ObjectInputStream(FileInputStream(f)).use { it.readObject() as Saved } }.getOrNull()?.let {
            trip = it.trip; passed.clear(); passed.addAll(it.passed); lastIdx = 0; traveled = 0.0
        }
        refresh()
    }

    fun clear(ctx: Context) {
        trip = null; passed.clear(); lastLoc = null
        File(ctx.filesDir, FILE).delete()
        refresh("")
    }
}
