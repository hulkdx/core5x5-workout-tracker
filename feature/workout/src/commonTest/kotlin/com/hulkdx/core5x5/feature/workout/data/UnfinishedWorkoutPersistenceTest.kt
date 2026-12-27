package com.hulkdx.core5x5.feature.workout.data

import androidx.room3.executeSQL
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.hulkdx.core5x5.core.training.domain.CardioLog
import com.hulkdx.core5x5.feature.workout.domain.RestTimer
import com.hulkdx.core5x5.feature.workout.domain.RestTimerRules
import com.hulkdx.core5x5.feature.workout.domain.RestTimerState
import com.hulkdx.core5x5.feature.workout.domain.Exercise
import com.hulkdx.core5x5.feature.workout.domain.ExerciseEdit
import com.hulkdx.core5x5.feature.workout.domain.CompletedWorkout
import com.hulkdx.core5x5.feature.workout.domain.UnfinishedWorkout
import com.hulkdx.core5x5.feature.workout.domain.UnfinishedWorkoutExercise
import com.hulkdx.core5x5.feature.workout.domain.UnfinishedWorkoutSet
import com.hulkdx.core5x5.feature.workout.domain.Workout
import com.hulkdx.core5x5.core.training.domain.CompletedWorkoutSource
import com.hulkdx.core5x5.core.training.domain.CompletedWorkoutType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Shared contract exercised by a platform fixture with a real on-disk Room database. */
abstract class UnfinishedWorkoutPersistenceTest {
    abstract fun databasePath(name: String): String
    abstract fun openDatabase(name: String): WorkoutDatabase
    abstract fun deleteDatabase(name: String)

