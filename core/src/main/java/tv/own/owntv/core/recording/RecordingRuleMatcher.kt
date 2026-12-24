package tv.own.owntv.core.recording

import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.RecordingRuleEntity
import tv.own.owntv.core.model.RecordingStatus

/**
 * "Record every showing of this title on this channel" — deciding *which* showings.
 *
 * Arithmetic and string work only, so every rule here is testable without a guide, a database or a
 * clock. [RecordingManager] does the scheduling.
 */
object RecordingRuleMatcher {

    /**
     * The form two programme titles are compared in.
     *
     * A guide is not consistent with itself: the same programme is `The News`, `The News (HD)`,
     * `THE NEWS`, `The News - Episode 4` and `The News [S2 E4]` across a week of XMLTV from one
     * provider. Folding is what makes "every showing" mean what the user meant rather than what the
     * provider happened to type.
     *
     * What is removed, and why each one:
     *
     * - **Case and surrounding space** — the cheapest and most common difference.
     * - **A trailing bracketed tag** — `(HD)`, `[S2 E4]`, `(Repeat)`, `(2024)`. These describe *this
     *   showing*, which is the opposite of what a title-match should key on.
     * - **A trailing episode suffix** after a dash or colon — `The News - Episode 4`. Keeping it
     *   would make every episode its own rule, which is precisely not "every showing".
     * - **Runs of whitespace and punctuation** — `The  News`, `The News.`, `The News:`.
     *
     * Deliberately **not** fuzzy. No edit distance, no substring matching: a rule that quietly starts
     * recording *Newsnight* because the user asked for *The News* is worse than one that misses a
     * showing, because the user finds out when the disk is full.
     */
    fun fold(title: String): String {
        var text = title.trim()
        // Repeatedly, because providers stack them: "The News (HD) [S2 E4]".
        while (true) {
            val stripped = TRAILING_TAG.replace(text, "").trim()
            if (stripped == text || stripped.isEmpty()) break
            text = stripped
        }
        text = EPISODE_SUFFIX.replace(text, "").trim()
        return text
            .lowercase()
            // Apostrophes are removed rather than turned into a space, so `Marvel's` and `Marvels`
            // fold together. Every other punctuation mark becomes a space, because there it really
            // does separate words — `Law & Order` must not become `laworder`.
            .replace(APOSTROPHES, "")
            .replace(PUNCTUATION, " ")
            .replace(WHITESPACE, " ")
            .trim()
    }

    /** Do these two titles name the same programme, as far as a series rule is concerned? */
    fun sameProgramme(a: String, b: String): Boolean {
        val left = fold(a)
        return left.isNotEmpty() && left == fold(b)
    }

    /**
     * Which of [programmes] this rule should create a timer for.
     *
     * Three things are excluded, and the order matters less than the fact that all three are:
     *
     * - **Anything that has already finished.** A rule is a standing instruction about the future;
     *   the archive is what catch-up recording is for.
     * - **Anything already in [existing]** — matched on `(channelId, programmeStartMs)`, the same
     *   identity the table's unique index uses. This is the de-duplication series recording needs, and it is
     *   what stops every guide refresh from re-scheduling the same week.
     * - **Anything whose title does not fold to the rule's key.** A guide row on the right channel
     *   at the right time is still the wrong programme if it is not the one asked for.
     *
     * A showing the user **cancelled by hand** stays excluded, because a cancelled row is still in
     * `existing`. That is deliberate: telling the app "not this one" and having it come back on the
     * next guide refresh would make the rule impossible to live with.
     */
    fun showingsToSchedule(
        titleKey: String,
        channelId: Long,
        programmes: List<EpgProgrammeEntity>,
        existing: List<RecordingEntity>,
        now: Long,
    ): List<EpgProgrammeEntity> {
        if (titleKey.isBlank()) return emptyList()
        val taken = existing
            .filter { it.channelId == channelId }
            .mapTo(HashSet()) { it.programmeStartMs }
        return programmes.filter { programme ->
            programme.stopMs > now &&
                programme.startMs !in taken &&
                fold(programme.title) == titleKey
        }
    }

    /** What a guide refresh asks of one rule. A row in [move] is a timer, one in [extend] is being recorded now. */
    data class Plan(
        val add: List<EpgProgrammeEntity>,
        val move: List<Pair<RecordingEntity, EpgProgrammeEntity>>,
        val extend: List<Pair<RecordingEntity, EpgProgrammeEntity>>,
    )

