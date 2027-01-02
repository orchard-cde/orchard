# Orchard

> Cloud Development Environments - Growing the Future of Code

<div align="center">

[![CI](https://img.shields.io/github/actions/workflow/status/orchard-cde/orchard/ci.yml?branch=main&logo=github&label=CI)](https://github.com/orchard-cde/orchard/actions/workflows/ci.yml)
[![GitHub release](https://img.shields.io/github/v/release/orchard-cde/orchard?logo=github&label=Release)](https://github.com/orchard-cde/orchard/releases)
[![License](https://img.shields.io/github/license/orchard-cde/orchard?logo=apache&label=License)](LICENSE)
[![GitLab mirror](https://img.shields.io/badge/mirror-gitlab.com%2Forchard--cde-FC6D26?logo=gitlab)](https://gitlab.com/orchard-cde/orchard)

</div>

Orchard is a cloud development environment (CDE) platform that provisions ready-to-code workspaces from any Git repository. Think Gitpod, but with an orchard theme.

![Planting a grove with trowel and connecting to its workspace](docs/orchard-demo.gif)

## Features

- **devcontainer Support**: Full compatibility with the `.devcontainer` specification
- **VM-based Isolation**: Each workspace runs in its own QEMU VM with Docker, or on a docker or podman engine with the container provider
- **Kubernetes provider**: Each workspace is an unprivileged pod running its devcontainer image, built without a registry (see [Kubernetes groves](docs/usage/using-orchard.md#kubernetes-groves))
- **VS Code Remote SSH**: Connect directly from your local VS Code to a VM grove
- **Web UI (Canopy)**: Manage workspaces from your browser — [separate repo](https://github.com/orchard-cde/orchard-ui)
- **CLI (Trowel)**: Plant and manage groves from the command line
- **AI Coding Assistants**: Attach AI-powered Bees to any grove — OpenCode and Claude Code today; Gemini ([#42](https://github.com/orchard-cde/orchard/issues/42)) and Codex ([#43](https://github.com/orchard-cde/orchard/issues/43)) are planned

## Quick Start

### Prerequisites

- Java 25+, with a Java 25 `java` on `PATH`: `trowel dev-server` runs orchard-server, fence and the gateway with `java -jar`
- Go 1.26+: the build compiles the acorn daemon
- Docker & Docker Compose
- QEMU for the seeded `qemu-local` provider instance, or a reachable docker or podman engine for the seeded `container` instance; the container provider builds groves on that engine with the devcontainer CLI (`npm install -g @devcontainers/cli@0.93.0`)

### Start the Platform

```bash
# Clone the repository
git clone https://github.com/orchard-cde/orchard.git
cd orchard

# Start PostgreSQL
docker compose up -d postgres

# Build the project
./gradlew build -x test

# Install the orchard-server jar (and the native trowel) into ~/.orchard/bin
./gradlew install

# Or install only the server jar
./gradlew :trellis:bootJar
mkdir -p ~/.orchard/bin
cp trellis/build/libs/trellis-<version>.jar ~/.orchard/bin/orchard-server.jar

# Start the dev server — runs orchard core (:17778) + the Canopy UI BFF (:17777)
trowel dev-server start        # open http://localhost:17777
trowel dev-server start --no-ui  # core only on :17778 (API only, no UI)
trowel dev-server start --provider container  # make the seeded container instance the default (applied only when given)
```

`trowel dev-server start` launches **two processes**:

- **orchard-server** (core, API only) on port **17778**
- **orchard-ui-backend** (Canopy UI BFF) on port **17777** — serves the Canopy UI and
  reverse-proxies `/api/**` to core. Open **http://localhost:17777** in your browser.

With `--no-auth`, the server treats every request as its built-in development cultivator,
so no sign-in or localStorage setup is needed.

The BFF binary (`orchard-ui-backend`) is downloaded automatically from orchard-ui GitHub
releases (linux-amd64, linux-arm64, macos-arm64) and cached at
`~/.orchard/bin/orchard-ui-backend`, sha256-verified against the release checksums. Pass
`--ui-version` to pin a specific orchard-ui release. For an unpublished platform, or when
working on orchard-ui itself, build it locally from the sibling `orchard-ui/` checkout:

```bash
# In the sibling orchard-ui/ repository
./gradlew :backend:nativeCompile
cp backend/build/native/nativeCompile/orchard-ui-backend ~/.orchard/bin/
```

**Fast UI-development loop** — when actively working on orchard-ui source, run the
Next.js dev server for hot-reload instead:

```bash
# In the sibling orchard-ui/ repository
npm run dev   # Next.js on :3000, talks to the core API at http://localhost:17778
```

### Using the CLI (Trowel)

```bash
# Build the CLI
./gradlew :trowel:fatJar

# Initialize configuration
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar config init

# Check server status
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar status

# Plant a grove (workspace)
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar grove plant https://github.com/user/repo

# List your groves
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar grove list

# Connect via SSH
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar grove connect <grove-id>
```

## Downloads

Pre-built artifacts are available for each [release](https://github.com/orchard-cde/orchard/releases):

| Artifact | linux-amd64 | linux-arm64 |
|---|---|---|
| **trowel** (native binary) | `trowel-linux-amd64.tar.gz` | `trowel-linux-arm64.tar.gz` |

| Artifact | File | Requires |
|---|---|---|
| **orchard-server** (jar) | `orchard-server-<version>.jar` | Java 25 |

`trowel dev-server start` looks for the server jar at `~/.orchard/bin/orchard-server.jar`.

macOS binaries are not published yet ([#146](https://github.com/orchard-cde/orchard/issues/146)).
On macOS, build from source with `./gradlew :trowel:fatJar` (see [Using the CLI](#using-the-cli-trowel)).

### Install trowel

The install script downloads the latest trowel release for your OS and architecture,
verifies its checksum, and installs it to `~/.local/bin`:

```bash
curl -fsSL https://raw.githubusercontent.com/orchard-cde/orchard/main/scripts/install-trowel.sh | bash
```

Pin a release by passing its tag, and override the install directory with `TROWEL_INSTALL_DIR`:

```bash
curl -fsSL https://raw.githubusercontent.com/orchard-cde/orchard/main/scripts/install-trowel.sh | bash -s v0.6.0
TROWEL_INSTALL_DIR=/usr/local/bin bash scripts/install-trowel.sh
```

If the install directory is not on your `PATH`, the script prints the `export PATH=...` line to add.

### Manual download

Each tarball contains a single statically-linked executable. Download, extract, and run:

```bash
# Example: download and run trowel on Linux amd64
curl -L https://github.com/orchard-cde/orchard/releases/latest/download/trowel-linux-amd64.tar.gz | tar xz
./trowel --version
```

### Verify Checksums

Each release includes a `checksums-sha256.txt` file. Verify a download with:

```bash
sha256sum --check checksums-sha256.txt --ignore-missing
```

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                 Canopy (UI) — separate repo                 │
│        Next.js / React / MUI (orchard-cde/orchard-ui)       │
├─────────────────────────────────────────────────────────────┤
│                         Trowel (CLI)                        │
│                       Picocli Commands                      │
├─────────────────────────────────────────────────────────────┤
│                      Trellis (REST API)                     │
│              Spring Boot Controllers & Services             │
├───────────────┬────────────────────────┬────────────────────┤
│    Harvest    │        Nursery         │       Apiary       │
│  Devcontainer │    Grove Providers     │   BeeKeeper (AI)   │
│    Parsing    │   (QEMU, container,    │      OpenCode      │
│               │    Kubernetes, AWS)    │  (others planned)  │
├───────────────┴────────────────────────┴────────────────────┤
│                    Vine (Substrate Exec)                    │
│      CommandRunner over SSH, container or pod exec          │
├─────────────────────────────────────────────────────────────┤
│                     Roots (Persistence)                     │
│               JPA Entities, Spring Data Repos               │
├─────────────────────────────────────────────────────────────┤
│                     Core (Domain Models)                    │
│        Grove, Plot, Fruit, Seed, Bee, Cultivator            │
└─────────────────────────────────────────────────────────────┘
```

## Themed Glossary

We use orchard/gardening terminology throughout the codebase:

| Term | Meaning |
|------|---------|
| **Grove** | A development workspace: a plot plus the fruit growing on it |
| **Cultivator** | A user who tends groves |
| **Plot** | The substrate a grove is planted in: a VM, a container engine or a Kubernetes pod; holds one or more fruit |
| **Seedling** | What is planted into a plot |
| **Sapling** | A `ROOTED` plot, ready to grow fruit |
| **Fruit** | A running devcontainer |
| **Seed** | A devcontainer.json specification |
| **Trowel** | The CLI tool for planting |
| **Canopy** | The web UI - see the forest through the trees |
| **Nursery** | Substrate provider management: acquires plots |
| **Harvest** | Building container images |
| **Trellis** | The Spring Boot application server |
| **Greenhouse** | Prebuild service for image caching (TBD) |
| **Woodshed** | Pull-through image cache for groves ([usage](docs/usage/woodshed.md)) |
| **Apiary** | AI coding assistant integration subsystem |
| **Bee** | An AI coding assistant attached to a grove |
| **BeeKeeper** | Extension point for managing a specific AI assistant type |

## Project Structure

Every Gradle module under `orchard/`, from `settings.gradle.kts`:

```
orchard/
├── core/        # Domain models (Java records, enums)
├── roots/       # Persistence: JPA entities, Spring Data repos, Flyway migrations
├── harvest/     # Devcontainer parsing (.devcontainer/devcontainer.json)
├── nursery/     # Grove providers (QEMU, container, Kubernetes, AWS; GCP and Azure stubbed)
├── vine/        # Substrate-agnostic exec: Vine, CommandRunner over SSH, container or pod exec
├── greenhouse/  # Prebuild service (image caching)
├── apiary/      # AI assistant integration (BeeKeeper extension point)
├── fence/       # Authentication: OAuth2/OIDC device flow, token issuance
├── knothole/    # Secret store: SecretVault seam, AES-GCM file vault
├── trellis/     # Spring Boot application, port 8080: REST controllers, services, DTOs
├── gateway/     # SSH gateway (MINA SSHD) relaying to VM, container and pod groves
├── woodshed/    # Pull-through OCI image cache, port 5050, its own Spring Boot app
├── acorn/       # Go agent injected into container groves for SSH parity (not a JVM module)
├── trowel/      # Picocli command-line interface
└── integration-tests/  # End-to-end tests (src/integrationTest); not compiled by ./gradlew build
```

## Documentation

For detailed documentation including architecture deep-dives and usage guides, see [docs/TOC.md](docs/TOC.md).

## Tech Stack

- **Java 25** - Modern Java with records, virtual threads, pattern matching
- **Spring Boot 4.1** - Application framework
- **PostgreSQL** - Database with Flyway migrations
- **Picocli** - CLI framework
- **QEMU/KVM** - Local VM provisioning
- **AWS EC2** - Cloud VM provisioning (GCP Compute, Azure VMs planned)
- **Gradle** - Build system with Kotlin DSL

## Configuration

### Trellis (`trellis/src/main/resources/application.yml`)

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/orchard
    username: orchard
    password: orchard
```

Providers are not configured in `application.yml`. On first start Trellis seeds two provider instances from platform defaults, `qemu-local` (the default) and `container`; manage them with `trowel provider add|edit|default|rm` and pick one per grove with `trowel grove plant --provider <name|id>`. See [Using Orchard](docs/usage/using-orchard.md#providers).

The container provider runs repository-controlled commands and mounts with the trellis user's rights on the host (`initializeCommand`, devfile `preStart`, `runArgs`, `mounts`). Use it single-tenant, with trusted repositories only. Container groves clone once at plant time, on the host, with no host git configuration, credential helpers or hooks. HTTPS URLs are the default; `ssh://` and `git@host:path` URLs also work and use the trellis host's SSH setup.

On any non-local deployment, set `orchard.gateway.ssh-host` to the gateway's public host.

### CLI (`~/.orchard/config.toml`)

```toml
active = "local"

[targets.local]
server = "http://localhost:17778"
cultivator = "<your-uuid>"
```

## Roadmap

- [ ] OAuth2/OIDC authentication
- [x] AWS EC2 cloud provider
- [ ] GCP Compute and Azure VM providers
- [ ] Workspace prebuilds and image caching
- [x] Real-time status updates (Server-Sent Events)
- [x] VS Code extension for direct integration — [orchard-vscode-extension](https://github.com/orchard-cde/orchard-vscode-extension)
- [ ] Multi-container workspace support
- [x] AI coding assistant integration — OpenCode BeeKeeper adapter
- [ ] Gemini and Codex BeeKeeper adapters ([#42](https://github.com/orchard-cde/orchard/issues/42), [#43](https://github.com/orchard-cde/orchard/issues/43))

## License

Orchard is licensed under the [Apache License, Version 2.0](LICENSE). See the [NOTICE](NOTICE) file for attribution.

## Contributing

Contributions welcome! Please read the [contribution guidelines](CONTRIBUTING.md) before submitting PRs.
