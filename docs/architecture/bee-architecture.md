# Bee Architecture — Agent Integration for Orchard Groves

This document describes the architecture of the Bee subsystem, which enables coding agents to run inside Orchard Groves. Bees are provisioned through the Grove's `CommandRunner` (the command channel into its plot), managed by BeeKeeper adapters, and several can be attached to one Grove (swarming).

For the themed naming glossary, see [README.md](../../README.md#themed-glossary).

**Additional terminology:**

| Term | Meaning |
|------|---------|
| **Bee** | A coding agent instance running inside a Grove |
| **BeeKeeper** | Adapter that installs, configures, and manages a specific agent CLI |
| **Apiary** | Module (`apiary/`) housing Bee provisioning logic |
| **Swarming** | Multiple Bees running concurrently in the same Grove |

---

## 1. Module Dependency Graph

```mermaid
graph TD
    trellis[trellis - Spring Boot app<br/>incl. dev.orchard.api REST layer]
    roots[roots - JPA entities & repos]
    nursery[nursery - VM provisioning]
    vine[vine - substrate-agnostic exec abstraction]
    harvest[harvest - devcontainer parsing]
    greenhouse[greenhouse - prebuild service]
    core[core - domain models]
    trowel[trowel - CLI]
    canopy[canopy - web UI<br/>separate repo: orchard-cde/orchard-ui]
    apiary[apiary - Bee provisioning]
    knothole[knothole - secret store]

    trellis --> core
    trellis --> roots
    trellis --> nursery
    trellis --> vine
    trellis --> harvest
    trellis --> greenhouse
    trellis --> knothole
    trellis --> apiary

    roots --> core
    roots --> harvest
    nursery --> core
    nursery --> vine
    nursery --> harvest
    vine --> core
    harvest --> core
    greenhouse --> core
    greenhouse --> roots
    greenhouse --> harvest

    apiary --> core
    apiary --> nursery
    apiary --> vine

    trowel --> core

    canopy -. "HTTP REST / SSE" .-> trellis
    trowel -. "HTTP REST" .-> trellis
```

**Key**: Solid arrows are compile-time module dependencies. Dashed arrows are runtime network communication. The `apiary` module depends on `core` (domain models), `nursery`, and `vine` (for `CommandRunner`, which `BeeKeeper` implementations use to run commands against a Grove). Canopy is a separate Next.js application in the [`orchard-cde/orchard-ui`](https://github.com/orchard-cde/orchard-ui) repository.

---

## 2. BeeKeeper Interface

Defined in `apiary/src/main/java/dev/orchard/apiary/BeeKeeper.java`:

```java
public interface BeeKeeper {
    BeeType getBeeType();
    CompletableFuture<Bee> install(Bee bee, BeeSpec spec, CommandRunner runner, String workspaceRoot);
    CompletableFuture<Bee> release(Bee bee, CommandRunner runner, String workspaceRoot);
    CompletableFuture<Bee> smoke(Bee bee, CommandRunner runner);
    CompletableFuture<BeeHealth> inspect(Bee bee, CommandRunner runner);
    Map<String, String> prerequisites();
    default boolean launchedByCultivator() { return false; }
}
```

All operations return `CompletableFuture` for non-blocking async execution, following the `GroveProvider` pattern. The caller (`BeeService`) resolves the `CommandRunner` for the Bee's grove via `GroveProvider.vine(plot).commands()` on each operation and passes it into the call — `BeeKeeper` implementations never touch a `Plot` or `SshExecutor` directly.

The keeper never changes state itself; the transitions below are applied by `BeeService` around each call.

| Method | Purpose | State Transition |
|--------|---------|-----------------|
| `install()` | Install the agent CLI and write its config through the passed-in `CommandRunner` | HATCHING → HIBERNATING |
| `release()` | Start the agent process, return Bee with processId | HIBERNATING → BUZZING |
| `smoke()` | Best-effort stop of the agent process (OpenCode: `kill <pid>`; Claude Code: nothing, the cultivator owns the process) | none; `BeeService.smoke` has already recorded SMOKED |
| `inspect()` | Health check, return BeeHealth status. No production code calls it (§12) | (no transition) |
| `prerequisites()` | Required software, keyed by name (e.g., `{"curl": "…"}`). Declarative only: nothing calls or enforces it, so a missing tool surfaces as a failed install command | (no transition) |
| `launchedByCultivator()` | `true` when the cultivator starts the agent themselves; `BeeService` then skips `release()` after install and `wake` does nothing | (no transition) |

### 2.1 BeeKeeperRegistry

`apiary/src/main/java/dev/orchard/apiary/BeeKeeperRegistry.java`:
- Stores BeeKeepers in a `ConcurrentHashMap<String, BeeKeeper>` keyed by `BeeType.name()`
- Methods: `register(BeeKeeper)`, `get(BeeType type)`, `isRegistered(BeeType type)`
- Follows the `ProviderInstanceRegistry` pattern from `nursery/`

### 2.2 BeeKeepers

| BeeKeeper | `BeeType` | Status | Install | `prerequisites()` | Config |
|-----------|-----------|--------|---------|-------------------|--------|
| OpenCode | `OPENCODE` | Implemented (`OpencodeBeeKeeper`) | Install script fetched with `curl`, skipped if `opencode` already resolves | `curl`, `git` | Every `configOverrides` entry is written to `<workspace>/.opencode/opencode.jsonc`; no API key or account required |
| Claude Code | `CLAUDE_CODE` | Implemented (`ClaudeCodeBeeKeeper`) | Native installer (`curl -fsSL https://claude.ai/install.sh`), skipped if `claude` is already on `PATH` or at `~/.local/bin/claude` | `curl`, `bash` | `ANTHROPIC_API_KEY`, optional (§11) |
| Gemini CLI | `GEMINI` | No adapter | | | |
| Codex | `CODEX` | No adapter | | | |
| Kiro CLI | `KIRO` | No adapter | | | |
| Custom | `CUSTOM` | No adapter | | | |

The REST API and the database use the `BeeType` name (`CLAUDE_CODE`); trowel also accepts the hyphenated lower-case form (`claude-code`). Attaching a type with no adapter fails with 400 (`No BeeKeeper registered for bee type`).

BeeKeepers are Spring beans in `trellis/src/main/java/dev/orchard/trellis/config/ApiaryConfig.java`, which registers every `BeeKeeper` bean with the registry. `OpencodeBeeKeeper` is always registered; `ClaudeCodeBeeKeeper` is gated by `orchard.apiary.claude-code.enabled` (default `true`).

### 2.3 Headless vs. Interactive Mode

`release()` defaults to starting the agent headless — as a background process/API server the Grove's own tooling talks to — so that `BeeService` can track a `processId` and move the Bee straight to `BUZZING` without a human present. For any BeeKeeper whose underlying CLI also supports an interactive/TUI mode, the convention is: a `"mode"` key in `BeeSpec.configOverrides()`, defaulting to `"headless"`, with `"interactive"` as the opt-in alternative. In interactive mode, `release()` skips starting a process itself — the cultivator launches the agent from a terminal (VS Code Remote/SSH pane) instead — and the Bee still transitions to `BUZZING` with no `processId`, on the same timing as headless. `OpencodeBeeKeeper` is the first adapter to implement this (see the OpenCode BeeKeeper adapter plan); other adapters should follow the same `"mode"` convention if/when their underlying CLI gains an equivalent interactive mode, rather than inventing a per-adapter config key. `ClaudeCodeBeeKeeper` differs on purpose: it has no headless mode, accepts only `mode=interactive` (or no `mode`), and returns `launchedByCultivator() == true`. `BeeService` therefore never calls `release()` for it, `wake` is a no-op, and the Bee rests at `HIBERNATING` instead of reporting `BUZZING`. OpenCode's `mode=interactive` keeps reporting `BUZZING`. Detecting a manually launched `claude` so the Bee could show `BUZZING` is future work.

A `processId`-less `BUZZING` Bee will never satisfy `Bee.isReady()` (`state == BUZZING && processId != null`) — accepted for now since no production code currently calls `isReady()`.

---

## 3. Bee Provisioning Flow

```mermaid
sequenceDiagram
    participant C as Client
    participant BS as BeeService
    participant BKR as BeeKeeperRegistry
    participant BK as BeeKeeper
    participant CR as CommandRunner
    participant DB as BeeRepository
    participant EP as EventPublisher

    C->>BS: POST /api/groves/{id}/bees
    Note over BS: 404 unknown Grove, 409 unless FLOURISHING
    BS->>BKR: get(beeType)
    BKR-->>BS: BeeKeeper (400 if none)
    BS->>BS: CredentialResolver.resolve(cultivatorId, beeType) merged into spec config
    BS->>DB: save(Bee.hatching()) → state: HATCHING
    BS->>EP: BeeAttachedEvent(HATCHING)
    BS-->>C: 202 Accepted, Bee in HATCHING

    Note over BS,CR: After commit, on a background thread.<br/>BeeService resolves CommandRunner via GroveProvider.vine(plot).commands()
    BS->>BK: install(bee, spec, runner, workspaceRoot)
    BK->>CR: Install agent CLI, write config
    BK-->>BS: Bee
    BS->>DB: update(bee → HIBERNATING)
    BS->>EP: BeeStateChangedEvent(HIBERNATING)

    BS->>BK: release(bee, runner, workspaceRoot)
    BK->>CR: Start agent process
    BK-->>BS: Bee (processId)
    BS->>DB: update(bee → BUZZING, processId)
    BS->>EP: BeeStateChangedEvent(BUZZING)

    alt install or release throws
        BS->>DB: update(bee → SMOKED)
        BS->>EP: BeeStateChangedEvent(SMOKED)
    end
```

Bees attach only through the REST call; there is no auto-attach when a Grove reaches FLOURISHING. Nothing monitors a Bee after provisioning (§12): a crashed agent leaves its Bee `BUZZING` until someone calls `smoke`.

A keeper returning `launchedByCultivator() == true` skips the `release()` step: the Bee stays `HIBERNATING` after `install()`.

---

## 4. Bee State Machine

```mermaid
stateDiagram-v2
    [*] --> HATCHING
    HATCHING --> HIBERNATING : install() complete
    HIBERNATING --> BUZZING : release() after install, or wake

    HATCHING --> SMOKED : install failed
    HIBERNATING --> SMOKED : first release failed

    HATCHING --> HIBERNATING : Grove stopped
    BUZZING --> HIBERNATING : Grove stopped

    HATCHING --> SMOKED : smoke
    HIBERNATING --> SMOKED : smoke
    BUZZING --> SMOKED : smoke
```

| State | Meaning |
|-------|---------|
| `HATCHING` | Bee is being installed and configured in the plot |
| `HIBERNATING` | Agent CLI is installed but Orchard has no running process for it. The resting state of a cultivator-launched Bee (Claude Code) |
| `BUZZING` | Agent process was started by `release()` |
| `POLLINATING` | Agent is actively working on a task. Reserved: no code path enters it |
| `SMOKED` | Terminal. Provisioning failed, or the Bee was stopped with `smoke` |

- `smoke` records `SMOKED` from any state, then runs the keeper's `smoke()` best-effort after commit; a keeper failure is only logged.
- `wake` acts only on a `HIBERNATING` Bee. A failed `wake` leaves it `HIBERNATING`. A `SMOKED` Bee cannot be woken, only removed.
- `GroveService.stopGrove` calls `BeeService.hibernateAll`, which moves the Grove's `HATCHING`, `BUZZING` and `POLLINATING` Bees to `HIBERNATING` and clears `processId` without contacting them. Starting the Grove again does not wake them.
- A crashed or unresponsive agent is not detected (§12).
- `BeeService` applies transitions directly. `BeeState.canTransitionTo` describes an intended graph but no production code calls it.

---

## 5. Domain Models

All domain objects are Java records with factory methods, following the existing `core/` patterns.

**Bee:**
```java
public record Bee(
    UUID id,
    UUID groveId,
    BeeType type,
    BeeState state,
    BeeSpec spec,
    String processId,
    Instant hatchedAt,
    Instant startedAt,
    Instant stoppedAt
) {
    public static Bee hatching(UUID groveId, BeeSpec spec) { /* HATCHING state */ }
    public Bee withState(BeeState state) { /* ... */ }
    public Bee withProcessId(String processId) { /* also stamps startedAt */ }
    public Bee withStoppedAt() { /* ... */ }
    public boolean isReady() { return state == BUZZING && processId != null; }
}
```

**BeeState:**
```java
public enum BeeState {
    HATCHING,      // Being installed
    HIBERNATING,   // Installed, not running
    BUZZING,       // Started by release()
    POLLINATING,   // Working; reserved, never entered
    SMOKED         // Terminal: failed or stopped
}
```

**BeeType:**
```java
public enum BeeType {
    CLAUDE_CODE,
    GEMINI,
    CODEX,
    KIRO,
    CUSTOM,
    OPENCODE
}
```

**BeeSpec:**
```java
public record BeeSpec(
    BeeType type,
    String version,
    Map<String, String> configOverrides   // null becomes an empty map; copied immutably
) {}
```

**BeeHealth:**
```java
public record BeeHealth(
    boolean alive,
    boolean responsive,
    String currentActivity,
    Instant lastCheckedAt
) {}
```

---

## 6. Database Schema

Bee persistence in the schema under `roots/src/main/resources/db/migration/`:

**`bees` table:**

| Column | Type | Constraints |
|--------|------|-------------|
| `id` | UUID | PK |
| `grove_id` | UUID | FK → groves ON DELETE CASCADE, NOT NULL |
| `type` | VARCHAR(20) | NOT NULL — `BeeType` name |
| `state` | VARCHAR(20) | NOT NULL — `BeeState` name |
| `spec_type` | VARCHAR(20) | NOT NULL — `BeeSpec.type()` name |
| `spec_version` | VARCHAR(50) | nullable |
| `process_id` | VARCHAR(100) | nullable |
| `hatched_at` | TIMESTAMP WITH TIME ZONE | NOT NULL |
| `started_at` | TIMESTAMP WITH TIME ZONE | nullable |
| `stopped_at` | TIMESTAMP WITH TIME ZONE | nullable |

Index: `idx_bees_grove_id_state` on `(grove_id, state)`.

`BeeSpec.configOverrides` is not persisted: `BeeEntity.toModel()` rebuilds the spec with an empty map, so overrides, and any credentials merged into them (§11), exist only for the lifetime of the attach request.

**Repository:**
- `BeeRepository extends JpaRepository<BeeEntity, UUID>` — `findByGroveId(UUID)`, `findByGroveIdAndState(UUID, BeeState)`, and `deleteRemovable(beeId, groveId, removableStates)`, a single conditional `DELETE` so a concurrent state change cannot slip in between check and delete.

Per-cultivator Bee preferences and stored credentials have no tables or repositories; that design is tracked in [#45](https://github.com/orchard-cde/orchard/issues/45).

---

## 7. REST API

### 7.1 Bee Management

| Method | Path | Purpose | Notes |
|--------|------|---------|-------|
| POST | `/api/groves/{id}/bees` | Attach a Bee | 202 with the Bee in HATCHING; provisioning continues in the background. 404 unknown Grove, 409 unless FLOURISHING, 400 if no BeeKeeper is registered for the type |
| GET | `/api/groves/{id}/bees` | List all Bees in a Grove | |
| GET | `/api/groves/{id}/bees/{beeId}` | Get Bee status | |
| GET | `/api/groves/{id}/bees/status` | Swarm summary: Bee count by state | |
| DELETE | `/api/groves/{id}/bees/{beeId}` | Remove a stopped Bee | 204; 409 unless HIBERNATING or SMOKED |
| POST | `/api/groves/{id}/bees/{beeId}/actions/wake` | Restart a Bee | HIBERNATING → BUZZING after the response, which still shows HIBERNATING. Returned unchanged in any other state, for a cultivator-launched keeper, or when the Grove is not reachable |
| POST | `/api/groves/{id}/bees/{beeId}/actions/smoke` | Stop a Bee | → SMOKED from any state |

Bees are grove-scoped. `BeeController` is mounted only at `/api/groves/{groveId}/bees`; there is no `/api/bees` collection.

**DTOs:**
```java
record CreateBeeRequest(@NotNull BeeType beeType, String version, Map<String, String> configOverrides) {}

record BeeResponse(UUID id, UUID groveId, BeeType type, BeeState state, String processId,
                   Instant hatchedAt, Instant startedAt, Instant stoppedAt) {}

record SwarmStatusResponse(UUID groveId, int totalBees, Map<String, Integer> byState) {}
```

### 7.2 Cultivator Preferences

Not implemented. There are no `/api/cultivators/me/bee-preferences` or `/api/cultivators/me/bee-credentials` endpoints; see [#45](https://github.com/orchard-cde/orchard/issues/45).

---

## 8. Swarming

Multiple Bees can be attached to a single Grove simultaneously. Each Bee:
- Has its own row, state and `configOverrides`
- Operates on the same filesystem (the Grove's workspace)
- Transitions states independently

Bees of different types run side by side. Two headless OpenCode Bees in one Grove are not supported: they share port 4096, `/tmp/opencode.log` and `<workspace>/.opencode/opencode.jsonc`. Several Bees of one type are tracked in [#383](https://github.com/orchard-cde/orchard/issues/383).

The swarm-status endpoint returns the Grove's Bee count by persisted state.

```mermaid
graph LR
    subgraph Grove
        subgraph VM[VM plot]
            direction TB
            WS["/workspace (shared)"]
            B1[Bee: Claude Code<br/>HIBERNATING]
            B2[Bee: OpenCode<br/>BUZZING]
        end
    end
    B1 --> WS
    B2 --> WS
```

**Concurrency note:** File-level conflicts between concurrent Bees are not prevented in v1. Cultivators should assign distinct tasks or subdirectories to each Bee. Future work may include workspace sandboxing via git worktrees or overlay filesystems.

---

## 9. Grove Lifecycle Integration

When a Grove transitions to CLEARING, all Bees must be stopped before the plot is uprooted:

> **Not yet implemented.** `BeeService` has no `GroveStateChangedEvent` listener, so clearing a grove
> uproots its plot without smoking its Bees. Today `BeeService.smoke(groveId, beeId)` is the only path
> that runs a keeper's stop command. Stopping a grove calls `BeeService.hibernateAll`, which marks its
> running Bees `HIBERNATING` without contacting them (§4). The diagram below is the intended flow.

```mermaid
sequenceDiagram
    participant GS as GroveService
    participant BS as BeeService
    participant BK as BeeKeeper
    participant SP as GroveProvider
    participant EP as EventPublisher

    GS->>EP: GroveStateChangedEvent(CLEARING)
    EP->>BS: onGroveClearing(event)

    BS->>SP: vine(plot).commands()
    SP-->>BS: runner (CommandRunner — the command channel into the plot)

    loop For each active Bee
        BS->>BK: smoke(bee, runner)
        BK-->>BS: Bee (SMOKED)
        BS->>EP: BeeStateChangedEvent(SMOKED)
    end

    BS-->>GS: All Bees stopped

    GS->>SP: uproot(plot)
    SP-->>GS: VM destroyed
```

Once built, this terminates agent processes cleanly before the plot is destroyed.

---

## 10. Event Integration

Three events, in `dev.orchard.api.event`:

```java
public record BeeAttachedEvent(
    UUID beeId,
    UUID groveId,
    BeeType beeType,
    String version,
    BeeState state,
    Instant attachedAt
) {}

public record BeeStateChangedEvent(
    UUID beeId,
    UUID groveId,
    BeeState previousState,
    BeeState newState,
    Instant changedAt
) {}

public record BeeRemovedEvent(
    UUID beeId,
    UUID groveId,
    Instant removedAt
) {}
```

`attachBee` publishes `BeeAttachedEvent`; every later transition publishes `BeeStateChangedEvent`. There is
deliberately no `beeType` on the state-change and removal events. Consumers needing the type resolve it from
`GET /api/groves/{groveId}/bees/{beeId}`; two of the publish sites hold only a bee id and would
otherwise need an extra lookup to populate a field no consumer asked for.

`BeeService` publishes every bee event after the write that caused it has committed. That
guarantees the commit precedes any listener, not that a listener's own re-read is a clean
independent observation — `afterCommit` runs before Spring unbinds transactional resources, so
a listener needing its own transaction must ask for one.

**Broadcast channels:**

| Channel | Topic / Endpoint | Event names | Status |
|---------|-----------------|-------------|--------|
| SSE | `GET /api/groves/{groveId}/events` | `bee-attached`, `bee-state-changed`, `bee-removed` | Implemented |
| WebSocket/STOMP | `/topic/grove.{groveId}.bees` | — | Not implemented |

`BeeEventBroadcaster` listens for all three events and relays them onto the grove SSE stream,
alongside the `grove-state-changed` events `GroveEventController` puts there. Both push through
`GroveSseRegistry`, which owns the per-grove emitter set, so one connection carries grove and
bee activity.

Payloads stringify UUIDs and enum names and render timestamps as ISO-8601:

```
event:bee-attached
data:{"beeId":"...","groveId":"...","beeType":"OPENCODE","version":null,"state":"HATCHING","attachedAt":"2026-09-21T12:34:56Z"}

event:bee-state-changed
data:{"beeId":"...","groveId":"...","previousState":"HIBERNATING","newState":"BUZZING","changedAt":"2026-09-21T12:34:56Z"}

event:bee-removed
data:{"beeId":"...","groveId":"...","removedAt":"2026-09-21T12:34:56Z"}
```

**Ordering.** These events carry no monotonic revision, and `changedAt` is taken per-event on
the publishing thread, so it is not a safe ordering key. Clients subscribe first, then fetch
`GET /api/groves/{groveId}/bees`, and treat the fetch as authoritative.

---

## 11. Security — Credential Storage

Credentials are not stored. `BeeService.attachBee` calls `CredentialResolver.resolve(cultivatorId, beeType)` and merges the result into the request's `configOverrides` before the Bee is saved. The only implementation, `NoOpCredentialResolver`, returns an empty map. The merged config is never persisted (§6) and never returned by the API (`BeeResponse` carries no config), so `spec.configOverrides` must be treated as sensitive wherever it is logged or broadcast.

Both adapters can leave a credential in the grove. `OpencodeBeeKeeper` writes every `configOverrides` entry, which includes any key supplied or resolved, into `<workspace>/.opencode/opencode.jsonc`. `ClaudeCodeBeeKeeper` writes only `ANTHROPIC_API_KEY`, to a dedicated file: when `configOverrides` carries `ANTHROPIC_API_KEY`, `install()` writes it to `~/.orchard/claude-code/api-key` (directory `700`, file `600`) and sets `apiKeyHelper` in `~/.claude/settings.json` to `cat` that file, merging into any existing settings and replacing a previous `apiKeyHelper`. If the settings write fails, the key file is removed. The key stays in the grove until the grove is cleared; `smoke()` does not remove it. Claude Code prefers an `ANTHROPIC_API_KEY` already in the shell over the helper, and the helper over a `/login` sign-in.

Encrypted per-cultivator credential storage is tracked in [#45](https://github.com/orchard-cde/orchard/issues/45).

---

## 12. Health Monitoring

**Not implemented.** `BeeKeeper.inspect()` returns a `BeeHealth` for one Bee, but no production code calls it: there is no scheduler, no failure threshold, no health cache and no automatic transition to `SMOKED`. A crashed agent leaves its Bee `BUZZING` until someone calls `smoke`. `swarm-status` reports counts by persisted state only.

The intended design, when built: poll every 30 seconds, scope `BUZZING` and `POLLINATING` Bees, and move a Bee to `SMOKED` after 3 consecutive failures.

**BeeHealth record:**
```java
public record BeeHealth(
    boolean alive,       // OpenCode: process exists. Claude Code: the claude binary resolves
    boolean responsive,  // OpenCode: agent answers a probe. Claude Code: claude --version succeeds
    String currentActivity,  // What the agent is doing (if detectable)
    Instant lastCheckedAt
) {}
```

For a cultivator-launched Bee, telling "installed" from "session running" needs a signal from the grove; see [#425](https://github.com/orchard-cde/orchard/issues/425).

---

## 13. Scalability Considerations

| Constraint | Detail |
|-----------|--------|
| **Health polling overhead** | Applies once polling exists (§12): linear with Bee count. For large deployments, batch commands per plot to reduce connection overhead. |
| **Process tracking** | `processId` is persisted per Bee row (`bees.process_id`). There is no reconciler, so a Trellis or plot restart leaves a stale `processId` on a `BUZZING` Bee; stopping the Grove clears it. A `BeeReconciler` (analogous to `GroveReconciler`) should run on startup to detect orphaned Bee processes. |
| **Credential decryption** | Applies once encrypted credential storage ([#45](https://github.com/orchard-cde/orchard/issues/45)) lands: CPU-bound. Consider caching decrypted keys in memory with TTL for frequently-used credentials. |
| **Commands** | Each Bee operation issues commands through the Grove's `CommandRunner`, one execution per command. Connection pooling is a future optimization. |
| **Swarming limits** | No hard limit on Bees per Grove in v1. VM resource constraints (CPU, memory) are the practical limit. |

### Future Optimizations

- **Agent-side health daemon**: Install a lightweight health reporter inside the VM that pushes status, eliminating the need for SSH-based polling
- **Persistent SSH connections**: Reuse SSH connections per VM to reduce fork overhead
- **Bee reconciler**: Detect and clean up orphaned agent processes on Trellis restart
- **Resource quotas**: Limit Bees per Grove based on VM size/spec
