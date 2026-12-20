/*
 * Copyright (C) 2025-2026 Flow | A-EDev
 *
 * This file is part of Flow (https://github.com/Flow-Tube/Flow).
 */

package io.github.aedev.flow.data.recommendation.music

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/** Minimal projection of a candidate for ranking. */
data class MusicRankInput(
    val trackId: String,
    val artistKey: String,
    val genre: String? = null,
)

/** What the ranker learned about why one candidate scored as it did. */
data class MusicExplanation(
    val trackId: String,
    val artistKey: String,
    val surface: String,
    val score: Double,
    val reasons: List<String>,
)

/** Per-surface term weights. Surfaces not listed fall through to the balanced default. */
internal data class MusicSurfaceWeights(
    val fam: Double,
    val act: Double,
    val rot: Double,
    val prox: Double,
    val cooc: Double,
    val ctx: Double,
    val discovery: Double,
    val track: Double,
    val related: Double,
    val skip: Double,
)

/** Every scored signal for one candidate, kept together so ranking and explanations cannot drift. */
internal data class CandidateSignals(
    val fam: Double,
    val act: Double,
    val rot: Double,
    val prox: Double,
    val cooc: Double,
    val ctx: Double,
    val discovery: Double,
    val track: Double,
    val related: Double,
    val skip: Double,
    val cooldown: Boolean,
    val genre: String?,
)

/**
 * Pure read-side scoring and sequencing. Takes a [MusicBrain] and a candidate
 * list, returns a permutation of indices. A cold brain is a stable pass-through.
 */
internal object MusicBrainRanker {
    const val SURFACE_QUICK_PICKS = "quick_picks"
    const val SURFACE_HEAVY_ROTATION = "heavy_rotation"
    const val SURFACE_RADIO = "radio"
    const val SURFACE_SIMILAR = "similar"
    const val SURFACE_DISCOVER = "discover"
    const val SURFACE_DAILY_DISCOVER = "daily_discover"

    private const val NOVEL_ARTIST_SCORE = 1.0
    private const val NOVEL_ARTIST_OFF_TASTE_SCORE = 0.35
    private const val UNHEARD_TRACK_SCORE = 0.4
    private const val RELATED_EDGE_DECAY = 0.5

    fun squash(x: Double): Double = x / (1 + x)

    /**
     * ACT-R base-level activation: ln(Σ dtᵢ^-d) over the play-timestamp ring,
     * clamped at 0 so one stale play never reads as heavy rotation.
     */
    fun baseLevelActivation(
        brain: MusicBrain,
        trackId: String,
        nowMs: Long,
    ): Double {
        val stamps = brain.trackPlays[trackId] ?: return 0.0
        var sum = 0.0
        for (ts in stamps) {
            val dtHours = ((nowMs - ts) / 3_600_000.0).coerceAtLeast(MusicBrainParams.ACT_DT_FLOOR_HOURS)
            sum += dtHours.pow(-MusicBrainParams.ACT_DECAY)
        }
        if (sum <= 0.0) return 0.0
        return maxOf(ln(sum), 0.0)
    }

    internal fun surfaceWeights(surface: String): MusicSurfaceWeights =
        when (surface) {
            SURFACE_QUICK_PICKS, SURFACE_HEAVY_ROTATION -> {
                MusicSurfaceWeights(
                    fam = 0.50,
                    act = 0.35,
                    rot = 0.25,
                    prox = 0.10,
                    cooc = 0.15,
                    ctx = 0.15,
                    discovery = 0.05,
                    track = 0.30,
                    related = 0.10,
                    skip = 0.35,
                )
            }

            SURFACE_RADIO -> {
                MusicSurfaceWeights(
                    fam = 0.35,
                    act = 0.20,
                    rot = 0.20,
                    prox = 0.15,
                    cooc = 0.25,
                    ctx = 0.20,
                    discovery = 0.25,
                    track = 0.25,
                    related = 0.20,
                    skip = 0.40,
                )
            }

            SURFACE_SIMILAR, SURFACE_DISCOVER, SURFACE_DAILY_DISCOVER -> {
                MusicSurfaceWeights(
                    fam = 0.15,
                    act = 0.05,
                    rot = 0.10,
                    prox = 0.20,
                    cooc = 0.20,
                    ctx = 0.08,
                    discovery = 0.60,
                    track = 0.10,
                    related = 0.25,
                    skip = 0.35,
                )
            }

            else -> {
                MusicSurfaceWeights(
                    fam = 0.35,
                    act = 0.20,
                    rot = 0.20,
                    prox = 0.15,
                    cooc = 0.15,
                    ctx = 0.12,
                    discovery = 0.20,
                    track = 0.20,
                    related = 0.15,
                    skip = 0.35,
                )
            }
        }

