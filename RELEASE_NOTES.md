# Release Notes

## 0.14.0 — 2026-12-31

Fixes a hang in leader election and 25 issues from a code review, keeps `close()` short while
etcd is unreachable, moves the dependencies forward, and guards the public API in the build. The
API gains one exception type and is otherwise unchanged from 0.13.0. Upgrading is a version bump,
as long as Kotlin callers are on Kotlin 2.4 or newer, with some behavior changes to read about
first.

### Highlights

**A leader election hang, fixed.** After losing its lease, a leader could occasionally hang
forever in `LeaderSelector.close()`, and a `LeaderLatch` on that node stopped running for
leader. If you use either on 0.13.0, upgrade.

**Failures that no longer strand anything.** A work-queue claim that commits late, a waiter
whose re-read fails during recovery, a latch whose next term can't start, and a lock attempt
whose lease dies in flight each used to leave an item, a thread, or a node stuck. All of them
now recover or report the failure.

**Outages don't hold you up.** While etcd is unreachable, closing a recipe no longer waits out
the retries of its call in progress. Closing it, or releasing a lock, then takes no longer than
about one lease TTL, however many leases it holds, and a thread still trying to acquire a lock that
was closed gives up within that time too. One that is reading a closed queue or counter gives up at
once. A counted barrier's timeout covers the whole wait. A candidate that isn't allowed to write the
leader key now reports `LOST` instead of looking healthy.

**Locks keep better books.** A lost hold is remembered until its own `unlock()`, however many
holds the thread takes in between, and a semaphore release never gives up someone else's live
permit while a lost one is outstanding.

**Dependencies.** The core is built with Kotlin 2.5.0 and brings jetcd 0.8.8 and
kotlinx-serialization 1.13.0, with every Netty module aligned on 4.2.22 and Vert.x
raised to 4.5.38, for their security fixes. The satellites track Spring Boot 4.2, Micrometer
1.18, Jackson 2.23, and Ktor 3.6.3. Gradle 9.9.4 builds it all.

**A guarded public API.** Kotlin's ABI validation keeps a reference dump of each published
module's API under `<module>/api/`. `check` and pull-request CI fail on any API change
that isn't recorded with `make api-dump`, so a breaking change can't ship unnoticed.

**A hardened pipeline.** A zizmor audit of the GitHub Actions workflows runs on every pull
request, every action is pinned to a commit SHA, and checkouts no longer leave a git
credential on disk. Publishing to Maven Central reads its credentials from the macOS
keychain instead of `~/.gradle/gradle.properties`.

### Upgrading

Kotlin callers need Kotlin 2.4 or newer (from 2.3), because the library is now built with
Kotlin 2.5.

No code changes are needed to compile. A few behaviors changed; the
[CHANGELOG](CHANGELOG.md) lists them all under "Behavior changes to know about". The ones
most likely to matter:

- `ServiceProvider.getInstance()` skips instances with `enabled = false`.
- A typed queue throws `UndecodableItemException`, with the raw item, instead of the codec's
  exception.
- Release a semaphore permit once for every successful acquire, even when it was lost.

The Spring Boot starter is now built against Spring Boot 4.2
(from 4.1) and the Micrometer module against Micrometer 1.18 (from 1.17); each brings that
version to your classpath unless your build manages another.

The [CHANGELOG](CHANGELOG.md) lists every change.

### Maven coordinates

```kotlin
implementation("com.pambrose:etcd-recipes-core:0.14.0")

// optional
implementation("com.pambrose:etcd-recipes-jackson:0.14.0")
implementation("com.pambrose:etcd-recipes-micrometer:0.14.0")
implementation("com.pambrose:etcd-recipes-spring-boot-starter:0.14.0")
implementation("com.pambrose:etcd-recipes-ktor:0.14.0")
```

## 0.13.0 — 2026-09-30

