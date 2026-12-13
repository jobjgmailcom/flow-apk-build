/*
 * Copyright (C) 2025-2026 Flow | A-EDev
 *
 * This file is part of Flow (https://github.com/Flow-Tube/Flow).
 */

package io.github.aedev.flow.data.recommendation.music

import io.github.aedev.flow.data.localmedia.LocalMediaIds
import io.github.aedev.flow.data.music.model.MusicTrack
import java.text.Normalizer

/**
 * What may enter the queue on its own, applied to every automatic recommendation.
 *
 * Blocking, the heard window, the artist wait and title dedup are deliberately pure so
 * the same rules hold for the radio seed, the top-up and the queue append, and can be
 * tested without a player or a database.
 */
internal object MusicAutoQueuePolicy {
    /**
     * How few songs of an automatic page stay when the excess of an artist is left out.
     * Under this the wait gives way instead, so a short page still plays whole.
     */
    const val MIN_RADIO_KEEP = 15

    private val MARKS = Regex("\\p{Mn}+")
    private val BRACKETS = Regex("\\([^)]*\\)|\\[[^\\]]*\\]")
    private val FEATURING = Regex("\\b(feat\\.?|ft\\.?|featuring)\\b.*$", RegexOption.IGNORE_CASE)
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val SPACES = Regex("\\s+")
    private const val QUALIFIERS =
        "official\\s+(?:music\\s+)?(?:video|audio)|lyric\\s+video|lyrics|audio|visuali[sz]er|" +
            "remaster(?:ed)?|radio\\s+edit|extended\\s+mix|live|sped\\s+up|slowed"
    private val TRAILING_QUALIFIER = Regex("\\s*[-–—]\\s*(?:$QUALIFIERS)\\s*$", RegexOption.IGNORE_CASE)

    /**
     * A song title reduced to what two listings of the same song share: case, accents,
     * bracket qualifiers ("(Official Video)", "[Remastered]"), a featuring credit and
     * punctuation dropped. Two different songs that still normalize alike count as a
     * duplicate on purpose: the queue is checked by title, not by artist.
     */
    fun normalizeTitle(raw: String): String {
        val folded = Normalizer.normalize(raw, Normalizer.Form.NFD).replace(MARKS, "")
        return folded
            .replace(BRACKETS, " ")
            .replace(FEATURING, " ")
            .replace(TRAILING_QUALIFIER, " ")
            .lowercase()
            .replace(NON_WORD, " ")
            .replace(SPACES, " ")
            .trim()
    }

    fun normalizedTitles(tracks: List<MusicTrack>): Set<String> {
        val titles = HashSet<String>(tracks.size)
        for (track in tracks) {
            val title = normalizeTitle(track.title)
            if (title.isNotEmpty()) titles.add(title)
        }
        return titles
    }

    /** Whether [trackId] was heard inside the configured heard window. */
    fun isSongInCooldown(
        state: MusicBrainAutoQueueState,
        trackId: String,
        nowMs: Long,
    ): Boolean {
        val windowMs = state.heardWindowDays * MusicBrainParams.MS_PER_DAY
        if (windowMs <= 0) return false
        val last = state.lastPlayedAt[trackId] ?: return false
        return nowMs - last < windowMs
    }

    /**
     * Filters [candidates] down to what the automatic queue may take right now, keeping
     * their order. [queue] is the play order the candidates would join: its titles keep
     * their duplicates out (manual songs included) and its last songs are the artist
     * wait's first turn, so an artist cannot come back until the configured number of
     * songs by others has played. The excess of an artist the wait has no room for is
     * left out, but never below [MIN_RADIO_KEEP] songs when the page brings more.
     */
    fun approve(
        candidates: List<MusicTrack>,
        queue: List<MusicTrack>,
        state: MusicBrainAutoQueueState,
        nowMs: Long,
    ): List<MusicTrack> {
        if (candidates.isEmpty()) return candidates
        val takenTitles = normalizedTitles(queue).toMutableSet()
        val heardWindowMs = state.heardWindowDays * MusicBrainParams.MS_PER_DAY

        val approved = ArrayList<MusicTrack>(candidates.size)
        for (track in candidates) {
            if (track.videoId.isEmpty() || LocalMediaIds.isLocal(track.videoId)) continue
            if (track.videoId in state.blockedTracks) continue
            if (track.isHiddenArtist(state.hiddenArtists)) continue
            if (heardWindowMs > 0 && isSongInCooldown(state, track.videoId, nowMs)) continue

            val title = normalizeTitle(track.title)
            if (title.isNotEmpty() && title in takenTitles) continue
            if (heardWindowMs > 0 && title.isNotEmpty() && title in state.cooledTitles) continue

            approved += track
            if (title.isNotEmpty()) takenTitles += title
        }
        return trimArtistExcess(approved, queue, state.artistGapSongs)
    }

    /**
     * Leaves out the songs that would bring an artist back before [gapSongs] songs by
     * others played, counting the last songs of [queue] as the wait's first turn. Once
     * only [MIN_RADIO_KEEP] songs remain the wait gives way rather than emptying the page.
     */
    private fun trimArtistExcess(
        candidates: List<MusicTrack>,
        queue: List<MusicTrack>,
        gapSongs: Int,
    ): List<MusicTrack> {
        val gap = gapSongs.coerceAtLeast(0)
        if (gap == 0 || candidates.size <= 1) return candidates
        val floor = minOf(MIN_RADIO_KEEP, candidates.size)
        val kept = candidates.toMutableList()
        while (kept.size > floor) {
            val offending = firstArtistTooSoon(kept, queue, gap)
            if (offending < 0) break
            kept.removeAt(offending)
        }
        return kept
    }

    /** The first song of [kept] whose artist played inside [gap] songs before it, or -1. */
    private fun firstArtistTooSoon(
        kept: List<MusicTrack>,
        queue: List<MusicTrack>,
        gap: Int,
    ): Int {
        val window = ArrayDeque<String>(gap)
        for (index in maxOf(0, queue.size - gap) until queue.size) {
            val artist = queue[index].primaryArtistKey()
            if (artist.isNotEmpty()) window.addLast(artist)
        }
        for ((index, track) in kept.withIndex()) {
            val artist = track.primaryArtistKey()
            if (artist.isEmpty()) continue
            if (artist in window) return index
            window.addLast(artist)
            if (window.size > gap) window.removeFirst()
        }
        return -1
    }

    /** The songs of [queue] whose normalized title matches [track]. */
    fun titleDuplicates(
        track: MusicTrack,
        queue: List<MusicTrack>,
    ): List<MusicTrack> {
        val title = normalizeTitle(track.title)
        if (title.isEmpty()) return emptyList()
        return queue.filter { it.videoId != track.videoId && normalizeTitle(it.title) == title }
    }
}
