package com.cortlandwalker.ghettoxide

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

private sealed interface CleanupAction {
    data object QueueCollector : CleanupAction
    data object StartJob : CleanupAction
    data object ObserveView : CleanupAction
}

private data object CleanupEffect

private class CleanupReducer : Reducer<Int, CleanupAction, CleanupEffect>() {
    var cleanupHookCalled = false
    var scopedJobStarted = false
    var scopedJobCancelled = false
    var localCollectorsStarted = 0
    var localCollectorsCancelled = 0
    var viewDetachCalls = 0
    val localSource = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val localValues = mutableListOf<Int>()

    override fun onLoadAction(): CleanupAction? = null

    override suspend fun process(action: CleanupAction) {
        when (action) {
            CleanupAction.QueueCollector -> collectLocalOnce(
                key = "items",
                flow = kotlinx.coroutines.flow.emptyFlow<Int>(),
                onEach = {}
            )

            CleanupAction.StartJob -> launchInScope(key = "live-work") {
                scopedJobStarted = true
                try {
                    awaitCancellation()
                } finally {
                    scopedJobCancelled = true
                }
            }

            CleanupAction.ObserveView -> collectLocalOnce(
                key = "live-view",
                flow = flow {
                    localCollectorsStarted++
                    try {
                        emitAll(localSource)
                    } finally {
                        localCollectorsCancelled++
                    }
                },
                onEach = { localValues += it }
            )
        }
    }

    override fun onViewDetached() {
        viewDetachCalls++
    }

    // Intentionally omits super to verify base cleanup cannot be bypassed.
    override fun onCleared() {
        cleanupHookCalled = true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ReducerCleanupTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `pending collectors are bounded by key and released on clear`() = runTest {
        val reducer = CleanupReducer()
        reducer.testBind(initialState = 0, scope = this)

        reducer.accept(CleanupAction.QueueCollector)
        reducer.accept(CleanupAction.QueueCollector)

        assertThat(reducer.pendingCollectorCount).isEqualTo(1)

        reducer.clear()

        assertThat(reducer.pendingCollectorCount).isEqualTo(0)
        assertThat(reducer.cleanupHookCalled).isTrue()
    }

    @Test
    fun `clear cancels keyed jobs when override does not call super`() = runTest {
        val reducer = CleanupReducer()
        reducer.testBind(initialState = 0, scope = this)

        reducer.accept(CleanupAction.StartJob)
        runCurrent()
        assertThat(reducer.scopedJobStarted).isTrue()

        reducer.clear()
        runCurrent()

        assertThat(reducer.cleanupHookCalled).isTrue()
        assertThat(reducer.scopedJobCancelled).isTrue()
    }

    @Test
    fun `handoff cancels old view collectors while ViewModel work continues until clear`() = runTest {
        val reducer = CleanupReducer().apply { testBind(0, scope = this@runTest) }
        val firstOwner = ActiveViewOwner()
        val secondOwner = ActiveViewOwner()
        try {
            reducer.accept(CleanupAction.ObserveView)
            assertThat(reducer.pendingCollectorCount).isEqualTo(1)
            val first = reducer.attachView(firstOwner)
            reducer.accept(CleanupAction.StartJob)
            runCurrent()
            assertThat(reducer.pendingCollectorCount).isEqualTo(0)
            assertThat(reducer.localCollectorsStarted).isEqualTo(1)
            assertThat(reducer.scopedJobStarted).isTrue()

            val second = reducer.attachView(secondOwner)
            runCurrent()
            assertThat(reducer.localCollectorsCancelled).isEqualTo(1)
            assertThat(first.active.value).isFalse()
            assertThat(second.active.value).isTrue()
            assertThat(reducer.viewDetachCalls).isEqualTo(0)
            assertThat(reducer.scopedJobCancelled).isFalse()

            reducer.accept(CleanupAction.ObserveView)
            runCurrent()
            assertThat(reducer.localCollectorsStarted).isEqualTo(2)
            assertThat(reducer.localSource.tryEmit(11)).isTrue()
            runCurrent()
            assertThat(reducer.localValues).containsExactly(11)

            reducer.clear()
            runCurrent()
            assertThat(second.active.value).isFalse()
            assertThat(reducer.localCollectorsCancelled).isEqualTo(2)
            assertThat(reducer.scopedJobCancelled).isTrue()
            assertThat(reducer.cleanupHookCalled).isTrue()
        } finally {
            reducer.clear()
            firstOwner.destroy()
            secondOwner.destroy()
            runCurrent()
        }
    }

    @Test
    fun `stale attachment close preserves current collectors and current close detaches once`() = runTest {
        val reducer = CleanupReducer().apply { testBind(0, scope = this@runTest) }
        val firstOwner = ActiveViewOwner()
        val secondOwner = ActiveViewOwner()
        try {
            val first = reducer.attachView(firstOwner)
            val second = reducer.attachView(secondOwner)
            reducer.accept(CleanupAction.ObserveView)
            reducer.accept(CleanupAction.StartJob)
            runCurrent()

            first.close()
            runCurrent()
            assertThat(second.active.value).isTrue()
            assertThat(reducer.viewDetachCalls).isEqualTo(0)
            assertThat(reducer.localCollectorsCancelled).isEqualTo(0)
            reducer.accept(CleanupAction.ObserveView)
            runCurrent()
            assertThat(reducer.pendingCollectorCount).isEqualTo(0)
            assertThat(reducer.localCollectorsStarted).isEqualTo(1)
            assertThat(reducer.localSource.tryEmit(7)).isTrue()
            runCurrent()
            assertThat(reducer.localValues).containsExactly(7)

            second.close()
            second.close()
            runCurrent()
            assertThat(second.active.value).isFalse()
            assertThat(reducer.localCollectorsCancelled).isEqualTo(1)
            assertThat(reducer.viewDetachCalls).isEqualTo(1)
            assertThat(reducer.scopedJobCancelled).isFalse()
            assertThat(reducer.localSource.tryEmit(8)).isTrue()
            runCurrent()
            assertThat(reducer.localValues).containsExactly(7)
        } finally {
            reducer.clear()
            firstOwner.destroy()
            secondOwner.destroy()
            runCurrent()
        }
    }

    @Test
    fun `reattaching the same active view reuses its lease and once collector keys`() = runTest {
        val reducer = CleanupReducer().apply { testBind(0, scope = this@runTest) }
        val owner = ActiveViewOwner()
        try {
            val first = reducer.attachView(owner)
            reducer.accept(CleanupAction.ObserveView)
            runCurrent()
            val repeated = reducer.attachView(owner)
            assertThat(repeated).isSameInstanceAs(first)
            reducer.accept(CleanupAction.ObserveView)
            runCurrent()
            assertThat(reducer.localCollectorsStarted).isEqualTo(1)
            assertThat(reducer.localCollectorsCancelled).isEqualTo(0)
            repeated.close()
            runCurrent()
            assertThat(first.active.value).isFalse()
            assertThat(reducer.localCollectorsCancelled).isEqualTo(1)
            assertThat(reducer.viewDetachCalls).isEqualTo(1)
        } finally {
            reducer.clear()
            owner.destroy()
            runCurrent()
        }
    }

    private class ActiveViewOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply {
            currentState = Lifecycle.State.RESUMED
        }
        override val lifecycle: Lifecycle get() = registry

        fun destroy() {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }
}
