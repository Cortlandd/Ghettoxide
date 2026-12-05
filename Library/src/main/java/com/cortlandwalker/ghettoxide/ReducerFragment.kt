package com.cortlandwalker.ghettoxide

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hierarchy
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KClass

/**
 * Base Fragment that wires a [Reducer] into a [StoreViewModel] and
 * collects **one-off effects** with the **VIEW** lifecycle.
 *
 * Keeps feature Fragments minimal: render state and forward UI events via [reducer].
 *
 * @param S State type
 * @param A Action type
 * @param E Effect type
 * @param R Reducer type
 *
 * ### Example
 * ```kotlin
 * @AndroidEntryPoint
 * class TodoFragment : ReducerFragment<TodoState, TodoAction, TodoEffect, TodoReducer>() {
 *
 *     @Inject override lateinit var reducer: TodoReducer
 *     override val initialState = TodoState()
 *
 *     override fun onEffect(effect: TodoEffect) {
 *         // ... handle one-off effects
 *     }
 *
 *     override fun onCreateView(
 *         inflater: LayoutInflater,
 *         container: ViewGroup?,
 *         savedInstanceState: Bundle?
 *     ): View = ComposeView(requireContext()).apply {
 *         setContent {
 *             ReducerContent { state, reducer ->
 *                 TodoScreen(state = state, onAction = reducer::postAction)
 *             }
 *         }
 *     }
 * }
 * ```
 */
abstract class ReducerFragment<S : Any, A : Any, E : Any, R : Reducer<S, A, E>> : Fragment() {

    /**
     * Reducer provided by the Fragment. This reference is re-aligned to the
     * ViewModel-owned reducer instance during store initialization to survive config changes.
     */
    abstract var reducer: R

    /** Initial State for the screen. */
    protected abstract val initialState: S

    protected open val storeScope: StoreScope = StoreScope.Fragment
    private var primaryOwner: GraphStoreOwner? = null
    protected val storeSavedStateHandle: SavedStateHandle
        get() = checkNotNull(primaryOwner) { "Primary graph store is not ready" }.savedStateHandle
    protected val storeGraphArguments: Bundle?
        get() = checkNotNull(primaryOwner) { "Primary graph store is not ready" }.arguments
    private val graphStores = mutableListOf<GraphStore<*>>()
    private val restoredStoreStates = mutableListOf<SavedStoreState>()
    private var registrationClosed = false
    private var boundStore: StoreViewModel<S, A, E>? = null
    private var primarySaveJob: Job? = null
    private val observedControllers = mutableSetOf<NavController>()
    private val observedLifecycles = mutableSetOf<Lifecycle>()
    private val navigationChanged = NavController.OnDestinationChangedListener { _, _, _ -> refreshStores() }
    private val lifecycleChanged = LifecycleEventObserver { owner, event -> onObservedLifecycleChanged(owner, event) }
    private var refreshing = false
    private var refreshAgain = false
    private val mutableStoresReady = MutableStateFlow(false)
    internal val storesReady: StateFlow<Boolean> = mutableStoresReady.asStateFlow()
    private val presentationActive = MutableStateFlow(false)
    private val effectOwnerActive = MutableStateFlow(false)
    private val attachmentActive = MutableStateFlow(false)

    private inner class StoreView(val view: View, val savedState: Bundle?, val owner: LifecycleOwner) {
        var notified = false
        var attachment: ReducerViewAttachment? = null
        var attachmentObserver: Job? = null
        var lifecycleBinding: ReducerLifecycleBinding<S, A, E>? = null
    }
    private var storeView: StoreView? = null
    private val primaryUsesGraphScope: Boolean get() = storeScope is StoreScope.NavigationGraph
    private val hasGraphBindings: Boolean get() = primaryUsesGraphScope || graphStores.isNotEmpty()

    @PublishedApi
    internal fun <VM : ViewModel> registerGraphStore(
        graphId: Int,
        modelClass: KClass<VM>,
        key: String?,
        saveState: ((VM, SavedStateHandle) -> Unit)?,
        factoryProducer: (GraphStoreOwner) -> ViewModelProvider.Factory,
    ): GraphStore<VM> {
        check(!registrationClosed) { "Register graph stores when declaring Fragment properties, before onCreate" }
        return GraphStore(graphId, modelClass, key, saveState, factoryProducer).also(graphStores::add)
    }

