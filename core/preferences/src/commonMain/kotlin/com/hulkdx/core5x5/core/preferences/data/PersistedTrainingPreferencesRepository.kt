package com.hulkdx.core5x5.core.preferences.data

import com.hulkdx.core5x5.core.preferences.domain.Appearance
import com.hulkdx.core5x5.core.preferences.domain.TrainingPreferences
import com.hulkdx.core5x5.core.preferences.domain.TrainingPreferencesRepository
import com.hulkdx.core5x5.core.preferences.domain.WeightUnit
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class PersistedTrainingPreferencesRepository(
    private val storage: PreferencesStorage,
) : TrainingPreferencesRepository {
    private val mutex = Mutex()
    private val current = MutableStateFlow<TrainingPreferences?>(null)

    override val preferences: Flow<TrainingPreferences> = flow {
        getPreferences()
        emitAll(current.filterNotNull())
    }

    override suspend fun getPreferences(): TrainingPreferences = mutex.withLock { load() }

    override suspend fun setWeightUnit(unit: WeightUnit) {
        update { it.copy(weightUnit = unit) }
    }

    override suspend fun setRestDurationSeconds(seconds: Long) {
        require(seconds in 1..TrainingPreferences.MAX_REST_DURATION_SECONDS)
        update { it.copy(restDurationSeconds = seconds) }
    }

    override suspend fun setRestNotificationsEnabled(enabled: Boolean) {
        update { it.copy(restNotificationsEnabled = enabled) }
    }

    override suspend fun setRestSoundEnabled(enabled: Boolean) {
        update { it.copy(restSoundEnabled = enabled) }
    }

    override suspend fun setCardioEnabled(enabled: Boolean) {
        update { it.copy(cardioEnabled = enabled) }
    }

    override suspend fun setAppearance(appearance: Appearance) {
        update { it.copy(appearance = appearance) }
    }

    private suspend fun update(transform: (TrainingPreferences) -> TrainingPreferences) {
        mutex.withLock {
            val saved = load()
            val next = transform(saved)
            if (next != saved) {
                // Publish only after persistence succeeds. A failed write retains the last saved value.
                withContext(NonCancellable) {
                    storage.write(next.encode())
                    current.value = next
                }
            }
        }
    }

    private suspend fun load(): TrainingPreferences {
        current.value?.let { return it }
        return decode(storage.read()).also { current.value = it }
    }

    private fun TrainingPreferences.encode(): String =
        "${weightUnit.name}:$restDurationSeconds:$restNotificationsEnabled:$restSoundEnabled:${appearance.name}:$cardioEnabled"

    private fun decode(value: String?): TrainingPreferences {
        val stored = value?.split(':')
        val unit = WeightUnit.entries.firstOrNull { it.name == stored?.getOrNull(0) } ?: WeightUnit.KG
        val duration = stored?.getOrNull(1)?.toLongOrNull()
            ?.takeIf { it in 1..TrainingPreferences.MAX_REST_DURATION_SECONDS }
            ?: TrainingPreferences.DEFAULT_REST_DURATION_SECONDS
        return TrainingPreferences(
            weightUnit = unit,
            restDurationSeconds = duration,
            restNotificationsEnabled = stored?.getOrNull(2)?.toBooleanStrictOrNull() ?: true,
            restSoundEnabled = stored?.getOrNull(3)?.toBooleanStrictOrNull() ?: true,
            cardioEnabled = stored?.getOrNull(5)?.toBooleanStrictOrNull() ?: false,
            appearance = Appearance.entries.firstOrNull { it.name == stored?.getOrNull(4) } ?: Appearance.SYSTEM,
        )
    }
}
