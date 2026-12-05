package com.swonal.kiosk.ui.history

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PageScopesTest {

    @Test
    fun `a stale page load is cancelled before it can write`() = runTest {
        val parent = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val scopes = PageScopes()
        val written = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()

        scopes.next(parent).launch { gate.await(); written += "old lifter" }
        scopes.next(parent).launch { gate.await(); written += "new lifter" }
        testScheduler.advanceUntilIdle()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("new lifter"), written)
        parent.cancel()
    }

    @Test
    fun `replacing a page leaves the screen scope alive and closing the screen cancels the page`() {
        val parent = CoroutineScope(SupervisorJob())
        val scopes = PageScopes()
        val first = scopes.next(parent)
        val second = scopes.next(parent)
        assertFalse(first.isActive)
        assertTrue(second.isActive)
        assertTrue(parent.isActive)

        parent.cancel()
        assertFalse(second.coroutineContext[Job]!!.isActive)
    }

    @Test
    fun `a failing page load does not cancel the screen`() = runTest {
        val parent = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val page = PageScopes().next(parent)
        val handled = CompletableDeferred<Throwable>()
        CoroutineScope(page.coroutineContext + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> handled.complete(e) })
            .launch { error("load failed") }
        testScheduler.advanceUntilIdle()
        assertTrue(handled.isCompleted)
        assertTrue(page.isActive)
        assertTrue(parent.isActive)
        parent.cancel()
    }
}
