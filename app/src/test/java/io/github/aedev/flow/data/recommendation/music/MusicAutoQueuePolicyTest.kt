/*
 * Copyright (C) 2025-2026 Flow | A-EDev
 *
 * This file is part of Flow (https://github.com/Flow-Tube/Flow).
 */

package io.github.aedev.flow.data.recommendation.music

import com.google.common.truth.Truth.assertThat
import io.github.aedev.flow.data.localmedia.LocalMediaIds
import io.github.aedev.flow.data.music.model.MusicTrack
import org.junit.Test

class MusicAutoQueuePolicyTest {
    private val now = 1_700_000_000_000L
    private val day = 24 * 60 * 60 * 1000L

    private fun track(
        id: String,
        title: String = id,
        artist: String = "Artist$id",
    ) = MusicTrack(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = "",
        duration = 100,
    )

    private fun state(
        blockedTracks: Set<String> = emptySet(),
        hiddenArtists: Set<String> = emptySet(),
        lastPlayedAt: Map<String, Long> = emptyMap(),
        cooledTitles: Set<String> = emptySet(),
        heardWindowDays: Int = 14,
        artistGapSongs: Int = 0,
    ) = MusicBrainAutoQueueState(
        hiddenArtists = hiddenArtists,
        blockedTracks = blockedTracks,
        lastPlayedAt = lastPlayedAt,
        cooledTitles = cooledTitles,
        heardWindowDays = heardWindowDays,
        artistGapSongs = artistGapSongs,
    )

    private fun approve(
        candidates: List<MusicTrack>,
        queue: List<MusicTrack> = emptyList(),
        state: MusicBrainAutoQueueState = state(),
    ) = MusicAutoQueuePolicy.approve(candidates, queue, state, now)

    /** Fails when two songs of one artist are closer than [gap] songs by others. */
    private fun assertNoArtistTooSoon(
        tracks: List<MusicTrack>,
        gap: Int,
    ) {
        for (index in tracks.indices) {
            val artist = tracks[index].artist
            val before = tracks.subList(maxOf(0, index - gap), index).map { it.artist }
            assertThat(before).doesNotContain(artist)
        }
    }

    @Test
    fun `title normalization drops qualifiers, accents and featuring credits`() {
        assertThat(MusicAutoQueuePolicy.normalizeTitle("Café del Mar (Official Video)"))
            .isEqualTo("cafe del mar")
        assertThat(MusicAutoQueuePolicy.normalizeTitle("Song [Remastered 2011] - Live"))
            .isEqualTo("song")
        assertThat(MusicAutoQueuePolicy.normalizeTitle("Song (feat. Someone)"))
            .isEqualTo("song")
        assertThat(MusicAutoQueuePolicy.normalizeTitle("Song - Extended Mix"))
            .isEqualTo("song")
        assertThat(MusicAutoQueuePolicy.normalizeTitle("  SONG!!  "))
            .isEqualTo("song")
    }

    @Test
    fun `a blocked song never enters the automatic queue`() {
        val approved = approve(listOf(track("a"), track("b")), state = state(blockedTracks = setOf("a")))
        assertThat(approved.map { it.videoId }).containsExactly("b")
    }

    @Test
    fun `a blocked artist never enters the automatic queue`() {
        val candidates = listOf(track("a", artist = "Blocked"), track("b", artist = "Kept"))
        val approved = approve(candidates, state = state(hiddenArtists = setOf("blocked")))
        assertThat(approved.map { it.videoId }).containsExactly("b")
    }

    @Test
    fun `a song heard inside the fourteen-day window stays out, an older one comes back`() {
        val candidates = listOf(track("fresh"), track("stale"))
        val approved =
            approve(
                candidates,
                state = state(lastPlayedAt = mapOf("fresh" to now - 13 * day, "stale" to now - 15 * day)),
            )
        assertThat(approved.map { it.videoId }).containsExactly("stale")
    }

    @Test
    fun `the heard window follows the chosen chip`() {
        val lastPlayed = mapOf("a" to now - 2 * day, "b" to now - 5 * day)
        val oneDay = approve(listOf(track("a"), track("b")), state = state(lastPlayedAt = lastPlayed, heardWindowDays = 1))
        assertThat(oneDay.map { it.videoId }).containsExactly("a", "b")
        val threeDays = approve(listOf(track("a"), track("b")), state = state(lastPlayedAt = lastPlayed, heardWindowDays = 3))
        assertThat(threeDays.map { it.videoId }).containsExactly("b")
    }

    @Test
    fun `a zero heard window turns the cooldown off`() {
        val approved =
            approve(
                listOf(track("a")),
                state = state(lastPlayedAt = mapOf("a" to now - day), heardWindowDays = 0),
            )
        assertThat(approved.map { it.videoId }).containsExactly("a")
    }

    @Test
    fun `the cooldown follows the title to another upload of the same song`() {
        val approved =
            approve(
                listOf(track("other-upload", title = "A Song (Official Video)")),
                state = state(cooledTitles = setOf("a song")),
            )
        assertThat(approved).isEmpty()
    }

    @Test
    fun `an artist needs the configured songs between two of its own`() {
        val candidates =
            (0 until 6).flatMap { round ->
                listOf(
                    track("${round}a", artist = "Repeat"),
                    track("${round}b", artist = "Other"),
                    track("${round}c", artist = "Third"),
                    track("${round}d", artist = "Fourth"),
                )
            }
        val approved = approve(candidates, state = state(artistGapSongs = 3))
        assertThat(approved).hasSize(candidates.size)
        assertNoArtistTooSoon(approved, 3)
    }

