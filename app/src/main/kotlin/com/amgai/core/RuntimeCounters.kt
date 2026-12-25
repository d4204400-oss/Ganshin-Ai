package com.amgai.core

/** Non-negative episode/session counters must never wrap after very long play sessions. */
internal fun saturatingCounterAdd(value: Int, increment: Int = 1): Int =
    (value.toLong().coerceAtLeast(0L) + increment.toLong().coerceAtLeast(0L))
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
