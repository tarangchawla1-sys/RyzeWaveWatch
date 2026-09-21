package au.buzz.ryzewave.core

/** Shared data model. Times are epoch milliseconds in the phone's local clock unless stated otherwise. */

enum class SampleSource { HISTORY, LIVE, WORKOUT, AUTO }

/** One hour of steps as reported by the watch (`B2` record). [hourStart] is the start of the hour. */
data class StepsHour(val hourStart: Long, val total: Int, val walk: Int, val run: Int)

/**
 * One heart-rate sample. [bpm] is the app's best belief. For a workout sample the estimator
 * ([workout.HrEstimator]) also records [estimate], what physiology predicted at that moment, and [flagged], whether
 * the watch's reading was rejected as implausible. A repaired sample ([measured] non-null) has had [bpm] replaced by
 * the estimate; [measured] keeps the raw watch value so nothing is lost and the repair can be undone.
 */
data class HrSample(
    val time: Long,
    val bpm: Int,
    val source: SampleSource = SampleSource.HISTORY,
    val estimate: Int? = null,
    val flagged: Boolean = false,
    val measured: Int? = null,
) {
    /** True when [bpm] is the estimator's value rather than the watch's. */
    val repaired: Boolean get() = measured != null
}

data class Spo2Sample(val time: Long, val percent: Int, val source: SampleSource = SampleSource.HISTORY)

/**
 * A sleep stage over [minutes] starting at [start]. [stage] is the watch's own code (1 = deep, 2 = light,
 * 3 = REM, 4 = awake) or the app-generated [GENERIC_ASLEEP] (5) — "asleep, stage unknown" — which the honest
 * reconstruction uses to fill a sleep window the watch did not stage. Generic-asleep counts as asleep
 * everywhere (never as awake) but is never split into deep/light/REM.
 */
data class SleepStage(val start: Long, val stage: Int, val minutes: Int) {
    companion object {
        const val DEEP = 1
        const val LIGHT = 2
        const val REM = 3
        const val AWAKE = 4
        /** App-generated: asleep, real stage unknown (not from the watch). Maps to Health Connect generic "sleeping". */
        const val GENERIC_ASLEEP = 5
    }
}

data class DailySummary(
    val dayStart: Long,
    /** Total steps for the day, matching the watch face: the ambient hourly steps plus [workoutSteps]. */
    val steps: Int,
    /** Ambient (non-workout) walk steps, used for the stride distance; the watch's hourly table excludes workouts. */
    val walkSteps: Int,
    /** Ambient (non-workout) run steps. */
    val runSteps: Int,
    val distanceMeters: Double,      // from the stride model, see DistanceModel
    val lastHr: HrSample?,
    val lastSpo2: Spo2Sample?,
    val minHr: Int?, val maxHr: Int?, val avgHr: Int?,
    /** Steps the watch counted during workouts today, absent from its hourly table but present on the watch face. */
    val workoutSteps: Int = 0,
)

data class Workout(
    val id: Long = 0,
    val start: Long,
    val end: Long?,
    val sportType: Int,               // watch sport type; 1 = the default outdoor mode
    val distanceMeters: Double,
    val durationSeconds: Int,
    val avgHr: Int?,
    val maxHr: Int?,
    val calories: Int,
    /**
     * Steps for this workout as counted by the watch (max of the session-step field in the realtime `FD 01`
     * pushes). Null on rows recorded before per-workout steps existed. Preferred for stride calibration.
     */
    val steps: Int? = null,
    /** Steps for this workout from the phone's `TYPE_STEP_COUNTER` (paused fixes excluded); null when unavailable. */
    val phoneSteps: Int? = null,
    /**
     * Health Connect exercise type the user chose for this session ([ExerciseSessionRecord.EXERCISE_TYPE_*]).
     * When set it overrides the speed/sport-id heuristic in the export; null = use the heuristic.
     */
    val exerciseTypeOverride: Int? = null,
    /**
     * Heart-rate recovery for this workout ([workout.HeartRateRecovery]): the peak during the effort and the drop
     * one and two minutes after the last exercise bout (HRR = peak − rate later). Null until computed, or when the
     * heart-rate stream ended before the recovery window; schema version 8.
     */
    val hrrPeak: Int? = null,
    val hrr1: Int? = null,
    val hrr2: Int? = null,
)

