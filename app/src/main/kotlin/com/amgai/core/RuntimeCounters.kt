package com.amgai.core

/** Non-negative episode/session counters must never wrap after very long play sessions. */
internal fun saturatingCounterAdd(value: Int, increment: Int = 1): Int {
    // Invalid negative persisted counters are normalized to zero, not incremented.
    if (value < 0) return 0
    return (value.toLong() + increment.toLong().coerceAtLeast(0L))
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
}
