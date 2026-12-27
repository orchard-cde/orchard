# Orchard - Agent Context

## Project Overview

Orchard is a cloud development environment (CDE) platform - a competitor to Gitpod/Ona. It provisions VMs, containers or Kubernetes pods with devcontainers for developers, with planned integration into the Moderne ecosystem (code modernization via OpenRewrite).

## Themed Naming Convention

Everything in this project uses orchard/gardening terminology:

| Term | Technical Meaning | Notes |
|------|-------------------|-------|
| **Orchard** | The entire platform | Root project name |
| **Grove** | A workspace | A plot plus the fruit growing on it |
| **Cultivator** | A user/developer | Who tends the groves |
| **Plot** | The substrate a grove is planted in: a VM, a container engine, or a Kubernetes pod | `Plot` — sealed: `VmPlot`, `ContainerPlot` (`EngineContainerPlot`, `PodPlot`); holds one or more fruit |
| **Seedling** | What is planted into a plot | Described by `SeedlingSpec` (plot configuration plus metadata) |
| **Sapling** | A `ROOTED` plot, ready to grow fruit | `PlotState.ROOTED` — the provider has an operational substrate |
| **Fruit** | A devcontainer instance | Running development environment, grown on a plot |
| **Seed** | A devcontainer.json spec | Blueprint for growing fruit |
| **Trowel** | The CLI tool | Hand tool for planting |
| **Canopy** | The web UI (separate repo: `orchard-cde/orchard-ui`) | Next.js / React / MUI app |
| **Nursery** | Substrate provider management | Where plots are acquired and seedlings planted |
| **Provider instance** | A configured instance of a provider type, stored in `provider_instances` and managed at runtime | `ProviderInstance`; one `GroveProvider` is built per instance; `qemu-local` and `container` are seeded |
| **Grove Provider** | The one substrate abstraction | `GroveProvider` — acquire a substrate, grow/compost fruit on it, reach into it; one implementation per provider type, one built provider per instance |
| **Harvest** | Container/image building | Preparing fruit |
| **Roots** | Persistence layer | Database/storage |
| **Trellis** | The Spring Boot application server | Support structure wiring all modules together |
| **Greenhouse** | Prebuild service | Pre-built images and caching |
| **Woodshed** | Image cache | Pull-through OCI cache for groves; its own Spring Boot app |
| **Vine** | Substrate-agnostic exec seam | `GroveProvider.vine(Plot)`: carries commands into the grove; `docker exec`/`podman exec` for container groves, `/.orchard/enter` over the Kubernetes exec API for pod groves, SSH for VMs |
| **Host** | Where git and the docker/devcontainer CLIs run | `GroveProvider.host(Plot)`: the VM over SSH, the local machine for a container grove, or a pod over the Kubernetes exec API (the plant pod until the grove pod exists). `vine` reaches into the grove, `host` runs beside it |
| **Apiary** | AI assistant integration | BeeKeeper extension point — OpenCode, Claude, Gemini, Codex |
| **Knothole** | Secret store | `SecretVault` seam; `FileSecretVault` encrypts values with AES-GCM under a local master key; `SecretInjector` delivers a devcontainer's declared secrets into the grove |
| **Fence** | Authentication subsystem | The boundary; OAuth2/OIDC device flow + token issuance |
| **Gateway** | SSH jumphost relaying to groves | Not yet gardening-named — see #223 |

## Module Structure

```
orchard/
├── core/       # Domain models (records, enums)
├── roots/      # JPA entities, Spring Data repos, Flyway migrations
├── harvest/    # DevcontainerParser - parses .devcontainer/devcontainer.json
├── nursery/    # GroveProvider (the substrate seam), QemuGroveProvider, KubernetesGroveProvider, FruitGrower
├── vine/       # Substrate-agnostic exec abstraction - Vine, CommandRunner, SshVine, PodExec, KubernetesClients
├── greenhouse/ # Prebuild service - ImageBuilder, PrebuildScheduler, PrebuildService
├── apiary/     # AI assistant integration - BeeKeeper extension point
├── fence/      # Authentication subsystem - OAuth2/OIDC device flow + token issuance
├── knothole/   # Secret store - SecretVault seam, AES-GCM file vault
├── trellis/    # Spring Boot app entry point (port 8080) + REST controllers, services, DTOs
├── gateway/    # SSH gateway - MINA SSHD jumphost relaying SSH to VM plots and exec sessions into container and pod groves
├── woodshed/   # Pull-through OCI image cache (port 5050), its own Spring Boot app
└── trowel/     # Picocli CLI application
```

There is no `api/` module. Its controllers, services, and DTOs live under
`trellis/src/main/java/dev/orchard/api/` — the package name survived the module merge, so the
path looks like two modules but is one. `integration-tests/` also exists, holding the e2e
`src/integrationTest` source set; note that `./gradlew build` does NOT compile it.

## Tech Stack

