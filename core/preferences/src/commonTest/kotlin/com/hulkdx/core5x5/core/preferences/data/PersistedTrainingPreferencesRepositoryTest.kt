package com.hulkdx.core5x5.core.preferences.data

import com.hulkdx.core5x5.core.preferences.domain.Appearance
import com.hulkdx.core5x5.core.preferences.domain.TrainingPreferences
import com.hulkdx.core5x5.core.preferences.domain.WeightUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class PersistedTrainingPreferencesRepositoryTest {
    @Test
    fun cardioIsOptInAndSurvivesUnrelatedEditsAndRestarts() = runTest {
        val storage = MemoryPreferencesStorage("LB:91:false:true:DARK")
        val repository = PersistedTrainingPreferencesRepository(storage)
        val original = TrainingPreferences(WeightUnit.LB, 91, false, true, Appearance.DARK)
        assertEquals(original, repository.getPreferences())
        repository.setCardioEnabled(true)
        repository.setRestSoundEnabled(false)
        val reopened = PersistedTrainingPreferencesRepository(storage)
        assertEquals(original.copy(cardioEnabled = true, restSoundEnabled = false), reopened.getPreferences())
        reopened.setCardioEnabled(false)
        assertEquals(original.copy(restSoundEnabled = false), PersistedTrainingPreferencesRepository(storage).getPreferences())
    }

    @Test
    fun appearanceDefaultsIndependentlyAndReadsNeverRewriteExistingRecords() = runTest {
        for ((raw, expected) in listOf(
            "LB:91:false:true" to Appearance.SYSTEM,
            "LB:91:false:true:unknown" to Appearance.SYSTEM,
            "LB:91:false:true:LIGHT" to Appearance.LIGHT,
            "LB:91:false:true:DARK" to Appearance.DARK,
        )) {
            val storage = MemoryPreferencesStorage(raw)
            assertEquals(
                TrainingPreferences(WeightUnit.LB, 91, false, true, expected),
                PersistedTrainingPreferencesRepository(storage).getPreferences(),
            )
            assertEquals(raw, storage.value)
            assertEquals(0, storage.writes)
        }
    }

    @Test
    fun appearanceSurvivesReopeningAndConcurrentTrainingPreferenceChanges() = runTest {
        val storage = MemoryPreferencesStorage("LB:91:false:true")
        val repository = PersistedTrainingPreferencesRepository(storage)
        val changes = listOf(
            async { repository.setAppearance(Appearance.LIGHT) },
            async { repository.setWeightUnit(WeightUnit.KG) },
            async { repository.setRestSoundEnabled(false) },
        )
        changes.forEach { it.await() }
        val expected = TrainingPreferences(WeightUnit.KG, 91, false, false, Appearance.LIGHT)
        assertEquals(expected, repository.getPreferences())
        assertEquals(expected, PersistedTrainingPreferencesRepository(storage).getPreferences())
        repository.setAppearance(Appearance.LIGHT)
        assertEquals(3, storage.writes)
    }

    @Test
    fun failedAppearanceSaveRetainsPublishedAndPersistedChoiceUntilRetrySucceeds() = runTest {
        val storage = MemoryPreferencesStorage("LB:91:false:true:DARK")
        val repository = PersistedTrainingPreferencesRepository(storage)
        val observed = mutableListOf<TrainingPreferences>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repository.preferences.collect(observed::add) }
        storage.failWrite = true
        assertFailsWith<IllegalStateException> { repository.setAppearance(Appearance.LIGHT) }
        assertEquals(listOf(Appearance.DARK), observed.map { it.appearance })
        assertEquals(Appearance.DARK, PersistedTrainingPreferencesRepository(storage).getPreferences().appearance)
        storage.failWrite = false
        repository.setAppearance(Appearance.LIGHT)
        assertEquals(listOf(Appearance.DARK, Appearance.LIGHT), observed.map { it.appearance })
        assertEquals(Appearance.LIGHT, PersistedTrainingPreferencesRepository(storage).getPreferences().appearance)
    }

    @Test
    fun alertFieldsDefaultIndependentlyWithoutRewritingLegacyOrMalformedStorage() = runTest {
        for ((raw, expected) in listOf(
            "LB:91" to TrainingPreferences(WeightUnit.LB, 91),
            "LB:91:false" to TrainingPreferences(WeightUnit.LB, 91, false, true),
            "LB:91:false:broken" to TrainingPreferences(WeightUnit.LB, 91, false, true),
            "LB:91:broken:false" to TrainingPreferences(WeightUnit.LB, 91, true, false),
            "bad:0:false:false" to TrainingPreferences(restNotificationsEnabled = false, restSoundEnabled = false),
            "KG:90:TRUE:FALSE" to TrainingPreferences(restDurationSeconds = 90),
        )) {
            val storage = MemoryPreferencesStorage(raw)
            assertEquals(expected, PersistedTrainingPreferencesRepository(storage).preferences.first(), raw)
            assertEquals(raw, storage.value)
            assertEquals(0, storage.writes)
        }
    }

    @Test
    fun notificationAndSoundChoicesPersistSeparatelyAndOffPreservesSound() = runTest {
        val storage = MemoryPreferencesStorage("LB:91:true:true")
        val repository = PersistedTrainingPreferencesRepository(storage)
        val observed = mutableListOf<TrainingPreferences>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repository.preferences.collect(observed::add) }
        repository.setRestNotificationsEnabled(false)
        assertEquals(TrainingPreferences(WeightUnit.LB, 91, false, true), repository.getPreferences())
        repository.setRestSoundEnabled(false)
        repository.setRestNotificationsEnabled(true)
        assertEquals(TrainingPreferences(WeightUnit.LB, 91, true, false), repository.getPreferences())
        assertEquals(repository.getPreferences(), PersistedTrainingPreferencesRepository(storage).getPreferences())
        assertEquals(4, observed.size)
        assertEquals(repository.getPreferences(), observed.last())
        repository.setRestNotificationsEnabled(true)
        repository.setRestSoundEnabled(false)
        assertEquals(3, storage.writes)
    }

    @Test
    fun concurrentAlertUnitAndDurationEditsPreserveEverySavedField() = runTest {
        val storage = MemoryPreferencesStorage().apply { writeGate = CompletableDeferred() }
        val repository = PersistedTrainingPreferencesRepository(storage)
        val updates = listOf(
            async { repository.setRestNotificationsEnabled(false) },
            async { repository.setRestSoundEnabled(false) },
            async { repository.setWeightUnit(WeightUnit.LB) },
            async { repository.setRestDurationSeconds(42) },
        )
        runCurrent()
        assertTrue(storage.writeStarted)
        assertNull(storage.value)
        storage.writeGate?.complete(Unit)
        updates.forEach { it.await() }
        assertEquals(TrainingPreferences(WeightUnit.LB, 42, false, false), repository.getPreferences())
        assertEquals(repository.getPreferences(), PersistedTrainingPreferencesRepository(storage).getPreferences())
    }

    @Test
    fun failedAlertWritesDoNotPublishUnsavedSwitchPositionsAndCanRetry() = runTest {
        val storage = MemoryPreferencesStorage("LB:91:true:false")
        val repository = PersistedTrainingPreferencesRepository(storage)
        val observed = mutableListOf<TrainingPreferences>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repository.preferences.collect(observed::add) }
        storage.failWrite = true
        assertFailsWith<IllegalStateException> { repository.setRestNotificationsEnabled(false) }
        assertFailsWith<IllegalStateException> { repository.setRestSoundEnabled(true) }
        assertEquals(listOf(TrainingPreferences(WeightUnit.LB, 91, true, false)), observed)
        assertEquals("LB:91:true:false", storage.value)
        storage.failWrite = false
        repository.setRestNotificationsEnabled(false)
        repository.setRestSoundEnabled(true)
        assertEquals(TrainingPreferences(WeightUnit.LB, 91, false, true), repository.getPreferences())
    }

    @Test
    fun absentPreferencesLoadKgAndThreeMinutesWithoutCreatingStorage() = runTest {
        val storage = MemoryPreferencesStorage()
        val repository = PersistedTrainingPreferencesRepository(storage)

        assertEquals(TrainingPreferences(), repository.preferences.first())
        assertEquals(180_000L, repository.getPreferences().restDurationMillis)
        assertEquals(TrainingPreferences(), PersistedTrainingPreferencesRepository(storage).getPreferences())
        assertNull(storage.value)
        assertEquals(0, storage.writes)
    }

    @Test
    fun updatesAreObservableAndSurviveRepositoryRecreation() = runTest {
        val storage = MemoryPreferencesStorage()
        val repository = PersistedTrainingPreferencesRepository(storage)
        val observed = mutableListOf<TrainingPreferences>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repository.preferences.collect(observed::add) }

        repository.setWeightUnit(WeightUnit.LB)
        repository.setRestDurationSeconds(91)

        assertEquals(
            listOf(TrainingPreferences(), TrainingPreferences(WeightUnit.LB), TrainingPreferences(WeightUnit.LB, 91)),
            observed,
        )
        assertEquals(TrainingPreferences(WeightUnit.LB, 91), PersistedTrainingPreferencesRepository(storage).preferences.first())
        assertEquals("LB:91:true:true:SYSTEM:false", storage.value)
    }

    @Test
    fun concurrentFieldUpdatesDoNotOverwriteEachOther() = runTest {
        val storage = MemoryPreferencesStorage()
        val repository = PersistedTrainingPreferencesRepository(storage)
        val unit = async { repository.setWeightUnit(WeightUnit.LB) }
        val duration = async { repository.setRestDurationSeconds(3_601) }
        unit.await()
        duration.await()

        assertEquals(TrainingPreferences(WeightUnit.LB, 3_601), repository.getPreferences())
        assertEquals(1, storage.reads)
        assertEquals(repository.getPreferences(), PersistedTrainingPreferencesRepository(storage).getPreferences())
        assertEquals(2, storage.reads)
    }

    @Test
    fun invalidStoredFieldsFallBackIndependentlyAndDoNotWrite() = runTest {
        for ((raw, expected) in listOf(
            "unknown:90" to TrainingPreferences(restDurationSeconds = 90),
            "LB:0" to TrainingPreferences(WeightUnit.LB),
            "LB:-12" to TrainingPreferences(WeightUnit.LB),
            "LB:9223372036854775807" to TrainingPreferences(WeightUnit.LB),
            "broken" to TrainingPreferences(),
        )) {
            val storage = MemoryPreferencesStorage(raw)
            assertEquals(expected, PersistedTrainingPreferencesRepository(storage).getPreferences())
            assertEquals(0, storage.writes)
            assertEquals(raw, storage.value)
        }
    }

    @Test
    fun readFailuresPropagateAndCanBeRetriedWithoutCachingFalseDefaults() = runTest {
        val storage = MemoryPreferencesStorage("LB:45").apply { failRead = true }
        val repository = PersistedTrainingPreferencesRepository(storage)
        assertFailsWith<IllegalStateException> { repository.preferences.first() }

        storage.failRead = false
        assertEquals(TrainingPreferences(WeightUnit.LB, 45), repository.preferences.first())
    }

    @Test
    fun failedWritesRetainSavedAndObservedValuesAndSupportRetry() = runTest {
        val storage = MemoryPreferencesStorage("KG:90")
        val repository = PersistedTrainingPreferencesRepository(storage)
        val saved = repository.getPreferences()
        storage.failWrite = true
        assertFailsWith<IllegalStateException> { repository.setWeightUnit(WeightUnit.LB) }
        assertEquals(saved, repository.preferences.first())
        assertEquals(saved, PersistedTrainingPreferencesRepository(storage).getPreferences())

        storage.failWrite = false
        repository.setWeightUnit(WeightUnit.LB)
        assertEquals(TrainingPreferences(WeightUnit.LB, 90), repository.getPreferences())
    }

    @Test
    fun cancellationDuringAnAlreadyStartedWriteDoesNotLeaveTheObservableValueStale() = runTest {
        val storage = MemoryPreferencesStorage().apply { writeGate = CompletableDeferred() }
        val repository = PersistedTrainingPreferencesRepository(storage)
        val saving = launch { repository.setWeightUnit(WeightUnit.LB) }
        runCurrent()
        assertTrue(storage.writeStarted)
        saving.cancel()
        storage.writeGate?.complete(Unit)
        saving.join()

        assertEquals(WeightUnit.LB, repository.getPreferences().weightUnit)
        assertEquals(repository.getPreferences(), PersistedTrainingPreferencesRepository(storage).getPreferences())
    }

    @Test
    fun positiveSecondsHaveNoArtificialOneHourCapAndOldSnapshotsStayUnchanged() = runTest {
        val repository = PersistedTrainingPreferencesRepository(MemoryPreferencesStorage())
        val timerCreationSnapshot = repository.getPreferences()
        for (seconds in listOf(1L, 3_601L, 86_400L, TrainingPreferences.MAX_REST_DURATION_SECONDS)) {
            repository.setRestDurationSeconds(seconds)
            assertEquals(seconds * 1_000L, repository.getPreferences().restDurationMillis)
        }
        assertEquals(180_000L, timerCreationSnapshot.restDurationMillis)
        for (seconds in listOf(0L, -1L, TrainingPreferences.MAX_REST_DURATION_SECONDS + 1, Long.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { repository.setRestDurationSeconds(seconds) }
        }
    }

    @Test
    fun selectingAnAlreadySavedValueAvoidsAnUnnecessaryWrite() = runTest {
        val storage = MemoryPreferencesStorage("LB:90")
        val repository = PersistedTrainingPreferencesRepository(storage)
        repository.setWeightUnit(WeightUnit.LB)
        repository.setRestDurationSeconds(90)
        assertEquals(0, storage.writes)
    }
}

private class MemoryPreferencesStorage(var value: String? = null) : PreferencesStorage {
    var reads = 0
    var writes = 0
    var failRead = false
    var failWrite = false
    var writeStarted = false
    var writeGate: CompletableDeferred<Unit>? = null

    override suspend fun read(): String? {
        reads++
        check(!failRead)
        return value
    }

    override suspend fun write(value: String) {
        writeStarted = true
        writeGate?.await()
        check(!failWrite)
        this.value = value
        writes++
    }
}
