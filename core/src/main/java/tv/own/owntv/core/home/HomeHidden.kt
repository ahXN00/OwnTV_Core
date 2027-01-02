package tv.own.owntv.core.home

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.model.MediaType

/**
 * The films, shows and channels a profile took off Home. Home only: unlike Customize's hide, they stay in
 * their own section, in History and in Favorites. Watching one again brings it back.
 */
class HomeHidden(
    private val customize: CustomizationStore,
    private val channelDao: ChannelDao,
    private val movieDao: MovieDao,
    private val seriesDao: SeriesDao,
    private val historyDao: HistoryDao,
) {
    /** How many are hidden, for the settings row that brings them back. */
    fun count(profileId: Long): Flow<Int> =
        combine(TYPES.map { customize.observe(profileId, it) }) { sections -> sections.sumOf { it.homeHidden.size } }

    /** Takes one item off Home. The key is read from the database: what Home shows carries the names given in Customize. */
    suspend fun hide(profileId: Long, type: MediaType, itemId: Long) = withContext(Dispatchers.IO) {
        val key = when (type) {
            MediaType.LIVE -> channelDao.getById(itemId)?.let(CustomizeKeys::channel)
            MediaType.MOVIE -> movieDao.getById(itemId)?.let(CustomizeKeys::movie)
            MediaType.SERIES -> seriesDao.getSeriesById(itemId)?.let(CustomizeKeys::series)
            else -> null
        } ?: return@withContext
        customize.hideFromHome(profileId, type, key, System.currentTimeMillis())
    }

    suspend fun showAll(profileId: Long) = TYPES.forEach { customize.showOnHome(profileId, it) }

    /** Puts back what was watched after it was hidden. Reads the history only while something is hidden. */
    internal suspend fun bringBackWatched(profileId: Long) {
        for (type in TYPES) {
            val hidden = customize.observe(profileId, type).first().homeHidden.mapValues { it.value.toLongOrNull() ?: 0L }
            if (hidden.isEmpty()) continue
            val back = watchedAgain(hidden, watchedByKey(profileId, type, hidden.values.min()))
            if (back.isNotEmpty()) customize.showOnHome(profileId, type, back)
        }
    }

    /** Item key and time of everything of [type] watched after [since]. */
    private suspend fun watchedByKey(profileId: Long, type: MediaType, since: Long): List<Pair<String, Long>> {
        suspend fun times(of: MediaType) =
            historyDao.watchedTimes(profileId, of).filter { it.at > since }.map { it.itemId to it.at }
        return when (type) {
            MediaType.LIVE -> times(type).mapNotNull { (id, at) -> channelDao.getById(id)?.let { CustomizeKeys.channel(it) to at } }
            MediaType.MOVIE -> times(type).mapNotNull { (id, at) -> movieDao.getById(id)?.let { CustomizeKeys.movie(it) to at } }
            else -> {
                // An episode counts for its show: not every player writes an entry for the show as well.
                val episodes = times(MediaType.EPISODE).mapNotNull { (id, at) -> seriesDao.getEpisodeById(id)?.let { it.seriesId to at } }
                (times(MediaType.SERIES) + episodes)
                    .mapNotNull { (id, at) -> seriesDao.getSeriesById(id)?.let { CustomizeKeys.series(it) to at } }
            }
        }
    }

    private companion object {
        val TYPES = listOf(MediaType.LIVE, MediaType.MOVIE, MediaType.SERIES)
    }
}

/** The keys of [hidden] (key to when it was hidden) that [watched] holds with a later time. */
internal fun watchedAgain(hidden: Map<String, Long>, watched: List<Pair<String, Long>>): Set<String> =
    watched.filter { (key, at) -> hidden[key]?.let { at > it } == true }.mapTo(HashSet()) { it.first }
