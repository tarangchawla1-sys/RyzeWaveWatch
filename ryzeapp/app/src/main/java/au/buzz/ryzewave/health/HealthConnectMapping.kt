package au.buzz.ryzewave.health

import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import au.buzz.ryzewave.core.RestingHr
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Percentage
import au.buzz.ryzewave.core.HrSample
import au.buzz.ryzewave.core.SleepStage
import au.buzz.ryzewave.core.Spo2Sample
import au.buzz.ryzewave.core.StepsHour
import au.buzz.ryzewave.core.StrideModel
import au.buzz.ryzewave.core.StrideSettings
import au.buzz.ryzewave.core.TrackPoint
import au.buzz.ryzewave.core.UserProfile
import au.buzz.ryzewave.core.Workout
import au.buzz.ryzewave.protocol.SportTypes
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.min

/**
 * Pure mapping from the app's models (docs/APP.md "Health Connect mapping") to Health Connect records.
 * No Android classes here so the mapping is unit-testable on the JVM; [HealthConnectExporter] does the I/O.
 *
 * Every record carries `Metadata(clientRecordId = …, clientRecordVersion = now)`; the ids are stable functions
 * of the data's own timestamps so a re-export updates the record instead of duplicating it. The version is the
 * planner's phone-clock `now` (epoch millis), which grows with every export: Health Connect only applies an
 * upsert under an existing client id when the new `clientRecordVersion` is *higher* than the stored one
 * (a re-write at an equal version is silently ignored), so a constant version would have frozen the current
 * hour's steps / today's distance at the values of the first export of that hour / day.
 *
 * | record | client id |
 * |---|---|
 * | [StepsRecord] per watch hour | `steps-<hourStart>` |
 * | [HeartRateRecord] per (epoch) hour of samples | `hr-<hourStart>` |
 * | [OxygenSaturationRecord] per sample | `spo2-<time>` |
 * | [DistanceRecord] per local day (stride model) | `dist-<dayStart>` |
 * | [DistanceRecord] per workout (GPS) | `wdist-<workoutId>` |
 * | [SleepSessionRecord] per night | `sleep-<morning date>` |
 * | [ExerciseSessionRecord] per workout (with an [ExerciseRoute] of the accepted GPS fixes) | `workout-<workoutId>` |
 *
 * Times are epoch milliseconds; `now` cuts off anything the watch reports in the future (clock skew) and caps
 * the open-ended intervals of the current hour / day.
 */
object HealthConnectMapping {

    /** `HealthRepository.setLastSyncTime` kind used for the export cursor. */
    const val CURSOR_KIND = "hc-export"

    const val HOUR_MS = 60L * 60L * 1000L
    const val MINUTE_MS = 60L * 1000L

    /** Average speed (m/s) at or above which a workout counts as running; below it is walking. */
    const val RUNNING_SPEED_MPS = SportTypes.RUNNING_SPEED_MPS

    /** A session needs at least this many accepted, in-session GPS fixes to get an [ExerciseRoute]. */
    const val MIN_ROUTE_POINTS = 2

    /** Health Connect's own limits, enforced by the record constructors. */
    private const val MAX_STEPS_PER_RECORD = 1_000_000L
    private const val MAX_DISTANCE_M = 1_000_000.0
    private const val MIN_BPM = 1
    private const val MAX_BPM = 300

    val WATCH: Device = Device(manufacturer = "Ryze", model = "Wave", type = Device.TYPE_WATCH)
    val PHONE: Device = Device(manufacturer = "Android", model = "phone", type = Device.TYPE_PHONE)

    // ---- client record ids

    fun stepsId(hourStart: Long): String = "steps-$hourStart"
    fun heartRateId(hourStart: Long): String = "hr-$hourStart"
    fun spo2Id(time: Long): String = "spo2-$time"
    fun dayDistanceId(dayStart: Long): String = "dist-$dayStart"
    fun workoutDistanceId(workoutId: Long): String = "wdist-$workoutId"
    fun sleepId(morning: LocalDate): String = "sleep-$morning"
    fun workoutId(workoutId: Long): String = "workout-$workoutId"

