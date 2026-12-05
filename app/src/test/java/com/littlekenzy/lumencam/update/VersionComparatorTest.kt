package com.littlekenzy.lumencam.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparatorTest {

    @Test
    fun newerPatchMinorAndMajorVersionsDetected() {
        assertTrue(VersionComparator.isNewer("v1.1.1", "1.0.0"))
        assertTrue(VersionComparator.isNewer("v1.1.2", "v1.1.1"))
        assertTrue(VersionComparator.isNewer("1.10.0", "1.2.9"))
        assertTrue(VersionComparator.isNewer("2.0.0", "1.99.99"))
    }

    @Test
    fun sameOrOlderVersionsNotNewer() {
        assertFalse(VersionComparator.isNewer("v1.1.1", "1.1.1"))
        assertFalse(VersionComparator.isNewer("1.0.0", "1.1.1"))
        assertFalse(VersionComparator.isNewer("v1.1", "1.1.0"))
    }

    @Test
    fun stableBeatsPrerelease() {
        assertTrue(VersionComparator.isNewer("1.2.0", "1.2.0-beta1"))
        assertFalse(VersionComparator.isNewer("1.2.0-beta1", "1.2.0"))
        assertEquals("1.1.1", VersionComparator.normalize("  V1.1.1 "))
    }
}
