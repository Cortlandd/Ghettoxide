package com.cortlandwalker.ghettoxide

import android.os.Bundle
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KClass
import kotlin.reflect.KProperty

/** The logical owner of a Fragment's primary store. */
sealed interface StoreScope {
    data object Fragment : StoreScope
    data class NavigationGraph(val graphId: Int, val key: String? = null) : StoreScope
}

/** Actual Navigation ownership, captured while the graph entry is available. */
class GraphStoreOwner internal constructor(val entry: NavBackStackEntry) {
    internal var controller: NavController? = null
        private set
    internal constructor(entry: NavBackStackEntry, controller: NavController) : this(entry) {
        this.controller = controller
    }
    val owner: NavBackStackEntry = entry
    val arguments: Bundle? = entry.arguments
    val savedStateHandle: SavedStateHandle = entry.savedStateHandle
    val defaultFactory: ViewModelProvider.Factory = entry.defaultViewModelProviderFactory
    val creationExtras: CreationExtras = entry.defaultViewModelCreationExtras
    val extras: CreationExtras get() = creationExtras
}

/** A registered secondary graph store; reading it never chooses a fallback owner. */
class GraphStore<VM : ViewModel> internal constructor(
    internal val graphId: Int,
    private val modelClass: KClass<VM>,
    private val key: String?,
    private val saveState: ((VM, SavedStateHandle) -> Unit)?,
    private val factoryProducer: (GraphStoreOwner) -> ViewModelProvider.Factory,
) : ReadOnlyProperty<Any?, VM> {
    private var boundOwner: GraphStoreOwner? = null
    private var boundValue: VM? = null
    private var saveJob: Job? = null
    val valueOrNull: VM? get() = boundValue
    val value: VM get() = checkNotNull(boundValue) { "Graph store is not ready; access it after onStoreViewCreated" }
    val savedStateHandle: SavedStateHandle
        get() = checkNotNull(boundOwner) { "Graph store is not ready" }.savedStateHandle

    override fun getValue(thisRef: Any?, property: KProperty<*>): VM = value

    internal fun bind(owner: GraphStoreOwner) {
        if (boundValue != null) return
        val provider = ViewModelProvider(owner.owner.viewModelStore, factoryProducer(owner), owner.creationExtras)
        val model = if (key == null) provider[modelClass.java] else provider[key, modelClass.java]
        boundOwner = owner
        boundValue = model
    }

    internal fun saveBoundState() {
        val model = boundValue ?: return
        val owner = boundOwner ?: return
        saveState?.invoke(model, owner.savedStateHandle)
    }

    internal fun observeBoundState(scope: CoroutineScope) {
        if (saveState == null || saveJob != null) return
        val store = boundValue as? StoreViewModel<*, *, *> ?: return
        saveJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.state.collect { saveBoundState() }
        }
    }
}

/** Register once; the Fragment binds this store alongside its primary store. */
inline fun <reified VM : ViewModel> ReducerFragment<*, *, *, *>.graphStore(
    graphId: Int,
    key: String? = null,
    noinline saveState: ((VM, SavedStateHandle) -> Unit)? = null,
    noinline factoryProducer: (GraphStoreOwner) -> ViewModelProvider.Factory,
): GraphStore<VM> = registerGraphStore(graphId, VM::class, key, saveState, factoryProducer)

internal class SavedStoreState(
    val key: String,
    private val save: () -> Bundle,
) : ReadOnlyProperty<Any?, Bundle?> {
    private var restored: Bundle? = null
    override fun getValue(thisRef: Any?, property: KProperty<*>): Bundle? = restored
    fun restore(state: Bundle?) { restored = state?.getBundle(key) }
    fun saveInto(outState: Bundle, ready: Boolean) {
        if (ready) outState.putBundle(key, save())
        else if (restored != null) outState.putBundle(key, restored)
    }
}

/** Entry identity is separate from a graph resource ID, which can have multiple instances. */
internal class StoreNavigationPresentation(
    val fragment: Fragment,
    val controller: NavController,
) {
    fun ownsEntry(minState: Lifecycle.State): Boolean {
        val current = controller.currentBackStackEntry ?: return false
        return fragment.isAdded && fragment.tag == current.id &&
            current.lifecycle.currentState.isAtLeast(minState)
    }

    fun isCurrent(minState: Lifecycle.State): Boolean = !fragment.isHidden && ownsEntry(minState)
}

internal fun Fragment.storeNavigationPresentations(): List<StoreNavigationPresentation> =
    generateSequence(this) { it.parentFragment }.mapNotNull { fragment ->
        val host = fragment.parentFragment as? NavHostFragment ?: return@mapNotNull null
        StoreNavigationPresentation(fragment, host.navController)
    }.toList()
