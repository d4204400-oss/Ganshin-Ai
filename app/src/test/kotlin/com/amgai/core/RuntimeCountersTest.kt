package com.amgai.core

import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeCountersTest {
    @Test
    fun `runtime counters saturate instead of wrapping`() {
        assertEquals(0, saturatingCounterAdd(-1))
        assertEquals(1, saturatingCounterAdd(0))
        assertEquals(Int.MAX_VALUE, saturatingCounterAdd(Int.MAX_VALUE))
        assertEquals(Int.MAX_VALUE, saturatingCounterAdd(Int.MAX_VALUE - 1, 10))
        assertEquals(7, saturatingCounterAdd(2, 5))
    }
}
