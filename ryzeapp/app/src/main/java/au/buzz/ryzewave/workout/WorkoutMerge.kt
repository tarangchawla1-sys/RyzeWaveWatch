package au.buzz.ryzewave.workout

import au.buzz.ryzewave.core.HrSample
import au.buzz.ryzewave.core.SampleSource
import au.buzz.ryzewave.core.Workout

/**
 * Pure logic for "merge with prior log and reconcile": combining the fragments of one exercise that got split into
 * several workout rows (the user stopped and re-started, or the watch died mid-session) back into a single log, and
 * synthesising heart rate across the stretch the watch could not measure.
 *
 * I/O (reassigning GPS points, deleting the absorbed rows, the estimator repair of the flagged readings, the
 * Health Connect re-export) lives in the ViewModel; everything here is a pure function so it can be unit-tested.
 */
object WorkoutMerge {

    /** Consecutive fragments of one session start within this of the previous one's end. */
    const val CHAIN_GAP_MS = 5 * 60_000L

    /** A stretch of the merged window with no watch heart rate longer than this is filled with estimates. */
    const val HR_GAP_MS = 45_000L

    /** Spacing of the synthesised heart-rate samples across a gap. */
    const val FILL_CADENCE_MS = 20_000L

    /**
     * The maximal run of same-sport workouts around [target], each starting within [CHAIN_GAP_MS] of the previous
     * one's end — i.e. the fragments of one interrupted session. [all] may be in any order; finished rows only.
     * Returns the chain sorted by start (length 1 when nothing adjoins [target]).
     */
    fun chainAround(target: Workout, all: List<Workout>): List<Workout> {
        val finished = all.filter { it.end != null }.sortedBy { it.start }
        val i = finished.indexOfFirst { it.id == target.id }
        if (i < 0) return listOf(target)
        var lo = i
        while (lo > 0 && finished[lo].sportType == finished[lo - 1].sportType &&
            finished[lo].start - (finished[lo - 1].end ?: finished[lo - 1].start) <= CHAIN_GAP_MS
        ) lo--
        var hi = i
        while (hi < finished.size - 1 && finished[hi + 1].sportType == finished[hi].sportType &&
            finished[hi + 1].start - (finished[hi].end ?: finished[hi].start) <= CHAIN_GAP_MS
        ) hi++
        return finished.subList(lo, hi + 1).toList()
    }

    /** The merged row's scalar fields, from the fragments (heart rate handled separately). */
    data class Fields(
        val start: Long,
        val end: Long,
        val durationSeconds: Int,
        val distanceMeters: Double,
        val steps: Int?,
        val phoneSteps: Int?,
        val calories: Int,
    )

    /**
     * Combine the fragments' scalars. Duration and distance and calories sum (each fragment's own active figure);
     * steps use the watch count where the watch was alive and fall back to the fragment's phone count where it was
     * not (the battery-death stretch), so the gap's steps are not lost.
     */
    fun mergeFields(fragments: List<Workout>): Fields {
        require(fragments.isNotEmpty()) { "no fragments" }
        val fs = fragments.sortedBy { it.start }
        val start = fs.first().start
        val end = fs.maxOf { it.end ?: it.start }
        val duration = fs.sumOf { it.durationSeconds }
        val distance = fs.sumOf { it.distanceMeters }
        val calories = fs.sumOf { it.calories }
        // steps: watch where present, else phone (fills the flat-battery stretch); null only if nothing counted
        val stepParts = fs.mapNotNull { it.steps ?: it.phoneSteps }
        val steps = if (stepParts.isEmpty()) null else stepParts.sum()
        val phoneParts = fs.mapNotNull { it.phoneSteps }
        val phoneSteps = if (phoneParts.isEmpty()) null else phoneParts.sum()
        return Fields(start, end, duration, distance, steps, phoneSteps, calories)
    }

    /**
     * Synthesised WORKOUT heart-rate samples that fill the gaps in the watch's workout series across [start]..[end].
     * A gap longer than [HR_GAP_MS] between consecutive workout samples is filled at [FILL_CADENCE_MS] spacing by
     * linearly interpolating between the nearest known heart rate on each side — using ANY surviving reading as an
     * anchor, including the sparse background (AUTO/HISTORY) samples that outlived the workout stream. The result is
     * marked as an estimate (flagged, no measured value) so it is visibly not a watch reading and can be undone.
     * Returns only the new samples; never overwrites a real one.
     */
    fun fillHrGaps(
        start: Long,
        end: Long,
        workoutSamples: List<HrSample>,
        anchors: List<HrSample>,
    ): List<HrSample> {
        val work = workoutSamples.filter { it.time in start..end && it.bpm > 0 }.sortedBy { it.time }
        // every real reading, any source, is a possible anchor; prefer a workout reading at a shared time
        val anchorByTime = sortedMapOf<Long, Int>()
        (anchors + work).filter { it.time in start..end && it.bpm > 0 }.forEach { s ->
            val existing = anchorByTime[s.time]
            if (existing == null || s.source == SampleSource.WORKOUT) anchorByTime[s.time] = s.bpm
        }
        val at = anchorByTime.keys.toLongArray()
        val bp = anchorByTime.values.toIntArray()
        if (at.size < 2) return emptyList()

        fun interp(t: Long): Int? {
            // nearest anchor at or before t, and at or after t; linear between them
            var loI = -1
            for (i in at.indices) { if (at[i] <= t) loI = i else break }
            if (loI < 0) return null                       // before the first anchor: leave it
            if (loI == at.size - 1) return bp[loI]         // after the last anchor: hold
            val t0 = at[loI]; val t1 = at[loI + 1]
            if (t1 == t0) return bp[loI]
            val f = (t - t0).toDouble() / (t1 - t0)
            return Math.round(bp[loI] + f * (bp[loI + 1] - bp[loI])).toInt()
        }

        val out = ArrayList<HrSample>()
        // consider the span from the first to the last workout sample (plus the head/tail inside the window)
        val bounds = LongArray(work.size + 2)
        bounds[0] = start
        for (i in work.indices) bounds[i + 1] = work[i].time
        bounds[bounds.size - 1] = end
        for (i in 0 until bounds.size - 1) {
            val g0 = bounds[i]
            val g1 = bounds[i + 1]
            if (g1 - g0 <= HR_GAP_MS) continue
            var t = g0 + FILL_CADENCE_MS
            while (t < g1) {
                val v = interp(t)
                if (v != null && v in 30..220) {
                    out += HrSample(time = t, bpm = v, source = SampleSource.WORKOUT, estimate = v, flagged = true, measured = null)
                }
                t += FILL_CADENCE_MS
            }
        }
        return out
    }
}