    /**
     * [version] must be strictly greater than the version of the record Health Connect already holds under
     * [clientRecordId] for the write to take effect; the record builders pass their `now`.
     */
    fun metadata(
        clientRecordId: String,
        version: Long,
        device: Device = WATCH,
        recordingMethod: Int = Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED,
    ): Metadata =
        Metadata(
            clientRecordId = clientRecordId,
            clientRecordVersion = version,
            device = device,
            recordingMethod = recordingMethod,
        )

    // ---- code mappings

    /**
     * Watch sleep stage code → Health Connect stage type. Best current guess (docs/APP.md):
     * 1 = deep, 2 = light, 3 = REM, 4 = awake; 5 = [SleepStage.GENERIC_ASLEEP], the app-generated
     * "asleep, stage unknown", which maps to Health Connect's generic STAGE_TYPE_SLEEPING (never AWAKE);
     * anything else is unknown. The single place this is decided.
     */
    fun sleepStageType(code: Int): Int = when (code) {
        SleepStage.DEEP -> SleepSessionRecord.STAGE_TYPE_DEEP
        SleepStage.LIGHT -> SleepSessionRecord.STAGE_TYPE_LIGHT
        SleepStage.REM -> SleepSessionRecord.STAGE_TYPE_REM
        SleepStage.AWAKE -> SleepSessionRecord.STAGE_TYPE_AWAKE
        SleepStage.GENERIC_ASLEEP -> SleepSessionRecord.STAGE_TYPE_SLEEPING
        else -> SleepSessionRecord.STAGE_TYPE_UNKNOWN
    }

    /** Average speed of a finished workout in m/s (0 when unknown). */
    fun averageSpeedMps(workout: Workout): Double =
        if (workout.durationSeconds > 0 && workout.distanceMeters.isFinite()) workout.distanceMeters / workout.durationSeconds else 0.0

    /**
     * The sport a stored workout really was: the watch id as chosen by the wearer. Only a legacy row from before
     * the sport picker is second-guessed by average speed ([SportTypes.effectiveId]). An Exercise type the user
     * picked on the detail screen ([Workout.exerciseTypeOverride]) wins when it disagrees with that sport — a run
     * started on the watch as Cycling by mistake (Buzz, 2026-10-11) is then a run on every screen, in the GPX and
     * to the stride/motion checks, not only in Health Connect. A choice that agrees keeps the finer sport (Trail
     * Running stays Trail Running under "Running"); one no single sport stands for ("Other") keeps the recorded id.
     */
    fun effectiveSportType(workout: Workout): Int {
        val recorded = SportTypes.effectiveId(workout.sportType, averageSpeedMps(workout), workout.start)
        val chosen = workout.exerciseTypeOverride ?: return recorded
        if (exerciseTypeFor(recorded) == chosen) return recorded
        return sportForExerciseType(chosen) ?: recorded
    }

    /** The watch sport an Exercise type choice stands for, or null when no single sport does. */
    private fun sportForExerciseType(exerciseType: Int): Int? = when (exerciseType) {
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> SportTypes.OUTDOOR_RUNNING
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> 0x15                    // Treadmill
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> SportTypes.OUTDOOR_WALKING
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> 0x08                               // Hiking
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> 0x02                               // Cycling
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> 0x12                    // Spinning
        else -> null
    }

    /**
     * The name the app and the GPX show for a stored workout: the watch menu name of [effectiveSportType], or the
     * chosen type's label when no sport stands for it (a Cycling row set to "Other" reads "Other workout").
     */
    fun sportName(workout: Workout): String {
        val sport = effectiveSportType(workout)
        val chosen = workout.exerciseTypeOverride
        return if (chosen == null || exerciseTypeFor(sport) == chosen) SportTypes.name(sport) else exerciseTypeLabel(chosen)
    }

    /**
     * Health Connect exercise type. When the user has set [Workout.exerciseTypeOverride] on the detail screen it
     * wins outright — the whole point of the override is to stop a chosen run being filed as a walk. Otherwise the
     * heuristic applies, but only to a legacy row recorded before the sport picker existed: for those, type 1 is
     * split by GPS average speed. A workout the wearer actually chose a sport for is mapped as chosen.
     */
    fun exerciseType(workout: Workout): Int =
        workout.exerciseTypeOverride ?: exerciseTypeFor(effectiveSportType(workout))