A reliability release. A full review of the library found 105 issues, from three critical
bugs (a queue consumer taking another queue's items, enqueues overwriting each other, and a
read-write-lock downgrade that deadlocked) to documentation drift, and every one is fixed. The recipes' distributed protocols are now model-checked with TLA+ and their
in-memory concurrent state with Lincheck, which found six more bugs, also fixed. A few
changes need attention when you upgrade; see *Upgrading*.

### Highlights

**Queues keep their items.** A consumer parked on one `DistributedQueue` could take an item
from another queue whose path shared its prefix (`/jobs` taking from `/jobs2`), and two
enqueues in the same millisecond could overwrite each other. Keys are now unique and
created only if absent, and every wait watches only its own queue. `DistributedWorkQueue`
caps redelivery through `requeue()` too, reconciles a claim whose commit response was lost,
guards `ack()` on the specific claim, releases parked receives on `close()`, and reads its
head and sweeps orphans far more cheaply.

**An RPC engine that matches jetcd.** jetcd fails with raw gRPC statuses, which the retry
check never recognized, so only timeouts were retried. Retriable statuses now are, but only
for calls that are safe to repeat: plain writes make one bounded attempt, since a retried
write could land after a newer one. Every failure surfaces as `EtcdRecipeRuntimeException`
with its cause, every recipe's `RpcResilience` reaches every call it makes, and probes
(`ping()`, health checks, gauges) make a single 2-second attempt (`RpcResilience.PROBE`).

**Health you can trust.** Listeners run on a per-recipe notifier thread, in order, instead
of on jetcd's event loop, where a slow listener stalled every lease on the client. A stream
that's gone for good reports a `LOST` that a healthy stream can't mask, a stream jetcd
recovers by itself reports that it resumed, composite recipes (`LeaderLatch`,
`ServiceProvider`) forward the health of what they wrap, and `exceptions` is capped.

**Leases heal without losing themselves.** After an etcd leader change a lease jetcd
reported gone can still be alive; re-granting it made recipes lose to their own keys. The
healer now asks etcd first. Lease grants run under the recipe's RPC budget, an establish
hook that fails revokes its lease, and a declined establish is reported as
`EstablishDeclinedException`, distinct from an infrastructure failure.

**Locks.** `close()` no longer races an acquisition in flight, `tryLock` deadlines bound every
RPC of the attempt, a failure that can't heal (permission denied) is thrown instead of
retried forever, and a semaphore release gives up the caller's own permit. New:
**fencing tokens** (`EtcdLock.fencingToken`, `DistributedSemaphore.fencingToken`), numbers
etcd assigns each hold so a downstream resource can refuse a holder that lost the lock
without noticing. The lock recipes now default to a **10-second lease**.

**Elections.** Every `LeaderSelector` attempt and term runs on one thread, so `close()` waits
for every term, a step-down can't start a second term early, a failed attempt is retried
rather than leaving the election leaderless, and `start()` can't hang. Leader-key watches
are anchored, so a hand-off during setup isn't missed.

**Barriers.** A counted barrier trips one round at a time, and its tripper deletes `/ready`
before leaving, so a failed release can't strand the others. `DistributedBarrier` can be
set again after removal, and `close()` cancels in-flight waits cleanly on every barrier.

**Caches and discovery.** A primed `PathChildrenCache` that can't load fails instead of
reporting a healthy empty cache, `INITIALIZED` precedes every event, a compaction resync
tells listeners what changed, and `rebuild()` can't undo a newer event. Service discovery
skips a malformed or newer-schema instance instead of failing for the whole service,
`ServiceProvider` counts errors within a window, and `queryForNames()` returns names.

**Coroutines.** A coroutine cancelled just as its call succeeded no longer leaks what it got
(a lock hold, a permit, a dequeued item, a claim). Holders built to interrupt on loss now
cancel a suspending `withLock` / `withPermit` body with `HoldLostException`, flows complete
when their watch is abandoned, suspended RPCs record metrics, and the blocking calls added
since the coroutine layer have suspending twins.

