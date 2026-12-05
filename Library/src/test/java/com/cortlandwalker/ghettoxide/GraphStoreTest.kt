package com.cortlandwalker.ghettoxide

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavOptions
import androidx.navigation.Navigator
import androidx.navigation.createGraph
import androidx.navigation.fragment.FragmentNavigator
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.fragment.fragment
import androidx.navigation.navOptions
import androidx.navigation.navigation
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GraphStoreTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: ActivityController<GraphStoreActivity>
    private val host get() = activity.get().host
    private val nav get() = host.navController

    @Before fun launch() {
        GraphStoreProbe.failSecondaryFactory = false
        activity = Robolectric.buildActivity(GraphStoreActivity::class.java).setup()
        idle()
    }
    @After fun close() { activity.pause().stop().destroy() }

    @Test fun `absent graph waits and preserves an untouched snapshot across two cold restores`() {
        nav.navigate(FlowGraph)
        val entryId = nav.currentBackStackEntry!!.id
        assertThat(nav.popBackStack(Home, false, true)).isTrue()
        val opaque = Bundle().apply { putString("opaque", "keep"); putInt("value", 41); putIntArray("lanes", intArrayOf(8, 9)) }
        val original = GraphStoreProbe().apply { suppliedState = Bundle().apply { putBundle("screenState", opaque) } }
        add(original, entryId, Lifecycle.State.CREATED)
        assertThat(original.ready).isFalse()
        assertThat(original.initialReads).isEqualTo(0)
        repeat(2) {
            val saved = Bundle()
            activity.pause().saveInstanceState(saved).stop().destroy()
            activity = Robolectric.buildActivity(GraphStoreActivity::class.java).setup(saved)
            idle()
            val restored = host.childFragmentManager.findFragmentByTag(entryId) as GraphStoreProbe
            assertThat(restored.ready).isFalse()
            assertThat(restored.initialReads).isEqualTo(0)
            assertThat(restored.snapshotSaves).isEqualTo(0)
            assertThat(restored.restoredSnapshot?.getString("opaque")).isEqualTo("keep")
            assertThat(restored.restoredSnapshot?.getIntArray("lanes")).asList().containsExactly(8, 9).inOrder()
        }
        val restored = host.childFragmentManager.findFragmentByTag(entryId) as GraphStoreProbe
        nav.navigate(FlowGraph, null, navOptions { restoreState = true })
        assertThat(nav.currentBackStackEntry?.id).isEqualTo(entryId)
        host.childFragmentManager.beginTransaction().setMaxLifecycle(restored, Lifecycle.State.RESUMED).commitNow()
        idle()
        assertThat(restored.ready).isTrue()
        assertThat(restored.state.value).isEqualTo(41)
        assertThat(restored.hookCalls).isEqualTo(1)
        assertThat(restored.secondaryBinding.valueOrNull).isNotNull()
    }

    @Test fun `an unbound saved fragment cannot acquire a newer instance of the same graph`() {
        nav.navigate(FlowGraph, Bundle().apply { putString("flow", "A") })
        val originalEntry = nav.currentBackStackEntry!!.id
        nav.popBackStack(Home, false, true)
        nav.navigate(FlowGraph, Bundle().apply { putString("flow", "B") })
        val replacementEntry = nav.currentBackStackEntry!!.id
        assertThat(replacementEntry).isNotEqualTo(originalEntry)
        val original = add(GraphStoreProbe(), originalEntry, Lifecycle.State.CREATED)
        assertThat(original.ready).isFalse()
        assertThat(original.initialReads).isEqualTo(0)
        assertThat(original.secondaryBinding.valueOrNull).isNull()
        nav.popBackStack(Home, false, false)
        nav.navigate(FlowGraph, null, navOptions { restoreState = true })
        host.childFragmentManager.beginTransaction().setMaxLifecycle(original, Lifecycle.State.RESUMED).commitNow()
        idle()
        assertThat(original.ready).isTrue()
        assertThat(original.owningFlow).isEqualTo("A")
    }

    @Test fun `an early resumed view waits without rendering until its actual graph returns`() {
        nav.navigate(FlowGraph)
        val entryId = nav.currentBackStackEntry!!.id
        nav.popBackStack(Home, false, true)
        val fragment = add(GraphStoreProbe().apply { renderWithCompose = true }, entryId)
        compose.waitForIdle()
        assertThat(fragment.viewLifecycleOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.RESUMED)
        assertThat(fragment.initialReads).isEqualTo(0)
        assertThat(fragment.hookCalls).isEqualTo(0)
        assertThat(fragment.renders).isEqualTo(0)
        val view = fragment.requireView()
        nav.navigate(FlowGraph, null, navOptions { restoreState = true })
        idle()
        compose.waitForIdle()
        assertThat(fragment.requireView()).isSameInstanceAs(view)
        assertThat(fragment.ready).isTrue()
        assertThat(fragment.hookCalls).isEqualTo(1)
        assertThat(fragment.renders).isGreaterThan(0)
    }

    @Test fun `shared primary and secondary stores keep startup and effect ownership through overlapping views`() {
        nav.navigate(FlowGraph)
        val first = add(GraphStoreProbe(), nav.currentBackStackEntry!!.id)
        val reducer = first.reducer
        val secondary = first.secondaryBinding.value
        reducer.lifecycleActions.clear()
        nav.navigate(Second)
        val second = add(GraphStoreProbe(), nav.currentBackStackEntry!!.id)
        assertThat(first.viewLifecycleOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.RESUMED)
        assertThat(second.reducer).isSameInstanceAs(reducer)
        assertThat(second.secondaryBinding.value).isSameInstanceAs(secondary)
        assertThat(reducer.loads).isEqualTo(1)
        assertThat(reducer.lifecycleActions).containsExactly("pause", "stop", "start", "resume").inOrder()
        host.childFragmentManager.beginTransaction().remove(first).commitNow()
        reducer.postAction("event")
        idle()
        assertThat(first.effects).isEmpty()
        assertThat(second.effects).containsExactly("event")
        assertThat(second.hookCalls).isEqualTo(1)
        assertThat(reducer.lifecycleActions).containsExactly("pause", "stop", "start", "resume").inOrder()
        nav.popBackStack(Home, false, true)
        nav.navigate(FlowGraph, null, navOptions { restoreState = true })
        idle()
        assertThat(second.reducer).isSameInstanceAs(reducer)
        assertThat(second.secondaryBinding.value).isSameInstanceAs(secondary)
        nav.popBackStack(Home, false, false)
        host.childFragmentManager.beginTransaction().remove(second).commitNow()
        nav.navigate(FlowGraph)
        val fresh = add(GraphStoreProbe(), nav.currentBackStackEntry!!.id)
        assertThat(fresh.reducer).isNotSameInstanceAs(reducer)
        assertThat(fresh.secondaryBinding.value).isNotSameInstanceAs(secondary)
        assertThat(fresh.reducer.loads).isEqualTo(1)
    }

    @Test fun `a secondary graph binding does not change Fragment primary effect ownership`() {
        nav.navigate(FlowGraph)
        val fragment = add(FragmentOwnedGraphProbe(), nav.currentBackStackEntry!!.id)
        val secondary = fragment.secondaryBinding.value
        nav.popBackStack(Home, false, true)
        assertThat(fragment.viewLifecycleOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.RESUMED)
        fragment.reducer.postAction("durable-tail")
        idle()
        assertThat(fragment.effects).containsExactly("durable-tail")
        assertThat(fragment.secondaryBinding.value).isSameInstanceAs(secondary)
    }

    @Test fun `a bound nested graph delivers its current completion while an outer destination is covered`() {
        nav.navigate(Outer)
        val outer = GraphStoreNestedParent()
        host.childFragmentManager.beginTransaction()
            .add(host.requireView().id, outer, nav.currentBackStackEntry!!.id).commitNow()
        idle()
        val inner = outer.inner
        inner.navController.navigate(FlowGraph)
        val fragment = add(GraphStoreProbe(), inner.navController.currentBackStackEntry!!.id, ownerHost = inner)
        val reducer = fragment.reducer
        nav.navigate(Home)
        val coveringEntry = nav.currentBackStackEntry
        host.childFragmentManager.beginTransaction().hide(outer)
            .setMaxLifecycle(outer, Lifecycle.State.STARTED).commitNow()
        idle()
        assertThat(fragment.isHidden).isTrue()
        assertThat(fragment.viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)).isTrue()
        val lifecycleBefore = reducer.lifecycleActions.toList()

        reducer.postAction("completed")
        idle()
        assertThat(fragment.effects).containsExactly("completed")
        assertThat(nav.currentBackStackEntry).isSameInstanceAs(coveringEntry)
        assertThat(reducer.lifecycleActions).isEqualTo(lifecycleBefore)

        inner.navController.navigate(Second)
        reducer.postAction("not-the-current-inner-screen")
        idle()
        assertThat(fragment.effects).containsExactly("completed")
        assertThat(nav.currentBackStackEntry).isSameInstanceAs(coveringEntry)
    }

    @Test fun `a factory failure propagates instead of being treated as unavailable ownership`() {
        nav.navigate(FlowGraph)
        val entryId = nav.currentBackStackEntry!!.id
        nav.popBackStack(Home, false, true)
        add(GraphStoreProbe(), entryId, Lifecycle.State.CREATED)
        GraphStoreProbe.failSecondaryFactory = true
        val error = try {
            runCatching { nav.navigate(FlowGraph, null, navOptions { restoreState = true }) }.exceptionOrNull()
        } finally { GraphStoreProbe.failSecondaryFactory = false }
        assertThat(error).isNotNull()
        assertThat(generateSequence(error) { it.cause }.any { it.message?.contains("secondary factory failed") == true }).isTrue()
    }

    @Test fun `a graph declaration outside the current destination ancestry fails diagnostically`() {
        nav.navigate(FlowGraph)
        val entryId = nav.currentBackStackEntry!!.id
        nav.popBackStack(Home, false, true)
        val fragment = add(WrongGraphScopeProbe(), entryId, Lifecycle.State.CREATED)
        val error = try {
            runCatching { nav.navigate(FlowGraph, null, navOptions { restoreState = true }) }.exceptionOrNull()
        } finally { host.childFragmentManager.beginTransaction().remove(fragment).commitNow() }
        assertThat(error).isNotNull()
        assertThat(generateSequence(error) { it.cause }.any { it.message?.contains("does not own") == true }).isTrue()
        val outsideFragment = GraphStoreProbe()
        val manager = activity.get().supportFragmentManager
        manager.beginTransaction().add(Container, outsideFragment, "outside")
            .setMaxLifecycle(outsideFragment, Lifecycle.State.INITIALIZED).commitNow()
        // Exercise the added Fragment's configuration check without leaving FM in an aborted create.
        val outside = try {
            runCatching { outsideFragment.onCreate(null) }.exceptionOrNull()
        } finally { manager.beginTransaction().remove(outsideFragment).commitNow() }
        assertThat(outside).isNotNull()
        assertThat(generateSequence(outside) { it.cause }.any { it.message?.contains("NavHostFragment ancestor") == true }).isTrue()
    }

    @Test fun `registration is fixed before creation and saved snapshot keys cannot collide`() {
        nav.navigate(FlowGraph)
        val fragment = add(GraphStoreProbe(), nav.currentBackStackEntry!!.id)
        val late = runCatching { fragment.registerLateGraph() }.exceptionOrNull()
        assertThat(late).hasMessageThat().contains("before onCreate")
        val duplicate = runCatching { DuplicateSnapshotProbe() }.exceptionOrNull()
        assertThat(duplicate).hasMessageThat().contains("already registered")
    }

    private fun add(
        fragment: GraphStoreProbe,
        tag: String,
        max: Lifecycle.State = Lifecycle.State.RESUMED,
        ownerHost: GraphStoreNavHost = host,
    ): GraphStoreProbe {
        ownerHost.childFragmentManager.beginTransaction().add(ownerHost.requireView().id, fragment, tag)
            .setMaxLifecycle(fragment, max).commitNow()
        idle()
        return fragment
    }
    private fun idle() { shadowOf(Looper.getMainLooper()).idle() }
}

