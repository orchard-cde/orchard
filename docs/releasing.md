# Releasing

Releases are cut from `main` by pushing an annotated tag `vX.Y.Z`. The tag is the only trigger for both `.github/workflows/release.yml` and the OCI image publish in `images.yml`. A tag runs the workflow files as they exist at the tagged commit, so a workflow fix must be on `main` before the tag is pushed.

## Versioning

While the project is `0.x`:

- a breaking change (`feat!`, `fix!`, `build!`, or a `BREAKING CHANGE:` footer) bumps the minor version and resets patch to 0;
- a `feat` bumps the minor version;
- a `fix`, `perf` or `revert` bumps the patch version only when shipped alone;
- `docs`, `chore`, `ci`, `test`, `style`, `refactor` and dependency bumps do not trigger a release on their own.

The version in the tag is the only version, in the GitHub release jars and in the image jars alike. Both workflows derive `-PreleaseVersion` from the tag, so `gradle.properties` and `build.gradle.kts` are not edited per release.

The `release.yml` trigger is the glob `v[0-9]+.[0-9]+.[0-9]+`, and `images.yml` validates the tag against a strict `vX.Y.Z` regex. Pre-release tags such as `v0.8.0-rc1` are not supported: they do not trigger a release.

## Cadence

Cut a release when both hold:

- `main` has at least one user-visible or breaking change since the last tag;
- at least four weeks have passed since the last tag, or a security or data-loss fix is waiting.

A single urgent fix may be released as a patch at any time. Skip a window when `main` has no releasable change. Four weeks is a judgement call, not a measured optimum: it sits between the short gaps between tags (1 to 19 days) and the long ones (38, 54 and 62 days, measured from the tag dates to v0.7.0).

## Procedure

1. Check the CI run for the commit you will tag: `gh run list --workflow=ci.yml --branch main --limit 10 --json headSha,conclusion,status,databaseId`, then find the entry whose `headSha` is that commit. Every job in that run must be `success`, including the container e2e job; `gh run view <databaseId>` lists the jobs. CI runs `./gradlew build compileIntegrationTestJava` on pushes to `main` that change code, so it is the build and unit-test gate. `ci.yml` skips docs-only pushes. If the tip of `main` is docs-only, it has no CI run: tag the latest commit that has a green run instead. Do not tag a commit whose CI run is missing, pending, cancelled or red.
2. Run the integration suite locally on that commit, from `AGENTS.md`: `sh scripts/setup-kind-e2e.sh`, then `./gradlew :integration-tests:integrationTest -Porchard.e2e.require-qemu=true -Porchard.e2e.require-container=true -Porchard.e2e.require-kubernetes=true`. Record what was covered. CI runs neither the QEMU suites nor the Kubernetes one, so this is their only coverage.
3. Re-derive the release facts: the commit list since the last tag, the tag gaps for the cadence rule, the packages' state and the ruleset requirements. Do not carry numbers over from an earlier release.
4. Build and test the grove host image on that commit: `docker build -t orchard-grove-host:dev grove-host && sh grove-host/test.sh orchard-grove-host:dev` (`podman` works too). No workflow runs this test.
5. Create an annotated tag `vX.Y.Z` on the `main` commit that passed steps 1, 2 and 4, and push it. Never move or re-point a tag after it is pushed.
6. Watch the `Release` run. The workflow does the rest: it compiles the trowel binaries and the service jars, builds and pushes the three service images and the grove host image (`orchard-grove-host`, from `grove-host/`) for both platforms, and creates the GitHub release with checksums. It runs no tests. The `release` job needs both `build` and `images`, so a failed image publish prevents the GitHub release from being created.
7. Verify (below).
8. Release notes are the workflow's auto-generated notes (`generate_release_notes: true`), with no hand-written upgrade section. For a release that includes breaking changes, the notes therefore carry no migration guidance: anyone upgrading must read the breaking PRs themselves.

## Verification

Before the tag: the green CI runs on the tagged commit (Procedure step 1), the integration suite run (Procedure step 2) and the grove host image test (Procedure step 4). `release.yml` runs no tests, so these are the only build and test evidence for the release commit.

After publish:

- `gh release view vX.Y.Z` lists all expected assets; the workflow checks `checksums-sha256.txt`.
- For each of `trellis`, `fence`, `gateway` and `grove-host`, `docker buildx imagetools inspect ghcr.io/orchard-cde/orchard-<svc>:vX.Y.Z` shows both linux/amd64 and linux/arm64, and the digest matches the one in the run's step summary.
- Each package is public: `gh api /orgs/orchard-cde/packages/container/orchard-<svc> --jq .visibility` must print `public`. The command needs the `read:packages` scope. If it prints `private`, stop and get the owner's go-ahead. Then make the package public on its page (Package settings, Danger Zone, Change visibility, Public) and tell the owner. Once public, a package cannot be made private again.
- One-time, on the first release that publishes `orchard-grove-host`: GHCR creates the package private, and a cluster cannot pull it without a pull secret until it is public. Make that change as above, with the owner's go-ahead.
- Functional test: install the published images. Each is built and pushed in one step, so no published image is started before publish; step 4 tests a local build of the grove host image, not the published one.

This does not cover the published images' runtime behaviour before publish, or the macOS trowel build, which the workflow excludes.

## Failure

- An image or build job fails on the tag: re-run the failed run on the same tag. The tag is not moved. A re-run pushes the same image tags again, so it overwrites any image that was pushed before the failure.
- A re-run cannot fix it: fix on `main` and cut the next patch. Leave the broken tag in place; deleting it is shared state and needs the owner's go-ahead.
- A GHCR tag was published but is wrong: do not overwrite it. Cut a patch. Deleting a GHCR tag also needs the owner's go-ahead.