**Verified by model checking.** `specs/` holds TLA+ specifications of the counted barrier's
rounds, the read-write lock's admission, and the work queue's claims, checked by TLC with
`make tla` and in CI. They found five bugs: a downgrade's fencing token that fenced out the
writer queued behind it, a lock admission on an already-expired entry, and three ways a
work-queue claim could be misattributed or stranded after a lost response. Lincheck tests
check the in-memory concurrent state and found a race in `StickyStrategy`.

**Integrations, Java, and logs.** The Ktor plugin closes its client after your teardown, not
before it. Passwords no longer appear in `toString()`, half-configured mutual TLS is
refused, the Micrometer cache gauges can't collide, and the Spring starter binds its
properties without relying on a transitive dependency. Java can now reach the priority
queue and `LeaderLatch`'s join timeout, guarded by a compile-time check. Background work
(watch callbacks, lease heals, the work-queue sweeper) logs with the recipe's identity in
the MDC.

**Build.** Kotlin 2.4.20, Gradle 9.8.0, jetcd 0.8.7, Ktor 3.6.x. The runnable examples use
only the standard library, CI runs with least privilege, and the documentation site deploys
only after CI passes.

### Upgrading

- **Add a logging backend** if you relied on the `logback-classic` that `etcd-recipes-core`
  used to pull in; the published POMs now depend on the SLF4J API alone.
- **Upgrade barrier and read-write-lock members together.** A counted barrier's waiting keys
  moved under `<path>/waiting/<round>/`, and the two layouts don't count each other, so every
  `DistributedBarrierWithCount` and `DistributedDoubleBarrier` member at one path must run
  the same version. Avoid read-write-lock downgrades while a mixed-version fleet shares a
  lock.
- **Lock leases default to 10 seconds** (from 2), so a crashed holder's lock takes up to 10
  seconds to free. Pass `leaseTtlSecs` to choose.
- **Plain writes aren't retried**, and every RPC failure is an `EtcdRecipeRuntimeException`
  with the original failure as its cause. Code that caught `ExecutionException` should catch
  `EtcdRecipeRuntimeException`.
- **Listeners run on a notifier thread**, not the reporting thread, and a `LOST` from a stream
  that's gone for good sticks until the recipe restarts.
- `ServiceDiscovery.queryForNames()` returns service names, not instance keys.
- `EtcdTlsConfig` refuses a client certificate without its key, or the reverse.
- `EtcdLock` gained `fencingToken`; the bounded suspending `withLock(timeout)` requires a
  non-null result type; `ServiceCacheEvent.serviceName` is deprecated in favor of
  `instanceKey`.

The [CHANGELOG](CHANGELOG.md) lists every change.

### Maven coordinates

```kotlin
implementation("com.pambrose:etcd-recipes-core:0.13.0")

// optional
implementation("com.pambrose:etcd-recipes-jackson:0.13.0")
implementation("com.pambrose:etcd-recipes-micrometer:0.13.0")
implementation("com.pambrose:etcd-recipes-spring-boot-starter:0.13.0")
implementation("com.pambrose:etcd-recipes-ktor:0.13.0")
```

## 0.12.0 — 2026-07-26

The largest release since the project began. Recipes now survive the failures that
previously left them silently broken, a whole `lock/` package and an at-least-once work
queue join the recipe set, a coroutine API sits alongside the blocking one, values can be
typed through a codec instead of hand-marshalled, and there is a metrics SPI plus four
optional integration modules. The published core artifact is renamed — see *Upgrading*.

### Highlights

**Connection resilience, on by default.** Watchers created through this library used to
be blind to fatal stream deaths: a watch killed by compaction, a halt error, or "no
leader" silently stopped delivering events, so caches went permanently stale and parked
waiters hung forever. jetcd still handles transient blips; this release recovers the
deaths jetcd abandons. Watchers track the last observed revision, auto-resubscribe under
a configurable `RetryPolicy`, and re-anchor after compaction via a resync hook that lets
`PathChildrenCache` and `ServiceCache` reconcile their maps. Parked waiters re-probe
their condition after every recovery and fail loudly if recovery is abandoned rather
than hanging. Recovery is observable through `WatchRecoveryListener`.

