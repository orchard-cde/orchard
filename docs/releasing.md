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

A single urgent fix may be released as a patch at any time. Skip a window when `main` has no releasable change. Four weeks is a judgement call, not a measured optimum: it sits between the short early gaps between tags (1 to 19 days) and the two long ones (54 and 62 days).

## Procedure

1. Check the latest CI runs on `main` for the commit you will tag, for example `gh run list --workflow=ci.yml --branch main --limit 3`. Every job must be `success`, including the container e2e job. CI runs `./gradlew build compileIntegrationTestJava` on every push to `main`, so it is the build and unit-test gate. Do not tag a commit whose CI run is missing, pending or red.
2. Run the QEMU integration suite locally on that commit, from `AGENTS.md`: `./gradlew :integration-tests:integrationTest -Porchard.e2e.require-qemu=true -Porchard.e2e.require-container=true`. Record what was covered. CI does not run the QEMU suites, so this is their only coverage.
3. Re-derive the release facts: the commit list since the last tag, the tag gaps for the cadence rule, the packages' state and the ruleset requirements. Do not carry numbers over from an earlier release.
4. Create an annotated tag `vX.Y.Z` on the `main` commit that passed steps 1 and 2, and push it. Never move or re-point a tag after it is pushed.
5. Watch the `Release` run. The workflow does the rest: it compiles the trowel binaries and the service jars, builds and pushes the three images for both platforms, and creates the GitHub release with checksums. It runs no tests. The `release` job needs both `build` and `images`, so a failed image publish prevents the GitHub release from being created.
5. Check the visibility of the three packages (`orchard-trellis`, `orchard-fence`, `orchard-gateway`) after the first publish that creates them. If any is private, make it public by hand, once. Neither workflow sets visibility, and the REST API has no documented endpoint for it. On the package's page: Package settings, Danger Zone, Change visibility, Public. Once public, a package cannot be made private again. If the Public option is missing, check whether the organization allows public package creation. Later releases push new versions of existing packages and do not change their visibility, so this step is not repeated.
6. Verify (below).
7. Release notes are the workflow's auto-generated notes (`generate_release_notes: true`), with no hand-written upgrade section. For a release that includes breaking changes, the notes therefore carry no migration guidance: anyone upgrading must read the breaking PRs themselves.

## Verification

Before the tag: the green CI runs on the tagged commit (Procedure step 1) and the QEMU suite run (Procedure step 2). `release.yml` runs no tests, so the CI run is the only build and test evidence for the release commit.

After publish:

- `gh release view vX.Y.Z` lists all expected assets; the workflow checks `checksums-sha256.txt`.
- For each service, `docker buildx imagetools inspect ghcr.io/orchard-cde/orchard-<svc>:vX.Y.Z` shows both linux/amd64 and linux/arm64, and the digest matches the one in the run's step summary.
- Each package is public: `gh api /orgs/orchard-cde/packages/container/orchard-<svc> --jq .visibility` must print `public`. The command needs the `read:packages` scope. If it prints `private`, set visibility by hand as in Procedure step 5.
- Functional test: install the published image. The images are built and pushed in one step, so none is started before publish.

This does not cover the images' runtime behaviour before publish, or the macOS trowel build, which the workflow excludes.

## Failure

- An image or build job fails on the tag: re-run the failed run on the same tag. The tag is not moved, and the re-run republishes the same image tags.
- A re-run cannot fix it: fix on `main` and cut the next patch. Leave the broken tag in place; deleting it is shared state and needs the owner's go-ahead.
- A GHCR tag was published but is wrong: do not overwrite it. Cut a patch. Deleting a GHCR tag also needs the owner's go-ahead.
