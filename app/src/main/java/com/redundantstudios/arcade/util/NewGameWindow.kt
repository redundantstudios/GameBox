package com.redundantstudios.arcade.util

import com.redundantstudios.arcade.model.GameManifest
import java.util.Calendar

/**
 * The NEW badge: a game wears it for exactly [NEW_WINDOW_DAYS] calendar days,
 * counted from its manifest `released:` date.
 *
 * WHY NOT A FIRST-SEEN TIMESTAMP
 * This used to record, per device, the first moment the shell displayed a game
 * and run the window from there. That made the tag outlive its window: the
 * store is versioned and a release that bumped it re-stamped the WHOLE
 * catalogue on first launch, so games released months earlier wore NEW again.
 * Even without a bump, a game on a page nobody opened did not start its ten
 * days until it was finally scrolled to, which is later than its neighbours.
 *
 * The manifest date is the one fact that describes when a game actually
 * arrived. It is identical on every device, needs no storage, and cannot be
 * reset by an install or an update. Adding a game therefore stays what it
 * should be - one `released:` line in the game file - and nothing has to be
 * remembered or cleared afterwards.
 *
 * The window starts ON the release date (day 0) and covers the nine days after
 * it. A date in the future has not started yet, and a missing or malformed
 * date is never NEW (see [ReleaseDate.UNKNOWN]).
 */
object NewGameWindow {

    /** How long a freshly added game wears the NEW tag. */
    const val NEW_WINDOW_DAYS = 10

    /**
     * True while [game] is inside its NEW window as of [now].
     * The default clock is only overridden by tests.
     */
    fun isNew(game: GameManifest, now: Long = System.currentTimeMillis()): Boolean {
        val released = game.released.yyyymmdd
        if (released <= 0) return false
        val days = daysSinceRelease(released, now)
        return days in 0 until NEW_WINDOW_DAYS
    }

    /** Whole calendar days between a `yyyyMMdd` release date and [now]'s local date. */
    private fun daysSinceRelease(releasedYyyymmdd: Int, now: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        val today = civilToDays(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH)
        )
        val released = civilToDays(
            releasedYyyymmdd / 10000,
            (releasedYyyymmdd / 100) % 100,
            releasedYyyymmdd % 100
        )
        return (today - released).toInt()
    }

    /**
     * Days since 1970-01-01 for a proleptic Gregorian date (Howard Hinnant's
     * `days_from_civil`). Pure integer arithmetic, so DST and the device's
     * UTC offset cannot shift the answer by a day the way millisecond maths
     * can.
     */
    private fun civilToDays(year: Int, month: Int, day: Int): Long {
        var y = year
        if (month <= 2) y--
        val era = (if (y >= 0) y else y - 399) / 400
        val yearOfEra = y - era * 400
        val dayOfYear =
            (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
        val dayOfEra =
            yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146097L + dayOfEra - 719468L
    }
}
