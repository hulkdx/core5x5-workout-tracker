package com.hulkdx.core5x5.feature.workout.presentation

import com.hulkdx.core5x5.core.training.domain.CardioLog

data class CardioEditUiState(
    val minutes: String = "",
    val speed: String = "",
    val isSaving: Boolean = false,
    val hasSaveError: Boolean = false,
) {
    fun toLog(): CardioLog? {
        val duration = minutes.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val normalized = speed.replace(',', '.')
        if (normalized.any { it !in '0'..'9' && it != '.' }) return null
        val kmh = normalized.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: return null
        return CardioLog(duration, kmh)
    }
}
