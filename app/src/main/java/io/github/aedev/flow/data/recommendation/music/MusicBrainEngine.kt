/*
 * Copyright (C) 2025-2026 Flow | A-EDev
 *
 * This file is part of Flow (https://github.com/Flow-Tube/Flow).
 */

package io.github.aedev.flow.data.recommendation.music

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.aedev.flow.data.contentfilter.aislist.AiListRepository
import io.github.aedev.flow.data.local.PlayerPreferences
import io.github.aedev.flow.data.localmedia.LocalMediaIds
import io.github.aedev.flow.data.localmedia.LocalMediaStore
import io.github.aedev.flow.data.localmedia.artistFor
import io.github.aedev.flow.data.music.model.ArtistDetails
import io.github.aedev.flow.data.music.model.MusicArtist
import io.github.aedev.flow.data.music.model.MusicPlaylist
import io.github.aedev.flow.data.music.model.MusicTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The music taste engine facade: owns the resident [MusicBrain], serializes all
 * access through one mutex, and debounces persistence. Constructor does no I/O —
 * state loads lazily on first use, never on the app cold-start path.
 *
 * Unlike the video engine's legacy statics, this is plain Hilt constructor
 * injection: no getInstance, no companion forwarding.
 */
@Singleton
class MusicBrainEngine
    @Inject
    constructor(
        @ApplicationContext private val appContext: Context,
        private val backfill: MusicBrainBackfill,
        private val aiList: AiListRepository,
    ) {
        companion object {
            private const val TAG = "MusicBrainEngine"
            private const val SAVE_DEBOUNCE_MS = 5000L
        }

        private val storage = MusicBrainStorage(appContext)
        private val statsStorage = MusicStatsStorage(appContext)
        private val playerPreferences by lazy { PlayerPreferences(appContext) }

        private val mutex = Mutex()
        private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var pendingSaveJob: Job? = null

        private var brain = MusicBrain()

        /** Monthly listening aggregates for the recap surfaces — device-local, never synced. */
        private var ledger = MusicStatsLedger()
        private var isInitialized = false

        private val _hiddenArtists = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())

        /**
         * Blocked + dislike-cooldown artists in every matchable key form, kept
         * current across feedback, unblock, import and sync. Shelf composers
         * combine this so feedback removes an artist from every section at once.
         */
        val hiddenArtists: kotlinx.coroutines.flow.StateFlow<Set<String>> = _hiddenArtists

        /**
         * The automatic queue's filter view, republished under the mutex so a player
         * callback can decide an append without suspending or racing a mutation.
         */
        @Volatile private var autoQueue: MusicBrainAutoQueueState = MusicBrainAutoQueueState()

        val autoQueueSnapshot: MusicBrainAutoQueueState get() = autoQueue

        /** The listener's artist-wait chip, in songs by other artists; 0 disables the wait. */
        @Volatile private var radioArtistGapSongs = MusicBrainParams.ARTIST_GAP_DEFAULT_SONGS

        /** The listener's heard-window chip, in days; 0 disables the window. */
        @Volatile private var radioHeardWindowDays = MusicBrainParams.HEARD_WINDOW_DEFAULT_DAYS

        /**
         * Keeps the automatic queue in step with the radio variety chips. Safe to call
         * from a preference collector before the brain has loaded; the next state build
         * picks the values up.
         */
        fun setRadioVariety(
            artistGapSongs: Int,
            heardWindowDays: Int,
        ) {
            val gap =
                artistGapSongs.takeIf { it in MusicBrainParams.ARTIST_GAP_CHOICES }
                    ?: MusicBrainParams.ARTIST_GAP_DEFAULT_SONGS
            val days =
                heardWindowDays.takeIf { it in MusicBrainParams.HEARD_WINDOW_CHOICES }
                    ?: MusicBrainParams.HEARD_WINDOW_DEFAULT_DAYS
            if (gap == radioArtistGapSongs && days == radioHeardWindowDays) return
            radioArtistGapSongs = gap
            radioHeardWindowDays = days
            if (!isInitialized) return
            saveScope.launch {
                try {
                    mutex.withLock { refreshFeedbackStateLocked() }
                } catch (e: Exception) {
                    Log.w(TAG, "Radio variety refresh failed: ${e.message}")
                }
            }
        }

        /** Must run with the mutex held (or during single-threaded init). */
        private fun refreshFeedbackStateLocked() {
            val now = System.currentTimeMillis()
            _hiddenArtists.value = MusicBrainLearn.hiddenArtistKeys(brain, now)
            autoQueue = buildAutoQueueStateLocked(now)
        }

        /** Must run with the mutex held. */
        private fun buildAutoQueueStateLocked(nowMs: Long): MusicBrainAutoQueueState {
            val lastPlayed = HashMap<String, Long>(brain.trackPlays.size)
            brain.trackPlays.forEach { (id, plays) -> plays.maxOrNull()?.let { lastPlayed[id] = it } }
            for (start in brain.recentStarts) {
                if ((lastPlayed[start.trackId] ?: Long.MIN_VALUE) < start.startedAt) lastPlayed[start.trackId] = start.startedAt
            }
            return MusicBrainAutoQueueState(
                hiddenArtists = _hiddenArtists.value,
                blockedTracks = brain.blockedTracks.toHashSet(),
                lastPlayedAt = lastPlayed,
                cooledTitles = cooledTitlesLocked(lastPlayed, nowMs),
                heardWindowDays = radioHeardWindowDays,
                artistGapSongs = radioArtistGapSongs,
            )
        }

        /** Must run with the mutex held. */
        private fun cooledTitlesLocked(
            lastPlayed: Map<String, Long>,
            nowMs: Long,
        ): Set<String> {
            val windowMs = radioHeardWindowDays * MusicBrainParams.MS_PER_DAY
            if (windowMs <= 0) return emptySet()
            val titles = HashSet<String>()
            lastPlayed.forEach { (id, at) ->
                if (nowMs - at >= windowMs) return@forEach
                val title = brain.trackMeta[id]?.title?.let(MusicAutoQueuePolicy::normalizeTitle) ?: return@forEach
                if (title.isNotEmpty()) titles.add(title)
            }
            return titles
        }

        /** Previous counted artist + timestamp, for session co-occurrence. Ephemeral, never persisted. */
        private var lastCounted: Pair<String, Long>? = null

        suspend fun ensureInitialized() {
            if (isInitialized) return
            // CPU-bound init (backfill replay) runs on Default so it never occupies
            // the app's limited disk/network dispatcher threads.
            withContext(Dispatchers.Default) {
                mutex.withLock {
                    if (isInitialized) return@withLock
                    brain = storage.load() ?: MusicBrain()
                    ledger = statsStorage.load() ?: MusicStatsLedger()
                    if (!brain.backfilled) {
                        backfill.run(brain, System.currentTimeMillis())
                        brain.backfilled = true
                        storage.save(brain)
                    }
                    isInitialized = true
                    refreshFeedbackStateLocked()
                    Log.i(TAG, "Initialized: plays=${brain.totalPlays} artists=${brain.artistAffinity.size}")
                }
            }
        }

        /**
         * One completed playback session for [track], with [playedFraction] =
         * actualPlayedTime / duration (wall-clock while playing, so seek-immune).
         * Milestones are crossed once from zero — a relisten is simply a new session.
         */
        suspend fun onListenSession(
            track: MusicTrack,
            playedFraction: Double,
            genre: String? = null,
            playedMs: Long = 0L,
        ) {
            if (track.videoId.isBlank()) return
            val pct = playedFraction.coerceIn(0.0, 1.0)
            if (playerPreferences.isDeepFlowCurrentlyActive()) return
            if (LocalMediaIds.isLocal(track.videoId)) {
                recordLocalListen(track, pct, playedMs)
                return
            }
            ensureInitialized()

            val signal =
                track
                    .toMusicSignal(pct)
                    .copy(genre = genre?.trim()?.lowercase()?.takeIf { it.isNotEmpty() })
            if (signal.artistKey.isEmpty()) {
                Log.w(TAG, "listen ${track.videoId} has no artist key")
                return
            }
            // Sub-milestone sessions teach the brain nothing, but their listening
            // time still belongs in the recap ledger's minutes.
            val crossed = MusicBrainLearn.newlyCrossed(0.0, pct)
            val now = System.currentTimeMillis()
            // A deliberate quick pass: before the listen counts, and long enough not
            // to be a failed load that moved on.
            val skippedQuickly =
                pct < MusicBrainParams.SKIP_MAX_PERCENT && playedMs >= MusicBrainParams.SKIP_MIN_PLAY_MS
            mutex.withLock {
                val wasNewArtist = signal.artistKey !in brain.seenArtists
                var counted = false
                if (crossed.isNotEmpty()) {
                    val coArtist =
                        lastCounted
                            ?.takeIf { now - it.second < MusicBrainParams.SESSION_GAP_MS && it.first != signal.artistKey }
                            ?.first
                    counted = MusicBrainLearn.applyMusicSignal(brain, signal, crossed, now, coArtist)
                    if (counted) lastCounted = signal.artistKey to now
                    Log.i(TAG, "listen ${track.videoId} pct=${"%.2f".format(pct)} counted=$counted artist=${signal.artistKey}")
                } else {
                    Log.d(TAG, "listen ${track.videoId} pct=$pct below first milestone")
                }
                if (skippedQuickly && !counted) {
                    MusicBrainLearn.applySkip(brain, signal.trackId, signal.artistKey, now)
                    refreshFeedbackStateLocked()
                }
                MusicStatsLedgerOps.record(
                    ledger,
                    now,
                    artistKey = signal.artistKey,
                    artistName = signal.artistDisplay,
                    trackId = signal.trackId,
                    trackTitle = signal.title,
                    genre = signal.genre,
                    listenedMs = playedMs,
                    counted = counted,
                    newArtist = counted && wasNewArtist,
                    skipped = crossed.isEmpty(),
                    artworkUrl = track.thumbnailUrl,
                )
            }
            scheduleDebouncedSave()
        }

        /**
         * A device file teaches the brain nothing, since its id names no YouTube song, but its
         * listening still belongs in the recap (#2854). It counts once it crosses the first milestone,
         * as a streamed song does, is credited to its own artist tag, and never counts as a discovery.
         */
        private suspend fun recordLocalListen(
            track: MusicTrack,
            pct: Double,
            playedMs: Long,
        ) {
            ensureInitialized()
            val artist = localArtistOf(track)
            val counted = MusicBrainLearn.newlyCrossed(0.0, pct).isNotEmpty()
            mutex.withLock {
                MusicStatsLedgerOps.record(
                    ledger,
                    System.currentTimeMillis(),
                    artistKey = artist?.let { localArtistKey(it, ledgerArtistNamesLocked()) }.orEmpty(),
                    artistName = artist.orEmpty(),
                    trackId = track.videoId,
                    trackTitle = track.title,
                    genre = null,
                    listenedMs = playedMs,
                    counted = counted,
                    newArtist = false,
                    skipped = !counted,
                    artworkUrl = track.thumbnailUrl,
                )
            }
            scheduleDebouncedSave()
        }

        private suspend fun localArtistOf(track: MusicTrack): String? {
            val id = LocalMediaIds.mediaStoreId(track.videoId) ?: return null
            val credit =
                withContext(Dispatchers.IO) {
                    runCatching { LocalMediaStore(appContext.contentResolver).songCredit(id) }.getOrNull()
                }
            return credit?.artistFor(track.artist)
        }

        /** Every artist the recap ledger has named, newest month last so its spelling wins. */
        private fun ledgerArtistNamesLocked(): Map<String, String> =
            ledger.months.entries
                .sortedBy { it.key }
                .fold(HashMap()) { names, (_, month) -> names.apply { putAll(month.artistNames) } }

        /**
         * Fire-and-forget wrapper for callers whose own scope may already be dead
         * (e.g. a Service's lifecycleScope during onDestroy). Runs on the engine's
         * process-scoped scope so teardown-time sessions are never dropped.
         */
        fun onListenSessionAsync(
            track: MusicTrack,
            playedFraction: Double,
            genre: String? = null,
            playedMs: Long = 0L,
        ) {
            saveScope.launch {
                try {
                    onListenSession(track, playedFraction, genre, playedMs)
                } catch (e: Exception) {
                    Log.w(TAG, "Listen session failed: ${e.message}")
                }
            }
        }

        /** An explicit like counts as a full play regardless of progress and floors the score at 0.8. */
        suspend fun onExplicitLike(track: MusicTrack) {
            if (track.videoId.isBlank() || LocalMediaIds.isLocal(track.videoId)) return
            if (playerPreferences.isDeepFlowCurrentlyActive()) return
            ensureInitialized()

            val signal = track.toMusicSignal(0.0).copy(isExplicitLike = true)
            if (signal.artistKey.isEmpty()) return
            val now = System.currentTimeMillis()
            mutex.withLock {
                val wasNewArtist = signal.artistKey !in brain.seenArtists
                val counted = MusicBrainLearn.applyMusicSignal(brain, signal, emptyList(), now, coArtist = null)
                if (counted) {
                    lastCounted = signal.artistKey to now
                    MusicStatsLedgerOps.record(
                        ledger,
                        now,
                        artistKey = signal.artistKey,
                        artistName = signal.artistDisplay,
                        trackId = signal.trackId,
                        trackTitle = signal.title,
                        genre = null,
                        listenedMs = 0L,
                        counted = true,
                        newArtist = wasNewArtist,
                    )
                }
            }
            scheduleDebouncedSave()
        }

        /**
         * Reorder candidates for a surface ("quick_picks", "radio", "similar",
         * "discover", …). A cold brain returns the input order unchanged; blocked
         * artists and tracks the AI filter hides are removed even from single-item lists.
         */
        suspend fun rankTracks(
            candidates: List<MusicTrack>,
            surface: String,
        ): List<MusicTrack> {
            val ai = aiList.currentMatcher()
            val tracks = if (ai.isMusicActive) candidates.filterNot(ai::hides) else candidates
            if (tracks.isEmpty()) return tracks
            ensureInitialized()
            return withContext(Dispatchers.Default) {
                mutex.withLock {
                    if (tracks.size == 1) {
                        val key = tracks[0].primaryArtistKey()
                        if (brain.isArtistBlocked(key) || tracks[0].videoId in brain.blockedTracks) emptyList() else tracks
                    } else {
                        val inputs = tracks.map { MusicRankInput(trackId = it.videoId, artistKey = it.primaryArtistKey()) }
                        MusicBrainRanker.rank(brain, inputs, surface, System.currentTimeMillis()).map { tracks[it] }
                    }
                }
            }
        }

        /**
         * Order a radio append batch so adjacent tracks never share an artist (when an
         * alternative exists), seeded with the current queue tail so the seam between
         * the queue and the appended batch is covered too. Pure sequencing — candidates
         * are already ranked and block/cooldown-filtered by [rankTracks] on the radio
         * surface. Pass more candidates than [limit] so the spread has real alternatives.
         */
        fun sequenceRadioBatch(
            candidates: List<MusicTrack>,
            previousTrack: MusicTrack?,
            limit: Int,
        ): List<MusicTrack> {
            if (candidates.isEmpty() || limit <= 0) return emptyList()
            val inputs = candidates.map { MusicRankInput(trackId = it.videoId, artistKey = it.primaryArtistKey()) }
            val order =
                MusicBrainRanker.spreadArtists(
                    order = inputs.indices.toList(),
                    inputs = inputs,
                    maxRun = MusicBrainParams.RADIO_MAX_CONSECUTIVE_ARTIST,
                    previousArtist = previousTrack?.primaryArtistKey(),
                )
            return order.take(limit).map { candidates[it] }
        }

        /**
         * Highest-affinity artists with routable browseIds — the seeds for artist
         * and fans-also-like lanes. Blocked artists never surface.
         */
        suspend fun topArtistKeys(limit: Int): List<String> {
            ensureInitialized()
            return mutex.withLock {
                brain
                    .topArtists(limit * 4)
                    .map { it.first }
                    .filter { isIdKeyedArtist(it) && !brain.isArtistBlocked(it) }
                    .take(limit)
            }
        }

        /** Store the "fans also like" edges fetched for [artistKey] — platform knowledge for lanes and mixes. */
        suspend fun recordArtistRelated(
            artistKey: String,
            relatedKeys: List<String>,
        ) {
            ensureInitialized()
            mutex.withLock { MusicBrainLearn.recordArtistRelated(brain, artistKey, relatedKeys) }
            scheduleDebouncedSave()
        }

        /**
         * Related artists of the listener's top artists that the radio has not drawn from yet,
         * unseen ones first, so radio top-ups can add a source beyond the seed's own playlist.
         */
        suspend fun unusedRelatedArtistKeys(
            exclude: Set<String>,
            limit: Int,
        ): List<String> {
            if (limit <= 0) return emptyList()
            ensureInitialized()
            val now = System.currentTimeMillis()
            return mutex.withLock {
                val anchors =
                    brain
                        .topArtists(MusicBrainParams.COOC_ANCHOR_ARTISTS)
                        .map { it.first }
                        .filter { !brain.isArtistBlocked(it) }
                val unseen = LinkedHashSet<String>()
                val seen = LinkedHashSet<String>()
                for (anchor in anchors) {
                    for (key in brain.artistRelated[anchor].orEmpty()) {
                        if (key.isEmpty() || key in exclude || !isIdKeyedArtist(key)) continue
                        if (brain.isArtistBlocked(key) || MusicBrainRanker.isInDislikeCooldown(brain, key, now)) continue
                        if (key in brain.seenArtists) seen.add(key) else unseen.add(key)
                    }
                }
                (unseen + seen).take(limit)
            }
        }

        /** Why [track] ranks where it does on [surface]; null when a block keeps it out. */
        suspend fun explainTrack(
            track: MusicTrack,
            surface: String,
        ): MusicExplanation? {
            ensureInitialized()
            return mutex.withLock {
                val artist = track.primaryArtistKey()
                if (brain.isArtistBlocked(artist) || track.videoId in brain.blockedTracks) return@withLock null
                MusicBrainRanker.explain(
                    brain,
                    MusicRankInput(trackId = track.videoId, artistKey = artist),
                    surface,
                    System.currentTimeMillis(),
                )
            }
        }

        /** Co-occurrence-clustered Daily Mix seeds; empty until real multi-artist sessions exist. */
        suspend fun dailyMixes(maxMixes: Int): List<DailyMixSeed> {
            ensureInitialized()
            return mutex.withLock { MusicBrainMixes.dailyMixes(brain, System.currentTimeMillis(), maxMixes) }
        }

        /** The display-ready taste projection for stats/recap surfaces. */
        suspend fun tasteProfile(): MusicTasteProfile {
            ensureInitialized()
            return mutex.withLock { MusicBrainProfile.tasteProfile(brain, System.currentTimeMillis()) }
        }

        /** On Repeat, rendered entirely from local meta — zero network. */
        suspend fun heavyRotationTracks(limit: Int): List<MusicTrack> =
            localShelf(limit) { now, cap -> MusicBrainRanker.heavyRotation(brain, now, cap) }

        /** Loved-but-quiet artists' best tracks — zero network. */
        suspend fun rediscoverTracks(limit: Int): List<MusicTrack> =
            localShelf(limit) { now, cap -> MusicBrainRanker.rediscover(brain, now, cap) }

        /** Tracks the user actually plays at this time of day — zero network. */
        suspend fun timeOfDayTracks(limit: Int): List<MusicTrack> =
            localShelf(limit) { now, cap -> MusicBrainRanker.timeOfDayRotation(brain, now, cap) }

        /**
         * The brain's history with one artist, matched across both key forms.
         * Null when the brain has never counted a play for them.
         */
        suspend fun artistInsights(
            artistId: String?,
            artistName: String,
        ): MusicArtistInsights? {
            ensureInitialized()
            return mutex.withLock {
                val keys =
                    buildSet {
                        add(musicArtistKey(artistId, artistName))
                        artistName
                            .trim()
                            .lowercase()
                            .takeIf { it.isNotEmpty() }
                            ?.let { add(it) }
                    }
                val affinity = keys.mapNotNull { brain.artistAffinity[it] }.maxByOrNull { it.plays }
                if (affinity == null || affinity.plays <= 0) return@withLock null
                val topTracks =
                    brain.trackMeta.entries
                        .filter { it.value.artistKey in keys }
                        .mapNotNull { (id, _) ->
                            brain.trackPlays[id]?.takeIf { it.isNotEmpty() }?.let { Triple(id, it.size, it.max()) }
                        }.sortedWith(
                            compareByDescending<Triple<String, Int, Long>> { it.second }.thenByDescending { it.third },
                        ).take(10)
                        .mapNotNull { trackFromMeta(it.first) }
                MusicArtistInsights(plays = affinity.plays, liked = affinity.liked, topTracks = topTracks)
            }
        }

        /** Read-only copy of the learned genre/mood affinities (lowercased keys). */
        suspend fun genreAffinitySnapshot(): Map<String, Double> {
            ensureInitialized()
            return mutex.withLock { HashMap(brain.genreAffinity) }
        }

        /** Every key form of every artist with counted plays — badge lookups on artist pages. */
        suspend fun listenedArtistKeys(): Set<String> {
            ensureInitialized()
            return mutex.withLock {
                val out = HashSet<String>()
                for ((key, affinity) in brain.artistAffinity) {
                    if (affinity.plays <= 0 || brain.isArtistBlocked(key)) continue
                    out.add(key)
                    affinity.display.takeIf { it.isNotBlank() }?.let { out.add(it.trim().lowercase()) }
                }
                out
            }
        }

        private suspend fun localShelf(
            limit: Int,
            pick: (nowMs: Long, cap: Int) -> List<String>,
        ): List<MusicTrack> {
            ensureInitialized()
            return mutex.withLock {
                pick(System.currentTimeMillis(), limit.coerceIn(1, 100))
                    .mapNotNull { trackId -> trackFromMeta(trackId) }
            }
        }

        /** Must run with the mutex held. */
        private fun trackFromMeta(trackId: String): MusicTrack? {
            val meta = brain.trackMeta[trackId] ?: return null
            return MusicTrack(
                videoId = trackId,
                title = meta.title,
                artist = meta.artist,
                thumbnailUrl = meta.thumbnail,
                duration = 0,
                channelId = if (isIdKeyedArtist(meta.artistKey)) meta.artistKey else "",
                artists =
                    listOf(
                        MusicArtist(
                            name = meta.artist,
                            id = meta.artistKey.takeIf { isIdKeyedArtist(it) },
                        ),
                    ),
            )
        }

        suspend fun dislikeArtist(
            artistId: String?,
            artistName: String,
        ) {
            ensureInitialized()
            mutex.withLock {
                val key = musicArtistKey(artistId, artistName)
                stampDisplayLocked(key, artistName)
                MusicBrainLearn.applyDislike(brain, key, System.currentTimeMillis())
                MusicStatsLedgerOps.recordSaidNo(ledger, System.currentTimeMillis(), key, artistName.trim(), blocked = false)
                refreshFeedbackStateLocked()
            }
            scheduleDebouncedSave()
        }

        suspend fun blockArtist(
            artistId: String?,
            artistName: String,
        ) {
            ensureInitialized()
            mutex.withLock {
                val key = musicArtistKey(artistId, artistName)
                stampDisplayLocked(key, artistName)
                MusicBrainLearn.blockArtist(brain, key)
                MusicStatsLedgerOps.recordSaidNo(ledger, System.currentTimeMillis(), key, artistName.trim(), blocked = true)
                refreshFeedbackStateLocked()
            }
            scheduleDebouncedSave()
        }

        /**
         * Feedback on a never-listened artist has no affinity row yet; without a
         * display name an id key could never match name-keyed shelf tracks.
         */
        private fun stampDisplayLocked(
            key: String,
            artistName: String,
        ) {
            if (key.isEmpty() || artistName.isBlank()) return
            val affinity = brain.artistAffinity.getOrPut(key) { MusicAffinity() }
            if (affinity.display.isBlank()) affinity.display = artistName.trim()
        }

        suspend fun setFavouriteArtist(
            artistId: String?,
            artistName: String,
            favourite: Boolean,
        ) {
            ensureInitialized()
            mutex.withLock {
                MusicBrainLearn.setFavouriteArtist(brain, musicArtistKey(artistId, artistName), artistName.trim(), favourite)
                refreshFeedbackStateLocked()
            }
            scheduleDebouncedSave()
        }

        suspend fun unblockArtist(artistKey: String) {
            ensureInitialized()
            mutex.withLock {
                MusicBrainLearn.unblockArtist(brain, artistKey.trim())
                refreshFeedbackStateLocked()
            }
            scheduleDebouncedSave()
        }

        suspend fun getBlockedArtists(): List<String> {
            ensureInitialized()
            return mutex.withLock { brain.blockedArtists.sorted() }
        }

        /** Blocked artists as (key, display name) — id keys are opaque, the UI needs names. */
        suspend fun getBlockedArtistsWithNames(): List<Pair<String, String>> {
            ensureInitialized()
            return mutex.withLock {
                brain.blockedArtists
                    .map { key ->
                        val display =
                            brain.artistAffinity[key]?.display?.takeIf { it.isNotBlank() }
                                ?: brain.trackMeta.values
                                    .firstOrNull { it.artistKey == key }
                                    ?.artist
                                ?: key
                        key to display
                    }.sortedBy { it.second.lowercase() }
            }
        }

        /** Blocked songs as (videoId, display label) for the hidden-content screen. */
        suspend fun getBlockedTracksWithNames(): List<Pair<String, String>> {
            ensureInitialized()
            return mutex.withLock {
                brain.blockedTracks
                    .map { id ->
                        val meta = brain.trackMeta[id]
                        val label =
                            when {
                                meta == null -> id
                                meta.artist.isBlank() -> meta.title.ifBlank { id }
                                else -> "${meta.title.ifBlank { id }} — ${meta.artist}"
                            }
                        id to label
                    }.sortedBy { it.second.lowercase() }
            }
        }

        /**
         * A song the listener blocked permanently. The display metadata is remembered
         * first so the hidden-content screen can name it even when it was never played.
         */
        suspend fun blockTrack(track: MusicTrack) {
            if (track.videoId.isBlank() || LocalMediaIds.isLocal(track.videoId)) return
            ensureInitialized()
            mutex.withLock {
                rememberTrackMetaLocked(track)
                MusicBrainLearn.blockTrack(brain, track.videoId)
                refreshFeedbackStateLocked()
            }
            scheduleDebouncedSave()
        }

        suspend fun unblockTrack(trackId: String) {
            ensureInitialized()
            mutex.withLock {
                MusicBrainLearn.unblockTrack(brain, trackId.trim())
                refreshFeedbackStateLocked()
            }
            scheduleDebouncedSave()
        }

        private fun rememberTrackMetaLocked(track: MusicTrack) {
            if (track.videoId.isBlank() || track.title.isBlank()) return
            if (brain.trackMeta.containsKey(track.videoId)) return
            val primary = track.artists.firstOrNull()
            brain.trackMeta[track.videoId] =
                MusicTrackMeta(
                    title = track.title,
                    artist = (primary?.name ?: track.artist).trim(),
                    artistKey = track.primaryArtistKey(),
                    thumbnail = track.thumbnailUrl,
                )
        }

        /**
         * One song start. Recorded for every non-local, non-video-list play, so the
         * radio's artist window counts manual listening too, not just its own picks.
         */
        suspend fun recordSongStart(track: MusicTrack) {
            if (track.videoId.isBlank() || LocalMediaIds.isLocal(track.videoId)) return
            ensureInitialized()
            val now = System.currentTimeMillis()
            mutex.withLock {
                rememberTrackMetaLocked(track)
                MusicBrainLearn.recordStart(brain, MusicStart(track.videoId, track.primaryArtistKey(), now), now)
                refreshFeedbackStateLocked()
            }
            scheduleDebouncedSave()
        }

        /** Fire-and-forget start, safe from a service callback whose scope may be torn down. */
        fun recordSongStartAsync(track: MusicTrack) {
            if (track.videoId.isBlank() || LocalMediaIds.isLocal(track.videoId)) return
            saveScope.launch {
                try {
                    recordSongStart(track)
                } catch (e: Exception) {
                    Log.w(TAG, "Song start failed: ${e.message}")
                }
            }
        }

        /**
         * The automatic queue's gate: drops blocked songs and artists, songs heard inside
         * the heard window, titles the queue already holds (manual songs included) and the
         * excess of an artist the song wait has no room for. Never touches [queue] itself.
         */
        suspend fun approveAutoRecommendations(
            candidates: List<MusicTrack>,
            queue: List<MusicTrack>,
        ): List<MusicTrack> {
            if (candidates.isEmpty()) return candidates
            ensureInitialized()
            return mutex.withLock {
                val now = System.currentTimeMillis()
                MusicAutoQueuePolicy.approve(
                    candidates = candidates,
                    queue = queue,
                    state = buildAutoQueueStateLocked(now),
                    nowMs = now,
                )
            }
        }

        suspend fun exportBrainToStream(out: OutputStream) {
            ensureInitialized()
            mutex.withLock { storage.save(brain) }
            storage.exportToStream(out)
        }

        suspend fun importBrainFromStream(input: InputStream) {
            mutex.withLock {
                brain = storage.importFromStream(input)
                lastCounted = null
                isInitialized = true
                refreshFeedbackStateLocked()
            }
        }

        suspend fun resetBrain() {
            mutex.withLock {
                brain = MusicBrain()
                // Leave backfilled=false so the warm start can run again, matching desktop reset.
                lastCounted = null
                isInitialized = true
                refreshFeedbackStateLocked()
                storage.save(brain)
            }
        }

        /** Artwork per artist from the tracks the engine remembers, for recap portraits with no network. */
        internal suspend fun artistArtwork(): Map<String, String> {
            ensureInitialized()
            return mutex.withLock {
                brain.trackMeta.values
                    .filter { it.artistKey.isNotEmpty() && it.thumbnail.isNotBlank() }
                    .associate { it.artistKey to it.thumbnail }
            }
        }

        /** Counted plays in one month, without copying the ledger. */
        suspend fun monthPlays(monthKey: String): Int {
            ensureInitialized()
            return mutex.withLock { ledger.months[monthKey]?.plays ?: 0 }
        }

        /** Replaces the listening ledger with a restored one; the brain is untouched. */
        internal suspend fun restoreListeningStats(stats: MusicStatsStorage.SerializableStats) {
            ensureInitialized()
            mutex.withLock {
                ledger = stats.toLedger()
                statsStorage.replace(stats)
            }
        }

        /** Immutable snapshot of the listening ledger for the stats/recap surfaces. */
        internal suspend fun listeningStats(): MusicStatsStorage.SerializableStats {
            ensureInitialized()
            return mutex.withLock { ledger.toSerializable() }
        }

        private fun scheduleDebouncedSave() {
            pendingSaveJob?.cancel()
            pendingSaveJob =
                saveScope.launch {
                    delay(SAVE_DEBOUNCE_MS)
                    saveNow()
                }
        }

        /**
         * Waits for listen sessions still being learned, then writes a pending save now, before a profile switch
         * restarts the process. Sessions are learned first because each one schedules its own save.
         */
        suspend fun awaitWrites() {
            saveScope.coroutineContext.job.children
                .filter { it !== pendingSaveJob }
                .toList()
                .joinAll()
            val pending = pendingSaveJob ?: return
            if (!pending.isActive) return
            pending.cancel()
            saveNow()
        }

        private suspend fun saveNow() =
            mutex.withLock {
                storage.save(brain)
                statsStorage.save(ledger)
            }
    }

