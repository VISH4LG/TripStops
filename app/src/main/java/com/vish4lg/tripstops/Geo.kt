package com.vish4lg.tripstops

import java.io.Serializable
import java.util.Locale
import kotlin.math.*

data class LatLon(val lat: Double, val lon: Double) : Serializable
data class Stop(val name: String, val type: String, val along: Double) : Serializable
data class Trip(
    val destName: String, val dest: LatLon, val route: List<LatLon>, val cum: List<Double>,
    val durationSec: Double, val stops: List<Stop>, val includeVillages: Boolean
) : Serializable

enum class Kind { PASSED, NEAR, NEXT }
data class Row(val label: String, val kind: Kind, val big: Boolean = false)
data class UiState(val active: Boolean = false, val header: String = "", val rows: List<Row> = emptyList(), val status: String = "")

fun haversine(a: LatLon, b: LatLon): Double {
    val dLat = Math.toRadians(b.lat - a.lat)
    val dLon = Math.toRadians(b.lon - a.lon)
    val h = sin(dLat / 2).pow(2) + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2).pow(2)
    return 2 * 6371000.0 * asin(sqrt(h))
}

fun fmtKm(m: Double): String =
    if (m < 1000) String.format(Locale.US, "%.1f km", m / 1000) else "${(m / 1000).roundToInt()} km"

fun fmtDur(sec: Double): String {
    val m = (sec / 60).roundToInt()
    return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
}