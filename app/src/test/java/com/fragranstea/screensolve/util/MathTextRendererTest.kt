package com.fragranstea.screensolve.util

import org.junit.Assert.assertEquals
import org.junit.Test

class MathTextRendererTest {
    @Test
    fun preservesSourceForFallbackAcrossAllDelimiters() {
        val source = """\frac{1}{2}\unknown{\sqrt{x}}"""
        val formulas = listOf("\$$source\$", "\\($source\\)", "\$\$$source\$\$", "\\[$source\\]")
        val text = formulas.joinToString("、")

        val matches = MathTextRenderer.mathMatches(text)

        assertEquals(List(4) { source }, matches.map { it.latex })
        assertEquals(listOf(false, false, true, true), matches.map { it.isBlockDelimiter })
        assertEquals(formulas, matches.map { text.substring(it.start, it.end) })
    }
}