/** Primary-artist key for a UI track: browseId when known, lowercased name otherwise. */
internal fun MusicTrack.primaryArtistKey(): String {
    val primary = artists.firstOrNull()
    return musicArtistKey(primary?.id ?: channelId.takeIf { it.isNotBlank() }, primary?.name ?: artist)
}

/**
 * Matches on both key forms because [hidden] carries both: a track's id key when
 * it has one, and always its lowercased display name. EVERY credited artist is
 * tested, not just the primary — a blocked artist's collabs and album cards are
 * still that artist's output to the user.
 */
internal fun MusicTrack.isHiddenArtist(hidden: Set<String>): Boolean {
    if (hidden.isEmpty()) return false
    if (primaryArtistKey() in hidden) return true
    for (credited in artists) {
        if (musicArtistKey(credited.id, credited.name) in hidden) return true
        val creditedName = credited.name.trim().lowercase()
        if (creditedName.isNotEmpty() && creditedName in hidden) return true
    }
    val name = (artists.firstOrNull()?.name ?: artist).trim().lowercase()
    return name.isNotEmpty() && name in hidden
}

/**
 * Feedback filter for album/playlist cards. Their [MusicPlaylist.author] is a
 * display subtitle (album cards carry the release year there), so matching uses
 * the structured [MusicPlaylist.authorId]/[MusicPlaylist.authorName] first and
 * falls back to the subtitle only when it is all we have.
 */
internal fun MusicPlaylist.isHiddenAuthor(hidden: Set<String>): Boolean {
    if (hidden.isEmpty()) return false
    if (musicArtistKey(authorId, authorName ?: author) in hidden) return true
    return listOf(authorName, author).any { !it.isNullOrBlank() && it.trim().lowercase() in hidden }
}

internal fun ArtistDetails.isHiddenArtist(hidden: Set<String>): Boolean {
    if (hidden.isEmpty()) return false
    if (musicArtistKey(channelId.takeIf { it.isNotBlank() }, name) in hidden) return true
    val lowered = name.trim().lowercase()
    return lowered.isNotEmpty() && lowered in hidden
}

internal fun MusicTrack.toMusicSignal(pct: Double): MusicSignal {
    val primary = artists.firstOrNull()
    return MusicSignal(
        trackId = videoId,
        artistKey = primaryArtistKey(),
        artistDisplay = (primary?.name ?: artist).trim(),
        percentPlayed = pct,
        title = title,
        thumbnail = thumbnailUrl,
    )
}
