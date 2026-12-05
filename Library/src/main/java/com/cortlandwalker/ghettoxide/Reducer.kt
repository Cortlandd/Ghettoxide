package com.cortlandwalker.ghettoxide

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface ReducerViewAttachment : AutoCloseable {
    val active: StateFlow<Boolean>
}

/**
 * Core Reducer abstraction:
 * - Serializes [A]ction processing via a [Mutex] (FIFO semantics).
 * - Mutates immutable [S]tate and emits one-off [E]ffects through hooks bound by [BaseViewModel].
 * - Provides view-lifecycle-bound collection helpers (see [collectLocalOnce]).
 *
 * Implementors typically inject repositories/use-cases and override [process] to handle actions.
 *
 * @param S State type.
 * @param A Action type.
 * @param E Effect type.
 *
 * ### Minimal example
 * ```kotlin
 * data class State(val items: List<Item> = emptyList(), val loading: Boolean = false)
 * sealed interface Action {
 *   data object Load : Action
 *   data class Play(val id: Int) : Action
 * }
 * sealed interface Effect {
 *   data class NavigateToPlayer(val id: Int) : Effect
 * }
 *
 * class MyReducer(private val repo: RoomRepo) : Reducer<State, Action, Effect>() {
 *   override fun onLoadAction(): Action? = Action.Load
 *
 *   override suspend fun process(action: Action) {
 *     when (action) {
 *       Action.Load -> {
 *         // Collect DB flow once per view lifecycle and update state
 *         collectLocalOnce(key = "items", flow = repo.observeItems()) { list ->
 *           state { it.copy(items = list, loading = false) }
 *         }
 *         // Or launch long-lived work in scope:
 *         scope.launch { /* sync work */ }
 *         state { it.copy(loading = true) }
 *       }
 *       is Action.Play -> {
 *         // Emit a navigation one-off, or chain another action
 *         emit(Effect.NavigateToPlayer(action.id))
 *         // Or fire another action serially through the VM queue:
 *         postAction(Action.Load)
 *       }
 *     }
 *   }
 * }
 * ```
 */
abstract class Reducer<S : Any, A : Any, E : Any> {

    // ---------- VM wiring (provided by StoreViewModel.bind) ----------

    /** Read current state. Populated by [bind]. */
    private lateinit var readFn: () -> S

    /** Apply a new state. Populated by [bind]. */
    private lateinit var writeFn: (S) -> Unit

    /** Emit a one-off effect. Populated by [bind]. */
    private lateinit var emitFn: suspend (E) -> Unit

    /** Post an action from within the reducer. Populated by [bind]. */
    private lateinit var postFn: (A) -> Unit

    /** Ensures actions are processed one-at-a-time in order. */
    private val mutex = Mutex()

    /** True once [bind] has been called by the hosting ViewModel. */
    private var isBound = false

    // ---------- Scopes & Lifecycles ----------

    /**
     * Long-lived VM scope (attached by [StoreViewModel]).
     * Use for work that should outlive the Fragment's view (e.g., network, cache sync).
     */
    protected lateinit var scope: CoroutineScope
        private set

    @VisibleForTesting
    fun attachScope(scope: CoroutineScope) {
        this.scope = scope
    }

    /**
     * The current VIEW lifecycle owner. Set by [ReducerFragment] in [ReducerFragment.onViewCreated].
     * May be null before the view is created or after it is destroyed.
     */
    private var viewOwner: LifecycleOwner? = null
    private var viewAttachment: ViewAttachment? = null

    private inner class ViewAttachment(val owner: LifecycleOwner) : ReducerViewAttachment {
        private val isActive = MutableStateFlow(true)
        override val active: StateFlow<Boolean> = isActive.asStateFlow()
        private val ownerScope = owner.lifecycleScope
        private val collectorJob = SupervisorJob(ownerScope.coroutineContext[Job])
        val collectorScope = CoroutineScope(ownerScope.coroutineContext + collectorJob)

        fun invalidate() {
            isActive.value = false
            collectorJob.cancel()
        }

        override fun close() {
            if (viewAttachment !== this) return
            viewAttachment = null
            viewOwner = null
            perViewCollectors.clear()
            invalidate()
            onViewDetached()
        }
    }

    /**
     * Tracks collector keys created for the current view instance to avoid duplicate subscriptions.
     */
    private val perViewCollectors = mutableSetOf<String>()

    /**
     * Queue for [collectLocalOnce] calls invoked before [attachView] is available.
     */
    private data class PendingCollector(
        val key: String,
        val action: (LifecycleOwner) -> Unit
    )

    private val pending = linkedMapOf<String, PendingCollector>()

    @get:VisibleForTesting
    internal val pendingCollectorCount: Int
        get() = pending.size

    /**
     * Long-lived jobs tied to the reducer's ViewModel scope.
     * Keyed jobs are replaced when relaunched to prevent duplicate collectors.
     */
    private val scopedJobs = linkedMapOf<String, Job>()

    // ---------- Binding from StoreViewModel ----------

    /**
     * Bind state/effect hooks and postAction function provided by the owning [StoreViewModel].
     * This is called once during ViewModel init.
     */
    internal fun bind(
        read: () -> S,
        write: (S) -> Unit,
        emit: suspend (E) -> Unit,
        post: (A) -> Unit
    ) {
        readFn = read
        writeFn = write
        emitFn = emit
        postFn = post
        isBound = true
    }

    // ---------- View lifecycle hand-off ----------

    /**
     * Attach the current **view** lifecycle owner so reducer can create per-view collectors.
     * Called from [ReducerFragment.onViewCreated].
     */
    internal fun attachView(owner: LifecycleOwner): ReducerViewAttachment {
        viewAttachment?.let { current ->
            if (current.owner === owner && current.active.value) return current
        }

        val previous = viewAttachment
        val attachment = ViewAttachment(owner)
        viewAttachment = attachment
        viewOwner = owner
        perViewCollectors.clear()
        previous?.invalidate()

        // Flush collectors that were queued before the view existed.
        if (viewAttachment === attachment && pending.isNotEmpty()) {
            val toRun = pending.values.toList()
            pending.clear()
            toRun.forEach { it.action(owner) }
        }
        return attachment
    }

    /**
     * Clear the current view reference and any per-view collector keys.
     * Called when the Fragment/Compose tree owning the reducer view is disposed.
     */
    internal fun detachView() {
        viewAttachment?.close()
    }

    // ---------- State & Effects API ----------

    /**
     * Snapshot of the latest state at the moment of access.
     *
     * This is a convenience wrapper around the internal [read] function and is safe to call
     * from within [process]. It always returns the most recent state, respecting the
     * serialized action processing (mutex) that the reducer runs under.
     *
     * @see [StoreViewModel.state] for observing state reactively from the UI.
     */
    val currentState: S
        get() = read()

    /** Returns the current state (thread-safe via StoreViewModel). */
    private fun read(): S = readFn()

    /**
     * Atomically transforms current state and writes it back.
     * Prefer using immutable state data classes.
     */
    protected fun state(transform: (S) -> S) = writeFn(transform(read()))

    /** Emits a one-off effect. Collect via StoreViewModel.effects. */
    protected suspend fun emit(effect: E) = emitFn(effect)

    /**
     * Post an [action] back into this reducer through the ViewModel's serialized queue.
     * Safe to call from any coroutine/callback.
     *
     * ### Example
     * ```kotlin
     * // Chain another intent after finishing work:
     * postAction(Action.Refresh)
     * ```
     */
    fun postAction(action: A) {
        check(isBound) { "Reducer not bound. Ensure StoreViewModel.bind(...) was called." }
        postFn(action)
    }

    // ---------- Action Processing ----------

    /**
     * Implement action handling here. This is the only place that should mutate state or emit effects.
     * Runs under a [Mutex] to guarantee sequential processing.
     */
    protected abstract suspend fun process(action: A)

    /**
     * Entry point for actions arriving from the ViewModel. Serialized by [mutex].
     *
     * Exposed for testing purposes. In production, always use [Reducer.postAction].
     */
    @VisibleForTesting
    suspend fun accept(action: A) = mutex.withLock { process(action) }

    // ---------- Optional hooks ----------

    /**
     * Optional initial action that will be posted once this [Reducer] is attached
     * to a [ViewModel] scope via `attachScope`.
     *
     * Use this to kick off your first "load" event. Great for db/network calls:
     *
     * ```kotlin
     * override fun onLoadAction(): Action? = Action.Load
     * ```
     *
     * If you don't need any automatic startup behavior, return `null`:
     *
     * ```kotlin
     * override fun onLoadAction(): Action? = null
     * ```
     */
    abstract fun onLoadAction(): A?

    /**
     * Optional action whenever the active presentation enters STARTED, including its first visit.
     * Return an action to start a keyed subscription or check freshness in [process].
     * [ReducerFragment] and [BindReducerLifecycle] deliver these hooks; they do not reload data
     * unless the reducer opts in. [onLoadAction] remains once per store.
     */
    open fun onStartAction(): A? = null

    /**
     * Optional action on every entry into RESUMED while the presentation is active. Return your
     * refresh action here to refresh on first display, foregrounding, and subsequent returns.
     * Choosing this as the load trigger normally means returning null from [onLoadAction] to
     * avoid starting the same request twice. Loading, freshness, and cancellation stay in [process].
     */
    open fun onResumeAction(): A? = null

    /** Optional action when an active RESUMED presentation pauses, hides, or is unbound. */
    open fun onPauseAction(): A? = null

    /**
     * Optional action when an active STARTED presentation stops, hides, or is unbound.
     * Use it to stop presentation-only work; final resource cleanup still belongs in [onCleared].
     */
    open fun onStopAction(): A? = null

    /**
     * Override for view-bound cleanup when the composing/fragment view goes away.
     * Long-lived reducer scope jobs are not cancelled here.
     */
    open fun onViewDetached() {}

    /**
     * Releases framework references and reducer-scope jobs before the owning ViewModel disappears.
     * Base cleanup runs even when a reducer overrides [onCleared] without calling `super`.
     */
    internal fun clear() {
        val attachment = viewAttachment
        viewAttachment = null
        viewOwner = null
        perViewCollectors.clear()
        pending.clear()
        attachment?.invalidate()
        try {
            onCleared()
        } finally {
            cancelAllScopedJobs()
        }
    }

    /**
     * Override to cancel extra jobs or release resources when the owning ViewModel is cleared.
     * The default implementation cancels any keyed jobs launched through [launchInScope].
     */
    open fun onCleared() {
        cancelAllScopedJobs()
    }

    // ---------- VM scope helpers ----------

    /**
     * Launch work in the reducer's long-lived ViewModel scope.
     * If [key] is provided, any previous job for that key is cancelled before relaunching.
     */
    protected fun launchInScope(
        key: String? = null,
        block: suspend CoroutineScope.() -> Unit
    ): Job {
        check(::scope.isInitialized) { "Reducer scope is not attached yet." }

        val previousJob = key?.let {
            synchronized(scopedJobs) { scopedJobs.remove(it) }
        }
        previousJob?.cancel()

        val job = scope.launch(block = block)
        if (key != null) {
            synchronized(scopedJobs) {
                scopedJobs[key] = job
            }
            job.invokeOnCompletion {
                synchronized(scopedJobs) {
                    if (scopedJobs[key] === job) {
                        scopedJobs.remove(key)
                    }
                }
            }
        }
        return job
    }

    /**
     * Cancel previously launched ViewModel-scope work for [key], if any.
     */
    protected fun cancelScopedJob(key: String) {
        val job = synchronized(scopedJobs) { scopedJobs.remove(key) }
        job?.cancel()
    }

    /**
     * Cancel all currently tracked keyed ViewModel-scope jobs.
     */
    protected fun cancelAllScopedJobs() {
        val jobs = synchronized(scopedJobs) {
            scopedJobs.values.toList().also { scopedJobs.clear() }
        }
        jobs.forEach(Job::cancel)
    }

    /**
     * Collect a Flow in the reducer's long-lived ViewModel scope while ensuring only one collector
     * exists for a given [key].
     */
    protected fun <T> collectInScopeLatest(
        key: String,
        flow: Flow<T>,
        onEach: suspend (T) -> Unit,
        onError: suspend (Throwable) -> Unit = {}
    ) {
        launchInScope(key = key) {
            flow
                .catch { onError(it) }
                .collect { onEach(it) }
        }
    }

    // ---------- Flow collection helpers ----------

    /**
     * Collect a [flow] tied to the **VIEW** lifecycle, at most once per [key] for the current view instance.
     * - If called before a view exists, the collector is queued and started when the view attaches.
     * - If called repeatedly with the same [key] for the same view, subsequent calls are ignored.
     *
     * @param key Unique key for this collector within the current view instance.
     * @param flow The Flow to collect.
     * @param minActiveState Minimum lifecycle state required to keep collecting (default: STARTED).
     * @param onEach Called for each emission.
     * @param onError Called if the upstream Flow throws, before completion; default no-op.
     */
    protected fun <T> collectLocalOnce(
        key: String,
        flow: Flow<T>,
        minActiveState: Lifecycle.State = Lifecycle.State.STARTED,
        onEach: suspend (T) -> Unit,
        onError: suspend (Throwable) -> Unit = {}
    ) {
        val runWithOwner: (LifecycleOwner) -> Unit = { owner ->
            val attachment = viewAttachment
            if (attachment != null && attachment.owner === owner && attachment.active.value &&
                perViewCollectors.add(key)) {
                attachment.collectorScope.launch {
                    owner.lifecycle.repeatOnLifecycle(minActiveState) {
                        flow
                            .catch { onError(it) }
                            .collect { onEach(it) }
                    }
                }
            }
        }

        val owner = viewOwner
        if (owner == null) {
            pending.putIfAbsent(key, PendingCollector(key, runWithOwner))
        } else {
            runWithOwner(owner)
        }
    }
}

/**
 * Binds a [Reducer] for unit testing.
 *
 * - A simple state container is created, initialized with [initialState].
 * - The reducer's `scope` is a [CoroutineScope] with an `Unconfined` dispatcher.
 * - Emitted effects and posted actions can be optionally collected.
 *
 * ### Example
 * ```kotlin
 * @Test
 * fun `my test`() = runTest {
 *   val reducer = MyReducer()
 *   reducer.testBind(
 *       initialState = State(loading = true),
 *       scope = this
 *   )
 *
 *   reducer.accept(Action.LoadFinished)
 *
 *   assertThat(reducer.currentState.loading).isFalse()
 * }
 * ```
 */
fun <S : Any, A : Any, E : Any> Reducer<S, A, E>.testBind(
    initialState: S,
    effects: MutableList<E>? = null,
    postedActions: MutableList<A>? = null,
    scope: CoroutineScope? = null
) {
    var state = initialState
    bind(
        read = { state },
        write = { newState -> state = newState },
        emit = { effects?.add(it) },
        post = { postedActions?.add(it) }
    )
    this.attachScope(scope ?: CoroutineScope(Dispatchers.Unconfined))
}