    protected fun savedStoreState(key: String = "screenState", save: () -> Bundle): ReadOnlyProperty<Any?, Bundle?> {
        check(!registrationClosed) { "Register saved store state before onCreate" }
        check(restoredStoreStates.none { it.key == key }) { "Saved store state key '$key' is already registered" }
        return SavedStoreState(key, save).also(restoredStoreStates::add)
    }

    protected open fun onSaveGraphStoreState(state: S, handle: SavedStateHandle) {}
    protected open fun onStoreViewCreated(view: View, savedInstanceState: Bundle?) {}

    /**
     * Publicly exposed read-only [StateFlow] of the current state.
     * Observe in Compose with `collectAsStateWithLifecycle` or in Fragments with `lifecycleScope`.
     */
    val state: StateFlow<S>
        get() = (boundStore ?: vm).state

    /** StoreViewModel owns the "real" reducer that's bound and survives rotation. */
    private val defaultVm: StoreViewModel<S, A, E> by lazy {
        val scope = storeScope
        val owner = if (scope is StoreScope.NavigationGraph) checkNotNull(primaryOwner) {
            "Primary graph store is not ready; render with ReducerContent or use onStoreViewCreated"
        } else null
        val provider = if (owner == null) ViewModelProvider(this, StoreViewModel.factory(initialState, reducer))
            else ViewModelProvider(owner.owner.viewModelStore, StoreViewModel.factory(initialState, reducer), owner.creationExtras)
        @Suppress("UNCHECKED_CAST")
        (if (scope is StoreScope.NavigationGraph && scope.key != null) provider[scope.key, StoreViewModel::class.java]
        else provider[StoreViewModel::class.java]) as StoreViewModel<S, A, E>
    }
    protected open val vm: StoreViewModel<S, A, E> get() = defaultVm

    /**
     * Opt out when the primary store owner is unavailable during viewless Fragment creation.
     * Deferred stores initialize in [onViewCreated]. Call [initializeStore] earlier if
     * [onCreateView] needs the bound reducer or state.
     */
    protected open val initializeStoreOnCreate: Boolean = true

    private var storeInitialized = false
    /** Reports binding without accessing the primary store or its owner. */
    protected val isStoreInitialized: Boolean get() = storeInitialized

    /** Reuses the actual primary store and aligns the injected reducer with its retained owner. */
    protected fun initializeStore() {
        if (storeInitialized) return
        val scope = storeScope
        if (scope is StoreScope.NavigationGraph && primaryOwner == null) {
            primaryOwner = resolveGraphOwner(scope.graphId) ?: return
        }
        val store = vm
        @Suppress("UNCHECKED_CAST")
        reducer = store.reducer as R
        boundStore = store
        storeInitialized = true
    }

    /**
     * Handle one-off effects (navigation, snackbars, etc.). Collected with the **VIEW** lifecycle.
     */
    protected open fun onEffect(effect: E) {}

    /** Override with RESUMED when a retained offscreen Fragment remains STARTED. */
    protected open val effectMinActiveState: Lifecycle.State = Lifecycle.State.STARTED

    /**
     * Optional presentation gate for the single primary effect collector. A retained tab host
     * can supply a StateFlow that becomes false while hidden or covered by a child destination.
     * This stops collection, not reducer jobs. Non-replayed effects emitted while inactive are
     * dropped; results that must survive inactivity belong in state until acknowledged.
     */
    protected open val effectCollectionEnabled: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

    /**
     * Host visibility gate for reducer start/resume/pause/stop actions. False pauses and stops
     * the presentation without destroying its view; true re-enters its current view lifecycle.
     * Supply the same host-owned flow to [effectCollectionEnabled] when effects should also pause.
     * This gate is independent so apps can choose lifecycle and effect policies separately.
     */
    protected open val reducerLifecycleEnabled: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registrationClosed = true
        restoredStoreStates.forEach { it.restore(savedInstanceState) }
        watchLifecycle(lifecycle)
        refreshStores()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        val ready = allStoresBound()
        restoredStoreStates.forEach { it.saveInto(outState, ready) }
        if (ready) {
            val store = boundStore
            primaryOwner?.let { if (store != null) onSaveGraphStoreState(store.state.value, it.savedStateHandle) }
            graphStores.forEach { it.saveBoundState() }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        storeView = StoreView(view, savedInstanceState, viewLifecycleOwner)
        refreshStores()
    }

