package com.displayswarm.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test fun parsesTagsWithAndWithoutPrefix() {
        assertEquals(listOf(0, 1, 0), UpdateChecker.parseVersion("v0.1.0"))
        assertEquals(listOf(1, 2), UpdateChecker.parseVersion("1.2-beta"))
        assertNull(UpdateChecker.parseVersion("nightly"))
    }

    @Test fun newerOnlyWhenHigher() {
        assertTrue(UpdateChecker.isNewer("0.1.0", "v0.1.1"))
        assertTrue(UpdateChecker.isNewer("0.9.0", "v0.10.0"))
        assertTrue(UpdateChecker.isNewer("0.1", "0.1.1"))
        assertFalse(UpdateChecker.isNewer("0.1.0", "v0.1.0"))
        assertFalse(UpdateChecker.isNewer("0.2.0", "v0.1.9"))
        assertFalse(UpdateChecker.isNewer("0.1.0", "garbage"))
    }

    private val hour = 60 * 60 * 1000L
    private val release = ReleaseInfo("v0.4.0", "https://example.invalid/v0.4.0")

    /** One check against a cache kept in [cache], counting the calls that reach GitHub. */
    private var cache: String? = null
    private var calls = 0
    private fun check(now: Long, answer: ReleaseInfo? = release, force: Boolean = false) =
        UpdateChecker.latest(cache, now, force, { calls++; answer }, { cache = it })

    @Test fun answerIsReusedForADay() {
        assertEquals(release, check(0))
        assertEquals(release, check(23 * hour))
        assertEquals(1, calls)
        check(24 * hour)
        assertEquals(2, calls)
    }

    @Test fun failureIsNotCached() {
        assertNull(check(0, answer = null))
        assertNull(cache)
        assertEquals(release, check(1))
        assertEquals(2, calls)
    }

    @Test fun failureAfterExpiryIsReportedAsSuch() {
        check(0)
        assertNull(check(25 * hour, answer = null))
    }

    @Test fun forcedCheckAsksAgain() {
        check(0)
        check(1, force = true)
        assertEquals(2, calls)
    }

    @Test fun clockSetBackOrDamagedCacheAsksAgain() {
        check(10 * hour)
        check(0)
        cache = "not json"
        assertEquals(release, check(1))
        assertEquals(3, calls)
    }
}
