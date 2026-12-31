# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

`etcd-recipes` is a Kotlin/Java/JVM client library for [etcd](https://etcd.io) v3, built on top of [jetcd](https://github.com/etcd-io/jetcd). It aims to provide for etcd what Apache Curator provides for ZooKeeper: higher-level distributed coordination primitives (barriers, locks, leader election, service discovery, queues, distributed counters, caches).

## Build, Test, Lint

JDK 17 toolchain (configured in `build.gradle.kts` via `kotlin { jvmToolchain(17) }`). The Gradle wrapper version is pinned by the `gradle-wrapper` key in the version catalog. Common entry points are in the `Makefile` (`make help` lists everything):

- `make build` — `./gradlew clean build -x test` (build without running tests)
- `make tests` — full test suite against a local etcd at `localhost:2379`
- `make tests-tc` — full suite against an ephemeral Testcontainers etcd (no local etcd needed)
- `make tests-container` — multi-container tests only (each participant in its own container)
- `make all-tests` — all three variants in sequence
- `make etcd-start` / `make etcd-stop` — start / gracefully stop a local etcd
- `make lint` — `./gradlew lintKotlin detekt`
- `make zizmor` — audit the GitHub Actions workflows with [zizmor](https://docs.zizmor.sh), running the release pinned by `ZIZMOR_VERSION` through `uvx` (keep it equal to the `version:` input in `zizmor.yml`; borrows the `gh` CLI's token for the online audits). Workflows pin every action to a commit SHA with its release in a trailing comment (Dependabot bumps both weekly, per `.github/dependabot.yml`), and check out with `persist-credentials: false`
- `make advisories` — check the libraries the published modules ship against GitHub's advisory database and the advisories each library's own project published, which the database, and so Dependabot, can lack. It runs the `com.pambrose.advisories` Gradle plugin, applied to the root project, and needs `gh` logged in. `make publish-maven-central` runs it first, and `advisories.yml` every Monday; no pull request does, since a new advisory would fail them all. In the root build's `advisories { }` block, `ignore("<advisory ID>", "reason")` leaves out an advisory that doesn't apply, and `repository("group:name", "owner/repository")` names the project of a library the plugin doesn't know, which otherwise fails the check. A library that only jetcd brings in is raised in `etcd-recipes-core/build.gradle.kts`, which says how to reach both Gradle and Maven consumers
- `make api-check` / `make api-dump` — check the published modules' public API against the reference dumps in `<module>/api/*.api` (Kotlin ABI validation; also part of `check` and PR CI) / rewrite the dumps after an intended API change, and commit them with it. An unintended diff here is a breaking change to a published artifact
- `make tla` — model-check the TLA+ protocol specs in `specs/` with TLC (downloads a pinned TLC once; runs in CI)
- `make coverage` — Kover HTML + XML reports + summary
- `make kdocs` — Dokka HTML / Javadoc
- `make site` — serve the documentation site locally
- `make docs-check` — compile the website code snippets, then build the site in strict mode (both halves of what CI checks: `ci.yml` compiles the snippets, `docs.yml` builds the site)
- `make versions` — `./gradlew dependencyUpdates --no-parallel`, listing only the dependencies (and Gradle) with newer versions, plus any that could not be checked (the formatter is in `configureVersions()` in `build.gradle.kts`); `make versions-all` prints the plugin's full plain report, up-to-date dependencies included
- `make release-check` / `make release-tag` / `make release-promote` — check that this checkout is fit to release (publishes nothing) / tag HEAD as the version and push the tag / fast-forward `master` to the release (see Branches)
- `make publish-local` / `make publish-maven-central` / `make publish-snapshot` — publish to `~/.m2` / sign, publish, and release the current version to Maven Central / publish a `-SNAPSHOT` of it there. The Maven Central targets need `GPG_SIGNING_KEY_ID` and read every secret from the macOS keychain, passing it to that Gradle run alone (never `~/.gradle/gradle.properties`): the key's passphrase (`gradle-signing-password`, account `gpg-signing`) and a Central Portal user token (`maven-central-username` / `maven-central-password`, account `maven-central`). `_check-gpg-env` and `_check-maven-central-env` fail before Gradle starts when an entry is missing; the comment above `MAVEN_CENTRAL_ENV` has the `security add-generic-password` commands
- `make refresh` — refresh dependencies
- `make upgrade-wrapper` — bumps the Gradle wrapper

GitHub CI does not run the test suite on pull requests — it only compiles every source set, lints, checks the public API dumps, audits the workflows with zizmor, and runs the TLA+ models (the Testcontainers suite takes 30+ minutes on a hosted runner). Run `make tests-tc` locally and confirm it passes before a PR merges. Each push to `develop` or `master` runs the full suite and uploads coverage, so watch `develop`'s run after a merge: a failure there stops the next release. `.github/workflows/cleanup.yml` prunes old workflow runs every Monday; its 30-day `retain_days` matches the repository's Actions log retention, a GitHub setting (Settings > Actions > General) that isn't in the repo, so change the two together.

Run a single test class:
```
./gradlew :etcd-recipes-core:test --tests "io.etcd.recipes.barrier.DistributedBarrierTests"
```
Tests use JUnit 5 (`useJUnitPlatform()`) plus Kotest assertions. When adding new Kotlin tests, prefer Kotest with `StringSpec()` and an `init {}` block, plus MockK where appropriate. Coverage is Kover (the project moved off Jacoco in 0.10.0).

## Branches

Pull requests go to `develop`, never `master`: open them with `gh pr create --base develop`, since GitHub offers `master`, the default branch, as the base. Branch from, plan against, and rebase onto `origin/develop`. `master` holds the last release, which GitHub shows visitors and the documentation site deploys from. Only a release moves it, fast-forwarding it to the release commit on `develop` (`make release-promote`), so never squash, merge, or rebase `develop` into it, which would leave the two histories apart. The `Check base branch` job fails a pull request into `master` from any branch but a `hotfix/` one.

Dependabot's version updates go to `develop` (`target-branch`), but its security updates always open against `master`, whatever the config says: retarget each with `gh pr edit <number> --base develop`.

A release is cut from an up-to-date `develop`: `make release-check`, `make publish-maven-central`, `make release-tag`, the GitHub release (`gh release create <version> --verify-tag`), then `make release-promote`. Push the tag first: `gh release create` tags `master`, the previous release, when the tag doesn't exist, and a tag here can't be moved or deleted. A fix the last release can't wait for goes to `master` from a `hotfix/` branch, and `master` is then merged into `develop` with a merge commit, never a squash, through a branch of `develop`. The website's `contributing.md` has both procedures (Releasing, Hotfixes).

## Running etcd locally

The `make tests` target and the examples expect a local etcd at `http://localhost:2379`. Start one with the helper script (or `make etcd-start`):
```
./etcd-start.sh
```
which runs `etcd --listen-client-urls=http://localhost:2379 --advertise-client-urls=http://localhost:2379`. `./etcd-stop.sh` (or `make etcd-stop`) stops it gracefully — SIGTERM, then SIGKILL after a 10s grace period. The local data directory `default.etcd/` is gitignored.

`make tests-tc` and `make tests-container` use Testcontainers and require Docker — no local etcd is needed for those.

## Module Layout

Multi-module Gradle build (`settings.gradle.kts`):

- **`etcd-recipes-core/`** — the library itself, published as `com.pambrose:etcd-recipes-core`. Source is organized by recipe under `io.etcd.recipes.*`:
  - `barrier/` — `DistributedBarrier`, `DistributedBarrierWithCount`, `DistributedDoubleBarrier`
  - `cache/` — `PathChildrenCache` (prefix), `NodeCache<T>` (single key), `TypedPathChildrenCache<T>`
  - `counter/` — `DistributedAtomicLong`
  - `discovery/` — `ServiceDiscovery`, `ServiceCache`, `ServiceInstance`, `ServiceProvider` (+ `ProviderStrategy`)
  - `election/` — `LeaderSelector`, `LeaderLatch`, `LeaderObserver`, `LeaderSelectorListener`, `Participant`
  - `keyvalue/` — `TransientKeyValue`, `TypedTransientKeyValue<T>`
  - `lock/` — `DistributedMutex`, `DistributedReadWriteLock`, `DistributedSemaphore` (share the `EtcdLock` surface)
  - `queue/` — `DistributedQueue`, `DistributedPriorityQueue` (share `AbstractQueue`), `DistributedWorkQueue` (at-least-once), plus the `Typed*` wrappers
  - `coroutines/` — suspending twins of the blocking entry points and `Flow` surfaces (`watchAsFlow`, `eventsAsFlow`, …). Additive: the blocking API is unchanged and stays the Java-facing one.
  - `common/` — extension functions over jetcd's `Client`/`KV`/`Lease`/`Watch`/`Txn` and shared base infrastructure (see below)
  - `util/` — small CLI utilities (`ShowKeys`, etc.)
- **`etcd-recipes-examples/`** — runnable Java and Kotlin examples mirroring each recipe; useful as living documentation. Examples are typically `main()` programs that call into the library.
- **Satellite modules** — each published as its own Maven Central artifact, each depending on `project(":etcd-recipes-core")`. The core module itself stays dependency-free of all of them:
  - **`etcd-recipes-jackson/`** — `JacksonCodec<T>`, an `EtcdCodec` for projects preferring Jackson to kotlinx-serialization.
  - **`etcd-recipes-micrometer/`** — `MicrometerEtcdMetrics` (an `EtcdMetrics` backend) and `EtcdGauges` binders.
  - **`etcd-recipes-spring-boot-starter/`** — auto-configures `Client` / `EtcdRecipes` beans from `etcd.recipes.*` properties, plus an optional Actuator health indicator. Spring Boot 4.2.x.
  - **`etcd-recipes-ktor/`** — a Ktor `Application` plugin exposing `Application.etcdClient` / `etcdRecipes`. Ktor 3.6.x.
- **`etcd-recipes-test-runners/`** — test-only module. A runnable shadow JAR with a dispatcher `main()` that routes on `--recipe`/`--role` to per-recipe runners (barrier waiter, election participant, queue consumer, counter incrementer, service registration). Used by the container-based tests under `etcd-recipes-core/src/test/kotlin/io/etcd/recipes/container/`; each participant runs as its own Testcontainers container against a shared etcd container. Wired into the library's test task only when `-PuseTestcontainers` is set.
- **`specs/`** — TLA+ specifications of the recipes' distributed protocols (the counted barrier's rounds, the read-write lock's admission, the work queue's claims), model-checked by TLC via `specs/tlc.sh`. Each `<Module>.tla` models the Kotlin code as written, one action per RPC, with leases expiring between them; each `<Module>[<Variant>].cfg` is a model. See `specs/README.md`, including how to check that a spec can fail. When changing one of these protocols, update its spec and run `make tla`.
- **`website/`** — the [Zensical](https://zensical.org) documentation site published to <https://pambrose.github.io/etcd-recipes/>. No code example is written into the Markdown: each is a real source file under a `src/test/.../website/` source set in the module whose API it documents, embedded at build time via `pymdownx.snippets`, so `./gradlew compileTestKotlin compileTestJava` type-checks every example on the site. Snippet files are plain uninvoked functions — they contribute zero tests. `make docs-check` compiles them and builds the site strictly (a dangling snippet reference fails the build).

## Architecture notes

The recipes are layered on a thin Kotlin extension layer over jetcd, not a wrapper around it:

- **Extensions in `common/`** (`ClientExtensions`, `KVExtensions`, `LeaseExtensions`, `WatchExtensions`, `TxnExtensions`, `ByteSequenceExtensions`, etc.) are where most direct etcd interaction happens. New recipes should compose these rather than reach into jetcd directly.
- **`EtcdConnector`** (`common/EtcdConnector.kt`) is the shared base for stateful recipes. It owns the jetcd `Client`, tracks `startCalled` / `closeCalled` lifecycle (atomic flags), keeps the most recent 100 background-thread exceptions in `exceptionList` (`droppedExceptionCount` counts the rest), and implements `Closeable`. Recipes generally follow a `start()` … `close()` lifecycle and surface async failures via `exceptions` rather than throwing from a worker thread.
- **`EtcdRecipeException` / `EtcdRecipeRuntimeException`** are the library's own exception types — prefer these over leaking jetcd exception types. `EtcdRecipeRuntimeException` is `open` and takes an optional `cause`, so library subtypes (e.g. `SemaphorePermitMismatchException`) stay catchable as the base type.
- **Resilience is on by default and threaded, not global.** Every recipe constructor takes an optional trailing `resilience: ResilienceConfig` bundling `WatchResilience` (fatal-watch-death resubscribe + compaction resync, paced by a `RetryPolicy`), `LeaseResilience` (`selfHealingKeepAlive` re-grants an expired lease, after checking etcd really dropped it, and re-runs the establish hook), and `RpcResilience` (a per-attempt operation timeout plus bounded retries on retriable gRPC statuses). Extension functions take an optional trailing `rpc` parameter; recipes pass their own `resilience.rpc` down. `ResilienceConfig.DISABLED` restores pre-0.12 behavior. New blocking extensions should accept and honor `rpc` rather than calling `future.get()` unbounded. Only calls safe to repeat go through `retryRpc` (reads, `unlock`, lease grants); plain writes and `transaction { }` use `awaitRpc`, one bounded attempt, because a write that failed may still have landed (`idempotentTransaction` retries one that a repeat can't harm; an ambiguous commit belongs to the recipe's own CAS loop; only `isRefusal()` failures certainly had no effect, so don't infer that from "not retriable"). A call bounded by a caller's timeout passes `rpc.within(deadline)`, which limits each attempt to the time then left; one that has no use once the recipe is closed (a lock acquisition's), or that `close()` waits for (made holding the monitor, or by a worker that `close()` joins), uses the connector's `closableRpc`, whose `RpcScope` `close()` ends before it takes the monitor: the call in progress fails with an error for which `isRpcEnded()` is true, which isn't a failure to report. Only the wait ends, so that is for reads and for writes that are undone or harmless if they still commit, never for one whose outcome matters once it is sent (a queue's take, which could lose its item). A read that may also be made on a closed recipe (a queue's `size`) uses `untilClosed(rpc)`. Cleanup that must still run then (a lease revoke, removing a waiting key) uses `rpc.forCleanup(ttl)`, which no scope ends and which gives up once the lease would have expired; make that budget when the cleanup starts, and it covers all of its calls. A recipe that gives up several leases does it with `closeTogether`, which sends every request before it waits for an answer, so an outage costs one TTL rather than one each; a second way to give up the same thing (deleting the key) goes in `orElse`, which runs it only when the revoke fails. A recipe keeps a lease with `recipeKeepAlive`, whose establish hook must make its RPCs under the budget it is given: on a heal, closing the keep-alive ends them. Every failure surfaces as `EtcdRecipeRuntimeException` with the original as its cause. Probes (`ping`, health checks, gauges) use `RpcResilience.PROBE`, a single 2-second attempt.
- **Failures surface through one sink.** `EtcdConnector.recordException` feeds both the pull-only `exceptions` snapshot and the push `BackgroundExceptionListener` (with a `"Recipe[path]"` context string); `connectionState` (`CONNECTED`/`SUSPENDED`/`RECONNECTED`/`LOST`) and `isHealthy()` / `ping()` report current rather than accumulated state; a `LOST` from a stream that's gone for good (`reportConnectionLost`, or an abandoned watch or heal) sticks, as does one a recipe reports with `reportLost(what)` until it calls `reportRegained(what)` (a `LeaderSelector` that etcd refuses the leader key), until `resetConnectionState()` on restart (or `reportStreamRetired`, when a recipe replaces the lost stream, as `ServiceRegistry` does), and a composite recipe mirrors an inner one with `forwardHealthOf`. A new background failure path should route through `recordException`, not throw from a worker thread and not log-and-drop. User callbacks (exception, connection-state, lock-lost listeners) run on the connector's serial notifier via `notifyAsync`, never inline on a jetcd or reporting thread.
- **`EtcdMetrics`** (`common/EtcdMetrics.kt`) is a dependency-free instrumentation SPI with empty default method bodies — adding a seam never breaks an implementation, and the default `NoOp` costs nothing. Seams run on hot threads (RPC callers, the watch dispatcher, the lease healer), so they must not block. Keys, paths, and lease ids are passed as *context*, never as metric tags; the Micrometer binding drops them on purpose to keep cardinality bounded.
- **Typed values go through `EtcdCodec<T>`** (`encode`/`decode`), not hand-marshalled `ByteSequence`. Built-ins: `ByteSequenceCodec`, `StringCodec`, `jsonCodec<T>()`; `JacksonCodec<T>` lives in the satellite module. The `Typed*` recipes are composition wrappers exposing the underlying recipe as `untyped` — they add no behavior, so a fix belongs in the untyped recipe.
- **Background-thread logging** is wrapped in `EtcdConnector.withRecipeLoggingContext { }`, which puts the recipe identity in the SLF4J MDC under `EtcdConnector.RECIPE_MDC_KEY` (`"etcd.recipe"`) and restores any prior value. A watcher (`Client.watcher` / `withWatcher`) and a `selfHealingKeepAlive` capture their creator's MDC and run every callback and heal under it, so a recipe creates them inside `withRecipeLoggingContext { }`. New async runnables should be wrapped the same way, otherwise their logs are anonymous — every recipe's healer threads share a name.
- **Concurrency**: recipes rely on `kotlinx-coroutines`, `kotlin.concurrent.atomics` (stdlib `AtomicBoolean` / `AtomicReference`), and helpers from `com.pambrose.common-utils` (`BooleanMonitor`). Several Kotlin opt-ins are enabled compiler-wide: `kotlin.time.ExperimentalTime`, `kotlin.ExperimentalUnsignedTypes`, `kotlin.concurrent.atomics.ExperimentalAtomicApi` — assume these are available without per-file `@OptIn`. Copy a collection that other threads change with `snapshot()` (`common/Snapshots.kt`), never `toList()` or `toMap()`, which throw when the only element is removed as they run; a plain loop over a concurrent collection needs no copy.
- **Locks** are thread-owned (`EtcdLock`) or instance-held (`DistributedSemaphore`), and a lost hold is cooperative: listeners fire, the holder is told on its next check, and nothing reclaims it. Each hold's `fencingToken` must grow with every conflicting grant (the mutex's grant revision, the read-write lock's rank, a permit entry's create revision). The lock recipes default to `DEFAULT_LOCK_TTL_SECS` (10 s); the other recipes use `DEFAULT_TTL_SECS` (2 s).
- **Coroutine bridges** (`coroutines/Bridges.kt`): suspending twins run the blocking call through `interruptibleOn` / `etcdInterruptible`, which turns cancellation into an interrupt and classifies failures by the job's state. A twin whose call acquires something (a hold, a permit, an item, a claim) uses `interruptibleAcquire(dispatcher, acquire, undo)`, so a cancellation that lands just as the call succeeds gives it back. Thread-owned locks run on a `confinedDispatcher`.
- **Watcher callbacks** run on jetcd's Vert.x event loop. Anything that needs another gRPC response (or contends with a lock the caller holds while waiting on gRPC) will deadlock the event loop. The `Client.watcher` extension hops callbacks onto a dedicated single-thread executor; recipes should still avoid blocking the callback on locks held by callers waiting on gRPC.

## Tests

- **Thread-based** (`*Tests.kt` under each recipe directory) — N threads in a single JVM simulate distributed clients via `blockingThreads(...)` / `nonblockingThreads(...)` in `etcd-recipes-core/src/test/kotlin/io/etcd/recipes/common/TestExtensions.kt`. For deterministic race and failure tests, `HookedClient` (same directory) wraps a real `Client` with one-shot fault hooks: before a transaction, get, delete, or lease grant, after a watch, a lost transaction response, hung lease grants, failed revokes and lock calls.
- **Fault injection** (`io.etcd.recipes.fault`) pauses, restarts, or compacts each class's own etcd container; it runs only under Testcontainers.
- **Lincheck** (`*LincheckTests.kt`) — [Lincheck](https://github.com/JetBrains/lincheck)'s model checker verifies that in-memory concurrent state behaves as if its operations ran one at a time: the provider strategies, and the connector's connection state and recorded exceptions. Each target is an `@Operation` class checked from a Kotest `StringSpec` with `ModelCheckingOptions().check(...)`. They run locally with the suite, but CI passes `-PskipLincheck` to leave them out (CPU-heavy on a 2-core runner; they once pushed the suite past its timeout). Use it for new lock-free or shared in-memory state; it needs deterministic in-JVM operations, so anything that calls etcd stays in the thread-based tests, and it can't model a JDK thread pool alongside its test threads (the connector's notifier).
- **Container-based** (`etcd-recipes-core/src/test/kotlin/io/etcd/recipes/container/Container*Test.kt`) — each participant runs as its own container coordinating through a shared etcd container. Uses `EtcdContainerNetwork`, `Participant.newContainer(...)`, and `Client.awaitResults(...)` from the `common/` test fixtures. The runners write their outcome to `/test-results/{testId}/{participantId}` as JSON; orchestrators decode the per-recipe payload type via the `ParticipantResult.payload<T>()` extension. Gated by `assumeTrue(testcontainers=true)` so default `./gradlew check` skips them cleanly.

Test JVMs fork per class (`forkEvery=1`) so background threads / etcd watch connections from one spec don't interfere with the next. `maxParallelForks = cores/2` lets multiple test classes run concurrently against the same etcd; each test namespaces its keys by class name to avoid collisions.

## Versioning

Library version lives in `gradle.properties` (`version=...`); Kotlin/dependency versions live in `gradle/libs.versions.toml`; bump both when releasing. All modules share the one version.

The published core coordinate changed in 0.12.0: `com.pambrose:etcd-recipes` → **`com.pambrose:etcd-recipes-core`** (the artifactId derives from the Gradle module name). The satellite modules publish under their own module names. The bare `etcd-recipes` prefix still names the repo, the Dokka footer, and the sibling modules — only the core module carries the `-core` suffix.

The version string is duplicated in the docs (README download snippets, `website/etcd-recipes/docs/**`); a release bumps those alongside `gradle.properties`. `git grep <old-version>` finds them all.
