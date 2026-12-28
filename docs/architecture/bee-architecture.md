# Bee Architecture — Agent Integration for Orchard Groves

This document describes the architecture of the Bee subsystem, which enables coding agents to run inside Orchard Groves. Bees are provisioned via SSH into the Grove's VM, managed by BeeKeeper adapters, and support concurrent execution (swarming).

For the themed naming glossary, see [README.md](../../README.md#themed-glossary).

**Additional terminology:**

| Term | Meaning |
|------|---------|
| **Bee** | A coding agent instance running inside a Grove |
| **BeeKeeper** | Adapter that installs, configures, and manages a specific agent CLI |
| **Apiary** | New module (`apiary/`) housing Bee provisioning logic |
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

| Method | Purpose | State Transition |
|--------|---------|-----------------|
| `install()` | Verify prerequisites, install agent CLI, via the passed-in `CommandRunner` | HATCHING → HIBERNATING |
| `release()` | Start the agent process, return Bee with processId | HIBERNATING → BUZZING |
| `smoke()` | Stop the agent process gracefully | → HIBERNATING |
| `inspect()` | Health check, return BeeHealth status | (no transition) |
| `prerequisites()` | Required software, keyed by name (e.g., `{"node": ">=18"}`) | (no transition) |
| `launchedByCultivator()` | `true` when the cultivator starts the agent themselves; `BeeService` then skips `release()` after install and `wake` does nothing | (no transition) |

### 2.1 BeeKeeperRegistry

`apiary/src/main/java/dev/orchard/apiary/BeeKeeperRegistry.java`:
- Stores BeeKeepers in a `ConcurrentHashMap<String, BeeKeeper>` keyed by `BeeType.name()`
- Methods: `register(BeeKeeper)`, `get(BeeType type)`, `isRegistered(BeeType type)`
- Follows the `ProviderInstanceRegistry` pattern from `nursery/`

### 2.2 Available BeeKeepers

| BeeKeeper | Type ID | Install Command | Prerequisites | Config Env |
|-----------|---------|-----------------|---------------|------------|
| Claude Code | `claude-code` | Native installer (`curl -fsSL https://claude.ai/install.sh`), skipped if `claude` is already on `PATH` or at `~/.local/bin/claude` | `curl`, `bash` | `ANTHROPIC_API_KEY`, optional (§11) |
| Gemini CLI | `gemini` | npm package (TBD) | Node.js 18+ | `GOOGLE_API_KEY` |
| Codex | `codex` | npm package (TBD) | Node.js 18+ | `OPENAI_API_KEY` |
| Kiro CLI | `kiro` | `curl -fsSL https://cli.kiro.dev/install \| bash` | macOS/Linux | TBD |
| OpenCode | `opencode` | curl install (binary download) | none — no API key/account required | per-session auth via URL |
| Custom | `custom` | User-provided | User-specified | User-provided env vars |

BeeKeepers are registered as Spring beans in `trellis/src/main/java/dev/orchard/trellis/config/ApiaryConfig.java`, following the `NurseryConfig` pattern. Agent-specific adapters use `@ConditionalOnProperty` for optional registration.

### 2.3 Headless vs. Interactive Mode

`release()` defaults to starting the agent headless — as a background process/API server the Grove's own tooling talks to — so that `BeeService` can track a `processId` and move the Bee straight to `BUZZING` without a human present. For any BeeKeeper whose underlying CLI also supports an interactive/TUI mode, the convention is: a `"mode"` key in `BeeSpec.configOverrides()`, defaulting to `"headless"`, with `"interactive"` as the opt-in alternative. In interactive mode, `release()` skips starting a process itself — the cultivator launches the agent from a terminal (VS Code Remote/SSH pane) instead — and the Bee still transitions to `BUZZING` with no `processId`, on the same timing as headless. `OpencodeBeeKeeper` is the first adapter to implement this (see the OpenCode BeeKeeper adapter plan); other adapters should follow the same `"mode"` convention if/when their underlying CLI gains an equivalent interactive mode, rather than inventing a per-adapter config key. `ClaudeCodeBeeKeeper` differs on purpose: it has no headless mode, accepts only `mode=interactive` (or no `mode`), and returns `launchedByCultivator() == true`. `BeeService` therefore never calls `release()` for it, `wake` is a no-op, and the Bee rests at `HIBERNATING` instead of reporting `BUZZING`. OpenCode's `mode=interactive` keeps reporting `BUZZING`. Detecting a manually launched `claude` so the Bee could show `BUZZING` is future work.

A `processId`-less `BUZZING` Bee will never satisfy `Bee.isReady()` (`state == BUZZING && processId != null`) — accepted for now since no production code currently calls `isReady()`.

---

## 3. Bee Provisioning Flow

```mermaid
sequenceDiagram
    participant GS as GroveService
    participant BS as BeeService
    participant BKR as BeeKeeperRegistry
    participant BK as BeeKeeper
    participant CR as CommandRunner
    participant DB as BeeRepository
    participant EP as EventPublisher

    Note over GS: Grove reaches FLOURISHING
    GS->>EP: GroveStateChangedEvent(FLOURISHING)

    alt Auto-attach enabled
        EP->>BS: onGroveFlourishing(event)
    else Manual attach
        Note over BS: POST /api/groves/{id}/bees
    end

    BS->>BS: CredentialResolver.resolve(cultivatorId, beeType) merged into spec config
    BS->>DB: save(Bee.hatch()) → state: HATCHING
    BS->>EP: BeeStateChangedEvent(HATCHING)

    BS->>BKR: get(beeType)
    BKR-->>BS: BeeKeeper

    Note over BS,CR: BeeService resolves CommandRunner via GroveProvider.vine(plot).commands()
    BS->>BK: install(bee, spec, runner)
    BK->>CR: Check prerequisites
    BK->>CR: Install agent CLI
    BK-->>BS: Bee (HIBERNATING)
    BS->>DB: update(bee)
    BS->>EP: BeeStateChangedEvent(HIBERNATING)

    BS->>BK: release(bee, runner)
    BK->>CR: Start agent process
    BK-->>BS: Bee (BUZZING, processId)
    BS->>DB: update(bee)
    BS->>EP: BeeStateChangedEvent(BUZZING)

    loop Health monitoring (every 30s)
        BS->>BK: inspect(bee, runner)
        BK-->>BS: BeeHealth
        alt 3 consecutive failures
            BS->>DB: update(bee → SMOKED)
            BS->>EP: BeeStateChangedEvent(SMOKED)
        end
    end
```

A keeper returning `launchedByCultivator() == true` skips the `release()` step: the Bee stays `HIBERNATING` after `install()`.

---

## 4. Bee State Machine

```mermaid
stateDiagram-v2
    [*] --> HATCHING
    HATCHING --> HIBERNATING : Installation complete
    HIBERNATING --> BUZZING : release() / wake from HIBERNATING
    BUZZING --> POLLINATING : Agent starts task
    POLLINATING --> BUZZING : Task complete

    BUZZING --> HIBERNATING : smoke() (graceful stop)

    HATCHING --> SMOKED : Install failed
    HIBERNATING --> SMOKED : Release failed
    BUZZING --> SMOKED : Process crashed
    POLLINATING --> SMOKED : Process crashed

    SMOKED --> BUZZING : wake (restart)
```

| State | Meaning |
|-------|---------|
| `HATCHING` | Bee is being installed and configured on the VM |
| `HIBERNATING` | Agent CLI is installed but process is not running |
| `BUZZING` | Agent process is running and idle/ready |
| `POLLINATING` | Agent is actively working on a task |
| `SMOKED` | Error state — process crashed, became unresponsive, or install failed |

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
    public static Bee hatch(UUID groveId, BeeSpec spec) { /* HATCHING state */ }
    public Bee withState(BeeState state) { /* ... */ }
    public Bee withProcessId(String processId) { /* ... */ }
    public boolean isActive() { return state == BUZZING || state == POLLINATING; }
}
```

**BeeState:**
```java
public enum BeeState {
    HATCHING,      // Being installed
    HIBERNATING,   // Installed, not running
    BUZZING,       // Running, idle
    POLLINATING,   // Running, working
    SMOKED         // Error
}
```

**BeeType:**
```java
public enum BeeType {
    CLAUDE_CODE("claude-code"),
    GEMINI("gemini"),
    CODEX("codex"),
    KIRO("kiro"),
    OPENCODE("opencode"),
    CUSTOM("custom");