- **Language**: Java 25 (records, virtual threads, pattern matching)
- **Build**: Gradle 9 with Kotlin DSL
- **Framework**: Spring Boot 4.1
- **Database**: PostgreSQL with Flyway migrations
- **CLI**: Picocli 4.7.6
- **Grove providers**: QEMU (local VM), container (a docker/podman engine via the devcontainer CLI), Kubernetes (one unprivileged pod per grove that is the dev container, on a volume holding its filesystem; images are built and unpacked in one plant pod with no registry; nothing is `privileged`, the grove namespace must hold the admission policy in `deploy/kubernetes/`, and what a devcontainer asks that a pod cannot give is ignored with a warning; a compose devcontainer is built from its one service; Gateway serves one cluster, from its own config), AWS EC2 (GCP and Azure stubbed). Providers are configured as instances (`trowel provider add <type>`, `/api/nursery/providers`); the first start seeds `qemu-local` (default) and `container`; a `kubernetes` instance is added by hand. Nothing reads provider settings from `application.yml`, except `orchard.woodshed.url` / `registries`, which QEMU, EC2 and Kubernetes instances fall back to

## Key Patterns

### Domain Models (core/)
All domain objects are Java records with factory methods:
- `Grove.plant(cultivatorId, name, repoUrl, branch)`
- `VmPlot.germinate(groveId, providerId, seedlingSpec)` (providers call it via `GroveProvider.reserve`)
- `Fruit.bud(groveId, plotId, seed)`

### State Machines
Each entity has a state enum with gardening-themed states:
- `GroveState`: PREPARING → PLANTING → GROWING → FLOURISHING (or BLIGHTED); stop → DORMANT, start → PLANTING; clear → CLEARING → CLEARED (or ORPHANED)
- `PlotState`: GERMINATING → SPROUTING → ROOTED → WILTING → DORMANT | WITHERED (or BLIGHTED on provisioning failure); water returns DORMANT to ROOTED.
- `FruitState`: BUDDING → RIPENING → RIPE (or ROTTED)

### Async Provisioning
VM and container provisioning is async via `CompletableFuture`. The `GroveService.plantGrove()` resolves the provider instance (the request's `provider`, else the default) and returns immediately while provisioning continues in background on the provider named by the plot's `providerId`.

## Running the Project

```bash
# Start PostgreSQL
docker compose up -d postgres

# Run API server
./gradlew :trellis:bootRun

# For the web UI (Canopy), see: https://github.com/orchard-cde/orchard-ui

# Use CLI
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar status
```

## Verifying a Feature

CI runs `./gradlew build compileIntegrationTestJava`, which compiles the integration tests, and a
separate "Container e2e" job that runs `ContainerGroveE2ETest` on a hosted runner; the QEMU
suites, `FruitGrowerIT` among them, and `KubernetesGroveE2ETest` never run in CI. Before declaring a feature complete, run both of these
locally and report the results:

```bash
./gradlew build
./gradlew :integration-tests:integrationTest -Porchard.e2e.require-qemu=true -Porchard.e2e.require-container=true
```

The integration suite boots real QEMU VMs and plants this repository (its `.devcontainer`, from
`main`, or the pushed branch named by `-Porchard.e2e.branch=<branch>`) as the grove fixture; it
takes several minutes. `-Porchard.e2e.require-qemu=true` makes a
missing QEMU prerequisite fail instead of silently skipping the VM tests. `prepareQemuBaseImage`
downloads the base image on first run. Prerequisites: `qemu-system-*` and `qemu-img`, `mkisofs` or
`genisoimage`, an `~/.ssh/orchard_ed25519` key pair, and a container runtime for Testcontainers
(with podman, set `DOCKER_HOST` to the podman socket, `TESTCONTAINERS_RYUK_DISABLED=true`, and
`TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock` — LocalStack bind-mounts the socket,
and the path must be the one inside the podman machine, not the host-side `DOCKER_HOST` path).
`ContainerGroveE2ETest` plants the same fixture on the container provider; `-Porchard.e2e.require-container=true` makes a missing prerequisite fail instead of skipping. Prerequisites: a reachable docker or podman engine and `npm install -g @devcontainers/cli@0.93.0`.
`KubernetesGroveE2ETest` plants its own fixture (`integration-tests/src/integrationTest/resources/kubernetes-fixture`,
served by a git pod in the cluster; this repository's devcontainer uses docker-in-docker, which pod
groves ignore with a warning, so it would have no Docker daemon) on kind and reaches it over SSH through a real gateway. It reads only the kubeconfig the setup script writes (`ORCHARD_E2E_KUBECONFIG`, default
`~/.kube/orchard-e2e.config`), so run the script first; without the cluster the test is skipped unless
`-Porchard.e2e.require-kubernetes=true`. Prerequisites: `kind`, `kubectl`, docker or podman, and the
OpenSSH client. Cluster DNS fails on a host that has run out of inotify instances
(`fs.inotify.max_user_instances`). On a rootless engine the script gives the node a BuildKit image with
user ID ranges that fit it.

```bash
sh scripts/setup-kind-e2e.sh
./gradlew :integration-tests:integrationTest --tests '*KubernetesGroveE2ETest' --rerun -Porchard.e2e.require-kubernetes=true
```

Every test must pass; any failure is a regression.

Any change that builds an OCI image must test the built image before it is published: start it and confirm it reaches a healthy state. Report what that test covered in the PR.

## Database

Schema is in the Flyway migrations under `roots/src/main/resources/db/migration/`. Main tables:
- `cultivators` - users
- `groves` - workspaces; each grove stores its plot as JSON
- `provider_instances` - provider instances (type, name, config as JSON, default flag, version); seeded with `qemu-local` and `container` on first start

## Future Work

- Cloud providers: GCP Compute and Azure VMs are stubs
- Moderne SaaS integration for OpenRewrite recipes
- Prebuilds and image caching

## Documentation

For detailed architecture and usage documentation, see [docs/TOC.md](docs/TOC.md).