class GraphStoreActivity : FragmentActivity() {
    val host get() = supportFragmentManager.findFragmentByTag("host") as GraphStoreNavHost
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FragmentContainerView(this).apply { id = Container })
        if (savedInstanceState == null) supportFragmentManager.beginTransaction()
            .add(Container, GraphStoreNavHost(), "host").commitNow()
    }
}

class GraphStoreNavHost : NavHostFragment() {
    override fun onCreateNavHostController(navHostController: NavHostController) {
        super.onCreateNavHostController(navHostController)
        navHostController.navigatorProvider.addNavigator(GraphStoreNavigator(requireContext(), childFragmentManager, id))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        navController.graph = navController.createGraph(startDestination = Home, id = RootGraph) {
            fragment<Fragment>(Home)
            fragment<GraphStoreNestedParent>(Outer)
            navigation(id = FlowGraph, startDestination = PickerGraph) {
                navigation(id = PickerGraph, startDestination = First) {
                    fragment<GraphStoreProbe>(First)
                    fragment<GraphStoreProbe>(Second)
                }
            }
        }
        super.onCreate(savedInstanceState)
    }
}

class GraphStoreNestedParent : Fragment() {
    val inner get() = childFragmentManager.findFragmentByTag("inner") as GraphStoreNavHost
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?) =
        FrameLayout(requireContext()).apply { id = NestedContainer }
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (savedInstanceState == null) childFragmentManager.beginTransaction()
            .add(NestedContainer, GraphStoreNavHost(), "inner").commitNow()
    }
}

