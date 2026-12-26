# Orchard Architecture

This document describes the architecture of the Orchard CDE (Cloud Development Environment) platform, focusing on how clients communicate with the backend, how grove providers are managed, and considerations for scalability.

For the themed naming glossary, see [README.md](../../README.md#themed-glossary).

## Module Dependency Graph

```mermaid
graph TD
    trellis[trellis - Spring Boot app<br/>incl. dev.orchard.api REST layer]
    roots[roots - JPA entities & repos]
    nursery[nursery - VM provisioning]
    vine[vine - substrate-agnostic exec abstraction]
    harvest[harvest - devcontainer parsing]
    greenhouse[greenhouse - prebuild service]
    apiary[apiary - Bee provisioning]
    core[core - domain models]
    trowel[trowel - CLI]
    fence[fence - auth subsystem]
    gateway[gateway - SSH jumphost]
    woodshed[woodshed - pull-through image cache]
    vm[QEMU grove VM]
    canopy[canopy - web UI<br/>separate repo: orchard-cde/orchard-ui]

    trellis --> core
    trellis --> roots
    trellis --> nursery
    trellis --> vine
    trellis --> harvest
    trellis --> greenhouse
    trellis --> apiary

    roots --> core
    roots --> harvest
    nursery --> core
    nursery --> vine
    vine --> core
    harvest --> core
    greenhouse --> core
    greenhouse --> roots
    greenhouse --> harvest
    apiary --> core
    apiary --> nursery
    apiary --> vine

    trowel --> core
    gateway --> core
    gateway --> vine

    canopy -. "HTTP REST / SSE" .-> trellis
    trowel -. "HTTP REST" .-> trellis
    gateway -. "HTTP" .-> trellis
    gateway -. "HTTP" .-> fence
    vm -. "HTTP image pulls, when configured" .-> woodshed
```

**Key**: Solid arrows are compile-time module dependencies. Dashed arrows are runtime network communication. `api/` is not a separate module — its controllers/services/DTOs live at `trellis/src/main/java/dev/orchard/api/`. `fence`, `gateway` and `woodshed` are standalone Spring Boot apps with no compile-time dependency from `trellis`; `gateway` reaches `trellis` and `fence` over HTTP at runtime, and `woodshed` is used only by QEMU VMs, when the server (`orchard.woodshed.url`) or their provider instance (`woodshedUrl`) points at it (see [Woodshed](../usage/woodshed.md)). Canopy is a separate Next.js application in the [`orchard-cde/orchard-ui`](https://github.com/orchard-cde/orchard-ui) repository.

**Packaging**: Trellis ships as a Spring Boot jar (`orchard-server-<version>.jar`, built by `:trellis:bootJar`, run with Java 25), as do `fence`, `gateway` and `woodshed` (`woodshed-<version>.jar`; it is also published as a container image). Trowel ships as a native binary (`:trowel:nativeCompile`) and as a fat jar.

---

## 1. Client-Server Communication

### 1.1 CLI (Trowel) → Backend

Trowel communicates with the Trellis backend over **HTTP/1.1 REST with JSON** payloads.

**Client implementation**: `trowel/src/main/java/dev/orchard/trowel/client/OrchardClient.java`
- Uses Java's `java.net.http.HttpClient` (no external HTTP library)
- 10-second connect timeout
- JSON serialization via Jackson with `JavaTimeModule`

**Authentication**: Every request includes an `X-Cultivator-Id` header containing the cultivator's UUID. This is the dev-mode authentication mechanism.

**Configuration resolution** (highest priority first):
1. CLI flags (`--server`, `--cultivator`)
2. Environment variables (`ORCHARD_SERVER_URL`, `ORCHARD_CULTIVATOR_ID`)
3. Config file (`~/.orchard/config.properties`)
4. Defaults (`http://localhost:8080`)

**API endpoints consumed by Trowel**:

| Command | HTTP Method | Endpoint | Description |
|---------|-------------|----------|-------------|
| `grove plant` | POST | `/api/groves` | Create a new grove |
| `grove list` | GET | `/api/groves` | List cultivator's groves |
| `grove show` | GET | `/api/groves/{id}` | Get grove details |
| `grove clear` | DELETE | `/api/groves/{id}` | Destroy a grove |
| `status` | GET | `/api/health` | Check server health |
| `provider list` | GET | `/api/nursery/providers` | List provider instances |
| `provider show` | GET | `/api/nursery/providers/{id}` | Get one provider instance |
| `provider add` | POST | `/api/nursery/providers` | Create a provider instance |
| `provider edit` | PUT | `/api/nursery/providers/{id}` | Rename or change config |
| `provider default` | PUT | `/api/nursery/providers/{id}/default` | Make an instance the default |
| `provider remove` | DELETE | `/api/nursery/providers/{id}` | Delete a provider instance |

Bees and fruits are grove-scoped. Bees live under `/api/groves/{id}/bees` (see [Bee Architecture §7](bee-architecture.md#7-rest-api)); fruits have no endpoint of their own and are returned as the `fruits` array of `GET /api/groves/{id}`. There is no `/api/bees` collection and no `/api/groves/{id}/fruits`. Every route under `/api/groves/{groveId}` answers 404 with an empty body, identical for an unknown id and another cultivator's grove, unless the grove belongs to the caller (400 for an id that is not a UUID); `GroveOwnershipInterceptor` enforces this before the controller runs, and the bee routes additionally answer 404 for a bee that is not in the grove named in the path.

```mermaid
sequenceDiagram
    participant CLI as Trowel CLI
    participant API as Trellis API

    CLI->>API: POST /api/groves (X-Cultivator-Id header)
    API-->>CLI: 201 Created {grove JSON}

    loop Poll for status
        CLI->>API: GET /api/groves/{id}
        API-->>CLI: 200 OK {state: GROWING|FLOURISHING|BLIGHTED}
    end
```

### 1.2 Web UI (Canopy) → Backend

Canopy is a **separate Next.js application** in the [`orchard-cde/orchard-ui`](https://github.com/orchard-cde/orchard-ui) repository, built with Next.js 15, React 19, and Material-UI 7 (TypeScript). It communicates with the Trellis backend over two channels:

**REST API** — Same `/api/*` endpoints as Trowel, for CRUD operations.

**Authentication**: Under `trowel dev-server`, the UI signs users in through fence (authorization code with PKCE; the `orchard-ui` client is confidential, authenticating with a dev-only client secret that selects its registration and protects nothing). With `--no-auth`, fence is not started and the UI talks to core directly. In dev mode the `X-Cultivator-Id` header is the same as Trowel's. Configured via environment variables:
- `NEXT_PUBLIC_API_URL` — Trellis backend URL (defaults to `http://localhost:8080`)
- `NEXT_PUBLIC_CULTIVATOR_ID` — Dev-mode cultivator UUID

**Real-time updates — SSE (Server-Sent Events)**

Canopy uses the browser `EventSource` API via a custom `useGroveEvents()` React hook to receive real-time grove state changes.

Backend implementation in `trellis/src/main/java/dev/orchard/api/controller/GroveEventController.java`:
- **Endpoint**: `GET /api/groves/{groveId}/events` (`text/event-stream`)
- **Event name**: `grove-state-changed`
- **Timeout**: 30 minutes
- **Heartbeat**: `GroveSseRegistry` writes an SSE comment to every open stream every 15 seconds, so idle connections survive proxy read timeouts (nginx defaults to 60 seconds); `EventSource` ignores comments
- Emitters managed via `ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>>`

The `useGroveEvents()` hook auto-reconnects with exponential backoff (max 3 retries).

**Message payload** (`GroveStateMessage`):
```json
{
  "groveId": "uuid",
  "groveName": "my-grove",
  "previousState": "GROWING",
  "newState": "FLOURISHING",
  "changedAt": "2026-02-20T12:00:00Z"
}
```

Messages are broadcast by `GroveEventBroadcaster` which listens for Spring `GroveStateChangedEvent` application events.

> **Note**: The Trellis backend also supports WebSocket/STOMP via `/ws/grove-events` (configured in `WebSocketConfig.java`), but Canopy currently uses SSE exclusively.

```mermaid
sequenceDiagram
    participant UI as Canopy UI (Next.js)
    participant API as Trellis API

    UI->>API: POST /api/groves (create grove)
    API-->>UI: 201 Created {grove}

    UI->>API: GET /api/groves/{groveId}/events (SSE)

    Note over API: Async provisioning proceeds...

    API-->>UI: event: grove-state-changed {state: GROWING}
    API-->>UI: event: grove-state-changed {state: FLOURISHING}

    UI->>API: GET /api/groves/{id} (fetch full details)
    API-->>UI: 200 OK {grove with plot + fruits}
```

### 1.3 Authentication Architecture

The platform supports two authentication modes, controlled by `orchard.security.oauth2.enabled`:

**Development mode** (default, `false`):
- `SecurityConfig.permissiveFilterChain()` allows all requests
- Cultivator identity passed via `X-Cultivator-Id` header
- Cultivator auto-created on first API call

**Production mode** (`true`):
- `SecurityConfig.securedFilterChain()` validates JWT tokens
- `/api/health/**` and `/actuator/**` are open; `/api/**` requires authentication
- `/ws/**` is open: it is unauthenticated and applies no grove ownership check; ownership is enforced on the REST and SSE routes only
- `CultivatorAuthFilter` extracts identity from JWT claims (`sub`, `email`, `preferred_username`, `name`, `picture`)
- Cultivator auto-created via `CultivatorService.findOrCreateCultivator()`
- Cultivator ID stored as request attribute for downstream controllers

---

## 2. Grove Provider Architecture

### 2.1 GroveProvider Interface

Defined in `nursery/src/main/java/dev/orchard/nursery/GroveProvider.java` — the single substrate
abstraction (issue #86). Every nursery implementation implements it directly; there is no second
provider hierarchy.

```java
public interface GroveProvider {
    ProviderType type();                                            // getProviderId() defaults to type().id()
    boolean isAvailable();                                          // Health check
    PlotSizes sizes();                                              // Machine-size tiers (default catalogue)
    Plot reserve(UUID groveId, SeedlingSpec seedlingSpec);          // Stamp a GERMINATING plot; acquires nothing
    CompletableFuture<Plot> plantSubstrate(Plot draft);             // Acquire substrate
    CompletableFuture<Plot> water(Plot plot);                       // Resume stopped substrate
    CompletableFuture<Plot> dormant(Plot plot);                     // Suspend substrate
    CompletableFuture<Void> uproot(Plot plot);                      // Destroy substrate
    CompletableFuture<Plot> inspect(Plot plot);                     // Check status
    CompletableFuture<Fruit> growFruit(Plot plot, Fruit fruit);
    CompletableFuture<Void> compostFruit(Plot plot, Fruit fruit);
    CompletableFuture<Fruit> pickFruit(Plot plot, Fruit fruit);     // Stop containers, keep them
    CompletableFuture<Fruit> ripenFruit(Plot plot, Fruit fruit);    // Start them again, rerun post-start
    Vine vine(Plot plot);                                           // How to reach in
    boolean dormantMayHoldCompute();                                // True for Kubernetes
    RouteConnectionDetails route(Plot plot, Fruit fruit);           // how the gateway reaches a container grove
    void verifyDevcontainerCli(Plot plot, String expectedVersion);
}
```

All operations return `CompletableFuture` for non-blocking async provisioning.

`AbstractGroveProvider<P extends Plot, L>` is the substrate-agnostic base: the `plantSubstrate`
template (`launch` → `ready`, mapped to `ROOTED` or `BLIGHTED`), `reserve` via `draft`, fruit
forwarding to the shared `FruitGrower`, and `vine`/`verifyDevcontainerCli`. A substrate supplies
`draft`, `launch`, `ready`, `vineFor` and `workspacePath`; the guarantee-bearing methods are `final`,
so container and other non-VM substrates extend the base rather than implementing `GroveProvider`
directly.

`AbstractVmGroveProvider<L>` is the VM layer on top of it: `ready` becomes `awaitRunning` →
`resolveEndpoint` → `awaitReachable`, `vineFor` returns an SSH-backed `Vine`, and the workspace
path is `/workspace`.

### 2.2 ProviderInstanceRegistry

`nursery/src/main/java/dev/orchard/nursery/ProviderInstanceRegistry.java` is the only provider lookup; every provider is a runtime-managed instance ([§2.6](#26-provider-instances)):
- Keys providers by instance UUID; `GroveProvider.id()` is that UUID and `name()` the instance name. Providers are built lazily from the instance's config.
- Tracks the default instance; at most one at a time. `defaultInstance()` returns it or empty.
- `provider(id)` returns the provider or throws `IllegalStateException("Provider instance '<id>' is not registered")`; `get(id)` returns the `ProviderInstance` as an `Optional`.
- Ignores a write whose `version` is not newer than the registered one, so out-of-order updates cannot resurrect stale configuration.
- A provider replaced by an update or removed is closed after a grace period (`orchard.nursery.provider-close-grace`, default `10m`), so operations already holding it finish.

### 2.2.1 Plot persistence and provenance

The grove stores its whole `Plot` as JSON; that is the only record of the plot. `GroveEntity.plot()` and `setPlot` convert through `PlotSerializer`, with an `@type` tag of `vm` (`VmPlot`), `container` (`EngineContainerPlot`) or `pod` (`PodPlot`; the last two implement `ContainerPlot`). `authorizedKeys` is a launch-time input and is never persisted, so a reloaded `VmPlot` has none.

- **Dispatch by provenance.** Every operation on an existing grove (teardown, stop/start, bee command runner, reconciler liveness) resolves its provider with `ProviderInstanceRegistry.provider(plot.providerId())`. A grove therefore keeps using the instance that created its plot even when the default changes. The default is used only where no plot exists yet and no `provider` was requested: `plantGrove` (to size and `reserve` the first plot) and `HealthController`.
- **Unregistered provider.** Reachable only if the instance row was removed out from under a grove. `provider` throws `IllegalStateException`; async teardown catches it and ends the grove `ORPHANED`, and the reconciler marks the grove `BLIGHTED`. No dedicated exception type exists; `GlobalExceptionHandler` maps `OptimisticLockingFailureException` to 409 and nothing else changed for this case; a bare `Optional.orElseThrow()` would map to 404 and is not used.
- **Gateway route.** `GET /api/gateway/groves/{id}` and `POST /api/gateway/authorize-owner` answer `{"groveId", "cultivatorId", "state", "details"}`, where `details` is that grove's `RouteConnectionDetails` variant, named by its `kind`. `vm`: `host`, `sshPort`. `container`: `runtime`, `containerId`, `user`, `workspaceFolder`, `engineUrl`. `pod`: `namespace`, `podName`, `user`, `workspaceFolder`. A route carries no other kind's fields. A gateway that predates a kind fails to parse that route and rejects only that grove's authentication. Trellis and the gateway share the `GatewayRoute` record (`core`). A new substrate adds a variant and its `@JsonSubTypes` name to `RouteConnectionDetails`, and a case in the gateway's relay switches. **Upgrading from 0.8.0:** 0.8.0 sent these fields flat, without `details`. Neither side reads the other's format, so upgrade the gateway and trellis together.
- **Stale-route guards.** QEMU reuses ports from a fixed range, so a stopped or cleared grove's `host:sshPort` can belong to another cultivator's VM. Two independent guards: (1) a cleared grove's plot is persisted `WITHERED` and a stopped grove's plot `DORMANT`; watering a `DORMANT` plot returns it `ROOTED` with a refreshed endpoint (QEMU allocates a fresh port); (2) `GatewayGroveService.isRoutable` requires grove `FLOURISHING` and then, by plot kind, either a `VmPlot` with non-null `host` and plot state `ROOTED`, or a `ContainerPlot` in state `ROOTED` whose primary fruit is `RIPE` with a non-null `containerId`. A container or pod route's `user` and `workspaceFolder` are the fruit's `remoteUser` and `workspaceFolder`, either of which may be null; a container route's `engineUrl` is its provider instance's. The gateway passes a pod route's two to `/.orchard/enter` as `-u` and `-w`; without them the script's defaults from the plant apply. A pod fruit's `containerId` is `namespace/podName`.

### 2.3 Available Providers

| Provider | Type ID | Implementation |
|----------|---------|----------------|
| QEMU (local) | `qemu-local` | `QemuGroveProvider` |
| Container (docker/podman engine) | `container` | `ContainerGroveProvider` |
| Kubernetes (pod as dev container) | `kubernetes` | `KubernetesGroveProvider` |
| AWS EC2 | `aws-ec2` | `Ec2GroveProvider` |
| GCP Compute | `gcp-compute` | `GoogleComputeGroveProvider` (stub) |
| Azure VM | `azure-vm` | `AzureVmGroveProvider` (stub) |

Each is configured by an instance: `trowel provider add <type>` or `/api/nursery/providers` ([§2.6](#26-provider-instances)). `ProviderFactory` builds the provider from the instance's config. QEMU environment initialisation (binary check, base-image download, key generation) runs at the first plant on a QEMU instance, not at boot.

### 2.4 QEMU Provider Flow

The QEMU provider (`nursery/src/main/java/dev/orchard/nursery/qemu/QemuGroveProvider.java`) provisions local VMs:

```mermaid
sequenceDiagram
    participant GS as GroveService
    participant QP as QemuGroveProvider
    participant FS as Filesystem
    participant VM as QEMU Process

    GS->>QP: plantSubstrate(plot)
    QP->>FS: Create VM directory
    QP->>FS: Create COW disk image (qemu-img create)
    QP->>FS: Generate cloud-init ISO
    QP->>QP: Allocate SSH port (49152-49999)
    QP->>VM: Start QEMU process
    QP->>VM: Wait for SSH port open (TCP probe)
    QP->>VM: Wait for SSH auth ready
    QP-->>GS: Plot (ROOTED, host + port)
```

**Cloud-init provisions the VM with**:
- User `cultivator` with sudo (NOPASSWD)
- SSH public key from the instance's `sshPublicKey`, or the `.pub` beside its `sshKeyPath`
- Packages: `docker.io`, `git`
- `/workspace` directory owned by `cultivator`
- Docker service started, `cultivator` added to `docker` group

### 2.5 Kubernetes Provider

`KubernetesGroveProvider` (`nursery/src/main/java/dev/orchard/nursery/kubernetes/`) extends `AbstractGroveProvider<PodPlot, PodRef>`. A `PodPlot` names a namespace and a `grove-<plot id>` pod; the PersistentVolumeClaim has the same name. The pod is the dev container: it runs the provider's `pauseImage` (`registry.k8s.io/pause` by default), every top-level directory of the built image is mounted from the volume by `subPath`, and nothing is privileged. It has no engine, so `runtime` is a property of `EngineContainerPlot` only.

- **Planting.** `launch` first asks, as a dry run, to create a privileged pod in the namespace and plants nothing unless admission rejects it; the namespace is at Pod Security `privileged` and held to `baseline` by the ValidatingAdmissionPolicy in `deploy/kubernetes/grove-admission-policy.yaml`. It then creates the claim and a plant pod that mounts it: a `builderImage` (`ubuntu:latest` by default) container, root with the runtime's default capabilities, with the devcontainer CLI beside a rootless BuildKit (`buildkitImage`). The clone and seed discovery run there. `growFruit` packs the workspace once `initializeCommand` has run, then builds to an OCI layout directory with the devcontainer CLI: from the workspace's config; for a compose devcontainer from that config rewritten in the plant pod, after the packing, with the one service's image or build, as `docker compose config` resolves them there (`compose.sh`, `ComposeService`); for a devfile from a generated `{"image": …}` config outside the workspace. It resolves the `devcontainer.metadata` label (`PodDevcontainer`, which leaves out what a pod cannot give and names it for the log; a devfile does not read the label), `umoci unpack`s the image and the workspace onto the volume in the plant pod, deletes that pod, records the grove pod's manifest as an annotation on the claim, starts it, and runs the lifecycle commands. The in-pod scripts are `nursery/src/main/resources/kubernetes/`. `growFruit`, `pickFruit`, `compostFruit` and `ripenFruit` are overridden: there is no engine to call.
- **Exec.** Every command that runs as the devcontainer goes through `/.orchard/enter`, which applies `remoteUser`, `remoteEnv` and the workspace folder. `vine` is a `ContainerVine` over the grove pod; `host` is the grove pod, or the plant pod before it exists, and runs as root. `PodCommandRunner` runs commands under an in-pod timeout, and `PodExec` (`vine`) runs them over `v5.channel.k8s.io`, the first protocol that can close stdin, with the official client's stream handler. `KubernetesClients` (`vine`) builds the API client for both nursery and gateway, and configures the client's JSON for the whole JVM so that fields it does not know are skipped.
- **Lifecycle.** `dormant` deletes the pods and keeps the claim; there is no `WILTING` step. `water` creates the grove pod recorded on the claim. `uproot` deletes pods and claim. Deletions wait until the object is gone.
- **Inspection.** No claim → `WITHERED`; a Ready grove pod → `ROOTED`; otherwise `DORMANT`. A `DORMANT` pod plot can still have a pod, so `dormantMayHoldCompute` is true: stop calls `dormant` for it, and reconciliation does so for a `DORMANT` grove ([§3.4](#34-grove-stop-and-start), [§5](#5-startup-reconciliation)).
- **Gateway.** A pod route is relayed by `PodExecCommand`, which runs `/.orchard/enter` in the pod. Without a PTY a wrapper in the pod writes a per-session end marker with the exit status to stdout and stderr, and the gateway strips it and ends the session on it, because the API server reports no status while input is undelivered. Gateway builds its own Kubernetes client (in-cluster, else environment), not the instance's `kubeconfig`, so it serves one cluster. Processes are not killed when the SSH client disconnects, and there is no sftp or port forwarding.

### 2.6 Provider instances

A provider instance is a runtime-managed provider: a `ProviderInstance` (`core/.../model/ProviderInstance.java`) with a UUID id, a unique name, a `ProviderType` (`qemu-local`, `aws-ec2`, `azure-vm`, `gcp-compute`, `container`, `kubernetes`), a nested string config map, an `isDefault` flag, a `version` and timestamps. Instances are the only way a provider exists.

| Module | Piece |
|--------|-------|
| `core` | `ProviderInstance`, `ProviderType` |
| `nursery` | `ProviderConfigurations` (binds the map to the type's config record via `bind(type, map)`; `configClass(type)` names the record), `ProviderFactory` (builds a `GroveProvider` from an instance), `ProviderInstanceRegistry` (instances by UUID; builds providers lazily; closes a displaced provider after the grace period of §2.2) |
| `harvest` | `ProviderConfigSerializer` (config map to and from the JSON column) |
| `roots` | table `provider_instances` (V1), `ProviderInstanceEntity` (config stored as JSON), `ProviderInstanceRepository` |
| `trellis` | `ProviderInstanceService` (the only writer of repository and registry), `ProviderInstanceController`, `ProviderInstanceBootstrap` (`config`, seeding), `ProviderInstanceChangedEvent` event consumed by `GroveReconciler` |
| `trowel` | `OrchardClient` provider methods, `ProviderOptions` (typed per-type options), `trowel provider` |

**Endpoints** (`/api/nursery/providers`; authenticated like every `/api/**` route, enforced by the security chain, not by the handlers):

| Method | Path | Success | Errors |
|--------|------|---------|--------|
| GET | `/api/nursery/providers` | 200, list | |
| GET | `/api/nursery/providers/{id}` | 200 | 404 unknown id |
| POST | `/api/nursery/providers` | 201, `Location` header | 400 invalid config, 409 duplicate name |
| PUT | `/api/nursery/providers/{id}` | 200 | 400 invalid config or changed type, 404, 409 duplicate name, concurrent modification, or a changed relocating field (QEMU `vmStoragePath`, container `engineUrl`, EC2 `region`, Kubernetes `namespace` and `kubeconfig`) while the instance owns groves |
| PUT | `/api/nursery/providers/{id}/default` | 200, the promoted instance | 404 |
| DELETE | `/api/nursery/providers/{id}` | 204 | 404, 409 the instance is the default or owns a grove that is not `CLEARED` |

Responses carry `isDefault` and `version`. `version` increments on every update; the registry ignores a write that is not newer.

**Config contract.** `ProviderConfigurations.bind` is strict. Leaves are strings or JSON null; nested objects are maps (used for the `int → string` size mappings); numbers, booleans, and arrays are rejected. Every record component must be present as a key, so a partial config is a 400 naming the missing key, and null on a primitive component is rejected. The type is immutable after create (`PUT` with a different type is a 400), and names are unique (the database constraint is the arbiter; a clash is a 409). The per-type field list is in the [usage guide](../usage/using-orchard.md#config-fields); a test pins it to the records.

**Registry sync.** `ProviderInstanceService` writes the row in a transaction and updates `ProviderInstanceRegistry` after commit, so a rolled-back write never reaches the registry. `ProviderInstanceBootstrap` runs before every other `ApplicationRunner` and loads every row into the registry.

**Bootstrap seeding.** On first start with an empty `provider_instances` table it seeds `qemu-local` (the default, from `QemuConfig.platformDefaults()`) and `container` (from `ContainerConfig.defaults()`). Nothing reads provider configuration from `application.yml`; only `orchard.nursery.use-devcontainer-cli`, `devcontainer-cli` and `provider-close-grace` remain under `orchard.nursery`.

**Default.** Exactly one instance is the default. `PUT .../{id}/default` (no request body; the response is the promoted instance with `isDefault` and `version`) promotes the target and demotes the previous default in one transaction. `plantGrove` without `provider` uses it (409 when there is none); a `provider` that is an instance name, else an instance id, selects that instance (404 when unknown). `/api/health/ready` reports the default in a `seedlingProvider` object (`id`, `name`, `available`). It answers 503 with `status: not_ready` both when there is no default (no `seedlingProvider`) and when the default's provider reports unavailable.

**Edits and groves.** Editing an instance rebuilds its provider; groves keep running. The service publishes `ProviderInstanceChangedEvent` after commit and `GroveReconciler` re-inspects that instance's `FLOURISHING` and `DORMANT` groves. Edits apply to the next operation on each grove. A QEMU instance's `vmStoragePath`, a container instance's `engineUrl`, an EC2 instance's `region` and a Kubernetes instance's `namespace` and `kubeconfig` cannot change while the instance owns groves that are not `CLEARED`, since existing plots live under or behind them. `update` locks the instance row, so concurrent edits serialize: the second waits and then applies. A write that still loses a version race is answered 409 (`OptimisticLockingFailureException`).

Credentials for cloud instances are a later change, and there is no admin gating yet (any authenticated cultivator can edit instances; issue #276). Choosing an instance with `plant --provider` or writing one through the API amounts to running commands on the trellis host as the trellis user: QEMU `qemuBinary` and `qemuImgBinary` are executed, `baseImagePath` and `sshKeyPath` are written, and `engineUrl` points the container CLI at any engine. Every fresh database seeds the local `qemu-local` and `container` instances, so a multi-user deployment needs #276 first.

---

## 3. Grove Provisioning Flow

### 3.1 End-to-End Sequence

`trellis/src/main/java/dev/orchard/api/service/GroveService.java`:

**Phase 1 — Synchronous (within transaction)**:
1. Ensure cultivator exists
2. Create `Grove` record (state: `PLANTING`)
3. Reserve a plot via `GroveProvider.reserve` (state: `GERMINATING`), sized from the `SeedlingSpec` for the requested tier (small/medium/large) and persisted on the grove
4. Persist to database
5. Register async callback via `TransactionSynchronization.afterCommit()`

**Phase 2 — Asynchronous (after commit)**:

```mermaid
sequenceDiagram
    participant GS as GroveService
    participant PR as ProviderInstanceRegistry
    participant SP as GroveProvider
    participant CR as CommandRunner
    participant SSH as host CommandRunner
    participant DP as DevcontainerParser
    participant FG as FruitGrower
    participant DB as GroveRepository
    participant EP as EventPublisher

    GS->>PR: provider(plot.providerId())
    PR-->>GS: GroveProvider
    GS->>SP: plantSubstrate(plot)
    SP-->>GS: Plot (ROOTED)
    GS->>DB: updateGroveState(GROWING)
    GS->>EP: GroveStateChangedEvent

    Note over GS,CR: GroveService runs commands beside the Grove via GroveProvider.host(plot)
    GS->>CR: Poll cloud-init status (every 5s, max 60 attempts)
    CR-->>GS: "done"

    GS->>CR: git clone --depth 1 {repoUrl} /workspace
    CR-->>GS: commit SHA

    GS->>CR: Read /workspace/.devcontainer/devcontainer.json
    GS->>DP: parseJson(content)
    DP-->>GS: Seed

    alt Single container
        GS->>FG: grow(target, fruit)
        FG->>SSH: docker pull/build + docker run
        FG-->>GS: Fruit (RIPE)
    else Docker Compose
        GS->>SSH: docker compose config --services
        SSH-->>GS: [service1, service2, ...]
        GS->>FG: growCompose(target, fruits, composeFile)
        FG->>SSH: docker compose up -d
        FG-->>GS: List<Fruit> (RIPE)
    end

    GS->>DB: updateGroveState(FLOURISHING)
    GS->>EP: GroveStateChangedEvent
```

### 3.2 State Machines

#### Grove States

```mermaid
stateDiagram-v2
    [*] --> PREPARING
    PREPARING --> PLANTING
    PLANTING --> GROWING : VM provisioned
    GROWING --> FLOURISHING : Containers ready
    GROWING --> BLIGHTED : Provisioning failed

    PLANTING --> BLIGHTED : VM failed

    FLOURISHING --> CLEARING : User requests clear
    CLEARING --> CLEARED : Teardown complete

    FLOURISHING --> DORMANT : stop
    GROWING --> DORMANT : stop
    BLIGHTED --> DORMANT : stop (plot ROOTED, or DORMANT pod)
    DORMANT --> BLIGHTED : stop failed
    DORMANT --> PLANTING : start (plot DORMANT)
    BLIGHTED --> PLANTING : start (plot DORMANT)
    DORMANT --> CLEARING : User requests clear

    FLOURISHING --> BLIGHTED : Reconciler detects unreachable
```

#### Plot States

```mermaid
stateDiagram-v2
    [*] --> GERMINATING
    GERMINATING --> SPROUTING : VM starting
    SPROUTING --> ROOTED : SSH ready

    ROOTED --> WILTING : dormant
    WILTING --> DORMANT : powered off
    ROOTED --> DORMANT : dormant (pod deleted)
    DORMANT --> ROOTED : water
    DORMANT --> WITHERED : uproot (clear)
    WILTING --> WITHERED : terminated
    GERMINATING --> BLIGHTED : Failed
    SPROUTING --> BLIGHTED : Failed
```

#### Fruit States

```mermaid
stateDiagram-v2
    [*] --> BUDDING
    BUDDING --> RIPENING : Container starting
    RIPENING --> RIPE : Container healthy

    RIPE --> PICKED : Stopped
    BUDDING --> ROTTED : Failed
    RIPENING --> ROTTED : Failed
```

### 3.3 Grove Teardown

`GroveService.clearGrove()` is the only path that deletes a plot's disk. It ends in `tearDownAndRecord`:

1. The grove is already persisted `CLEARING`. Register the async callback
2. **After commit, Phase 1 (substrate):** resolve the provider with `require(plot.providerId())`
3. Best-effort composting, only if some fruit has a `containerId`: `provider.inspect(plot)` must return `ROOTED`, otherwise (or if `inspect` throws) composting is skipped. Each `compostFruit` failure is logged at WARN and skipped
4. `provider.uproot(plot)`. An unregistered provider or an `uproot` failure keeps every record and sets `ORPHANED`
5. **Phase 2 (bookkeeping):** save `CLEARED` with the plot `WITHERED` in one write, then delete the fruit rows captured when teardown began. Failures in this phase are logged, not escalated to `ORPHANED`, since the substrate is already gone

### 3.4 Grove Stop and Start

Stop powers the plot off and keeps its disk, containers and every record; start brings the same plot and containers back. Neither re-plants, clones, or runs `devcontainer up`. A refused stop or start throws `IllegalStateException`, which `GlobalExceptionHandler` answers with 409 naming the grove and plot states.

| Operation | Allowed when | Synchronous (request transaction) | Async, after commit |
|---|---|---|---|
| `stopGrove` | grove `GROWING`/`FLOURISHING`, or `BLIGHTED` with plot `ROOTED`, or `BLIGHTED` with plot `DORMANT` whose provider's `dormantMayHoldCompute` is true (Kubernetes; the plot is persisted `ROOTED` until released, so start is refused meanwhile) | grove `DORMANT`; `BeeService.hibernateAll` marks `HATCHING`/`BUZZING`/`POLLINATING` bees `HIBERNATING` | `inspect(plot)`: already `DORMANT` → call `dormant` first if `dormantMayHoldCompute` is true (Kubernetes), persist the plot and stop there; otherwise `pickFruit` each fruit with a container → fruits `PICKED`, then `dormant(plot)` → plot `DORMANT` |
| `startGrove` | plot `DORMANT` and grove `DORMANT` or `BLIGHTED` | grove `PLANTING` | `water(plot)` → plot `ROOTED`, grove `GROWING`; `ripenFruit` each fruit → fruits `RIPE`, grove `FLOURISHING`; zero fruits or a fruit without a container fails the start |

The synchronous transition is itself a `transitionIfState` from the state the request read, so of two concurrent stops or starts only one proceeds; the other is refused with 409. QEMU's `water` also refuses a plot whose VM it still tracks as running.

`ripenFruit` reruns the post-start hook the way it ran at plant time: for a devcontainer grown through the devcontainer CLI, `devcontainer run-user-commands --container-id … --skip-post-attach` (the CLI's markers skip create-time hooks and rerun `postStartCommand` once per container start); for devfile and legacy-docker fruit, `docker exec`; a pod grove runs the post-start script written to its volume at plant. A failing post-start hook is logged at WARN and the fruit is still `RIPE`; only containers that do not start fail the ripen.

Start does not wake bees; the cultivator wakes each with `POST /api/groves/{groveId}/bees/{beeId}/actions/wake`.

Every async write goes through `advance`: one transaction runs `GroveRepository.transitionIfState` (`UPDATE … WHERE id = ? AND state = ?`) and, only if it updated a row, saves the fruit rows and publishes `GroveStateChangedEvent`. Zero rows means the grove moved on, so the stop or start abandons without further provider calls or writes; a `clear` committed mid-stop or mid-start therefore wins.

Any async failure sets the grove `BLIGHTED` (through `advance`, expecting the state the step left) with the plot as last known. A failed stop or a failed ripen leaves the plot `ROOTED`, so the grove can be stopped again; a failed water leaves it `DORMANT`, so it can be started again.

---

## 4. Container Management (FruitGrower)

`nursery/src/main/java/dev/orchard/nursery/FruitGrower.java`

On a VM plot, container operations run over SSH; container plots run them through the provider's `host` `CommandRunner` (the local machine). Pod plots do not use `FruitGrower` ([§2.5](#25-kubernetes-provider)).

### Single Container Workflow
1. If seed has `image`: `docker pull {image}` then `docker run -d` with env vars, port forwards, workspace mount at `/workspace`
2. If seed has `dockerfilePath`: `docker build -t {name} -f {path} /workspace` then `docker run`
3. Extract port mappings via `docker port`
4. Execute `postCreateCommands` via `docker exec`

### Docker Compose Workflow
1. Discover services: `docker compose -f {path} config --services`
2. Create a `Fruit` record per service (primary service first)
3. Start all: `docker compose -f {path} up -d`
4. Match running containers to fruits by service name via `docker compose ps`
5. Execute `postCreateCommands` on the primary service container

### Command Execution

`FruitGrower` runs its commands through the `CommandRunner` it is given. Control-plane exec elsewhere (e.g. `GroveService`'s cloud-init polling, git clone, and devcontainer.json read/write in [§3.1](#31-end-to-end-sequence)) goes through `GroveProvider.host(plot)`: SSH for VM plots, the local machine for container plots, pod exec for pod plots. `GroveProvider.vine(plot)` reaches into the grove and is used for bees.

`SshExecutor` itself:
- Invokes the local `ssh` binary via `ProcessBuilder`
- Options: `StrictHostKeyChecking=no`, `UserKnownHostsFile=/dev/null`, `ConnectTimeout=10`
- Key: `~/.ssh/orchard_ed25519`
- Connects as user `cultivator` on the VM plot's host and SSH port

---

## 5. Startup Reconciliation

`trellis/src/main/java/dev/orchard/trellis/GroveReconciler.java`

Runs on application startup via `ApplicationRunner`:

| Previous State | Action | New State |
|---------------|--------|-----------|
| `FLOURISHING` + `inspect` returns `ROOTED` | Leave as-is | `FLOURISHING` |
| `FLOURISHING` + `inspect` returns `DORMANT` (powered off outside Orchard) | Persist the `DORMANT` plot | `BLIGHTED` (startable) |
| `FLOURISHING` + `inspect` returns another state or throws | Mark failed | `BLIGHTED` |
| `DORMANT` + `inspect` returns `ROOTED` or `WILTING` (restart mid-stop) | Re-run `dormant`, persist the plot | `DORMANT` |
| `DORMANT` + `inspect` returns `DORMANT` | Persist the plot; if the provider's `dormantMayHoldCompute` is true (Kubernetes), run `dormant` first | `DORMANT` |
| `DORMANT` + `dormant` or `inspect` fails or returns another state | Mark failed | `BLIGHTED` |
| `PREPARING`, `PLANTING`, `GROWING` | Stuck from previous run | `BLIGHTED` |
| `CLEARING` | Interrupted teardown, not re-attempted | `ORPHANED` |

Liveness is `registry.require(plot.providerId()).inspect(plot)`, never a socket probe. Any exception (unregistered provider, failed `inspect`, unreadable or missing plot) counts as unreachable and is logged at ERROR.

---

## 6. Prebuild Architecture (Greenhouse)

The `greenhouse` module provides pre-built container images to reduce grove provisioning latency:

- **PrebuildService**: Orchestrates image building from devcontainer specs
- **ImageBuilder**: Builds Docker images and pushes to a registry
- **PrebuildScheduler**: Periodically refreshes pre-built images
- **GreenhouseAutoConfiguration**: Spring Boot auto-configuration for the module

When a grove is provisioned and a matching prebuild exists, the container image is pulled from the registry instead of being built from scratch on the VM.

---

## 7. Scalability and Performance Considerations

### Current Architecture Constraints

| Constraint | Detail |
|-----------|--------|
| **Single instance** | Trellis runs as a single Spring Boot process. No clustering. |
| **In-memory process tracking** | `QemuGroveProvider` tracks VM processes in a `ConcurrentHashMap<UUID, Process>`, lost on restart (reconciler compensates). |
| **In-memory message broker** | STOMP uses Spring's simple in-memory broker. SSE emitters are also in-memory. |
| **SSH-based execution** | All VM interaction forks a local `ssh` process per command. No persistent connections or agent. |
| **Virtual threads** | `FruitGrower` and `QemuGroveProvider` use `Executors.newVirtualThreadPerTaskExecutor()` for concurrent provisioning. |

### Horizontal Scaling Path

```mermaid
graph LR
    subgraph "Current (Single Node)"
        T1[Trellis] --> PG[(PostgreSQL)]
        T1 --> QEMU[QEMU VMs]
    end

    subgraph "Scaled (Multi-Node)"
        LB[Load Balancer] --> T2[Trellis N]
        LB --> T3[Trellis N+1]
        T2 --> PG2[(PostgreSQL)]
        T3 --> PG2
        T2 --> MQ[Redis / RabbitMQ]
        T3 --> MQ
        T2 --> Cloud[Cloud Provider APIs]
        T3 --> Cloud
    end
```

**Key changes needed for horizontal scaling**:

1. **External message broker**: Replace the in-memory STOMP broker with Redis or RabbitMQ so WebSocket messages are broadcast across all Trellis instances.

2. **Cloud providers over QEMU**: QEMU requires local process management. Cloud providers (EC2, GCE, Azure) use stateless API calls that work from any Trellis instance. State is already persisted in PostgreSQL.

3. **SSH connection management**: Consider SSH connection pooling or a persistent agent running on VMs to reduce overhead from forking `ssh` processes per command.

4. **Database**: PostgreSQL supports read replicas for scaling read traffic. No sharding needed at typical CDE scale (hundreds to low thousands of groves).

5. **Prebuild distribution**: Container registry becomes a shared resource. Greenhouse builds can be offloaded to a dedicated worker or CI pipeline.

### Performance Characteristics

| Phase | Typical Latency | Bottleneck |
|-------|----------------|------------|
| API response (plantGrove) | < 100ms | Synchronous — returns immediately |
| VM boot (QEMU) | 30-60s | QEMU process startup + SSH readiness |
| Cloud-init | 1-3 min | Package installation (docker, git) |
| Repository clone | 5-30s | Network speed + repo size |
| Container pull/build | 30s-2 min | Image size + registry speed |
| **Total provisioning** | **2-5 min** | Cloud-init dominates |

**Optimizations available**:
- Prebuilds (Greenhouse) eliminate container build time
- Custom VM images with docker/git pre-installed eliminate cloud-init wait
- Shallow clones (`--depth 1`) already used to minimize clone time
- Virtual threads prevent thread pool exhaustion under concurrent provisioning

### Reliability Mechanisms

| Mechanism | Purpose |
|-----------|---------|
| `TransactionSynchronization.afterCommit()` | Ensures DB row exists before async provisioning begins |
| `GroveReconciler` | Catches stuck/orphaned groves on startup |
| VM reachability check | TCP probe before attempting container cleanup during teardown |
| Fallback devcontainer | Default Ubuntu image + ports if no devcontainer.json found |
| `FAIL_ON_UNKNOWN_PROPERTIES=false` | Forward-compatible JSON parsing in CLI |
