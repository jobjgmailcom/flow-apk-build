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
 * Blocking, the post-listen cooldown, the artist variety window and title dedup are
 * deliberately pure so the same rules hold for the radio seed, the top-up and the
 * queue append, and can be tested without a player or a database.
 */
internal object MusicAutoQueuePolicy {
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

    /** Whether [trackId] was heard inside the post-listen cooldown. */
    fun isSongInCooldown(
        state: MusicBrainAutoQueueState,
        trackId: String,
        nowMs: Long,
    ): Boolean {
        val last = state.lastPlayedAt[trackId] ?: return false
        return nowMs - last < MusicBrainParams.SONG_COOLDOWN_MS
    }

    /** Song starts per artist inside the moving variety window that ends at [nowMs]. */
    fun artistStartsInWindow(
        state: MusicBrainAutoQueueState,
        nowMs: Long,
    ): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (start in state.recentStarts) {
            if (start.artistKey.isEmpty()) continue
            val age = nowMs - start.startedAt
            if (age >= 0 && age <= MusicBrainParams.RADIO_ARTIST_WINDOW_MS) {
                counts[start.artistKey] = (counts[start.artistKey] ?: 0) + 1
            }
        }
        return counts
    }

    /**
     * Filters [candidates] down to what the automatic queue may take right now, keeping
     * their order. [queueTitles] are the normalized titles already in the queue, manual
     * songs included; accepted candidates reserve their own title so one batch cannot
     * repeat itself.
     */
    fun approve(
        candidates: List<MusicTrack>,
        queueTitles: Set<String>,
        state: MusicBrainAutoQueueState,
        nowMs: Long,
    ): List<MusicTrack> {
        if (candidates.isEmpty()) return candidates
        val takenTitles = HashSet(queueTitles)
        val startsByArtist = HashMap(artistStartsInWindow(state, nowMs))

        val approved = ArrayList<MusicTrack>(candidates.size)
        for (track in candidates) {
            if (track.videoId.isEmpty() || LocalMediaIds.isLocal(track.videoId)) continue
            if (track.videoId in state.blockedTracks) continue
            if (track.isHiddenArtist(state.hiddenArtists)) continue
            if (isSongInCooldown(state, track.videoId, nowMs)) continue

            val title = normalizeTitle(track.title)
            if (title.isNotEmpty() && title in takenTitles) continue
            if (title.isNotEmpty() && title in state.cooledTitles) continue

            val artist = track.primaryArtistKey()
            if (artist.isNotEmpty() && (startsByArtist[artist] ?: 0) >= MusicBrainParams.RADIO_ARTIST_WINDOW_STARTS) continue

            approved += track
            if (title.isNotEmpty()) takenTitles += title
            if (artist.isNotEmpty()) startsByArtist[artist] = (startsByArtist[artist] ?: 0) + 1
        }
        return approved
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