    fun coocScore(
        brain: MusicBrain,
        artistKey: String,
        anchors: List<String>,
    ): Double {
        if (artistKey.isEmpty() || brain.artistCooc.isEmpty()) return 0.0
        var best = 0.0
        for (anchor in anchors) {
            if (anchor == artistKey) continue
            val w = brain.artistCooc[musicPairKey(artistKey, anchor)] ?: continue
            best = maxOf(best, squash(w))
        }
        return best
    }

    /** "Fans also like" proximity to any top anchor; nearest listed edge wins. */
    fun relatedScore(
        brain: MusicBrain,
        artistKey: String,
        anchors: List<String>,
    ): Double {
        if (artistKey.isEmpty() || brain.artistRelated.isEmpty() || anchors.isEmpty()) return 0.0
        var best = 0.0
        for (anchor in anchors) {
            if (anchor == artistKey) continue
            brain.artistRelated[anchor]?.indexOf(artistKey)?.takeIf { it >= 0 }?.let { idx ->
                best = maxOf(best, 1.0 / (1.0 + idx * RELATED_EDGE_DECAY))
            }
            brain.artistRelated[artistKey]?.indexOf(anchor)?.takeIf { it >= 0 }?.let { idx ->
                best = maxOf(best, 1.0 / (1.0 + idx * RELATED_EDGE_DECAY))
            }
        }
        return best.coerceIn(0.0, 1.0)
    }

    /** Time-of-day fit: purely additive, never a filter, damped when the bucket is thin. */
    fun contextScore(
        brain: MusicBrain,
        bucket: MusicTimeBucket,
        genre: String?,
    ): Double {
        if (genre.isNullOrBlank()) return 0.0
        val hist = brain.timeBuckets[bucket] ?: return 0.0
        val total = hist.values.sum()
        if (total <= 0.0) return 0.0
        val share = (hist[genre] ?: 0.0) / total
        val confidence = total / (total + MusicBrainParams.CONTEXT_CONFIDENCE_K)
        return share * confidence
    }

    /** Per-artist time-of-day affinity from real play timestamps, computed once per rank. */
    fun artistContextScores(
        brain: MusicBrain,
        bucket: MusicTimeBucket,
    ): Map<String, Double> {
        if (brain.trackMeta.isEmpty() || brain.trackPlays.isEmpty()) return emptyMap()
        val totals = HashMap<String, Int>()
        val inBucket = HashMap<String, Int>()
        for ((trackId, stamps) in brain.trackPlays) {
            val artist = brain.trackMeta[trackId]?.artistKey?.takeIf { it.isNotEmpty() } ?: continue
            var matched = 0
            for (ts in stamps) if (MusicTimeBucket.fromTimestamp(ts) == bucket) matched++
            totals[artist] = (totals[artist] ?: 0) + stamps.size
            inBucket[artist] = (inBucket[artist] ?: 0) + matched
        }
        if (totals.isEmpty()) return emptyMap()
        return totals.mapValues { (artist, total) ->
            val count = inBucket[artist] ?: 0
            if (count <= 0) {
                0.0
            } else {
                (count.toDouble() / total) * (total / (total + MusicBrainParams.CONTEXT_CONFIDENCE_K))
            }
        }
    }