    @Test
    fun migrationFromVersionOnePreservesActiveAndFinishedSessions() = runTest {
        val name = "cardio-upgrade.db"
        deleteDatabase(name)
        try {
            // Frozen version-one tables from the exported schema, before either cardio column existed.
            BundledSQLiteDriver().open(databasePath(name)).use { db ->
                db.execSQL("""
                    CREATE TABLE unfinished_workout (
                        workout TEXT NOT NULL, startedAtEpochMillis INTEGER NOT NULL,
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, completedAtEpochMillis INTEGER,
                        unfinishedSlot INTEGER, restDeadlineEpochMillis INTEGER
                    )
                """)
                db.execSQL("CREATE UNIQUE INDEX index_unfinished_workout_unfinishedSlot ON unfinished_workout(unfinishedSlot)")
                db.execSQL("""
                    CREATE TABLE unfinished_workout_exercise (
                        workoutId INTEGER NOT NULL, position INTEGER NOT NULL, exercise TEXT NOT NULL,
                        sets INTEGER NOT NULL, reps INTEGER NOT NULL, weightKg REAL NOT NULL, customName TEXT,
                        restDurationMillis INTEGER, PRIMARY KEY(workoutId, position),
                        FOREIGN KEY(workoutId) REFERENCES unfinished_workout(id) ON DELETE CASCADE
                    )
                """)
                db.execSQL("""
                    CREATE TABLE unfinished_workout_set (
                        workoutId INTEGER NOT NULL, exercisePosition INTEGER NOT NULL, position INTEGER NOT NULL,
                        isCompleted INTEGER NOT NULL DEFAULT 0, completedReps INTEGER,
                        PRIMARY KEY(workoutId, exercisePosition, position),
                        FOREIGN KEY(workoutId, exercisePosition) REFERENCES unfinished_workout_exercise(workoutId, position)
                            ON DELETE CASCADE
                    )
                """)
                db.execSQL("INSERT INTO unfinished_workout VALUES ('A', 100, 1, 200, NULL, NULL), ('B', 300, 2, NULL, 1, 900)")
                db.execSQL("INSERT INTO unfinished_workout_exercise VALUES (2, 0, 'SQUAT', 1, 5, 65.0, NULL, NULL)")
                db.execSQL("INSERT INTO unfinished_workout_set VALUES (2, 0, 0, 1, 4)")
                db.execSQL("PRAGMA user_version = 1")
            }
            val database = openDatabase(name)
            try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao())
                val active = requireNotNull(repository.getUnfinishedWorkout())
                assertEquals(2L, active.id)
                assertNull(active.cardio)
                assertEquals(RestTimer(900L), active.restTimer)
                assertEquals(4, active.exercises.single().setStates.single().completedReps)
                val completed = repository.getCompletedWorkouts().single()
                assertEquals(1L, completed.id)
                assertNull(completed.cardio)
                val cardio = CardioLog(12, 6.5)
                assertTrue(repository.setCardio(active.id, cardio))
                assertEquals(active.copy(cardio = cardio), repository.getUnfinishedWorkout())
            } finally {
                database.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun cardioStaysWithTheSessionAndNeverChangesStrengthProgression() = runTest {
        withDatabase("workout-cardio.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val first = repository.startWorkout(Workout.A)
            val logged = CardioLog(10, 5.5)
            assertTrue(repository.setCardio(first.id, logged))
            assertNull(repository.getLastCardio())
            val afterSet = requireNotNull(repository.completeSetAndStartRest(first.id, 0, 0, 60_000L))
            assertEquals(logged, afterSet.cardio)
            assertTrue(repository.setCardio(first.id, null))
            assertEquals(afterSet.copy(cardio = null), repository.getUnfinishedWorkout())
            assertTrue(repository.setCardio(first.id, logged))
            assertEquals(logged, repository.switchWorkout(first.id, Workout.B)?.cardio)
            assertTrue(repository.finalizeWorkout(first.id))
            assertFalse(repository.setCardio(first.id, null))
            assertEquals(logged, repository.getCompletedWorkout(first.id)?.cardio)
            assertEquals(logged, repository.getCompletedWorkouts().single().cardio)
            assertEquals(11, repository.getCompletedWorkouts().single().prescribedSets)
            assertEquals(logged, repository.reopenWorkout(first.id, 1_000L)?.cardio)
            assertTrue(repository.finalizeWorkout(first.id))
            assertEquals(Workout.A, repository.getNextWorkout())
            val next = repository.startWorkout(Workout.A)
            assertNull(next.cardio)
            assertFalse(repository.setCardio(first.id, logged))
            assertTrue(repository.finalizeWorkout(next.id))
            assertEquals(logged, repository.getLastCardio())
            assertTrue(repository.deleteCompletedWorkout(first.id))
            assertNull(repository.getLastCardio())
        }
    }

    @Test
    fun deletingCompletionsCascadesAndRecalculatesTrainingWithoutChangingActiveSnapshot() = runTest {
        withDatabase("delete-history.db") { database ->
            var now = 2_000L
            val dao = database.unfinishedWorkoutDao()
            val repository = RoomWorkoutRepository(dao) { now }
            val first = repository.startWorkout(Workout.A)
            repository.editExercise(first.id, 0, ExerciseEdit(30.0, 5, 5, null))
            repository.editExercise(first.id, 1, ExerciseEdit(40.0, 5, 5, null))
            repository.finalizeWorkout(first.id)
            val second = repository.startWorkout(Workout.B)
            repository.editExercise(second.id, 0, ExerciseEdit(50.0, 5, 5, null))
            now = 1_000L // Training order remains session ID order despite the backward clock.
            repository.finalizeWorkout(second.id)
            val active = repository.startWorkout(Workout.A)
            val original = requireNotNull(repository.completeSetAndStartRest(active.id, 0, 0, 60_000L))
            assertFalse(repository.deleteCompletedWorkout(active.id))
            assertFalse(repository.deleteCompletedWorkout(Long.MAX_VALUE))
            assertTrue(repository.deleteCompletedWorkout(second.id))
            assertFalse(repository.deleteCompletedWorkout(second.id))
            assertTrue(dao.getExercises(second.id).isEmpty())
            assertTrue(dao.getSets(second.id).isEmpty())
            assertNull(repository.getCompletedWorkoutById(second.id))
            assertEquals(listOf(first.id), repository.getCompletedWorkouts().map { it.id })
            assertEquals(Workout.B, repository.getNextWorkout())
            assertEquals(listOf(30.0, 20.0, 20.0), repository.getNextWorkoutPrescription().exercises.map { it.weightKg })
            assertEquals(40.0, repository.getNextWorkoutPrescription(Workout.A).exercises[1].weightKg)
            assertEquals(original, repository.getUnfinishedWorkout())
            assertTrue(repository.deleteCompletedWorkout(first.id))
            assertEquals(Workout.A, repository.getNextWorkout())
            assertEquals(listOf(20.0, 20.0, 20.0), repository.getNextWorkoutPrescription().exercises.map { it.weightKg })
            assertTrue(repository.getCompletedWorkouts().isEmpty())
            assertEquals(original, repository.getUnfinishedWorkout())
        }
    }

    @Test
    fun failedCascadeRollsBackEntireDeletionAndRetrySucceeds() = runTest {
        withDatabase("delete-rollback.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val repository = RoomWorkoutRepository(dao) { 1_000L }
            val session = repository.startWorkout(Workout.A)
            repository.finalizeWorkout(session.id)
            val original = repository.getCompletedWorkoutById(session.id)
            database.useWriterConnection {
                it.executeSQL("CREATE TRIGGER reject_delete BEFORE DELETE ON unfinished_workout_set BEGIN SELECT RAISE(ABORT, 'Test delete failure'); END")
            }
            assertFails { repository.deleteCompletedWorkout(session.id) }
            assertEquals(original, repository.getCompletedWorkoutById(session.id))
            database.useWriterConnection { it.executeSQL("DROP TRIGGER reject_delete") }
            assertTrue(repository.deleteCompletedWorkout(session.id))
            assertNull(repository.getCompletedWorkoutById(session.id))
        }
    }

    @Test
    fun concurrentReopenAndDeleteAcrossDatabaseInstancesNeverDeletesReopenedSession() = runTest {
        withDatabase("delete-reopen-race.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val session = repository.startWorkout(Workout.A)
            repository.finalizeWorkout(session.id)
            val otherDatabase = openDatabase("delete-reopen-race.db")
            try {
                val other = RoomWorkoutRepository(otherDatabase.unfinishedWorkoutDao()) { 1_000L }
                val deletion = async(Dispatchers.Default) { repository.deleteCompletedWorkout(session.id) }
                val reopening = async(Dispatchers.Default) { other.reopenWorkout(session.id, 1_000L) }
                if (deletion.await()) {
                    assertNull(reopening.await())
                    assertNull(repository.getUnfinishedWorkout())
                } else {
                    assertEquals(session.id, reopening.await()?.id)
                    assertEquals(session.id, repository.getUnfinishedWorkout()?.id)
                }
            } finally {
                otherDatabase.close()
            }
        }
    }

    @Test
    fun reopenedCompletionRetainsSnapshotsAcrossDatabaseReopenAndRefinishesOnce() = runTest {
        val name = "reopen-completion.db"
        deleteDatabase(name)
        var now = 1_000L
        val database = openDatabase(name)
        val completed: CompletedWorkout
        try {
            val dao = database.unfinishedWorkoutDao()
            val repository = RoomWorkoutRepository(dao) { now }
            val earlier = repository.startWorkout(Workout.B)
            repository.editExercise(earlier.id, 0, ExerciseEdit(30.0, 5, 5, null))
            repository.finalizeWorkout(earlier.id)
            val session = repository.startWorkout(Workout.A)
            val squat = dao.getExercises(session.id).first()
            dao.updateExercise(squat.copy(customName = "Legacy squat"))
            repository.editExercise(session.id, 0, ExerciseEdit(42.5, 3, 8, 60_000L))
            repository.completeSetAndStartRest(session.id, 0, 0, 180_000L)
            repository.setCompletedReps(session.id, 0, 0, 3)
            now = 61_000L
            repository.finalizeWorkout(session.id)
            completed = requireNotNull(repository.getCompletedWorkout(session.id))
            assertEquals(completed, repository.getResumablePreviousWorkout())
            val reopened = requireNotNull(repository.reopenWorkout(completed.id, completed.completedAtEpochMillis))
            assertEquals(completed.exercises, reopened.exercises)
            assertEquals(completed.startedAtEpochMillis, reopened.startedAtEpochMillis)
            assertNull(reopened.restTimer)
            assertNull(repository.getCompletedWorkout(completed.id))
            assertNull(repository.getCompletedWorkoutById(completed.id))
            assertEquals(listOf(earlier.id), repository.getCompletedWorkouts().map { it.id })
            assertEquals(Workout.A, repository.getNextWorkout())
            assertEquals(30.0, repository.getNextWorkoutPrescription().exercises.first().weightKg)
        } finally {
            database.close()
        }
        try {
            val reopenedDatabase = openDatabase(name)
            try {
                val repository = RoomWorkoutRepository(reopenedDatabase.unfinishedWorkoutDao()) { now }
                val restored = requireNotNull(repository.getUnfinishedWorkout())
                assertEquals(completed.id, restored.id)
                assertEquals(completed.exercises, restored.exercises)
                assertNull(repository.getResumablePreviousWorkout())
                repository.completeSetAndStartRest(completed.id, 0, 1, 180_000L)
                val logged = requireNotNull(repository.getUnfinishedWorkout())
                // A lost-reply retry retains new progress and the new deadline.
                assertEquals(logged, repository.reopenWorkout(completed.id, completed.completedAtEpochMillis))
                now = 121_000L
                assertTrue(repository.finalizeWorkout(completed.id))
                assertFalse(repository.finalizeWorkout(completed.id))
                val saved = requireNotNull(repository.getCompletedWorkout(completed.id))
                assertEquals(120_000L, saved.durationMillis)
                assertEquals(2, saved.completedSets)
                assertEquals(2, repository.getCompletedWorkouts().size)
                assertEquals(Workout.B, repository.getNextWorkout())
                assertEquals(42.5, repository.getNextWorkoutPrescription().exercises.first().weightKg)
                assertNull(repository.reopenWorkout(completed.id, completed.completedAtEpochMillis))
            } finally {
                reopenedDatabase.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun reopeningRejectsExpiredSupersededMissingAndFutureCompletions() = runTest {
        withDatabase("reopen-eligibility.db") { database ->
            var now = 86_399_999L
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { now }
            val first = repository.startWorkout(Workout.A)
            repository.finalizeWorkout(first.id)
            val displayed = requireNotNull(repository.getResumablePreviousWorkout())
            now = 86_400_000L
            assertNull(repository.getResumablePreviousWorkout())
            assertNull(repository.reopenWorkout(first.id, displayed.completedAtEpochMillis))
            now = 86_399_998L
            assertNull(repository.getResumablePreviousWorkout())
            now = 86_399_999L
            val second = repository.startWorkout(Workout.B)
            assertNull(repository.getResumablePreviousWorkout())
            assertNull(repository.reopenWorkout(first.id, displayed.completedAtEpochMillis))
            assertEquals(second, repository.getUnfinishedWorkout())
            // Latest ID wins even when its completion timestamp moves backwards.
            now = 1_000L
            repository.finalizeWorkout(second.id)
            now = 86_399_999L
            val latest = requireNotNull(repository.getResumablePreviousWorkout())
            assertEquals(second.id, latest.id)
            assertNull(repository.reopenWorkout(first.id, displayed.completedAtEpochMillis))
            assertNull(repository.reopenWorkout(second.id, latest.completedAtEpochMillis + 1))
            assertNull(repository.reopenWorkout(Long.MAX_VALUE, latest.completedAtEpochMillis))
            assertEquals(2, repository.getCompletedWorkouts().size)
            assertNull(repository.getUnfinishedWorkout())
        }
    }

    @Test
    fun reopenFailureRollsBackCompletionAndCanRetry() = runTest {
        withDatabase("reopen-rollback.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val session = repository.startWorkout(Workout.A)
            repository.completeSetAndStartRest(session.id, 0, 0, 180_000L)
            repository.finalizeWorkout(session.id)
            val completed = requireNotNull(repository.getCompletedWorkout(session.id))
            database.useWriterConnection { connection ->
                connection.executeSQL("""
                    CREATE TRIGGER reject_reopen AFTER UPDATE OF completedAtEpochMillis ON unfinished_workout
                    WHEN NEW.completedAtEpochMillis IS NULL
                    BEGIN SELECT RAISE(ABORT, 'Test reopen failure'); END
                """)
            }
            assertFails { repository.reopenWorkout(completed.id, completed.completedAtEpochMillis) }
            assertNull(repository.getUnfinishedWorkout())
            assertEquals(completed, repository.getCompletedWorkout(completed.id))
            assertEquals(completed, repository.getResumablePreviousWorkout())
            database.useWriterConnection { it.executeSQL("DROP TRIGGER reject_reopen") }
            assertEquals(session.id, repository.reopenWorkout(completed.id, completed.completedAtEpochMillis)?.id)
        }
    }

    @Test
    fun competingReopensAndStartsAcrossDatabaseInstancesPreserveOneUnfinishedSession() = runTest {
        withDatabase("reopen-concurrent.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val session = repository.startWorkout(Workout.A)
            repository.finalizeWorkout(session.id)
            val completed = requireNotNull(repository.getResumablePreviousWorkout())
            val second = openDatabase("reopen-concurrent.db")
            try {
                val other = RoomWorkoutRepository(second.unfinishedWorkoutDao()) { 1_000L }
                val results = listOf(
                    async(Dispatchers.Default) { repository.reopenWorkout(completed.id, completed.completedAtEpochMillis) },
                    async(Dispatchers.Default) { other.reopenWorkout(completed.id, completed.completedAtEpochMillis) },
                ).awaitAll()
                assertEquals(results[0], results[1])
                assertEquals(completed.id, requireNotNull(results[0]).id)
                repository.finalizeWorkout(completed.id)
                val race = listOf(
                    async(Dispatchers.Default) { repository.reopenWorkout(completed.id, 1_000L) },
                    async(Dispatchers.Default) { other.startWorkout(Workout.B) },
                ).awaitAll()
                val active = requireNotNull(repository.getUnfinishedWorkout())
                assertEquals(active, race[1])
                assertTrue(race[0] == null || race[0] == active)
                assertEquals(if (active.id == completed.id) 0 else 1, repository.getCompletedWorkouts().size)
                assertEquals(active, other.getUnfinishedWorkout())
            } finally {
                second.close()
            }
        }
    }

    @Test
    fun changesObserveSessionPrescriptionAndSetWritesEvenWhenTheSessionIdStaysTheSame() = runTest {
        val name = "observe-workout.db"
        deleteDatabase(name)
        val database = openDatabase(name)
        val changes = Channel<UnfinishedWorkout?>(Channel.UNLIMITED)
        val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
        val observation = backgroundScope.launch {
            repository.observeWorkoutChanges().collect { changes.send(repository.getUnfinishedWorkout()) }
        }
        suspend fun awaitSnapshot(predicate: (UnfinishedWorkout?) -> Boolean): UnfinishedWorkout? {
            while (true) {
                val snapshot = changes.receive()
                if (predicate(snapshot)) return snapshot
            }
        }
        try {
            assertNull(changes.receive())
            val session = repository.startWorkout(Workout.A)
            assertEquals(session, awaitSnapshot { it?.id == session.id })
            repository.editExercise(session.id, 0, ExerciseEdit(37.5, 5, 5, null))
            assertEquals(37.5, awaitSnapshot { it?.exercises?.first()?.weightKg == 37.5 }?.exercises?.first()?.weightKg)
            repository.setSetCompleted(0, 0, true)
            val logged = awaitSnapshot { it?.exercises?.first()?.setStates?.first()?.isCompleted == true }
            assertEquals(session.id, logged?.id)
            repository.finalizeWorkout(session.id)
            assertNull(awaitSnapshot { it == null })
        } finally {
            observation.cancel()
            observation.join()
            changes.close()
            database.close()
            deleteDatabase(name)
        }
    }

    @Test
    fun switchingPreservesIdentitySharedEditsHistoryAndCarriedWeightsAfterReopening() = runTest {
        val name = "switch-reopen.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val switched = try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                val historyA = repository.startWorkout(Workout.A)
                repository.editExercise(historyA.id, 1, ExerciseEdit(40.0, 5, 5, null))
                repository.editExercise(historyA.id, 2, ExerciseEdit(50.0, 5, 5, null))
                repository.finalizeWorkout(historyA.id)
                val historyB = repository.startWorkout(Workout.B)
                repository.editExercise(historyB.id, 1, ExerciseEdit(35.0, 5, 5, null))
                repository.editExercise(historyB.id, 2, ExerciseEdit(90.0, 1, 5, null))
                repository.finalizeWorkout(historyB.id)
                val completedBefore = repository.getCompletedWorkouts()
                val original = repository.startWorkout(Workout.A)
                val edited = requireNotNull(repository.editExercise(original.id, 0,
                    ExerciseEdit(80.0, 4, 8, 0)))
                val noClock = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { error("Switch must preserve start time") }
                val selectedB = requireNotNull(noClock.switchWorkout(original.id, Workout.B))
                assertEquals(original.id, selectedB.id)
                assertEquals(original.startedAtEpochMillis, selectedB.startedAtEpochMillis)
                assertEquals(edited.exercises[0], selectedB.exercises[0])
                assertEquals(Workout.B.exercises, selectedB.exercises.map { it.exercise })
                assertEquals(listOf(80.0, 35.0, 90.0), selectedB.exercises.map { it.weightKg })
                assertEquals(1, selectedB.exercises[2].setStates.size)
                assertEquals(selectedB, noClock.switchWorkout(original.id, Workout.B))
                val loggedB = requireNotNull(repository.completeSetAndStartRest(original.id, 2, 0, 180_000))
                assertEquals(loggedB, noClock.switchWorkout(original.id, Workout.B))
                val selectedA = requireNotNull(noClock.switchWorkout(original.id, Workout.A))
                assertEquals(edited.exercises[0], selectedA.exercises[0])
                assertEquals(listOf(80.0, 40.0, 50.0), selectedA.exercises.map { it.weightKg })
                assertTrue(selectedA.exercises.all { exercise -> exercise.setStates.none { it.isCompleted } })
                assertEquals(5, selectedA.exercises[2].setStates.size)
                assertEquals(completedBefore, repository.getCompletedWorkouts())
                assertEquals(Workout.A, repository.getNextWorkout())
                requireNotNull(noClock.switchWorkout(original.id, Workout.B))
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            try {
                val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) { 5_000L }
                assertEquals(switched, repository.getUnfinishedWorkout())
                assertEquals(switched, repository.startWorkout(Workout.A))
                assertTrue(repository.finalizeWorkout(switched.id))
                assertEquals(Workout.B, repository.getCompletedWorkout(switched.id)?.workout)
                assertEquals(Workout.A, repository.getNextWorkout())
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun switchingResetsSharedAndReplacedExerciseProgressAndRunningOrExpiredRest() = runTest {
        withDatabase("switch-reset.db") { database ->
            var now = 1_000L
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { now }
            val original = repository.startWorkout(Workout.A)
            val edited = requireNotNull(repository.editExercise(original.id, 0,
                ExerciseEdit(80.0, 4, 8, null)))
            repository.completeSetAndStartRest(original.id, 0, 0, 180_000)
            repository.setCompletedReps(original.id, 0, 0, 3)
            repository.completeSetAndStartRest(original.id, 1, 2, 180_000)
            val selectedB = requireNotNull(repository.switchWorkout(original.id, Workout.B))
            assertEquals(edited.exercises[0], selectedB.exercises[0])
            assertEquals(Workout.B.exercises, selectedB.exercises.map { it.exercise })
            assertTrue(selectedB.exercises.all { exercise ->
                exercise.setStates.all { !it.isCompleted && it.completedReps == null }
            })
            assertNull(selectedB.restTimer)
            assertEquals(selectedB, repository.getUnfinishedWorkout())

            repository.completeSetAndStartRest(original.id, 0, 1, 180_000)
            val logged = requireNotNull(repository.completeSetAndStartRest(original.id, 2, 0, 180_000))
            now = 1_000_000L
            assertTrue(requireNotNull(logged.restTimer).deadlineEpochMillis < now)
            val selectedA = requireNotNull(repository.switchWorkout(original.id, Workout.A))
            assertEquals(edited.exercises[0], selectedA.exercises[0])
            assertEquals(Workout.A.exercises, selectedA.exercises.map { it.exercise })
            assertTrue(selectedA.exercises.all { exercise ->
                exercise.setStates.all { !it.isCompleted && it.completedReps == null }
            })
            assertNull(selectedA.restTimer)
            assertEquals(0, database.unfinishedWorkoutDao().getSets(original.id).count { it.isCompleted })
        }
    }

    @Test
    fun switchingRejectsInactiveIdsAndResetsLoggedSetsWithRestOff() = runTest {
        withDatabase("switch-guards.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            assertNull(repository.switchWorkout(999L, Workout.B))
            val original = repository.startWorkout(Workout.A)
            repository.finalizeWorkout(original.id)
            val completed = repository.getCompletedWorkout(original.id)
            val later = repository.startWorkout(Workout.A)
            assertNull(repository.switchWorkout(original.id, Workout.B))
            assertEquals(completed, repository.getCompletedWorkout(original.id))
            assertEquals(later, repository.getUnfinishedWorkout())
            repository.editExercise(later.id, 2, ExerciseEdit(20.0, 5, 5, 0))
            val restOff = requireNotNull(repository.completeSetAndStartRest(later.id, 2, 4, 180_000))
            assertNull(restOff.restTimer)
            val switched = requireNotNull(repository.switchWorkout(later.id, Workout.B))
            assertTrue(switched.exercises.all { exercise ->
                exercise.setStates.all { !it.isCompleted && it.completedReps == null }
            })
            assertEquals(completed, repository.getCompletedWorkout(original.id))
        }
    }

    @Test
    fun switchInsertionFailureRollsBackProgramExercisesAndSets() = runTest {
        withDatabase("switch-rollback.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val started = repository.startWorkout(Workout.A)
            repository.completeSetAndStartRest(started.id, 0, 0, 180_000)
            val original = requireNotNull(repository.setCompletedReps(started.id, 0, 0, 3))
            database.useWriterConnection { connection ->
                connection.executeSQL("CREATE TRIGGER reject_switch BEFORE INSERT ON unfinished_workout_set WHEN NEW.exercisePosition = 2 BEGIN SELECT RAISE(ABORT, 'Test failure'); END")
            }
            assertFails { repository.switchWorkout(original.id, Workout.B) }
            assertEquals(original, repository.getUnfinishedWorkout())
            database.useWriterConnection { it.executeSQL("DROP TRIGGER reject_switch") }
            assertEquals(Workout.B, repository.switchWorkout(original.id, Workout.B)?.workout)
        }
    }

    @Test
    fun concurrentExplicitSwitchesAcrossDatabaseInstancesDoNotToggleBack() = runTest {
        withDatabase("switch-concurrent.db") { database ->
            val original = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }.startWorkout(Workout.A)
            val other = openDatabase("switch-concurrent.db")
            try {
                val results = listOf(database, other).map { source ->
                    async(Dispatchers.Default) {
                        RoomWorkoutRepository(source.unfinishedWorkoutDao()).switchWorkout(original.id, Workout.B)
                    }
                }.awaitAll()
                results.forEach { saved ->
                    assertEquals(original.id, saved?.id)
                    assertEquals(Workout.B, saved?.workout)
                    assertEquals(11, saved?.exercises?.sumOf { it.sets })
                }
                assertEquals(results[0], results[1])
                assertEquals(results[0], RoomWorkoutRepository(database.unfinishedWorkoutDao()).getUnfinishedWorkout())
            } finally {
                other.close()
            }
        }
    }

    @Test
    fun retryingTheSavedProgramAfterReopeningPreservesNewProgressAndRest() = runTest {
        val name = "switch-retry-reopen.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val saved = try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                val started = repository.startWorkout(Workout.A)
                requireNotNull(repository.switchWorkout(started.id, Workout.B))
                requireNotNull(repository.completeSetAndStartRest(started.id, 2, 0, 180_000))
                requireNotNull(repository.setCompletedReps(started.id, 2, 0, 3))
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            try {
                val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) {
                    error("Confirming the saved program must not restart rest or the session")
                }
                assertEquals(saved, repository.getUnfinishedWorkout())
                assertEquals(saved, repository.switchWorkout(saved.id, Workout.B))
                assertEquals(saved, repository.getUnfinishedWorkout())
                assertEquals(3, saved.exercises[2].setStates.single().completedReps)
                assertEquals(RestTimer(181_000), saved.restTimer)
                assertTrue(repository.getCompletedWorkouts().isEmpty())
                assertEquals(Workout.A, repository.getNextWorkout())
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun actualRepsSurviveEditsReopeningFinalizationAndHistoryReads() = runTest {
        val name = "actual-reps-reopen.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val saved = try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                val started = repository.startWorkout(Workout.A)
                repository.editExercise(started.id, 0, ExerciseEdit(87.5, 5, 8, null))
                val completed = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
                assertEquals(8, completed.exercises[0].setStates[0].completedReps)
                val noClock = RoomWorkoutRepository(database.unfinishedWorkoutDao()) {
                    error("Recording fewer reps must not read the clock")
                }
                val partial = requireNotNull(noClock.setCompletedReps(started.id, 0, 0, 3))
                assertTrue(partial.exercises[0].setStates[0].isCompleted)
                assertEquals(completed.restTimer, partial.restTimer)
                assertEquals(partial, noClock.setCompletedReps(started.id, 0, 0, 3))
                assertEquals(partial, repository.completeSetAndStartRest(started.id, 0, 0, 240_000))
                val edited = requireNotNull(repository.editExercise(started.id, 0,
                    ExerciseEdit(90.0, 5, 2, 60_000)))
                assertEquals(3, edited.exercises[0].setStates[0].completedReps)
                assertEquals(completed.restTimer, edited.restTimer)
                edited
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            try {
                val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) { 61_000L }
                assertEquals(saved, repository.getUnfinishedWorkout())
                assertTrue(repository.finalizeWorkout(saved.id))
                val completed = requireNotNull(repository.getCompletedWorkout(saved.id))
                assertEquals(1, completed.completedSets)
                assertEquals(3, completed.exercises[0].setStates[0].completedReps)
                val history = requireNotNull(repository.getCompletedWorkoutById(saved.id))
                assertEquals(1, history.completedSets)
                assertEquals(3, history.exercises[0].setStates[0].completedReps)
                assertEquals(history, repository.getCompletedWorkouts().single())
                assertNull(repository.setCompletedReps(saved.id, 0, 0, 1))
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun resettingClearsActualRepsAndPreservesRestUntilInitialRecompletion() = runTest {
        withDatabase("actual-reps-reset.db") { database ->
            var now = 1_000L
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { now }
            val started = repository.startWorkout(Workout.B)
            assertNull(repository.setCompletedReps(started.id, 2, 0, 1))
            val completed = requireNotNull(repository.completeSetAndStartRest(started.id, 2, 0, 180_000))
            repository.setCompletedReps(started.id, 2, 0, 1)
            val reset = requireNotNull(repository.undoSetCompletion(started.id, 2, 0))
            assertFalse(reset.exercises[2].setStates[0].isCompleted)
            assertNull(reset.exercises[2].setStates[0].completedReps)
            assertEquals(completed.restTimer, reset.restTimer)
            assertEquals(reset, repository.undoSetCompletion(started.id, 2, 0))
            assertNull(repository.setCompletedReps(started.id + 1, 2, 0, 1))
            assertNull(repository.setCompletedReps(started.id, 2, 9, 1))
            assertFails { repository.setCompletedReps(started.id, 2, 0, 0) }
            now = 21_000L
            val recompleted = requireNotNull(repository.completeSetAndStartRest(started.id, 2, 0, 180_000))
            assertEquals(5, recompleted.exercises[2].setStates[0].completedReps)
            assertEquals(RestTimer(201_000), recompleted.restTimer)
        }
    }

    @Test
    fun resetRepsStayUnrecordedAfterReopeningAndReloadingCompletedHistory() = runTest {
        val name = "actual-reps-reset-reopen.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val reset = try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                val started = repository.startWorkout(Workout.A)
                requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
                requireNotNull(repository.setCompletedReps(started.id, 0, 0, 3))
                requireNotNull(repository.completeSetAndStartRest(started.id, 0, 1, 180_000))
                requireNotNull(repository.setCompletedReps(started.id, 0, 1, 2))
                requireNotNull(repository.undoSetCompletion(started.id, 0, 0))
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            val completed = try {
                val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) { 61_000L }
                assertEquals(reset, repository.getUnfinishedWorkout())
                assertEquals(UnfinishedWorkoutSet(0), reset.exercises[0].setStates[0])
                assertEquals(RestTimer(181_000), reset.restTimer)
                assertEquals(reset, repository.undoSetCompletion(reset.id, 0, 0))
                assertTrue(repository.finalizeWorkout(reset.id))
                requireNotNull(repository.getCompletedWorkout(reset.id))
            } finally {
                reopened.close()
            }
            val completedDatabase = openDatabase(name)
            try {
                val repository = RoomWorkoutRepository(completedDatabase.unfinishedWorkoutDao()) {
                    error("Reloading completed reps must not read the clock")
                }
                assertNull(repository.getUnfinishedWorkout())
                assertEquals(completed, repository.getCompletedWorkout(reset.id))
                assertEquals(reset.exercises, completed.exercises)
                assertEquals(1, completed.completedSets)
                val history = requireNotNull(repository.getCompletedWorkoutById(reset.id))
                assertEquals(1, history.completedSets)
                assertFalse(history.exercises[0].setStates[0].isCompleted)
                assertNull(history.exercises[0].setStates[0].completedReps)
                assertEquals(2, history.exercises[0].setStates[1].completedReps)
                assertEquals(history, repository.getCompletedWorkouts().single())
            } finally {
                completedDatabase.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun failedRepWriteRollsBackAndCannotChangeACompletedOrLaterSession() = runTest {
        withDatabase("actual-reps-failure.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val started = repository.startWorkout(Workout.A)
            val completed = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
            database.useWriterConnection { connection ->
                connection.executeSQL("""
                    CREATE TRIGGER fail_recorded_reps BEFORE UPDATE OF completedReps ON unfinished_workout_set
                    BEGIN SELECT RAISE(ABORT, 'disk failure'); END
                """.trimIndent())
            }
            assertFails { repository.setCompletedReps(started.id, 0, 0, 3) }
            assertEquals(completed, repository.getUnfinishedWorkout())
            database.useWriterConnection { it.executeSQL("DROP TRIGGER fail_recorded_reps") }
            assertEquals(3, repository.setCompletedReps(started.id, 0, 0, 3)?.exercises?.get(0)?.setStates?.get(0)?.completedReps)
            repository.finalizeWorkout(started.id)
            val later = repository.startWorkout(Workout.B)
            assertNull(repository.setCompletedReps(started.id, 0, 0, 1))
            assertEquals(later, repository.getUnfinishedWorkout())
        }
    }

    @Test
    fun unfinishedWorkoutSurvivesDatabaseReopen() = runTest {
        for (workout in Workout.entries) {
            val name = "unfinished-${workout.name}.db"
            deleteDatabase(name)
            try {
                val expected = UnfinishedWorkoutEntity(
                    workout = workout,
                    startedAtEpochMillis = 1_790_000_000_123L,
                    id = 1L,
                )
                val database = openDatabase(name)
                try {
                    val dao = database.unfinishedWorkoutDao()
                    assertNull(dao.getUnfinishedWorkout())
                    dao.insert(expected)
                    assertEquals(expected, dao.getUnfinishedWorkout())
                    assertFails {
                        dao.insert(expected.copy(id = 2L, startedAtEpochMillis = 42L))
                    }
                    assertEquals(expected, dao.getUnfinishedWorkout())
                } finally {
                    database.close()
                }
                val reopened = openDatabase(name)
                try {
                    assertEquals(expected, reopened.unfinishedWorkoutDao().getUnfinishedWorkout())
                } finally {
                    reopened.close()
                }
            } finally {
                deleteDatabase(name)
            }
        }
    }

    @Test
    fun startCreatesAndPersistsSelectedProgramInOrder() = runTest {
        for (workout in Workout.entries) {
            withDatabase("start-${workout.name}.db") { database ->
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
                val session = repository.startWorkout(workout)
                assertEquals(workout, session.workout)
                assertEquals(1234L, session.startedAtEpochMillis)
                assertProgram(workout, session)
                val stored = requireNotNull(database.unfinishedWorkoutDao().getSession())
                assertEquals(workout, stored.session.workout)
                assertEquals(1234L, stored.session.startedAtEpochMillis)
                assertEquals(listOf(0, 1, 2), stored.exercises.map { it.position })
                assertEquals(session.exercises.map { it.exercise }, stored.exercises.map { it.exercise })
                assertEquals(session.exercises.map { it.sets }, stored.exercises.map { it.sets })
                assertEquals(listOf(5, 5, 5), stored.exercises.map { it.reps })
                assertEquals(listOf(20.0, 20.0, 20.0), stored.exercises.map { it.weightKg })
            }
        }
    }

    @Test
    fun repeatedStartPreservesOriginalSessionEvenAfterReopen() = runTest {
        val name = "repeat-start.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val original = try {
                val dao = database.unfinishedWorkoutDao()
                val session = RoomWorkoutRepository(dao) { 100L }.startWorkout(Workout.A)
                assertEquals(session, RoomWorkoutRepository(dao) { 200L }.startWorkout(Workout.B))
                session
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            try {
                val dao = reopened.unfinishedWorkoutDao()
                assertEquals(original, RoomWorkoutRepository(dao) { 300L }.startWorkout(Workout.B))
                assertEquals(3, dao.getExercises(original.id).size)
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun concurrentStartsAcrossDatabaseInstancesReturnOneSession() = runTest {
        withDatabase("concurrent-start.db") { database ->
            val second = openDatabase("concurrent-start.db")
            try {
                val results = listOf(
                    async(Dispatchers.Default) {
                        RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 100L }
                            .startWorkout(Workout.A)
                    },
                    async(Dispatchers.Default) {
                        RoomWorkoutRepository(second.unfinishedWorkoutDao()) { 200L }
                            .startWorkout(Workout.B)
                    },
                ).awaitAll()
                assertEquals(results.first(), results.last())
                assertProgram(results.first().workout, results.first())
                assertEquals(3, database.unfinishedWorkoutDao().getExercises(results.first().id).size)
            } finally {
                second.close()
            }
        }
    }

    @Test
    fun failedExerciseInsertRollsBackSession() = runTest {
        withDatabase("failed-start.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            assertFails {
                dao.insertSessionIfAbsent(
                    UnfinishedWorkoutEntity(Workout.A, 100L),
                    listOf(
                        UnfinishedWorkoutExerciseEntity(0, 0, Exercise.SQUAT, 5, 5, 20.0),
                        UnfinishedWorkoutExerciseEntity(0, 0, Exercise.BENCH_PRESS, 5, 5, 20.0),
                    ),
                )
            }
            assertNull(dao.getSession())
            assertEquals(emptyList(), dao.getExercises(1L))
        }
    }

    @Test
    fun loadReturnsNullWithoutCreatingSession() = runTest {
        withDatabase("load-empty.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val repository = RoomWorkoutRepository(dao) { error("Loading must not read the clock") }
            assertNull(repository.getUnfinishedWorkout())
            assertNull(repository.getUnfinishedWorkout())
            assertNull(dao.getUnfinishedWorkout())
            assertEquals(emptyList(), dao.getExercises(1L))
        }
    }

    @Test
    fun loadReturnsCreatedSessionWithAllPrescriptionsAfterReopen() = runTest {
        for (workout in Workout.entries) {
            val name = "load-${workout.name}.db"
            deleteDatabase(name)
            try {
                val database = openDatabase(name)
                val created = try {
                    RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
                        .startWorkout(workout)
                } finally {
                    database.close()
                }
                val reopened = openDatabase(name)
                try {
                    val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) {
                        error("Loading must not read the clock")
                    }
                    val loaded = requireNotNull(repository.getUnfinishedWorkout())
                    assertEquals(created, loaded)
                    assertEquals(workout, loaded.workout)
                    assertEquals(1234L, loaded.startedAtEpochMillis)
                    assertProgram(workout, loaded)
                    assertEquals(loaded, repository.getUnfinishedWorkout())
                } finally {
                    reopened.close()
                }
            } finally {
                deleteDatabase(name)
            }
        }
    }

    @Test
    fun loadUsesStoredPrescriptionsAndPositionRatherThanProgramDefaultsOrInsertOrder() = runTest {
        withDatabase("load-snapshot.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            // Distinct persisted values prove loading maps the snapshot, not today's program defaults.
            dao.insertSessionIfAbsent(
                UnfinishedWorkoutEntity(Workout.B, 5678L),
                listOf(
                    UnfinishedWorkoutExerciseEntity(1, 2, Exercise.DEADLIFT, 1, 4, 60.0),
                    UnfinishedWorkoutExerciseEntity(1, 0, Exercise.SQUAT, 3, 5, 40.0),
                    UnfinishedWorkoutExerciseEntity(1, 1, Exercise.OVERHEAD_PRESS, 5, 3, 25.0),
                ),
            )
            val before = dao.getSession()
            val loaded = RoomWorkoutRepository(dao).getUnfinishedWorkout()
            assertEquals(
                UnfinishedWorkout(
                    Workout.B,
                    5678L,
                    listOf(
                        UnfinishedWorkoutExercise(Exercise.SQUAT, 3, 5, 40.0),
                        UnfinishedWorkoutExercise(Exercise.OVERHEAD_PRESS, 5, 3, 25.0),
                        UnfinishedWorkoutExercise(Exercise.DEADLIFT, 1, 4, 60.0),
                    ),
                    id = 1L,
                ),
                loaded,
            )
            assertEquals(before, dao.getSession())
        }
    }

    @Test
    fun setCanBeMarkedCompletedWithoutChangingOtherSetsOrPrescriptions() = runTest {
        withDatabase("complete-set.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            val original = repository.startWorkout(Workout.A)

            assertTrue(repository.setSetCompleted(1, 2, true))

            assertEquals(
                original.copy(exercises = listOf(
                    original.exercises[0],
                    original.exercises[1].copy(setStates = List(5) { UnfinishedWorkoutSet(it, it == 2, if (it == 2) original.exercises[1].reps else null) }),
                    original.exercises[2],
                )),
                repository.getUnfinishedWorkout(),
            )
        }
    }

    @Test
    fun completedSetCanBeChangedBackToIncompleteWithoutResettingOtherCompletedSets() = runTest {
        withDatabase("uncomplete-set.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            val original = repository.startWorkout(Workout.A)
            assertTrue(repository.setSetCompleted(0, 2, true))
            assertTrue(repository.setSetCompleted(1, 0, true))

            assertTrue(repository.setSetCompleted(0, 2, false))

            assertEquals(
                original.copy(exercises = listOf(
                    original.exercises[0],
                    original.exercises[1].copy(setStates = List(5) { UnfinishedWorkoutSet(it, it == 0, if (it == 0) original.exercises[1].reps else null) }),
                    original.exercises[2],
                )),
                repository.getUnfinishedWorkout(),
            )
        }
    }

    @Test
    fun completionStateSurvivesRepositoryAndDatabaseRecreationAndRepeatedStart() = runTest {
        for (workout in Workout.entries) {
            val name = "set-reopen-${workout.name}.db"
            deleteDatabase(name)
            try {
                val database = openDatabase(name)
                val saved = try {
                    val dao = database.unfinishedWorkoutDao()
                    val repository = RoomWorkoutRepository(dao) { 1234L }
                    repository.startWorkout(workout)
                    assertTrue(repository.setSetCompleted(0, 4, true))
                    assertTrue(repository.setSetCompleted(1, 1, true))
                    assertTrue(repository.setSetCompleted(1, 1, false))
                    assertTrue(repository.setSetCompleted(2, 0, true))
                    val session = requireNotNull(repository.getUnfinishedWorkout())
                    assertEquals(listOf(false, false, false, false, true), session.exercises[0].setStates.map { it.isCompleted })
                    assertEquals(List(5) { false }, session.exercises[1].setStates.map { it.isCompleted })
                    assertTrue(session.exercises[2].setStates[0].isCompleted)
                    assertEquals(session, RoomWorkoutRepository(dao).getUnfinishedWorkout())
                    session
                } finally {
                    database.close()
                }
                val reopened = openDatabase(name)
                try {
                    val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) { 5678L }
                    assertEquals(saved, repository.getUnfinishedWorkout())
                    val otherWorkout = if (workout == Workout.A) Workout.B else Workout.A
                    assertEquals(saved, repository.startWorkout(otherWorkout))
                    assertEquals(saved.exercises.sumOf { it.sets }, reopened.unfinishedWorkoutDao().getSets(saved.id).size)
                } finally {
                    reopened.close()
                }
            } finally {
                deleteDatabase(name)
            }
        }
    }

    @Test
    fun repeatedCompletionWritesKeepTheRequestedState() = runTest {
        withDatabase("repeat-set.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            val original = repository.startWorkout(Workout.B)
            assertTrue(repository.setSetCompleted(2, 0, true))
            val completed = repository.getUnfinishedWorkout()
            assertTrue(repository.setSetCompleted(2, 0, true))
            assertEquals(completed, repository.getUnfinishedWorkout())
            assertTrue(repository.setSetCompleted(2, 0, false))
            assertTrue(repository.setSetCompleted(2, 0, false))
            assertEquals(original, repository.getUnfinishedWorkout())
        }
    }

    @Test
    fun missingSetsCannotBeCompletedAndDoNotCreateOrChangeASession() = runTest {
        withDatabase("missing-set.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            assertFalse(repository.setSetCompleted(0, 0, true))
            assertNull(repository.getUnfinishedWorkout())
            val original = repository.startWorkout(Workout.B)
            for ((exercisePosition, setPosition) in listOf(-1 to 0, 3 to 0, 0 to -1, 0 to 5, 2 to 1)) {
                assertFalse(repository.setSetCompleted(exercisePosition, setPosition, true))
                assertFalse(repository.setSetCompleted(exercisePosition, setPosition, false))
            }
            assertEquals(original, repository.getUnfinishedWorkout())
        }
    }

    @Test
    fun concurrentUpdatesAcrossDatabaseInstancesPreserveBothSets() = runTest {
        withDatabase("concurrent-sets.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            val original = repository.startWorkout(Workout.A)
            val second = openDatabase("concurrent-sets.db")
            try {
                val secondRepository = RoomWorkoutRepository(second.unfinishedWorkoutDao())
                val results = listOf(
                    async(Dispatchers.Default) { repository.setSetCompleted(0, 0, true) },
                    async(Dispatchers.Default) { secondRepository.setSetCompleted(0, 1, true) },
                ).awaitAll()
                assertEquals(listOf(true, true), results)
                assertEquals(
                    original.copy(exercises = listOf(
                        original.exercises[0].copy(setStates = List(5) { UnfinishedWorkoutSet(it, it < 2, if (it < 2) original.exercises[0].reps else null) }),
                        original.exercises[1],
                        original.exercises[2],
                    )),
                    repository.getUnfinishedWorkout(),
                )
            } finally {
                second.close()
            }
        }
    }

    @Test
    fun finalizingActiveWorkoutPersistsItsCompletionTimestamp() = runTest {
        for (workout in Workout.entries) {
            withDatabase("finalize-${workout.name}.db") { database ->
                val dao = database.unfinishedWorkoutDao()
                val active = RoomWorkoutRepository(dao) { 1234L }.startWorkout(workout)
                val before = requireNotNull(dao.getWorkout(active.id))
                assertNull(before.completedAtEpochMillis)
                assertEquals(1, before.unfinishedSlot)

                assertTrue(RoomWorkoutRepository(dao) { 5678L }.finalizeWorkout(active.id))

                assertEquals(
                    before.copy(completedAtEpochMillis = 5678L, unfinishedSlot = null),
                    dao.getWorkout(active.id),
                )
            }
        }
    }

    @Test
    fun completedReadRejectsMissingAndUnfinishedIdsWithoutWritingOrReadingTheClock() = runTest {
        withDatabase("completed-read-empty.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val reader = RoomWorkoutRepository(dao) { error("Completed reads must not consult the clock") }
            assertNull(reader.getCompletedWorkout(1L))
            val active = RoomWorkoutRepository(dao) { 1234L }.startWorkout(Workout.B)
            assertNull(reader.getCompletedWorkout(active.id))
            assertNull(reader.getCompletedWorkout(Long.MAX_VALUE))
            assertEquals(active, reader.getUnfinishedWorkout())
        }
    }

    @Test
    fun completedSummaryReloadsItsOriginalSessionAndLoggedSetsAfterReopening() = runTest {
        for (workout in Workout.entries) {
            val name = "completed-summary-${workout.name}.db"
            deleteDatabase(name)
            try {
                val database = openDatabase(name)
                val expected = try {
                    val dao = database.unfinishedWorkoutDao()
                    val active = RoomWorkoutRepository(dao) { 1000L }.startWorkout(workout)
                    val repository = RoomWorkoutRepository(dao) { 2_539_000L }
                    assertTrue(repository.setSetCompleted(0, 0, true))
                    assertTrue(repository.setSetCompleted(2, 0, true))
                    val logged = requireNotNull(repository.getUnfinishedWorkout())
                    assertTrue(repository.finalizeWorkout(active.id))
                    val saved = requireNotNull(repository.getCompletedWorkout(active.id))
                    assertEquals(
                        CompletedWorkout(active.id, workout, 1000L, 2_539_000L, logged.exercises),
                        saved,
                    )
                    assertEquals(2, saved.completedSets)
                    assertEquals(if (workout == Workout.A) 15 else 11, saved.prescribedSets)
                    assertEquals(2_538_000L, saved.durationMillis)
                    saved
                } finally {
                    database.close()
                }
                val reopened = openDatabase(name)
                try {
                    val dao = reopened.unfinishedWorkoutDao()
                    val reader = RoomWorkoutRepository(dao) { error("Summary reads do not consult the clock") }
                    assertEquals(expected, reader.getCompletedWorkout(expected.id))
                    val later = RoomWorkoutRepository(dao) { 3_000_000L }.startWorkout(workout.nextWorkout())
                    assertEquals(expected, reader.getCompletedWorkout(expected.id))
                    assertNull(reader.getCompletedWorkout(later.id))
                    assertEquals(later, reader.getUnfinishedWorkout())
                } finally {
                    reopened.close()
                }
            } finally {
                deleteDatabase(name)
            }
        }
    }

    @Test
    fun completedSummaryUsesSavedNonDefaultPrescriptionsInPersistedOrder() = runTest {
        withDatabase("completed-summary-snapshots.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val stored = dao.insertSessionIfAbsent(
                UnfinishedWorkoutEntity(Workout.B, 1234L),
                listOf(
                    UnfinishedWorkoutExerciseEntity(0, 2, Exercise.DEADLIFT, 1, 4, 60.0),
                    UnfinishedWorkoutExerciseEntity(0, 0, Exercise.SQUAT, 3, 5, 40.0),
                    UnfinishedWorkoutExerciseEntity(0, 1, Exercise.OVERHEAD_PRESS, 5, 3, 25.0),
                ),
            )
            val repository = RoomWorkoutRepository(dao) { 5678L }
            assertTrue(repository.setSetCompleted(0, 1, true))
            val logged = requireNotNull(repository.getUnfinishedWorkout())
            assertTrue(repository.finalizeWorkout(stored.session.id))

            val saved = requireNotNull(repository.getCompletedWorkout(stored.session.id))
            assertEquals(logged.exercises, saved.exercises)
            assertEquals(listOf(Exercise.SQUAT, Exercise.OVERHEAD_PRESS, Exercise.DEADLIFT), saved.exercises.map { it.exercise })
            assertEquals(listOf(40.0, 25.0, 60.0), saved.exercises.map { it.weightKg })
            assertEquals(9, saved.prescribedSets)
            assertEquals(1, saved.completedSets)
        }
    }

    @Test
    fun completedHistoryReturnsOnlyCompletedSessionsInSavedDateOrder() = runTest {
        withDatabase("completed-history.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val first = RoomWorkoutRepository(dao) { 1_000L }.startWorkout(Workout.A)
            assertTrue(RoomWorkoutRepository(dao) { 3_000L }.finalizeWorkout(first.id))

            val second = RoomWorkoutRepository(dao) { 4_000L }.startWorkout(Workout.B)
            assertTrue(RoomWorkoutRepository(dao) { 2_000L }.finalizeWorkout(second.id))

            val active = RoomWorkoutRepository(dao) { 5_000L }.startWorkout(Workout.A)
            val source: CompletedWorkoutSource = RoomWorkoutRepository(dao) {
                error("History reads must not consult the clock")
            }

            val history = source.getCompletedWorkouts()
            assertEquals(listOf(first.id, second.id), history.map { it.id })
            assertEquals(listOf(3_000L, 2_000L), history.map { it.completedAtEpochMillis })
            assertEquals(listOf(CompletedWorkoutType.A, CompletedWorkoutType.B), history.map { it.workout })
            assertEquals(listOf(5, 5, 5), history.first().exercises.map { it.sets })
            assertNull(source.getCompletedWorkoutById(active.id))
            assertNull(source.getCompletedWorkoutById(Long.MAX_VALUE))
        }
    }

    @Test
    fun nextPrescriptionBeforeAnyCompletionUsesCanonicalDefaultsAndDoesNotCreateASession() = runTest {
        withDatabase("next-prescription-empty.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) {
                error("Prescription reads do not consult the clock")
            }
            val prescription = repository.getNextWorkoutPrescription()
            assertEquals(Workout.A, prescription.workout)
            assertEquals(Workout.A.exercises, prescription.exercises.map { it.exercise })
            assertEquals(listOf(5, 5, 5), prescription.exercises.map { it.sets })
            assertEquals(listOf(5, 5, 5), prescription.exercises.map { it.reps })
            assertEquals(listOf(20.0, 20.0, 20.0), prescription.exercises.map { it.weightKg })
            val switched = repository.getNextWorkoutPrescription(Workout.B)
            assertEquals(Workout.B, switched.workout)
            assertEquals(Workout.B.exercises, switched.exercises.map { it.exercise })
            assertEquals(listOf(5, 5, 1), switched.exercises.map { it.sets })
            assertEquals(listOf(20.0, 20.0, 20.0), switched.exercises.map { it.weightKg })
            assertEquals(prescription, repository.getNextWorkoutPrescription())
            assertNull(repository.getUnfinishedWorkout())
        }
    }

    @Test
    fun nextPrescriptionCarriesEachLiftsLatestSavedWeightAcrossAAndBAndIntoTheNextStart() = runTest {
        val name = "next-prescription-weights.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val expected = try {
                val dao = database.unfinishedWorkoutDao()
                val first = dao.insertSessionIfAbsent(
                    UnfinishedWorkoutEntity(Workout.A, 100L),
                    listOf(
                        UnfinishedWorkoutExerciseEntity(0, 0, Exercise.SQUAT, 5, 5, 40.0),
                        UnfinishedWorkoutExerciseEntity(0, 1, Exercise.BENCH_PRESS, 5, 5, 27.5),
                        UnfinishedWorkoutExerciseEntity(0, 2, Exercise.BARBELL_ROW, 5, 5, 35.0),
                    ),
                )
                assertTrue(RoomWorkoutRepository(dao) { 500L }.finalizeWorkout(first.session.id))
                val nextB = RoomWorkoutRepository(dao).getNextWorkoutPrescription()
                assertEquals(Workout.B, nextB.workout)
                assertEquals(listOf(40.0, 20.0, 20.0), nextB.exercises.map { it.weightKg })
                assertEquals(listOf(5, 5, 1), nextB.exercises.map { it.sets })

                val second = dao.insertSessionIfAbsent(
                    UnfinishedWorkoutEntity(Workout.B, 200L),
                    listOf(
                        UnfinishedWorkoutExerciseEntity(0, 0, Exercise.SQUAT, 5, 5, 45.0),
                        UnfinishedWorkoutExerciseEntity(0, 1, Exercise.OVERHEAD_PRESS, 5, 5, 32.5),
                        UnfinishedWorkoutExerciseEntity(0, 2, Exercise.DEADLIFT, 1, 5, 60.0),
                    ),
                )
                // A backward clock and partial completion must not choose older weights or increase them.
                val repository = RoomWorkoutRepository(dao) { 400L }
                assertTrue(repository.setSetCompleted(0, 0, true))
                assertTrue(repository.finalizeWorkout(second.session.id))
                val nextA = repository.getNextWorkoutPrescription()
                assertEquals(Workout.A, nextA.workout)
                assertEquals(listOf(45.0, 27.5, 35.0), nextA.exercises.map { it.weightKg })
                val selectedB = repository.getNextWorkoutPrescription(Workout.B)
                assertEquals(listOf(45.0, 32.5, 60.0), selectedB.exercises.map { it.weightKg })
                assertEquals(nextA, repository.getNextWorkoutPrescription())
                assertNull(repository.getUnfinishedWorkout())
                val started = repository.startWorkout(selectedB.workout)
                assertEquals(selectedB.exercises.map { it.weightKg }, started.exercises.map { it.weightKg })
                assertTrue(repository.finalizeWorkout(started.id))
                val startedA = repository.startWorkout(nextA.workout)
                assertEquals(nextA.exercises.map { it.exercise }, startedA.exercises.map { it.exercise })
                assertEquals(nextA.exercises.map { it.weightKg }, startedA.exercises.map { it.weightKg })
                assertTrue(startedA.exercises.all { exercise -> exercise.setStates.none { it.isCompleted } })
                assertEquals(nextA, repository.getNextWorkoutPrescription())
                nextA
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            try {
                val reader = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) {
                    error("Restored prescription reads do not consult the clock")
                }
                assertEquals(expected, reader.getNextWorkoutPrescription())
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun nextPrescriptionIgnoresWeightsFromAnUnfinishedSession() = runTest {
        withDatabase("next-prescription-unfinished.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val active = dao.insertSessionIfAbsent(
                UnfinishedWorkoutEntity(Workout.B, 1234L),
                Workout.B.exercises.mapIndexed { position, exercise ->
                    UnfinishedWorkoutExerciseEntity(0, position, exercise, exercise.sets, exercise.reps, 100.0)
                },
            )
            val repository = RoomWorkoutRepository(dao) { error("Prescription reads do not consult the clock") }
            val before = dao.getSession(active.session.id)
            assertEquals(Workout.A, repository.getNextWorkoutPrescription().workout)
            assertEquals(listOf(20.0, 20.0, 20.0), repository.getNextWorkoutPrescription().exercises.map { it.weightKg })
            assertEquals(before, dao.getSession(active.session.id))
        }
    }

    @Test
    fun completedWorkoutIsNoLongerActiveEvenAfterDatabaseReopen() = runTest {
        val name = "finalize-reopen.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val workoutId = try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
                val active = repository.startWorkout(Workout.A)
                assertTrue(repository.finalizeWorkout(active.id))
                assertNull(repository.getUnfinishedWorkout())
                assertNull(database.unfinishedWorkoutDao().getSession())
                active.id
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            try {
                val dao = reopened.unfinishedWorkoutDao()
                val repository = RoomWorkoutRepository(dao) { error("Loading must not read the clock") }
                assertNull(repository.getUnfinishedWorkout())
                assertNull(dao.getUnfinishedWorkout())
                assertEquals(1234L, requireNotNull(dao.getWorkout(workoutId)).completedAtEpochMillis)
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun finalizationPreservesLoggedSetsAndSavedPrescriptionsAfterReopen() = runTest {
        val name = "finalize-sets.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val expected = try {
                val dao = database.unfinishedWorkoutDao()
                dao.insertSessionIfAbsent(
                    UnfinishedWorkoutEntity(Workout.B, 1234L),
                    listOf(
                        UnfinishedWorkoutExerciseEntity(0, 2, Exercise.DEADLIFT, 1, 4, 60.0),
                        UnfinishedWorkoutExerciseEntity(0, 0, Exercise.SQUAT, 3, 5, 40.0),
                        UnfinishedWorkoutExerciseEntity(0, 1, Exercise.OVERHEAD_PRESS, 5, 3, 25.0),
                    ),
                )
                val repository = RoomWorkoutRepository(dao) { 5678L }
                assertTrue(repository.setSetCompleted(0, 0, true))
                assertTrue(repository.setSetCompleted(1, 2, true))
                assertTrue(repository.setSetCompleted(1, 2, false))
                assertTrue(repository.setSetCompleted(2, 0, true))
                val before = requireNotNull(dao.getSession())
                assertEquals(listOf(true, false, false), before.sets.filter { it.exercisePosition == 0 }.map { it.isCompleted })
                assertEquals(List(5) { false }, before.sets.filter { it.exercisePosition == 1 }.map { it.isCompleted })
                assertTrue(before.sets.last().isCompleted)

                assertTrue(repository.finalizeWorkout(before.session.id))

                val completed = before.copy(
                    session = before.session.copy(completedAtEpochMillis = 5678L, unfinishedSlot = null),
                )
                assertEquals(completed, dao.getSession(before.session.id))
                assertFalse(repository.setSetCompleted(0, 0, false))
                assertEquals(completed, dao.getSession(before.session.id))
                completed
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            try {
                assertEquals(expected, reopened.unfinishedWorkoutDao().getSession(expected.session.id))
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun repeatedFinalizationDoesNotChangeCompletionOrFinalizeALaterWorkout() = runTest {
        withDatabase("repeat-finalize.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val repository = RoomWorkoutRepository(dao) { 1234L }
            val original = repository.startWorkout(Workout.A)
            assertTrue(repository.setSetCompleted(0, 0, true))
            assertTrue(RoomWorkoutRepository(dao) { 5678L }.finalizeWorkout(original.id))
            val completed = requireNotNull(dao.getSession(original.id))

            assertFalse(RoomWorkoutRepository(dao) { 9000L }.finalizeWorkout(original.id))
            assertEquals(completed, dao.getSession(original.id))
            assertNull(repository.getUnfinishedWorkout())

            val second = openDatabase("repeat-finalize.db")
            try {
                val secondRepository = RoomWorkoutRepository(second.unfinishedWorkoutDao()) { 10000L }
                assertFalse(secondRepository.finalizeWorkout(original.id))
                assertEquals(completed, second.unfinishedWorkoutDao().getSession(original.id))
                val next = secondRepository.startWorkout(Workout.A)
                assertTrue(next.id != original.id)
                assertProgram(Workout.A, next)

                assertFalse(secondRepository.finalizeWorkout(original.id))
                assertEquals(next, secondRepository.getUnfinishedWorkout())
                assertTrue(secondRepository.setSetCompleted(1, 0, true))
                assertEquals(completed, dao.getSession(original.id))
                assertTrue(secondRepository.finalizeWorkout(next.id))
                assertEquals(completed, dao.getSession(original.id))
                assertEquals(10000L, requireNotNull(dao.getWorkout(next.id)).completedAtEpochMillis)
                assertNull(secondRepository.getUnfinishedWorkout())
            } finally {
                second.close()
            }
        }
    }

    @Test
    fun concurrentFinalizationAcrossDatabaseInstancesCompletesOnlyOnce() = runTest {
        withDatabase("concurrent-finalize.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val repository = RoomWorkoutRepository(dao) { 1234L }
            val active = repository.startWorkout(Workout.B)
            assertTrue(repository.setSetCompleted(2, 0, true))
            val before = requireNotNull(dao.getSession())
            val second = openDatabase("concurrent-finalize.db")
            try {
                val results = listOf(
                    async(Dispatchers.Default) { RoomWorkoutRepository(dao) { 5678L }.finalizeWorkout(active.id) },
                    async(Dispatchers.Default) {
                        RoomWorkoutRepository(second.unfinishedWorkoutDao()) { 9000L }.finalizeWorkout(active.id)
                    },
                ).awaitAll()

                assertEquals(1, results.count { it })
                val timestamp = if (results.first()) 5678L else 9000L
                assertEquals(
                    before.copy(session = before.session.copy(completedAtEpochMillis = timestamp, unfinishedSlot = null)),
                    dao.getSession(active.id),
                )
                assertNull(repository.getUnfinishedWorkout())
                assertEquals(Workout.A, repository.getNextWorkout())
                assertEquals(Workout.A, RoomWorkoutRepository(second.unfinishedWorkoutDao()).getNextWorkout())
            } finally {
                second.close()
            }
        }
    }

    @Test
    fun missingWorkoutCannotBeFinalizedAndLeavesTheActiveSessionUnchanged() = runTest {
        withDatabase("missing-finalize.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            assertFalse(repository.finalizeWorkout(1L))
            assertNull(repository.getUnfinishedWorkout())
            val active = repository.startWorkout(Workout.A)
            assertFalse(repository.finalizeWorkout(Long.MAX_VALUE))
            assertEquals(active, repository.getUnfinishedWorkout())
        }
    }

    @Test
    fun nextWorkoutStartsWithAWithoutWritingOrReadingTheClock() = runTest {
        withDatabase("next-empty.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val repository = RoomWorkoutRepository(dao) { error("Selection must not read the clock") }
            assertEquals(Workout.A, repository.getNextWorkout())
            assertEquals(Workout.A, repository.getNextWorkout())
            assertNull(dao.getLastCompletedWorkout())
            assertNull(dao.getUnfinishedWorkout())
            assertNull(dao.getWorkout(1L))
        }
    }

    @Test
    fun completingSuccessiveSessionsAlternatesTheNextProgram() = runTest {
        withDatabase("alternating-sessions.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            for (expected in listOf(Workout.A, Workout.B, Workout.A, Workout.B)) {
                val selected = repository.getNextWorkout()
                assertEquals(expected, selected)
                val active = repository.startWorkout(selected)
                assertProgram(expected, active)
                assertEquals(expected, repository.getNextWorkout())
                assertTrue(repository.finalizeWorkout(active.id))
                assertEquals(expected.nextWorkout(), repository.getNextWorkout())
                assertEquals(expected.nextWorkout(), repository.getNextWorkout())
                assertNull(repository.getUnfinishedWorkout())
            }
        }
    }

    @Test
    fun startingAndCompletingSetsDoNotAdvanceNextWorkout() = runTest {
        withDatabase("next-unfinished.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            // Selection follows completed history, not the chosen program or the number of starts.
            val active = repository.startWorkout(Workout.B)
            assertEquals(Workout.A, repository.getNextWorkout())
            assertEquals(active, repository.startWorkout(Workout.A))
            for ((exercisePosition, exercise) in active.exercises.withIndex()) {
                for (setPosition in 0 until exercise.sets) {
                    assertTrue(repository.setSetCompleted(exercisePosition, setPosition, true))
                }
            }
            assertEquals(Workout.A, repository.getNextWorkout())
            assertEquals(Workout.B, repository.getUnfinishedWorkout()?.workout)
        }
    }

    @Test
    fun nextWorkoutAfterEitherCompletedProgramSurvivesDatabaseReopen() = runTest {
        for (completed in Workout.entries) {
            val name = "next-reopen-${completed.name}.db"
            deleteDatabase(name)
            try {
                val database = openDatabase(name)
                try {
                    val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
                    val active = repository.startWorkout(completed)
                    assertTrue(repository.setSetCompleted(0, 0, true))
                    assertTrue(repository.finalizeWorkout(active.id))
                    assertEquals(completed.nextWorkout(), repository.getNextWorkout())
                } finally {
                    database.close()
                }
                val reopened = openDatabase(name)
                try {
                    val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) {
                        error("Selection must not read the clock")
                    }
                    assertEquals(completed.nextWorkout(), repository.getNextWorkout())
                    assertNull(repository.getUnfinishedWorkout())
                } finally {
                    reopened.close()
                }
            } finally {
                deleteDatabase(name)
            }
        }
    }

    @Test
    fun selectionUsesSessionOrderWhenCompletionTimesRepeatOrMoveBackwards() = runTest {
        withDatabase("next-clock-change.db") { database ->
            var now = 5000L
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { now }
            val first = repository.startWorkout(Workout.A)
            assertTrue(repository.finalizeWorkout(first.id))
            assertEquals(Workout.B, repository.getNextWorkout())

            val second = repository.startWorkout(Workout.B)
            assertTrue(repository.finalizeWorkout(second.id))
            assertEquals(Workout.A, repository.getNextWorkout())

            now = 1000L
            val third = repository.startWorkout(Workout.A)
            assertTrue(repository.finalizeWorkout(third.id))
            assertEquals(Workout.B, repository.getNextWorkout())
        }
    }

    @Test
    fun repeatedAndMissingFinalizationDoNotAdvanceSelectionAgain() = runTest {
        withDatabase("next-finalize-retries.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1234L }
            assertFalse(repository.finalizeWorkout(Long.MAX_VALUE))
            assertEquals(Workout.A, repository.getNextWorkout())
            val first = repository.startWorkout(Workout.A)
            assertFalse(repository.finalizeWorkout(Long.MAX_VALUE))
            assertEquals(Workout.A, repository.getNextWorkout())
            assertTrue(repository.finalizeWorkout(first.id))
            assertEquals(Workout.B, repository.getNextWorkout())
            assertFalse(repository.finalizeWorkout(first.id))
            assertEquals(Workout.B, repository.getNextWorkout())

            val second = repository.startWorkout(repository.getNextWorkout())
            assertFalse(repository.finalizeWorkout(first.id))
            assertEquals(second, repository.getUnfinishedWorkout())
            assertEquals(Workout.B, repository.getNextWorkout())
            assertTrue(repository.finalizeWorkout(second.id))
            assertEquals(Workout.A, repository.getNextWorkout())
            assertFalse(repository.finalizeWorkout(first.id))
            assertFalse(repository.finalizeWorkout(second.id))
            assertEquals(Workout.A, repository.getNextWorkout())
        }
    }


    @Test
    fun setAndRestSurviveReopeningWithRunningAndExpiredDeadlineRecovery() = runTest {
        val name = "rest-recovery.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val saved = try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                val started = repository.startWorkout(Workout.B)
                assertNull(started.restTimer)
                requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
            } finally {
                database.close()
            }
            assertEquals(RestTimer(181_000), saved.restTimer)
            assertTrue(saved.exercises[0].setStates[0].isCompleted)
            val reopened = openDatabase(name)
            try {
                val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) {
                    error("Recovery must not change the deadline or read the repository clock")
                }
                val restored = requireNotNull(repository.getUnfinishedWorkout())
                assertEquals(saved, restored)
                assertEquals(RestTimerState.Running(60_000), RestTimerRules { 121_000 }.state(restored.restTimer))
                assertEquals(RestTimerState.Expired, RestTimerRules { 181_000 }.state(restored.restTimer))
                assertEquals(RestTimerState.Expired, RestTimerRules { 300_000 }.state(restored.restTimer))
                assertEquals(RestTimerState.Running(90_000), RestTimerRules { 91_000 }.state(restored.restTimer))
                assertEquals(saved, RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) { 91_000L }.startWorkout(Workout.A))
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun undoPreservesRestAndOtherSetsAndSurvivesReopening() = runTest {
        for (workout in Workout.entries) {
            val name = "undo-reopen-${workout.name}.db"
            deleteDatabase(name)
            try {
                val database = openDatabase(name)
                val undone = try {
                    val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                    val started = repository.startWorkout(workout)
                    repository.completeSetAndStartRest(started.id, 0, 1, 180_000)
                    val completed = requireNotNull(repository.completeSetAndStartRest(started.id, 2, 0, 180_000))
                    val undoRepository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) {
                        error("Undo must not read the clock or replace rest")
                    }
                    val saved = requireNotNull(undoRepository.undoSetCompletion(started.id, 2, 0))
                    assertEquals(completed.copy(exercises = completed.exercises.mapIndexed { position, exercise ->
                        if (position != 2) exercise else exercise.copy(setStates = exercise.setStates.map {
                            if (it.position != 0) it else it.copy(isCompleted = false, completedReps = null)
                        })
                    }), saved)
                    assertEquals(saved, undoRepository.undoSetCompletion(started.id, 2, 0))
                    saved
                } finally {
                    database.close()
                }
                val reopened = openDatabase(name)
                try {
                    val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) { 31_000L }
                    assertEquals(undone, repository.getUnfinishedWorkout())
                    val recompleted = requireNotNull(repository.completeSetAndStartRest(undone.id, 2, 0, 180_000))
                    assertTrue(recompleted.exercises[2].setStates[0].isCompleted)
                    assertEquals(RestTimer(211_000), recompleted.restTimer)
                    assertEquals(undone.exercises.take(2), recompleted.exercises.take(2))
                } finally {
                    reopened.close()
                }
            } finally {
                deleteDatabase(name)
            }
        }
    }

    @Test
    fun undoRejectsMissingSetsAndCompletedOrStaleSessions() = runTest {
        withDatabase("undo-invalid.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            assertNull(repository.undoSetCompletion(1L, 0, 0))
            val started = repository.startWorkout(Workout.B)
            val completed = requireNotNull(repository.completeSetAndStartRest(started.id, 2, 0, 180_000))
            assertNull(repository.undoSetCompletion(started.id, -1, 0))
            assertNull(repository.undoSetCompletion(started.id, 0, 5))
            assertNull(repository.undoSetCompletion(started.id, 2, 1))
            assertNull(repository.undoSetCompletion(Long.MAX_VALUE, 2, 0))
            assertEquals(completed, repository.getUnfinishedWorkout())
            assertTrue(repository.finalizeWorkout(started.id))
            val saved = repository.getCompletedWorkout(started.id)
            val later = repository.startWorkout(Workout.A)
            assertNull(repository.undoSetCompletion(started.id, 2, 0))
            assertEquals(saved, repository.getCompletedWorkout(started.id))
            assertEquals(later, repository.getUnfinishedWorkout())
        }
    }

    @Test
    fun failedUndoRollsBackAndRetainsRestForRetry() = runTest {
        withDatabase("undo-rollback.db") { database ->
            val dao = database.unfinishedWorkoutDao()
            val repository = RoomWorkoutRepository(dao) { 1_000L }
            val started = repository.startWorkout(Workout.A)
            val completed = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
            database.useWriterConnection { connection ->
                connection.executeSQL("""
                    CREATE TRIGGER reject_undo AFTER UPDATE OF isCompleted ON unfinished_workout_set
                    WHEN NEW.isCompleted = 0
                    BEGIN SELECT RAISE(ABORT, 'undo rejected'); END
                """.trimIndent())
            }
            assertFails { repository.undoSetCompletion(started.id, 0, 0) }
            assertEquals(completed, repository.getUnfinishedWorkout())
            database.useWriterConnection { it.executeSQL("DROP TRIGGER reject_undo") }
            val undone = requireNotNull(repository.undoSetCompletion(started.id, 0, 0))
            assertFalse(undone.exercises[0].setStates[0].isCompleted)
            assertEquals(completed.restTimer, undone.restTimer)
        }
    }

    @Test
    fun concurrentDuplicateUndoPreservesRestAndNeighboringSets() = runTest {
        withDatabase("undo-concurrent.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val started = repository.startWorkout(Workout.A)
            repository.completeSetAndStartRest(started.id, 0, 0, 180_000)
            val completed = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 1, 180_000))
            val otherDatabase = openDatabase("undo-concurrent.db")
            try {
                val otherRepository = RoomWorkoutRepository(otherDatabase.unfinishedWorkoutDao()) { 31_000L }
                val results = listOf(
                    async(Dispatchers.Default) { repository.undoSetCompletion(started.id, 0, 0) },
                    async(Dispatchers.Default) { otherRepository.undoSetCompletion(started.id, 0, 0) },
                ).awaitAll()
                val saved = requireNotNull(repository.getUnfinishedWorkout())
                assertTrue(results.all { it == saved })
                assertFalse(saved.exercises[0].setStates[0].isCompleted)
                assertTrue(saved.exercises[0].setStates[1].isCompleted)
                assertEquals(completed.restTimer, saved.restTimer)
                assertEquals(completed.exercises.drop(1), saved.exercises.drop(1))
            } finally {
                otherDatabase.close()
            }
        }
    }