    /** Human label for a chosen Health Connect exercise type (for the session title on an overridden workout). */
    fun exerciseTypeLabel(exerciseType: Int): String = when (exerciseType) {
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "Running"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "Treadmill running"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "Walking"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "Hiking"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "Biking"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "Stationary biking"
        else -> "Other workout"
    }

    /**
     * Sport id -> Health Connect exercise type, for all 70 of the watch's sports. Health Connect (client
     * 1.1.0-alpha11) defines 61 types; every watch sport is given the closest one, and only the handful with no
     * counterpart at all (VO2 max test, long jump, bungee, snorkeling, parkour, waist training, fishing, shooting,
     * archery, horse riding) fall to OTHER_WORKOUT. Kept in id order so a gap is obvious.
     */
    fun exerciseTypeFor(sportType: Int): Int = when (sportType) {
        0x01 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING                              // Outdoor Running
        0x02 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING                               // Cycling
        0x04 -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL                        // Swimming (pool is the safer default)
        0x05 -> ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON
        0x07 -> ExerciseSessionRecord.EXERCISE_TYPE_TENNIS
        0x08 -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
        0x09 -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING                              // Walking
        0x0A -> ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL
        0x0B -> ExerciseSessionRecord.EXERCISE_TYPE_SOCCER
        0x0C -> ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL
        0x0D -> ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL
        0x0E -> ExerciseSessionRecord.EXERCISE_TYPE_CRICKET
        0x0F -> ExerciseSessionRecord.EXERCISE_TYPE_RUGBY
        0x10 -> ExerciseSessionRecord.EXERCISE_TYPE_ICE_HOCKEY                           // Hockey (the watch does not say which)
        0x12 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY                    // Spinning
        0x13 -> ExerciseSessionRecord.EXERCISE_TYPE_YOGA
        0x14 -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS                         // Sit-ups
        0x15 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL                    // Treadmill
        0x17 -> ExerciseSessionRecord.EXERCISE_TYPE_PADDLING                             // Boating
        0x18 -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS                         // Jumping Jacks
        0x19 -> ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS                       // Free Training
        0x1B -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL                    // Indoor Running
        0x1C -> ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING
        0x1E -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Horse Riding: no HC type
        0x1F -> ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL
        0x22 -> ExerciseSessionRecord.EXERCISE_TYPE_BOXING
        0x23 -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING                              // Outdoor Walking
        0x24 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING                              // Trail Running
        0x25 -> ExerciseSessionRecord.EXERCISE_TYPE_SKIING                               // Skiing (cross-country)
        0x27 -> ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS                         // Taekwondo
        0x28 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // VO2 max Test: no HC type
        0x29 -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE                       // Rower
        0x2C -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING                              // Athletics
        0x2D -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Waist Training: no HC type
        0x2E -> ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS                         // Karate
        0x34 -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS                         // Physical Training
        0x35 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Archery: no HC type
        0x37 -> ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS                       // Aerobic Combo
        0x39 -> ExerciseSessionRecord.EXERCISE_TYPE_DANCING                              // Street Dancing
        0x3A -> ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS                         // Kick Boxing
        0x3F -> ExerciseSessionRecord.EXERCISE_TYPE_HANDBALL
        0x40 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Bowling: no HC type
        0x41 -> ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL
        0x44 -> ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING
        0x46 -> ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN
        0x48 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Fishing: no HC type
        0x4B -> ExerciseSessionRecord.EXERCISE_TYPE_GOLF
        0x4D -> ExerciseSessionRecord.EXERCISE_TYPE_SKIING                               // Downhill Skiing
        0x4E -> ExerciseSessionRecord.EXERCISE_TYPE_SKIING                               // Snow Sports
        0x50 -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS                         // Core Training
        0x51 -> ExerciseSessionRecord.EXERCISE_TYPE_SKATING
        0x55 -> ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS                       // Kickboxing Aerobics
        0x56 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Lacrosse: no HC type
        0x58 -> ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS                         // Wrestling
        0x59 -> ExerciseSessionRecord.EXERCISE_TYPE_FENCING
        0x5A -> ExerciseSessionRecord.EXERCISE_TYPE_SOFTBALL
        0x60 -> ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL                          // Pickleball: closest HC type
        0x61 -> ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING     // HIIT
        0x62 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Shooting: no HC type
        0x63 -> ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS                         // Judo
        0x65 -> ExerciseSessionRecord.EXERCISE_TYPE_SKATING                              // Skateboarding: closest HC type
        0x68 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Parkour: no HC type
        0x6A -> ExerciseSessionRecord.EXERCISE_TYPE_SURFING
        0x6B -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER                  // Snorkeling: closest HC type
        0x6C -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS                         // Pull-up
        0x6D -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS                         // Push-up
        0x6F -> ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING
        0x71 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Bungee Jumping: no HC type
        0x72 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT                        // Long Jump: no HC type
        0x73 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING                              // Marathon
        else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
    }

