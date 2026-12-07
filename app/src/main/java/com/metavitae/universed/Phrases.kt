package com.metavitae.universed

import android.content.Context

/** One known phrase from assets/phrases.tsv (Universed - Phrase bank v1, approved by the founder Dec 6 2026). */
class Phrase(val id: String, val lang: String, val type: String, val theme: String, val text: String) {
    val letters get() = text.count { it.isLetter() }
    /** short = up to 12 letters, medium = 13-22, long = 23 or more */
    val length get() = when { letters <= 12 -> 0; letters <= 22 -> 1; else -> 2 }
}

object Phrases {
    fun load(c: Context): List<Phrase> = c.assets.open("phrases.tsv").bufferedReader().readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line -> val f = line.split('\t'); if (f.size < 5) null else Phrase(f[0], f[1], f[2], f[3], f[4]) }

    /** three to choose from: one short, one medium, one long, none used yet this game */
    fun offer(all: List<Phrase>, lang: String, used: Set<String>): List<Phrase> {
        val pool = all.filter { it.lang == lang && it.id !in used }.ifEmpty { all.filter { it.lang == lang } }
        return (0..2).mapNotNull { len -> pool.filter { it.length == len }.randomOrNull() }
    }

    /** a guess matches when the letters match: case, accents, spaces and commas do not count */
    fun same(a: String, b: String): Boolean = simple(a) == simple(b) && simple(a).isNotEmpty()
    private fun simple(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .filter { it.isLetter() }   // accents split off by NFD are marks, not letters, so they drop out
}

/** The fonts (assets/fonts, SIL Open Font License): a different one for every phrase, never the same twice in a row. */
object Fonts {
    val EASY = listOf("LilitaOne-Regular.ttf", "TitanOne-Regular.ttf", "Chango-Regular.ttf", "RammettoOne-Regular.ttf", "Bungee-Regular.ttf", "AlfaSlabOne-Regular.ttf")
    val MEDIUM = listOf("Righteous-Regular.ttf", "Lobster-Regular.ttf", "AbrilFatface-Regular.ttf", "Pacifico-Regular.ttf", "FascinateInline-Regular.ttf", "Frijole-Regular.ttf")
    val HARD = listOf("Monoton-Regular.ttf", "BungeeHairline-Regular.ttf", "Codystar-Regular.ttf", "LondrinaOutline-Regular.ttf", "RubikGlitch-Regular.ttf")
    /** level 0 Easy = easy fonts; 1 Medium = easy + medium; 2 Hard = medium + hard */
    fun pick(level: Int, last: String): String {
        val pool = when (level) { 0 -> EASY; 1 -> EASY + MEDIUM; else -> MEDIUM + HARD }
        return pool.filter { it != last }.random()
    }
}