**Leases self-heal, and leaders step down.** A partition longer than the lease TTL used
to cost a recipe its keys permanently — etcd had deleted them and nothing re-created
them. `selfHealingKeepAlive` re-grants an expired lease and re-runs the recipe's
establish hook, so `TransientKeyValue` re-puts its key, `ServiceRegistry` re-registers,
and `DistributedBarrier` re-arms. Leadership is the deliberate exception: on
leadership-lease loss `LeaderSelector` **steps down** — `isLeader` turns false
immediately, the `takeLeadership` block is released, and `relinquishLeadership` runs —
instead of reporting `isLeader=true` while another node has already taken over. That was
a split-brain window; leadership is never auto-reclaimed.

**Blocking RPCs are bounded.** Every blocking extension call used to sit on an unbounded
`future.get()`; against an unreachable cluster it parked forever. Each attempt now has a
30 s operation timeout and retriable statuses are retried under a bounded policy.
`transaction { }` gets the timeout but is never retried — a failed commit is ambiguous,
and CAS retry decisions belong to the recipes' own loops.

**A lost-wakeup race in every waiter.** Waiters across the locks, barriers, and queues
subscribed their DELETE/PUT watch without a start revision, so the watch began at
whatever revision etcd assigned when it processed the create. An event landing in that
establishment window was missed by both the watch and the pre-live recheck, and an
unbounded wait then parked forever. Every waiter now anchors its watch at the revision
its own pre-subscribe read observed, making the pre-live recheck a fast path rather than
the only guard.

**Distributed locks.** A new `io.etcd.recipes.lock` package:

- `DistributedMutex` — reentrant lock on etcd's native lock service (server-side FIFO
  queuing). Thread-per-acquisition holds for Curator parity, a `tryLock(timeout)` whose
  timed-out attempts leak nothing, and `withLock { }`.
- `DistributedReadWriteLock` — fair shared/exclusive lock, FIFO by arrival revision, so
  a queued writer is never starved by later readers. Write→read downgrade supported;
  read→write upgrade throws.
- `DistributedSemaphore` — counting semaphore whose permit count is stored once and
  validated by every instance, with FIFO grants and instance-level, Java-`Semaphore`-style
  holds.

All three handle loss **cooperatively**: if a holder is partitioned past its TTL, etcd
grants ownership onward and the dispossessed holder observes it — a listener fires,
connection state reports `LOST`, and `unlock()` / `release()` returns false. Interruption
is opt-in, and ownership is never auto-reclaimed.

**Reliable and bounded queues.** `DistributedWorkQueue` is the at-least-once counterpart
to the existing at-most-once queues: `receive()` claims the head atomically and returns a
`WorkItem` with `ack()` / `requeue()`. A crashed consumer's claim markers expire with its
lease and any consumer's reclaim sweep returns the item to its original FIFO position —
or dead-letters it after `maxDeliveries`. `enqueue(value, delay)` defers delivery without
blocking immediate items. The plain queues gained `tryDequeue()`, `poll(timeout)`, and
atomic `enqueueAll(values)`, removing the "the only take blocks forever" footgun.

**Election and discovery.** `LeaderLatch` acquires leadership and **holds it until
`close()`** — the shape `LeaderSelector`'s callback scoping cannot express — and
interoperates with selectors in the same election. `LeaderObserver` watches an election
without being a candidate. `ServiceProvider` became a real client-side load balancer:
a pluggable `ProviderStrategy` (random / round-robin / sticky), optional watch-backed
in-memory reads via `start()`, and `noteError(instance)` to eject a failing instance for
a down window before it automatically becomes eligible again.

