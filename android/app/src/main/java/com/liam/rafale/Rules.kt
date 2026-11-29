package com.liam.rafale

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// Logique pure (testée en JVM) : planificateur, ajout en masse, règles par site, sommes de contrôle.

// MARK: planificateur

/** Plage horaire [start, end) en minutes depuis minuit, avec sa limite de vitesse (0 = aucune). end < start : passe minuit ; end == start : toute la journée. */
data class Slot(val start: Int, val end: Int, val limitKBs: Int) {
    fun contains(m: Int) = when {
        start == end -> true
        start < end -> m in start until end
        else -> m >= start || m < end
    }
    fun toJson(): JSONObject = JSONObject().put("s", start).put("e", end).put("l", limitKBs)
    companion object { fun from(o: JSONObject) = Slot(o.optInt("s"), o.optInt("e"), o.optInt("l")) }
}

fun slotAt(slots: List<Slot>, minute: Int) = slots.firstOrNull { it.contains(minute) }

/** Limite effective : celle de la plage en cours, sinon la limite globale. */
fun limitAt(s: Settings, minute: Int) = slotAt(s.slots, minute)?.limitKBs ?: s.speedLimitKBs

/** « Ne démarrer la file qu'en heures creuses » : vrai dans une plage (ou si l'option est inactive / sans plage). */
fun mayStart(s: Settings, minute: Int) = !s.offPeakOnly || s.slots.isEmpty() || slotAt(s.slots, minute) != null

fun minuteNow() = java.time.LocalTime.now().let { it.hour * 60 + it.minute }

fun hhmm(m: Int) = "%02d:%02d".format(m / 60 % 24, m % 60)

// MARK: ajout en masse

const val BULK_MAX = 10_000
private val RANGE = Regex("""\[(\d+)-(\d+)]|\[([a-z])-([a-z])]|\[([A-Z])-([A-Z])]""")

/**
 * Liens collés, un par ligne ; motifs `[001-200]` (zéros de tête conservés) et `[a-z]` développés, plusieurs par lien possibles.
 * Doublons retirés. null si le total dépasse [max].
 */
fun expandLinks(text: String, max: Int = BULK_MAX): List<String>? {
    val out = LinkedHashSet<String>()
    for (line in text.lines().map { it.trim() }) {
        if (!line.startsWith("http://") && !line.startsWith("https://")) continue
        if (!expand(line, out, max)) return null
    }
    return out.toList()
}

private fun expand(s: String, out: MutableSet<String>, max: Int): Boolean {
    val m = RANGE.find(s) ?: run { out += s; return out.size <= max }
    val g = m.groupValues
    val values: List<String> = if (g[1].isNotEmpty()) {
        val a = g[1].toLongOrNull(); val b = g[2].toLongOrNull()
        if (a == null || b == null) { out += s; return out.size <= max }
        if (Math.abs(b - a) >= max) return false
        val width = if (g[1].length > 1 && g[1].startsWith('0')) g[1].length else 0
        (if (a <= b) (a..b) else (a downTo b)).map { it.toString().padStart(width, '0') }
    } else {
        val (a, b) = if (g[3].isNotEmpty()) g[3][0] to g[4][0] else g[5][0] to g[6][0]
        (if (a <= b) (a..b) else (a downTo b)).map { it.toString() }
    }
    for (v in values) if (!expand(s.replaceRange(m.range, v), out, max)) return false
    return true
}

// MARK: règles par site

/**
 * Règle de capture : [domain] (sous-domaines compris), [filter] ("" = tout, "torrent", ou Category.name),
 * destination ([dest] = id de stockage + [folder] distant, sinon [dir] local, sinon dossier par défaut), [auto] = sans fenêtre.
 */
data class SiteRule(val domain: String, val filter: String = "", val dest: String? = null, val dir: String? = null,
                    val folder: String? = null, val auto: Boolean = false) {
    fun toJson(): JSONObject = JSONObject().put("domain", domain).put("filter", filter).put("dest", dest)
        .put("dir", dir).put("folder", folder).put("auto", auto)
    companion object {
        fun from(o: JSONObject) = SiteRule(o.optString("domain"), o.optString("filter"),
            o.optString("dest").ifEmpty { null }, o.optString("dir").ifEmpty { null },
            if (o.has("folder") && !o.isNull("folder")) o.getString("folder") else null, o.optBoolean("auto"))
    }

    fun matches(url: String, name: String, referrer: String?): Boolean {
        if (!hostMatches(hostOf(url), domain) && !hostMatches(hostOf(referrer), domain)) return false
        return when (filter) {
            "" -> true
            "torrent" -> url.startsWith("magnet:") || url.substringBefore('?').endsWith(".torrent", true) || name.endsWith(".torrent", true)
            else -> Category.of(name).name == filter
        }
    }
}

fun hostOf(url: String?): String? =
    url?.let { runCatching { java.net.URI(it.trim()).host }.getOrNull() }?.lowercase()?.trimEnd('.')

/** Domaine saisi (« c411.org », « *.c411.org », « https://www.c411.org/x ») → « c411.org ». */
fun cleanDomain(raw: String): String {
    val t = raw.trim().lowercase()
    val h = if ("://" in t) hostOf(t) ?: "" else t.substringBefore('/')
    return h.removePrefix("*.").removePrefix(".").removePrefix("www.").trimEnd('.')
}

/** [host] est [domain] ou un de ses sous-domaines (« evilc411.org » ne correspond pas à « c411.org »). */
fun hostMatches(host: String?, domain: String): Boolean {
    val d = cleanDomain(domain)
    if (host == null || d.isEmpty()) return false
    return host == d || host.endsWith(".$d")
}

/** Première règle qui correspond. */
fun ruleFor(rules: List<SiteRule>, url: String, name: String, referrer: String?) =
    rules.firstOrNull { it.matches(url, name, referrer) }

fun <T> List<T>.jsonArray(f: (T) -> JSONObject) = JSONArray().also { a -> forEach { a.put(f(it)) } }
fun <T> JSONArray?.objects(f: (JSONObject) -> T): List<T> = if (this == null) emptyList() else (0 until length()).map { f(getJSONObject(it)) }

// MARK: sommes de contrôle

/** Somme collée (« abc… », « abc…  fichier.iso », « SHA256 (f) = abc… ») → (algorithme deviné par la longueur, hex minuscule). */
fun parseSum(input: String): Pair<String, String>? {
    for (m in Regex("\\b[0-9a-fA-F]+\\b").findAll(input)) {
        val algo = when (m.value.length) { 32 -> "MD5"; 40 -> "SHA-1"; 64 -> "SHA-256"; 128 -> "SHA-512"; else -> null }
        if (algo != null) return algo to m.value.lowercase()
    }
    return null
}

/** Empreinte hex d'un fichier ; [progress] reçoit les octets lus. À appeler hors du thread UI. */
fun digest(f: File, algo: String = "SHA-256", progress: (Long) -> Unit = {}): String {
    val md = MessageDigest.getInstance(algo)
    var read = 0L
    f.inputStream().use { inp ->
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = inp.read(buf); if (n < 0) break
            md.update(buf, 0, n); read += n; progress(read)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