    /**
     * [showingsToSchedule], with a showing the guide has **moved** told apart from a new one: a second
     * row for it would record the same programme twice, and on a one-connection account the stale row
     * would take the connection from the right one.
     *
     * A showing belongs to a row this rule made when their times overlap:
     *
     * - a **timer** whose own start is no longer in the guide moves, however small the overlap;
     * - a **running** recording is never moved, only kept going when the programme now ends later;
     * - one already **recorded or cancelled** by hand keeps the showing from coming back.
     *
     * The last two, and a row still in the guide (two feeds can list one showing minutes apart), must
     * share at least half of the shorter showing, so back-to-back episodes whose listed times overlap by
     * a minute stay separate. No overlap means another showing — a repeat later in the day gets its own
     * row. Rows scheduled by hand are left as they are.
     */
    fun planFor(
        rule: RecordingRuleEntity,
        programmes: List<EpgProgrammeEntity>,
        existing: List<RecordingEntity>,
        now: Long,
    ): Plan {
        val showings = showingsToSchedule(rule.titleKey, rule.channelId, programmes, existing, now).sortedBy { it.startMs }
        val listed = programmes.filter { fold(it.title) == rule.titleKey }.groupBy { it.startMs }
        val own = existing.filter {
            it.ruleId == rule.id && it.channelId == rule.channelId && it.status in CLAIMING && fold(it.title) == rule.titleKey
        }
        val add = ArrayList<EpgProgrammeEntity>()
        val changed = LinkedHashMap<Long, Pair<RecordingEntity, EpgProgrammeEntity>>()
        for (showing in showings) {
            val start = showing.startMs
            val stop = showing.stopMs
            // The same showing from a second feed, already dealt with above.
            if ((add + changed.values.map { it.second }).any { mostlySame(it.startMs, it.stopMs, start, stop) }) continue
            val row = own.filter { row ->
                val stale = row.status == RecordingStatus.SCHEDULED && row.programmeStartMs !in listed
                row.id !in changed && if (stale) {
                    overlapMs(row.programmeStartMs, row.programmeStopMs, start, stop) > 0
                } else {
                    mostlySame(row.programmeStartMs, row.programmeStopMs, start, stop)
                }
            }.maxByOrNull { overlapMs(it.programmeStartMs, it.programmeStopMs, start, stop) }
            when {
                row == null -> add += showing
                row.programmeStartMs in listed -> Unit
                row.status == RecordingStatus.SCHEDULED -> changed[row.id] = row to showing
                row.status == RecordingStatus.RECORDING && stop > row.programmeStopMs -> changed[row.id] = row to showing
            }
        }
        // The start stayed and only the end moved.
        for (row in own) {
            if (row.id in changed) continue
            val same = listed[row.programmeStartMs].orEmpty()
            if (same.isEmpty() || same.any { it.stopMs == row.programmeStopMs }) continue
            val showing = same.maxBy { it.stopMs }
            if (row.status == RecordingStatus.SCHEDULED ||
                (row.status == RecordingStatus.RECORDING && showing.stopMs > row.programmeStopMs)
            ) {
                changed[row.id] = row to showing
            }
        }
        val (move, extend) = changed.values.partition { it.first.status == RecordingStatus.SCHEDULED }
        return Plan(add, move, extend)
    }

    private fun overlapMs(aStart: Long, aStop: Long, bStart: Long, bStop: Long): Long =
        (minOf(aStop, bStop) - maxOf(aStart, bStart)).coerceAtLeast(0)

    private fun mostlySame(aStart: Long, aStop: Long, bStart: Long, bStop: Long): Boolean {
        val overlap = overlapMs(aStart, aStop, bStart, bStop)
        return overlap > 0 && overlap * 2 >= minOf(aStop - aStart, bStop - bStart)
    }

    /** A failed or missed row does not hold on to its showing: moved to later, it can still be recorded. */
    private val CLAIMING = setOf(
        RecordingStatus.SCHEDULED, RecordingStatus.RECORDING, RecordingStatus.COMPLETED, RecordingStatus.CANCELLED,
    )

    /**
     * Rows this rule created that are still to come — what has to be cancelled when the user turns
     * the rule off. A showing already recorded, or being recorded now, is kept: the user asked to
     * stop recording *future* showings, not to throw away last week's.
     */
    fun pendingFor(ruleId: Long, recordings: List<RecordingEntity>): List<RecordingEntity> =
        recordings.filter { it.ruleId == ruleId && it.status == RecordingStatus.SCHEDULED }

    /** `(HD)`, `[S2 E4]`, `(Repeat)` at the very end. */
    private val TRAILING_TAG = Regex("""[\[(][^\[\]()]*[\])]\s*$""")

    /** `- Episode 4`, `: Part 2`, `- Ep. 12` at the very end. */
    private val EPISODE_SUFFIX = Regex(
        """\s*[-–—:]\s*(?:episode|ep\.?|part|pt\.?)\s*\d+\s*$""",
        RegexOption.IGNORE_CASE,
    )

    /** Straight and curly apostrophes, and the prime some feeds use for one. */
    private val APOSTROPHES = Regex("""['‘’ʼ′]""")

    private val PUNCTUATION = Regex("""[^\p{L}\p{N}]+""")
    private val WHITESPACE = Regex("""\s+""")
}
