package com.hulkdx.core5x5.feature.workout.presentation

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import com.hulkdx.core5x5.core.preferences.domain.TrainingPreferencesRepository
import com.hulkdx.core5x5.core.preferences.domain.WeightUnit
import com.hulkdx.core5x5.core.training.domain.CardioLog
import com.hulkdx.core5x5.feature.workout.di.workoutModule
import com.hulkdx.core5x5.feature.workout.domain.CompletedWorkout
import com.hulkdx.core5x5.feature.workout.domain.Exercise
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
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.koin.core.annotation.KoinInternalApi
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.viewmodel.resolveViewModel

@OptIn(ExperimentalCoroutinesApi::class)
class TodayViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = FakeWorkoutRepository()
    private val preferences = FakeTrainingPreferencesRepository()
    private val stores = mutableListOf<ViewModelStore>()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        stores.forEach { it.clear() }
        Dispatchers.resetMain()
    }

    @Test
    fun loadingDisablesActionsThenShowsInitialProgram() = runTest(dispatcher) {
        val viewModel = createViewModel()
        assertEquals(TodayUiState(), viewModel.uiState.value)
        viewModel.startWorkout()
        viewModel.requestResume()
        dispatcher.scheduler.runCurrent()

        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertTrue(state.canStart)
        assertFalse(state.canResume)
        val displayed = requireNotNull(state.nextWorkout)
        assertEquals(Workout.A, displayed)
        assertEquals(listOf(Exercise.SQUAT, Exercise.BENCH_PRESS, Exercise.BARBELL_ROW), displayed.exercises)
        assertTrue(displayed.exercises.all { it.sets == 5 && it.reps == 5 && it.startingWeightKg == 20.0 })
        assertNull(state.unfinishedWorkout)
        assertNull(state.requestedWorkout)
        assertEquals(emptyList(), repository.startedWorkouts)
        assertEquals(1, repository.readCount)
        assertEquals(1, repository.nextWorkoutReadCount)
    }

    @Test
    fun loadAndRecreationUseThePersistedNextWorkout() = runTest(dispatcher) {
        repository.nextWorkout = Workout.B
        val first = createViewModel()
        dispatcher.scheduler.runCurrent()

        assertEquals(Workout.B, first.uiState.value.nextWorkout)
        assertTrue(first.uiState.value.canStart)
        assertNull(first.uiState.value.requestedWorkout)

        stores.single().clear()
        val recreated = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, recreated.uiState.value.nextWorkout)
        assertTrue(recreated.uiState.value.canStart)
        assertNull(recreated.uiState.value.requestedWorkout)
        assertEquals(emptyList(), repository.startedWorkouts)
    }

    @Test
    fun refreshUsesUpdatedSelectionAfterEachCompletion() = runTest(dispatcher) {
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.A, viewModel.uiState.value.nextWorkout)

        for (nextWorkout in listOf(Workout.B, Workout.A)) {
            repository.nextWorkout = nextWorkout
            viewModel.loadWorkout()
            dispatcher.scheduler.runCurrent()
            assertEquals(nextWorkout, viewModel.uiState.value.nextWorkout)
            assertTrue(viewModel.uiState.value.canStart)
            assertNull(viewModel.uiState.value.requestedWorkout)
        }
        assertEquals(3, repository.nextWorkoutReadCount)
        assertEquals(emptyList(), repository.startedWorkouts)
    }

    @Test
    fun activeWorkoutIsResumableWithoutAutomaticallyRequestingIt() = runTest(dispatcher) {
        val active = session(Workout.B)
        repository.active = active
        repository.nextWorkoutError = IllegalStateException("Active sessions do not need next-workout selection")
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()

        assertSame(active, viewModel.uiState.value.unfinishedWorkout)
        assertTrue(viewModel.uiState.value.canResume)
        assertFalse(viewModel.uiState.value.canStart)
        assertNull(viewModel.uiState.value.nextWorkout)
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertEquals(0, repository.nextWorkoutReadCount)
        viewModel.startWorkout()
        assertEquals(emptyList(), repository.startedWorkouts)
    }

    @Test
    fun startUsesDisplayedWorkoutAndKeepsItsCardUntilHidden() = runTest(dispatcher) {
        repository.nextWorkout = Workout.B
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        repository.startGate = CompletableDeferred()
        viewModel.startWorkout()
        viewModel.startWorkout()
        viewModel.loadWorkout()
        assertTrue(viewModel.uiState.value.isWorking)
        assertFalse(viewModel.uiState.value.canStart)
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(Workout.B), repository.startedWorkouts)

        repository.startGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertEquals(repository.active, viewModel.uiState.value.requestedWorkout)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertTrue(viewModel.uiState.value.isNavigating)
        assertNull(viewModel.uiState.value.error)
        viewModel.onWorkoutRequestHandled()
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertFalse(viewModel.uiState.value.canStart)
        assertFalse(viewModel.uiState.value.canResume)
        viewModel.startWorkout()
        assertEquals(listOf(Workout.B), repository.startedWorkouts)
        viewModel.onHidden()
        dispatcher.scheduler.runCurrent()
        assertEquals(repository.active, viewModel.uiState.value.unfinishedWorkout)
        viewModel.onVisible()
        assertTrue(viewModel.uiState.value.canResume)
    }

    @Test
    fun startHonorsExistingSessionReturnedByRepository() = runTest(dispatcher) {
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        val active = session(Workout.B)
        repository.active = active
        viewModel.startWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(Workout.A), repository.startedWorkouts)
        assertSame(active, viewModel.uiState.value.requestedWorkout)
    }

    @Test
    fun resumeRequestsTheDisplayedIdImmediatelyWithoutReadingOrStarting() = runTest(dispatcher) {
        val displayed = session(Workout.B).copy(id = Int.MAX_VALUE.toLong() + 42)
        repository.active = displayed
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        repository.active = session(Workout.A).copy(id = displayed.id + 1)
        repository.readGate = CompletableDeferred()
        viewModel.requestResume()
        assertSame(displayed, viewModel.uiState.value.requestedWorkout)
        assertFalse(viewModel.uiState.value.isWorking)
        assertFalse(viewModel.uiState.value.canResume)
        viewModel.requestResume()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, repository.readCount)
        assertSame(displayed, viewModel.uiState.value.requestedWorkout)
        assertSame(displayed, viewModel.uiState.value.unfinishedWorkout)
        assertEquals(emptyList(), repository.startedWorkouts)
    }

    @Test
    fun staleResumeKeepsTheOriginalIdAndTodayRefreshesOnReturn() = runTest(dispatcher) {
        val displayed = session(Workout.A)
        repository.active = displayed
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        repository.active = null
        repository.nextWorkout = Workout.B
        viewModel.requestResume()
        assertSame(displayed, viewModel.uiState.value.requestedWorkout)
        assertEquals(1, repository.readCount)

        viewModel.onWorkoutRequestHandled()
        viewModel.onHidden()
        dispatcher.scheduler.runCurrent()
        viewModel.onVisible()
        assertTrue(viewModel.uiState.value.canStart)
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertEquals(emptyList(), repository.startedWorkouts)
    }

    @Test
    fun consumingResumeKeepsActionsBlockedUntilTheScreenReturns() = runTest(dispatcher) {
        repository.active = session(Workout.A)
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.requestResume()
        viewModel.onWorkoutRequestHandled()
        viewModel.requestResume()
        viewModel.loadWorkout()
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertTrue(viewModel.uiState.value.isNavigating)
        assertFalse(viewModel.uiState.value.canResume)
        assertEquals(1, repository.readCount)

        viewModel.onHidden()
        dispatcher.scheduler.runCurrent()
        viewModel.onVisible()
        assertTrue(viewModel.uiState.value.canResume)
        assertNull(viewModel.uiState.value.requestedWorkout)
    }

    @Test
    fun rejectedNavigationRestoresActionsWithoutWaitingForALifecycleChange() = runTest(dispatcher) {
        repository.active = session(Workout.A)
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.requestResume()
        viewModel.onWorkoutRequestHandled(accepted = false)
        assertTrue(viewModel.uiState.value.canResume)
        assertFalse(viewModel.uiState.value.isNavigating)
        viewModel.requestResume()
        assertSame(repository.active, viewModel.uiState.value.requestedWorkout)
    }

    @Test
    fun savedChangesWaitForDepartureThenRefreshTheHiddenToday() = runTest(dispatcher) {
        repository.active = session(Workout.A)
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        val departing = viewModel.uiState.value.unfinishedWorkout
        viewModel.requestResume()
        viewModel.onWorkoutRequestHandled()
        repository.active = null
        repository.nextPrescription = WorkoutPrescription(Workout.B).let { prescription ->
            prescription.copy(exercises = prescription.exercises.map { it.copy(weightKg = 42.5) })
        }
        repository.nextWorkout = Workout.B
        repository.changes.emit(Unit)
        dispatcher.scheduler.runCurrent()
        assertSame(departing, viewModel.uiState.value.unfinishedWorkout)
        assertEquals(1, repository.readCount)

        viewModel.onHidden()
        dispatcher.scheduler.runCurrent()
        assertEquals(repository.nextPrescription, viewModel.uiState.value.nextWorkoutPrescription)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        viewModel.onVisible()
        assertTrue(viewModel.uiState.value.canStart)
        assertEquals(2, repository.readCount)
    }

    @Test
    fun hiddenEditsAndCompletionRefreshWithoutWaitingForReturn() = runTest(dispatcher) {
        repository.active = session(Workout.A)
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.onHidden()
        dispatcher.scheduler.runCurrent()
        repository.active = repository.active?.copy(exercises = repository.active!!.exercises.map { it.copy(weightKg = 35.0) })
        repository.changes.emit(Unit)
        dispatcher.scheduler.runCurrent()
        assertSame(repository.active, viewModel.uiState.value.unfinishedWorkout)

        repository.active = null
        repository.nextWorkout = Workout.B
        repository.changes.emit(Unit)
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.requestedWorkout)
        val reads = repository.readCount
        viewModel.onVisible()
        assertTrue(viewModel.uiState.value.canStart)
        assertEquals(reads, repository.readCount)
    }

    @Test
    fun slowHiddenRefreshDoesNotRevealAnInvalidatedResumeCard() = runTest(dispatcher) {
        repository.active = session(Workout.A)
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        repository.readGate = CompletableDeferred()
        viewModel.onHidden()
        repository.active = null
        repository.nextWorkout = Workout.B
        repository.changes.emit(Unit)
        dispatcher.scheduler.runCurrent()
        viewModel.onVisible()
        assertTrue(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        assertFalse(viewModel.uiState.value.canResume)
        repository.readGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertTrue(viewModel.uiState.value.canStart)
    }

    @Test
    fun aStartThatCompletesAfterHidingDoesNotNavigateOnReturn() = runTest(dispatcher) {
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        repository.startGate = CompletableDeferred()
        viewModel.startWorkout()
        dispatcher.scheduler.runCurrent()
        viewModel.onHidden()
        repository.startGate?.complete(Unit)
        dispatcher.scheduler.runCurrent()
        viewModel.onVisible()
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertSame(repository.active, viewModel.uiState.value.unfinishedWorkout)
        assertTrue(viewModel.uiState.value.canResume)
    }

    @Test
    fun observationPreservesManualSelectionAndStopsWithItsOwner() = runTest(dispatcher) {
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.onVisible()
        assertEquals(1, repository.readCount)
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        repository.changes.emit(Unit)
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertEquals(1, repository.changes.subscriptionCount.value)
        stores.single().clear()
        dispatcher.scheduler.runCurrent()
        assertEquals(0, repository.changes.subscriptionCount.value)
    }

    @Test
    fun loadFailureCanBeRetriedWithoutShowingAnUnverifiedProgram() = runTest(dispatcher) {
        repository.readError = IllegalStateException("Cannot load")
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertEquals(TodayError.LOAD, viewModel.uiState.value.error)
        assertFalse(viewModel.uiState.value.canStart)
        assertFalse(viewModel.uiState.value.canResume)
        repository.readError = null
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.canStart)
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun nextWorkoutLoadFailureDoesNotFallBackToAAndCanBeRetried() = runTest(dispatcher) {
        repository.nextWorkout = Workout.B
        repository.nextWorkoutError = IllegalStateException("Cannot select next workout")
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()

        assertEquals(TodayError.LOAD, viewModel.uiState.value.error)
        assertNull(viewModel.uiState.value.nextWorkout)
        assertFalse(viewModel.uiState.value.canStart)
        assertFalse(viewModel.uiState.value.canResume)
        viewModel.startWorkout()
        assertEquals(emptyList(), repository.startedWorkouts)

        repository.nextWorkoutError = null
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertTrue(viewModel.uiState.value.canStart)
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun refreshAfterCompletionCanRetryNextWorkoutSelectionFailure() = runTest(dispatcher) {
        repository.active = session(Workout.A)
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        val displayed = viewModel.uiState.value.unfinishedWorkout
        repository.active = null
        repository.nextWorkout = Workout.B
        repository.nextWorkoutError = IllegalStateException("Cannot select next workout")

        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(TodayError.LOAD, viewModel.uiState.value.error)
        assertSame(displayed, viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.nextWorkout)
        assertNull(viewModel.uiState.value.requestedWorkout)

        repository.nextWorkoutError = null
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertTrue(viewModel.uiState.value.canStart)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.error)
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertEquals(emptyList(), repository.startedWorkouts)
    }

    @Test
    fun startFailurePreservesDisplayedWorkoutAndAllowsRetry() = runTest(dispatcher) {
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        repository.startError = IllegalStateException("Cannot save")
        viewModel.startWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(TodayError.START, viewModel.uiState.value.error)
        assertTrue(viewModel.uiState.value.canStart)
        assertEquals(Workout.A, viewModel.uiState.value.nextWorkout)
        assertNull(viewModel.uiState.value.requestedWorkout)
        repository.startError = null
        viewModel.startWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(repository.active, viewModel.uiState.value.requestedWorkout)
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun refreshCannotClearAPendingResumeAndDatabaseErrorsDoNotDelayIt() = runTest(dispatcher) {
        repository.active = session(Workout.B)
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        repository.readError = IllegalStateException("Cannot load")
        viewModel.requestResume()
        viewModel.loadWorkout()
        viewModel.startWorkout()
        dispatcher.scheduler.runCurrent()
        assertNull(viewModel.uiState.value.error)
        assertFalse(viewModel.uiState.value.canResume)
        assertSame(repository.active, viewModel.uiState.value.unfinishedWorkout)
        assertSame(repository.active, viewModel.uiState.value.requestedWorkout)
        assertEquals(1, repository.readCount)
        assertEquals(emptyList(), repository.startedWorkouts)
    }

    @Test
    fun repeatedLoadsAreCoalescedAndOwnerClearingCancelsLoad() = runTest(dispatcher) {
        repository.readGate = CompletableDeferred()
        val viewModel = createViewModel()
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, repository.readCount)
        stores.single().clear()
        dispatcher.scheduler.runCurrent()
        assertTrue(repository.readCancelled)
        assertNull(viewModel.uiState.value.error)
        assertNull(viewModel.uiState.value.requestedWorkout)
    }

    @Test
    fun ownerClearingCancelsNextWorkoutSelection() = runTest(dispatcher) {
        repository.nextWorkoutGate = CompletableDeferred()
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.isLoading)
        assertEquals(1, repository.nextWorkoutReadCount)

        stores.single().clear()
        dispatcher.scheduler.runCurrent()
        assertTrue(repository.nextWorkoutReadCancelled)
        assertNull(viewModel.uiState.value.error)
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertFalse(viewModel.uiState.value.canStart)
    }

    @OptIn(KoinInternalApi::class)
    @Test
    fun featureGraphResolvesOwnerScopedTodayViewModels() = runTest(dispatcher) {
        val application = koinApplication {
            modules(workoutModule, module {
                single<WorkoutRepository> { repository }
                single<TrainingPreferencesRepository> { preferences }
            })
        }
        fun resolve(store: ViewModelStore): TodayViewModel = resolveViewModel(
            vmClass = TodayViewModel::class,
            viewModelStore = store,
            extras = CreationExtras.Empty,
            scope = application.koin.scopeRegistry.rootScope,
        )
        try {
            val firstStore = newStore()
            val first = resolve(firstStore)
            assertSame(first, resolve(firstStore))
            assertNotSame(first, resolve(newStore()))
            dispatcher.scheduler.runCurrent()
            assertTrue(first.uiState.value.canStart)
        } finally {
            stores.forEach { it.clear() }
            application.close()
        }
    }

    @Test
    fun refreshAfterCompletionShowsTheNextProgramAndItsSavedWeights() = runTest(dispatcher) {
        val active = session(Workout.A)
        repository.active = active
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertSame(active, viewModel.uiState.value.unfinishedWorkout)

        repository.active = null
        repository.nextWorkout = Workout.B
        val defaults = WorkoutPrescription(Workout.B)
        val next = defaults.copy(exercises = defaults.exercises.map { it.copy(weightKg = 32.5) })
        repository.nextPrescription = next
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.canStart)
        assertNull(viewModel.uiState.value.unfinishedWorkout)
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertSame(next, viewModel.uiState.value.nextWorkoutPrescription)
        assertEquals(listOf(32.5, 32.5, 32.5), viewModel.uiState.value.nextWorkoutPrescription?.exercises?.map { it.weightKg })
        assertNull(viewModel.uiState.value.requestedWorkout)
    }

    @Test
    fun switchLoadsSelectedWeightsAndStartUsesTheDisplayedProgram() = runTest(dispatcher) {
        val selected = WorkoutPrescription(Workout.B).let { prescription ->
            prescription.copy(exercises = prescription.exercises.map { it.copy(weightKg = 42.5) })
        }
        repository.selectedPrescriptions[Workout.B] = selected
        val viewModel = createViewModel()
        viewModel.switchWorkout() // Loading cannot switch.
        dispatcher.scheduler.runCurrent()
        viewModel.switchWorkout()
        viewModel.switchWorkout() // A duplicate must not switch back while reading.
        viewModel.startWorkout()
        assertFalse(viewModel.uiState.value.canStart)
        dispatcher.scheduler.runCurrent()

        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertSame(selected, viewModel.uiState.value.nextWorkoutPrescription)
        assertEquals(listOf(5, 5, 1), selected.exercises.map { it.sets })
        assertNull(repository.active)
        assertEquals(emptyList(), repository.startedWorkouts)
        viewModel.startWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(Workout.B), repository.startedWorkouts)
        assertEquals(Workout.B, viewModel.uiState.value.requestedWorkout?.workout)
    }

    @Test
    fun switchRoundTripAndRefreshRetainWeightsButRecreationUsesAutomaticSelection() = runTest(dispatcher) {
        val selectedA = WorkoutPrescription(Workout.A).let { it.copy(exercises = it.exercises.map { lift -> lift.copy(weightKg = 37.5) }) }
        repository.selectedPrescriptions[Workout.A] = selectedA
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        val recreated = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.A, recreated.uiState.value.nextWorkout)
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertSame(selectedA, viewModel.uiState.value.nextWorkoutPrescription)
        assertNull(repository.active)
    }

    @Test
    fun failedSwitchKeepsThePreviousPrescriptionAndCanBeRetried() = runTest(dispatcher) {
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        val previous = viewModel.uiState.value.nextWorkoutPrescription
        repository.nextWorkoutError = IllegalStateException("Failed read")
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(TodayError.SWITCH, viewModel.uiState.value.error)
        assertSame(previous, viewModel.uiState.value.nextWorkoutPrescription)
        assertTrue(viewModel.uiState.value.canStart)
        repository.nextWorkoutError = null
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.A, viewModel.uiState.value.nextWorkout)
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun unfinishedSessionOverridesManualChoiceAndCannotBeSwitched() = runTest(dispatcher) {
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        val active = session(Workout.A)
        repository.active = active
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        val reads = repository.nextWorkoutReadCount
        viewModel.switchWorkout()
        dispatcher.scheduler.runCurrent()
        assertSame(active, viewModel.uiState.value.unfinishedWorkout)
        assertEquals(reads, repository.nextWorkoutReadCount)
        repository.active = null
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(Workout.A, viewModel.uiState.value.nextWorkout)
    }

    @Test
    fun weightUnitsUpdateWithoutRestartingObservationOnWorkoutRefreshOrRetry() = runTest(dispatcher) {
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        preferences.setWeightUnit(WeightUnit.LB)
        dispatcher.scheduler.runCurrent()
        assertEquals(WeightUnit.LB, viewModel.uiState.value.weightUnit)

        viewModel.loadWorkout()
        viewModel.retryPreferences()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, preferences.observations)
        assertEquals(1, preferences.values.subscriptionCount.value)
        stores.single().clear()
        dispatcher.scheduler.runCurrent()
        assertEquals(0, preferences.values.subscriptionCount.value)
    }

    @Test
    fun preferenceReadFailureKeepsAnExplicitFallbackAndRetriesIndependently() = runTest(dispatcher) {
        preferences.loadError = IllegalStateException("unavailable preferences")
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.hasPreferencesError)
        assertEquals(WeightUnit.KG, viewModel.uiState.value.weightUnit)
        assertTrue(viewModel.uiState.value.canStart)

        preferences.loadError = null
        preferences.setWeightUnit(WeightUnit.LB)
        viewModel.retryPreferences()
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.hasPreferencesError)
        assertEquals(WeightUnit.LB, viewModel.uiState.value.weightUnit)
        assertEquals(2, preferences.observations)
    }

    private fun newStore(): ViewModelStore = ViewModelStore().also(stores::add)

    @Test
    fun previousCompletionOffersBothChoicesAndStartingNewPreservesIt() = runTest(dispatcher) {
        repository.previous = completedSession()
        repository.nextWorkout = Workout.B
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertEquals(repository.previous, viewModel.uiState.value.previousWorkout)
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        assertTrue(viewModel.uiState.value.canStart)
        assertTrue(viewModel.uiState.value.canResumePrevious)
        assertFalse(viewModel.uiState.value.canResume)
        assertNull(viewModel.uiState.value.requestedWorkout)

        viewModel.startWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(Workout.B), repository.startedWorkouts)
        assertEquals(completedSession(), repository.previous)
        assertEquals(emptyList(), repository.reopenedIds)
    }

    @Test
    fun reopeningBlocksCompetingActionsAndPreservesTheDepartingCard() = runTest(dispatcher) {
        repository.previous = completedSession()
        repository.nextWorkout = Workout.B
        val gate = CompletableDeferred<Unit>()
        repository.reopenGate = gate
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.resumePreviousWorkout()
        dispatcher.scheduler.runCurrent()
        viewModel.resumePreviousWorkout()
        viewModel.startWorkout()
        viewModel.switchWorkout()
        viewModel.requestResume()
        assertTrue(viewModel.uiState.value.isReopening)
        assertFalse(viewModel.uiState.value.canStart)
        assertFalse(viewModel.uiState.value.canResumePrevious)
        assertEquals(listOf(1L), repository.reopenedIds)
        assertEquals(emptyList(), repository.startedWorkouts)

        gate.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertEquals(repository.active, viewModel.uiState.value.requestedWorkout)
        assertEquals(completedSession(), viewModel.uiState.value.previousWorkout)
        assertEquals(Workout.B, viewModel.uiState.value.nextWorkout)
        viewModel.onWorkoutRequestHandled()
        assertTrue(viewModel.uiState.value.isNavigating)
        assertFalse(viewModel.uiState.value.canResumePrevious)
        viewModel.onHidden()
        dispatcher.scheduler.runCurrent()
        assertEquals(repository.active, viewModel.uiState.value.unfinishedWorkout)
        assertNull(viewModel.uiState.value.previousWorkout)
    }

    @Test
    fun reopenFailureRetriesAndLostReplyRecoversTheOriginalSession() = runTest(dispatcher) {
        repository.previous = completedSession()
        repository.reopenError = IllegalStateException("Write unavailable")
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.resumePreviousWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(TodayError.REOPEN, viewModel.uiState.value.error)
        assertTrue(viewModel.uiState.value.canResumePrevious)
        assertFalse(viewModel.uiState.value.canStart)
        assertNull(viewModel.uiState.value.requestedWorkout)

        repository.reopenError = null
        repository.reopenAfterCommitError = IllegalStateException("Lost reply")
        viewModel.resumePreviousWorkout()
        dispatcher.scheduler.runCurrent()
        assertEquals(1L, viewModel.uiState.value.requestedWorkout?.id)
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun staleReopenRefreshesWithoutSubstitutingAnotherSessionEvenAfterAnError() = runTest(dispatcher) {
        repository.previous = completedSession()
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        repository.previous = null
        repository.active = session(Workout.B).copy(id = 2L)
        repository.reopenError = IllegalStateException("Uncertain reply")
        viewModel.resumePreviousWorkout()
        dispatcher.scheduler.runCurrent()
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertEquals(TodayError.REOPEN, viewModel.uiState.value.error)

        repository.reopenError = null
        viewModel.resumePreviousWorkout()
        dispatcher.scheduler.runCurrent()
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertEquals(2L, viewModel.uiState.value.unfinishedWorkout?.id)
        assertFalse(viewModel.uiState.value.canResumePrevious)
        assertTrue(viewModel.uiState.value.canResume)
    }

    @Test
    fun lateReopenAfterLeavingTodayDoesNotNavigateInAnotherTab() = runTest(dispatcher) {
        repository.previous = completedSession()
        val gate = CompletableDeferred<Unit>()
        repository.reopenGate = gate
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        viewModel.resumePreviousWorkout()
        dispatcher.scheduler.runCurrent()
        viewModel.onHidden()
        gate.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertNull(viewModel.uiState.value.requestedWorkout)
        assertFalse(viewModel.uiState.value.isNavigating)
        assertEquals(repository.active, viewModel.uiState.value.unfinishedWorkout)
        viewModel.onVisible()
        assertTrue(viewModel.uiState.value.canResume)
    }

    @Test
    fun previousReadFailureRetriesAndAnUnfinishedSessionSuppressesTheChoice() = runTest(dispatcher) {
        repository.previousReadError = IllegalStateException("Read unavailable")
        val viewModel = createViewModel()
        dispatcher.scheduler.runCurrent()
        assertEquals(TodayError.LOAD, viewModel.uiState.value.error)
        assertNull(viewModel.uiState.value.nextWorkout)
        repository.previousReadError = null
        repository.previous = completedSession()
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.canResumePrevious)
        repository.previousReadError = IllegalStateException("Must not read previous with an active session")
        repository.active = session(Workout.B)
        viewModel.loadWorkout()
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.canResume)
        assertFalse(viewModel.uiState.value.canResumePrevious)
        assertNull(viewModel.uiState.value.error)
    }

    private fun completedSession(): CompletedWorkout = session(Workout.A).let {
        CompletedWorkout(it.id, it.workout, it.startedAtEpochMillis, 1_000L, it.exercises)
    }

    private fun createViewModel(): TodayViewModel =
        TodayViewModel(repository, preferences).also { newStore().put("today", it) }

    private class FakeWorkoutRepository : WorkoutRepository {
        val changes = MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
        override fun observeWorkoutChanges() = changes

        override suspend fun switchWorkout(workoutId: Long, workout: Workout): UnfinishedWorkout? =
            error("Today switches its preview before a session starts")

        var previous: CompletedWorkout? = null
        var previousReadError: Exception? = null
        var reopenError: Exception? = null
        var reopenAfterCommitError: Exception? = null
        var reopenGate: CompletableDeferred<Unit>? = null
        val reopenedIds = mutableListOf<Long>()

        override suspend fun getResumablePreviousWorkout(): CompletedWorkout? {
            previousReadError?.let { throw it }
            return previous.takeIf { active == null }
        }

        override suspend fun reopenWorkout(workoutId: Long, completedAtEpochMillis: Long): UnfinishedWorkout? {
            reopenedIds += workoutId
            reopenGate?.await()
            reopenError?.let { throw it }
            active?.let { return it.takeIf { it.id == workoutId } }
            val completed = previous?.takeIf { it.id == workoutId && it.completedAtEpochMillis == completedAtEpochMillis }
                ?: return null
            active = UnfinishedWorkout(completed.workout, completed.startedAtEpochMillis, completed.exercises, completed.id)
            previous = null
            reopenAfterCommitError?.let { throw it }
            return active
        }

        var active: UnfinishedWorkout? = null
        var nextWorkout = Workout.A
        var nextPrescription: WorkoutPrescription? = null
        val selectedPrescriptions = mutableMapOf<Workout, WorkoutPrescription>()
        var readCount = 0
        var nextWorkoutReadCount = 0
        var readError: Exception? = null
        var nextWorkoutError: Exception? = null
        var startError: Exception? = null
        var readGate: CompletableDeferred<Unit>? = null
        var nextWorkoutGate: CompletableDeferred<Unit>? = null
        var startGate: CompletableDeferred<Unit>? = null
        var readCancelled = false
        var nextWorkoutReadCancelled = false
        val startedWorkouts = mutableListOf<Workout>()

        override suspend fun getUnfinishedWorkout(): UnfinishedWorkout? {
            readCount++
            try {
                readGate?.await()
            } catch (cancelled: CancellationException) {
                readCancelled = true
                throw cancelled
            }
            readError?.let { throw it }
            return active
        }

        override suspend fun getNextWorkout(): Workout {
            nextWorkoutReadCount++
            try {
                nextWorkoutGate?.await()
            } catch (cancelled: CancellationException) {
                nextWorkoutReadCancelled = true
                throw cancelled
            }
            nextWorkoutError?.let { throw it }
            return nextWorkout
        }

        override suspend fun getNextWorkoutPrescription(workoutOverride: Workout?): WorkoutPrescription {
            val automatic = getNextWorkout()
            val selected = workoutOverride ?: automatic
            return selectedPrescriptions[selected] ?: nextPrescription?.takeIf { it.workout == selected } ?: WorkoutPrescription(selected)
        }

        override suspend fun getCompletedWorkout(workoutId: Long): CompletedWorkout? =
            error("Today does not load a completed-session summary")

        override suspend fun startWorkout(workout: Workout): UnfinishedWorkout {
            startedWorkouts += workout
            startGate?.await()
            startError?.let { throw it }
            return active ?: session(workout).also { active = it }
        }

        override suspend fun setSetCompleted(
            exercisePosition: Int,
            setPosition: Int,
            isCompleted: Boolean,
        ): Boolean = error("Today does not change set completion")

        override suspend fun finalizeWorkout(workoutId: Long): Boolean =
            error("Today does not finalize workouts")

        override suspend fun getLastCardio(): CardioLog? = error("Unexpected read")
        override suspend fun setCardio(workoutId: Long, cardio: CardioLog?): Boolean = error("Unexpected write")

        override suspend fun editExercise(
            workoutId: Long, exercisePosition: Int,
            edit: com.hulkdx.core5x5.feature.workout.domain.ExerciseEdit,
        ): UnfinishedWorkout? = error("Editing is not used by this fixture")

        override suspend fun setCompletedReps(
            workoutId: Long, exercisePosition: Int, setPosition: Int, completedReps: Int,
        ): UnfinishedWorkout? = error("This screen cannot edit recorded reps")

        override suspend fun undoSetCompletion(
            workoutId: Long,
            exercisePosition: Int,
            setPosition: Int,
        ): UnfinishedWorkout? = error("This screen cannot undo sets")

        override suspend fun completeSetAndStartRest(
            workoutId: Long,
            exercisePosition: Int,
            setPosition: Int,
            restDurationMillis: Long,
        ): UnfinishedWorkout? = error("Today does not complete sets or start rest")
    }

    companion object {
        private fun session(workout: Workout) = UnfinishedWorkout(
            workout = workout,
            startedAtEpochMillis = 123L,
            exercises = workout.exercises.map {
                UnfinishedWorkoutExercise(it, it.sets, it.reps, it.startingWeightKg)
            },
            id = 1L,
        )
    }
}