    /** Session title: the user's chosen type when overridden, else the sport's name (type 1 resolved by speed). */
    fun exerciseTitle(workout: Workout): String =
        workout.exerciseTypeOverride?.let { exerciseTypeLabel(it) } ?: SportTypes.name(effectiveSportType(workout))

    fun exerciseNotes(workout: Workout): String = buildString {
        append(String.format(Locale.ROOT, "%.2f km", workout.distanceMeters / 1000.0))
        append(", ").append(formatElapsed(workout.durationSeconds))
        workout.avgHr?.let { append(", avg HR ").append(it) }
        workout.maxHr?.let { append(", max HR ").append(it) }
        append(", ").append(workout.calories).append(" kcal")
        append(", ").append(SportTypes.name(workout.sportType)).append(" (sport type ").append(workout.sportType).append(')')
        // Heart-rate recovery: Health Connect has no record type for it, so it rides in the session notes.
        workout.hrr1?.let { d1 ->
            append(", HRR ").append(d1)
            workout.hrr2?.let { d2 -> append('/').append(d2) }
            append(" bpm from peak ").append(workout.hrrPeak ?: workout.maxHr ?: 0)
        }
    }

    /** Client id of the resting-heart-rate record for the day starting at [dayStart]. */
    fun restingHrId(dayStart: Long): String = "rhr-$dayStart"

    /**
     * One [RestingHeartRateRecord] per day, stamped at the moment the value was computed (the end of the 24-hour
     * window it summarises). Days computed in the future relative to [now] are skipped defensively.
     */
    fun restingHrRecords(values: List<RestingHr>, now: Long, zone: ZoneId): List<RestingHeartRateRecord> =
        values.filter { it.computedAt <= now && it.bpm > 0 }
            .distinctBy { it.dayStart }
            .map { v ->
                RestingHeartRateRecord(
                    time = Instant.ofEpochMilli(v.computedAt),
                    zoneOffset = offsetAt(v.computedAt, zone),
                    beatsPerMinute = v.bpm.toLong(),
                    metadata = metadata(restingHrId(v.dayStart), now),
                )
            }

    // ---- calendar helpers (local wall clock in [zone])

    fun offsetAt(time: Long, zone: ZoneId): ZoneOffset = zone.rules.getOffset(Instant.ofEpochMilli(time))

