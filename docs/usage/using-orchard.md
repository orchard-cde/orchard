# Using Orchard

This guide covers how to use Orchard against a deployed instance — planting groves, managing workspaces, and connecting to your development environments.

For the themed naming glossary, see [README.md](../../README.md#themed-glossary).

## Prerequisites

- The Orchard CLI (Trowel) — see [Building the CLI](#building-the-cli)
- The server URL for your Orchard deployment
- Your cultivator (user) ID

## Building the CLI

Clone the repository and build the CLI fat JAR:

```bash
git clone https://github.com/orchard-cde/orchard.git
cd orchard
./gradlew :trowel:fatJar
```

The JAR is at `trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar`. For convenience, alias it:

```bash
alias trowel='java -jar /path/to/trowel-0.1.0-SNAPSHOT-all.jar'
```

## Configuration

Initialize your CLI configuration:

```bash
trowel config init
```

This creates `~/.orchard/config.toml` with a single target. Set your server URL and cultivator ID on the active target:

```toml
active = "local"

[targets.local]
server = "https://your-orchard-instance.example.com"
cultivator = "<your-uuid>"
```

The TOML format supports multiple named targets (e.g. `local`, `production`); switch between them with `trowel config target set <name>` or per-command with `--target`. A legacy `~/.orchard/config.properties` file is migrated automatically on first `trowel config init`.

Configuration can also be set via:
- CLI flags: `--server`, `--cultivator`, `--target`
- Environment variables: `ORCHARD_SERVER_URL`, `ORCHARD_CULTIVATOR_ID`, `ORCHARD_TARGET`

## Checking Server Status

Verify connectivity to your Orchard instance:

```bash
trowel status
```

## Planting a Grove

A grove is a workspace — a VM with a devcontainer provisioned from a Git repository.

```bash
trowel grove plant https://github.com/user/repo
```

Provisioning is asynchronous. The command returns immediately with a grove ID. The grove transitions through states: PREPARING → PLANTING → GROWING → FLOURISHING.

## Listing Groves

```bash
trowel grove list
```

## Viewing Grove Details

```bash
trowel grove show <grove-id>
```

This shows the grove's state, plot info, fruit (container) status, and SSH connection details. A VM plot shows its host and SSH port; a container plot shows its runtime and has no SSH details, so `ssh-config` returns 409 for it.

## Secrets

A devcontainer declares the secrets it needs by name; the values live in Orchard's secret store (Knothole), encrypted at rest and scoped to your cultivator, never in the repository:

```json
"secrets": {
  "NPM_TOKEN": { "description": "Read token for the private registry", "documentationUrl": "https://example.com/tokens" }
}
```

```bash
trowel secret set NPM_TOKEN --value-file ~/npm-token   # or pipe it on stdin, or type it at the prompt
trowel secret list                                     # names and timestamps, never values
trowel secret rm -f NPM_TOKEN
```

Names match `[A-Za-z_][A-Za-z0-9_]{0,254}`; `PATH`, `IFS`, `ENV`, `BASH_ENV`, `LD_PRELOAD`, `LD_LIBRARY_PATH`, `HOME`, and `SHELL` are reserved. A value is never accepted as a command-line argument. `--value-file` stores the file's bytes verbatim, trailing newline included; stdin drops one trailing newline (`\n` or `\r\n`).

Each Trellis database needs its own vault directory (`orchard.knothole.vault-path`); the dev-server keeps its own under `~/.orchard/data/knothole`, beside its H2 database. The store's limits are properties with defaults: `orchard.knothole.max-value-size` (`64KB`), `stale-temp-age` (`60s`, after which an abandoned temp file in the vault is purged), `inspect-timeout` (`30s`, inspecting a container before delivery), and `delivery-timeout` (`60s`, each command that writes a secrets file or hook into a grove).

After the fruit is grown and after every start, Orchard writes each declared secret you have stored into the fruit at `/dev/shm/orchard/secrets.env` (memory-backed, owned by root, readable by the remote user's group) and, on a VM plot, onto the VM at `/run/orchard/secrets/secrets.env` (a tmpfs remounted read-only, readable by `cultivator`). `/etc/profile.d/orchard-secrets.sh`, also sourced from `/etc/bash.bashrc`, exports them into login and interactive shells in both places: `trowel grove connect`, SSH sessions, and bees. The hook relies on `/etc/profile` sourcing `/etc/profile.d/*.sh` (Debian, Ubuntu, Alpine, and Fedora images do) and, for zsh, on a guarded line Orchard appends to `/etc/zsh/zprofile` or `/etc/zprofile`. Values never reach the seedling's disk, the container's image layer, a command line, a log line, or the database.

A set, rotation, or removal reaches a running grove on its next start (`trowel grove stop`, then `trowel grove start`); a new grove gets the values current when it is planted. A declared secret you have not stored does not fail the grove: it flourishes without it, and `trowel grove show` lists it under "Missing secrets" with its description and documentation URL.

Limitations:

- Lifecycle commands (`postCreateCommand`, `postStartCommand`, and the rest) run inside `devcontainer up`, before delivery, and do not see secrets. Neither does a non-login, non-interactive shell such as `sh -c`; use `sh -lc`.
- A grove blights instead of flourishing without a stored secret it cannot deliver safely: a container plot whose fruit runs with `--ipc=host` (its `/dev/shm` is the host's), and the legacy provisioning path (`orchard.nursery.use-devcontainer-cli=false`), which cannot resolve the remote user.

## Providers

A provider instance is a named, runtime-managed configuration of one provider type (`qemu-local`, `aws-ec2`, `azure-vm`, `gcp-compute`, `container`), stored in the Trellis database. You create, change, and remove instances with `trowel provider` while the server runs. Planting does not use them yet: it still goes through the provider configured by `orchard.nursery.provider`.

```bash
trowel provider add --type container --name local --config workspaceRoot=/srv/plots --config engineUrl= \
  --config machineTypeMapping.2.memoryMb=4096 --config machineTypeMapping.4.memoryMb=8192 --config machineTypeMapping.8.memoryMb=16384
trowel provider add --type aws-ec2 --name ec2-east --config-file aws.json --config machineTypeMapping.2=t3.small
trowel provider show local
trowel provider edit local --config workspaceRoot=/srv/plots2
trowel provider list
trowel provider rm local
```

Every field is explicit, so a config with a mapping is less typing as a `--config-file`. `aws.json` holds the whole config; the `--config` pairs are applied on top of it:

```json
{
  "region": "us-east-1",
  "amiId": "ami-0123456789abcdef0",
  "keyPairName": "orchard",
  "securityGroupId": "sg-0123456789abcdef0",
  "subnetId": "subnet-0123456789abcdef0",
  "machineTypeMapping": { "2": "t3.medium", "4": "t3.xlarge" },
  "ipMode": "AUTO",
  "sshKeyPath": null
}
```

An instance may be named by UUID or exact name. `list` is also `ls`; `remove` is also `delete` and `rm`.

- Every config field must be present, even when its value is null. The server's 400 names the offending key.
- Values are strings (`enableKvm=true`, `sshPortRangeStart=10022`); the server parses them per field type. JSON numbers, booleans, and arrays are rejected.
- `--config KEY=` with an empty value sends JSON null. Null is accepted only on non-primitive fields.
- A dotted key nests: `machineTypeMapping.2=t3.small` sets key `2` of the `machineTypeMapping` map.
- `--config-file` is the whole config; `--config` pairs override it key by key.
- `edit` starts from the stored config (or from `--config-file` if given) and changes only the keys you pass.
- The type cannot be changed after creation; names are unique (a clash is a 409).
- There is no admin gating yet: any authenticated cultivator can edit instances (issue #276).

### Config fields

#### qemu-local

| Field | Type | Notes |
|-------|------|-------|
| `qemuBinary` | path | |
| `qemuImgBinary` | path | |
| `baseImagePath` | path | |
| `vmStoragePath` | path | |
| `cloudInitTemplatePath` | path | |
| `sshPortRangeStart` | int | |
| `sshPortRangeEnd` | int | |
| `vncPortRangeStart` | int | |
| `machineTypeMapping` | map (int → {memoryMb, diskGb}) | Keys are CPU counts; consumed at cutover. |
| `enableKvm` | boolean | |
| `sshPublicKey` | string | |
| `serialOutput` | string | |
| `autoProvision` | boolean | |
| `sshKeyPath` | path | |

#### aws-ec2

| Field | Type | Notes |
|-------|------|-------|
| `region` | string | For example `us-east-1`. |
| `amiId` | string | Base VM image; vanilla Ubuntu LTS recommended, cloud-init does the rest. |
| `keyPairName` | string | EC2 key pair for SSH; must match `sshKeyPath`. |
| `securityGroupId` | string | Must allow SSH (port 22) and application ports. |
| `subnetId` | string | VPC subnet to launch instances into. |
| `machineTypeMapping` | map (int → string) | CPU core count to EC2 instance type; an unmapped count falls back to `t3.small`. |
| `ipMode` | enum (AUTO, PUBLIC, PRIVATE) | `AUTO` prefers the public IP, `PUBLIC` requires one, `PRIVATE` always uses the private IP. |
| `sshKeyPath` | path | Private key; the `.pub` beside it goes into cloud-init. Nullable: the provider then reports itself unavailable. |

#### azure-vm

| Field | Type | Notes |
|-------|------|-------|
| `subscriptionId` | string | |
| `resourceGroup` | string | Resource group for VM management. |
| `location` | string | Azure region, for example `eastus`. |
| `machineTypeMapping` | map (int → string) | CPU core count to VM size; an unmapped count falls back to `Standard_B2s`. |

#### gcp-compute

| Field | Type | Notes |
|-------|------|-------|
| `project` | string | GCP project ID. |
| `zone` | string | For example `us-central1-a`. |
| `machineTypeMapping` | map (int → string) | CPU core count to machine type; an unmapped count falls back to `e2-standard-2`. |
| `imageFamily` | string | For example `ubuntu-2204-lts`. |
| `imageProject` | string | Project hosting the image family, for example `ubuntu-os-cloud`. |

#### container

| Field | Type | Notes |
|-------|------|-------|
| `workspaceRoot` | path | Host directory under which each plot's workspace lives. |
| `engineUrl` | string | `unix://` or `tcp://` endpoint. Nullable: null (or blank) uses the environment's engine. |
| `machineTypeMapping` | map (int → {memoryMb}) | Keys are CPU counts; consumed at cutover. |

## Connecting to a Grove

Once a grove reaches FLOURISHING, connect via SSH:

```bash
trowel grove connect <grove-id>
```

You can also connect directly with VS Code Remote SSH using the SSH config from `trowel grove show`.

`IdentitiesOnly=yes` still offers identities configured in `~/.ssh/config` (such as a `Host *` `IdentityFile`) alongside the target's key.

## Clearing a Grove

When you're done with a workspace:

```bash
trowel grove clear <grove-id>
```

This stops containers, destroys the VM, and transitions the grove to CLEARED.

## Web UI (Canopy)

Orchard also provides a web interface called Canopy for managing groves from your browser. Canopy is a separate application — see the [orchard-ui repository](https://github.com/orchard-cde/orchard-ui) for setup and usage.
