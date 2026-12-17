package com.example.amped3controller.dsp

import java.text.Normalizer
import kotlin.math.abs

/**
 * From the words a guitarist uses to a starting [CabLab.Shape].
 *
 * Players describe a cabinet with a small, stable vocabulary ("boomy", "fizzy", "boxy", in Italian
 * "rimbomba", "zanzaroso", "scatolato"), and each word points at a band most engineers would agree
 * on. The mapping is deliberately gentle, a few dB, because it is a first move to audition and not
 * a diagnosis; the user still hears it and can undo it.
 */
object ToneWords {
    data class Suggestion(val labelIt: String, val labelEn: String, val shape: CabLab.Shape)

    private class Rule(val labelIt: String, val labelEn: String, val shape: CabLab.Shape, vararg patterns: String) {
        // matched against accent-free lower-case text; a pattern ending in * is a word prefix
        val regex = Regex(patterns.joinToString("|") { p ->
            val words = p.trimEnd('*').split(' ').joinToString("\\s+") { Regex.escape(it) }
            if (p.endsWith("*")) "\\b$words\\w*" else "\\b$words\\b"
        })
    }

    private val RULES = listOf(
        Rule("Meno rimbombo", "Less boom", CabLab.Shape(lowShelfHz = 150.0, lowShelfDb = -3.0),
            "rimbomb*", "boom*", "mud*", "fangos*", "impastat*", "troppi bassi", "too much bass", "woof*"),
        Rule("Meno zanzara", "Less fizz", CabLab.Shape(highShelfHz = 5000.0, highShelfDb = -4.0),
            "zanzar*", "fizz*", "ronzant*", "frizzant*", "sfrigol*", "buzzy"),
        Rule("Meno scatola", "Less box", CabLab.Shape(peakHz = 650.0, peakDb = -3.0, peakOctaves = 1.0),
            "scatol*", "boxy", "nasal*", "honk*", "cartone"),
        Rule("Più corpo", "More body", CabLab.Shape(lowShelfHz = 200.0, lowShelfDb = 2.5, tiltDbPerOctave = -0.5),
            "fredd*", "steril*", "sottil*", "magro", "magra", "thin", "thinner", "cold", "sterile", "weak"),
        Rule("Meno asprezza", "Less harshness", CabLab.Shape(peakHz = 3000.0, peakDb = -3.0, peakOctaves = 1.0),
            "duro", "dura", "duri", "dure", "harsh*", "stridul*", "pungent*", "aspro", "aspra", "shrill", "piercing", "ice pick", "brittle"),
        Rule("Più brillante", "Brighter", CabLab.Shape(tiltDbPerOctave = 1.0, highShelfHz = 4000.0, highShelfDb = 2.0),
            "cupo", "cupa", "cupi", "scuro", "scura", "ovattat*", "spento", "spenta", "dark", "darker", "muffled", "dull", "woolly", "wooly"),
        Rule("Più presenza", "More presence", CabLab.Shape(peakHz = 1700.0, peakDb = 2.5, peakOctaves = 1.0),
            "si perde nel mix", "perde nel mix", "sparisc*", "non esce", "non buca", "buried", "lost in the mix", "doesn't cut", "doesnt cut", "no presence"),
        Rule("Cassa più grande", "Bigger cabinet", CabLab.Shape(scale = 0.92, lowShelfHz = 120.0, lowShelfDb = 1.0),
            "piu grande", "piu grosso", "piu grossa", "enorme", "bigger", "big", "huge", "larger"),
        Rule("Cassa più piccola", "Smaller cabinet", CabLab.Shape(scale = 1.08),
            "piu piccol*", "piccolin*", "smaller", "small", "tiny", "compatt*"),
    )

    /** Accent-free and lower case, so "più", "piu" and "PIÙ" are one word. */
    private fun normalise(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
            .replace('’', '\'').lowercase()

    /** One suggestion per recognised complaint, in a fixed order, plus a combined one when there
     *  are several, so the player can audition each move alone or all of them at once. */
    fun suggest(text: String): List<Suggestion> {
        val t = normalise(text)
        val hits = RULES.filter { it.regex.containsMatchIn(t) }.map { Suggestion(it.labelIt, it.labelEn, it.shape) }
        if (hits.size < 2) return hits
        return hits + Suggestion(
            hits.joinToString(" + ") { it.labelIt }, hits.joinToString(" + ") { it.labelEn }, combine(hits.map { it.shape })
        )
    }

    /** Gains add (clamped to what Recipe accepts), the first shelf corner wins, the strongest peak
     *  wins because a shape has only one, and scales multiply. */
    private fun combine(shapes: List<CabLab.Shape>): CabLab.Shape {
        val low = shapes.firstOrNull { it.lowShelfDb != 0.0 }
        val high = shapes.firstOrNull { it.highShelfDb != 0.0 }
        val peak = shapes.filter { it.peakDb != 0.0 }.maxByOrNull { abs(it.peakDb) }
        return CabLab.Shape(
            tiltDbPerOctave = shapes.sumOf { it.tiltDbPerOctave }.coerceIn(-6.0, 6.0),
            lowShelfHz = low?.lowShelfHz ?: 120.0, lowShelfDb = shapes.sumOf { it.lowShelfDb }.coerceIn(-12.0, 12.0),
            highShelfHz = high?.highShelfHz ?: 4000.0, highShelfDb = shapes.sumOf { it.highShelfDb }.coerceIn(-12.0, 12.0),
            peakHz = peak?.peakHz ?: 1000.0, peakDb = peak?.peakDb ?: 0.0, peakOctaves = peak?.peakOctaves ?: 1.0,
            scale = shapes.fold(1.0) { a, s -> a * s.scale }.coerceIn(0.7, 1.4)
        )
    }
}
