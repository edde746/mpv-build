package dev.edde746.mpv.engine

import dev.edde746.mpv.engine.ChapterMarkerClassifier.Span
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ChapterMarkerClassifierTest {
    @Test
    fun theBundledModelMatchesTheTrainingScriptOnEveryReferenceCase() {
        val classifier = ChapterMarkerClassifier.bundled
        chapterMarkerModelCases.forEachIndexed { i, case ->
            val probabilities = classifier.probabilities(case.spans)
            case.spans.indices.forEach { j ->
                for (k in 0..2) {
                    val expected = case.probabilities[j][k]
                    val actual = probabilities[j][k]
                    assertTrue(abs(expected - actual) <= 1e-9, "case $i chapter $j class $k: $actual, the script's $expected")
                }
            }
            val picks = classifier.pick(case.spans)
            assertEquals(case.intro to case.credits, picks.intro to picks.credits, "case $i")
        }
    }

    @Test
    fun aServersChapterListPicksItsIntroAndCreditsByTitleOrByTiming() {
        /** Spans as an app makes them from a media server's chapter starts: each ends where the next starts. */
        fun spans(starts: List<Pair<String, Long>>, runtimeMs: Long) =
            starts.mapIndexed { i, (title, start) -> Span(title, start, starts.getOrNull(i + 1)?.second ?: runtimeMs) }

        val titled = ChapterMarkerClassifier.bundled.pick(
            spans(listOf("Previously On" to 0L, "Opening" to 62_000L, "Part 1" to 152_000L, "Part 2" to 900_000L, "End Credits" to 1_290_000L), 1_380_000),
        )
        assertEquals(1 to 4, titled.intro to titled.credits, "by title")
        val generic = ChapterMarkerClassifier.bundled.pick(
            spans(listOf(0L, 95_000, 185_000, 700_000, 1_250_000, 1_330_000).mapIndexed { i, start -> "Chapter ${i + 1}" to start }, 1_420_000),
        )
        assertEquals(1 to 4, generic.intro to generic.credits, "the 90-second opening of chapters titled by number")
    }

    @Test
    fun aSpanThatEndsBeforeItStartsIsRefused() {
        assertFailsWith<IllegalArgumentException> { Span("Intro", 90_000, 89_999) }
    }
}