    @Test
    fun `the queue tail is the wait's first turn`() {
        val queue =
            listOf(
                track("q1", artist = "Earlier"),
                track("q2", artist = "Last"),
                track("q3", artist = "SecondLast"),
                track("q4", artist = "ThirdLast"),
            )
        val candidates =
            (0 until 4).map { track("repeat$it", artist = "SecondLast") } +
                (0 until 16).map { track("fresh$it", artist = "Fresh$it") }
        val approved = approve(candidates, queue = queue, state = state(artistGapSongs = 3))
        assertThat(approved).hasSize(16)
        assertThat(approved.map { it.artist }).doesNotContain("SecondLast")
    }

    @Test
    fun `a small page still drops repeats inside the wait`() {
        val candidates = (0 until 6).map { track("a$it", artist = "Repeat") }
        val approved = approve(candidates, state = state(artistGapSongs = 3))
        assertThat(approved.map { it.videoId }).containsExactly("a0")
    }

    @Test
    fun `the wait never relaxes to fill fifteen songs`() {
        val candidates = (0 until 20).map { track("a$it", artist = "Repeat") }
        val approved = approve(candidates, state = state(artistGapSongs = 3))
        assertThat(approved.map { it.videoId }).containsExactly("a0")
    }

    @Test
    fun `an artist comes back once enough other songs separate it`() {
        val candidates =
            listOf(
                track("a0", artist = "A"),
                track("b0", artist = "B"),
                track("a1", artist = "A"),
                track("c0", artist = "C"),
                track("d0", artist = "D"),
                track("a2", artist = "A"),
            )
        val approved = approve(candidates, state = state(artistGapSongs = 2))
        assertThat(approved.map { it.videoId }).containsExactly("a0", "b0", "c0", "d0", "a2").inOrder()
        assertNoArtistTooSoon(approved, 2)
    }

    @Test
    fun `artist wait ten drops the screenshot repeats instead of keeping a quota`() {
        val queue = listOf(track("current", artist = "Los Yonic's", title = "Frente A Frente"))
        val candidates =
            listOf(
                track("partido", artist = "Chuy Lizárraga"),
                track("actos", artist = "Conjunto Primavera"),
                track("cartas", artist = "Los Caminantes"),
                track("tatuajes", artist = "Joan Sebastian"),
                track("quemala", artist = "Los Bukis"),
                track("yyo", artist = "Los Bukis"),
                track("peor", artist = "Marco Antonio Solís"),
                track("amor", artist = "Bronco"),
                track("corazon", artist = "Los Temerarios"),
                track("oiga", artist = "Joan Sebastian"),
                track("lobo", artist = "Joan Sebastian"),
                track("f1", artist = "Otro 1"),
                track("f2", artist = "Otro 2"),
                track("f3", artist = "Otro 3"),
                track("f4", artist = "Otro 4"),
                track("f5", artist = "Otro 5"),
                track("f6", artist = "Otro 6"),
                track("f7", artist = "Otro 7"),
                track("f8", artist = "Otro 8"),
            )
        val approved = approve(candidates, queue = queue, state = state(artistGapSongs = 10))
        val ids = approved.map { it.videoId }
        assertThat(ids).containsAtLeast("tatuajes", "quemala", "f8").inOrder()
        assertThat(ids).doesNotContain("yyo")
        assertThat(ids).doesNotContain("oiga")
        assertThat(ids).doesNotContain("lobo")
        assertThat(approved.size).isLessThan(candidates.size)
        assertNoArtistTooSoon(queue + approved, 10)
    }

    @Test
    fun `a zero wait keeps every song`() {
        val candidates = (0 until 20).map { track("a$it", artist = "Repeat") }
        assertThat(approve(candidates, state = state(artistGapSongs = 0))).hasSize(20)
    }

    @Test
    fun `a song with no artist never waits and never holds another back`() {
        val candidates = (0 until 4).map { track("a$it", artist = "") }
        assertThat(approve(candidates, state = state(artistGapSongs = 5))).hasSize(4)
    }

    @Test
    fun `a queue title blocks the same title from another artist but the queue is untouched`() {
        val manual = listOf(track("manual", title = "Same Song", artist = "First Artist"))
        val candidates = listOf(track("suggestion", title = "Same Song (Official Audio)", artist = "Second Artist"))
        val approved = approve(candidates, queue = manual)
        assertThat(approved).isEmpty()
        assertThat(manual).hasSize(1)
        assertThat(manual.single().videoId).isEqualTo("manual")
    }

    @Test
    fun `one batch never repeats a title itself`() {
        val candidates =
            listOf(
                track("a", title = "Same Song", artist = "First"),
                track("b", title = "Same Song - Live", artist = "Second"),
                track("c", title = "Another Song"),
            )
        assertThat(approve(candidates).map { it.videoId }).containsExactly("a", "c")
    }

    @Test
    fun `local files are never auto-queued`() {
        assertThat(approve(listOf(track("${LocalMediaIds.PREFIX}42")))).isEmpty()
    }

    @Test
    fun `title duplicates finds matches across artists without touching the queue`() {
        val queue = listOf(track("q", title = "Same Song", artist = "Someone Else"))
        val duplicates = MusicAutoQueuePolicy.titleDuplicates(track("x", title = "Same Song (Lyrics)"), queue)
        assertThat(duplicates.map { it.videoId }).containsExactly("q")
    }
}
