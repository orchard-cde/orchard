# Using Bees

A bee is an AI coding assistant installed into a grove. Bees run next to the code in the grove's workspace, and every `trowel bee` command acts on one grove.

## Supported Types

| Type argument | Bee type | Status |
|---------------|----------|--------|
| `opencode` | `OPENCODE` | Installable |
| `claude-code` | `CLAUDE_CODE` | Installable. See [Claude Code](#claude-code) |
| `gemini`, `codex`, `kiro`, `custom` | `GEMINI`, `CODEX`, `KIRO`, `CUSTOM` | Accepted by the CLI, but no installer exists yet, so the install is rejected. Gemini and Codex are tracked in [#42](https://github.com/orchard-cde/orchard/issues/42) and [#43](https://github.com/orchard-cde/orchard/issues/43) |

The type argument is case-insensitive and accepts hyphens (`claude-code` maps to `CLAUDE_CODE`).

## Claude Code

`install claude-code` runs the native installer (`curl` and `bash` must be present in the grove) unless a `claude` binary is already on `PATH` or at `~/.local/bin/claude`; an existing binary is kept and `-v` is not enforced. `-v` accepts `stable`, `latest` or a semantic version such as `2.1.89`.

The bee is not launched for you. It stays `HIBERNATING` after install, and `wake` does nothing for it. Open a terminal in the grove and run `claude` (`~/.local/bin/claude` if it is not on `PATH`). Detecting a manually launched `claude`, so the bee could show `BUZZING`, is future work.

Authentication, highest precedence first:

1. An `ANTHROPIC_API_KEY` already set in the cultivator's shell.
2. A key delivered at install time.
3. A `/login` subscription sign-in inside `claude`.

To deliver a key, send it in `configOverrides` of the attach request. The trowel CLI cannot send `configOverrides`, so this works over the REST API only; trowel support is tracked in [#423](https://github.com/orchard-cde/orchard/issues/423).

Keep the key off the command line and out of shell history: read it without echo, write the body to a file readable only by you, send it from the file, then remove it. `<token>` is the bearer token trowel sends to the server.

```bash
read -rs ANTHROPIC_KEY
(umask 077; printf '{"beeType": "CLAUDE_CODE", "configOverrides": {"ANTHROPIC_API_KEY": "%s"}}' "$ANTHROPIC_KEY" > claude-bee.json)
unset ANTHROPIC_KEY
curl -X POST "$ORCHARD_SERVER_URL/api/groves/<grove-id>/bees" \
  -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  --data-binary @claude-bee.json
rm claude-bee.json
```

The key is written to `~/.orchard/claude-code/api-key` (mode `600`) and referenced by `apiKeyHelper` in `~/.claude/settings.json`; other settings in that file are kept, and an existing `apiKeyHelper` is replaced. Both stay in the grove until it is cleared. `smoke` does not remove them. Without a key, sign in with `/login`. To go back to `/login`, remove `apiKeyHelper` from `~/.claude/settings.json` and delete `~/.orchard/claude-code/api-key`.

A wrong key looks like a hang: with a wrong key, `claude -p` was observed to retry for about 3.5 minutes with no output before failing. To replace a key, attach a new Claude Code bee with the corrected key; the install overwrites the key file even when `claude` is already installed.

`configOverrides.mode` may be omitted or `interactive`; any other value fails the install.

The adapter installs wherever the grove's vine lands: inside the devcontainer for container and pod groves, on the VM itself for VM groves, as the OpenCode bee does. None of the grove providers has been exercised end to end; the install and key-delivery commands were run by hand in a plain devcontainer base image.

Set `orchard.apiary.claude-code.enabled=false` to turn the type off; it defaults to on.

## Choosing a Grove

Every bee subcommand needs a grove ID. Pass it with `-g`/`--grove` or set `ORCHARD_GROVE_ID`. The option belongs to `trowel bee` itself, so it goes **before** the subcommand:

```bash
trowel bee -g <grove-id> list          # correct
trowel bee list -g <grove-id>          # rejected: -g is not accepted after the subcommand

export ORCHARD_GROVE_ID=<grove-id>     # alternative: omit -g entirely
trowel bee list
```

## Commands

| Command | Alias | Purpose |
|---------|-------|---------|
| `trowel bee -g <grove> install <type> [-v <version>]` | `add` | Install a bee into the grove. `-v` sets a version string such as `latest` or `1.2.3` |
| `trowel bee -g <grove> list` | `ls` | List the grove's bees with state and hatch time |
| `trowel bee -g <grove> show <bee-id>` | | Print one bee's ID, type, state, process ID and timestamps |
| `trowel bee -g <grove> wake <bee-id>` | | Wake a hibernating bee (does nothing for `claude-code`; see [Claude Code](#claude-code)) |
| `trowel bee -g <grove> smoke <bee-id>` | | Shut a bee down. Moves it to `SMOKED` |
| `trowel bee -g <grove> status` | | Swarm summary: total bees and a count per state |

Example:

```bash
trowel bee -g <grove-id> install opencode
trowel bee -g <grove-id> show <bee-id>
trowel bee -g <grove-id> list
```

`install` prints the new bee's details and the next command to run. Use `show` on that bee ID to follow it.

To see command help, use `trowel help bee`. `trowel bee --help` currently fails with `Unknown option: '--help'` because the `bee` command does not mix in the standard help options. That is a known defect and is not documented as expected behaviour.

## Lifecycle

| State | Meaning |
|-------|---------|
| `HATCHING` | Install in progress |
| `HIBERNATING` | Agent is installed but not running |
| `BUZZING` | Agent was started by Orchard |
| `POLLINATING` | Agent is busy with a task. Reserved: no bee enters this state yet |
| `SMOKED` | Stopped with `smoke`, or the install or start failed |

What moves a bee between states:

- A finished install moves the bee from `HATCHING` to `HIBERNATING`. An `opencode` bee is then started and becomes `BUZZING`; a `claude-code` bee stays `HIBERNATING` (see [Claude Code](#claude-code)).
- `wake` moves a `HIBERNATING` bee to `BUZZING`. It does nothing for a `claude-code` bee, and a failed wake leaves the bee `HIBERNATING`.
- Stopping the grove moves its running bees back to `HIBERNATING`. Starting the grove again does not wake them.
- `smoke` moves a bee to `SMOKED` from any state, and a failed install or start does the same. `SMOKED` is final, so a smoked bee cannot be woken. Install a new bee instead.

Orchard does not watch a bee after it starts: an agent that crashes stays `BUZZING` until you smoke it. For how the server drives these transitions, see [Bee Architecture](../architecture/bee-architecture.md).
