# Contributing to Orchard

Contributions are welcome. Please open an issue or pull request and follow the conventions below.

## Dev Server (Two-Process Model)

`trowel dev-server start` launches two processes:

- **orchard-server** (core, API only) on port **17778**
- **orchard-ui-backend** (Canopy UI BFF) on port **17777** — serves the Canopy UI and
  reverse-proxies `/api/**` to core

Open **http://localhost:17777** in your browser. Use `--no-ui` to run core only (`:17778`).

### Dev Mode UI Authentication

When running `trowel dev-server start` in dev mode (oauth2 disabled), the UI automatically
authenticates as the cultivator configured in trowel. Requests from the BFF are proxied
through to core, so auto-auth works transparently. To test as a different cultivator,
set the `X-Cultivator-Id` header via browser localStorage.

### orchard-ui-backend Binary

The `orchard-ui-backend` BFF binary is downloaded automatically from orchard-ui GitHub
releases. Until a pre-built binary is published for your platform (macOS builds are not
yet available), build it locally from the sibling `orchard-ui/` checkout:

```bash
./gradlew :backend:nativeCompile
cp backend/build/native/nativeCompile/orchard-ui-backend ~/.orchard/bin/
```

## Releasing

Releases are cut from `main` by tag; see [docs/releasing.md](docs/releasing.md).

## Code cleanup with OpenRewrite

OpenRewrite artifacts are published by the [Code Genome Project](https://codegenomeproject.org/),
which requires a download token. The plugin is therefore opt-in: `build.gradle.kts` applies
`gradle/openrewrite.gradle` only when the `codegenomePassword` Gradle property is set, and a build
without it never contacts that repository.

To run the recipes locally, sign in to the Code Genome Project, copy the download token it shows,
and add it to `~/.gradle/gradle.properties`. The username is not validated; the email you signed
in with is the convention:

```properties
codegenomeUsername=<your sign-in email>
codegenomePassword=<your download token>
```

A personal token serves only the Apache-2.0 modules. Modules under the Moderne Source Available
License, such as `rewrite-static-analysis`, `rewrite-testing-frameworks` and `rewrite-spring`,
are served only to Moderne customers and return 403, so the active recipes use none of them.

Then:

```bash
./gradlew --no-parallel rewriteDryRun   # report under build/reports/rewrite/
./gradlew --no-parallel rewriteRun      # apply the active recipes
```

`--no-parallel` matters: the rewrite tasks resolve every subproject's classpath from the root
project, which Gradle refuses under parallel execution, and the plugin then parses without
those dependencies.

The weekly `OpenRewrite` workflow runs the same tasks with the organisation's `CGP_USERNAME` and
`CGP_ACCESS_TOKEN` secrets and opens a pull request with the result.
