package com.hulkdx.core5x5.core.training.domain

/** Optional session data. Never part of the ordered list of strength exercises. */
data class CardioLog(val minutes: Int, val speedKmh: Double) {
    init {
        require(minutes > 0)
        require(speedKmh.isFinite() && speedKmh > 0)
    }
}

fun CardioLog.summary(): String = "$minutes min · $speedKmh km/h"