@Navigator.Name("fragment")
class GraphStoreNavigator(context: android.content.Context, manager: androidx.fragment.app.FragmentManager, container: Int) :
    FragmentNavigator(context, manager, container) {
    override fun navigate(entries: List<NavBackStackEntry>, navOptions: NavOptions?, navigatorExtras: Navigator.Extras?) {
        entries.forEach { state.pushWithTransition(it); state.markTransitionComplete(it) }
    }
    override fun popBackStack(popUpTo: NavBackStackEntry, savedState: Boolean) {
        val removed = state.backStack.value.dropWhile { it.id != popUpTo.id }
        state.popWithTransition(popUpTo, savedState)
        removed.forEach(state::markTransitionComplete)
    }
}

open class GraphStoreProbe : ReducerFragment<Int, String, String, GraphStoreReducer>() {
    override var reducer = GraphStoreReducer()
    override val storeScope: StoreScope = StoreScope.NavigationGraph(PickerGraph)
    var suppliedState: Bundle? = null
    var initialReads = 0
    var snapshotSaves = 0
    var hookCalls = 0
    var renders = 0
    var renderWithCompose = false
    val effects = mutableListOf<String>()
    private val restored: Bundle? by savedStoreState {
        snapshotSaves++
        Bundle().apply { putInt("value", state.value); putString("opaque", restored?.getString("opaque")) }
    }
    val restoredSnapshot get() = restored
    val ready get() = isStoreInitialized && secondaryBinding.valueOrNull != null
    val owningFlow get() = storeGraphArguments?.getString("flow")
    override val initialState: Int get() {
        initialReads++
        return restored?.getInt("value") ?: storeSavedStateHandle.get<Int>("value") ?: 0
    }
    val secondaryBinding = graphStore<GraphSecondaryModel>(FlowGraph, saveState = { model, handle -> handle["secondary"] = model.value }) {
        object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                check(!failSecondaryFactory) { "secondary factory failed" }
                @Suppress("UNCHECKED_CAST")
                return GraphSecondaryModel() as T
            }
        }
    }
    fun registerLateGraph() = graphStore<GraphSecondaryModel>(FlowGraph) { it.defaultFactory }
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState ?: suppliedState) }
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        if (renderWithCompose) ComposeView(requireContext()).apply {
            setContent { ReducerContent { _, _ -> SideEffect { renders++ } } }
        } else FrameLayout(requireContext())
    override fun onStoreViewCreated(view: View, savedInstanceState: Bundle?) {
        check(secondaryBinding.valueOrNull != null) { "Secondary store was not prepared before the view hook" }
        hookCalls++
    }
    override fun onSaveGraphStoreState(state: Int, handle: SavedStateHandle) { handle["value"] = state }
    override fun onEffect(effect: String) { effects += effect }
    companion object { var failSecondaryFactory = false }
}

class WrongGraphScopeProbe : GraphStoreProbe() { override val storeScope = StoreScope.NavigationGraph(9999) }
class DuplicateSnapshotProbe : GraphStoreProbe() { private val duplicate: Bundle? by savedStoreState { Bundle() } }
class FragmentOwnedGraphProbe : GraphStoreProbe() {
    override val storeScope = StoreScope.Fragment
    override val initialState = 0
}

class GraphSecondaryModel : ViewModel() { var value = 5 }
class GraphStoreReducer : Reducer<Int, String, String>() {
    var loads = 0
    val lifecycleActions = mutableListOf<String>()
    override fun onLoadAction() = "load"
    override fun onStartAction() = "start"
    override fun onResumeAction() = "resume"
    override fun onPauseAction() = "pause"
    override fun onStopAction() = "stop"
    override suspend fun process(action: String) {
        when (action) {
            "load" -> loads++
            "start", "resume", "pause", "stop" -> lifecycleActions += action
            else -> emit(action)
        }
    }
}

private const val Container = 54321
private const val NestedContainer = 54322
private const val RootGraph = 100
private const val Home = 101
private const val FlowGraph = 102
private const val PickerGraph = 103
private const val First = 104
private const val Second = 105
private const val Outer = 106
