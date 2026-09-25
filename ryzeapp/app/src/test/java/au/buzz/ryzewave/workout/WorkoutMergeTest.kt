package au.buzz.ryzewave.workout

import au.buzz.ryzewave.core.HrSample
import au.buzz.ryzewave.core.SampleSource
import au.buzz.ryzewave.core.Workout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkoutMergeTest {

    private fun wo(
        id: Long, start: Long, end: Long, sport: Int = 1, dist: Double = 0.0, dur: Int = 0,
        cal: Int = 0, steps: Int? = null, phone: Int? = null,
    ) = Workout(
        id = id, start = start, end = end, sportType = sport, distanceMeters = dist,
        durationSeconds = dur, avgHr = null, maxHr = null, calories = cal, steps = steps, phoneSteps = phone,
    )

    // today's real split: id53 (has HR), id54 (36s blip), id55 (battery-dead second half)
    private val a = wo(53, 10_000_000, 10_750_000, dist = 1344.0, dur = 750, cal = 133, steps = 1609, phone = 1796)
    private val b = wo(54, 10_868_000, 10_904_000, dist = 8.0, dur = 36, cal = 2, phone = 8)
    private val c = wo(55, 10_940_000, 12_249_000, dist = 1609.0, dur = 1309, cal = 134, phone = 2239)

    @Test
    fun chainGathersAdjacentSameSportFragments() {
        val old = wo(1, 0, 1_000)                                  // hours earlier, unrelated
        val chain = WorkoutMerge.chainAround(b, listOf(c, old, a, b))
        assertEquals(listOf(53L, 54L, 55L), chain.map { it.id })
        // from any member you get the whole chain
        assertEquals(listOf(53L, 54L, 55L), WorkoutMerge.chainAround(c, listOf(a, b, c)).map { it.id })
        // the unrelated old one is a chain of itself
        assertEquals(listOf(1L), WorkoutMerge.chainAround(old, listOf(old, a, b, c)).map { it.id })
    }

    @Test
    fun chainStopsAtADifferentSportOrABigGap() {
        val bike = wo(54, 10_868_000, 10_904_000, sport = 2, phone = 8)   // different sport breaks it
        assertEquals(listOf(53L), WorkoutMerge.chainAround(a, listOf(a, bike, c)).map { it.id })
        val farC = wo(55, a.end!! + WorkoutMerge.CHAIN_GAP_MS + 1, a.end!! + 999_999)  // just over the gap
        assertEquals(listOf(53L), WorkoutMerge.chainAround(a, listOf(a, farC)).map { it.id })
    }

    @Test
    fun mergeFieldsSumAndFallBackToPhoneStepsInTheGap() {
        val f = WorkoutMerge.mergeFields(listOf(c, a, b))            // any order
        assertEquals(a.start, f.start)
        assertEquals(c.end, f.end)
        assertEquals(750 + 36 + 1309, f.durationSeconds)
        assertEquals(1344.0 + 8 + 1609, f.distanceMeters, 0.001)
        assertEquals(133 + 2 + 134, f.calories)
        // steps: watch where alive (1609), phone where the watch was dead (8 + 2239)
        assertEquals(1609 + 8 + 2239, f.steps)
        assertEquals(1796 + 8 + 2239, f.phoneSteps)
    }

    @Test
    fun fillHrGapsInterpolatesAcrossTheBatteryGapAndLeavesCoveredStretches() {
        val start = 0L
        val end = 1_320_000L
        // dense watch HR (5 s apart) for the first 10 min, then nothing (the battery died)
        val work = (0..600_000 step 5_000).map {
            HrSample(time = it.toLong(), bpm = 150, source = SampleSource.WORKOUT)
        }
        // sparse background readings that survived, plus the last workout reading, are the anchors
        val anchors = work + listOf(
            HrSample(time = 660_000, bpm = 114, source = SampleSource.AUTO),
            HrSample(time = 1_200_000, bpm = 123, source = SampleSource.AUTO),
            HrSample(time = 1_300_000, bpm = 106, source = SampleSource.AUTO),
        )
        val fill = WorkoutMerge.fillHrGaps(start, end, work, anchors)

        assertTrue("gap should be filled", fill.isNotEmpty())
        // every synthesised sample is in the gap, marked as an estimate, and physiologically sane
        for (s in fill) {
            assertTrue("in gap", s.time in 600_001..1_320_000)
            assertEquals(SampleSource.WORKOUT, s.source)
            assertTrue("flagged estimate", s.flagged)
            assertEquals(s.bpm, s.estimate)
            assertNull("no watch value", s.measured)
            assertTrue("interpolated between anchors", s.bpm in 100..151)
        }
        // nothing was invented inside the covered stretch
        assertFalse(fill.any { it.time < 600_000 })
        // interpolation tracks the anchors: a point just after 660k is near 114, not 150
        val near = fill.minByOrNull { kotlin.math.abs(it.time - 680_000) }!!
        assertTrue("follows the cooldown", near.bpm in 110..125)
    }

    @Test
    fun fillHrGapsReturnsNothingWhenTheWatchCoveredEverything() {
        val work = (0..600_000 step 20_000).map {
            HrSample(time = it.toLong(), bpm = 140, source = SampleSource.WORKOUT)
        }
        assertTrue(WorkoutMerge.fillHrGaps(0, 600_000, work, work).isEmpty())
    }
}