    fun resolvedGenre(
        brain: MusicBrain,
        input: MusicRankInput,
    ): String? =
        (input.genre ?: brain.trackGenre[input.trackId])
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }

    /** Decaying penalty for recently skipped songs; doubled skips stack, a full listen forgives. */
    fun skipPenalty(
        brain: MusicBrain,
        trackId: String,
        nowMs: Long,
    ): Double {
        if (trackId.isEmpty()) return 0.0
        val skips = brain.trackSkips[trackId] ?: return 0.0
        if (skips <= 0) return 0.0
        val last = brain.lastSkippedAt[trackId] ?: return 0.0
        val elapsed = (nowMs - last).coerceAtLeast(0L).toDouble()
        val decay = 0.5.pow(elapsed / MusicBrainParams.SKIP_PENALTY_HALF_LIFE_MS)
        return (skips * MusicBrainParams.SKIP_PENALTY_PER_SKIP * decay)
            .coerceIn(0.0, MusicBrainParams.SKIP_PENALTY_CAP)
    }

    fun isInDislikeCooldown(
        brain: MusicBrain,
        artistKey: String,
        nowMs: Long,
    ): Boolean {
        val ts = brain.dislikedArtists[artistKey] ?: return false
        return nowMs - ts < MusicBrainParams.DISLIKE_COOLDOWN_MS
    }

    fun surfaceTargetNovelty(
        surface: String,
        appetite: Double,
    ): Double {
        val base =
            when (surface) {
                SURFACE_QUICK_PICKS, SURFACE_HEAVY_ROTATION -> 0.15
                SURFACE_RADIO -> 0.35
                SURFACE_SIMILAR -> 0.55
                SURFACE_DISCOVER, SURFACE_DAILY_DISCOVER -> 0.75
                else -> 0.30
            }
        val flex =
            when (surface) {
                SURFACE_RADIO, SURFACE_SIMILAR, SURFACE_DISCOVER, SURFACE_DAILY_DISCOVER -> {
                    (appetite - MusicBrainParams.DISCOVERY_NEUTRAL) * 0.5
                }

                else -> {
                    0.0
                }
            }
        return (base + flex).coerceIn(MusicBrainParams.NOVELTY_MIN, MusicBrainParams.NOVELTY_MAX)
    }

    /** A novel artist only counts as discovery (not noise) when adjacent to existing taste. */
    fun isTasteAdjacent(
        brain: MusicBrain,
        input: MusicRankInput,
        anchors: List<String>,
        genre: String? = resolvedGenre(brain, input),
    ): Boolean =
        coocScore(brain, input.artistKey, anchors) > 0.0 ||
            relatedScore(brain, input.artistKey, anchors) > 0.0 ||
            (genre?.let { brain.genreAffinity[it] } ?: 0.0) > MusicBrainParams.ADJACENT_GENRE_THRESHOLD

    /**
     * Graded novelty: an unheard artist on taste is the strongest discovery, an unseen track
     * from a known artist or an off-taste stranger is weaker, and a familiar track is none.
     */
    fun noveltyScore(
        brain: MusicBrain,
        input: MusicRankInput,
        anchors: List<String>,
        genre: String? = resolvedGenre(brain, input),
    ): Double {
        val artist = input.artistKey
        if (artist.isEmpty()) return 0.0
        return when {
            artist !in brain.seenArtists -> {
                if (isTasteAdjacent(brain, input, anchors, genre)) {
                    NOVEL_ARTIST_SCORE
                } else {
                    NOVEL_ARTIST_OFF_TASTE_SCORE
                }
            }

            input.trackId.isNotEmpty() && input.trackId !in brain.trackPlays -> {
                UNHEARD_TRACK_SCORE
            }

            else -> {
                0.0
            }
        }
    }

    internal fun candidateSignals(
        brain: MusicBrain,
        input: MusicRankInput,
        anchors: List<String>,
        bucket: MusicTimeBucket,
        artistContext: Map<String, Double>,
        nowMs: Long,
    ): CandidateSignals {
        val artist = input.artistKey
        val genre = resolvedGenre(brain, input)
        val fam = brain.artistAffinity[artist]?.score ?: 0.0
        val act = squash(baseLevelActivation(brain, input.trackId, nowMs))
        val rot = (brain.recentRotation[artist] ?: 0.0).coerceIn(0.0, 1.0)
        val prox = (genre?.let { brain.genreAffinity[it] } ?: 0.0).coerceIn(0.0, 1.0)
        val cooc = coocScore(brain, artist, anchors)
        val ctx =
            (contextScore(brain, bucket, genre) + (artistContext[artist] ?: 0.0))
                .coerceIn(0.0, 1.0)
        val novelty = noveltyScore(brain, input, anchors, genre)
        val track = (brain.trackAffinity[input.trackId] ?: 0.0).coerceIn(0.0, 1.0)
        val related = relatedScore(brain, artist, anchors)
        val skip = skipPenalty(brain, input.trackId, nowMs)
        return CandidateSignals(
            fam = fam.coerceIn(0.0, 1.0),
            act = act.coerceIn(0.0, 1.0),
            rot = rot,
            prox = prox,
            cooc = cooc,
            ctx = ctx,
            discovery = novelty * brain.discoveryAppetite,
            track = track,
            related = related,
            skip = skip,
            cooldown = isInDislikeCooldown(brain, artist, nowMs),
            genre = genre,
        )
    }

    internal fun scoreSignals(
        signals: CandidateSignals,
        w: MusicSurfaceWeights,
    ): Double {
        val base =
            w.fam * signals.fam +
                w.act * signals.act +
                w.rot * signals.rot +
                w.prox * signals.prox +
                w.cooc * signals.cooc +
                w.ctx * signals.ctx +
                w.discovery * signals.discovery +
                w.track * signals.track +
                w.related * signals.related -
                w.skip * signals.skip
        val multiplier =
            if (signals.cooldown) MusicBrainParams.DISLIKE_COOLDOWN_MULTIPLIER else 1.0
        return base * multiplier
    }

    /**
     * The full pipeline: score → hard-drop blocked artists/tracks → sink dislike-cooldowns to
     * the end → compose to the surface's novelty target → spread long same-artist runs.
     */
    fun rank(
        brain: MusicBrain,
        inputs: List<MusicRankInput>,
        surface: String,
        nowMs: Long,
    ): List<Int> {
        if (inputs.size <= 1) return inputs.indices.toList()

        val w = surfaceWeights(surface)
        val bucket = MusicTimeBucket.fromTimestamp(nowMs)
        val anchors = brain.topArtists(MusicBrainParams.COOC_ANCHOR_ARTISTS).map { it.first }
        val artistContext = artistContextScores(brain, bucket)

        val signals =
            inputs.map { candidateSignals(brain, it, anchors, bucket, artistContext, nowMs) }
        val scores = signals.map { scoreSignals(it, w) }
        val order =
            inputs.indices
                .sortedWith(compareByDescending<Int> { scores[it] }.thenBy { it })
                .filterNot {
                    brain.isArtistBlocked(inputs[it].artistKey) || inputs[it].trackId in brain.blockedTracks
                }

        val (suppressed, primary) = order.partition { signals[it].cooldown }

        val target = surfaceTargetNovelty(surface, brain.discoveryAppetite)
        val novel = primary.filter { inputs[it].artistKey.isNotEmpty() && inputs[it].artistKey !in brain.seenArtists }.toSet()
        val adjacent = primary.filter { it in novel && isTasteAdjacent(brain, inputs[it], anchors, signals[it].genre) }.toSet()
        val composed = composeToRatio(primary, novel, adjacent, target)

        val maxRun =
            if (surface == SURFACE_RADIO) {
                MusicBrainParams.RADIO_MAX_CONSECUTIVE_ARTIST
            } else {
                MusicBrainParams.MAX_CONSECUTIVE_ARTIST
            }
        return spreadArtists(composed + suppressed, inputs, maxRun)
    }

    /**
     * Why one candidate lands where it does on a surface: contributions in descending
     * weight, so logs and diagnostics can explain a recommendation without re-scoring.
     */
    fun explain(
        brain: MusicBrain,
        input: MusicRankInput,
        surface: String,
        nowMs: Long,
    ): MusicExplanation {
        val w = surfaceWeights(surface)
        val bucket = MusicTimeBucket.fromTimestamp(nowMs)
        val anchors = brain.topArtists(MusicBrainParams.COOC_ANCHOR_ARTISTS).map { it.first }
        val artistContext = artistContextScores(brain, bucket)
        val signals = candidateSignals(brain, input, anchors, bucket, artistContext, nowMs)
        val score = scoreSignals(signals, w)
        val parts =
            listOf(
                "artist affinity" to w.fam * signals.fam,
                "recent rotation" to w.rot * signals.rot,
                "play history" to w.act * signals.act,
                "genre fit" to w.prox * signals.prox,
                "co-listening" to w.cooc * signals.cooc,
                "time-of-day fit" to w.ctx * signals.ctx,
                "taste-adjacent discovery" to w.discovery * signals.discovery,
                "per-song affinity" to w.track * signals.track,
                "related artists" to w.related * signals.related,
                "past skips" to -(w.skip * signals.skip),
            ).filter { abs(it.second) > 0.0005 }
                .sortedByDescending { abs(it.second) }
        val reasons =
            parts
                .map { (label, contribution) ->
                    "$label ${if (contribution >= 0) "+" else "-"}${rounded(abs(contribution))}"
                }.toMutableList()
        if (signals.cooldown) reasons.add("dislike cooldown")
        if (reasons.isEmpty()) reasons.add("no learned signals")
        return MusicExplanation(
            trackId = input.trackId,
            artistKey = input.artistKey,
            surface = surface,
            score = score,
            reasons = reasons,
        )
    }

    private fun rounded(x: Double): String = ((x * 100).toInt() / 100.0).toString()

    /** Interleave familiar and novel picks toward the target ratio, adjacent novelty first. */
    internal fun composeToRatio(
        order: List<Int>,
        novel: Set<Int>,
        adjacent: Set<Int>,
        target: Double,
    ): List<Int> {
        val novelQueue = ArrayDeque(order.filter { it in novel && it in adjacent } + order.filter { it in novel && it !in adjacent })
        val familiarQueue = ArrayDeque(order.filter { it !in novel })
        val result = ArrayList<Int>(order.size)
        var novelCount = 0.0
        repeat(order.size) {
            val wantNovel =
                when {
                    novelQueue.isEmpty() -> false
                    familiarQueue.isEmpty() -> true
                    else -> (novelCount + 0.5) / (result.size + 1.0) < target
                }
            if (wantNovel) {
                result.add(novelQueue.removeFirst())
                novelCount += 1.0
            } else {
                result.add(familiarQueue.removeFirst())
            }
        }
        return result
    }

    /**
     * Break same-artist runs longer than [maxRun]. Short runs are GOOD for music
     * shelves (album blocks) — only long ones get broken, and only when a
     * different-artist candidate actually exists further down. [previousArtist]
     * seeds the run so a batch appended after an existing queue also avoids a
     * same-artist seam at the boundary. Unknown artists (empty key) never count
     * as a run — two unattributed tracks are not evidence of repetition.
     */
    internal fun spreadArtists(
        order: List<Int>,
        inputs: List<MusicRankInput>,
        maxRun: Int = MusicBrainParams.MAX_CONSECUTIVE_ARTIST,
        previousArtist: String? = null,
    ): List<Int> {
        val remaining = ArrayDeque(order)
        val result = ArrayList<Int>(order.size)
        var lastArtist: String? = previousArtist?.takeIf { it.isNotEmpty() }
        var run = if (lastArtist != null) maxRun else 0
        while (remaining.isNotEmpty()) {
            var pos = 0
            if (run >= maxRun && !lastArtist.isNullOrEmpty()) {
                val alt = remaining.indexOfFirst { inputs[it].artistKey != lastArtist }
                if (alt >= 0) pos = alt
            }
            val idx = remaining.removeAt(pos)
            val artist = inputs[idx].artistKey
            if (artist.isNotEmpty() && artist == lastArtist) {
                run += 1
            } else {
                run = 1
                lastArtist = artist
            }
            result.add(idx)
        }
        return result
    }

    /**
     * On Repeat: tracks ordered by raw ACT-R activation. Zero network — the caller
     * resolves display data from [MusicBrain.trackMeta]. Blocked artists and
     * blocked tracks are skipped; a track with no meta is kept (it just cannot be attributed).
     */
    fun heavyRotation(
        brain: MusicBrain,
        nowMs: Long,
        limit: Int,
    ): List<String> =
        brain.trackPlays.keys
            .asSequence()
            .filter { trackId ->
                if (trackId in brain.blockedTracks) return@filter false
                val meta = brain.trackMeta[trackId]
                meta == null || !brain.isArtistBlocked(meta.artistKey)
            }.map { it to baseLevelActivation(brain, it, nowMs) }
            .filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
            .toList()

    /**
     * Rediscover: one best track per loved-but-quiet artist — strong affinity,
     * enough counted plays, and nothing played for [MusicBrainParams.REDISCOVER_STALE_MS].
     * Ordered by affinity so the most-missed artist leads. Zero network.
     */
    fun rediscover(
        brain: MusicBrain,
        nowMs: Long,
        limit: Int,
    ): List<String> {
        val staleBefore = nowMs - MusicBrainParams.REDISCOVER_STALE_MS

        // One pass over the track library: the best-remembered track per artist
        // (most ring entries, then per-song affinity, newest play breaks ties).
        data class Best(
            val trackId: String,
            val plays: Int,
            val affinity: Double,
            val newest: Long,
        )
        val bestByArtist = HashMap<String, Best>()
        for ((trackId, meta) in brain.trackMeta) {
            if (trackId in brain.blockedTracks) continue
            val stamps = brain.trackPlays[trackId] ?: continue
            if (stamps.isEmpty()) continue
            val candidate =
                Best(
                    trackId = trackId,
                    plays = stamps.size,
                    affinity = brain.trackAffinity[trackId] ?: 0.0,
                    newest = stamps.max(),
                )
            val current = bestByArtist[meta.artistKey]
            if (current == null ||
                candidate.plays > current.plays ||
                (candidate.plays == current.plays && candidate.affinity > current.affinity) ||
                (candidate.plays == current.plays && candidate.affinity == current.affinity && candidate.newest > current.newest)
            ) {
                bestByArtist[meta.artistKey] = candidate
            }
        }

        return brain.artistAffinity.entries
            .asSequence()
            .filter { (key, aff) ->
                aff.plays >= MusicBrainParams.REDISCOVER_MIN_PLAYS &&
                    aff.score >= MusicBrainParams.REDISCOVER_MIN_SCORE &&
                    aff.lastPlayed in 1 until staleBefore &&
                    !brain.isArtistBlocked(key) &&
                    !isInDislikeCooldown(brain, key, nowMs)
            }.sortedByDescending { it.value.score }
            .mapNotNull { (key, _) -> bestByArtist[key]?.trackId }
            .take(limit)
            .toList()
    }

    /**
     * Time-of-day rotation: tracks the user actually plays in the CURRENT time
     * bucket, ranked by in-bucket play count with activation as the tie-break.
     * Bucket-conditional, so it complements (not duplicates) On Repeat. Zero network.
     */
    fun timeOfDayRotation(
        brain: MusicBrain,
        nowMs: Long,
        limit: Int,
    ): List<String> {
        val bucket = MusicTimeBucket.fromTimestamp(nowMs)
        return brain.trackPlays.entries
            .asSequence()
            .filter { (trackId, _) ->
                if (trackId in brain.blockedTracks) return@filter false
                val meta = brain.trackMeta[trackId]
                meta == null ||
                    (!brain.isArtistBlocked(meta.artistKey) && !isInDislikeCooldown(brain, meta.artistKey, nowMs))
            }.map { (trackId, stamps) ->
                Triple(trackId, stamps.count { MusicTimeBucket.fromTimestamp(it) == bucket }, stamps)
            }.filter { it.second >= MusicBrainParams.TIME_BUCKET_MIN_PLAYS }
            .sortedWith(
                compareByDescending<Triple<String, Int, List<Long>>> { it.second }
                    .thenByDescending { baseLevelActivation(brain, it.first, nowMs) },
            ).take(limit)
            .map { it.first }
            .toList()
    }
}