    override fun onStart() { super.onStart(); refreshStores() }
    override fun onResume() { super.onResume(); refreshStores() }
    override fun onHiddenChanged(hidden: Boolean) { super.onHiddenChanged(hidden); refreshStores() }

    private fun allStoresBound() = storeInitialized && graphStores.all { it.valueOrNull != null }

    private fun watchLifecycle(lifecycle: Lifecycle) {
        if (lifecycle.currentState == Lifecycle.State.DESTROYED) return
        if (observedLifecycles.add(lifecycle)) lifecycle.addObserver(lifecycleChanged)
    }

    private fun onObservedLifecycleChanged(owner: LifecycleOwner, event: Lifecycle.Event) {
        if (event == Lifecycle.Event.ON_DESTROY) {
            observedLifecycles.remove(owner.lifecycle)
            owner.lifecycle.removeObserver(lifecycleChanged)
        }
        refreshStores()
    }

    private fun navigationPresentations(): List<StoreNavigationPresentation> {
        if (!hasGraphBindings) return emptyList()
        return storeNavigationPresentations().also { presentations -> presentations.forEach {
            if (observedControllers.add(it.controller)) it.controller.addOnDestinationChangedListener(navigationChanged)
            watchLifecycle(it.fragment.lifecycle)
            it.controller.currentBackStackEntry?.takeIf { entry -> entry.id == it.fragment.tag }
                ?.let { entry -> watchLifecycle(entry.lifecycle) }
        } }
    }

    private fun isCurrentPresentation(minState: Lifecycle.State): Boolean =
        !primaryUsesGraphScope || (isAdded && !isHidden && storeNavigationPresentations().all { it.isCurrent(minState) })

    /** Accepted graph completions belong to its current screen even if a higher host is covered. */
    private fun isCurrentEffectOwner(minState: Lifecycle.State): Boolean {
        if (!primaryUsesGraphScope) return true
        val controller = primaryOwner?.controller ?: return false
        val presentations = storeNavigationPresentations()
        val ownerIndex = presentations.indexOfFirst { it.controller === controller }
        return isAdded && ownerIndex >= 0 && presentations.take(ownerIndex + 1).all { it.ownsEntry(minState) }
    }

