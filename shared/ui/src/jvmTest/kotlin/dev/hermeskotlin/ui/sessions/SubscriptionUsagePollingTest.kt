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
import kotlinx.coroutines.test.TestScope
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

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionUsagePollingTest {
    @BeforeTest
    fun mainDispatcher() { Dispatchers.setMain(StandardTestDispatcher()) }

    @AfterTest
    fun resetDispatcher() { Dispatchers.resetMain() }

    @Test
    fun slowReadKeepsDataAndCadenceStartsAfterItCompletes() = runTest {
        val reply = CompletableDeferred<Unit>()
        var reads = 0
        var shown = older
        backgroundScope.launch {
            pollSubscriptionUsage(Owner().lifecycle, shown, { reads++; reply.await(); fresh }) { shown = it }
        }
        runCurrent()
        tick(240_000)
        assertEquals(1, reads)
        assertEquals(older, shown)
        reply.complete(Unit)
        runCurrent()
        assertEquals(fresh, shown)
        tick(119_999)
        assertEquals(1, reads)
        tick(1)
        assertEquals(2, reads)
    }

    @Test
    fun initialErrorRetriesAndLaterErrorsKeepLastSuccessIncludingEmpty() = runTest {
        var reads = 0
        var shown: List<SubscriptionUsage>? = null
        val errors = mutableListOf<String>()
        backgroundScope.launch {
            pollSubscriptionUsage(Owner().lifecycle, null, {
                when (++reads) {
                    2 -> older
                    4 -> emptyList()
                    else -> error("offline")
                }
            }, onError = { errors += it }) { shown = it }
        }
        runCurrent()
        assertEquals(null, shown)
        assertEquals(listOf("offline"), errors)
        tick()
        assertEquals(older, shown)
        tick()
        assertEquals(older, shown)
        tick()
        assertEquals(emptyList(), shown)
        tick()
        assertEquals(emptyList(), shown)
        assertEquals(listOf("offline"), errors)
    }

    @Test
    fun backgroundCancelsInFlightReadAndExitStopsPolling() = runTest {
        val owner = Owner()
        val late = CompletableDeferred<Unit>()
        var reads = 0
        var shown = fresh
        val job = backgroundScope.launch {
            pollSubscriptionUsage(owner.lifecycle, shown, {
                if (++reads == 1) { withContext(NonCancellable) { late.await() }; older } else fresh
            }) { shown = it }
        }
        runCurrent()
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        runCurrent()
        late.complete(Unit)
        tick(240_000)
        assertEquals(fresh, shown)
        assertEquals(1, reads)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        runCurrent()
        assertEquals(2, reads)
        job.cancel()
        tick(240_000)
        assertEquals(2, reads)
    }

    @Test
    fun manualRestartKeepsDataAndRejectsCancelledSuccessOrError() = runTest {
        for (fails in listOf(false, true)) {
            val owner = Owner()
            val late = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            var shown = older
            val oldJob = backgroundScope.launch {
                pollSubscriptionUsage(owner.lifecycle, null, {
                    withContext(NonCancellable) { late.await() }
                    if (fails) error("late failure") else older
                }, onError = { error("Cancelled poll published an error") }) { shown = it }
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
            newJob.cancel()
        }
    }

    private fun TestScope.tick(millis: Long = 120_000) {
        advanceTimeBy(millis)
        runCurrent()
    }

    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.STARTED }
    }

    private val older = listOf(SubscriptionUsage("provider", listOf(SubscriptionWindow("Weekly", 20.0))))
    private val fresh = listOf(SubscriptionUsage("provider", listOf(SubscriptionWindow("Weekly", 40.0))))
}
