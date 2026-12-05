package tech.capullo.audio.lyrics

import org.junit.Assert.assertEquals
import org.junit.Test
import tech.capullo.audio.lyrics.LyricsTiming.SNAPSERVER_BUFFER_MS
import tech.capullo.audio.snapcast.Client
import tech.capullo.audio.snapcast.testClient
import tech.capullo.audio.snapcast.testGroup

class LyricsTimingTest {

    private fun client(
        id: String,
        latency: Int,
        connected: Boolean = true,
    ) = testClient(id, connected = connected, latency = latency)

    private fun groups(vararg clients: Client) = listOf(testGroup(*clients))

    @Test
    fun `the automatic delay is the snapserver buffer less the local client's latency`() {
        assertEquals(SNAPSERVER_BUFFER_MS, LyricsTiming.autoDelayMs(emptyList(), "me"))
        assertEquals(
            SNAPSERVER_BUFFER_MS - 150,
            LyricsTiming.autoDelayMs(groups(client("me", 150), client("tv", 400)), "me"),
        )
        assertEquals(
            SNAPSERVER_BUFFER_MS + 200,
            LyricsTiming.autoDelayMs(groups(client("me", -200)), "me"),
        )
        assertEquals(
            SNAPSERVER_BUFFER_MS,
            LyricsTiming.autoDelayMs(groups(client("tv", 400)), "me"),
        )
        assertEquals(
            SNAPSERVER_BUFFER_MS,
            LyricsTiming.autoDelayMs(groups(client("me", 150, connected = false)), "me"),
        )
    }

    @Test
    fun `the local client is found by its host id, and never by an empty id`() {
        assertEquals(
            SNAPSERVER_BUFFER_MS - 80,
            LyricsTiming.autoDelayMs(groups(client("me#2", 80)), "me"),
        )
        assertEquals(SNAPSERVER_BUFFER_MS, LyricsTiming.autoDelayMs(groups(client("tv", 400)), ""))
    }

    @Test
    fun `tapping a line seeks to where that same line highlights, at any offset`() {
        val lines = listOf(LyricLine(1_000, "a"), LyricLine(4_000, "b"), LyricLine(9_000, "c"))
        val lyrics = Lyrics(LyricsSource.LRCLIB_GET, synced = true, lines = lines)
        listOf(0L, 1_000L, 2_500L, -800L).forEach { offset ->
            lines.forEachIndexed { index, line ->
                val seekTo = LyricsTiming.seekTarget(line.timeMs!!, offset)
                assertEquals(
                    "offset $offset line $index",
                    index,
                    LyricsTiming.lineIndex(lyrics, seekTo, offset),
                )
            }
        }
        assertEquals(0, LyricsTiming.lineIndex(lyrics, 4_000 + 999, 1_000))
        assertEquals(1, LyricsTiming.lineIndex(lyrics, 4_000 + 1_000, 1_000))
        assertEquals(-1, LyricsTiming.lineIndex(lyrics.copy(synced = false), 5_000, 0))
    }
}
