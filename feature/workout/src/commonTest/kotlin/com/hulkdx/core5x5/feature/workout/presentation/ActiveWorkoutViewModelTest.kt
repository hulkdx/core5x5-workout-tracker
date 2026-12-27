package com.hulkdx.core5x5.feature.workout.presentation

import androidx.lifecycle.ViewModelStore
import com.hulkdx.core5x5.core.preferences.domain.TrainingPreferences
import com.hulkdx.core5x5.core.preferences.domain.WeightUnit
import com.hulkdx.core5x5.core.training.domain.CardioLog
import com.hulkdx.core5x5.feature.workout.domain.CompletedWorkout
import com.hulkdx.core5x5.feature.workout.domain.Exercise
import com.hulkdx.core5x5.feature.workout.domain.RestTimer
import com.hulkdx.core5x5.feature.workout.domain.RestTimerRules
import com.hulkdx.core5x5.feature.workout.domain.UnfinishedWorkout
import com.hulkdx.core5x5.feature.workout.domain.UnfinishedWorkoutExercise
import com.hulkdx.core5x5.feature.workout.domain.Workout
import com.hulkdx.core5x5.feature.workout.domain.WorkoutPrescription
import com.hulkdx.core5x5.feature.workout.domain.WorkoutRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveWorkoutViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun cardioIsOptionalAndPreviousValuesAreOnlySuggestions() = runTest(dispatcher) {
        val original = session(Workout.A)
        val repository = FakeWorkoutRepository(original)
        repository.previousCardio = CardioLog(10, 5.5)
        val preferences = FakeTrainingPreferencesRepository()
        val viewModel = createViewModel(repository, preferences)
        dispatcher.scheduler.runCurrent()
        viewModel.openCardio()
        dispatcher.scheduler.runCurrent()
        assertNull(viewModel.uiState.value.cardioEdit)

        preferences.setCardioEnabled(true)
        dispatcher.scheduler.runCurrent()
        viewModel.openCardio()
        dispatcher.scheduler.runCurrent()
        assertEquals(repository.previousCardio, viewModel.uiState.value.cardioEdit?.toLog())
        assertFalse(viewModel.uiState.value.canFinish)
        viewModel.dismissCardio()
        assertTrue(viewModel.uiState.value.canFinish)
        assertEquals(original, repository.savedWorkout)
    }

    @Test
    fun cardioRetriesWithoutLosingInputAndCanBeEditedOrRemoved() = runTest(dispatcher) {
        val original = session(Workout.B).copy(restTimer = RestTimer(180_000L))
        val repository = FakeWorkoutRepository(original)
        val preferences = FakeTrainingPreferencesRepository(TrainingPreferences(cardioEnabled = true))
        val viewModel = createViewModel(repository, preferences)
        dispatcher.scheduler.runCurrent()
        viewModel.openCardio()
        dispatcher.scheduler.runCurrent()
        for ((time, speed) in listOf("0" to "5", "1.5" to "5", "3" to "NaN", "5" to "-1", "5" to "0")) {
            viewModel.changeCardio(time, speed)
            viewModel.saveCardio()
            dispatcher.scheduler.runCurrent()
            assertEquals(original, repository.savedWorkout)
            assertNull(viewModel.uiState.value.cardioEdit?.toLog())
        }

        viewModel.changeCardio("10", "5,5")
        repository.editError = IllegalStateException("Write failed")
        viewModel.saveCardio()
        dispatcher.scheduler.runCurrent()
        val failed = requireNotNull(viewModel.uiState.value.cardioEdit)
        assertTrue(failed.hasSaveError)
        assertEquals("5,5", failed.speed)
        repository.editError = null
        viewModel.saveCardio()
        dispatcher.scheduler.runCurrent()
        val saved = original.copy(cardio = CardioLog(10, 5.5))
        assertEquals(saved, repository.savedWorkout)
        assertEquals(saved, viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.cardioEdit)

        viewModel.openCardio()
        dispatcher.scheduler.runCurrent()
        assertEquals(saved.cardio, viewModel.uiState.value.cardioEdit?.toLog())
        viewModel.changeCardio("12", "6.5")
        viewModel.saveCardio()
        dispatcher.scheduler.runCurrent()
        assertEquals(CardioLog(12, 6.5), repository.savedWorkout?.cardio)
        viewModel.openCardio()
        dispatcher.scheduler.runCurrent()
        viewModel.saveCardio(clear = true)
        dispatcher.scheduler.runCurrent()
        assertEquals(original, repository.savedWorkout)
    }

    @Test
    fun loadsTheSavedWorkoutAndPreservesExerciseOrderAndPrescriptions() = runTest(dispatcher) {
        val savedWorkout = UnfinishedWorkout(
            workout = Workout.B,
            startedAtEpochMillis = 123L,
            exercises = listOf(
                UnfinishedWorkoutExercise(Exercise.SQUAT, sets = 5, reps = 5, weightKg = 22.5),
                UnfinishedWorkoutExercise(Exercise.OVERHEAD_PRESS, sets = 5, reps = 5, weightKg = 20.0),
                UnfinishedWorkoutExercise(Exercise.DEADLIFT, sets = 1, reps = 5, weightKg = 25.0),
            ),
            id = 1L,
        )
        val repository = FakeWorkoutRepository(savedWorkout)
        val viewModel = ActiveWorkoutViewModel(
            repository = repository,
            preferences = FakeTrainingPreferencesRepository(),
        ).also { store.put("active-workout", it) }
        assertTrue(viewModel.uiState.value.isLoading)

        dispatcher.scheduler.runCurrent()

        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertFalse(state.hasLoadError)
        assertSame(savedWorkout, state.unfinishedWorkout)
        assertEquals(1, repository.readCount)
        assertEquals(
            listOf(
                Exercise.SQUAT to (5 to (5 to 22.5)),
                Exercise.OVERHEAD_PRESS to (5 to (5 to 20.0)),
                Exercise.DEADLIFT to (1 to (5 to 25.0)),
            ),
            state.unfinishedWorkout?.exercises?.map { it.exercise to (it.sets to (it.reps to it.weightKg)) },
        )
    }

    @Test
    fun firstResumeDoesNotRepeatAnAlreadyFinishedConstructorLoad() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()

        viewModel.onResume()
        dispatcher.scheduler.runCurrent()

        assertEquals(1, repository.readCount)
        assertSame(repository.savedWorkout, viewModel.uiState.value.unfinishedWorkout)
    }

    @Test
    fun firstResumeDoesNotRepeatAnInFlightConstructorLoad() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.B)).apply {
            readGate = CompletableDeferred()
        }
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.onResume()
        dispatcher.scheduler.runCurrent()

        assertEquals(1, repository.readCount)
        assertTrue(viewModel.uiState.value.isLoading)
        repository.readGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertEquals(1, repository.readCount)
        assertSame(repository.savedWorkout, viewModel.uiState.value.unfinishedWorkout)
    }

    @Test
    fun pauseThenResumeReloadsSavedProgressAndRecoversExpiredRest() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.onResume()
        viewModel.onPause()
        val updated = requireNotNull(repository.savedWorkout).copy(
            restTimer = RestTimer(2_000),
            exercises = requireNotNull(repository.savedWorkout).exercises.map { it.copy(weightKg = 32.5) },
        )
        repository.savedWorkout = updated
        repository.now = 3_000

        viewModel.onResume()
        dispatcher.scheduler.runCurrent()

        assertEquals(2, repository.readCount)
        assertSame(updated, viewModel.uiState.value.unfinishedWorkout)
        assertTrue(viewModel.uiState.value.restTimer.isExpired)
        assertEquals("00:00", viewModel.uiState.value.restTimer.countdown)
        assertTrue(viewModel.uiState.value.canCompleteSet)
        // Cancel the recurring ticker before runTest drains the scheduler.
        viewModel.onPause()
    }

    @Test
    fun requestedMissingIdNeverLoadsOrModifiesANewerActiveSession() = runTest(dispatcher) {
        val later = session(Workout.B, id = 2L)
        val repository = FakeWorkoutRepository(later)
        val viewModel = ActiveWorkoutViewModel(
            repository = repository,
            preferences = FakeTrainingPreferencesRepository(),
            workoutId = 1L,
        ).also { store.put("active-workout", it) }
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        assertFalse(viewModel.uiState.value.canCompleteSet)
        viewModel.completeNextSet()
        viewModel.finishWorkout()
        assertEquals(emptyList(), repository.completedSetRequests)
        assertEquals(emptyList(), repository.finalizedIds)
        assertSame(later, repository.savedWorkout)
    }

    @Test
    fun finishWaitsForThePersistedCompletedReadBeforeRequestingNavigation() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.B, id = 42L))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.completedReadGate = CompletableDeferred()

        viewModel.finishWorkout()
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.isSaving)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        assertEquals(listOf(42L), repository.finalizedIds)
        assertEquals(listOf(42L), repository.completedReadIds)

        repository.completedReadGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.isSaving)
        assertFalse(viewModel.uiState.value.hasSaveError)
        assertEquals(42L, viewModel.uiState.value.requestedCompletedWorkoutId)
        assertFalse(viewModel.uiState.value.canFinish)
        viewModel.finishWorkout()
        assertEquals(listOf(42L), repository.finalizedIds)
        viewModel.onCompletionRequestHandled()
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        assertTrue(viewModel.uiState.value.isNavigating)
        assertFalse(viewModel.uiState.value.canFinish)
        viewModel.finishWorkout()
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(42L), repository.finalizedIds)
        assertEquals(1, repository.readCount)
    }

    @Test
    fun failedSaveKeepsTheSessionAndRetriesTheSameId() = runTest(dispatcher) {
        val original = session(Workout.A)
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.saveError = IllegalStateException("Disk unavailable")

        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.hasSaveError)
        assertTrue(viewModel.uiState.value.canFinish)
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)

        repository.saveError = null
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.hasSaveError)
        assertEquals(original.id, viewModel.uiState.value.requestedCompletedWorkoutId)
        assertEquals(listOf(original.id, original.id), repository.finalizedIds)
        assertEquals(1, repository.saveCount)
    }

    @Test
    fun retryAfterACommittedSaveWithLostAcknowledgementDoesNotSaveAgain() = runTest(dispatcher) {
        val original = session(Workout.A)
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.afterSaveError = IllegalStateException("Acknowledgement lost")

        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.hasSaveError)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        val persisted = repository.completed
        assertEquals(1, repository.saveCount)

        repository.afterSaveError = null
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertEquals(original.id, viewModel.uiState.value.requestedCompletedWorkoutId)
        assertSame(persisted, repository.completed)
        assertEquals(1, repository.saveCount)
    }

    @Test
    fun failedVerificationCanRetryWithoutRewritingTheCompletedSession() = runTest(dispatcher) {
        val original = session(Workout.B)
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.completedReadError = IllegalStateException("Read failed")

        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.hasSaveError)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        repository.completedReadError = null
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertEquals(original.id, viewModel.uiState.value.requestedCompletedWorkoutId)
        assertEquals(1, repository.saveCount)
    }

    @Test
    fun missingSavedSessionNeverRequestsSuccessOrFinalizesALaterSession() = runTest(dispatcher) {
        val original = session(Workout.A)
        val later = session(Workout.B, id = 2L)
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.savedWorkout = later

        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.hasSaveError)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        assertEquals(listOf(original.id), repository.finalizedIds)
        assertSame(later, repository.savedWorkout)
        assertEquals(0, repository.saveCount)
    }

    @Test
    fun restoredActiveDestinationRecoversTheOriginalCompletedIdWithoutTouchingALaterWorkout() = runTest(dispatcher) {
        val original = session(Workout.A)
        val later = session(Workout.B, id = 2L)
        val repository = FakeWorkoutRepository(later).apply {
            completed = original.completed()
        }
        val viewModel = ActiveWorkoutViewModel(
            repository = repository,
            preferences = FakeTrainingPreferencesRepository(),
            workoutId = original.id,
        )
            .also { store.put("active-workout", it) }
        dispatcher.scheduler.runCurrent()

        assertEquals(original.id, viewModel.uiState.value.requestedCompletedWorkoutId)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        viewModel.finishWorkout()
        assertEquals(emptyList(), repository.finalizedIds)
        assertSame(later, repository.savedWorkout)
    }

    @Test
    fun missingOrLoadingWorkoutsCannotBeFinishedAndLoadFailureCanRetry() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(null)
        val viewModel = createViewModel(repository)
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()
        viewModel.finishWorkout()
        assertFalse(viewModel.uiState.value.canFinish)
        assertEquals(emptyList(), repository.finalizedIds)

        repository.readError = IllegalStateException("Load failed")
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasLoadError)
        repository.readError = null
        repository.savedWorkout = session(Workout.A)
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.canFinish)
        assertFalse(viewModel.uiState.value.hasLoadError)
    }

    @Test
    fun clearingTheOwnerCancelsSavingWithoutReportingASaveFailure() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.saveGate = CompletableDeferred()
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        store.clear()
        dispatcher.scheduler.runCurrent()

        assertTrue(repository.saveCancelled)
        assertFalse(viewModel.uiState.value.hasSaveError)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        assertEquals(0, repository.saveCount)
    }

    @Test
    fun completingASetPublishesSavedProgressAndRestOnlyAfterTheSaveReturns() = runTest(dispatcher) {
        val original = session(Workout.A)
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.setSaveGate = CompletableDeferred()

        viewModel.completeNextSet()
        viewModel.completeNextSet()
        viewModel.completeSet(0, 0)
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.isCompletingSet)
        assertFalse(viewModel.uiState.value.canFinish)
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertFalse(viewModel.uiState.value.restTimer.isVisible)
        assertEquals(listOf(Triple(original.id, 0, 0)), repository.completedSetRequests)
        assertTrue(repository.finalizedIds.isEmpty())
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)

        repository.setSaveGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()

        val saved = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
        assertTrue(saved.exercises[0].setStates[0].isCompleted)
        assertFalse(saved.exercises[0].setStates[1].isCompleted)
        assertEquals(RestTimer(181_000), saved.restTimer)
        assertEquals("03:00", viewModel.uiState.value.restTimer.countdown)
        assertEquals(0, viewModel.uiState.value.selectedExercisePosition)
        assertTrue(viewModel.uiState.value.canFinish)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)

        repository.now += 15_000
        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertEquals(1, repository.completedSetRequests.size)
        assertEquals(saved.restTimer, viewModel.uiState.value.unfinishedWorkout?.restTimer)
    }

    @Test
    fun setTapCyclesAndExerciseSelectionNeverRequestCompletionNavigation() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.B))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()

        // Deadlift's single set advances selection immediately; reductions and reset stay in Active.
        repeat(7) {
            viewModel.toggleSet(2, 0)
            dispatcher.scheduler.runCurrent()
            assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
            assertNull(viewModel.uiState.value.exerciseEdit)
            assertEquals(Workout.B, viewModel.uiState.value.unfinishedWorkout?.workout)
            assertTrue(repository.finalizedIds.isEmpty())
        }

        viewModel.selectExercise(0)
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        assertTrue(repository.finalizedIds.isEmpty())
    }

    @Test
    fun completingASetUsesTheCurrentSavedRestDuration() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val preferences = FakeTrainingPreferencesRepository(TrainingPreferences(restDurationSeconds = 45))
        val viewModel = createViewModel(repository, preferences)
        dispatcher.scheduler.runCurrent()

        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()

        assertEquals(RestTimer(46_000), viewModel.uiState.value.unfinishedWorkout?.restTimer)
        preferences.value = TrainingPreferences(restDurationSeconds = 91)
        viewModel.completeSet(0, 1)
        dispatcher.scheduler.runCurrent()

        assertEquals(RestTimer(92_000), viewModel.uiState.value.unfinishedWorkout?.restTimer)
    }

    @Test
    fun restDurationReadFailureLeavesSetAndExistingRestUnchanged() = runTest(dispatcher) {
        val original = session(Workout.B).copy(restTimer = RestTimer(91_000))
        val repository = FakeWorkoutRepository(original)
        val preferences = FakeTrainingPreferencesRepository().apply {
            readError = IllegalStateException("Preferences unavailable")
        }
        val viewModel = createViewModel(repository, preferences)
        dispatcher.scheduler.runCurrent()

        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertTrue(repository.completedSetRequests.isEmpty())
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertEquals("01:30", viewModel.uiState.value.restTimer.countdown)
    }

    @Test
    fun setSaveFailureLeavesBothProgressAndExistingDeadlineAvailableForRetry() = runTest(dispatcher) {
        val original = session(Workout.B).copy(restTimer = RestTimer(91_000))
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.setSaveError = IllegalStateException("Disk unavailable")

        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertEquals("01:30", viewModel.uiState.value.restTimer.countdown)
        assertTrue(viewModel.uiState.value.canCompleteSet)

        repository.setSaveError = null
        repository.now = 31_000
        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.hasSetSaveError)
        assertEquals(RestTimer(211_000), viewModel.uiState.value.unfinishedWorkout?.restTimer)
        assertEquals("03:00", viewModel.uiState.value.restTimer.countdown)
    }

    @Test
    fun retryAfterALostSetAcknowledgementRecoversWithoutReplacingRest() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.afterSetSaveError = IllegalStateException("Acknowledgement lost")

        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertFalse(viewModel.uiState.value.restTimer.isVisible)
        val deadline = repository.savedWorkout?.restTimer

        repository.afterSetSaveError = null
        repository.now += 20_000
        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.hasSetSaveError)
        assertEquals(deadline, viewModel.uiState.value.unfinishedWorkout?.restTimer)
        assertEquals("02:40", viewModel.uiState.value.restTimer.countdown)
    }

    @Test
    fun resumeAndRecreationRecoverRunningExpiredAndClockAdjustedRest() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.B).copy(restTimer = RestTimer(181_000)))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.onResume()
        dispatcher.scheduler.runCurrent()

        repository.now = 61_000
        dispatcher.scheduler.advanceTimeBy(1_000)
        dispatcher.scheduler.runCurrent()
        assertEquals("02:00", viewModel.uiState.value.restTimer.countdown)

        viewModel.onPause()
        repository.now = 181_000
        dispatcher.scheduler.advanceTimeBy(10_000)
        dispatcher.scheduler.runCurrent()
        assertEquals("02:00", viewModel.uiState.value.restTimer.countdown)
        viewModel.onResume()
        dispatcher.scheduler.runCurrent()
        assertEquals("00:00", viewModel.uiState.value.restTimer.countdown)
        assertTrue(viewModel.uiState.value.restTimer.isExpired)
        assertTrue(viewModel.uiState.value.canCompleteSet)

        repository.now = 161_000
        dispatcher.scheduler.advanceTimeBy(1_000)
        dispatcher.scheduler.runCurrent()
        assertEquals("00:20", viewModel.uiState.value.restTimer.countdown)
        assertFalse(viewModel.uiState.value.restTimer.isExpired)
        viewModel.onPause()
        store.clear()

        repository.now = 300_000
        val recreated = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        assertTrue(recreated.uiState.value.restTimer.isExpired)
        assertEquals(RestTimer(181_000), recreated.uiState.value.unfinishedWorkout?.restTimer)
        assertTrue(recreated.uiState.value.canFinish)
    }

    @Test
    fun completedExerciseAdvancesAndDeadliftUsesItsSingleSavedSet() = runTest(dispatcher) {
        val original = session(Workout.B).let { workout ->
            workout.copy(exercises = workout.exercises.mapIndexed { position, exercise ->
                if (position < 2) exercise.copy(setStates = exercise.setStates.map { it.copy(isCompleted = true) })
                else exercise
            })
        }
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        assertEquals(2, viewModel.uiState.value.selectedExercisePosition)
        assertEquals(1, original.exercises[2].setStates.size)

        viewModel.completeNextSet()
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(Triple(original.id, 2, 0)), repository.completedSetRequests)
        assertTrue(requireNotNull(viewModel.uiState.value.unfinishedWorkout).exercises.all { exercise ->
            exercise.setStates.all { it.isCompleted }
        })
        viewModel.completeNextSet()
        assertEquals(1, repository.completedSetRequests.size)
        assertTrue(viewModel.uiState.value.canFinish)
    }

    @Test
    fun theLastSetSelectsTheNextIncompleteExerciseAndRowsCanSelectSavedExercises() = runTest(dispatcher) {
        val original = session(Workout.A).let { workout ->
            workout.copy(exercises = workout.exercises.mapIndexed { position, exercise ->
                if (position == 0) exercise.copy(setStates = exercise.setStates.map { it.copy(isCompleted = it.position < 4) })
                else exercise
            })
        }
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.completeNextSet()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, viewModel.uiState.value.selectedExercisePosition)
        viewModel.selectExercise(2)
        assertEquals(2, viewModel.uiState.value.selectedExercisePosition)
        viewModel.selectExercise(-1)
        viewModel.selectExercise(3)
        assertEquals(2, viewModel.uiState.value.selectedExercisePosition)
    }

    @Test
    fun aStaleSessionOrInvalidSetCannotChangeALaterWorkoutOrItsRest() = runTest(dispatcher) {
        val original = session(Workout.A)
        val later = session(Workout.B, id = 2).copy(restTimer = RestTimer(31_000))
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.completeSet(-1, 0)
        viewModel.completeSet(0, 99)
        assertTrue(repository.completedSetRequests.isEmpty())
        repository.savedWorkout = later

        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertSame(later, repository.savedWorkout)
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertFalse(viewModel.uiState.value.restTimer.isVisible)
    }

    @Test
    fun finishingKeepsDisplayedRestThroughVerificationAndDeparture() = runTest(dispatcher) {
        val original = session(Workout.A).copy(restTimer = RestTimer(181_000))
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.saveError = IllegalStateException("Save failed")

        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(original.restTimer, viewModel.uiState.value.unfinishedWorkout?.restTimer)
        assertTrue(viewModel.uiState.value.restTimer.isVisible)

        repository.saveError = null
        repository.completedReadGate = CompletableDeferred()
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.isSaving)
        assertTrue(viewModel.uiState.value.restTimer.isVisible)
        assertEquals(original.restTimer, viewModel.uiState.value.unfinishedWorkout?.restTimer)
        assertNull(repository.savedWorkout)
        assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)

        repository.completedReadGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertEquals(original.id, viewModel.uiState.value.requestedCompletedWorkoutId)
        viewModel.onCompletionRequestHandled()
        viewModel.onResume()
        assertTrue(viewModel.uiState.value.restTimer.isVisible)
        assertEquals(original.restTimer, viewModel.uiState.value.unfinishedWorkout?.restTimer)
        assertFalse(viewModel.uiState.value.canCompleteSet)
    }

    @Test
    fun failedVerificationAfterAConfirmedSaveClearsRestOnTheScreenThatStaysOpen() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A).copy(restTimer = RestTimer(181_000)))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        repository.completedReadError = IllegalStateException("Read failed after commit")
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.hasSaveError)
        assertFalse(viewModel.uiState.value.isNavigating)
        assertFalse(viewModel.uiState.value.restTimer.isVisible)
        assertNull(viewModel.uiState.value.unfinishedWorkout?.restTimer)
        assertTrue(viewModel.uiState.value.canFinish)
        repository.completedReadError = null
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, repository.saveCount)
        assertEquals(1L, viewModel.uiState.value.requestedCompletedWorkoutId)
    }

    @Test
    fun clearingTheOwnerCancelsSetSavingAndCountdownWork() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A).copy(restTimer = RestTimer(181_000)))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.onResume()
        dispatcher.scheduler.runCurrent()
        repository.setSaveGate = CompletableDeferred()
        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()

        store.clear()
        dispatcher.scheduler.runCurrent()
        assertTrue(repository.setSaveCancelled)
        assertFalse(viewModel.uiState.value.hasSetSaveError)
        val lastCountdown = viewModel.uiState.value.restTimer
        repository.now += 100_000
        dispatcher.scheduler.advanceTimeBy(10_000)
        dispatcher.scheduler.runCurrent()
        assertEquals(lastCountdown, viewModel.uiState.value.restTimer)
        assertFalse(requireNotNull(repository.savedWorkout).exercises[0].setStates[0].isCompleted)
    }

    @Test
    fun tappingACompletedSetUndoesOnlyThatSetAndRecompletionStartsFreshRest() = runTest(dispatcher) {
        for (workout in Workout.entries) {
            val repository = FakeWorkoutRepository(session(workout).withTargetReps(2, 1))
            val preferences = FakeTrainingPreferencesRepository()
            val viewModel = createViewModel(repository, preferences)
            dispatcher.scheduler.runCurrent()
            viewModel.toggleSet(2, 0)
            dispatcher.scheduler.runCurrent()
            val completed = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
            assertTrue(completed.exercises[2].setStates[0].isCompleted)

            preferences.readError = IllegalStateException("Undo needs no duration preference")
            repository.now += 20_000
            viewModel.toggleSet(2, 0)
            dispatcher.scheduler.runCurrent()
            val undone = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
            assertFalse(undone.exercises[2].setStates[0].isCompleted)
            assertEquals(completed.restTimer, undone.restTimer)
            assertEquals("02:40", viewModel.uiState.value.restTimer.countdown)
            assertEquals(completed.exercises.take(2), undone.exercises.take(2))
            assertEquals(completed.exercises[2].setStates.drop(1), undone.exercises[2].setStates.drop(1))
            assertEquals(2, viewModel.uiState.value.selectedExercisePosition)
            assertFalse(viewModel.uiState.value.hasSetSaveError)

            preferences.readError = null
            viewModel.toggleSet(2, 0)
            dispatcher.scheduler.runCurrent()
            assertTrue(requireNotNull(viewModel.uiState.value.unfinishedWorkout).exercises[2].setStates[0].isCompleted)
            assertEquals(RestTimer(201_000), viewModel.uiState.value.unfinishedWorkout?.restTimer)
        }
    }

    @Test
    fun undoPreservesExistingRestAndRecompletionUsesTheExerciseOverride() = runTest(dispatcher) {
        for (restOverride in listOf(0L, 150_000L)) {
            val workout = session(Workout.A).copy(
                restTimer = RestTimer(181_000L),
                exercises = session(Workout.A).exercises.mapIndexed { index, exercise ->
                    if (index != 0) exercise else exercise.copy(
                        restDurationMillis = restOverride,
                        setStates = exercise.setStates.map {
                            if (it.position == 0) it.copy(isCompleted = true, completedReps = 1) else it
                        },
                    )
                },
            )
            val repository = FakeWorkoutRepository(workout)
            val preferences = FakeTrainingPreferencesRepository().apply {
                readError = IllegalStateException("Exercise overrides need no preference read")
            }
            val viewModel = createViewModel(repository, preferences)
            dispatcher.scheduler.runCurrent()

            repository.now += 20_000L
            viewModel.toggleSet(0, 0)
            dispatcher.scheduler.runCurrent()
            val undone = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
            assertFalse(undone.exercises[0].setStates[0].isCompleted)
            assertEquals(workout.restTimer, undone.restTimer)
            assertFalse(viewModel.uiState.value.hasSetSaveError)

            viewModel.toggleSet(0, 0)
            dispatcher.scheduler.runCurrent()
            val recompleted = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
            assertTrue(recompleted.exercises[0].setStates[0].isCompleted)
            assertEquals(restOverride.takeIf { it > 0 }?.let { RestTimer(repository.now + it) }, recompleted.restTimer)
            assertFalse(viewModel.uiState.value.hasSetSaveError)
        }
    }

    @Test
    fun undoFailurePreservesProgressAndRestAndCanRetry() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A).withTargetReps(0, 1))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        val completed = viewModel.uiState.value.unfinishedWorkout
        repository.setSaveError = IllegalStateException("Disk unavailable")
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertSame(completed, viewModel.uiState.value.unfinishedWorkout)
        assertTrue(viewModel.uiState.value.canCompleteSet)

        repository.setSaveError = null
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.hasSetSaveError)
        assertFalse(requireNotNull(viewModel.uiState.value.unfinishedWorkout).exercises[0].setStates[0].isCompleted)
        assertEquals(completed?.restTimer, viewModel.uiState.value.unfinishedWorkout?.restTimer)
    }

    @Test
    fun retryAfterLostUndoAcknowledgementDoesNotRecompleteTheSet() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.B).withTargetReps(2, 1))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.toggleSet(2, 0)
        dispatcher.scheduler.runCurrent()
        val timer = repository.savedWorkout?.restTimer
        repository.afterSetSaveError = IllegalStateException("Acknowledgement lost")
        viewModel.toggleSet(2, 0)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertTrue(requireNotNull(viewModel.uiState.value.unfinishedWorkout).exercises[2].setStates[0].isCompleted)
        assertFalse(requireNotNull(repository.savedWorkout).exercises[2].setStates[0].isCompleted)

        repository.afterSetSaveError = null
        viewModel.toggleSet(2, 0)
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.hasSetSaveError)
        assertFalse(requireNotNull(viewModel.uiState.value.unfinishedWorkout).exercises[2].setStates[0].isCompleted)
        assertEquals(timer, viewModel.uiState.value.unfinishedWorkout?.restTimer)
        assertEquals(1, repository.completedSetRequests.size)
        assertEquals(2, repository.undoneSetRequests.size)
    }

    @Test
    fun undoGuardsOverlappingActionsAndPublishesOnlySavedProgress() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A).withTargetReps(0, 1))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        val completed = viewModel.uiState.value.unfinishedWorkout
        viewModel.toggleSet(-1, 0)
        viewModel.toggleSet(0, 5)
        assertTrue(repository.undoneSetRequests.isEmpty())

        repository.setSaveGate = CompletableDeferred()
        viewModel.toggleSet(0, 0)
        viewModel.toggleSet(0, 0)
        viewModel.toggleSet(1, 0)
        viewModel.finishWorkout()
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.isCompletingSet)
        assertFalse(viewModel.uiState.value.canFinish)
        assertSame(completed, viewModel.uiState.value.unfinishedWorkout)
        assertEquals(1, repository.undoneSetRequests.size)
        assertEquals(1, repository.completedSetRequests.size)
        assertTrue(repository.finalizedIds.isEmpty())
        assertEquals(1, repository.readCount)

        repository.setSaveGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.isCompletingSet)
        assertTrue(viewModel.uiState.value.canFinish)
        assertFalse(requireNotNull(viewModel.uiState.value.unfinishedWorkout).exercises[0].setStates[0].isCompleted)
    }

    @Test
    fun undoNeverModifiesALaterActiveSession() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A, id = 42L).withTargetReps(0, 1))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        val original = viewModel.uiState.value.unfinishedWorkout
        val later = session(Workout.B, id = 43L)
        repository.savedWorkout = later
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertSame(later, repository.savedWorkout)
        assertEquals(listOf(Triple(42L, 0, 0)), repository.undoneSetRequests)
    }

    @Test
    fun tapsRecordTheFullRepCycleAndOnlyInitialCompletionStartsRest() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val preferences = FakeTrainingPreferencesRepository()
        val viewModel = createViewModel(repository, preferences)
        dispatcher.scheduler.runCurrent()
        val original = requireNotNull(repository.savedWorkout)
        for (expected in listOf(5, 4, 3, 2, 1, null)) {
            viewModel.toggleSet(0, 0)
            dispatcher.scheduler.runCurrent()
            val saved = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
            val set = saved.exercises[0].setStates[0]
            assertEquals(expected, set.completedReps)
            assertEquals(expected != null, set.isCompleted)
            assertEquals(RestTimer(181_000), saved.restTimer)
            assertEquals(original.exercises.drop(1), saved.exercises.drop(1))
            assertFalse(viewModel.uiState.value.hasSetSaveError)
            preferences.readError = IllegalStateException("Only initial completion reads preferences")
            repository.now += 1_000L
        }
        assertEquals(1, repository.completedSetRequests.size)
        assertEquals(listOf(4, 3, 2, 1), repository.recordedRepRequests.map { it.second })
        assertEquals(1, repository.undoneSetRequests.size)
        preferences.readError = null
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertEquals(5, viewModel.uiState.value.unfinishedWorkout?.exercises?.get(0)?.setStates?.get(0)?.completedReps)
        assertEquals(RestTimer(repository.now + 180_000), repository.savedWorkout?.restTimer)
    }

    @Test
    fun customTargetRepsAreUsedAndPartialSetsRemainCompletedAfterRecreation() = runTest(dispatcher) {
        for (target in listOf(1, 8)) {
            val repository = FakeWorkoutRepository(session(Workout.B).withTargetReps(2, target))
            val viewModel = createViewModel(repository)
            dispatcher.scheduler.runCurrent()
            viewModel.toggleSet(2, 0)
            dispatcher.scheduler.runCurrent()
            assertEquals(target, repository.savedWorkout?.exercises?.get(2)?.setStates?.get(0)?.completedReps)
            if (target > 1) {
                viewModel.toggleSet(2, 0)
                dispatcher.scheduler.runCurrent()
                val recreated = createViewModel(repository)
                dispatcher.scheduler.runCurrent()
                val set = requireNotNull(recreated.uiState.value.unfinishedWorkout).exercises[2].setStates[0]
                assertTrue(set.isCompleted)
                assertEquals(target - 1, set.completedReps)
                recreated.finishWorkout()
                dispatcher.scheduler.runCurrent()
                assertEquals(1, repository.completed?.completedSets)
                assertEquals(target - 1, repository.completed?.exercises?.get(2)?.setStates?.get(0)?.completedReps)
            }
        }
    }

    @Test
    fun retryAfterLostRepAcknowledgementDoesNotDecrementTwiceOrRestartRest() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        val timer = repository.savedWorkout?.restTimer
        repository.afterSetSaveError = IllegalStateException("Acknowledgement lost")
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertEquals(5, viewModel.uiState.value.unfinishedWorkout?.exercises?.get(0)?.setStates?.get(0)?.completedReps)
        assertEquals(4, repository.savedWorkout?.exercises?.get(0)?.setStates?.get(0)?.completedReps)
        repository.afterSetSaveError = null
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(4, 4), repository.recordedRepRequests.map { it.second })
        assertEquals(4, viewModel.uiState.value.unfinishedWorkout?.exercises?.get(0)?.setStates?.get(0)?.completedReps)
        assertEquals(timer, repository.savedWorkout?.restTimer)
        assertFalse(viewModel.uiState.value.hasSetSaveError)
    }

    @Test
    fun repSavingGuardsOverlappingTapsAndFailuresPreserveDisplayedProgress() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        val completed = viewModel.uiState.value.unfinishedWorkout
        repository.setSaveGate = CompletableDeferred()
        repository.setSaveError = IllegalStateException("Disk unavailable")
        viewModel.toggleSet(0, 0)
        viewModel.toggleSet(0, 0)
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, repository.recordedRepRequests.size)
        assertSame(completed, viewModel.uiState.value.unfinishedWorkout)
        repository.setSaveGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasSetSaveError)
        assertSame(completed, viewModel.uiState.value.unfinishedWorkout)
        repository.setSaveError = null
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertEquals(4, viewModel.uiState.value.unfinishedWorkout?.exercises?.get(0)?.setStates?.get(0)?.completedReps)
        assertFalse(viewModel.uiState.value.hasSetSaveError)
    }

    @Test
    fun switchesBothProgramsWithoutNavigatingOrChangingSessionIdentity() = runTest(dispatcher) {
        val original = session(Workout.A).copy(startedAtEpochMillis = 123L)
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()

        for (target in listOf(Workout.B, Workout.A)) {
            assertTrue(viewModel.uiState.value.canSwitchWorkout)
            viewModel.switchWorkout()
            assertTrue(viewModel.uiState.value.isSwitchingWorkout)
            assertFalse(viewModel.uiState.value.canCompleteSet)
            assertFalse(viewModel.uiState.value.canFinish)
            dispatcher.scheduler.runCurrent()
            val saved = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
            assertEquals(target, saved.workout)
            assertEquals(target.exercises, saved.exercises.map { it.exercise })
            assertEquals(original.id, saved.id)
            assertEquals(original.startedAtEpochMillis, saved.startedAtEpochMillis)
            assertEquals(if (target == Workout.B) 11 else 15, saved.exercises.sumOf { it.sets })
            assertFalse(viewModel.uiState.value.isSwitchingWorkout)
            assertFalse(viewModel.uiState.value.hasSwitchError)
            assertNull(viewModel.uiState.value.requestedCompletedWorkoutId)
        }
        assertEquals(listOf(1L to Workout.B, 1L to Workout.A), repository.switchRequests)
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.A, viewModel.uiState.value.unfinishedWorkout?.workout)
        assertTrue(repository.finalizedIds.isEmpty())
    }

    @Test
    fun switchingBlocksDuplicatesSetWritesEditsAndFinishing() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A)).apply { switchGate = CompletableDeferred() }
        val viewModel = createViewModel(repository)
        viewModel.switchWorkout() // Constructor load is still pending.
        assertTrue(repository.switchRequests.isEmpty())
        dispatcher.scheduler.runCurrent()
        viewModel.switchWorkout()
        viewModel.switchWorkout()
        viewModel.toggleSet(0, 0)
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        viewModel.finishWorkout()
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(1L to Workout.B), repository.switchRequests)
        assertTrue(repository.completedSetRequests.isEmpty())
        assertTrue(repository.finalizedIds.isEmpty())
        assertNull(viewModel.uiState.value.exerciseEdit)
        repository.switchGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.canCompleteSet)
    }

    @Test
    fun switchRemainsAvailableWithLoggedSetsAndRestAndResetsEveryExercise() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        dispatcher.scheduler.runCurrent()
        viewModel.switchWorkout()
        assertFalse(viewModel.uiState.value.canSwitchWorkout)
        viewModel.dismissExerciseEdit()
        viewModel.toggleSet(0, 0)
        dispatcher.scheduler.runCurrent()
        viewModel.toggleSet(0, 0) // A partial-rep set must also be reset.
        dispatcher.scheduler.runCurrent()
        viewModel.toggleSet(1, 2)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.restTimer.isVisible)
        assertTrue(viewModel.uiState.value.canSwitchWorkout)
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        val switched = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
        assertEquals(Workout.B, switched.workout)
        assertTrue(switched.exercises.all { exercise ->
            exercise.setStates.all { !it.isCompleted && it.completedReps == null }
        })
        assertNull(switched.restTimer)
        assertFalse(viewModel.uiState.value.restTimer.isVisible)
        assertEquals(0, viewModel.uiState.value.selectedExercisePosition)
        assertTrue(viewModel.uiState.value.canSwitchWorkout)
        assertEquals(listOf(1L to Workout.B), repository.switchRequests)
    }

    @Test
    fun failedSwitchPreservesTheDisplayedWorkoutAndRetriesTheSameTarget() = runTest(dispatcher) {
        val original = session(Workout.A).let { workout ->
            workout.copy(restTimer = RestTimer(181_000), exercises = workout.exercises.mapIndexed { index, exercise ->
                if (index != 0) exercise else exercise.copy(setStates = exercise.setStates.map { set ->
                    if (set.position != 0) set else set.copy(isCompleted = true, completedReps = 3)
                })
            })
        }
        val repository = FakeWorkoutRepository(original).apply { switchError = IllegalStateException("Unavailable") }
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertTrue(viewModel.uiState.value.hasSwitchError)
        assertTrue(viewModel.uiState.value.canSwitchWorkout)
        assertFalse(viewModel.uiState.value.canCompleteSet)
        assertFalse(viewModel.uiState.value.canFinish)
        repository.switchError = null
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.unfinishedWorkout?.workout)
        assertFalse(viewModel.uiState.value.hasSwitchError)
        assertEquals(listOf(1L to Workout.B, 1L to Workout.B), repository.switchRequests)
    }

    @Test
    fun switchIsAvailableAfterAllSetsAreLoggedAndRestHasExpiredInEitherProgram() = runTest(dispatcher) {
        for (program in Workout.entries) {
            val original = session(program).let { workout ->
                workout.copy(restTimer = RestTimer(500), exercises = workout.exercises.map { exercise ->
                    exercise.copy(setStates = exercise.setStates.map { it.copy(isCompleted = true, completedReps = exercise.reps) })
                })
            }
            val repository = FakeWorkoutRepository(original)
            val viewModel = createViewModel(repository)
            dispatcher.scheduler.runCurrent()
            assertTrue(viewModel.uiState.value.restTimer.isExpired)
            assertTrue(viewModel.uiState.value.canSwitchWorkout)
            viewModel.switchWorkout()
            dispatcher.scheduler.runCurrent()
            val switched = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
            assertEquals(program.nextWorkout(), switched.workout)
            assertTrue(switched.exercises.all { exercise ->
                exercise.setStates.all { !it.isCompleted && it.completedReps == null }
            })
            assertNull(switched.restTimer)
            assertFalse(viewModel.uiState.value.restTimer.isVisible)
        }
    }

    @Test
    fun lostSwitchAcknowledgementRetriesWithoutSwitchingBack() = runTest(dispatcher) {
        val original = session(Workout.A)
        val repository = FakeWorkoutRepository(original).apply { afterSwitchError = IllegalStateException("Lost reply") }
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertEquals(Workout.B, repository.savedWorkout?.workout)
        viewModel.toggleSet(1, 0)
        viewModel.finishWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(repository.completedSetRequests.isEmpty())
        assertTrue(repository.finalizedIds.isEmpty())
        repository.afterSwitchError = null
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.unfinishedWorkout?.workout)
        assertFalse(viewModel.uiState.value.hasSwitchError)
    }

    @Test
    fun staleSwitchCannotReplaceTheScreenWithANewerSession() = runTest(dispatcher) {
        val original = session(Workout.A)
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        val later = session(Workout.B, id = 2L)
        repository.savedWorkout = later
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasSwitchError)
        assertSame(original, viewModel.uiState.value.unfinishedWorkout)
        assertSame(later, repository.savedWorkout)
    }

    @Test
    fun ownerCleanupCancelsTheSwitchWithoutReportingASaveError() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A)).apply { switchGate = CompletableDeferred() }
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        store.clear()
        dispatcher.scheduler.runCurrent()
        assertTrue(repository.switchCancelled)
        assertFalse(viewModel.uiState.value.isSwitchingWorkout)
        assertFalse(viewModel.uiState.value.hasSwitchError)
        assertEquals(Workout.A, repository.savedWorkout?.workout)
    }

    @Test
    fun activeWorkoutObservesUnitsAndKeepsThemThroughReloadWithoutRestartingTheSubscription() = runTest(dispatcher) {
        val preferences = FakeTrainingPreferencesRepository()
        val viewModel = createViewModel(FakeWorkoutRepository(session(Workout.A)), preferences)
        dispatcher.scheduler.runCurrent()
        preferences.setWeightUnit(WeightUnit.LB)
        dispatcher.scheduler.runCurrent()
        viewModel.loadWorkout()
        viewModel.retryPreferences()
        dispatcher.scheduler.runCurrent()
        assertEquals(WeightUnit.LB, viewModel.uiState.value.weightUnit)
        assertEquals(1, preferences.observations)
        store.clear()
        dispatcher.scheduler.runCurrent()
        assertEquals(0, preferences.values.subscriptionCount.value)
    }

    @Test
    fun activePreferenceErrorsRetryWithoutLosingTheIdentifiedWorkoutOrEditor() = runTest(dispatcher) {
        val preferences = FakeTrainingPreferencesRepository().apply { loadError = IllegalStateException("unavailable") }
        val viewModel = createViewModel(FakeWorkoutRepository(session(Workout.A)), preferences)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasPreferencesError)
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        dispatcher.scheduler.runCurrent()
        val editor = viewModel.uiState.value.exerciseEdit
        assertTrue(editor != null)

        preferences.loadError = null
        preferences.setWeightUnit(WeightUnit.LB)
        viewModel.retryPreferences()
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.hasPreferencesError)
        assertEquals(WeightUnit.LB, viewModel.uiState.value.weightUnit)
        assertEquals(editor, viewModel.uiState.value.exerciseEdit)
        assertEquals(1L, viewModel.uiState.value.unfinishedWorkout?.id)
    }

    private fun createViewModel(
        repository: FakeWorkoutRepository,
        preferences: FakeTrainingPreferencesRepository = FakeTrainingPreferencesRepository(),
    ): ActiveWorkoutViewModel = ActiveWorkoutViewModel(
        repository = repository,
        preferences = preferences,
        restTimerRules = RestTimerRules { repository.now },
    )
            .also { store.put("active-workout", it) }


    @Test
    fun editCancelAndCustomRestCancelNeverPersistDrafts() = runTest(dispatcher) {
        val original = session(Workout.A)
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.openExerciseEdit(0, WeightUnit.LB)
        dispatcher.scheduler.runCurrent()
        viewModel.adjustWeight(1)
        viewModel.openCustomRest()
        viewModel.editCustomRest(150)
        viewModel.dismissExerciseEdit()
        assertEquals(180_000L, viewModel.uiState.value.exerciseEdit?.effectiveRestDurationMillis)
        viewModel.dismissExerciseEdit()
        assertNull(viewModel.uiState.value.exerciseEdit)
        assertEquals(original, repository.savedWorkout)
        assertEquals(0, repository.editCount)
    }

    @Test
    fun editSaveIsAtomicGuardsOtherActionsAndPreservesLbPrecisionAndRunningRest() = runTest(dispatcher) {
        val original = session(Workout.A).let { session ->
            session.copy(restTimer = RestTimer(123_000), exercises = session.exercises.mapIndexed { index, exercise ->
                if (index == 0) exercise.copy(customName = "Front Squat") else exercise
            })
        }
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.openExerciseEdit(0, WeightUnit.LB)
        dispatcher.scheduler.runCurrent()
        viewModel.adjustSets(1)
        viewModel.adjustReps(-1)
        viewModel.openCustomRest()
        viewModel.editCustomRest(150)
        viewModel.applyCustomRest()
        repository.editGate = CompletableDeferred()
        viewModel.saveExerciseEdit()
        viewModel.saveExerciseEdit()
        viewModel.completeSet(0, 0)
        viewModel.finishWorkout()
        viewModel.dismissExerciseEdit()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.exerciseEdit?.isSaving == true)
        assertEquals(original, viewModel.uiState.value.unfinishedWorkout)
        assertTrue(repository.completedSetRequests.isEmpty())
        assertTrue(repository.finalizedIds.isEmpty())
        repository.editGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        val saved = requireNotNull(viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.exerciseEdit)
        assertEquals(1, repository.editCount)
        assertEquals("Front Squat", saved.exercises[0].customName)
        assertEquals(20.0, saved.exercises[0].weightKg)
        assertEquals(6, saved.exercises[0].sets)
        assertEquals(4, saved.exercises[0].reps)
        assertEquals(150_000L, saved.exercises[0].restDurationMillis)
        assertEquals(original.restTimer, saved.restTimer)
    }

    @Test
    fun setCountCanBeIncreasedAndReducedBeforeAndAfterSaving() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        dispatcher.scheduler.runCurrent()
        repeat(5) { viewModel.adjustSets(1) }
        assertEquals(10, viewModel.uiState.value.exerciseEdit?.sets)
        repeat(5) { viewModel.adjustSets(-1) }
        assertEquals(5, viewModel.uiState.value.exerciseEdit?.sets)
        repeat(5) { viewModel.adjustSets(1) }
        viewModel.saveExerciseEdit()
        dispatcher.scheduler.runCurrent()
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        dispatcher.scheduler.runCurrent()
        assertEquals(10, viewModel.uiState.value.exerciseEdit?.sets)
        repeat(5) { viewModel.adjustSets(-1) }
        viewModel.saveExerciseEdit()
        dispatcher.scheduler.runCurrent()
        assertEquals(5, repository.savedWorkout?.exercises?.get(0)?.sets)
        assertEquals(5, repository.savedWorkout?.exercises?.get(0)?.setStates?.size)
    }

    @Test
    fun editFailurePreservesDraftAndRetryCanRemoveCompletedTrailingSets() = runTest(dispatcher) {
        val original = session(Workout.A).let { workout -> workout.copy(exercises = workout.exercises.mapIndexed { index, exercise ->
            if (index != 0) exercise else exercise.copy(setStates = exercise.setStates.map { it.copy(isCompleted = it.position == 3) })
        }) }
        val repository = FakeWorkoutRepository(original)
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        dispatcher.scheduler.runCurrent()
        repeat(10) { viewModel.adjustSets(-1) }
        assertEquals(1, viewModel.uiState.value.exerciseEdit?.sets)
        repository.editError = IllegalStateException("Write failed")
        viewModel.saveExerciseEdit()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.exerciseEdit?.hasSaveError == true)
        assertEquals(1, viewModel.uiState.value.exerciseEdit?.sets)
        assertEquals(original, viewModel.uiState.value.unfinishedWorkout)
        repository.editError = null
        viewModel.saveExerciseEdit()
        dispatcher.scheduler.runCurrent()
        assertNull(viewModel.uiState.value.exerciseEdit)
        assertEquals(1, repository.savedWorkout!!.exercises[0].sets)
        assertEquals(1, repository.savedWorkout!!.exercises[0].setStates.size)
        assertFalse(repository.savedWorkout!!.exercises[0].setStates[0].isCompleted)
        assertEquals(original.exercises.drop(1), repository.savedWorkout!!.exercises.drop(1))
    }

    @Test
    fun offAndCustomRestOverridesBypassPreferenceReadAndApplyOnlyToNextSet() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val preferences = FakeTrainingPreferencesRepository()
        val viewModel = createViewModel(repository, preferences = preferences)
        dispatcher.scheduler.runCurrent()
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        dispatcher.scheduler.runCurrent()
        viewModel.selectRest(0)
        viewModel.saveExerciseEdit()
        dispatcher.scheduler.runCurrent()
        preferences.readError = IllegalStateException("Unavailable")
        viewModel.completeSet(0, 0)
        dispatcher.scheduler.runCurrent()
        assertTrue(repository.savedWorkout!!.exercises[0].setStates[0].isCompleted)
        assertNull(repository.savedWorkout!!.restTimer)
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        dispatcher.scheduler.runCurrent()
        viewModel.openCustomRest()
        viewModel.editCustomRest(150)
        viewModel.applyCustomRest()
        viewModel.saveExerciseEdit()
        dispatcher.scheduler.runCurrent()
        viewModel.completeSet(0, 1)
        dispatcher.scheduler.runCurrent()
        assertEquals(RestTimer(repository.now + 150_000), repository.savedWorkout!!.restTimer)
    }

    @Test
    fun pauseResumePreservesPrescriptionDraft() = runTest(dispatcher) {
        val repository = FakeWorkoutRepository(session(Workout.A))
        val viewModel = createViewModel(repository)
        dispatcher.scheduler.runCurrent()
        viewModel.openExerciseEdit(0, WeightUnit.KG)
        dispatcher.scheduler.runCurrent()
        viewModel.adjustWeight(1)
        viewModel.adjustSets(1)
        viewModel.onPause()
        viewModel.onResume()
        dispatcher.scheduler.runCurrent()
        assertEquals("Squat", viewModel.uiState.value.exerciseEdit?.exerciseName)
        assertEquals(22.5, viewModel.uiState.value.exerciseEdit?.weightKg)
        assertEquals(6, viewModel.uiState.value.exerciseEdit?.sets)
        assertEquals(0, repository.editCount)
    }

    private class FakeWorkoutRepository(var savedWorkout: UnfinishedWorkout?) : WorkoutRepository {
        override suspend fun getResumablePreviousWorkout(): CompletedWorkout? =
            error("This screen does not reopen completed workouts")

        override suspend fun reopenWorkout(workoutId: Long, completedAtEpochMillis: Long): UnfinishedWorkout? =
            error("This screen does not reopen completed workouts")

        override fun observeWorkoutChanges(): kotlinx.coroutines.flow.Flow<Unit> =
            error("Active Workout does not observe Today refreshes")

        val switchRequests = mutableListOf<Pair<Long, Workout>>()
        var switchGate: CompletableDeferred<Unit>? = null
        var switchError: Exception? = null
        var afterSwitchError: Exception? = null
        var switchCancelled = false

        override suspend fun switchWorkout(workoutId: Long, workout: Workout): UnfinishedWorkout? {
            switchRequests += workoutId to workout
            try {
                switchGate?.await()
            } catch (cancelled: CancellationException) {
                switchCancelled = true
                throw cancelled
            }
            switchError?.let { throw it }
            val active = savedWorkout?.takeIf { it.id == workoutId } ?: return null
            if (active.workout == workout) return active
            val saved = active.copy(workout = workout, restTimer = null, exercises = workout.exercises.map { exercise ->
                active.exercises.firstOrNull { it.exercise == exercise }?.let { shared ->
                    shared.copy(setStates = shared.setStates.map { it.copy(isCompleted = false, completedReps = null) })
                }
                    ?: UnfinishedWorkoutExercise(exercise, exercise.sets, exercise.reps, exercise.startingWeightKg)
            })
            savedWorkout = saved
            afterSwitchError?.let { throw it }
            return saved
        }

        var editCount = 0
        var editGate: CompletableDeferred<Unit>? = null
        var editError: Exception? = null
        var readCount = 0
        var readGate: CompletableDeferred<Unit>? = null
        var readError: Exception? = null
        var completed: CompletedWorkout? = null
        var completedReadGate: CompletableDeferred<Unit>? = null
        var completedReadError: Exception? = null
        var saveGate: CompletableDeferred<Unit>? = null
        var saveError: Exception? = null
        var afterSaveError: Exception? = null
        var saveCount = 0
        var saveCancelled = false
        var now = 1_000L
        var setSaveGate: CompletableDeferred<Unit>? = null
        var setSaveError: Exception? = null
        var afterSetSaveError: Exception? = null
        var setSaveCancelled = false
        val recordedRepRequests = mutableListOf<Pair<Triple<Long, Int, Int>, Int>>()
        val undoneSetRequests = mutableListOf<Triple<Long, Int, Int>>()
        val completedSetRequests = mutableListOf<Triple<Long, Int, Int>>()
        val finalizedIds = mutableListOf<Long>()
        val completedReadIds = mutableListOf<Long>()

        override suspend fun getUnfinishedWorkout(): UnfinishedWorkout? {
            readCount++
            readGate?.await()
            readError?.let { throw it }
            return savedWorkout
        }

        override suspend fun getCompletedWorkout(workoutId: Long): CompletedWorkout? {
            completedReadIds += workoutId
            completedReadGate?.await()
            completedReadError?.let { throw it }
            return completed?.takeIf { it.id == workoutId }
        }

        override suspend fun startWorkout(workout: Workout): UnfinishedWorkout =
            error("Active Workout only loads an existing session")

        override suspend fun getNextWorkout(): Workout =
            error("Active Workout only loads an existing session")

        override suspend fun getNextWorkoutPrescription(workoutOverride: Workout?): WorkoutPrescription =
            error("Active Workout does not select the next program")

        override suspend fun finalizeWorkout(workoutId: Long): Boolean {
            finalizedIds += workoutId
            try {
                saveGate?.await()
            } catch (cancelled: CancellationException) {
                saveCancelled = true
                throw cancelled
            }
            saveError?.let { throw it }
            val active = savedWorkout?.takeIf { it.id == workoutId } ?: return false
            completed = active.completed()
            savedWorkout = null
            saveCount++
            afterSaveError?.let { throw it }
            return true
        }

        override suspend fun setSetCompleted(
            exercisePosition: Int,
            setPosition: Int,
            isCompleted: Boolean,
        ): Boolean = error("Active Workout only loads an existing session")

        var previousCardio: CardioLog? = null
        override suspend fun getLastCardio(): CardioLog? = previousCardio

        override suspend fun setCardio(workoutId: Long, cardio: CardioLog?): Boolean {
            editGate?.await()
            editError?.let { throw it }
            val session = savedWorkout?.takeIf { it.id == workoutId } ?: return false
            savedWorkout = session.copy(cardio = cardio)
            return true
        }

        override suspend fun editExercise(
            workoutId: Long, exercisePosition: Int,
            edit: com.hulkdx.core5x5.feature.workout.domain.ExerciseEdit,
        ): UnfinishedWorkout? {
            editCount++
            editGate?.await()
            editError?.let { throw it }
            val active = savedWorkout?.takeIf { it.id == workoutId } ?: return null
            if (active.exercises.getOrNull(exercisePosition) == null) return null
            val saved = active.copy(exercises = active.exercises.mapIndexed { index, item ->
                if (index != exercisePosition) item else item.copy(weightKg = edit.weightKg,
                    sets = edit.sets, reps = edit.reps, restDurationMillis = edit.restDurationMillis,
                    setStates = List(edit.sets) { position -> item.setStates.getOrNull(position)
                        ?: com.hulkdx.core5x5.feature.workout.domain.UnfinishedWorkoutSet(position) })
            })
            savedWorkout = saved
            return saved
        }

        override suspend fun setCompletedReps(
            workoutId: Long, exercisePosition: Int, setPosition: Int, completedReps: Int,
        ): UnfinishedWorkout? {
            recordedRepRequests += Triple(workoutId, exercisePosition, setPosition) to completedReps
            try {
                setSaveGate?.await()
            } catch (cancelled: CancellationException) {
                setSaveCancelled = true
                throw cancelled
            }
            setSaveError?.let { throw it }
            val active = savedWorkout?.takeIf { it.id == workoutId } ?: return null
            val set = active.exercises.getOrNull(exercisePosition)?.setStates
                ?.firstOrNull { it.position == setPosition } ?: return null
            if (!set.isCompleted) return null
            val saved = active.copy(exercises = active.exercises.mapIndexed { index, exercise ->
                if (index != exercisePosition) exercise else exercise.copy(
                    setStates = exercise.setStates.map {
                        if (it.position == setPosition) it.copy(completedReps = completedReps) else it
                    },
                )
            })
            savedWorkout = saved
            afterSetSaveError?.let { throw it }
            return saved
        }

        override suspend fun undoSetCompletion(
            workoutId: Long,
            exercisePosition: Int,
            setPosition: Int,
        ): UnfinishedWorkout? {
            undoneSetRequests += Triple(workoutId, exercisePosition, setPosition)
            try {
                setSaveGate?.await()
            } catch (cancelled: CancellationException) {
                setSaveCancelled = true
                throw cancelled
            }
            setSaveError?.let { throw it }
            val active = savedWorkout?.takeIf { it.id == workoutId } ?: return null
            val set = active.exercises.getOrNull(exercisePosition)?.setStates
                ?.firstOrNull { it.position == setPosition } ?: return null
            if (!set.isCompleted) return active
            val saved = active.copy(exercises = active.exercises.mapIndexed { index, exercise ->
                if (index != exercisePosition) exercise else exercise.copy(
                    setStates = exercise.setStates.map { if (it.position == setPosition) it.copy(isCompleted = false, completedReps = null) else it },
                )
            })
            savedWorkout = saved
            afterSetSaveError?.let { throw it }
            return saved
        }

        override suspend fun completeSetAndStartRest(
            workoutId: Long,
            exercisePosition: Int,
            setPosition: Int,
            restDurationMillis: Long,
        ): UnfinishedWorkout? {
            completedSetRequests += Triple(workoutId, exercisePosition, setPosition)
            try {
                setSaveGate?.await()
            } catch (cancelled: CancellationException) {
                setSaveCancelled = true
                throw cancelled
            }
            setSaveError?.let { throw it }
            val active = savedWorkout?.takeIf { it.id == workoutId } ?: return null
            val set = active.exercises.getOrNull(exercisePosition)?.setStates?.getOrNull(setPosition) ?: return null
            if (set.isCompleted) return active
            val saved = active.copy(
                exercises = active.exercises.mapIndexed { index, exercise ->
                    if (index != exercisePosition) exercise else exercise.copy(
                        setStates = exercise.setStates.map { if (it.position == setPosition) it.copy(isCompleted = true, completedReps = exercise.reps) else it },
                    )
                },
                restTimer = (active.exercises[exercisePosition].restDurationMillis ?: restDurationMillis)
                    .takeIf { it > 0 }?.let { RestTimerRules { now }.start(it) },
            )
            savedWorkout = saved
            afterSetSaveError?.let { throw it }
            return saved
        }
    }

    companion object {
        private fun UnfinishedWorkout.withTargetReps(position: Int, reps: Int) = copy(
            exercises = exercises.mapIndexed { index, exercise ->
                if (index == position) exercise.copy(reps = reps) else exercise
            },
        )

        private fun session(workout: Workout, id: Long = 1L) = UnfinishedWorkout(
            workout = workout,
            startedAtEpochMillis = 1_000L,
            exercises = workout.exercises.map {
                UnfinishedWorkoutExercise(it, it.sets, it.reps, it.startingWeightKg)
            },
            id = id,
        )

        private fun UnfinishedWorkout.completed() = CompletedWorkout(
            id, workout, startedAtEpochMillis, 123_000L, exercises,
        )
    }
}