    private fun resolveGraphOwner(graphId: Int): GraphStoreOwner? {
        val presentations = navigationPresentations()
        check(presentations.isNotEmpty() || !isAdded) {
            "Graph-scoped stores require a NavHostFragment ancestor for ${javaClass.name}"
        }
        if (presentations.isEmpty() || !isAdded || isHidden ||
            presentations.any { !it.isCurrent(Lifecycle.State.CREATED) }) return null
        val controller = presentations.firstOrNull { presentation ->
            presentation.controller.currentDestination?.hierarchy?.any { it.id == graphId } == true
        }?.controller
        checkNotNull(controller) { "Graph $graphId does not own the current navigation destination for ${javaClass.name}" }
        val entry = try {
            controller.getBackStackEntry(graphId)
        } catch (_: IllegalArgumentException) {
            return null // Navigation has not installed/restored this real graph owner yet.
        }
        watchLifecycle(entry.lifecycle)
        if (!entry.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED) || !entry.savedStateRegistry.isRestored) return null
        return GraphStoreOwner(entry, controller)
    }

    private fun refreshStores() {
        if (!registrationClosed || lifecycle.currentState == Lifecycle.State.DESTROYED) return
        storeView?.let(::updateLifecycleActivity)
        effectOwnerActive.value = isCurrentEffectOwner(Lifecycle.State.STARTED)
        if (refreshing) { refreshAgain = true; return }
        refreshing = true
        try {
            do {
                refreshAgain = false
                navigationPresentations()
                if (!storeInitialized && (initializeStoreOnCreate || storeView != null || storeScope is StoreScope.NavigationGraph)) {
                    initializeStore()
                }
                graphStores.filter { it.valueOrNull == null }.forEach { store ->
                    resolveGraphOwner(store.graphId)?.let(store::bind)
                }
                if (allStoresBound()) {
                    observeSavedState()
                    storeView?.let(::prepareStoreView)
                }
                presentationActive.value = isCurrentPresentation(Lifecycle.State.STARTED)
                effectOwnerActive.value = isCurrentEffectOwner(Lifecycle.State.STARTED)
                storeView?.let(::updateLifecycleActivity)
            } while (refreshAgain)
        } finally {
            refreshing = false
        }
    }

    private fun observeSavedState() {
        val store = boundStore ?: return
        val owner = primaryOwner
        if (owner != null && primarySaveJob == null) {
            primarySaveJob = lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                store.state.collect { onSaveGraphStoreState(store.state.value, owner.savedStateHandle) }
            }
        }
        graphStores.forEach { it.observeBoundState(lifecycleScope) }
    }

    private fun prepareStoreView(presentation: StoreView) {
        if (isCurrentPresentation(Lifecycle.State.CREATED) && presentation.attachment?.active?.value != true) {
            presentation.attachmentObserver?.cancel()
            val attachment = reducer.attachView(presentation.owner)
            presentation.attachment = attachment
            attachmentActive.value = attachment.active.value
            presentation.attachmentObserver = presentation.owner.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                attachment.active.collect {
                    attachmentActive.value = it
                    updateLifecycleActivity(presentation)
                }
            }
        }
        if (!presentation.notified) {
            presentation.notified = true
            onStoreViewCreated(presentation.view, presentation.savedState)
            if (storeView !== presentation || presentation.owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
            presentationActive.value = isCurrentPresentation(Lifecycle.State.STARTED)
            effectOwnerActive.value = isCurrentEffectOwner(Lifecycle.State.STARTED)
            bindViewCollectors(presentation)
        }
        // Compose can attach before onViewCreated. Do not render before the ready hook.
        if (storeView === presentation && presentation.owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
            mutableStoresReady.value = true
        }
    }

    private fun ownsLifecycle(presentation: StoreView): Boolean =
        storeView === presentation && viewLifecycleOwnerLiveData.value === presentation.owner &&
            reducerLifecycleEnabled.value && presentation.attachment?.active?.value == true &&
            isCurrentPresentation(Lifecycle.State.STARTED)

    private fun updateLifecycleActivity(presentation: StoreView) {
        presentation.lifecycleBinding?.setActive(ownsLifecycle(presentation))
    }

    private fun bindViewCollectors(presentation: StoreView) {
        val store = checkNotNull(boundStore)
        val owner = presentation.owner
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(effectMinActiveState) {
                combine(effectCollectionEnabled, effectOwnerActive, attachmentActive) { enabled, current, attached ->
                    enabled && current && attached
                }.collectLatest { active ->
                    if (active) store.effects.collect { effect ->
                        // A queued event can outlive a StateFlow gate update. Recheck actual ownership.
                        if (storeView === presentation && viewLifecycleOwnerLiveData.value === owner &&
                            effectCollectionEnabled.value && presentation.attachment?.active?.value == true &&
                            isCurrentEffectOwner(Lifecycle.State.STARTED)) onEffect(effect)
                    }
                }
            }
        }
        owner.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val binding = ReducerLifecycleBinding(reducer, owner.lifecycle)
            presentation.lifecycleBinding = binding
            try {
                binding.attach(ownsLifecycle(presentation))
                combine(reducerLifecycleEnabled, presentationActive, attachmentActive) { enabled, current, attached ->
                    enabled && current && attached
                }.collect { binding.setActive(it && ownsLifecycle(presentation)) }
            } finally {
                binding.close()
                if (presentation.lifecycleBinding === binding) presentation.lifecycleBinding = null
            }
        }
    }

    override fun onDestroyView() {
        mutableStoresReady.value = false
        val presentation = storeView
        storeView = null
        presentation?.lifecycleBinding?.setActive(false)
        presentation?.attachmentObserver?.cancel()
        presentation?.attachment?.close()
        attachmentActive.value = false
        super.onDestroyView()
    }

    override fun onDestroy() {
        observedControllers.forEach { it.removeOnDestinationChangedListener(navigationChanged) }
        observedLifecycles.forEach { it.removeObserver(lifecycleChanged) }
        observedControllers.clear()
        observedLifecycles.clear()
        super.onDestroy()
    }
}

/**
 * Backward-compat alias. Prefer [ReducerFragment].
 */
typealias FragmentReducer<S, A, E, R> = ReducerFragment<S, A, E, R>
