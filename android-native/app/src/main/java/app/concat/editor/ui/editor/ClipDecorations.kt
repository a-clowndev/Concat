// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

/** Conservative bilingual cues, based exclusively on real ASR word/segment times. */
private val cueGroups = listOf(
    Triple("💡", "idea", Regex("\\b(ide|tips|solusi|idea|solution|advice|learn|belajar)\\b", RegexOption.IGNORE_CASE)),
    Triple("⚠", "warning", Regex("\\b(jangan|bahaya|risiko|salah|warning|danger|mistake|risk)\\b", RegexOption.IGNORE_CASE)),
    Triple("★", "success", Regex("\\b(sukses|berhasil|menang|success|win|achievement|juara)\\b", RegexOption.IGNORE_CASE)),
    Triple("?", "question", Regex("\\b(kenapa|mengapa|bagaimana|gimana|why|how|what|rahasia|secret)\\b", RegexOption.IGNORE_CASE)),
    Triple("💰", "money", Regex("\\b(uang|harga|bisnis|gratis|money|business|price|free|investasi)\\b", RegexOption.IGNORE_CASE)),
    Triple("⚡", "energy", Regex("\\b(cepat|energi|power|fast|energy|penting|important|wajib|harus|ternyata)\\b", RegexOption.IGNORE_CASE)),
)
private val topicCues = listOf(
    Triple("☕", "coffee", "kopi|teh|espresso|cafe|coffee"),
    Triple("🍽️", "food", "makan|nasi|masak|dapur|food|meal|restaurant|cooking"),
    Triple("❤️", "family", "keluarga|anak|ibu|ayah|cinta|family|love|mother|father"),
    Triple("📚", "education", "sekolah|kuliah|guru|buku|teacher|school|book|university"),
    Triple("🏥", "health", "dokter|obat|rumah sakit|sehat|health|doctor|medicine|hospital"),
    Triple("💻", "technology", "komputer|laptop|internet|programming|software|computer"),
    Triple("🌍", "travel", "liburan|wisata|pantai|gunung|travel|mountain|beach"),
    Triple("🚗", "vehicle", "mobil|motor|pesawat|kereta|car|train|airplane"),
    Triple("🌧️", "weather", "hujan|cuaca|badai|rain|weather|storm"),
    Triple("🏃", "sport", "olahraga|lari|bola|fitness|sport|running"),
    Triple("🎵", "music", "musik|lagu|gitar|music|song|guitar"),
    Triple("🌱", "nature", "hutan|pohon|laut|alam|forest|tree|ocean|nature"),
    Triple("🤝", "work", "kerja|tim|kantor|team|office|meeting"),
    Triple("🎉", "celebration", "ulang tahun|pesta|perayaan|birthday|party")
).map { (emoji, label, words) -> Triple(emoji, label, Regex("\\b($words)\\b", RegexOption.IGNORE_CASE)) }
internal fun isClipKeyword(text: String) = cueGroups.any { it.third.containsMatchIn(text) }
internal data class ClipCue(val at: Double, val end: Double, val emoji: String, val keyword: String, val hook: Boolean = true)
internal fun clipCues(lines: List<SpeechLine>, duration: Double): List<ClipCue> {
    val candidates = lines.flatMap { line ->
        if (line.words.isEmpty()) listOf(TimedSpeechWord(line.start, line.end, line.text)) else line.words
    }.sortedBy { it.start }
    val result = mutableListOf<ClipCue>()
    for (word in candidates) {
        val hookGroup = cueGroups.firstOrNull { it.third.containsMatchIn(word.text) }
        val group = hookGroup ?: topicCues.firstOrNull { it.third.containsMatchIn(word.text) } ?: continue
        if (word.start < 0 || word.end > duration || word.end <= word.start ||
            (result.lastOrNull()?.let { word.start - it.at < 3.0 } == true)) continue
        val end = minOf(duration, word.start + 1.5)
        if (end - word.start >= 0.25) result += ClipCue(word.start, end, group.first, group.second, hookGroup != null)
        if (result.size >= 10) break
    }
    return result
}
// Names and approved stock tags are useful even for domain-specific dialogue.
private val commonWords = setOf("yang", "dan", "ini", "itu", "dengan", "untuk", "dari", "kita", "saya", "kamu", "juga",
    "akan", "tidak", "bisa", "karena", "the", "this", "that", "from", "with", "your", "have", "what", "there", "about")
private fun meaningfulTokens(text: String): Set<String> = Regex("[\\p{L}\\p{N}]{3,}")
    .findAll(text.lowercase()).map { it.value }.filter { it !in commonWords && it.any(Char::isLetter) }.toSet()

