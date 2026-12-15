package io.github.robhannan.playtracker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetBytesTest {
    @Test fun delta() = assertEquals(500L, byteDelta(1000, 1500))
    @Test fun zero() = assertEquals(0L, byteDelta(7, 7))
    @Test fun unsupported() { assertNull(byteDelta(-1, 100)); assertNull(byteDelta(100, -1)) }
    @Test fun counterReset() = assertNull(byteDelta(5000, 20))
}
