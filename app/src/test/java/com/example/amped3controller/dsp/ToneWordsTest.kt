package com.example.amped3controller.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToneWordsTest {
    private fun only(text: String) = ToneWords.suggest(text).single().shape

    @Test fun italianAndEnglishMeanTheSameMove() {
        assertEquals(only("rimbomba troppo"), only("it's boomy"))
        assertEquals(only("è fangoso"), only("too muddy"))
        assertEquals(only("ZANZAROSO"), only("fizzy top"))
        assertEquals(only("suono scatolato"), only("boxy"))
        assertEquals(only("nasale"), only("boxy"))
        assertEquals(only("stridulo"), only("harsh"))
        assertEquals(only("ovattato"), only("dark"))
        assertEquals(only("si perde nel mix"), only("buried in the band"))
        assertEquals(only("lo voglio più grande"), only("bigger"))
        assertEquals(only("più piccolo"), only("smaller"))
    }

    @Test fun movesPointWhereEngineersWouldLook() {
        only("boomy").let { assertTrue(it.lowShelfDb < 0 && it.lowShelfHz in 100.0..200.0) }
        only("fizz").let { assertTrue(it.highShelfDb <= -3 && it.highShelfHz in 4000.0..6000.0) }
        only("boxy").let { assertTrue(it.peakDb < 0 && it.peakHz in 500.0..800.0) }
        only("harsh").let { assertTrue(it.peakDb < 0 && it.peakHz in 2500.0..3500.0) }
        only("thin").let { assertTrue(it.lowShelfDb > 0) }
        only("cupo").let { assertTrue(it.tiltDbPerOctave > 0 || it.highShelfDb > 0) }
        only("buried").let { assertTrue(it.peakDb > 0 && it.peakHz in 1500.0..2000.0) }
        only("big").let { assertTrue(it.scale < 1 && it.lowShelfDb > 0) }
        only("small").let { assertTrue(it.scale > 1) }
    }

    @Test fun accentsAndCaseDoNotMatter() {
        assertEquals(only("PIÙ GRANDE"), only("piu grande"))
        assertEquals(only("Più piccolo"), only("piu  piccolo"))
    }

    @Test fun severalComplaintsAlsoGiveACombinedMove() {
        val s = ToneWords.suggest("Rimbomba e anche un po' zanzaroso, e stridulo")
        assertEquals(4, s.size)
        val combined = s.last().shape
        assertTrue(combined.lowShelfDb < 0 && combined.highShelfDb < 0 && combined.peakDb < 0)
        assertTrue(s.last().labelEn.contains("+"))
    }

    @Test fun unrelatedTextSuggestsNothing() {
        assertTrue(ToneWords.suggest("").isEmpty())
        assertTrue(ToneWords.suggest("nothing wrong, durante le prove va bene").isEmpty())
        assertTrue(ToneWords.suggest("something").isEmpty())
    }
}