internal fun suggestedStockQueries(lines: List<SpeechLine>): List<String> {
    return lines.flatMap { meaningfulTokens(it.text) }.groupingBy { it }.eachCount().entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key.length }.thenBy { it.key })
        .take(5).map { it.key }
}

internal data class BrollSlot(val at: Double, val duration: Double, val asset: String)
internal fun planBroll(assets: List<String>, duration: Double, cues: List<ClipCue>, automatic: Boolean, offset: Int, speech: List<SpeechLine> = emptyList(), labels: Map<String, String> = emptyMap()): List<BrollSlot> {
    if (assets.isEmpty() || duration < 2.0) return emptyList()
    val assetTokens = assets.associateWith { meaningfulTokens(it.substringAfterLast('/') + " " + labels[it].orEmpty()) }
    val matching = speech.filter { line -> assetTokens.values.any { tokens -> tokens.intersect(meaningfulTokens(line.text)).isNotEmpty() } }
    val starts = if (automatic) (cues.map { it.at } + matching.map { it.start } + generateSequence(duration * .25) { it + 7.0 }.take(8).toList()).sorted()
        else listOf(duration * .25)
    val result = mutableListOf<BrollSlot>()
    for (start in starts) {
        if (start < 0.5 || start + 1.0 > duration ||
            result.lastOrNull()?.let { start < it.at + it.duration + 2.0 } == true) continue
        val keyword = cues.firstOrNull { kotlin.math.abs(it.at - start) < .05 }?.keyword
        val spoken = meaningfulTokens(speech.filter { it.start < start + 2.5 && it.end > start - 1 }.joinToString(" ") { it.text } + " " + keyword.orEmpty())
        val ranked = assets.map { it to assetTokens.getValue(it).intersect(spoken).size }.maxByOrNull { it.second }
        val asset = ranked?.takeIf { it.second > 0 }?.first ?: assets[(offset + result.size) % assets.size]
        result += BrollSlot(start, minOf(2.5, duration - start), asset)
        if (result.size >= 8) break
    }
    return result
}
internal fun hookZoomAt(seconds: Double, duration: Double, cues: List<ClipCue>, gentle: Boolean, hooks: Boolean): Double {
    val base = if (gentle) 1.0 + .08 * (seconds / duration).coerceIn(0.0, 1.0) else 1.0
    if (!hooks) return base
    val pulse = (listOf(0.0) + cues.filter { it.hook }.map { it.at }).maxOf { at ->
        val delta = seconds - at
        when { delta < 0 -> 0.0; delta < .25 -> delta / .25; delta < .8 -> 1.0; delta < 1.4 -> (1.4 - delta) / .6; else -> 0.0 }
    }
    return base * (1 + .10 * pulse)
}

/** Only generic dictionary terms are sent to the stock service (not transcript text,
 * people, identifiers, or names). A bounded slot planner leaves the opening and end clear. */
private val stockVocabulary = mapOf(
    "coffee" to "kopi espresso coffee", "tea" to "teh tea", "cooking" to "masak memasak dapur cooking kitchen",
    "food" to "makanan makan nasi food rice", "bread" to "roti bread", "fruit" to "buah fruit", "vegetables" to "sayur vegetables",
    "mountains" to "gunung mountain mountains", "forest" to "hutan pohon forest tree trees", "ocean" to "laut ocean sea",
    "beach" to "pantai beach", "river" to "sungai river", "rain" to "hujan rain", "clouds" to "awan cloud clouds",
    "sunrise" to "matahari sunrise sunset", "flowers" to "bunga flower flowers", "farming" to "sawah petani farming farm",
    "cat" to "kucing cat cats", "dog" to "anjing dog dogs", "bird" to "burung bird birds", "fish" to "ikan fish",
    "city" to "kota city", "village" to "desa village", "building" to "gedung bangunan building", "house" to "rumah house home",
    "road" to "jalan road street", "bridge" to "jembatan bridge", "construction" to "konstruksi bangun construction",
    "car" to "mobil car cars", "motorcycle" to "motor sepeda motorbike motorcycle", "train" to "kereta train", "airplane" to "pesawat airplane",
    "airport" to "bandara airport", "ship" to "kapal ship", "traffic" to "macet lalu-lintas traffic",
    "family" to "keluarga family", "children" to "anak children", "school" to "sekolah school", "books" to "buku book books",
    "university" to "kuliah kampus university", "classroom" to "kelas classroom", "reading" to "membaca reading",
    "office" to "kantor office", "meeting" to "rapat meeting", "business" to "bisnis business", "market" to "pasar market",
    "factory" to "pabrik factory", "warehouse" to "gudang warehouse", "money" to "uang rupiah money cash",
    "computer" to "komputer computer laptop", "phone" to "ponsel smartphone phone", "network" to "internet jaringan network",
    "coding" to "pemrograman programming coding software", "robot" to "robot robotics", "server" to "server datacenter",
    "doctor" to "dokter doctor", "hospital" to "rumahsakit hospital", "medicine" to "obat medicine",
    "exercise" to "olahraga fitness exercise", "running" to "lari running", "football" to "sepakbola football soccer",
    "music" to "musik lagu music song", "guitar" to "gitar guitar", "camera" to "kamera camera", "photography" to "foto photography",
    "travel" to "wisata liburan travel", "hotel" to "hotel", "shopping" to "belanja shopping", "restaurant" to "restoran restaurant",
    "electricity" to "listrik electricity", "water" to "air water", "wind turbines" to "angin turbin wind",
    "space" to "angkasa planet space planets", "earth" to "bumi earth", "satellite" to "satelit satellite"
).flatMap { (query, aliases) -> aliases.split(" ").map { it to query } }.toMap()

