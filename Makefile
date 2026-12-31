.PHONY: default help tla clean clean-all stop etcd-start etcd-stop build \
		tests tests-tc tests-container all-tests coverage kdocs \
        site clean-site check-site upgrade-site docs-check \
        lint detekt detekt-baseline zizmor advisories api-check api-dump refresh versions versions-all \
        publish-local publish-local-snapshot publish-snapshot publish-maven-central \
        release release-check _confirm-release release-tag release-promote upgrade-wrapper \
        _check-gpg-env _check-maven-central-env _check-release-tag _require-version _require-gradle-version

VERSION := $(shell sed -n 's/^version=\(.*\)/\1/p' gradle.properties)
GRADLE_VERSION := $(shell sed -n 's/^gradle-wrapper = "\(.*\)"/\1/p' gradle/libs.versions.toml)

# The zizmor release `make zizmor` runs; keep it equal to the `version:` input in
# .github/workflows/zizmor.yml so the local audit and CI's are the same.
ZIZMOR_VERSION := 1.31.1

# Releases are cut from this branch: develop, where pull requests go, or master for a hotfix
# (`make release-check RELEASE_BRANCH=master`).
RELEASE_BRANCH ?= develop

# The default branch, which holds the last release: GitHub shows it to visitors, and the docs
# site deploys from it. release-promote fast-forwards it to each release, and nothing else moves
# it but a hotfix.
RELEASED_BRANCH := master

# The commit a release publishes and tags: HEAD when make starts. It is exported, so every step
# `make release` runs gets the same commit, and publishing, tagging, and promoting refuse to run
# once HEAD has moved off it or the working tree has changed, however long the tests and the
# prompt took.
ifndef RELEASE_SHA
RELEASE_SHA := $(shell git rev-parse -q --verify HEAD 2>/dev/null)
endif
export RELEASE_SHA

# Shell text that fails, ending its error with $(1), unless HEAD is RELEASE_SHA and the working
# tree is clean.
check_release_commit = \
	head=$$(git rev-parse HEAD) && [ -n "$(RELEASE_SHA)" ] && [ "$$head" = "$(RELEASE_SHA)" ] \
		|| { echo "ERROR: HEAD is $$head, not $(RELEASE_SHA), the commit being released; $(1)" >&2; exit 1; }; \
	[ -z "$$(git status --porcelain)" ] \
		|| { echo "ERROR: the working tree is dirty; $(1)" >&2; exit 1; };