**A coroutine API.** `io.etcd.recipes.coroutines` adds suspending twins of the `common`
extensions (`awaitPutValue`, `awaitGetValue`, `awaitTransaction`, …) sharing the blocking
engine's retry policies and timeouts, but backing off with `delay` and treating
cancellation as authoritative. Every recipe's blocking waits get suspending twins that
run on `Dispatchers.IO` via `runInterruptible`, so cancelling the coroutine aborts the
wait and the recipe's normal cleanup runs. Watches and every recipe listener stream
become `Flow`s. Making this work required fixing blocking waits that parked on an
uninterruptible monitor despite declaring `@Throws(InterruptedException)` — those are now
genuinely interruptible.

**Typed values.** `EtcdCodec<T>` is a small `encode`/`decode` SPI with built-in
`ByteSequenceCodec`, `StringCodec`, and `jsonCodec<T>()` implementations. It types the KV
extensions (`putValue`/`getValue`) and every recipe that carried a raw payload:
`NodeCache<T>` (a new watch-backed single-key cache, the counterpart to
`PathChildrenCache`), `TypedPathChildrenCache<T>`, `TypedDistributedQueue<T>` /
`TypedDistributedPriorityQueue<T>`, `TypedTransientKeyValue<T>`, and `ServiceInstance`'s
`payload<T>(codec)`. Each typed recipe is a composition wrapper exposing the underlying
recipe as `untyped`; no existing class changed.

**Observability.** `EtcdMetrics` is a dependency-free SPI with empty default method
bodies — implement only the seams you care about, and the default `NoOp` costs nothing.
It covers RPC latency/retries/outcome, watch recovery, keep-alive events, lock wait and
hold times, leadership transitions, queue latency, and cache syncs. Background failures
are no longer poll-only: a `BackgroundExceptionListener` fires the moment one occurs,
tagged with the recipe's identity, and `isHealthy()` / `ping()` report current rather
than accumulated state. Background-thread logs carry that same identity in the SLF4J MDC
under `etcd.recipe`, so a warning from a healer thread is no longer anonymous.

**Framework integration.** `connectToEtcd` now takes a declarative
`EtcdConnectionConfig` — auth, key `namespace`, TLS, timeouts — so the common options no
longer require the `initReceiver` escape hatch. Four optional modules build on it, each
published separately so the core stays dependency-free:

| Module | What it adds |
|---|---|
| `etcd-recipes-jackson` | `JacksonCodec<T>` for projects preferring Jackson |
| `etcd-recipes-micrometer` | `MicrometerEtcdMetrics` backend plus `EtcdGauges` binders |
| `etcd-recipes-spring-boot-starter` | Auto-configured `Client` / `EtcdRecipes` beans from `etcd.recipes.*`, optional Actuator health indicator |
| `etcd-recipes-ktor` | Ktor plugin exposing `application.etcdClient` / `etcdRecipes` |

**Documentation site.** A 31-page site at
<https://pambrose.github.io/etcd-recipes/>, with Kotlin/Java tabs on every recipe page
and a Java-interop guide. Its 306 code examples are not written into the Markdown — each
is a real source file in a Gradle test source set, embedded at build time, so the whole
site is type-checked against the actual API on every build and cannot silently rot.

**Build.** Kotlin 2.4.10, Gradle wrapper 9.6.1, Spring Boot 4.1.x, all versions
consolidated into the version catalog, the last `java.util.concurrent.atomic` usages
converted to the stdlib `kotlin.concurrent.atomics`, and `./etcd-start.sh` /
`./etcd-stop.sh` helpers with matching `make` targets.

### Upgrading

- **The core artifact is renamed** `com.pambrose:etcd-recipes` →
  `com.pambrose:etcd-recipes-core`, so it reads as a sibling of the new
  `etcd-recipes-micrometer` / `-jackson` / `-spring-boot-starter` / `-ktor` modules.
  Update the coordinate in your build file. **No package, class, or method name
  changed** — everything is still under `io.etcd.recipes.*`, so nothing else moves.
