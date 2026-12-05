package de.basti.speedwarner

import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Ermittelt das Tempolimit der aktuellen Straße aus OpenStreetMap-Daten (Tag "maxspeed").
 *
 * Ablauf:
 *  1. Über die Overpass-API werden die befahrbaren Straßen in Kacheln von ca. 2,2 km geladen
 *     und 14 Tage auf dem Handy gespeichert. Antwortet ein Server nicht, kommt der nächste dran.
 *  2. Bei jedem GPS-Fix wird die nächstgelegene Straße gesucht, deren Richtung zur Fahrtrichtung passt.
 *  3. Ein neuer Wert wird erst übernommen, wenn er in 3 Fixes in Folge erkannt wurde (Entprellung).
 *
 * Ergebnis von [limitFor]:
 *  - null      → Limit unbekannt (keine Straße gefunden oder kein Limit eingetragen)
 *  - NO_LIMIT  → ausdrücklich kein Limit (z. B. Autobahn ohne Beschränkung)
 *  - sonst     → Limit in km/h
 *
 * Kartendaten: © OpenStreetMap-Mitwirkende (ODbL).
 */
class LimitProvider(private val cacheDir: File) {

    companion object {
        const val NO_LIMIT = -1

        // Reihenfolge = Rangfolge. Der Hauptserver steht hinten, weil er App-Abfragen stark begrenzt.
        private val ENDPOINTS = listOf(
            "https://overpass.private.coffee/api/interpreter",
            "https://ovp.dresel.systems/api/interpreter",
            "https://overpass-api.de/api/interpreter"
        )
        private const val USER_AGENT =
            "Tempowarner/1.1 (+https://github.com/sebastianfrankmoeller-beep/Tempowarner-)"

        private const val TILE_LAT = 0.02               // ca. 2,2 km
        private const val TILE_LON = 0.035              // ca. 2,3 km in Norddeutschland
        private const val TILE_MARGIN = 0.003           // Überlappung, damit am Rand nichts fehlt
        private const val LOOKAHEAD_M = 800.0
        private const val MEMORY_TILES = 6
        private const val CACHE_FRESH_MS = 14 * 24 * 3600 * 1000L
        private const val CACHE_DELETE_MS = 60 * 24 * 3600 * 1000L
        private const val BACKOFF_MS = 30_000L
        private const val BLOCKED_MS = 10 * 60 * 1000L  // Pause für einen Server nach 406/429

        private const val MAX_MATCH_DISTANCE_M = 30.0
        private const val MIN_HEADING_SPEED_KMH = 8f
        private const val MAX_HEADING_DIFF_DEG = 50.0
        private const val CONFIRM_FIXES = 3

        private val RE_NUMBER = Regex("^\\d{1,3}$")
        private val RE_MPH = Regex("^(\\d{1,3}) ?mph$")
    }

    private class Way(
        val maxspeed: Int?,
        val forward: Int?,
        val backward: Int?,
        val lat: DoubleArray,
        val lon: DoubleArray
    )

    private data class Tile(val y: Int, val x: Int)

    /** Geladene Kacheln; wird bei jeder Änderung komplett ersetzt. */
    @Volatile private var tiles: Map<Tile, List<Way>> = emptyMap()
    @Volatile private var backoffUntil = 0L
    @Volatile private var loadError: String? = null
    private val blockedUntil = LongArray(ENDPOINTS.size)   // nur im Lade-Thread benutzt

    /** Grund, warum gerade kein Limit vorliegt (für die Benachrichtigung). */
    @Volatile var reason: String = "Lade Straßendaten …"
        private set

    private val fetching = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor()

    private var shown: Int? = null
    private var pending: Int? = null
    private var pendingCount = 0

    fun close() {
        executor.shutdownNow()
    }

    // ------------------------------------------------------------ Abruf

    private fun tileOf(lat: Double, lon: Double) =
        Tile(floor(lat / TILE_LAT).toInt(), floor(lon / TILE_LON).toInt())

    /** Lädt die Kachel an der Position und, in Fahrtrichtung, die nächste im Voraus. */
    fun fetchIfNeeded(lat: Double, lon: Double, bearing: Float?) {
        if (fetching.get() || SystemClock.elapsedRealtime() < backoffUntil) return

        val loaded = tiles
        var wanted: Tile? = tileOf(lat, lon).takeIf { it !in loaded }
        if (wanted == null && bearing != null) {
            val rad = Math.toRadians(bearing.toDouble())
            val aheadLat = lat + LOOKAHEAD_M * cos(rad) / 110_540.0
            val aheadLon = lon + LOOKAHEAD_M * sin(rad) / (111_320.0 * cos(Math.toRadians(lat)))
            wanted = tileOf(aheadLat, aheadLon).takeIf { it !in loaded }
        }
        val tile = wanted ?: return
        if (!fetching.compareAndSet(false, true)) return

        try {
            executor.execute {
                try {
                    val parsed = load(tile)
                    val next = LinkedHashMap(tiles)
                    next[tile] = parsed
                    while (next.size > MEMORY_TILES) next.remove(next.keys.first())
                    tiles = next
                    loadError = null
                } catch (e: Exception) {
                    loadError = e.message ?: "Kartenserver nicht erreichbar"
                    backoffUntil = SystemClock.elapsedRealtime() + BACKOFF_MS
                } finally {
                    fetching.set(false)
                }
            }
        } catch (_: Exception) {
            fetching.set(false)
        }
    }

