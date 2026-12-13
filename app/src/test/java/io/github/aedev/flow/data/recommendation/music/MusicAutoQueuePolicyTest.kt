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
    private val minute = 60_000L
    private val day = 24 * 60 * minute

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
        recentStarts: List<MusicStart> = emptyList(),
    ) = MusicBrainAutoQueueState(
        hiddenArtists = hiddenArtists,
        blockedTracks = blockedTracks,
        lastPlayedAt = lastPlayedAt,
        cooledTitles = cooledTitles,
        recentStarts = recentStarts,
    )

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
        val candidates = listOf(track("a"), track("b"))
        val approved =
            MusicAutoQueuePolicy.approve(
                candidates,
                queueTitles = emptySet(),
                state = state(blockedTracks = setOf("a")),
                nowMs = now,
            )
        assertThat(approved.map { it.videoId }).containsExactly("b")
    }

    @Test
    fun `a blocked artist never enters the automatic queue`() {
        val candidates = listOf(track("a", artist = "Blocked"), track("b", artist = "Kept"))
        val approved =
            MusicAutoQueuePolicy.approve(
                candidates,
                queueTitles = emptySet(),
                state = state(hiddenArtists = setOf("blocked")),
                nowMs = now,
            )
        assertThat(approved.map { it.videoId }).containsExactly("b")
    }

    @Test
    fun `a song heard inside fifteen days stays out, a fortnight-old one comes back`() {
        val candidates = listOf(track("fresh"), track("stale"))
        val approved =
            MusicAutoQueuePolicy.approve(
                candidates,
                queueTitles = emptySet(),
                state =
                    state(
                        lastPlayedAt =
                            mapOf(
                                "fresh" to now - 14 * day,
                                "stale" to now - 16 * day,
                            ),
                    ),
                nowMs = now,
            )
        assertThat(approved.map { it.videoId }).containsExactly("stale")
    }

    @Test
    fun `a song whose start was recorded is in cooldown even before it counts as a listen`() {
        val approved =
            MusicAutoQueuePolicy.approve(
                listOf(track("a")),
                queueTitles = emptySet(),
                state =
                    state(
                        lastPlayedAt = mapOf("a" to now - day),
                        recentStarts = listOf(MusicStart("a", "artista", now - day)),
                    ),
                nowMs = now,
            )
        assertThat(approved).isEmpty()
    }

    @Test
    fun `the cooldown follows the title to another upload of the same song`() {
        val approved =
            MusicAutoQueuePolicy.approve(
                listOf(track("other-upload", title = "A Song (Official Video)")),
                queueTitles = emptySet(),
                state = state(cooledTitles = setOf("a song")),
                nowMs = now,
            )
        assertThat(approved).isEmpty()
    }

    @Test
    fun `an artist gets at most two starts inside the moving one-hour window`() {
        val candidates =
            listOf(
                track("a1", artist = "Repeat"),
                track("a2", artist = "Repeat"),
                track("a3", artist = "Repeat"),
                track("b1", artist = "Other"),
            )
        val approved =
            MusicAutoQueuePolicy.approve(
                candidates,
                queueTitles = emptySet(),
                state =
                    state(
                        recentStarts =
                            listOf(
                                MusicStart("old1", "repeat", now - 90 * minute),
                                MusicStart("old2", "repeat", now - 45 * minute),
                            ),
                    ),
                nowMs = now,
            )
        assertThat(approved.map { it.videoId }).containsExactly("a1", "b1")
    }

    @Test
    fun `one start inside the hour still leaves room for another`() {
        val candidates = listOf(track("a1", artist = "Repeat"), track("a2", artist = "Repeat"))
        val approved =
            MusicAutoQueuePolicy.approve(
                candidates,
                queueTitles = emptySet(),
                state = state(recentStarts = listOf(MusicStart("old", "repeat", now - 30 * minute))),
                nowMs = now,
            )
        assertThat(approved.map { it.videoId }).containsExactly("a1")
    }

    @Test
    fun `a queue title blocks the same title from another artist but the queue is untouched`() {
        val manual = listOf(track("manual", title = "Same Song", artist = "First Artist"))
        val candidates = listOf(track("suggestion", title = "Same Song (Official Audio)", artist = "Second Artist"))
        val approved =
            MusicAutoQueuePolicy.approve(
                candidates,
                queueTitles = MusicAutoQueuePolicy.normalizedTitles(manual),
                state = state(),
                nowMs = now,
            )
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
        val approved =
            MusicAutoQueuePolicy.approve(
                candidates,
                queueTitles = emptySet(),
                state = state(),
                nowMs = now,
            )
        assertThat(approved.map { it.videoId }).containsExactly("a", "c")
    }

    @Test
    fun `local files are never auto-queued`() {
        val approved =
            MusicAutoQueuePolicy.approve(
                listOf(track("${LocalMediaIds.PREFIX}42")),
                queueTitles = emptySet(),
                state = state(),
                nowMs = now,
            )
        assertThat(approved).isEmpty()
    }

    @Test
    fun `title duplicates finds matches across artists without touching the queue`() {
        val queue = listOf(track("q", title = "Same Song", artist = "Someone Else"))
        val duplicates = MusicAutoQueuePolicy.titleDuplicates(track("x", title = "Same Song (Lyrics)"), queue)
        assertThat(duplicates.map { it.videoId }).containsExactly("q")
    }
}
