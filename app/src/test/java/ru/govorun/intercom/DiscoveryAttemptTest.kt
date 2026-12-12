package ru.govorun.intercom

import org.junit.Assert.*
import org.junit.Test

class DiscoveryAttemptTest {
    @Test fun permissionFailureWaitsForUserEvenAfterSeveralMinutes() {
        val search=DiscoveryAttempt()
        assertTrue(search.begin(1))
        assertFalse(search.begin(16000))
        search.failed(7,18000)
        assertFalse(search.begin(600000))
        assertEquals(7,search.error)
        search.retry()
        assertTrue(search.begin(600001))
        search.started()
        assertFalse(search.begin(700000))
        assertEquals(0,search.error)
    }
    @Test fun publicationAndSearchRecoverIndependently() {
        val publish=DiscoveryAttempt()
        val browse=DiscoveryAttempt()
        assertTrue(publish.begin(0))
        assertTrue(browse.begin(0))
        publish.failed(7,0)
        browse.failed(3,0)
        assertFalse(browse.begin(500))
        assertTrue(browse.begin(30000))
        browse.started()
        assertEquals(7,publish.error)
        assertFalse(publish.begin(90000))
    }
}
