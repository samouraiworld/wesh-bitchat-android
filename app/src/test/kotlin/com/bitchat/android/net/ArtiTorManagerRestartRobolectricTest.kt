package com.bitchat.android.net

import android.app.Application
import com.bitchat.android.util.AppConstants
import info.guardianproject.arti.ArtiLogListener
import info.guardianproject.arti.ArtiNativeApi
import info.guardianproject.arti.ArtiProxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class ArtiTorManagerRestartRobolectricTest {

    private val application: Application = RuntimeEnvironment.getApplication()

    /**
     * Records native proxy lifecycle calls. Supports failing initial starts, advancing an
     * injected monotonic clock during native teardown, and pausing a specific stop call to
     * coordinate concurrent `applyMode(OFF)` assertions.
     */
    private class FakeNative(
        private var failFirstStarts: Int = 0,
        private val stopSimulatedMs: Long = 0L,
        private val monotonicOffsetMs: AtomicLong = AtomicLong(0L),
        private val pauseOnStopCall: Int? = null,
        private val stopEntered: CountDownLatch? = null,
        private val releaseStop: CountDownLatch? = null,
        private val onSubsequentStop: CountDownLatch? = null
    ) : ArtiNativeApi {
        var startCalls = 0
            private set
        var running = false
            private set
        private val stopCalls = AtomicInteger(0)

        override fun setLogCallback(callback: ArtiLogListener) = Unit

        override fun generation() = 0L

        override fun initialize(dataDir: String, generation: Long): Int {
            startCalls++
            if (failFirstStarts > 0) {
                failFirstStarts--
                return -1
            }
            return 0
        }

        override fun startSocksProxyWithAuth(port: Int, username: String, password: String): Int {
            running = true
            return 0
        }

        override fun stop(): Int {
            val call = stopCalls.incrementAndGet()
            if (startCalls > 0 && stopSimulatedMs > 0L) {
                monotonicOffsetMs.addAndGet(stopSimulatedMs)
            }
            if (pauseOnStopCall != null && call == pauseOnStopCall) {
                stopEntered?.countDown()
                releaseStop?.await(5, TimeUnit.SECONDS)
            } else if (pauseOnStopCall != null && call > pauseOnStopCall) {
                onSubsequentStop?.countDown()
            }
            running = false
            return 0
        }
    }

    @Test
    fun `failed start is retried and brings tor back up`() = withManager(
        native = FakeNative(failFirstStarts = 1)
    ) { manager, native, _ ->
        manager.applyMode(application, TorMode.ON)

        advanceUntilIdle()

        assertEquals(2, native.startCalls)
        assertTrue(native.running)
        assertEquals(TorMode.ON, manager.statusFlow.value.mode)
        assertTrue(manager.statusFlow.value.running)
    }

    @Test
    fun `silent bootstrap restarts tor instead of leaving it stopped`() = withManager { manager, native, _ ->
        manager.applyMode(application, TorMode.ON)
        assertEquals(1, native.startCalls)

        manager.makeBootstrapLookInactive()
        advanceUntilIdle()

        assertEquals(2, native.startCalls)
        assertTrue(native.running)
        assertEquals(TorMode.ON, manager.statusFlow.value.mode)
    }

    @Test
    fun `turning tor off during an automatic restart leaves tor stopped`() = withManager { manager, native, _ ->
        manager.applyMode(application, TorMode.ON)
        manager.makeBootstrapLookInactive()

        // Turn Tor off during the restart's backoff, after the stop wait and before Arti restarts.
        advanceTimeBy(MID_RESTART_BACKOFF_MS)
        runCurrent()
        assertFalse("restart should have stopped the proxy", native.running)
        val off = launch { manager.applyMode(application, TorMode.OFF) }

        advanceUntilIdle()
        off.join()

        assertEquals(1, native.startCalls)
        assertFalse(native.running)
        assertEquals(TorMode.OFF, manager.statusFlow.value.mode)
        assertEquals(ArtiTorManager.TorState.OFF, manager.statusFlow.value.state)
        assertNull(manager.currentSocksAddress())
        assertFalse(manager.isProxyEnabled())
    }

    @Test
    fun `requestOff during an automatic restart backoff cancels restart cleanly`() = withManager { manager, native, _ ->
        manager.applyMode(application, TorMode.ON)
        manager.makeBootstrapLookInactive()

        advanceTimeBy(MID_RESTART_BACKOFF_MS)
        runCurrent()
        assertFalse("restart should have stopped the proxy", native.running)

        manager.requestOff()
        advanceUntilIdle()

        assertEquals(1, native.startCalls)
        assertFalse(native.running)
        assertNull(manager.currentSocksAddress())
        assertFalse(manager.isProxyEnabled())
    }

    @Test
    fun `stopArtiAndWait deducts native stop duration so stalled OFF stays within single stop budget`() {
        val simulatedStopMs = 2_500L
        val monotonicOffset = AtomicLong(0L)
        withManager(
            native = FakeNative(stopSimulatedMs = simulatedStopMs, monotonicOffsetMs = monotonicOffset),
            stopTimeoutMs = AppConstants.Tor.STOP_TIMEOUT_MS,
            monotonicOffsetMs = monotonicOffset
        ) { manager, native, offset ->
            manager.applyMode(application, TorMode.ON)
            manager.makeBootstrapLookInactive()

            // Fire the inactivity watchdog so restart enters stopArtiAndWait().
            advanceTimeBy(AppConstants.Tor.INACTIVITY_TIMEOUT_MS + 10L)
            runCurrent()

            val offVirtualStart = testScheduler.currentTime
            val offsetAtOffStart = offset.get()
            val off = launch { manager.applyMode(application, TorMode.OFF) }
            advanceUntilIdle()
            off.join()

            val virtualWaitMs = testScheduler.currentTime - offVirtualStart
            val combinedElapsedMs = virtualWaitMs + offsetAtOffStart
            assertTrue(
                "transition wait ${virtualWaitMs}ms did not deduct ${simulatedStopMs}ms native stop",
                virtualWaitMs < AppConstants.Tor.STOP_TIMEOUT_MS - 2_000L
            )
            assertTrue(
                "combined stop ${combinedElapsedMs}ms exceeded single stop budget",
                combinedElapsedMs <= AppConstants.Tor.STOP_TIMEOUT_MS + STOP_SETTLE_DELAY_MS &&
                    combinedElapsedMs < ArtiTorControl.STOP_TIMEOUT_MS
            )
            assertEquals(1, native.startCalls)
            assertFalse(native.running)
            assertEquals(TorMode.OFF, manager.statusFlow.value.mode)
            assertEquals(ArtiTorManager.TorState.OFF, manager.statusFlow.value.state)
            assertNull(manager.currentSocksAddress())
        }
    }

    @Test
    fun `applyMode OFF arriving while Phase 1 native stop is in flight ends stopped without second transition wait`() = runBlocking {
        val stopEntered = CountDownLatch(1)
        val offStopSeen = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val native = FakeNative(
            failFirstStarts = 1,
            pauseOnStopCall = 1,
            stopEntered = stopEntered,
            releaseStop = releaseStop,
            onSubsequentStop = offStopSeen
        )
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val manager = ArtiTorManager(
            newProxy = { app, listener -> ArtiProxy(app, listener, native) },
            stopTimeoutMs = 3_000L,
            appScope = scope,
            ioDispatcher = Dispatchers.IO,
            modeFlow = MutableStateFlow(TorMode.OFF),
            completePendingWipe = { true }
        ).apply { init(application) }

        try {
            manager.applyMode(application, TorMode.ON)
            assertTrue("Phase 1 restart should enter native stop", stopEntered.await(10, TimeUnit.SECONDS))

            val offStartedNanos = System.nanoTime()
            val offJob = launch(Dispatchers.IO) { manager.applyMode(application, TorMode.OFF) }
            // Deterministic barrier: applyMode(OFF) invokes stopNative() right after setting desiredMode = OFF.
            assertTrue("applyMode(OFF) should reach eager native stop", offStopSeen.await(5, TimeUnit.SECONDS))
            releaseStop.countDown()
            offJob.join()
            val offElapsedMs = (System.nanoTime() - offStartedNanos) / 1_000_000L

            assertTrue(
                "applyMode(OFF) took ${offElapsedMs}ms; missing Phase 1 resetToOff() would wait ~6200ms",
                offElapsedMs < 4_500L
            )
            assertEquals(1, native.startCalls)
            assertFalse(native.running)
            assertEquals(TorMode.OFF, manager.statusFlow.value.mode)
            assertEquals(ArtiTorManager.TorState.OFF, manager.statusFlow.value.state)
            assertNull(manager.currentSocksAddress())
        } finally {
            releaseStop.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `manual OFF then ON during restart backoff does not let old restart start twice`() = withManager { manager, native, _ ->
        manager.applyMode(application, TorMode.ON)
        manager.makeBootstrapLookInactive()

        advanceTimeBy(MID_RESTART_BACKOFF_MS)
        runCurrent()
        assertFalse(native.running)

        manager.applyMode(application, TorMode.OFF)
        manager.applyMode(application, TorMode.ON)
        advanceUntilIdle()

        assertEquals(2, native.startCalls)
        assertTrue(native.running)
        assertEquals(TorMode.ON, manager.statusFlow.value.mode)
    }

    private fun withManager(
        native: FakeNative = FakeNative(),
        stopTimeoutMs: Long = TEST_STOP_TIMEOUT_MS,
        monotonicOffsetMs: AtomicLong = AtomicLong(0L),
        body: suspend TestScope.(ArtiTorManager, FakeNative, AtomicLong) -> Unit
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val manager = ArtiTorManager(
            newProxy = { app, listener -> ArtiProxy(app, listener, native) },
            stopTimeoutMs = stopTimeoutMs,
            appScope = scope,
            ioDispatcher = dispatcher,
            modeFlow = MutableStateFlow(TorMode.OFF),
            completePendingWipe = { true },
            monotonicMillis = { testScheduler.currentTime + monotonicOffsetMs.get() }
        ).apply { init(application) }
        try {
            body(manager, native, monotonicOffsetMs)
        } finally {
            scope.cancel()
        }
    }

    /** Backdates Arti's last log line, because the watchdog compares it against the wall clock. */
    private fun ArtiTorManager.makeBootstrapLookInactive() {
        val field = ArtiTorManager::class.java.getDeclaredField("lastLogTime")
        field.isAccessible = true
        (field.get(this) as AtomicLong).set(0L)
    }

    private companion object {
        const val TEST_STOP_TIMEOUT_MS = 50L
        const val STOP_SETTLE_DELAY_MS = 200L
        const val MID_RESTART_BACKOFF_MS =
            AppConstants.Tor.INACTIVITY_TIMEOUT_MS +
                TEST_STOP_TIMEOUT_MS +
                STOP_SETTLE_DELAY_MS +
                AppConstants.Tor.RESTART_DELAY_MS / 2
    }
}