internal data class StockSearchSlot(val at: Double, val duration: Double, val query: String)
internal fun stockSearchSlots(lines: List<SpeechLine>, duration: Double): List<StockSearchSlot> {
    if (!duration.isFinite() || duration < 8.0) return emptyList()
    val used = mutableSetOf<String>()
    val result = mutableListOf<StockSearchSlot>()
    val words = lines.flatMap { line ->
        line.words.ifEmpty { listOf(TimedSpeechWord(line.start, line.end, line.text)) }
    }.sortedBy { it.start }
    for (word in words) {
        if (!word.start.isFinite() || word.start < 4.0 || word.end <= word.start ||
            word.start + 2.4 + 1.5 > duration || result.lastOrNull()?.let { word.start - it.at < 7.0 } == true) continue
        val query = meaningfulTokens(word.text).firstNotNullOfOrNull { stockVocabulary[it]?.takeUnless(used::contains) }
            ?: continue
        result += StockSearchSlot(word.start, 2.4, query)
        used += query
        if (result.size == 6) break
    }
    return result
}

/** Original Concat opening-title treatments: a single render/preview contract. */
internal data class OpeningTitleTreatment(
    val font: String, val weight: Double, val textColor: String, val plate: String?,
    val uppercase: Boolean, val enter: String, val stroke: Double,
)
internal fun openingTitleTreatment(style: String): OpeningTitleTreatment = when (style) {
    "concat.citrus", "concat.box" -> OpeningTitleTreatment("Hanken Grotesk", 850.0, "#181F10", "#D9F760", true, "slide", 0.0)
    "concat.electric", "concat.flash" -> OpeningTitleTreatment("Hanken Grotesk", 900.0, "#FFB3E4", "#241544", true, "pop", .004)
    "concat.editorial" -> OpeningTitleTreatment("Noto Serif", 650.0, "#FFF0D7", "#392B22", false, "rise", 0.0)
    "concat.paper" -> OpeningTitleTreatment("Hanken Grotesk", 800.0, "#382813", "#FFF0CE", true, "paper", 0.0)
    "concat.pop" -> OpeningTitleTreatment("Hanken Grotesk", 900.0, "#FFF1A8", "#18221B", true, "pop", .003)
    "concat.highlight", "concat.karaoke" -> OpeningTitleTreatment("Hanken Grotesk", 800.0, "#FFE29A", "#242019", false, "rise", .002)
    else -> OpeningTitleTreatment("Hanken Grotesk", 700.0, "#FFFFFF", "#202124", false, "fade", .003)
}
internal data class DecorationKey(val property: String, val time: Double, val value: Double)
internal fun openingTitleKeys(treatment: OpeningTitleTreatment, duration: Double): List<DecorationKey> {
    if (duration <= 0.0 || !duration.isFinite()) return emptyList()
    val settle = minOf(.32 / duration, .45)
    val enter = minOf(.18 / duration, settle * .65)
    val out = maxOf(settle, 1.0 - minOf(.2 / duration, .25))
    val list = mutableListOf(
        DecorationKey("opacity", 0.0, 0.0), DecorationKey("opacity", enter, 1.0),
        DecorationKey("opacity", out, 1.0), DecorationKey("opacity", 1.0, 0.0))
    when (treatment.enter) {
        "pop" -> list += listOf(DecorationKey("scale", 0.0, .73), DecorationKey("scale", enter, 1.07), DecorationKey("scale", settle, 1.0))
        "slide" -> list += listOf(DecorationKey("offsetX", 0.0, -.44), DecorationKey("offsetX", settle, 0.0))
        "rise" -> list += listOf(DecorationKey("offsetY", 0.0, -.18), DecorationKey("offsetY", settle, -.25))
        "paper" -> list += listOf(DecorationKey("scale", 0.0, .9), DecorationKey("scale", settle, 1.0),
            DecorationKey("rotation", 0.0, -4.0), DecorationKey("rotation", settle, 0.0))
    }
    return list
}
