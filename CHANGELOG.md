# Changelog

## 1.4.1

- Keep completion effects with the current logical graph when an ancestor presentation is covered.
- Preserve full ancestor checks for initial binding and UI lifecycle activation, while rejecting
  effects from replaced destinations within the owning graph.

## 1.4.0

- Add declarative primary graph scopes and registered secondary graph stores.
- Wait for the actual navigation owner before binding, rendering, or installing view collectors.
- Preserve untouched screen snapshots while unbound and cache original handles for late saves.
- Gate graph presentation effects by entry identity and use view-attachment leases during handoff.
- Keep graph-owned work through saved-stack restoration and isolate new visits to the same graph.

## 1.3.1

- Allow graph-scoped Fragment stores to defer initialization until their owner is available.
- Preserve eager initialization by default and reuse the actual store across view recreation.
- Cover deferred creation, retained reducers, and effect collection in Fragment regression tests.

## 1.2.0

- Add optional start, resume, pause, and stop action hooks so apps control their refresh policy.
- Bind screen lifecycle actions automatically in Fragment and tab hosts, with an explicit helper
  for custom Compose hosts and visibility gates for retained presentations.
- Deliver hidden/restored tab transitions while views stay mounted without replaying reselections.
- Allow state and effect collection to pause independently of view destruction.
- Add Fragment and Compose lifecycle regression coverage and a refresh-on-resume Home example.
- Publish the release AAR, sources, and dependency metadata through an explicit JitPack build.
- Include the lifecycle and memory safety improvements recorded under 1.1.1 below.

## 1.1.1

- Prevent long-lived Compose collectors from retaining stale callbacks.
- Scope reducer creation to `ViewModelStoreOwner` changes.
- Bound pending view collectors and guarantee reducer job and reference cleanup.
- Harden tab lifecycle callbacks against stale reducer and reselection events.
- Add debug-only LeakCanary coverage and cleanup regression tests.

## 1.1.0

- Add reducer-driven app-level and nested tab hosts.
- Preserve reducer and saveable UI state across tab switches.
- Add explicit selection, reselection, restoration, visibility, and tab back behavior.
- Add lifecycle-safe Compose store helpers and keyed reducer-scope jobs.
- Add the runnable `tabshowcase` application module and tab architecture documentation.
