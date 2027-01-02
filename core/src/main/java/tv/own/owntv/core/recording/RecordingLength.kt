package tv.own.owntv.core.recording

import android.content.res.Resources
import tv.own.owntv.core.R

/** How much video a recording holds so far, for the pill: "12 s", "1 min 12 s", "1 h 05 min". */
fun recordedLengthText(res: Resources, savedMs: Long): String {
    val seconds = (savedMs / 1000).coerceAtLeast(0L).toInt()
    return when {
        seconds < 60 -> res.getString(R.string.recording_length_seconds, seconds)
        seconds < 3600 -> res.getString(R.string.recording_length_minutes_seconds, seconds / 60, seconds % 60)
        else -> res.getString(R.string.home_duration_hours_minutes, seconds / 3600, seconds / 60 % 60)
    }
}