    /** Erst der Speicher auf dem Handy, dann die Server; zur Not auch veraltete Daten. */
    private fun load(tile: Tile): List<Way> {
        val file = File(cacheDir, "${tile.y}_${tile.x}.json")
        val cached = if (file.isFile) {
            try {
                parse(file.readText())
            } catch (_: Exception) {
                file.delete()
                null
            }
        } else {
            null
        }
        if (cached != null && System.currentTimeMillis() - file.lastModified() < CACHE_FRESH_MS) return cached

        return try {
            val (body, parsed) = download(tile)
            store(file, body)
            parsed
        } catch (e: Exception) {
            cached ?: throw e
        }
    }

    private fun store(file: File, body: String) {
        try {
            cacheDir.mkdirs()
            val limit = System.currentTimeMillis() - CACHE_DELETE_MS
            cacheDir.listFiles()?.forEach { if (it.lastModified() < limit) it.delete() }
            file.writeText(body)
        } catch (_: Exception) {
            // Speichern ist nur eine Zugabe
        }
    }

    private fun download(tile: Tile): Pair<String, List<Way>> {
        val south = tile.y * TILE_LAT - TILE_MARGIN
        val north = (tile.y + 1) * TILE_LAT + TILE_MARGIN
        val west = tile.x * TILE_LON - TILE_MARGIN
        val east = (tile.x + 1) * TILE_LON + TILE_MARGIN
        val query = "[out:json][timeout:20];" +
            "way[\"highway\"~\"^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|" +
            "living_street|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link)\$\"]" +
            "($south,$west,$north,$east);" +
            "out tags geom qt;"

        var error = "Kartenserver pausiert"
        for ((i, endpoint) in ENDPOINTS.withIndex()) {
            if (SystemClock.elapsedRealtime() < blockedUntil[i]) continue
            var conn: HttpURLConnection? = null
            try {
                conn = URL(endpoint).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 8_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.outputStream.use {
                    it.write(("data=" + URLEncoder.encode(query, "UTF-8")).toByteArray())
                }
                val code = conn.responseCode
                if (code != 200) {
                    if (code == 406 || code == 429) blockedUntil[i] = SystemClock.elapsedRealtime() + BLOCKED_MS
                    error = "Kartenserver-Fehler $code"
                    continue
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                return body to parse(body)
            } catch (_: UnknownHostException) {
                error = "Kein Internet"
            } catch (_: SocketTimeoutException) {
                error = "Kartenserver antwortet nicht"
            } catch (_: Exception) {
                error = "Kartenserver nicht erreichbar"
            } finally {
                conn?.disconnect()
            }
        }
        throw IllegalStateException(error)
    }

    private fun parse(body: String): List<Way> {
        val json = JSONObject(body)
        // Overpass meldet Zeitüberschreitungen mit HTTP 200 und einem "remark"
        if (json.optString("remark", "").contains("error", ignoreCase = true)) {
            throw IllegalStateException("Overpass-Fehler")
        }
        val elements = json.getJSONArray("elements")
        val out = ArrayList<Way>(elements.length())
        for (i in 0 until elements.length()) {
            val el = elements.getJSONObject(i)
            val geom = el.optJSONArray("geometry") ?: continue
            if (geom.length() < 2) continue
            val tags = el.optJSONObject("tags") ?: JSONObject()
            val lat = DoubleArray(geom.length())
            val lon = DoubleArray(geom.length())
            for (j in 0 until geom.length()) {
                val p = geom.getJSONObject(j)
                lat[j] = p.getDouble("lat")
                lon[j] = p.getDouble("lon")
            }
            out.add(
                Way(
                    parseSpeed(tags.optString("maxspeed", "")) ?: impliedSpeed(tags),
                    parseSpeed(tags.optString("maxspeed:forward", "")),
                    parseSpeed(tags.optString("maxspeed:backward", "")),
                    lat,
                    lon
                )
            )
        }
        return out
    }

    /** Wandelt einen OSM-maxspeed-Wert in km/h um. null = nicht auswertbar. */
    private fun parseSpeed(raw: String?): Int? {
        val v = raw?.trim()?.lowercase() ?: return null
        if (v.isEmpty()) return null
        val mph = RE_MPH.matchEntire(v)
        if (mph != null) return (mph.groupValues[1].toInt() * 1.609).roundToInt()
        return when {
            v == "none" || v == "de:motorway" -> NO_LIMIT
            v == "de:urban" -> 50
            v == "de:rural" -> 100
            v == "walk" || v == "de:walk" || v == "de:living_street" -> 7
            v == "de:bicycle_road" -> 30
            RE_NUMBER.matchEntire(v) != null -> v.toInt()
            else -> null // z. B. "signals" oder zeitabhängige Angaben
        }
    }

    /** Limit aus Zonen-Angaben, wenn "maxspeed" selbst fehlt (z. B. Tempo-30-Zone). */
    private fun impliedSpeed(tags: JSONObject): Int? {
        for (key in listOf("zone:maxspeed", "maxspeed:type", "source:maxspeed", "zone:traffic")) {
            val v = tags.optString(key, "").trim().lowercase()
            if (!v.startsWith("de:")) continue
            val zone = v.removePrefix("de:").removePrefix("zone:").removePrefix("zone")
            val number = zone.toIntOrNull()
            if (number != null && number in 5..130) return number
            if (key != "zone:traffic") parseSpeed(v)?.let { return it }
        }
        return if (tags.optString("highway", "") == "living_street") 7 else null
    }

    // ------------------------------------------------------ Zuordnung

    /**
     * Gibt das Limit der Straße an der aktuellen Position zurück (siehe Klassenbeschreibung).
     * [bearing] ist die Fahrtrichtung in Grad (oder null), wird erst ab ca. 8 km/h verwendet.
     */
    fun limitFor(lat: Double, lon: Double, bearing: Float?, speedKmh: Float): Int? {
        val heading = if (bearing != null && speedKmh >= MIN_HEADING_SPEED_KMH) bearing.toDouble() else null
        val raw = match(lat, lon, heading)

        // Entprellung: neuer Wert erst nach CONFIRM_FIXES gleichen Ergebnissen übernehmen
        if (raw == shown) {
            pendingCount = 0
        } else {
            if (raw == pending) pendingCount++ else {
                pending = raw
                pendingCount = 1
            }
            if (pendingCount >= CONFIRM_FIXES) {
                shown = raw
                pendingCount = 0
            }
        }
        return shown
    }

    private fun match(lat0: Double, lon0: Double, heading: Double?): Int? {
        val loaded = tiles
        if (tileOf(lat0, lon0) !in loaded) {
            reason = loadError ?: "Lade Straßendaten …"
        }
        val list = loaded.values.flatten()
        if (list.isEmpty()) return null

        val mx = 111_320.0 * cos(Math.toRadians(lat0))
        val my = 110_540.0

        var bestScore = Double.MAX_VALUE
        var best: Way? = null
        var bestForward = true

        for (w in list) {
            for (i in 0 until w.lat.size - 1) {
                val ax = (w.lon[i] - lon0) * mx
                val ay = (w.lat[i] - lat0) * my
                val bx = (w.lon[i + 1] - lon0) * mx
                val by = (w.lat[i + 1] - lat0) * my
                val dx = bx - ax
                val dy = by - ay
                val len2 = dx * dx + dy * dy
                if (len2 < 1e-6) continue

                // Abstand des Punktes (0,0) zur Strecke A-B
                val t = (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
                val dist = hypot(ax + t * dx, ay + t * dy)
                if (dist > MAX_MATCH_DISTANCE_M) continue

                var score = dist
                var forward = true
                if (heading != null) {
                    val segBearing = (Math.toDegrees(atan2(dx, dy)) + 360.0) % 360.0
                    val diff = angleDiff(heading, segBearing)       // 0..180
                    val undirected = min(diff, 180.0 - diff)         // Straße darf in beide Richtungen verlaufen
                    if (undirected > MAX_HEADING_DIFF_DEG) continue
                    score += undirected * 0.3
                    forward = diff < 90.0
                }
                if (score < bestScore) {
                    bestScore = score
                    best = w
                    bestForward = forward
                }
            }
        }

        val way = best
        if (way == null) {
            if (tileOf(lat0, lon0) in loaded) reason = "Keine Straße gefunden"
            return null
        }
        val directional = if (heading != null) {
            if (bestForward) way.forward else way.backward
        } else {
            null
        }
        val result = directional ?: way.maxspeed
        if (result == null) reason = "Kein Limit in den Kartendaten"
        return result
    }

    private fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return if (d > 180.0) 360.0 - d else d
    }
}