# What a release publishes, as com.pambrose:<artifact>: the modules with a public API reference
# dump, which every published module has (configurePublishing() in build.gradle.kts).
MAVEN_ARTIFACTS := $(sort $(patsubst %/api/,%,$(dir $(wildcard */api/*.api))))
MAVEN_CENTRAL_URL := https://repo1.maven.org/maven2/com/pambrose

# The uv project root: where pyproject.toml and uv.lock live. The check-site /
# upgrade-site targets cd here so `uv lock` finds the project.
WEBSITE_DIR := website

# The zensical config dir, holding zensical.toml and docs/. zensical MUST run
# with this as its working directory: pymdownx.snippets resolves base_path
# against the process CWD rather than against zensical.toml's location, so
# `zensical -f website/etcd-recipes/...` from the repo root silently finds no
# snippets. Hence the cd in the site / docs-check targets.
SITE_DIR := $(WEBSITE_DIR)/etcd-recipes

GPG_ENV = \
	ORG_GRADLE_PROJECT_signingInMemoryKey="$$(gpg --armor --export-secret-keys $$GPG_SIGNING_KEY_ID)" \
	ORG_GRADLE_PROJECT_signingInMemoryKeyId="$$GPG_SIGNING_KEY_ID" \
	ORG_GRADLE_PROJECT_signingInMemoryKeyPassword="$$(security find-generic-password -a "gpg-signing" -s "gradle-signing-password" -w)"

# Maven Central's credentials, a user token's name and password from central.sonatype.com, from the macOS keychain, as
# the signing key's passphrase is: the maven-central-username and maven-central-password entries (account
# maven-central), shared by every repository that publishes this way. They reach only the publishing commands, as the
# vanniktech plugin's mavenCentralUsername and mavenCentralPassword, never ~/.gradle/gradle.properties, which every
# Gradle build on the machine is given. Add them once with
#   security add-generic-password -a maven-central -s maven-central-username -U -w
#   security add-generic-password -a maven-central -s maven-central-password -U -w
# each of which asks for the value, so it stays out of the shell's history.
MAVEN_CENTRAL_ENV = \
	ORG_GRADLE_PROJECT_mavenCentralUsername="$$(security find-generic-password -a "maven-central" -s "maven-central-username" -w)" \
	ORG_GRADLE_PROJECT_mavenCentralPassword="$$(security find-generic-password -a "maven-central" -s "maven-central-password" -w)"

default: help

help:  ## Show this help (list of targets)
	@awk 'BEGIN {FS = ":.*?## "; printf "Usage: make <target>\n\nTargets:\n"} \
		/^[a-zA-Z0-9_-]+:.*?## / {printf "  \033[36m%-22s\033[0m %s\n", $$1, $$2}' $(MAKEFILE_LIST)

clean: ## Run gradle clean and remove the root build/ directory
	./gradlew clean
	rm -rf build

# Wipe every build / IDE / tool artifact a fresh checkout would not have.
# Stops any Gradle daemons first so .gradle is not held open.
clean-all: stop ## Wipe all build/IDE/tool artifacts (.gradle, .kotlin, build, out, default.etcd)
	./gradlew clean || true
	rm -rf .gradle .kotlin build out
	find . -type d \( -name build -o -name .gradle -o -name .kotlin -o -name out -o -name bin \) -prune -exec rm -rf {} +
	rm -rf default.etcd

stop: ## Stop running Gradle daemons
	./gradlew --stop

build: clean ## Clean and run a full build, skipping tests
	./gradlew build -x test

etcd-start: ## Start a local etcd at localhost:2379 (foreground; Ctrl-C to stop)
	./etcd-start.sh

etcd-stop: ## Gracefully stop the local etcd started by `make etcd-start`
	./etcd-stop.sh

tests: ## Run the full test suite against a local etcd at localhost:2379
	./gradlew check --rerun-tasks --no-build-cache

# DOCKER_HOST defaults to Docker Desktop's per-user routing socket on macOS
# (~/.docker/run/docker.sock) — the same socket `docker context` and
# ~/.testcontainers.properties use. Current Docker Desktop builds no longer
# serve the "raw" socket under ~/Library/Containers/...; pointing at it makes
# Testcontainers hang waiting on a dead socket. Override with
# `DOCKER_HOST=unix://...` if your setup differs.
ifeq ($(shell uname -s),Darwin)
DOCKER_HOST ?= unix://$(HOME)/.docker/run/docker.sock
endif

tests-tc: ## Run the full test suite under Testcontainers (no local etcd required)
	# Fault-injection tests (io.etcd.recipes.fault.*) only run here: they pause/restart/
	# compact their per-class etcd container and skip cleanly against a shared local etcd.
	# -PtcPreferIpv6: reach Testcontainers' Ryuk sidecar over ::1 (see build.gradle.kts).
	DOCKER_HOST="$(DOCKER_HOST)" ./gradlew check --rerun-tasks --no-build-cache -PuseTestcontainers -PtcPreferIpv6

tests-container: ## Run only the multi-container tests (each participant in its own container)
	DOCKER_HOST="$(DOCKER_HOST)" ./gradlew :etcd-recipes-core:cleanTest :etcd-recipes-core:test --tests "io.etcd.recipes.container.*" --no-build-cache -PuseTestcontainers -PtcPreferIpv6

all-tests: tests tests-tc tests-container ## Run all tests (local etcd, Testcontainers, and multi-container)

coverage: ## Generate Kover HTML + XML coverage reports and print the summary
	./gradlew koverHtmlReport koverXmlReport koverLog

kdocs: ## Generate Dokka HTML and Javadoc documentation
	./gradlew dokkaGenerate

# The site embeds code examples straight out of the Gradle test source sets, so a
# renamed snippet section breaks the docs build. This compiles the examples and
# then builds the site in strict mode, which is what CI does.
docs-check: ## Compile the doc snippets, then build the site in strict mode
	./gradlew compileTestKotlin compileTestJava
	cd $(SITE_DIR) && uv run zensical build --clean --strict

check-site:  ## Check for outdated website dependencies
	cd $(WEBSITE_DIR) && env -u VIRTUAL_ENV uv lock --upgrade --dry-run

upgrade-site:  ## Upgrade the website dependencies
	cd $(WEBSITE_DIR) && env -u VIRTUAL_ENV uv lock --upgrade

clean-site:  ## Remove generated zensical site and cache
	rm -rf $(SITE_DIR)/site
	rm -rf $(SITE_DIR)/.cache

site: clean-site  ## Serve the docs site locally with zensical
	cd $(SITE_DIR) && uv run zensical serve

tla: ## Model-check the TLA+ protocol specs in specs/ with TLC (downloads TLC once)
	./specs/tlc.sh

lint: ## Run kotlinter and detekt (style + static analysis)
	./gradlew lintKotlin detekt

detekt: ## Run detekt static analysis
	./gradlew detekt

detekt-baseline: ## (Re)generate detekt baseline files
	./gradlew detektBaseline

# Runs the pinned ZIZMOR_VERSION through uvx (uv already builds the docs site), so no
# local install is needed. zizmor reads GH_TOKEN for its online audits (actions with
# known advisories, impostor commits); borrow the gh CLI's token when it's logged in, or
# run only the offline audits. GH_TOKEN is exported only when set: zizmor rejects an empty one.
zizmor: ## Audit the GitHub Actions workflows with zizmor (the version CI runs)
	@token="$${GH_TOKEN:-$$(gh auth token 2>/dev/null)}"; \
	if [ -n "$$token" ]; then export GH_TOKEN="$$token"; else unset GH_TOKEN; echo "No GitHub token: running the offline audits only"; fi; \
	uvx zizmor@$(ZIZMOR_VERSION) .

advisories: ## Check the published modules' libraries against security advisories (needs gh, logged in)
	./gradlew advisories

api-check: ## Check the published modules' public API against their api/ reference dumps
	./gradlew checkKotlinAbi

# Run after an intended public-API change, and commit the updated api/*.api files with it
api-dump: ## Update the api/ reference dumps to the current public API
	./gradlew updateKotlinAbi

refresh: ## Force-refresh Gradle dependencies
	./gradlew --refresh-dependencies

# build.gradle.kts gives dependencyUpdates a formatter that lists only what is behind (and what
# could not be checked); versions-all names the plugin's own plain report, which also lists
# everything up to date.
versions: ## List the dependencies with newer versions, and any that could not be checked
	./gradlew dependencyUpdates --no-parallel

versions-all: ## The plugin's full dependency report, up-to-date dependencies included
	./gradlew dependencyUpdates --no-parallel --output-formatter=plain

publish-local: _require-version ## Publish artifacts to ~/.m2/repository
	./gradlew publishToMavenLocal

publish-local-snapshot: _require-version ## Publish a -SNAPSHOT to ~/.m2/repository (uses VERSION= or gradle.properties)
	./gradlew -PoverrideVersion=$(VERSION)-SNAPSHOT publishToMavenLocal

publish-snapshot: _require-version _check-gpg-env _check-maven-central-env ## Publish a -SNAPSHOT to Maven Central (requires VERSION= and GPG)
	$(GPG_ENV) $(MAVEN_CENTRAL_ENV) ./gradlew -PoverrideVersion=$(VERSION)-SNAPSHOT publishToMavenCentral

publish-maven-central: _require-version _check-gpg-env _check-maven-central-env advisories ## Publish and release the current version to Maven Central
	@$(call check_release_commit,nothing was published)
	$(GPG_ENV) $(MAVEN_CENTRAL_ENV) ./gradlew publishAndReleaseToMavenCentral

# Each step runs only if the one before it passed, so nothing is published until release-check,
# the advisories, and the full test suite have passed and you've said yes. CI's run, which
# release-check requires, leaves out the Lincheck model checks, and its results can come from
# Gradle's build cache; tests-tc runs everything afresh. Once it is published, release-tag tags
# the commit and release-promote fast-forwards master to it. The GitHub release needs a written
# summary, so creating it is printed as the next step. After a release that stopped partway,
# finish with the remaining targets: release-check refuses a version that Maven Central already
# has.
release: ## Check, test, publish VERSION to Maven Central (asks first), tag it, and move master to it
	$(MAKE) release-check
	$(MAKE) advisories
	$(MAKE) tests-tc
	@$(MAKE) --no-print-directory _confirm-release
	$(MAKE) publish-maven-central
	$(MAKE) release-tag
	$(MAKE) release-promote
	@prev=$$(git describe --tags --abbrev=0 "$(RELEASE_SHA)^" 2>/dev/null); \
	echo; \
	echo "Published $(VERSION) to Maven Central, pushed its tag, and moved $(RELEASED_BRANCH) to it."; \
	echo "It can take 10-30 minutes to appear under $(MAVEN_CENTRAL_URL)."; \
	if gh release view "$(VERSION)" >/dev/null 2>&1; then \
		echo "The GitHub release $(VERSION) already exists."; \
	else \
		echo "Next: create the GitHub release (tag $(VERSION), title v$(VERSION)) with a summary that ends with"; \
		echo "  **Full Changelog**: https://github.com/pambrose/etcd-recipes/compare/$$prev...$(VERSION)"; \
		echo "  gh release create $(VERSION) --verify-tag --title v$(VERSION) --notes-file <notes>"; \
	fi; \
	if [ "$(RELEASE_BRANCH)" = "$(RELEASED_BRANCH)" ]; then \
		echo "Then merge $(RELEASED_BRANCH) into develop with a merge commit (contributing.md's Hotfixes)."; \
	fi

_confirm-release:
	@echo "About to publish $(VERSION) from $$(git rev-parse --short "$(RELEASE_SHA)"). A Maven Central release can't be removed."
	@for artifact in $(MAVEN_ARTIFACTS); do echo "  com.pambrose:$$artifact:$(VERSION)"; done
	@printf 'Continue? [y/N] ' && read ans && [ "$$ans" = "y" ] || { echo "Nothing published."; exit 1; }

# Publishes nothing. The commit's CI checks include the full test suite, which pull requests
# don't run, so "build & test" must be among them: with [skip ci], say, a lone passing check
# could be the whole list. Maven Central must answer 404 for each artifact at VERSION: any other
# answer, a failed connection included, fails the check.
release-check: _require-version _check-gpg-env _check-maven-central-env ## Fail unless this checkout is fit to release VERSION (publishes nothing)
	@$(call check_release_commit,a release is cut from a clean checkout)
	@branch=$$(git rev-parse --abbrev-ref HEAD); [ "$$branch" = "$(RELEASE_BRANCH)" ] \
		|| { echo "ERROR: releases are cut from $(RELEASE_BRANCH), not $$branch" >&2; exit 1; }
	@git fetch -q origin $(sort $(RELEASE_BRANCH) $(RELEASED_BRANCH)) \
		&& [ "$$(git rev-parse HEAD)" = "$$(git rev-parse origin/$(RELEASE_BRANCH))" ] \
		|| { echo "ERROR: HEAD is not origin/$(RELEASE_BRANCH); pull or push first" >&2; exit 1; }
	@git merge-base --is-ancestor origin/$(RELEASED_BRANCH) HEAD \
		|| { echo "ERROR: origin/$(RELEASED_BRANCH) has commits HEAD lacks, so it can't fast-forward to the release;" \
			"merge it into $(RELEASE_BRANCH) first" >&2; exit 1; }
	@$(MAKE) --no-print-directory _check-release-tag
	@runs=$$(gh api "repos/{owner}/{repo}/commits/$$(git rev-parse HEAD)/check-runs" --paginate \
		--jq '.check_runs[] | "\(.status) \(.conclusion) \(.name)"') \
		|| { echo "ERROR: could not read HEAD's CI checks from GitHub; is gh logged in?" >&2; exit 1; }; \
	failed=$$(echo "$$runs" | grep -Ev '^(completed (success|skipped|neutral) |$$)' | sed 's/^/  /'); \
	[ -z "$$failed" ] || { printf 'ERROR: CI has not passed for HEAD:\n%s\n' "$$failed" >&2; exit 1; }; \
	echo "$$runs" | grep -qFx 'completed success build & test' \
		|| { echo "ERROR: CI's full test suite (build & test) has not run for HEAD" >&2; exit 1; }
	@for artifact in $(MAVEN_ARTIFACTS); do \
		code=$$(curl -sI -o /dev/null -w '%{http_code}' "$(MAVEN_CENTRAL_URL)/$$artifact/$(VERSION)/$$artifact-$(VERSION).pom"); \
		case "$$code" in \
			404) ;; \
			200) echo "ERROR: com.pambrose:$$artifact:$(VERSION) is already on Maven Central; bump the version, or" \
				"finish a release that stopped partway with make release-tag and make release-promote" >&2; exit 1;; \
			*) echo "ERROR: could not check Maven Central for com.pambrose:$$artifact:$(VERSION) (HTTP $$code)" >&2; exit 1;; \
		esac; \
	done
	@echo "Ready to release $(VERSION) from $$(git rev-parse --short HEAD)"

# `gh release create` tags the default branch, master, when the tag doesn't exist, which is the
# previous release, and the repository's tags can't be moved or deleted. So push the tag from the
# released commit first, then create the release on it with --verify-tag. A tag already on HEAD,
# from a release that stopped partway, is pushed again; one on another commit fails.
release-tag: _require-version _check-release-tag ## Tag HEAD as VERSION and push the tag (make release runs it after publishing)
	@$(call check_release_commit,nothing was tagged)
	@git rev-parse -q --verify "refs/tags/$(VERSION)" >/dev/null || git tag "$(VERSION)"
	@git push --quiet origin "refs/tags/$(VERSION)" \
		&& echo "Tagged $$(git rev-parse --short HEAD) as $(VERSION) and pushed the tag"

# make release's last step. The push is never forced, so a master that has commits the release
# lacks is refused, not overwritten; master's branch protection lets only an admin push to it.
# CI then runs on master, and its success deploys the docs site. A hotfix, released from master,
# has nothing to push.
release-promote: _require-version ## Fast-forward master to the release (make release runs it after tagging)
	@$(call check_release_commit,nothing was pushed)
	@tagged=$$(git rev-parse -q --verify "refs/tags/$(VERSION)^{commit}"); \
	[ -n "$$tagged" ] && [ "$$tagged" = "$$(git rev-parse HEAD)" ] \
		|| { echo "ERROR: HEAD isn't tagged $(VERSION); make release-tag tags it" >&2; exit 1; }; \
	git push --quiet origin "HEAD:refs/heads/$(RELEASED_BRANCH)" \
		&& echo "Fast-forwarded $(RELEASED_BRANCH) to $$(git rev-parse --short HEAD), the $(VERSION) release"

# Gradle's documented upgrade procedure: the first run rewrites
# gradle-wrapper.properties using the *old* wrapper jar; the second run
# regenerates the wrapper itself with the new version.
upgrade-wrapper: _require-gradle-version ## Upgrade the Gradle wrapper to the version pinned in libs.versions.toml
	./gradlew wrapper --gradle-version=$(GRADLE_VERSION) --distribution-type=bin
	./gradlew wrapper --gradle-version=$(GRADLE_VERSION) --distribution-type=bin

_check-gpg-env:
	@if [ -z "$$GPG_SIGNING_KEY_ID" ]; then \
		echo "Error: GPG_SIGNING_KEY_ID is not set" >&2; exit 1; \
	fi
	@if ! gpg --list-secret-keys "$$GPG_SIGNING_KEY_ID" >/dev/null 2>&1; then \
		echo "Error: no GPG secret key found for GPG_SIGNING_KEY_ID=$$GPG_SIGNING_KEY_ID" >&2; exit 1; \
	fi
	@if ! security find-generic-password -a "gpg-signing" -s "gradle-signing-password" -w >/dev/null 2>&1; then \
		echo "Error: keychain entry 'gradle-signing-password' (account 'gpg-signing') not found" >&2; exit 1; \
	fi

# Fails, naming the keychain entry and never its value, when either of Maven Central's credentials is missing or empty
_check-maven-central-env:
	@for entry in maven-central-username maven-central-password; do \
		if [ -z "$$(security find-generic-password -a 'maven-central' -s "$$entry" -w 2>/dev/null)" ]; then \
			echo "ERROR: keychain entry '$$entry' (account 'maven-central') is missing or empty; add it with: security add-generic-password -a maven-central -s $$entry -U -w" >&2; \
			exit 1; \
		fi; \
	done

# Fails when VERSION's tag is on another commit than HEAD. One on HEAD is that of a release that
# stopped partway.
_check-release-tag:
	@tagged=$$(git rev-parse -q --verify "refs/tags/$(VERSION)^{commit}"); \
	[ -z "$$tagged" ] || [ "$$tagged" = "$$(git rev-parse HEAD)" ] \
		|| { echo "ERROR: tag $(VERSION) is on another commit; bump the version" >&2; exit 1; }

_require-version:
	@[ -n "$(VERSION)" ] || { echo "ERROR: Could not determine project version from gradle.properties" >&2; exit 1; }

_require-gradle-version:
	@[ -n "$(GRADLE_VERSION)" ] || { echo "ERROR: Could not determine gradle version from gradle/libs.versions.toml" >&2; exit 1; }
