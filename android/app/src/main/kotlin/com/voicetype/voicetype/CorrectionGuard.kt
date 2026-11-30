package com.voicetype.voicetype

internal object CorrectionGuard {
    private val numbers = Regex("""\p{Nd}+(?:[.,:/-]\p{Nd}+)*""")
    private val addresses = Regex("""https?://\S+|[\w.+-]+@[\w.-]+\.[\w]+""")

    private val technicalTerms = Regex("""\b(?:[A-Z]{2,}[0-9]*|[A-Z]{2,}[a-z]+[A-Z][A-Za-z0-9]*|[A-Z][a-z]+[A-Z][A-Za-z0-9]*)\b""")

    fun accepts(original: String, corrected: String): Boolean {
        if (corrected.isBlank() || corrected.length < original.length / 2 ||
            corrected.length > original.length * 2 + 12) return false
        if (corrected.startsWith("```") || corrected.contains("<|im_") ||
            corrected.startsWith("Corrected text:", ignoreCase = true)) return false
        for (pattern in listOf(numbers, addresses)) {
            if (pattern.findAll(original).map { it.value }.toList() !=
                pattern.findAll(corrected).map { it.value }.toList()) return false
        }
        val correctedWords = Regex("""[\p{L}\p{Nd}]+""").findAll(corrected).map { it.value }.toSet()
        if (!technicalTerms.findAll(original).all { it.value in correctedWords }) return false
        return editDistance(original.lowercase(), corrected.lowercase()) <= maxOf(6, original.length * 45 / 100)
    }

    private fun editDistance(original: String, corrected: String): Int {
        var previous = IntArray(corrected.length + 1) { it }
        var current = IntArray(corrected.length + 1)
        for (i in original.indices) {
            current[0] = i + 1
            for (j in corrected.indices) {
                val substitution = previous[j] + if (original[i] == corrected[j]) 0 else 1
                current[j + 1] = minOf(substitution, previous[j + 1] + 1, current[j] + 1)
            }
            val row = previous
            previous = current
            current = row
        }
        return previous[corrected.length]
    }
}