- **Behavior changes, all in the direction of failing loudly rather than hanging.**
  Blocking calls that used to park forever against an unreachable cluster now fail after
  the operation timeout; parked waiters unpark with an `EtcdRecipeRuntimeException` when
  watch recovery is abandoned; and `LeaderSelector` steps down on leadership-lease loss
  instead of continuing to report `isLeader=true`. Pass `ResilienceConfig.DISABLED` (and
  `RpcResilience.DISABLED`) to restore the pre-0.12 semantics.
- Watchers request etcd progress notifications by default, so raw watch blocks may now
  observe `WatchResponse`s with an empty event list. Guard accordingly if you iterate
  events without checking.
- `kotlinx-coroutines-core` is now an `api` dependency — `Flow` and `suspend` appear in
  public signatures.
- `ServiceInstance` JSON now encodes default field values, fixing a round-trip corruption
  where `registrationTimeUTC` was dropped when serialization ran in the same millisecond
  as construction. Old-format JSON still parses.

### Maven coordinates

```kotlin
implementation("com.pambrose:etcd-recipes-core:0.12.0")

// optional
implementation("com.pambrose:etcd-recipes-jackson:0.12.0")
implementation("com.pambrose:etcd-recipes-micrometer:0.12.0")
implementation("com.pambrose:etcd-recipes-spring-boot-starter:0.12.0")
implementation("com.pambrose:etcd-recipes-ktor:0.12.0")
```

## 0.11.0 — 2026-06-03

A hardening release. The bulk of the work is a recipe-wide code-review pass that
closes lease leaks, `close()`/wait deadlocks, and keep-alive races, with a few
small API additions, broader test coverage, and dependency bumps. No breaking
API changes.

### Highlights

**Lease leaks closed.** Several paths granted an etcd lease and then failed (a lost
CAS, an early `close()`) without revoking it, leaving the lease to linger until its
TTL expired. Failed-CAS paths in `DistributedBarrierWithCount`, `LeaderSelector`, and
`registerService` now revoke before returning, and normal cleanup revokes the service,
participation, and leadership leases instead of waiting for TTL.

**Deadlocks and races fixed.**

- `LeaderSelector.close()` could deadlock against an active `takeLeadership`: the
  instance-wide `@Synchronized` is now a narrow `electionLock` around only the
  leadership-claim CAS, and a new monitor-free `waitUntilFinished(...)` is safe to call
  from inside `takeLeadership`.
- `DistributedBarrierWithCount` could leak a keep-alive stream when `close()` raced the
  waiter; the keep-alive client is now an `AtomicReference` claimed via a single
  `exchange(null)`, so close/delete happens exactly once.
- `PathChildrenCache.rebuild()` reconciles its map in place under `@Synchronized` instead
  of clear-then-refill, so readers never see an empty/partial window.

**Keep-alive failures are now observable.** A dropped lease renewal used to let the key
silently expire while the recipe still looked healthy. An optional `onKeepAliveError`
callback (default no-op) is threaded through the keep-alive helpers, and every
lease-holding recipe records keep-alive stream death on its `exceptions` list.

**Input and key-handling correctness.**

- `DistributedPriorityQueue` Int-priority `enqueue` overloads now reject priorities
  outside `0..65535` instead of silently wrapping them into the wrong sort bucket, and
  the empty-queue dequeue wait re-queries the head so strict priority/FIFO ordering holds
  even under a producer/watcher race.
- `PathChildrenCache` strips child names consistently for a trailing-slash `cachePath`
  (it previously over-stripped the first character of every child).
- `ServiceProvider.getInstance()` throws a typed, service-named `EtcdRecipeException` when
  no instances are registered, and `EtcdConnector.exceptions` hands back a defensive
  snapshot rather than the live list.

