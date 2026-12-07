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

/**
 * The fonts (assets/fonts, SIL Open Font License): a different LOOK for every phrase.
 * Founder Dec 6 (first play): "I didn't see different fonts for each round": three heavy round fonts in a row (Rammetto One,
 * Chango, Titan One) looked the same. Now each round takes a font from a different look than the last round.
 */
object Fonts {
    /** looks: round, block, slab, script, serif, decorative, lines, broken */
    private val LOOK = mapOf(
        "LilitaOne-Regular.ttf" to "round", "TitanOne-Regular.ttf" to "round", "Chango-Regular.ttf" to "round", "RammettoOne-Regular.ttf" to "round",
        "Bungee-Regular.ttf" to "block", "AlfaSlabOne-Regular.ttf" to "slab", "Righteous-Regular.ttf" to "block",
        "Lobster-Regular.ttf" to "script", "Pacifico-Regular.ttf" to "script", "AbrilFatface-Regular.ttf" to "serif",
        "FascinateInline-Regular.ttf" to "decorative", "Frijole-Regular.ttf" to "decorative",
        "Monoton-Regular.ttf" to "lines", "BungeeHairline-Regular.ttf" to "lines", "Codystar-Regular.ttf" to "broken",
        "LondrinaOutline-Regular.ttf" to "lines", "RubikGlitch-Regular.ttf" to "broken")
    /** Easy = solid letters of every look; Medium adds decorative ones; Hard = decorative, thin and broken */
    private val EASY = listOf("LilitaOne-Regular.ttf", "TitanOne-Regular.ttf", "Chango-Regular.ttf", "RammettoOne-Regular.ttf", "Bungee-Regular.ttf",
        "AlfaSlabOne-Regular.ttf", "Righteous-Regular.ttf", "Lobster-Regular.ttf", "Pacifico-Regular.ttf", "AbrilFatface-Regular.ttf")
    private val MEDIUM = EASY + listOf("FascinateInline-Regular.ttf", "Frijole-Regular.ttf")
    private val HARD = listOf("FascinateInline-Regular.ttf", "Frijole-Regular.ttf", "Lobster-Regular.ttf", "Pacifico-Regular.ttf",
        "Monoton-Regular.ttf", "BungeeHairline-Regular.ttf", "Codystar-Regular.ttf", "LondrinaOutline-Regular.ttf", "RubikGlitch-Regular.ttf")
    fun pick(level: Int, last: String): String {
        val pool = when (level) { 0 -> EASY; 1 -> MEDIUM; else -> HARD }
        val lastLook = LOOK[last]
        return pool.filter { it != last && LOOK[it] != lastLook }.ifEmpty { pool.filter { it != last } }.random()
    }
}
