package com.vish4lg.tripstops

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

object RouteRepo {
    private const val UA = "TripStops/1.0 (personal Android app)"
    private val OVERPASS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    )

    data class Place(val name: String, val pos: LatLon)

    suspend fun search(q: String): List<Place> = withContext(Dispatchers.IO) {
        val arr = JSONArray(http("https://nominatim.openstreetmap.org/search?format=jsonv2&limit=8&q=" + URLEncoder.encode(q, "UTF-8")))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Place(o.getString("display_name"), LatLon(o.getString("lat").toDouble(), o.getString("lon").toDouble()))
        }.distinctBy { it.name }
    }

    data class RouteOption(val via: String, val distance: Double, val duration: Double, val route: List<LatLon>)

    suspend fun routes(start: LatLon, dest: LatLon): List<RouteOption> = withContext(Dispatchers.IO) {
        val json = JSONObject(http("https://router.project-osrm.org/route/v1/driving/${start.lon},${start.lat};${dest.lon},${dest.lat}?overview=full&geometries=geojson&alternatives=3&steps=true"))
        if (json.optString("code") != "Ok") throw IOException("No road route found")
        val rs = json.getJSONArray("routes")
        (0 until rs.length()).map { k ->
            val r = rs.getJSONObject(k)
            val c = r.getJSONObject("geometry").getJSONArray("coordinates")
            val pts = (0 until c.length()).map { val p = c.getJSONArray(it); LatLon(p.getDouble(1), p.getDouble(0)) }
            val roads = HashMap<String, Double>()
            val legs = r.getJSONArray("legs")
            for (l in 0 until legs.length()) {
                val st = legs.getJSONObject(l).getJSONArray("steps")
                for (i in 0 until st.length()) {
                    val step = st.getJSONObject(i)
                    val label = step.optString("ref").ifBlank { step.optString("name") }
                    if (label.isNotBlank()) roads[label] = (roads[label] ?: 0.0) + step.optDouble("distance")
                }
            }
            val via = roads.entries.sortedByDescending { it.value }.take(2).joinToString(", ") { it.key }.ifBlank { "unnamed roads" }
            RouteOption(via, r.getDouble("distance"), r.getDouble("duration"), pts)
        }
    }

    suspend fun buildTrip(o: RouteOption, destName: String, dest: LatLon, villages: Boolean): Trip = withContext(Dispatchers.IO) {
        val route = densify(o.route, 200.0)
        val cum = cumulative(route)
        val stops = try { fetchStops(route, cum, villages) } catch (e: IOException) { fetchStopsNominatim(route, cum) }
        Trip(destName, dest, route, cum, o.duration, stops, villages)
    }

    /** Used for re-routing: fastest route from the current position. */
    suspend fun buildTrip(start: LatLon, destName: String, dest: LatLon, villages: Boolean): Trip =
        buildTrip(routes(start, dest).first(), destName, dest, villages)

    private fun fetchStops(route: List<LatLon>, cum: List<Double>, villages: Boolean): List<Stop> {
        val samples = mutableListOf<LatLon>()
        var next = 0.0
        for (i in route.indices) if (cum[i] >= next) { samples.add(route[i]); next += 2000.0 }
        samples.add(route.last())
        val types = if (villages) "city|town|village" else "city|town"
        val all = mutableListOf<JSONObject>()
        val chunks = samples.chunked(15)
        for ((ci, ch) in chunks.withIndex()) {
            val pts = if (ci > 0) listOf(chunks[ci - 1].last()) + ch else ch
            val poly = pts.joinToString(",") { String.format(Locale.US, "%.5f,%.5f", it.lat, it.lon) }
            val q = "[out:json][timeout:30];node[\"place\"~\"^($types)$\"](around:5000,$poly);out;"
            val arr = overpass(q).getJSONArray("elements")
            for (i in 0 until arr.length()) all.add(arr.getJSONObject(i))
        }
        val found = mutableListOf<Stop>()
        for (e in all) {
            val tags = e.optJSONObject("tags") ?: continue
            val name = tags.optString("name:en").ifBlank { tags.optString("name") }
            if (name.isBlank()) continue
            val type = tags.optString("place")
            val p = LatLon(e.getDouble("lat"), e.getDouble("lon"))
            val limit = when (type) { "city" -> 6000.0; "town" -> 3500.0; else -> 1500.0 }
            var best = Double.MAX_VALUE; var bi = 0
            for (j in route.indices step 2) { val d = haversine(p, route[j]); if (d < best) { best = d; bi = j } }
            if (best <= limit) found.add(Stop(name, type, cum[bi]))
        }
        return found.sortedBy { it.along }.distinctBy { it.name }
    }

    /** Fallback when Overpass servers are unreachable: reverse-geocode every ~8 km via Nominatim (same host as search). */
    private fun fetchStopsNominatim(route: List<LatLon>, cum: List<Double>): List<Stop> {
        val out = mutableListOf<Stop>()
        var next = 4000.0
        var last = ""
        for (i in route.indices) {
            if (cum[i] < next) continue
            next += 8000.0
            val a = runCatching {
                JSONObject(http("https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=12&addressdetails=1&lat=${route[i].lat}&lon=${route[i].lon}"))
            }.getOrNull()?.optJSONObject("address")
            Thread.sleep(1100)
            val name = listOf("city", "town", "village", "municipality").map { a?.optString(it).orEmpty() }.firstOrNull { it.isNotBlank() } ?: continue
            if (name != last) { out.add(Stop(name, "town", cum[i])); last = name }
        }
        return out.distinctBy { it.name }
    }

    private fun overpass(q: String): JSONObject {
        var err = ""
        repeat(1) { round ->
            for (u in OVERPASS) {
                try {
                    val body = http(u, q).trim()
                    if (body.startsWith("{")) {
                        val j = JSONObject(body)
                        val remark = j.optString("remark")
                        if (remark.isNotBlank() && j.optJSONArray("elements")?.length() == 0) { err = remark.take(120); continue }
                        return j
                    }
                    err = body.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim().take(120)
                } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
            }
            if (round == 0) Thread.sleep(2500)
        }
        throw IOException("Town lookup failed: $err")
    }

    private fun densify(pts: List<LatLon>, step: Double): List<LatLon> {
        if (pts.size < 2) return pts
        val out = mutableListOf(pts[0])
        for (i in 1 until pts.size) {
            val a = pts[i - 1]; val b = pts[i]
            val d = haversine(a, b)
            for (k in 1..(d / step).toInt()) {
                val f = k * step / d
                if (f < 1.0) out.add(LatLon(a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f))
            }
            out.add(b)
        }
        return out
    }

    private fun cumulative(r: List<LatLon>): List<Double> {
        val out = ArrayList<Double>(r.size); var s = 0.0; out.add(0.0)
        for (i in 1 until r.size) { s += haversine(r[i - 1], r[i]); out.add(s) }
        return out
    }

    private fun http(url: String, form: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA); c.setRequestProperty("Accept", "*/*"); c.setRequestProperty("Accept-Language", "en"); c.connectTimeout = 10_000; c.readTimeout = 40_000
        try {
            if (form != null) {
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.outputStream.use { it.write(("data=" + URLEncoder.encode(form, "UTF-8")).toByteArray()) }
            }
            if (c.responseCode !in 200..299) throw IOException("Server error ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
}