**Tests, build, and dependencies.** New MockK and integration tests raise coverage to
88% line / 84% method; the codecov badge no longer resets to 0% on aborted runs; the
Makefile no longer hangs on a dead Docker socket; and Kotlin (`2.4.0`), common-utils,
logback, and mockk were bumped.

### Maven coordinates

```kotlin
implementation("com.pambrose:etcd-recipes:0.11.0")
```

## 0.10.1 — 2026-05-15

Maintenance release. No API or behavior changes — just build, static-analysis,
and documentation tidy-up.

### Highlights

**detekt configuration.** Static analysis is now driven by a checked-in
`config/detekt/detekt.yml` layered on detekt's bundled defaults. `MagicNumber` and
`TooManyFunctions` are disabled there rather than masked by per-module
`detekt-baseline.xml` files (both removed); wildcard imports were expanded to
explicit imports and a handful of targeted `@Suppress` annotations added.

**Gradle wrapper.** Upgraded 9.5.0 → 9.5.1.

**Internal cleanup.** Dropped the library's own `String.ensureSuffix` extension in
favor of `com.pambrose.common.util.ensureSuffix`.

**Documentation.** Fixed the Maven Central coordinates throughout the docs — the
published artifact is `com.pambrose:etcd-recipes`, not
`com.pambrose.etcd-recipes:etcd-recipes`. Removed the dead codebeat and SonarCloud
README badges.

### Maven coordinates

```kotlin
implementation("com.pambrose:etcd-recipes:0.10.1")
```

## 0.10.0 — 2026-05-13

The 0.10.0 release modernizes the build, hardens the recipes against several races
discovered under heavier test coverage, and adds a second test variant that drives
each distributed participant from its own container.

### Highlights

**Multi-container test variant.** The thread-based tests simulate distributed clients
with N threads in a single JVM. A new variant runs each participant as its own
container coordinating through a shared etcd container. Five tests cover the
coordination-heavy recipes (barrier, leader election, queue, counter, service
discovery). Live alongside the thread tests under `-PuseTestcontainers`, or invoked
directly with `make tests-container`.

**Testcontainers test mode.** `-PuseTestcontainers` (also `make tests-tc`) runs every
test against an ephemeral etcd container instead of `localhost:2379`. CI exercises
this mode on every push and PR.

**Build modernization.** Gradle 9 with the Kotlin DSL; dependencies tracked in
`gradle/libs.versions.toml`; Dokka for API docs; Kover (replacing Jacoco) for coverage
with Codecov upload; Detekt v2 for static analysis; Kotest alongside JUnit 5.

**Concurrency fixes.** Several long-standing races have been closed:

- Vert.x event-loop deadlocks in `LeaderSelector` and `AbstractQueue` where callbacks
  held a lock while a gRPC response was pending.
- `ServiceCache.close()` deadlock when no watch events ever arrived; the
  `startThreadComplete` signal now fires in `start()` rather than inside the watcher
  callback.
- `LeaderSelector` could not be reused after `close()` because the internal
  `ExecutorService` was shut down; `start()` now re-creates the executor if necessary.
- `DistributedBarrierWithCount.waitOnBarrier` watched a per-client unique path rather
  than the shared waiting prefix, so peer joins were missed and the barrier could
  hang.
- Lease leaks, close-ordering bugs, and counter races across recipes.

**Performance.** The test suite is ~7× faster after switching fixed `sleep(...)`
settle calls to poll-based waits and forking each test class into its own JVM with
`maxParallelForks`.

### Upgrading

- JDK 17 toolchain (was JDK 8 in earlier releases).
- `kotlinx-atomicfu` has been removed in favor of `kotlin.concurrent.atomics` from
  the stdlib. Recipes that previously imported `kotlinx.atomicfu.AtomicBoolean` should
  now import `kotlin.concurrent.atomics.AtomicBoolean` and use `.load()` / `.store()`.

### Maven coordinates

```kotlin
implementation("com.pambrose:etcd-recipes:0.10.0")
```

See `CHANGELOG.md` for the full list of changes since 0.9.20.
