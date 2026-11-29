package com.ankiwatch.core

/**
 * Decides how the watch should show a card, from the note's type, field names and field
 * values as AnkiDroid's API reports them.
 *
 * Cloze notes (the Enhanced Cloze types and Anki's stock Cloze) are sent as their raw cloze
 * field plus the tested cloze number, and the watch lays them out itself. Rendering the
 * card template instead is what made the original app show the answers: the Enhanced Cloze
 * template keeps the raw `{{Content}}` field in a hidden span and builds the card in
 * JavaScript, which a watch cannot run.
 */
object NotePlanner {

    const val MODEL_TYPE_STANDARD = 0
    const val MODEL_TYPE_CLOZE = 1

    /** Field holding the cloze text, in order of preference. */
    private val CONTENT_FIELDS = listOf("content", "text")

    /** Fields worth showing under the answer, matched case-insensitively. */
    private val EXTRA_FIELDS = setOf(
        "note", "notes", "mnemonics", "mnemonic", "extra", "back extra", "remarks", "explanation"
    )

    private val ANY_CLOZE = Regex("""\{\{c\d+(,\d*)*::""")

    sealed class Plan {
        data class Cloze(
            val contentField: String,
            val content: String,
            /** The cloze this card tests: card ord + 1. */
            val clozeNumber: Int,
            /** (field name, HTML) pairs for the answer side, non-blank only, in model order. */
            val extras: List<Pair<String, String>>
        ) : Plan()

        /** Show the template-rendered question and answer. */
        object Text : Plan()

        /** An Image Occlusion card, drawn by the watch. */
        data class Occlusion(val card: OcclusionCard) : Plan()
    }

    /** Fields the Image Occlusion types show under the answer, besides [EXTRA_FIELDS]. */
    private val OCCLUSION_EXTRAS = setOf("back extra", "comments", "footer", "remarks", "sources", "extra 1", "extra 2")

    fun plan(modelType: Int?, fieldNames: List<String>, fieldValues: List<String>, cardOrd: Int): Plan {
        if (cardOrd < 0) return Plan.Text
        val count = minOf(fieldNames.size, fieldValues.size)
        if (count == 0) return Plan.Text
        val names = fieldNames.take(count).map { it.trim() }
        val values = fieldValues.take(count)

        occlusion(modelType, names, values, cardOrd)?.let { return it }

        val isCloze = when (modelType) {
            MODEL_TYPE_CLOZE -> true
            MODEL_TYPE_STANDARD -> false
            else -> values.any { ANY_CLOZE.containsMatchIn(it) }
        }
        if (!isCloze) return Plan.Text

        val clozeNumber = cardOrd + 1
        val lower = names.map { it.lowercase() }
        var contentIndex = -1
        for (preferred in CONTENT_FIELDS) {
            val idx = lower.indexOf(preferred)
            if (idx >= 0 && values[idx].contains("{{c")) {
                contentIndex = idx
                break
            }
        }
        if (contentIndex < 0) contentIndex = values.indexOfFirst { ClozeParser.parse(it).clozeNumbers().contains(clozeNumber) }
        if (contentIndex < 0) contentIndex = values.indexOfFirst { ANY_CLOZE.containsMatchIn(it) }
        if (contentIndex < 0) return Plan.Text
        // An Image Occlusion note without its image: its clozes are shape coordinates, which
        // mean nothing as text, so it keeps its template.
        if (values[contentIndex].contains("image-occlusion:")) return Plan.Text

        val extras = ArrayList<Pair<String, String>>()
        for (k in 0 until count) {
            if (k == contentIndex || lower[k] !in EXTRA_FIELDS) continue
            if (!HtmlSanitizer.isBlank(values[k])) extras.add(names[k] to values[k])
        }
        return Plan.Cloze(names[contentIndex], values[contentIndex], clozeNumber, extras)
    }

    /**
     * An Image Occlusion note's plan, or null when this isn't one (or its image is missing, in
     * which case the card falls back to its template).
     */
    private fun occlusion(modelType: Int?, names: List<String>, values: List<String>, cardOrd: Int): Plan.Occlusion? {
        val lower = names.map { it.lowercase() }
        fun field(name: String): String? = lower.indexOf(name).takeIf { it >= 0 }?.let { values[it] }
        fun firstImage(html: String?): String? = html?.let { MediaName.images(it).firstOrNull() }
        fun extras(skip: Set<String>): List<Pair<String, String>> = names.indices
            .filter { lower[it] !in skip && (lower[it] in EXTRA_FIELDS || lower[it] in OCCLUSION_EXTRAS) }
            .filter { !HtmlSanitizer.isBlank(values[it]) }
            .map { names[it] to values[it] }

        // Anki's own: a cloze type whose clozes are shapes.
        val shapesAt = values.indexOfFirst { it.contains("image-occlusion:") }
        if (shapesAt >= 0 && modelType != MODEL_TYPE_STANDARD) {
            val image = firstImage(field("image")) ?: values.indices.firstNotNullOfOrNull { k ->
                if (k == shapesAt) null else firstImage(values[k])
            } ?: return null
            return Plan.Occlusion(OcclusionCard(
                image = image,
                shapes = values[shapesAt],
                clozeNumber = cardOrd + 1,
                questionMask = null,
                answerMask = null,
                header = field("header").orEmpty(),
                extras = extras(setOf("header", "image", lower[shapesAt]))
            ))
        }

        // Image Occlusion Enhanced: a standard type with the masks as SVG files in fields.
        if ("question mask" in lower && "answer mask" in lower) {
            val image = firstImage(field("image")) ?: return null
            val q = firstImage(field("question mask"))?.takeIf { MediaName.isSvg(MediaName.percentDecode(it) ?: it) }
            val a = firstImage(field("answer mask"))?.takeIf { MediaName.isSvg(MediaName.percentDecode(it) ?: it) }
            if (q == null && a == null) return null
            return Plan.Occlusion(OcclusionCard(
                image = image,
                shapes = "",
                clozeNumber = 0,
                questionMask = q,
                answerMask = a,
                header = field("header").orEmpty(),
                extras = extras(setOf("header", "image", "question mask", "answer mask", "original mask", "id (hidden)", "id"))
            ))
        }
        return null
    }

    /** AnkiDroid joins field names and values with the unit separator. */
    fun splitFields(joined: String?): List<String> =
        if (joined == null) emptyList() else joined.split('\u001f')
}