    private final String value;
    BeeType(String value) { this.value = value; }
    public String value() { return value; }
}
```

**BeeSpec:**
```java
public record BeeSpec(
    BeeType type,
    String version,
    Map<String, String> configOverrides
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

`BeeSpec.configOverrides` is not persisted: `BeeEntity.toModel()` rebuilds the spec with an empty map, so overrides, and any credentials merged into them (§11), exist only for the lifetime of the attach request.

**Repository:**
- `BeeRepository extends JpaRepository<BeeEntity, UUID>` — `findByGroveId(UUID)`, `findByGroveIdAndState(UUID, BeeState)`, and `deleteRemovable(beeId, groveId, removableStates)`, a single conditional `DELETE` so a concurrent state change cannot slip in between check and delete.

Per-cultivator Bee preferences and stored credentials have no tables or repositories; that design is tracked in [#45](https://github.com/orchard-cde/orchard/issues/45).

---

## 7. REST API

### 7.1 Bee Management

| Method | Path | Purpose | Notes |
|--------|------|---------|-------|
| POST | `/api/groves/{id}/bees` | Attach a Bee | Grove must be FLOURISHING |
| GET | `/api/groves/{id}/bees` | List all Bees in a Grove | |
| GET | `/api/groves/{id}/bees/{beeId}` | Get Bee status | |
| GET | `/api/groves/{id}/bees/status` | Swarm summary: Bee count by state | |
| DELETE | `/api/groves/{id}/bees/{beeId}` | Remove a stopped Bee | 204; 409 unless HIBERNATING or SMOKED |
| POST | `/api/groves/{id}/bees/{beeId}/actions/wake` | Restart a Bee | HIBERNATING → BUZZING; any other state is returned unchanged |
| POST | `/api/groves/{id}/bees/{beeId}/actions/smoke` | Stop a Bee | → SMOKED |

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
- Has its own independent agent process
- Has its own credentials and configuration
- Operates on the same filesystem (the Grove's `/workspace`)
- Transitions states independently

The swarm-status endpoint provides a consolidated view of all Bees in a Grove.

```mermaid
graph LR
    subgraph Grove
        subgraph VM[VM plot]
            direction TB
            WS["/workspace (shared)"]
            B1[Bee: Claude Code<br/>HIBERNATING]
            B2[Bee: Gemini<br/>POLLINATING]
            B3[Bee: Custom/Aider<br/>BUZZING]
        end
    end
    B1 --> WS
    B2 --> WS
    B3 --> WS
```

**Concurrency note:** File-level conflicts between concurrent Bees are not prevented in v1. Cultivators should assign distinct tasks or subdirectories to each Bee. Future work may include workspace sandboxing via git worktrees or overlay filesystems.

---

## 9. Grove Lifecycle Integration

When a Grove transitions to CLEARING, all Bees must be stopped before the plot is uprooted:

> **Not yet implemented.** `BeeService` has no `GroveStateChangedEvent` listener, so clearing a grove
> uproots its plot without smoking its Bees. Today a Bee is stopped only by an explicit
> `BeeService.smoke(beeId)`. The diagram below is the intended flow.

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

This ensures agent processes are cleanly terminated before the VM is destroyed.

---

## 10. Event Integration

New event: `BeeStateChangedEvent`

```java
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

There is deliberately no `beeType` on these events. Consumers needing the type resolve it from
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

`ClaudeCodeBeeKeeper` is the one adapter that writes a key into the grove. When `configOverrides` carries `ANTHROPIC_API_KEY`, `install()` writes it to `~/.orchard/claude-code/api-key` (directory `700`, file `600`) and sets `apiKeyHelper` in `~/.claude/settings.json` to `cat` that file, merging into any existing settings and replacing a previous `apiKeyHelper`. If the settings write fails, the key file is removed. The key stays in the grove until the grove is cleared; `smoke()` does not remove it. Claude Code prefers an `ANTHROPIC_API_KEY` already in the shell over the helper, and the helper over a `/login` sign-in.

Encrypted per-cultivator credential storage is tracked in [#45](https://github.com/orchard-cde/orchard/issues/45).

---

## 12. Health Monitoring

| Parameter | Value |
|-----------|-------|
| **Poll interval** | 30 seconds |
| **Failure threshold** | 3 consecutive failures → SMOKED |
| **Implementation** | `@Scheduled` method on `BeeService` |
| **Scope** | All Bees in BUZZING or POLLINATING state |

**BeeHealth record:**
```java
public record BeeHealth(
    boolean alive,       // Process exists on the VM
    boolean responsive,  // Agent responds to health probe
    String currentActivity,  // What the agent is doing (if detectable)
    Instant lastCheckedAt
) {}
```

Health state is cached in memory and served by the `swarm-status` endpoint for efficient querying.

---

## 13. Scalability Considerations

| Constraint | Detail |
|-----------|--------|
| **Health polling overhead** | Linear with Bee count. For large deployments, batch SSH commands per VM to reduce connection overhead. |
| **Process tracking** | In-memory `processId` strings. A `BeeReconciler` (analogous to `GroveReconciler`) should run on startup to detect orphaned Bee processes. |
| **Credential decryption** | CPU-bound. Consider caching decrypted keys in memory with TTL for frequently-used credentials. |
| **SSH commands** | Fork per command, same as existing `SshExecutor` pattern. Connection pooling is a future optimization. |
| **Swarming limits** | No hard limit on Bees per Grove in v1. VM resource constraints (CPU, memory) are the practical limit. |

### Future Optimizations

- **Agent-side health daemon**: Install a lightweight health reporter inside the VM that pushes status, eliminating the need for SSH-based polling
- **Persistent SSH connections**: Reuse SSH connections per VM to reduce fork overhead
- **Bee reconciler**: Detect and clean up orphaned agent processes on Trellis restart
- **Resource quotas**: Limit Bees per Grove based on VM size/spec
