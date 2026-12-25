package dev.edde746.mpv.engine.android

import kotlin.test.Test
import kotlin.test.assertEquals

class LoadSubtitlesTest {
    private val sent = mutableListOf<List<String>>()
    private val subtitles = LoadSubtitles { sent += it }

    @Test
    fun `a subtitle added with its load waits for the file`() {
        subtitles.replaced()
        subtitles.add(FIRST)
        subtitles.add(SECOND)
        assertEquals(emptyList(), sent)
        subtitles.opened()
        assertEquals(listOf(FIRST, SECOND), sent)
        subtitles.add(THIRD)
        subtitles.opened()
        assertEquals(listOf(FIRST, SECOND, THIRD), sent)
    }

    @Test
    fun `the next load's file never gets the last one's subtitles`() {
        subtitles.replaced()
        subtitles.add(FIRST)
        subtitles.replaced()
        subtitles.add(SECOND)
        subtitles.opened()
        assertEquals(listOf(SECOND), sent)
    }

    @Test
    fun `a refused load gives the waiting subtitles back`() {
        subtitles.replaced()
        subtitles.add(FIRST)
        val outgoing = subtitles.replaced()
        subtitles.add(SECOND)
        subtitles.refused(outgoing)
        subtitles.opened()
        assertEquals(listOf(FIRST), sent)
    }

    @Test
    fun `a file that goes to mpv again takes subtitles only once it is open`() {
        subtitles.replaced()
        subtitles.opened()
        subtitles.reopening()
        subtitles.add(FIRST)
        assertEquals(emptyList(), sent)
        subtitles.opened()
        assertEquals(listOf(FIRST), sent)
    }

    private companion object {
        val FIRST = listOf("sub-add", "first.srt", "auto")
        val SECOND = listOf("sub-add", "second.srt", "auto")
        val THIRD = listOf("sub-add", "third.srt", "auto")
    }
}
