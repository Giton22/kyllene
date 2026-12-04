package dev.hermeskotlin.ui.sessions

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import dev.hermeskotlin.core.models.SubscriptionUsage
import dev.hermeskotlin.core.models.SubscriptionWindow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionUsagePollingTest {
    @BeforeTest
    fun mainDispatcher() { Dispatchers.setMain(StandardTestDispatcher()) }

    @AfterTest
    fun resetDispatcher() { Dispatchers.resetMain() }

    @Test
    fun cadencePausesInBackgroundAndStopsOnExit() = runTest {
        val owner = Owner()
        var reads = 0
        val job = backgroundScope.launch {
            pollSubscriptionUsage(owner.lifecycle, null, { reads++; older }) {}
        }
        runCurrent()
        assertEquals(1, reads)
        advanceTimeBy(119_999)
        runCurrent()
        assertEquals(1, reads)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, reads)
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        runCurrent()
        advanceTimeBy(240_000)
        runCurrent()
        assertEquals(2, reads)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        runCurrent()
        assertEquals(3, reads)
        job.cancel()
        runCurrent()
        advanceTimeBy(240_000)
        runCurrent()
        assertEquals(3, reads)
    }

    @Test
    fun failuresKeepLastSuccessButSuccessfulEmptyClearsIt() = runTest {
        var reads = 0
        var shown: List<SubscriptionUsage>? = null
        val job = backgroundScope.launch {
            pollSubscriptionUsage(Owner().lifecycle, null, {
                when (++reads) {
                    1 -> older
                    2 -> error("offline")
                    3 -> emptyList()
                    else -> error("offline after empty")
                }
            }, onError = { error("A background failure must retain the successful answer") }) { shown = it }
        }
        runCurrent()
        assertEquals(older, shown)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(older, shown)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(emptyList(), shown)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(emptyList(), shown)
        job.cancel()
    }

    @Test
    fun initialErrorRemainsFailureAndRetries() = runTest {
        var reads = 0
        var shown: List<SubscriptionUsage>? = null
        var failure: String? = null
        val job = backgroundScope.launch {
            pollSubscriptionUsage(Owner().lifecycle, null, {
                if (++reads == 1) error("offline") else fresh
            }, onError = { failure = it }) { shown = it; failure = null }
        }
        runCurrent()
        assertNull(shown)
        assertEquals("offline", failure)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(fresh, shown)
        assertNull(failure)
        job.cancel()
    }

    @Test
    fun cancelledFailureCannotPublishAnErrorOrEmptySuccess() = runTest {
        val late = CompletableDeferred<Unit>()
        var errors = 0
        var successes = 0
        val job = backgroundScope.launch {
            pollSubscriptionUsage(Owner().lifecycle, null, {
                withContext(NonCancellable) { late.await() }
                error("late failure")
            }, onError = { errors++ }) { successes++ }
        }
        runCurrent()
        job.cancel()
        late.complete(Unit)
        runCurrent()
        assertEquals(0, errors)
        assertEquals(0, successes)
        assertTrue(job.isCancelled)
    }

    @Test
    fun slowReadKeepsDataAndNeverOverlapsAnotherPoll() = runTest {
        var reads = 0
        var shown = older
        val reply = CompletableDeferred<Unit>()
        val job = backgroundScope.launch {
            pollSubscriptionUsage(Owner().lifecycle, older, { reads++; reply.await(); fresh }) { shown = it }
        }
        runCurrent()
        advanceTimeBy(240_000)
        runCurrent()
        assertEquals(1, reads)
        assertEquals(older, shown)
        reply.complete(Unit)
        runCurrent()
        assertEquals(fresh, shown)
        advanceTimeBy(119_999)
        runCurrent()
        assertEquals(1, reads)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, reads)
        job.cancel()
    }

    @Test
    fun manualRestartRetainsDataAndRejectsCancelledLateResult() = runTest {
        val owner = Owner()
        val late = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        var shown = older
        val oldJob = backgroundScope.launch {
            pollSubscriptionUsage(owner.lifecycle, older, {
                withContext(NonCancellable) { late.await() }
                older
            }) { shown = it }
        }
        runCurrent()
        oldJob.cancel()
        val newJob = backgroundScope.launch {
            pollSubscriptionUsage(owner.lifecycle, shown, { reply.await(); fresh }) { shown = it }
        }
        runCurrent()
        assertEquals(older, shown)
        reply.complete(Unit)
        runCurrent()
        assertEquals(fresh, shown)
        late.complete(Unit)
        runCurrent()
        assertEquals(fresh, shown)
        assertTrue(oldJob.isCancelled)
        newJob.cancel()
    }

    @Test
    fun backgroundCancelsInFlightReadAndResumeReadsAgain() = runTest {
        val owner = Owner()
        val late = CompletableDeferred<Unit>()
        var reads = 0
        var shown = fresh
        val job = backgroundScope.launch {
            pollSubscriptionUsage(owner.lifecycle, fresh, {
                if (++reads == 1) { withContext(NonCancellable) { late.await() }; older } else fresh
            }) { shown = it }
        }
        runCurrent()
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        runCurrent()
        late.complete(Unit)
        runCurrent()
        assertEquals(fresh, shown)
        assertEquals(1, reads)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        runCurrent()
        assertEquals(2, reads)
        assertEquals(fresh, shown)
        job.cancel()
    }

    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.STARTED }
    }

    private val older = listOf(SubscriptionUsage("provider", listOf(SubscriptionWindow("Weekly", 20.0))))
    private val fresh = listOf(SubscriptionUsage("provider", listOf(SubscriptionWindow("Weekly", 40.0))))
}
