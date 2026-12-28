# Bee Architecture — Agent Integration for Orchard Groves

This document describes the architecture of the Bee subsystem, which enables coding agents to run inside Orchard Groves. Bees are provisioned through the Grove's command channel into its plot, managed by BeeKeeper adapters, and several can be attached to one Grove (swarming).

For the themed naming glossary, see [README.md](../../README.md#themed-glossary).

**Additional terminology:**

| Term | Meaning |
|------|---------|
| **Bee** | A coding agent instance attached to a Grove |
| **BeeKeeper** | Adapter that installs, configures, and manages a specific agent CLI |
| **Apiary** | Module housing Bee provisioning logic |
| **Swarming** | Multiple Bees attached to the same Grove |

---

## 1. Module Dependency Graph

```mermaid
graph TD
    trellis[trellis - Spring Boot app<br/>incl. the REST layer]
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

**Key**: Solid arrows are compile-time module dependencies. Dashed arrows are runtime network communication. Apiary depends on core for the domain models and on vine for the command channel that BeeKeepers use to run commands against a Grove. Canopy is a separate Next.js application in the [`orchard-cde/orchard-ui`](https://github.com/orchard-cde/orchard-ui) repository.

---

## 2. BeeKeeper

A BeeKeeper is the extension point for one agent CLI. Trellis owns the Bee's record and state; the keeper only runs commands in the Grove. For every operation Trellis resolves the command channel for the Bee's Grove and hands it to the keeper, so a keeper never deals with plots, providers or SSH directly. All operations are asynchronous.

| Operation | What the keeper does | State Trellis records around it |
|-----------|----------------------|---------------------------------|
| Install | Installs the agent CLI and writes its config | HATCHING → HIBERNATING |
| Release | Starts the agent process and reports its process ID | HIBERNATING → BUZZING |
| Smoke | Best-effort stop of the agent process | none; Trellis has already recorded SMOKED |
| Inspect | Reports whether the agent is alive and responsive | none. Nothing calls it yet (§12) |
| Prerequisites | Declares the software the keeper needs in the Grove | none. Declarative only: nothing checks it, so a missing tool surfaces as a failed install |

A keeper can also declare that the **cultivator launches the agent**. Trellis then skips Release after Install, and `wake` does nothing for that Bee.

### 2.1 Registry

Keepers are held in a registry keyed by Bee type. Every keeper present in the application is registered at startup. Attaching a Bee whose type has no registered keeper is rejected.

### 2.2 BeeKeepers

| Agent | Bee type | Status | Install | Needs in the Grove | Config |
|-------|----------|--------|---------|--------------------|--------|
| OpenCode | `OPENCODE` | Implemented | Install script fetched with `curl`, skipped if `opencode` is already present | `curl`, `git` | Every config override is written to `.opencode/opencode.jsonc` in the workspace; no API key or account required |
| Claude Code | `CLAUDE_CODE` | Implemented | Native installer (`curl -fsSL https://claude.ai/install.sh`), skipped if `claude` is already on `PATH` or at `~/.local/bin/claude` | `curl`, `bash` | `ANTHROPIC_API_KEY`, optional (§11) |
| Gemini CLI | `GEMINI` | No adapter | | | |
| Codex | `CODEX` | No adapter | | | |
| Kiro CLI | `KIRO` | No adapter | | | |
| Custom | `CUSTOM` | No adapter | | | |

The REST API and the database use the upper-case type name (`CLAUDE_CODE`); trowel also accepts the hyphenated lower-case form (`claude-code`).

The OpenCode keeper is always registered. The Claude Code keeper can be turned off with `orchard.apiary.claude-code.enabled=false`; it defaults to on.

### 2.3 Headless vs. Interactive Mode

Release defaults to starting the agent headless — as a background process or API server the Grove's own tooling talks to — so that Trellis can track a process ID and move the Bee straight to `BUZZING` without a human present.

For a keeper whose CLI also has an interactive/TUI mode, the convention is a `mode` config override, defaulting to `headless`, with `interactive` as the opt-in alternative. In interactive mode Release starts nothing — the cultivator launches the agent from a terminal — and the Bee still moves to `BUZZING`, with no process ID, on the same timing as headless. OpenCode implements this; other keepers should follow the same `mode` convention rather than inventing their own key.

Claude Code differs on purpose. It has no headless mode, accepts only `mode=interactive` (or no `mode`), and declares itself cultivator-launched. Trellis therefore never calls Release for it, `wake` is a no-op, and the Bee rests at `HIBERNATING` instead of reporting `BUZZING`. Detecting a manually launched `claude` so the Bee could show `BUZZING` is tracked in [#425](https://github.com/orchard-cde/orchard/issues/425).

---

## 3. Bee Provisioning Flow

```mermaid
sequenceDiagram
    participant C as Client
    participant T as Trellis
    participant K as BeeKeeper
    participant G as Grove (command channel)
    participant DB as Database
    participant E as Events

    C->>T: POST /api/groves/{id}/bees
    Note over T: 404 unknown Grove<br/>409 unless FLOURISHING<br/>400 if no keeper for the type
    T->>T: Resolve the cultivator's credentials, merge into the Bee's config
    T->>DB: Save Bee (HATCHING)
    T->>E: bee-attached
    T-->>C: 202 Accepted, Bee in HATCHING

    Note over T,G: After commit, in the background
    T->>K: Install
    K->>G: Install agent CLI, write config
    K-->>T: done
    T->>DB: Bee → HIBERNATING
    T->>E: bee-state-changed

    T->>K: Release
    K->>G: Start agent process
    K-->>T: process ID
    T->>DB: Bee → BUZZING
    T->>E: bee-state-changed

    alt Install or Release fails
        T->>DB: Bee → SMOKED
        T->>E: bee-state-changed
    end
```

Bees attach only through the REST call; there is no auto-attach when a Grove reaches FLOURISHING. A cultivator-launched keeper skips the Release step, so its Bee stays `HIBERNATING` after Install. Nothing monitors a Bee after provisioning (§12): a crashed agent leaves its Bee `BUZZING` until someone smokes it.

---

## 4. Bee State Machine

```mermaid
stateDiagram-v2
    [*] --> HATCHING
    HATCHING --> HIBERNATING : install complete
    HIBERNATING --> BUZZING : release after install, or wake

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
| `BUZZING` | Agent process was started by Orchard |
| `POLLINATING` | Agent is actively working on a task. Reserved: nothing enters it yet |
| `SMOKED` | Terminal. Provisioning failed, or the Bee was stopped with `smoke` |

- **Smoke** records `SMOKED` from any state, then asks the keeper to stop the agent, best-effort; a keeper failure is only logged.
- **Wake** acts only on a `HIBERNATING` Bee. A failed wake leaves it `HIBERNATING`. A `SMOKED` Bee cannot be woken, only removed.
- **Stopping a Grove** moves its `HATCHING`, `BUZZING` and `POLLINATING` Bees to `HIBERNATING` and clears their process IDs without contacting them. Starting the Grove again does not wake them.
- A crashed or unresponsive agent is not detected (§12).
- Transitions are applied as described here; the intended transition graph is not enforced as a guard.

---

## 5. Domain Model

**Bee** — one agent instance attached to one Grove.

| Field | Meaning |
|-------|---------|
| id, grove | Identity and the Grove it belongs to |
| type | Which agent (§2.2) |
| state | Position in the state machine (§4) |
| spec | What was asked for: type, optional version, config overrides |
| process ID | Set when Orchard started the agent; absent for interactive and cultivator-launched Bees |
| hatched / started / stopped | Timestamps for attach, process start and stop |

**Bee spec** — the request: agent type, an optional version, and a map of config overrides. Overrides are free-form per keeper (`mode`, API keys, agent settings).

**Bee health** — the result of an Inspect: alive, responsive, current activity if detectable, and when it was checked. For OpenCode, alive means the process exists and responsive means it answers a probe. For Claude Code, alive means the `claude` binary is present and responsive means `claude --version` succeeds, since Orchard does not own the process.

---

## 6. Database Schema

**`bees` table:**

| Column | Type | Constraints |
|--------|------|-------------|
| `id` | UUID | PK |
| `grove_id` | UUID | FK → groves ON DELETE CASCADE, NOT NULL |
| `type` | VARCHAR(20) | NOT NULL — Bee type name |
| `state` | VARCHAR(20) | NOT NULL — Bee state name |
| `spec_type` | VARCHAR(20) | NOT NULL — requested type |
| `spec_version` | VARCHAR(50) | nullable |
| `process_id` | VARCHAR(100) | nullable |
| `hatched_at` | TIMESTAMP WITH TIME ZONE | NOT NULL |
| `started_at` | TIMESTAMP WITH TIME ZONE | nullable |
| `stopped_at` | TIMESTAMP WITH TIME ZONE | nullable |

Indexed on `(grove_id, state)`.

Config overrides are not persisted. A Bee read back from the database has an empty override map, so overrides, and any credentials merged into them (§11), exist only for the lifetime of the attach request.

Removing a Bee is a single conditional delete, so a concurrent state change cannot slip in between the state check and the delete.

Per-cultivator Bee preferences and stored credentials have no tables; that design is tracked in [#45](https://github.com/orchard-cde/orchard/issues/45).

---

## 7. REST API

### 7.1 Bee Management

| Method | Path | Purpose | Notes |
|--------|------|---------|-------|
| POST | `/api/groves/{id}/bees` | Attach a Bee | 202 with the Bee in HATCHING; provisioning continues in the background. 404 unknown Grove, 409 unless FLOURISHING, 400 if the type has no keeper |
| GET | `/api/groves/{id}/bees` | List all Bees in a Grove | |
| GET | `/api/groves/{id}/bees/{beeId}` | Get Bee status | |
| GET | `/api/groves/{id}/bees/status` | Swarm summary: Bee count by state | |
| DELETE | `/api/groves/{id}/bees/{beeId}` | Remove a stopped Bee | 204; 409 unless HIBERNATING or SMOKED |
| POST | `/api/groves/{id}/bees/{beeId}/actions/wake` | Restart a Bee | HIBERNATING → BUZZING after the response, which still shows HIBERNATING. Returned unchanged in any other state, for a cultivator-launched Bee, or when the Grove is not reachable |
| POST | `/api/groves/{id}/bees/{beeId}/actions/smoke` | Stop a Bee | → SMOKED from any state |

Bees are grove-scoped; there is no top-level `/api/bees` collection.

| Body | Fields |
|------|--------|
| Attach request | `beeType` (required), `version`, `configOverrides` |
| Bee response | `id`, `groveId`, `type`, `state`, `processId`, `hatchedAt`, `startedAt`, `stoppedAt` |
| Swarm status | `groveId`, `totalBees`, `byState` (count per state name) |

The Bee response carries no config, so overrides and credentials are never returned.

### 7.2 Cultivator Preferences

Not implemented. There are no endpoints for per-cultivator Bee preferences or credentials; see [#45](https://github.com/orchard-cde/orchard/issues/45).

---

## 8. Swarming

Multiple Bees can be attached to a single Grove simultaneously. Each Bee:
- Has its own record, state and config overrides
- Operates on the same filesystem (the Grove's workspace)
- Transitions states independently

Bees of different types run side by side. Two headless OpenCode Bees in one Grove are not supported: they would share one port, one log file and one config file. Several Bees of one type are tracked in [#383](https://github.com/orchard-cde/orchard/issues/383).

The swarm summary endpoint returns the Grove's Bee count by state.

```mermaid
graph LR
    subgraph Grove
        subgraph VM[Plot]
            direction TB
            WS["workspace (shared)"]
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

When a Grove transitions to CLEARING, all Bees should be stopped before the plot is uprooted.

> **Not yet implemented.** Trellis does not react to Grove state changes on behalf of Bees, so clearing a
> Grove uproots its plot without smoking its Bees. Today an explicit `smoke` is the only path that asks a
> keeper to stop its agent. Stopping a Grove marks its running Bees `HIBERNATING` without contacting them
> (§4). The diagram below is the intended flow.

```mermaid
sequenceDiagram
    participant T as Trellis (Grove lifecycle)
    participant B as Trellis (Bees)
    participant K as BeeKeeper
    participant P as Grove provider
    participant E as Events

    T->>E: Grove → CLEARING
    E->>B: Grove is clearing

    loop For each active Bee
        B->>K: Smoke
        K-->>B: stopped
        B->>E: bee-state-changed (SMOKED)
    end

    B-->>T: All Bees stopped

    T->>P: Uproot plot
    P-->>T: Plot destroyed
```

Once built, this terminates agent processes cleanly before the plot is destroyed.

---

## 10. Event Integration

Trellis publishes three Bee events, each after the write that caused it has committed:

| Event | When | Carries |
|-------|------|---------|
| `bee-attached` | A Bee is attached | Bee, Grove, type, version, state, time |
| `bee-state-changed` | Any later transition | Bee, Grove, previous state, new state, time |
| `bee-removed` | A Bee is removed | Bee, Grove, time |

State-change and removal events deliberately carry no Bee type; a consumer that needs it reads the Bee.

Publishing after commit guarantees the commit precedes any listener. It does not give a listener its own transaction: one that needs to re-read independently must open one.

**Broadcast channels:**

| Channel | Topic / Endpoint | Event names | Status |
|---------|-----------------|-------------|--------|
| SSE | `GET /api/groves/{groveId}/events` | `bee-attached`, `bee-state-changed`, `bee-removed` | Implemented |
| WebSocket/STOMP | `/topic/grove.{groveId}.bees` | — | Not implemented |

Bee events are relayed onto the same per-Grove SSE stream that carries `grove-state-changed`, so one connection carries Grove and Bee activity.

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

Credentials are not stored. On attach, Trellis asks a credential resolver for the cultivator's credentials for that Bee type and merges the result into the request's config overrides before the Bee is saved. The only resolver today returns nothing. The merged config is never persisted (§6) and never returned by the API (§7), so config overrides must be treated as sensitive wherever they are logged or broadcast.

Both adapters can leave a credential in the Grove:

- **OpenCode** writes every config override, which includes any key supplied or resolved, into its config file in the workspace.
- **Claude Code** writes only `ANTHROPIC_API_KEY`, to a dedicated file: `~/.orchard/claude-code/api-key` (directory `700`, file `600`). It then points `apiKeyHelper` in `~/.claude/settings.json` at that file, merging into any existing settings and replacing a previous `apiKeyHelper`. If either write fails, the key file is removed. Claude Code prefers an `ANTHROPIC_API_KEY` already in the shell over the helper, and the helper over a `/login` sign-in.

A delivered key stays in the Grove until the Grove is cleared; smoking the Bee does not remove it.

Encrypted per-cultivator credential storage is tracked in [#45](https://github.com/orchard-cde/orchard/issues/45). A shared convention for where keepers put keys and config is tracked in [#426](https://github.com/orchard-cde/orchard/issues/426).

---

## 12. Health Monitoring

**Not implemented.** A keeper can report a Bee's health (§5), but nothing asks: there is no scheduler, no failure threshold, no health cache and no automatic transition to `SMOKED`. A crashed agent leaves its Bee `BUZZING` until someone smokes it. The swarm summary reports counts by recorded state only.

The intended design, when built:

| Parameter | Value |
|-----------|-------|
| **Poll interval** | 30 seconds |
| **Failure threshold** | 3 consecutive failures → SMOKED |
| **Scope** | All Bees in BUZZING or POLLINATING state |

For a cultivator-launched Bee, telling "installed" from "session running" needs a signal from the Grove; see [#425](https://github.com/orchard-cde/orchard/issues/425).

---

## 13. Scalability Considerations

| Constraint | Detail |
|-----------|--------|
| **Health polling overhead** | Applies once polling exists (§12): linear with Bee count. For large deployments, batch commands per plot to reduce connection overhead. |
| **Process tracking** | The process ID is persisted with the Bee. There is no reconciler, so a Trellis or plot restart leaves a stale process ID on a `BUZZING` Bee; stopping the Grove clears it. A Bee reconciler, analogous to the Grove one, should run on startup to detect orphaned agent processes. |
| **Credential decryption** | Applies once encrypted credential storage ([#45](https://github.com/orchard-cde/orchard/issues/45)) lands: CPU-bound. Consider caching decrypted keys in memory with TTL for frequently-used credentials. |
| **Commands** | Each Bee operation issues commands through the Grove's command channel, one execution per command. Connection pooling is a future optimization. |
| **Swarming limits** | No hard limit on Bees per Grove in v1. Plot resource constraints (CPU, memory) are the practical limit. |

### Future Optimizations

- **Agent-side health daemon**: Install a lightweight health reporter inside the plot that pushes status, eliminating the need for polling
- **Persistent connections**: Reuse connections per plot to reduce per-command overhead
- **Bee reconciler**: Detect and clean up orphaned agent processes on Trellis restart
- **Resource quotas**: Limit Bees per Grove based on plot size/spec
