package io.legado.app.help.search

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchGuardTest {

    @After
    fun tearDown() {
        SearchGuard.resetForTest()
    }

    @Test
    fun `256mb heap with 20000 sources caps to 3`() {
        assertEquals(3, SearchGuard.effectiveConcurrency(256, 20_000, 256L))
    }

    @Test
    fun `default thread count is also capped on 256mb heap`() {
        assertEquals(3, SearchGuard.effectiveConcurrency(8, 20_000, 256L))
    }

    @Test
    fun `one requested thread stays one`() {
        assertEquals(1, SearchGuard.effectiveConcurrency(1, 20_000, 256L))
    }

    @Test
    fun `large heap still caps at source cap for 20000 sources`() {
        assertEquals(4, SearchGuard.effectiveConcurrency(256, 20_000, 1024L))
    }

    @Test
    fun `small source set keeps requested concurrency on large heap`() {
        assertEquals(8, SearchGuard.effectiveConcurrency(8, 800, 1024L))
    }

    @Test
    fun `search session is reference counted and never negative`() {
        assertFalse(SearchGuard.isSearching)
        SearchGuard.enterSearch()
        SearchGuard.enterSearch()
        assertTrue(SearchGuard.isSearching)
        SearchGuard.exitSearch()
        assertTrue(SearchGuard.isSearching)
        SearchGuard.exitSearch()
        assertFalse(SearchGuard.isSearching)
        SearchGuard.exitSearch()
        assertFalse(SearchGuard.isSearching)
    }
}