/**
 * Resting heart rate for one calendar day: the 10th percentile of the watch's periodic (non-workout) samples over
 * the 24 hours before [computedAt], as [workout.RestingHrBaseline] computes it. One row per day, refreshed at
 * every sync; the last refresh of the day is the day's value. [bpm] is the daytime resting rate (samples outside
 * the night's sleep record; the whole day when there is none); [sleepBpm] is the median rate while asleep, null
 * without a sleep record (schema 9, 2026-09-19). Each is rated by [workout.FitnessBand] against its own column.
 */
data class RestingHr(val dayStart: Long, val bpm: Int, val computedAt: Long, val sleepBpm: Int? = null)

data class TrackPoint(
    val workoutId: Long,
    val time: Long,
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val speedMps: Float,
    val altitudeM: Double?,
    val accepted: Boolean,           // false = rejected by the distance filter but kept for re-processing
    /**
     * The tracker's distance (m) after this fix, so the stored track reproduces the workout's distance exactly
     * — including a pause, where the first fix after resuming re-anchors without adding the walk in between.
     * Null on rows written before it existed; the charts then fall back to summing the accepted hops.
     */
    val cumulativeM: Double? = null,
    /**
     * True for a fix received while the workout was PAUSED: stored so the track stays continuous (a missed
     * resume never loses the route) but never counted towards distance ([accepted] is always false for these).
     */
    val paused: Boolean = false,
    /**
     * The workout's step count at this fix (the watch's session total, or the phone's when the watch is silent).
     * Added in schema version 6 so stride calibration can attribute steps to the fast and slow parts of a single
     * session ([workout.StrideCalibration]); null on older rows and whenever no step source has reported yet.
     */
    val steps: Int? = null,
)

data class UserProfile(
    val heightCm: Int = 175,
    val weightKg: Int = 75,
    val age: Int = 40,
    val male: Boolean = true,
    val stepGoal: Int = 8000,
)

data class SamplingSettings(
    /** Watch 24-hour high-HR alarm threshold in bpm; 0 = off. The watch buzzes when HR rises above this. */
    val hrHighAlarmBpm: Int = 0,
    /** Watch 24-hour low-HR alarm threshold in bpm; 0 = off. Off by default: sleeping HR dips naturally, and a
     * low alarm at 70 woke Buzz at 2:45am when his sleeping HR was 69 (2026-09-21). */
    val hrLowAlarmBpm: Int = 0,
    /** Sedentary (move) reminder: the watch buzzes after this many idle minutes, within the window, opcode D3. */
    val sedentaryEnabled: Boolean = false,
    val sedentaryStartHour: Int = 8,       // reminders only between start and end (local wall clock)
    val sedentaryEndHour: Int = 22,
    val sedentaryIntervalMin: Int = 60,    // remind after this idle stretch: 50/60/70/80
    val sedentaryLunchDnd: Boolean = false, // suppress reminders over the 12:00-14:00 lunch break
    val continuousHr: Boolean = true,      // F7 01 / F7 02 (10-minute bins)
    val spo2AutoEnabled: Boolean = true,   // 34 03
    val spo2IntervalMin: Int = 10,
    val raiseWristWake: Boolean = true,
)

/** Stride model settings (metres per step); null = derive from height, see DistanceModel. */
data class StrideSettings(val walkStrideM: Double? = null, val runStrideM: Double? = null)

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, SYNCING, ERROR }

data class WatchStatus(
    val state: ConnectionState = ConnectionState.DISCONNECTED,
    val mac: String? = null,
    val firmware: String? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean = false,
    val lastSyncTime: Long? = null,
    val message: String? = null,
)

data class SyncResult(val steps: Int, val hr: Int, val spo2: Int, val sleep: Int, val error: String? = null)

/**
 * One point of the always-on GPS breadcrumb (opt-in, Settings): a fix the phone took on its own while it detected
 * movement, outside any workout, so a workout whose own tracking failed can be reconstructed from it.
 * [activity] is the phone's detected activity name ("WALKING", "RUNNING", "ON_BICYCLE", …) if known.
 */
data class Breadcrumb(
    val time: Long,
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val speedMps: Float,
    val altitudeM: Double? = null,
    val activity: String? = null,
)
