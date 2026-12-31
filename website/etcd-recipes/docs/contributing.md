# Contributing

Source: [github.com/pambrose/etcd-recipes](https://github.com/pambrose/etcd-recipes).
Licensed [Apache 2.0](https://github.com/pambrose/etcd-recipes/blob/master/License.txt).

## Building

JDK 17 and the Gradle wrapper. `make help` lists every target.

```bash
make build         # ./gradlew clean build -x test
make tests         # full suite against a local etcd at localhost:2379
make tests-tc      # full suite against an ephemeral Testcontainers etcd (needs Docker)
make all-tests     # local, Testcontainers and multi-container variants in sequence
make tla           # model-check the TLA+ protocol specs in specs/ with TLC
make lint          # ./gradlew lintKotlin detekt
make zizmor        # audit the GitHub Actions workflows with zizmor
make api-check     # check the published public API against the api/ dumps
make api-dump      # update the api/ dumps after an intended API change
make coverage      # Kover HTML + XML + summary
make kdocs         # Dokka API docs
make versions      # dependencies with newer versions, and any that could not be checked
make versions-all  # the full dependency report, up-to-date ones included
```

`make tests` expects an etcd at `http://localhost:2379`:

```bash
./etcd-start.sh  # start          (or: make etcd-start)
./etcd-stop.sh   # graceful shutdown — SIGTERM, then SIGKILL after 10s
```

A single test class:

```bash
./gradlew :etcd-recipes-core:test --tests "io.etcd.recipes.barrier.DistributedBarrierTests"
```

## Modules

| Module | Published as |
| --- | --- |
| `etcd-recipes-core` | `com.pambrose:etcd-recipes-core` |
| `etcd-recipes-jackson` | `com.pambrose:etcd-recipes-jackson` |
| `etcd-recipes-micrometer` | `com.pambrose:etcd-recipes-micrometer` |
| `etcd-recipes-spring-boot-starter` | `com.pambrose:etcd-recipes-spring-boot-starter` |
| `etcd-recipes-ktor` | `com.pambrose:etcd-recipes-ktor` |
| `etcd-recipes-examples` | — runnable examples |
| `etcd-recipes-test-runners` | — test-only shadow JAR |

## Tests

**Thread-based** (`*Tests.kt` beside each recipe) — N threads in one JVM simulate
distributed clients via `blockingThreads(...)` / `nonblockingThreads(...)` from
`TestExtensions.kt`.

**Container-based** (`container/Container*Test.kt`) — each participant runs in its own
container against a shared etcd container. Gated by `assumeTrue(testcontainers=true)`, so a
default `./gradlew check` skips them.

**Lincheck** (`*LincheckTests.kt`) — [Lincheck](https://github.com/JetBrains/lincheck)
model-checks in-memory concurrent state for linearizability: the service provider
strategies, and `EtcdConnector`'s connection state and recorded exceptions. They run with
the rest of the suite locally and need no etcd. CI leaves them out (`-PskipLincheck`):
they're CPU-heavy, and on a 2-core runner they pushed the suite past its timeout. Reach for one when a change touches shared
in-memory state that several threads update at once.

**TLA+ specs** (`specs/`) — the counted barrier's rounds, the read-write lock's admission,
and the work queue's claims are specified in TLA+, modeling the code one RPC per action with
leases expiring and responses lost between them. `make tla` runs
[TLC](https://github.com/tlaplus/tlaplus) over every model (`specs/tlc.sh` fetches a
pinned, checksum-verified TLC once, and needs only Java), and CI runs them on every pull
request. A change to one of those protocols should update its spec; `specs/README.md` maps
each spec to the code and lists what it checks.

Test JVMs fork per class (`forkEvery = 1`) so one spec's background threads and watch
connections cannot bleed into the next. `maxParallelForks` lets classes run concurrently
against one etcd, so **each test namespaces its keys by class name**. Keep doing that.

New Kotlin tests use [Kotest](https://kotest.io) with `StringSpec()` and an `init {}`
block, plus MockK where it helps.

## Adding a recipe

1. Compose the existing extensions in `common/` rather than reaching into jetcd directly.
2. Extend `EtcdConnector` for anything stateful — it gives you the lifecycle, the
   exception list, connection state and `close()`.
3. Raise `EtcdRecipeException` / `EtcdRecipeRuntimeException`, not jetcd types.
4. Add Kotest tests under `etcd-recipes-core/src/test/kotlin/`.
5. Add a runnable example under `etcd-recipes-examples/`.
6. Document it here, with a compiled snippet (below).

## Documentation

This site is [Zensical](https://zensical.org), under `website/`.

```bash
make site          # serve locally (wipes the previous build first)
make docs-check    # compile the snippets, then build in strict mode — what CI checks
make clean-site    # remove the generated site/ and .cache/
make check-site    # report outdated website dependencies (dry run)
make upgrade-site  # upgrade website dependencies, rewriting uv.lock
```

`make site` serves the site; `make docs-check` is the one that builds it, and it is what
you want before pushing.

### Code examples are compiled, not pasted

No example on this site is typed into a Markdown file. Every one is a real source file in a
Gradle **test source set**, embedded at build time by `pymdownx.snippets`. `./gradlew
compileTestKotlin compileTestJava` type-checks all of them against the real API on every CI
run, so an example cannot silently rot when the library changes.

They live in the module whose API they document:

```
etcd-recipes-core/src/test/kotlin/website/      Kotlin
etcd-recipes-core/src/test/java/website/        Java
etcd-recipes-<satellite>/src/test/…/website/<module>/
```

!!! note "Why the satellites need their own"

    `etcd-recipes-core`'s test source set cannot see the satellite modules — they depend on
    core, not the reverse. So Spring, Ktor, Jackson and Micrometer examples live in their
    own module's `src/test`, and `zensical.toml` lists each one in `base_path`.

### Adding an example

Write a plain function that is never called, and mark the interesting part:

```kotlin
fun basicMutex(client: Client) {
  // --8<-- [start:basic]
  DistributedMutex(client, "/locks/orders").use { mutex ->
    mutex.withLock { /* ... */ }
  }
  // --8<-- [end:basic]
}
```

Then embed it:

````markdown
=== "Kotlin"

    ```kotlin
    --8<-- "kotlin/website/locks/MutexSnippets.kt:basic"
    ```

=== "Java"

    ```java
    --8<-- "java/website/locks/MutexSnippets.java:basic"
    ```
````

Run `make docs-check` and you are done.

### Rules

- **They are not tests.** No Kotest specs, no assertions, no `main()`. Plain functions,
  never invoked. They exist to be compiled.
- **Section names must match `[a-z][-_0-9a-z]*`** — lowercase, digits, `-`, `_`. `try-lock`
  works; `tryLock` will not match, and the section silently will not render.
- **kotlinter and detekt lint them** like any other source. Keep them small.
- **Prefer showing both languages.** Coroutines are the honest exception.
- A dangling snippet reference **fails** the build (`check_paths = true`) rather than
  rendering an empty block. That is deliberate — please keep it that way.

!!! warning "zensical must run from `website/etcd-recipes`"

    `pymdownx.snippets` resolves `base_path` against the process working directory, not
    against `zensical.toml`'s location, so `zensical build -f website/etcd-recipes/zensical.toml`
    from the repo root finds no snippets. Every `make` target cds first.

## Branches

Pull requests go to `develop`, which holds everything merged for the next release. `master`,
the default branch, holds the last release: it's what GitHub shows visitors, and what this
site is built from. GitHub offers `master` as a new pull request's base, so name `develop`:

```bash
git fetch origin
git switch --no-track -c my-change origin/develop
gh pr create --base develop
```

A pull request into `master` fails the **Check base branch** job unless its branch is a
`hotfix/` one. Move one that was opened there with `gh pr edit <number> --base develop`.
Dependabot's security updates always open against `master`, so they need that too.

## Versioning

The library version lives in `gradle.properties`; Kotlin and dependency versions in
`gradle/libs.versions.toml`. All modules share the one version.

Releasing bumps `gradle.properties`, moves the `CHANGELOG.md` `[Unreleased]` section under
the new heading, adds a `RELEASE_NOTES.md` entry, and updates the coordinates quoted in the
docs — the README download snippets plus several pages on this site. They are all literal
version strings, so:

```bash
git grep -F '0.14.0'   # find every reference to the outgoing version
```

is the reliable way to catch them; do not rely on the list of files staying accurate.

## Releasing

Merge those changes to `develop`, wait for CI to pass there, then run `make release` from an
up-to-date `develop`. It needs Docker, a logged-in `gh`, and the
[publishing credentials](#publishing-credentials), and it stops at the first step that fails:

1. `make release-check` publishes nothing. It fails unless the checkout is clean and is what
   `origin/develop` has, CI passed for the commit with the full test suite, the version isn't
   tagged on another commit or already on Maven Central, `master` can fast-forward to it, and
   the publishing credentials are there.
2. `make advisories` and `make tests-tc` check the dependencies and run the full test suite,
   with the Lincheck model checks that CI leaves out.
3. It lists what it is about to publish and asks. Nothing has been published before this, and
   a Maven Central release can't be removed.
4. `make publish-maven-central` signs every module, publishes it, and releases it to Maven
   Central.
5. `make release-tag` tags the commit with the version and pushes the tag.
6. `make release-promote` fast-forwards `master` to the release. CI runs there, and once it
   passes, this site deploys.

Leave the checkout alone while it runs: publishing, tagging, and promoting refuse to go on once
`HEAD` or a file has changed. If it stops after publishing, check out the released commit and run
the remaining steps by hand, since `make release-check` refuses a version that Maven Central has.

Then create the GitHub release with the command it prints,
`gh release create <version> --verify-tag --title v<version> --notes-file <notes>`. Without the
tag, that would tag `master`, and a pushed tag can't be moved or deleted.

`master` moves only by that fast-forward, so never merge, squash, or rebase `develop` into it:
the two histories would part, and the next release couldn't fast-forward.

### Hotfixes

A fix the last release can't wait for goes to `master`, since `develop` holds work the release
doesn't have:

1. Branch from `master` with a `hotfix/` name
   (`git switch --no-track -c hotfix/<name> origin/master`) and open the pull request with
   `gh pr create --base master`. A fix to this site is done once that merges: it deploys when
   CI passes on `master`.
2. For a patch release, bump the version on the hotfix branch too. Once it's merged, run
   `make release RELEASE_BRANCH=master` from an up-to-date `master`. Its last step,
   `make release-promote`, then has nothing to push.
3. Merge `master` into `develop`, through a branch of `develop`, and merge that pull request
   with a merge commit, never a squash. `develop` then has everything `master` does, so the
   next release can fast-forward it:

    ```bash
    git fetch origin
    git switch --no-track -c merge-master-into-develop origin/develop
    git merge --no-ff origin/master
    git push -u origin merge-master-into-develop
    gh pr create --base develop
    gh pr merge --merge
    ```

### Publishing credentials

`make publish-maven-central`, and `make publish-snapshot`, which publishes a `-SNAPSHOT` of the
version instead, both need `GPG_SIGNING_KEY_ID` naming a key in the local GPG keyring, and they
read their secrets from the macOS keychain:

| Keychain entry | Account | Holds |
| --- | --- | --- |
| `gradle-signing-password` | `gpg-signing` | The signing key's passphrase |
| `maven-central-username` | `maven-central` | The name of a user token from [central.sonatype.com](https://central.sonatype.com) |
| `maven-central-password` | `maven-central` | That token's password |

The secrets reach only those two Gradle runs, as environment variables, never
`~/.gradle/gradle.properties`, which every Gradle build on the machine reads. Add the
token once; `-w` with no value prompts for it, which keeps it out of the shell's history:

```bash
security add-generic-password -a maven-central -s maven-central-username -U -w
security add-generic-password -a maven-central -s maven-central-password -U -w
```

A missing or empty entry stops the target before Gradle starts, naming the entry but not
its value.

## CI

`.github/workflows/ci.yml` has two jobs:

- **TLA+ models** — `./specs/tlc.sh`, on every pull request and every push to `develop` or
  `master`.
- **Build & test** — `detekt`, then, on a pull request, only a compile of every main and
  test source set (the website's snippet sources included), `lintKotlin`, and
  `checkKotlinAbi` (the published API against the `api/` dumps). A push to `develop` or
  `master` runs the full suite instead, less the Lincheck checks:
  `check koverXmlReport -PuseTestcontainers -PskipLincheck`, with a coverage upload.

!!! warning "Pull-request CI does not run the tests"

    The Testcontainers suite takes 30+ minutes on a hosted runner, so a pull request is
    only compiled, linted, and API-checked. Run `make tests-tc` locally and see it pass
    before the PR merges; the full run on `develop` is a check after the fact, though a
    release needs it to have passed.

!!! note "`check` and `koverXmlReport` must stay in one Gradle invocation"

    Splitting them changes the `-PuseTestcontainers` input, which invalidates the test
    cache and makes the rerun hang against `localhost:2379`. The comments in `ci.yml`
    record this and the codecov report-path quirk — read them before editing.

`.github/workflows/docs.yml` builds the site on every PR and every push to `develop`. It
deploys only after CI passes on a push to `master`, building the commit CI verified, so a site
whose snippets no longer compile never goes out, and the live site describes the last release.

`.github/workflows/zizmor.yml` audits the workflows with
[zizmor](https://docs.zizmor.sh) on every pull request and push to `develop` or `master`, and its
**Audit workflows** job must pass before a PR can merge. `make zizmor` runs the same
release locally. Every action is pinned to a commit SHA with its release in a trailing
comment; Dependabot (`.github/dependabot.yml`) proposes the week's action updates in one
PR, once a release is a week old. Gradle and website dependencies are updated by hand
(`make versions`, `make check-site`).

`.github/workflows/cleanup.yml` prunes the Actions run list every Monday: cancelled and
skipped runs after a week, and other runs after 30 days, when GitHub deletes their logs,
keeping each workflow's newest 10 of those. Started by hand, it defaults to a dry run that
only lists what it would delete. Keep its 30 days equal to the repository's log retention
(Settings > Actions > General).
