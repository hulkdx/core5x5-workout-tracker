package com.hulkdx.core5x5.feature.workout.domain

import com.hulkdx.core5x5.core.training.domain.CardioLog
import kotlinx.coroutines.flow.Flow

interface WorkoutRepository {
    /** Emits initially and after saved session, prescription or set changes, even while a screen is hidden. */
    fun observeWorkoutChanges(): Flow<Unit>

    /** Returns the persisted session as stored, or null when no workout is active. */
    suspend fun getUnfinishedWorkout(): UnfinishedWorkout?

    /** Returns only a durably completed session with this ID; active or missing IDs return null. */
    suspend fun getCompletedWorkout(workoutId: Long): CompletedWorkout?

    /** Latest session, finished today (UTC), only when no unfinished session exists. */
    suspend fun getResumablePreviousWorkout(): CompletedWorkout?

    /**
     * Reopens exactly the displayed completion atomically, retaining progress and clearing rest.
     * Returns null if it is no longer eligible or another session is active. A retry may return
     * this same already reopened session, but never substitutes another session.
     */
    suspend fun reopenWorkout(workoutId: Long, completedAtEpochMillis: Long): UnfinishedWorkout?

    /**
     * Returns the program after the latest completed session, or A before any completion.
     * Unfinished sessions and set completion do not advance this selection.
     */
    suspend fun getNextWorkout(): Workout

    /** The next program (or explicit selection), repeating each lift's latest saved weight. */
    suspend fun getNextWorkoutPrescription(workoutOverride: Workout? = null): WorkoutPrescription

    /** Starts the selected program, or returns the existing session without changing it. */
    suspend fun startWorkout(workout: Workout): UnfinishedWorkout

    /**
     * Selects an explicit program on the identified active session, clearing all set progress/rest.
     * Preserves session identity/start time and shared exercise prescriptions. Returns null for
     * stale/completed IDs; repeating the selected program preserves any subsequently logged sets.
     */
    suspend fun switchWorkout(workoutId: Long, workout: Workout): UnfinishedWorkout?

    /**
     * Completes the identified unfinished session, preserving its logged sets.
     * Returns false if it does not exist or was already completed, leaving all sessions unchanged.
     */
    suspend fun finalizeWorkout(workoutId: Long): Boolean

    /**
     * Sets completion for one set in the current session using zero-based exercise/set positions.
     * Returns false if no matching set exists. Repeating the same value is safe.
     */
    suspend fun setSetCompleted(
        exercisePosition: Int,
        setPosition: Int,
        isCompleted: Boolean,
    ): Boolean

    /** Optional editor suggestion, never a recorded result for the new workout. */
    suspend fun getLastCardio(): CardioLog?

    /** Save or clear cardio on the identified active workout only. */
    suspend fun setCardio(workoutId: Long, cardio: CardioLog?): Boolean

    /** Saves session-local details atomically, preserving completed sets and the running deadline. */
    suspend fun editExercise(workoutId: Long, exercisePosition: Int, edit: ExerciseEdit): UnfinishedWorkout?

    /**
     * Marks a set incomplete in the identified active session, preserving its rest deadline.
     * Returns the saved snapshot, including for an already incomplete set; missing sets and
     * inactive/stale session IDs return null without changing any session.
     */
    suspend fun undoSetCompletion(
        workoutId: Long,
        exercisePosition: Int,
        setPosition: Int,
    ): UnfinishedWorkout?

    /** Records a positive count on an already completed set without changing rest or prescriptions. */
    suspend fun setCompletedReps(
        workoutId: Long,
        exercisePosition: Int,
        setPosition: Int,
        completedReps: Int,
    ): UnfinishedWorkout?

    /**
     * Atomically completes a set as prescribed and replaces the identified session's rest deadline.
     * Returns its saved snapshot. An already completed set returns the unchanged snapshot;
     * a missing set or an inactive/stale session returns null without changing any session.
     * A failed write rolls back both changes. Durations must be positive.
     */
    suspend fun completeSetAndStartRest(
        workoutId: Long,
        exercisePosition: Int,
        setPosition: Int,
        restDurationMillis: Long,
    ): UnfinishedWorkout?
}