    @Test
    fun onlyNewSetCompletionReplacesRunningOrExpiredRest() = runTest {
        withDatabase("rest-replace.db") { database ->
            var now = 1_000L
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { now }
            val started = repository.startWorkout(Workout.A)
            val first = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
            now = 61_000
            assertEquals(first, repository.completeSetAndStartRest(started.id, 0, 0, 30_000))
            val second = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 1, 180_000))
            assertEquals(RestTimer(241_000), second.restTimer)
            assertTrue(second.exercises[0].setStates.take(2).all { it.isCompleted })
            assertEquals(first.exercises[1], second.exercises[1])
            now = 300_000
            assertEquals(second, repository.completeSetAndStartRest(started.id, 0, 1, 180_000))
            val third = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 2, 180_000))
            assertEquals(RestTimer(480_000), third.restTimer)
        }
    }

    @Test
    fun missingSetsInvalidDurationsAndStaleSessionIdsLeaveRestUnchanged() = runTest {
        withDatabase("rest-invalid.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            assertNull(repository.completeSetAndStartRest(1, 0, 0, 180_000))
            val started = repository.startWorkout(Workout.B)
            val saved = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
            assertNull(repository.completeSetAndStartRest(started.id, -1, 0, 180_000))
            assertNull(repository.completeSetAndStartRest(started.id, 0, 5, 180_000))
            assertNull(repository.completeSetAndStartRest(started.id, 2, 1, 180_000))
            assertNull(repository.completeSetAndStartRest(Long.MAX_VALUE, 0, 0, 180_000))
            assertFails { repository.completeSetAndStartRest(started.id, 0, 1, 0) }
            assertFails { repository.completeSetAndStartRest(started.id, 0, 1, Long.MAX_VALUE) }
            assertEquals(saved, repository.getUnfinishedWorkout())

            assertTrue(repository.finalizeWorkout(started.id))
            assertNull(database.unfinishedWorkoutDao().getWorkout(started.id)?.restDeadlineEpochMillis)
            val later = repository.startWorkout(Workout.A)
            assertNull(repository.completeSetAndStartRest(started.id, 0, 1, 180_000))
            assertEquals(later, repository.getUnfinishedWorkout())
            assertNull(later.restTimer)
        }
    }

    @Test
    fun aFailedRestWriteRollsBackTheSetAndPreservesTheOldDeadline() = runTest {
        withDatabase("rest-rollback.db") { database ->
            var now = 1_000L
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { now }
            val started = repository.startWorkout(Workout.A)
            val saved = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
            database.useWriterConnection { connection ->
                connection.executeSQL("""
                    CREATE TRIGGER reject_rest BEFORE UPDATE OF restDeadlineEpochMillis ON unfinished_workout
                    WHEN NEW.restDeadlineEpochMillis IS NOT NULL
                    BEGIN SELECT RAISE(ABORT, 'Rest write failed'); END
                """.trimIndent())
            }
            now = 61_000
            assertFails { repository.completeSetAndStartRest(started.id, 0, 1, 180_000) }
            assertEquals(saved, repository.getUnfinishedWorkout())
            database.useWriterConnection { it.executeSQL("DROP TRIGGER reject_rest") }
            val retried = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 1, 180_000))
            assertTrue(retried.exercises[0].setStates[1].isCompleted)
            assertEquals(RestTimer(241_000), retried.restTimer)
        }
    }

    @Test
    fun concurrentDuplicateSetTapsAcrossDatabaseInstancesRetainOneDeadline() = runTest {
        withDatabase("rest-duplicate.db") { database ->
            val started = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }.startWorkout(Workout.A)
            val second = openDatabase("rest-duplicate.db")
            try {
                val results = listOf(
                    async(Dispatchers.Default) {
                        RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                            .completeSetAndStartRest(started.id, 0, 0, 180_000)
                    },
                    async(Dispatchers.Default) {
                        RoomWorkoutRepository(second.unfinishedWorkoutDao()) { 2_000L }
                            .completeSetAndStartRest(started.id, 0, 0, 180_000)
                    },
                ).awaitAll()
                assertEquals(results.first(), results.last())
                val saved = requireNotNull(results.first())
                assertTrue(saved.restTimer in listOf(RestTimer(181_000), RestTimer(182_000)))
                assertEquals(1, saved.exercises.sumOf { exercise -> exercise.setStates.count { it.isCompleted } })
                assertEquals(saved, RoomWorkoutRepository(database.unfinishedWorkoutDao()).getUnfinishedWorkout())
            } finally {
                second.close()
            }
        }
    }

    @Test
    fun concurrentDifferentSetsPreserveBothCompletionsAndTheLastCommittedRest() = runTest {
        withDatabase("rest-concurrent.db") { database ->
            val started = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }.startWorkout(Workout.B)
            val second = openDatabase("rest-concurrent.db")
            try {
                listOf(
                    async(Dispatchers.Default) {
                        RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                            .completeSetAndStartRest(started.id, 0, 0, 180_000)
                    },
                    async(Dispatchers.Default) {
                        RoomWorkoutRepository(second.unfinishedWorkoutDao()) { 2_000L }
                            .completeSetAndStartRest(started.id, 2, 0, 180_000)
                    },
                ).awaitAll()
                val saved = requireNotNull(RoomWorkoutRepository(database.unfinishedWorkoutDao()).getUnfinishedWorkout())
                assertTrue(saved.exercises[0].setStates[0].isCompleted)
                assertTrue(saved.exercises[2].setStates[0].isCompleted)
                assertTrue(saved.restTimer in listOf(RestTimer(181_000), RestTimer(182_000)))
                assertEquals(1, saved.exercises[2].setStates.size)
            } finally {
                second.close()
            }
        }
    }

    @Test
    fun finalizationClearsSavedRestAndKeepsLoggedSetsAfterReopen() = runTest {
        val name = "rest-finish.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val saved = try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                val started = repository.startWorkout(Workout.A)
                val logged = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
                assertTrue(repository.finalizeWorkout(started.id))
                logged
            } finally {
                database.close()
            }
            val reopened = openDatabase(name)
            try {
                val dao = reopened.unfinishedWorkoutDao()
                val repository = RoomWorkoutRepository(dao) { 300_000L }
                assertNull(repository.getUnfinishedWorkout())
                assertNull(dao.getWorkout(saved.id)?.restDeadlineEpochMillis)
                assertEquals(saved.exercises, repository.getCompletedWorkout(saved.id)?.exercises)
                val later = repository.startWorkout(Workout.B)
                assertNull(later.restTimer)
                assertFalse(repository.finalizeWorkout(saved.id))
                assertEquals(later, repository.getUnfinishedWorkout())
            } finally {
                reopened.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    @Test
    fun editedExerciseSurvivesReopenAndHistoryRetainsSessionDetailsWhileNextProgramStaysCanonical() = runTest {
        val name = "exercise-edit-reopen.db"
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            val saved = try {
                val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
                val started = repository.startWorkout(Workout.A)
                // Existing stored labels remain readable and cannot be changed by prescription edits.
                val dao = database.unfinishedWorkoutDao()
                val exercise = dao.getExercises(started.id).first()
                assertEquals(1, dao.updateExercise(exercise.copy(customName = "Front Squat")))
                val logged = requireNotNull(repository.completeSetAndStartRest(started.id, 0, 0, 180_000))
                val edit = ExerciseEdit(82.5, 6, 4, 150_000)
                val edited = requireNotNull(repository.editExercise(started.id, 0, edit))
                assertEquals(logged.restTimer, edited.restTimer)
                assertTrue(edited.exercises[0].setStates[0].isCompleted)
                assertEquals(6, edited.exercises[0].setStates.size)
                assertEquals(logged.exercises.drop(1), edited.exercises.drop(1))
                edited
            } finally { database.close() }
            val reopened = openDatabase(name)
            try {
                val repository = RoomWorkoutRepository(reopened.unfinishedWorkoutDao()) { 2_000L }
                assertEquals(saved, repository.getUnfinishedWorkout())
                assertTrue(repository.finalizeWorkout(saved.id))
                val record = requireNotNull(repository.getCompletedWorkoutById(saved.id))
                assertEquals("Front Squat", record.exercises[0].customName)
                assertEquals(6, record.exercises[0].sets)
                assertEquals(4, record.exercises[0].reps)
                val next = repository.startWorkout(Workout.B).exercises[0]
                assertEquals(Exercise.SQUAT, next.exercise)
                assertNull(next.customName)
                assertNull(next.restDurationMillis)
                assertEquals(5, next.sets)
                assertEquals(5, next.reps)
                assertEquals(82.5, next.weightKg)
                assertNull(repository.editExercise(saved.id, 0, ExerciseEdit(10.0, 1, 1, 0)))
            } finally { reopened.close() }
        } finally { deleteDatabase(name) }
    }

    @Test
    fun shrinkingRemovesCompletedTrailingSetsAndReaddingStartsIncomplete() = runTest {
        withDatabase("exercise-edit-sets.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val session = repository.startWorkout(Workout.A)
            requireNotNull(repository.completeSetAndStartRest(session.id, 0, 0, 180_000))
            val logged = requireNotNull(repository.completeSetAndStartRest(session.id, 0, 3, 180_000))
            val edited = requireNotNull(repository.editExercise(session.id, 0, ExerciseEdit(20.0, 3, 5, 0)))
            assertEquals(3, edited.exercises[0].setStates.size)
            assertTrue(edited.exercises[0].setStates[0].isCompleted)
            assertEquals(5, edited.exercises[0].setStates[0].completedReps)
            assertEquals(logged.exercises.drop(1), edited.exercises.drop(1))
            val expanded = requireNotNull(repository.editExercise(session.id, 0, ExerciseEdit(20.0, 5, 5, 0)))
            assertTrue(expanded.exercises[0].setStates.drop(3).all { !it.isCompleted && it.completedReps == null })
            assertEquals(logged.restTimer, edited.restTimer)
            assertEquals(expanded.restTimer, repository.getUnfinishedWorkout()?.restTimer)
            val off = requireNotNull(repository.completeSetAndStartRest(session.id, 0, 2, 180_000))
            assertNull(off.restTimer)
            val custom = requireNotNull(repository.editExercise(session.id, 0, ExerciseEdit(20.0, 4, 5, 150_000)))
            assertNull(custom.restTimer)
            val resting = requireNotNull(repository.completeSetAndStartRest(session.id, 0, 1, 180_000))
            assertEquals(RestTimer(151_000), resting.restTimer)
            assertNull(repository.editExercise(session.id, -1, ExerciseEdit(20.0, 5, 5, null)))
        }
    }

    @Test
    fun failedShrinkPreservesCompletedSetsAndRetryRemovesOnlyTrailingSets() = runTest {
        withDatabase("exercise-edit-shrink-rollback.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val session = repository.startWorkout(Workout.A)
            requireNotNull(repository.completeSetAndStartRest(session.id, 0, 0, 180_000))
            requireNotNull(repository.completeSetAndStartRest(session.id, 0, 4, 180_000))
            val original = requireNotNull(repository.setCompletedReps(session.id, 0, 4, 3))
            database.useWriterConnection {
                it.executeSQL("CREATE TRIGGER reject_shrink BEFORE DELETE ON unfinished_workout_set WHEN OLD.position = 3 BEGIN SELECT RAISE(ABORT, 'Test failure'); END")
            }
            val edit = ExerciseEdit(80.0, 2, 4, 0)
            assertFails { repository.editExercise(session.id, 0, edit) }
            assertEquals(original, repository.getUnfinishedWorkout())
            database.useWriterConnection { it.executeSQL("DROP TRIGGER reject_shrink") }
            val saved = requireNotNull(repository.editExercise(session.id, 0, edit))
            assertEquals(2, saved.exercises[0].setStates.size)
            assertEquals(original.exercises[0].setStates.take(2), saved.exercises[0].setStates)
            assertEquals(original.exercises.drop(1), saved.exercises.drop(1))
            assertEquals(original.restTimer, saved.restTimer)
        }
    }

    @Test
    fun failedSetResizeRollsBackExerciseDetailsAndPreservesTimer() = runTest {
        withDatabase("exercise-edit-rollback.db") { database ->
            val repository = RoomWorkoutRepository(database.unfinishedWorkoutDao()) { 1_000L }
            val session = repository.startWorkout(Workout.A)
            val original = requireNotNull(repository.completeSetAndStartRest(session.id, 0, 0, 180_000))
            database.useWriterConnection { connection ->
                connection.executeSQL("CREATE TRIGGER reject_extra_set BEFORE INSERT ON unfinished_workout_set WHEN NEW.position = 5 BEGIN SELECT RAISE(ABORT, 'Test failure'); END")
            }
            assertFails { repository.editExercise(session.id, 0, ExerciseEdit(80.0, 6, 4, 0)) }
            assertEquals(original, repository.getUnfinishedWorkout())
            database.useWriterConnection { it.executeSQL("DROP TRIGGER reject_extra_set") }
            assertEquals(6, repository.editExercise(session.id, 0, ExerciseEdit(80.0, 6, 4, 0))?.exercises?.get(0)?.sets)
        }
    }

    private suspend fun withDatabase(name: String, block: suspend (WorkoutDatabase) -> Unit) {
        deleteDatabase(name)
        try {
            val database = openDatabase(name)
            try {
                block(database)
            } finally {
                database.close()
            }
        } finally {
            deleteDatabase(name)
        }
    }

    private fun assertProgram(workout: Workout, session: UnfinishedWorkout) {
        val expected = when (workout) {
            Workout.A -> listOf(Exercise.SQUAT, Exercise.BENCH_PRESS, Exercise.BARBELL_ROW)
            Workout.B -> listOf(Exercise.SQUAT, Exercise.OVERHEAD_PRESS, Exercise.DEADLIFT)
        }
        assertEquals(expected, session.exercises.map { it.exercise })
        assertEquals(if (workout == Workout.A) listOf(5, 5, 5) else listOf(5, 5, 1), session.exercises.map { it.sets })
        assertEquals(listOf(5, 5, 5), session.exercises.map { it.reps })
        assertEquals(listOf(20.0, 20.0, 20.0), session.exercises.map { it.weightKg })
        session.exercises.forEach { exercise ->
            assertEquals(List(exercise.sets) { UnfinishedWorkoutSet(it) }, exercise.setStates)
        }
    }

}
