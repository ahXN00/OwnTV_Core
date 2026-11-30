package tv.own.owntv.core.metadata

import android.util.Log
import kotlinx.coroutines.delay
import tv.own.owntv.core.database.dao.MetadataDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.entity.MetadataCacheEntity
import tv.own.owntv.core.database.entity.VodTmdbMetaEntity

/**
 * Fills `vod_tmdb_meta` (TMDB year + rating per title) in the background so the Movies / Series filters
 * have something to filter on. It reuses [MetadataRepository]'s own match + fetch, so a title already
 * opened costs nothing and its match is shared with the detail screen.
 *
 * Quota-aware: every title costs a search and a details call on the metered default Worker, so the loop
 * paces itself, leaves [DAY_RESERVE] calls of the day for browsing, waits out a spent minute or hour
 * window, and stops for the day when the allowance is nearly gone. Resumable by construction: the work
 * list is "titles with no row yet", so a restart, a stop or a new sync simply continues.
 */
class VodMetaBackfill(
    private val repo: MetadataRepository,
    private val dao: MetadataDao,
    private val movieDao: MovieDao,
    private val seriesDao: SeriesDao,
    private val budget: MetadataBudget,
    /** True on the shared default Worker; a user's own TMDB key or server is not metered. */
    private val metered: suspend () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    enum class Result { DONE, ALLOWANCE_SPENT, OFFLINE }

    /** Runs until nothing is pending, the day's allowance is spent, or TMDB stops answering. */
    suspend fun run(sourceIds: List<Long>): Result {
        if (sourceIds.isEmpty()) return Result.DONE
        val pace = if (metered()) PACE_MS else PACE_UNMETERED_MS
        while (true) {
            val retryBefore = now() - RETRY_MS
            val movies = movieDao.pendingTmdbMeta(sourceIds, retryBefore, BATCH)
            val series = seriesDao.pendingTmdbMeta(sourceIds, retryBefore, BATCH)
            if (movies.isEmpty() && series.isEmpty()) return Result.DONE
            for (m in movies) {
                gate()?.let { return it }
                val key = MetadataRepository.movieLocalKey(m)
                val hit = repo.resolveMovie(m)
                if (!record(key, MetadataRepository.TYPE_MOVIE, hit)) return Result.OFFLINE
                pause(pace)
            }
            for (s in series) {
                gate()?.let { return it }
                val key = MetadataRepository.seriesLocalKey(s)
                val hit = repo.resolveSeries(s)
                if (!record(key, MetadataRepository.TYPE_TV, hit)) return Result.OFFLINE
                pause(pace)
            }
        }
    }

    /** Null to go on; waits out a minute/hour window; a result to stop the run. */
    private suspend fun gate(): Result? {
        while (true) {
            val s = budget.status()
            if (s.remainingDay <= DAY_RESERVE) return Result.ALLOWANCE_SPENT
            if (s.remainingMinute > MIN_HEADROOM && s.remainingHour > MIN_HEADROOM) return null
            pause(WINDOW_WAIT_MS)
        }
    }

    /**
     * Stores the outcome. A null [hit] is either "TMDB has nothing" (the repository left a match row, so
     * an empty marker is written and the title is left alone for a week) or a failed call (no row;
     * returns false so the run stops instead of marking the title as unmatched).
     */
    private suspend fun record(localKey: String, type: String, hit: MetadataCacheEntity?): Boolean {
        val t = now()
        if (hit != null) {
            dao.upsertVodMeta(VodTmdbMetaEntity(localKey, type, hit.year, hit.rating?.takeIf { it > 0.0 }, t))
            return true
        }
        val matched = dao.getMatch(MetadataRepository.maturityMatchKey(localKey, includeAdult = true))
            ?: dao.getMatch(MetadataRepository.maturityMatchKey(localKey, includeAdult = false))
        if (matched == null) {
            Log.w(TAG, "no answer from TMDB for $localKey; stopping this run")
            return false
        }
        dao.upsertVodMeta(VodTmdbMetaEntity(localKey, type, null, null, t))
        return true
    }

    companion object {
        private const val TAG = "VodMetaBackfill"
        const val BATCH = 40
        /** ~2 calls per title against a 40-a-minute window. */
        const val PACE_MS = 3_000L
        /** Own key / own server: nobody's shared pool, so only a courtesy gap between titles. */
        const val PACE_UNMETERED_MS = 400L
        const val WINDOW_WAIT_MS = 60_000L
        const val MIN_HEADROOM = 4
        /** Calls of the day's allowance kept for what the user is browsing. */
        const val DAY_RESERVE = 80
        const val RETRY_MS = 7L * 24 * 3600 * 1000
    }
}