    fun localDate(time: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()

    fun startOfDay(date: LocalDate, zone: ZoneId): Long = date.atStartOfDay(zone).toInstant().toEpochMilli()

    /** Local midnight at or before [time]. */
    fun startOfDay(time: Long, zone: ZoneId): Long = startOfDay(localDate(time, zone), zone)

    /** The local midnight after the day containing [time]. */
    fun endOfDay(time: Long, zone: ZoneId): Long = startOfDay(localDate(time, zone).plusDays(1), zone)

    /** Local noon at or before [time]: the start of the noon-to-noon window a sleep stage at [time] belongs to. */
    fun previousNoon(time: Long, zone: ZoneId): Long {
        val zdt = Instant.ofEpochMilli(time).atZone(zone)
        val date = if (zdt.toLocalTime() < LocalTime.NOON) zdt.toLocalDate().minusDays(1) else zdt.toLocalDate()
        return date.atTime(LocalTime.NOON).atZone(zone).toInstant().toEpochMilli()
    }

    /**
     * The morning a sleep stage belongs to: stages after noon belong to the next morning, stages before noon to
     * this one (docs/PROTOCOL.md §6a, the same noon-to-noon window as `data.Days.nightWindow`).
     */
    fun sleepMorning(time: Long, zone: ZoneId): LocalDate {
        val zdt = Instant.ofEpochMilli(time).atZone(zone)
        return if (zdt.toLocalTime() < LocalTime.NOON) zdt.toLocalDate() else zdt.toLocalDate().plusDays(1)
    }

    /** Start of the whole (epoch) hour containing [time]; used to group HR samples. */
    fun hourBin(time: Long): Long = Math.floorDiv(time, HOUR_MS) * HOUR_MS

    // ---- records

    /** One [StepsRecord] per watch hour; empty hours and future hours are skipped, the current hour ends at [now]. */
    fun stepsRecords(hours: List<StepsHour>, now: Long, zone: ZoneId): List<StepsRecord> =
        hours.asSequence()
            .filter { it.total > 0 && it.hourStart <= now }
            .sortedBy { it.hourStart }
            .distinctBy { it.hourStart }
            .mapNotNull { h ->
                val start = h.hourStart
                val end = min(start + HOUR_MS, now)
                if (end <= start) return@mapNotNull null
                StepsRecord(
                    startTime = Instant.ofEpochMilli(start),
                    startZoneOffset = offsetAt(start, zone),
                    endTime = Instant.ofEpochMilli(end),
                    endZoneOffset = offsetAt(end, zone),
                    count = h.total.toLong().coerceAtMost(MAX_STEPS_PER_RECORD),
                    metadata = metadata(stepsId(start), now),
                )
            }
            .toList()

    /**
     * HR samples grouped per hour into one [HeartRateRecord] each (start = first sample, end = last sample).
     * Samples at the same instant from different sources collapse to one; out-of-range and future values are dropped.
     */
    fun heartRateRecords(samples: List<HrSample>, now: Long, zone: ZoneId): List<HeartRateRecord> =
        samples.asSequence()
            .filter { it.bpm in MIN_BPM..MAX_BPM && it.time <= now }
            .sortedBy { it.time }
            .distinctBy { it.time }
            .groupBy { hourBin(it.time) }
            .toSortedMap()
            .map { (hourStart, group) ->
                val start = group.first().time
                val end = group.last().time
                HeartRateRecord(
                    startTime = Instant.ofEpochMilli(start),
                    startZoneOffset = offsetAt(start, zone),
                    endTime = Instant.ofEpochMilli(end),
                    endZoneOffset = offsetAt(end, zone),
                    samples = group.map { HeartRateRecord.Sample(Instant.ofEpochMilli(it.time), it.bpm.toLong()) },
                    metadata = metadata(heartRateId(hourStart), now),
                )
            }

    /** One [OxygenSaturationRecord] per SpO2 sample; 0 and > 100 (the watch's "no result" values) are dropped. */
    fun spo2Records(samples: List<Spo2Sample>, now: Long, zone: ZoneId): List<OxygenSaturationRecord> =
        samples.asSequence()
            .filter { it.percent in 1..100 && it.time <= now }
            .sortedBy { it.time }
            .distinctBy { it.time }
            .map { s ->
                OxygenSaturationRecord(
                    time = Instant.ofEpochMilli(s.time),
                    zoneOffset = offsetAt(s.time, zone),
                    percentage = Percentage(s.percent.toDouble()),
                    metadata = metadata(spo2Id(s.time), now),
                )
            }
            .toList()

    /**
     * One [DistanceRecord] per local day from the stride model: walk steps × walk stride + run steps × run stride
     * (the stride part of `DailySummary.distanceMeters`; the summary's workout GPS part is exported separately by
     * [workoutDistanceRecords], so the two record kinds add up to the app's day figure). [hours] must contain
     * every hour of the days to be written (a partial day would shrink the day's distance). Today ends at [now].
     */
    fun dailyDistanceRecords(
        hours: List<StepsHour>,
        profile: UserProfile,
        strideSettings: StrideSettings,
        stride: StrideModel,
        now: Long,
        zone: ZoneId,
    ): List<DistanceRecord> =
        hours.asSequence()
            .filter { it.hourStart <= now }
            .distinctBy { it.hourStart }
            .groupBy { startOfDay(it.hourStart, zone) }
            .toSortedMap()
            .mapNotNull { (dayStart, dayHours) ->
                val walk = dayHours.sumOf { it.walk }
                val run = dayHours.sumOf { it.run }
                val meters = stride.stepsToMeters(walk, run, profile, strideSettings)
                if (!meters.isFinite() || meters <= 0.0) return@mapNotNull null
                val end = min(endOfDay(dayStart, zone), now)
                if (end <= dayStart) return@mapNotNull null
                DistanceRecord(
                    startTime = Instant.ofEpochMilli(dayStart),
                    startZoneOffset = offsetAt(dayStart, zone),
                    endTime = Instant.ofEpochMilli(end),
                    endZoneOffset = offsetAt(end, zone),
                    distance = Length.meters(meters.coerceAtMost(MAX_DISTANCE_M)),
                    metadata = metadata(dayDistanceId(dayStart), now),
                )
            }

    /** Finished workouts only: end set, end after start, started no later than [now]. */
    fun exportableWorkouts(workouts: List<Workout>, now: Long): List<Workout> =
        workouts.asSequence()
            .filter { w -> w.id > 0 && w.start <= now && (w.end ?: 0L) > w.start }
            .sortedBy { it.start }
            .distinctBy { it.id }
            .toList()

    /** One [DistanceRecord] per finished workout with a positive GPS distance. */
    fun workoutDistanceRecords(workouts: List<Workout>, now: Long, zone: ZoneId): List<DistanceRecord> =
        exportableWorkouts(workouts, now)
            .filter { it.distanceMeters.isFinite() && it.distanceMeters > 0.0 }
            .map { w ->
                val end = w.end ?: w.start
                DistanceRecord(
                    startTime = Instant.ofEpochMilli(w.start),
                    startZoneOffset = offsetAt(w.start, zone),
                    endTime = Instant.ofEpochMilli(end),
                    endZoneOffset = offsetAt(end, zone),
                    distance = Length.meters(w.distanceMeters.coerceAtMost(MAX_DISTANCE_M)),
                    metadata = metadata(workoutDistanceId(w.id), now, PHONE, Metadata.RECORDING_METHOD_ACTIVELY_RECORDED),
                )
            }

    /**
     * The route locations of [workout]: its *accepted* GPS fixes (the rejected ones are the jitter the distance
     * filter threw away) that lie inside the session: at or after [Workout.start] and strictly before
     * [Workout.end] (`ExerciseSessionRecord` refuses "route can not be out of parent time range" otherwise) —
     * with valid coordinates, one per instant and oldest first (the `ExerciseRoute` constructor demands strictly
     * increasing times). Horizontal accuracy and altitude are carried when the fix had them; the phone reports
     * no vertical accuracy through our tracker.
     */
    fun routeLocations(workout: Workout, points: List<TrackPoint>): List<ExerciseRoute.Location> {
        val end = workout.end ?: return emptyList()
        return points.asSequence()
            .filter { it.accepted && it.time >= workout.start && it.time < end }
            .filter { it.lat.isFinite() && it.lon.isFinite() && it.lat in -90.0..90.0 && it.lon in -180.0..180.0 }
            .sortedBy { it.time }
            .distinctBy { it.time }
            .map { p ->
                ExerciseRoute.Location(
                    time = Instant.ofEpochMilli(p.time),
                    latitude = p.lat,
                    longitude = p.lon,
                    horizontalAccuracy = p.accuracyM.takeIf { it.isFinite() && it >= 0f }?.let { Length.meters(it.toDouble()) },
                    altitude = p.altitudeM?.takeIf { it.isFinite() }?.let { Length.meters(it) },
                )
            }
            .toList()
    }

    /** The [ExerciseRoute] for [workout], or null with fewer than [MIN_ROUTE_POINTS] usable fixes (see [routeLocations]). */
    fun exerciseRoute(workout: Workout, points: List<TrackPoint>): ExerciseRoute? {
        val locations = routeLocations(workout, points)
        return if (locations.size < MIN_ROUTE_POINTS) null else ExerciseRoute(locations)
    }

    /** How many locations the route attached to [record] has; 0 without a route. */
    fun routePointCount(record: ExerciseSessionRecord): Int =
        (record.exerciseRouteResult as? ExerciseRouteResult.Data)?.exerciseRoute?.route?.size ?: 0

    /**
     * One [ExerciseSessionRecord] per finished workout, typed by [exerciseType]. [tracks] holds the stored GPS
     * fixes per workout id; a workout with a track of at least [MIN_ROUTE_POINTS] accepted fixes gets an
     * [ExerciseRoute] (Health Connect then shows the workout on a map), the others carry
     * [ExerciseRouteResult.NoData]. Writing a route needs `WRITE_EXERCISE_ROUTE`, so the planner passes an
     * empty map when that permission is missing.
     */
    fun exerciseSessionRecords(
        workouts: List<Workout>,
        now: Long,
        zone: ZoneId,
        tracks: Map<Long, List<TrackPoint>> = emptyMap(),
    ): List<ExerciseSessionRecord> =
        exportableWorkouts(workouts, now).map { w ->
            val end = w.end ?: w.start
            val route = tracks[w.id]?.let { exerciseRoute(w, it) }
            ExerciseSessionRecord(
                startTime = Instant.ofEpochMilli(w.start),
                startZoneOffset = offsetAt(w.start, zone),
                endTime = Instant.ofEpochMilli(end),
                endZoneOffset = offsetAt(end, zone),
                exerciseType = exerciseType(w),
                title = exerciseTitle(w),
                notes = exerciseNotes(w),
                metadata = metadata(workoutId(w.id), now, WATCH, Metadata.RECORDING_METHOD_ACTIVELY_RECORDED),
                segments = emptyList(),
                laps = emptyList(),
                exerciseRoute = route,          // null -> ExerciseRouteResult.NoData
            )
        }

    /** A night's stages after clamping: [start, end) half-open epoch millis and the Health Connect stage type. */
    data class NightStage(val start: Long, val end: Long, val stageType: Int)

    /** A night ready to become a [SleepSessionRecord]. */
    data class Night(val morning: LocalDate, val start: Long, val end: Long, val stages: List<NightStage>)

    /**
     * Groups stages into nights by the morning they belong to (noon-to-noon windows) and makes each night's stages
     * contiguous and non-overlapping: a stage ends at `start + minutes`, cut short by the next stage's start and by
     * [now]. Stages of zero length are dropped; a night without any stage is dropped.
     */
    fun nights(stages: List<SleepStage>, now: Long, zone: ZoneId): List<Night> =
        stages.asSequence()
            .filter { it.minutes > 0 && it.start <= now }
            .sortedBy { it.start }
            .distinctBy { it.start }
            .groupBy { sleepMorning(it.start, zone) }
            .toSortedMap()
            .mapNotNull { (morning, group) ->
                val out = ArrayList<NightStage>(group.size)
                for ((i, s) in group.withIndex()) {
                    var end = s.start + s.minutes * MINUTE_MS
                    group.getOrNull(i + 1)?.let { next -> end = min(end, next.start) }
                    end = min(end, now)
                    if (end > s.start) out += NightStage(s.start, end, sleepStageType(s.stage))
                }
                if (out.isEmpty()) null else Night(morning, out.first().start, out.last().end, out)
            }

    /** One [SleepSessionRecord] per night (see [nights]) with the stage list. */
    fun sleepSessionRecords(stages: List<SleepStage>, now: Long, zone: ZoneId): List<SleepSessionRecord> =
        nights(stages, now, zone).map { night ->
            SleepSessionRecord(
                startTime = Instant.ofEpochMilli(night.start),
                startZoneOffset = offsetAt(night.start, zone),
                endTime = Instant.ofEpochMilli(night.end),
                endZoneOffset = offsetAt(night.end, zone),
                title = null,
                notes = null,
                stages = night.stages.map { s ->
                    SleepSessionRecord.Stage(Instant.ofEpochMilli(s.start), Instant.ofEpochMilli(s.end), s.stageType)
                },
                metadata = metadata(sleepId(night.morning), now),
            )
        }

    // ---- content fingerprints (the export ledger, see HealthConnectExportPlanner)

    /** Ledger key of the planner's stride marker: the effective strides the daily distances were last exported with. */
    const val STRIDE_MARKER_ID = "stride"

    /** Ledger key of a session's route-less fingerprint (stored with the session, see the planner). */
    fun sessionBaseMarkerId(workoutId: Long): String = "workout-$workoutId.base"

    /**
     * Ledger key of a session's route state as last written: [ROUTE_NOT_PERMITTED] (written without
     * `WRITE_EXERCISE_ROUTE`) or the number of route locations (0 when the track was too short for a route).
     */
    fun sessionRouteMarkerId(workoutId: Long): String = "workout-$workoutId.route"

    /** Route-marker value: the session was written while the route permission was missing. */
    const val ROUTE_NOT_PERMITTED = -1L

    /** Stands in for an end time that is merely the export's `now` (the cap of the hour / day in progress). */
    private const val OPEN_END = "open"

    /** Fingerprint of the effective walking / running stride (calibrated or derived from the profile's height). */
    fun strideFingerprint(profile: UserProfile, strideSettings: StrideSettings, stride: StrideModel): Long =
        fnv1a("stride|${num(stride.walkStrideM(profile, strideSettings))}|${num(stride.runStrideM(profile, strideSettings))}")

    /**
     * A stable 64-bit hash of the *content* of [record]: everything except the metadata (whose version is the
     * export clock) and an end time that is only [now], the cap of the current hour / day. Two exports of the
     * same data give the same fingerprint, so the ledger can tell an unchanged re-candidate (the cursor's
     * lookback) from a real change. Changing this function re-sends everything once, which is harmless.
     */
    fun fingerprint(record: Record, now: Long): Long = fnv1a(content(record, now))

    private fun content(record: Record, now: Long): String = when (record) {
        is StepsRecord ->
            "steps|${record.startTime.toEpochMilli()}|${end(record.endTime, now)}|${record.count}"
        is HeartRateRecord -> buildString {
            append("hr|").append(record.startTime.toEpochMilli()).append('|').append(end(record.endTime, now))
            for (s in record.samples) append('|').append(s.time.toEpochMilli()).append(':').append(s.beatsPerMinute)
        }
        is OxygenSaturationRecord ->
            "spo2|${record.time.toEpochMilli()}|${num(record.percentage.value)}"
        is RestingHeartRateRecord ->
            "rhr|${record.time.toEpochMilli()}|${record.beatsPerMinute}"
        is DistanceRecord ->
            "dist|${record.startTime.toEpochMilli()}|${end(record.endTime, now)}|${num(record.distance.inMeters)}"
        is SleepSessionRecord -> buildString {
            append("sleep|").append(record.startTime.toEpochMilli()).append('|').append(end(record.endTime, now))
            append('|').append(record.title ?: "").append('|').append(record.notes ?: "")
            for (s in record.stages) {
                append('|').append(s.startTime.toEpochMilli()).append(':').append(end(s.endTime, now)).append(':').append(s.stage)
            }
        }
        is ExerciseSessionRecord -> buildString {
            append("workout|").append(record.startTime.toEpochMilli()).append('|').append(end(record.endTime, now))
            append('|').append(record.exerciseType).append('|').append(record.title ?: "").append('|').append(record.notes ?: "")
            val route = (record.exerciseRouteResult as? ExerciseRouteResult.Data)?.exerciseRoute?.route
            if (route != null) {
                append("|route").append(route.size)
                for (p in route) {
                    append('|').append(p.time.toEpochMilli()).append(':').append(num(p.latitude)).append(':').append(num(p.longitude))
                        .append(':').append(p.altitude?.inMeters?.let(::num) ?: "").append(':').append(p.horizontalAccuracy?.inMeters?.let(::num) ?: "")
                }
            }
        }
        else -> record.javaClass.name + "|" + record.toString()
    }

    private fun end(time: Instant, now: Long): String {
        val t = time.toEpochMilli()
        return if (t == now) OPEN_END else t.toString()
    }

    private fun num(v: Double): String = String.format(Locale.ROOT, "%.4f", v)

    /** FNV-1a, 64-bit: deterministic across processes and app versions (unlike `String.hashCode` on other platforms). */
    private fun fnv1a(s: String): Long {
        var h = -3750763034362895579L                     // 0xcbf29ce484222325
        for (ch in s) {
            h = h xor ch.code.toLong()
            h *= 1099511628211L                            // 0x100000001b3
        }
        return h
    }

    private fun formatElapsed(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec) else String.format(Locale.ROOT, "%d:%02d", m, sec)
    }
}
