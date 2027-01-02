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

This creates `~/.orchard/config.toml` with a single target. Set your server URL on the active target:

```toml
active = "local"

[targets.local]
server = "https://your-orchard-instance.example.com"
```

The TOML format supports multiple named targets (e.g. `local`, `production`); switch between them with `trowel config target set <name>` or per-command with `--target`. A legacy `~/.orchard/config.properties` file is migrated automatically on first `trowel config init`.

Configuration can also be set via:
- CLI flags: `--server`, `--target`
- Environment variables: `ORCHARD_SERVER_URL`, `ORCHARD_TARGET`

## Checking Server Status

Verify connectivity to your Orchard instance:

```bash
trowel status
```

## Planting a Grove

A grove is a workspace — a devcontainer provisioned from a Git repository, on a VM, on the server's container engine, or in a Kubernetes pod.

```bash
trowel grove plant https://github.com/user/repo
trowel grove plant https://github.com/user/repo --provider container
```

`-p, --provider <name|id>` picks the [provider instance](#providers) by name or UUID; without it the grove uses the default instance. Planting is refused with 409 when no instance is the default and 404 when the named instance does not exist.

Provisioning is asynchronous. The command returns immediately with a grove ID. The grove transitions through states: PREPARING → PLANTING → GROWING → FLOURISHING.

## Listing Groves

```bash
trowel grove list
```

## Viewing Grove Details

```bash
trowel grove show <grove-id>
```

This shows the grove's state, its provider (`Provider: <name> (<vm|container>)`), plot info, fruit (container) status, and SSH connection details. A VM plot shows its host and SSH port. A container plot shows as `container` with its runtime, and a pod plot as `container` with none; neither has SSH details of its own. For a routable grove of any of the three kinds, `ssh-config` returns an SSH config block that points at Orchard's SSH gateway. Through the gateway a container grove supports shell (with window resize), exec, sftp and `-L` port forwarding, served by [acorn](#ssh-into-container-groves-acorn); `-R` forwarding is not available. A [Kubernetes](#kubernetes-groves) grove supports shell and exec sessions; sftp and port forwarding are not available. A client that stops reading, such as one behind a pager, pauses its session: the gateway waits `GATEWAY_WAIT_FOR_SPACE_TIMEOUT` (default `365d`) for it, while the channel stays open, before the write fails and output is lost.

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

A provider instance is a named, runtime-managed configuration of one provider type (`qemu-local`, `aws-ec2`, `azure-vm`, `gcp-compute`, `container`, `kubernetes`), stored in the Trellis database. Instances are the only way a provider is configured. You create, change, and remove them with `trowel provider` while the server runs.

On first start with no instances, the server seeds two from platform defaults: `qemu-local` (type `qemu-local`, the default) and `container` (type `container`). The default is the instance `trowel grove plant` uses without `--provider`; exactly one instance is the default at a time. QEMU environment initialisation (binary check, base-image download, key generation) runs at the first plant on a QEMU instance.

`add` and `edit` take the provider type as a subcommand, then one option per config field, kebab-cased (`sshPortRangeStart` is `--ssh-port-range-start`):

```bash
trowel provider add container --name local --workspace-root /srv/plots
trowel provider add aws-ec2 --name ec2-east --region us-east-1 --ami-id ami-0123456789abcdef0 \
    --key-pair-name orchard --security-group-id sg-0123456789abcdef0 --subnet-id subnet-0123456789abcdef0 \
    --ip-mode AUTO --ssh-key-path ~/.orchard/keys/orchard \
    --machine-type cpu-count=2,type=t3.small --machine-type cpu-count=4,type=t3.medium
trowel provider add kubernetes --name cluster --namespace orchard-groves
trowel provider add qemu-local --name lab --qemu-binary /usr/bin/qemu-system-x86_64 ... \
    --machine-type cpu-count=2,memory-mb=4096,disk-gb=50
trowel provider show local
trowel provider edit aws-ec2 ec2-east --region eu-west-1
trowel provider edit container local --clear-engine-url
trowel provider list
trowel provider default ec2-east
trowel provider rm local
```

An instance may be named by UUID or exact name. `list` is also `ls`, and marks the default with `* `; `show` prints `default: true|false`. `remove` is also `delete` and `rm`.

- `add` requires an option for every field below except `machineTypeMapping` and the nullable fields (`sshKeyPath`, `engineUrl`, `workspaceRoot`, `builderImage`, `buildkitImage`, `pauseImage`, `storageClass`, `kubeconfig`, `readyTimeoutSeconds`, `setupTimeoutSeconds`, `buildTimeoutSeconds`, `deleteTimeoutSeconds`, `closeDrainTimeoutSeconds`, `apiRetries`, `apiRetryDelayMillis`, `apiRetryTimeoutSeconds`); omitting one of those sends null. A null `machineTypeMapping` uses the type's defaults. A missing option is named on stderr and nothing is sent.
- Booleans are `--enable-kvm`/`--no-enable-kvm` and `--auto-provision`/`--no-auto-provision`; `add qemu-local` needs one form of each. `--ip-mode` takes `AUTO`, `PUBLIC`, or `PRIVATE`.
- `--machine-type` is repeatable, one CPU count per occurrence, as comma-separated `key=value` parts: `cpu-count=<int>,type=<name>` for `aws-ec2`, `azure-vm`, and `gcp-compute`; `cpu-count=<int>,memory-mb=<int>,disk-gb=<int>` for `qemu-local`; `cpu-count=<int>,memory-mb=<int>` for `container`. Integers must be positive; spaces around parts are ignored. A missing, unknown, duplicate, or non-positive part, an empty entry, or a CPU count given twice exits 2 and changes nothing.
- `edit <type> <id-or-name>` starts from the stored config and changes only the options you pass; `--name` renames. `--machine-type` on `edit` replaces the whole mapping. `--clear-ssh-key-path`, `--clear-engine-url`, `--clear-builder-image`, `--clear-buildkit-image`, `--clear-pause-image`, `--clear-storage-class`, `--clear-kubeconfig`, `--clear-ready-timeout-seconds`, `--clear-setup-timeout-seconds`, `--clear-build-timeout-seconds`, `--clear-delete-timeout-seconds`, `--clear-close-drain-timeout-seconds`, `--clear-api-retries`, `--clear-api-retry-delay-millis` and `--clear-api-retry-timeout-seconds` set those fields to null; `--clear-machine-types` sets `machineTypeMapping` to null (the defaults). A clear flag together with its value option exits 2.
- `default <name|id>` makes an instance the default. `rm` is refused (409) for the default instance and for an instance that owns a grove that is not `CLEARED`.
- Editing an instance is allowed while it owns groves. The provider is rebuilt and the instance's `FLOURISHING` and `DORMANT` groves are re-inspected; edits apply to the next operation on each grove. Fields that relocate existing state cannot change while the instance owns groves that are not `CLEARED` (409 otherwise): a QEMU instance's `vmStoragePath`, a container instance's `engineUrl`, an EC2 instance's `region`, a Kubernetes instance's `namespace` and `kubeconfig`. Two concurrent edits of one instance are serialized by the row lock: the second waits, then applies on top of the first. A write that loses a version race anyway gets 409 "modified concurrently".
- The type cannot be changed after creation: `edit` with a different type subcommand is refused. Names are unique (a clash is a 409).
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
| `machineTypeMapping` | map (int → {memoryMb, diskGb}) | Keyed by CPU count; `--machine-type cpu-count=N,memory-mb=N,disk-gb=N`. An unmapped count uses the 2-CPU shape; null uses the defaults. |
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
| `machineTypeMapping` | map (int → string) | Keyed by CPU count; `--machine-type cpu-count=N,type=T` names the EC2 instance type. An unmapped count falls back to `t3.small`; null uses the defaults. |
| `ipMode` | enum (AUTO, PUBLIC, PRIVATE) | `AUTO` prefers the public IP, `PUBLIC` requires one, `PRIVATE` always uses the private IP. |
| `sshKeyPath` | path | Private key; the `.pub` beside it goes into cloud-init. Nullable: the provider then reports itself unavailable. |

#### azure-vm

| Field | Type | Notes |
|-------|------|-------|
| `subscriptionId` | string | |
| `resourceGroup` | string | Resource group for VM management. |
| `location` | string | Azure region, for example `eastus`. |
| `machineTypeMapping` | map (int → string) | Keyed by CPU count; `--machine-type cpu-count=N,type=T` names the VM size. An unmapped count falls back to `Standard_B2s`; null uses the defaults. |

#### gcp-compute

| Field | Type | Notes |
|-------|------|-------|
| `project` | string | GCP project ID. |
| `zone` | string | For example `us-central1-a`. |
| `machineTypeMapping` | map (int → string) | Keyed by CPU count; `--machine-type cpu-count=N,type=T` names the machine type. An unmapped count falls back to `e2-standard-2`; null uses the defaults. |
| `imageFamily` | string | For example `ubuntu-2204-lts`. |
| `imageProject` | string | Project hosting the image family, for example `ubuntu-os-cloud`. |

#### container

| Field | Type | Notes |
|-------|------|-------|
| `workspaceRoot` | path | Host directory under which each plot's workspace lives. Nullable: null uses `~/.orchard/plots` on the server. |
| `engineUrl` | string | `unix://` or `tcp://` endpoint. Nullable: null (or blank) uses the environment's engine. |
| `machineTypeMapping` | map (int → {memoryMb}) | Keyed by CPU count; `--machine-type cpu-count=N,memory-mb=N`. An unmapped count uses the 2-CPU shape; null uses the defaults. |


While `orchard.acorn.enabled` is true, docker fruit containers are created with `host.docker.internal:host-gateway`, which Linux docker does not provide by itself; podman does, so nothing is added there. An image or Dockerfile devcontainer gets it through `runArgs`, a compose devcontainer through an added compose file setting `extra_hosts` on its service (or on the service whose network that one shares), both passed with `--override-config` from a temporary directory. A devcontainer or compose service that joins another container's network (for a service, one outside the project) gets no alias. If the alias is needed and cannot be added for any other reason (no readable devcontainer.json, a config that cannot be parsed or merged, an override that cannot be written, or `devcontainer up` rejecting it), the grove is `BLIGHTED`. The acorn daemon logs to `~/.orchard-acorn/daemon.log` in the grove.

#### kubernetes

| Field | Type | Notes |
|-------|------|-------|
| `namespace` | string | Namespace for grove pods, plant pods and volumes. |
| `builderImage` | string | Image the plant pod starts from. Nullable: null (or blank) uses `ubuntu:latest`. It must be an Ubuntu image with Node 22.12 or later in its apt mirror. |
| `buildkitImage` | string | The plant pod's BuildKit, a rootless image. Nullable: null (or blank) uses `moby/buildkit:rootless`. |
| `pauseImage` | string | The grove pod's image, which the volume's filesystem covers. Nullable: null (or blank) uses `registry.k8s.io/pause:3.10.1`; that image's `latest` tag is an old, single-architecture one. |
| `storageClass` | string | StorageClass of each grove's volume. Nullable: null (or blank) uses the cluster default. |
| `kubeconfig` | path | A file on the server. Nullable: null uses the in-cluster ServiceAccount, then the environment's kubeconfig. |
| `readyTimeoutSeconds` | int | How long each pod has to become Ready. Nullable: null uses `300`. |
| `setupTimeoutSeconds` | int | Limit on installing a plant pod's tools, and on reading a compose project. Nullable: null uses `900`. |
| `buildTimeoutSeconds` | int | Limit on each build, unpack or lifecycle command, and how long a plant pod may live. Nullable: null uses `3600`. |
| `deleteTimeoutSeconds` | int | How long a deleted pod or volume claim has to be gone. Nullable: null uses `120`. |
| `closeDrainTimeoutSeconds` | int | How long work in flight keeps a replaced or removed instance's connections to the cluster. Nullable: null uses `600`. |
| `apiRetries` | int | How many times an API call that may safely be made again is repeated. `0` turns repeats off. Nullable: null uses `5`. |
| `apiRetryDelayMillis` | int | The wait before the first repeat, doubled for each later one. A longer `Retry-After` from the server wins. Nullable: null uses `100`. |
| `apiRetryTimeoutSeconds` | int | No repeat's wait starts that would take a call past this. Nullable: null uses `8`. |

A timeout or delay is a positive whole number.

**Image tags.** `ubuntu:latest` and `moby/buildkit:rootless` move, so a new upstream release can change how groves are built without any change to Orchard or the instance. No pull policy is set, so Kubernetes' default applies: a `latest` (or untagged) image is checked with its registry each time a pod starts, and any other tag is pulled only by a node that does not already have it. Nodes can therefore run different `moby/buildkit:rootless` builds, each the one it first pulled. Set the image fields to a version or a digest to hold them still. A grove keeps the `pauseImage` it was planted with across stop and start.

The environment's kubeconfig is the first file listed in `KUBECONFIG` that exists (the files are not merged), else `~/.kube/config`. A proxy to the API server is taken from the kubeconfig's `proxy-url`. With the environment's kubeconfig, `HTTPS_PROXY`, `HTTP_PROXY`, `ALL_PROXY` and `NO_PROXY` (upper case) are read too. A loopback API server is never proxied; otherwise the JVM's `-Dhttps.proxyHost` and `-Dhttps.proxyPort` apply.

## SSH into container groves (acorn)

A container grove runs no SSH server. Trellis installs `orchard-acorn`, a small daemon, in the grove after every plant and start. Acorn dials out to a TLS listener on the gateway, and the gateway carries each SSH session over that connection. The grove publishes no port. Planting does not wait for the first connection, so SSH in the first moments of a grove, or just after a gateway restart, can fail with `acorn is not connected`; acorn retries, at most about a minute apart.

**Acorn health.** A grove stays `FLOURISHING` while its container runs, whether or not acorn is connected. For a flourishing container grove with acorn enabled, the grove API (`GET /api/groves/{id}`) adds `acorn`: `{"connected": true|false, "since": <timestamp>}`; elsewhere it is null. The gateway reports each change to trellis and repeats live connections every 30 seconds; trellis counts a connection it has not heard of for 90 seconds as gone. `since` is null when nothing has been reported since trellis started.

**Limits.** The gateway drops a connection that sends no `HELLO_OK` within 10 seconds, allows 64 unauthenticated connections (16 per source address, which groves behind one NAT or proxy share), 4 connections per grove and 256 open streams (sessions and forwards) per grove.

**Paths.** Exec and shell start in the workspace folder; relative `sftp` and `scp` paths resolve against the remote user's home.

**Upgrading.** Acorn is now always on: clear container groves planted before that and plant them again (on docker, the host alias acorn dials is added only when the container is created). Setting `ORCHARD_ACORN_ENABLED=false` removes shell and exec for container groves.

Acorn needs the fence auth server, the gateway, and a linux/amd64 or linux/arm64 image. Its log in the grove is `~/.orchard-acorn/daemon.log`.

### Enabling it

Acorn is on by default, and a container grove fails to plant if trellis cannot reach fence with acorn's client secret. Without fence and the gateway, set `ORCHARD_ACORN_ENABLED=false`. The `devserver` profile leaves it off; `trowel dev-server start` turns it on when it runs the gateway and [does the rest for you](using-dev-server.md#container-grove-ssh). When running the components yourself:

| Component | Setting (environment variable) | Value |
|-----------|--------------------------------|-------|
| fence | `FENCE_TRELLIS_CLIENT_SECRET` | A secret you generate. `FENCE_TRELLIS_CLIENT_ID` defaults to `orchard-trellis`. |
| fence | `FENCE_AGENT_SECRETS_PATH` | File holding the hashes of the per-grove secrets; default `~/.orchard/acorn-secrets`. Run a single fence instance. |
| trellis | `ORCHARD_ACORN_ENABLED` | Nothing to set: default `true`. `false` leaves container groves without shell or exec. |
| trellis | `ORCHARD_ACORN_FENCE_CLIENT_SECRET` | The same secret as fence's. `ORCHARD_ACORN_FENCE_CLIENT_ID` defaults to `orchard-trellis`. |
| trellis | `ORCHARD_GATEWAY_ACORN_URL` | Where every grove reaches the gateway; default `wss://host.docker.internal:8443/acorn/v1/connect`. |
| trellis | `ORCHARD_ACORN_FENCE_BASE_URL` | Fence's URL; default `http://localhost:7779`. |
| trellis | `ORCHARD_ACORN_BINARY_DIR` | Blank for a release. A directory holding the binaries, [read instead of downloading](#acorn-binaries). |
| trellis | `ORCHARD_ACORN_DOWNLOAD_BASE_URL` | Where trellis downloads the binaries from; default `https://github.com/orchard-cde/orchard/releases/download`. |
| trellis | `ORCHARD_ACORN_CA_FILE` | Extra CA for acorn to trust, delivered into each grove; readable by trellis. Blank: acorn trusts the image's root certificates, or the public roots it carries when the image has none. |
| gateway | `GATEWAY_ACORN_PORT` | Listener port; default `8443`. |
| gateway | `GATEWAY_ACORN_BIND_ADDRESS` | Default `0.0.0.0`. |
| gateway | `GATEWAY_ACORN_TLS_CERT`, `GATEWAY_ACORN_TLS_KEY` | Your PEM certificate chain and PKCS8 key; set both or neither. |
| gateway | `GATEWAY_ACORN_CA_PATH` | Where the generated CA is kept when you give no certificate; default `~/.orchard/gateway-ca.pem`. |
| gateway | `GATEWAY_ACORN_MAX_QUEUED_CONTROL_BYTES` | Bytes of non-data frames queued on one acorn connection before it is dropped (`orchard.gateway.acorn-max-queued-control-bytes`); default `4194304`, at least `65536`. |

### Acorn binaries

Neither the trellis jar nor its image contains the daemon. A released trellis downloads `orchard-acorn-linux-amd64` and `orchard-acorn-linux-arm64` from the release of its own version, as `<base>/v<version>/<name>`, when it starts. It accepts only a file whose SHA-256 matches the one built into it, and keeps it under `~/.orchard/acorn/<version>/`, where it is checked again before use. If that directory cannot be written, as in a container with no writable home, the download is held in memory and repeated after a restart. A failed download does not stop trellis: it is tried again when a grove needs that binary, and if it still fails the grove is blighted with the reason.

- **Mirror:** set `ORCHARD_ACORN_DOWNLOAD_BASE_URL` to a server with the same `v<version>/<name>` layout. The checksum still applies.
- **Air-gapped:** put both files from the release in a directory trellis can read (mount it into the container) and set `ORCHARD_ACORN_BINARY_DIR` to it. **Files from this directory are not checksum-checked**; they run in users' groves and hold each grove's secret, so check them against the release's `checksums-sha256.txt` and keep the directory writable only by you.
- **Built from source:** there is no release to download. `./gradlew :acorn:buildAgent` writes the files to `acorn/build/agent/<version>/`; set `ORCHARD_ACORN_BINARY_DIR` to that directory. `./gradlew :trellis:bootRun` sets it for you, and so does `trowel dev-server start` [after `./gradlew install`](using-dev-server.md#container-grove-ssh).

### Port and firewall

Containers reach the gateway through the engine's host alias, by default `wss://host.docker.internal:8443/acorn/v1/connect`. The alias leads to the host from a container network, not over loopback, so a listener bound to `127.0.0.1` is unreachable.

With the default bind address the port is open on every interface of the gateway host. Allow it from your container networks and block it from everywhere else with the host firewall. The listener answers only `/acorn/v1/connect`, and a connection needs the grove's id and secret.

Every grove dials the one address in trellis's `orchard.gateway.acorn-url` (`ORCHARD_GATEWAY_ACORN_URL`). It must be a `wss://` URL that every grove can reach, including groves on a remote engine. Change it when you change the port:

```bash
export ORCHARD_GATEWAY_ACORN_URL=wss://host.docker.internal:9443/acorn/v1/connect
```

A grove reads it when it next starts.

### TLS

Connections are always `wss`; there is no plaintext mode. There are two options:

- **Generated CA (default).** The gateway writes a CA to `GATEWAY_ACORN_CA_PATH` (its key beside it, `gateway-ca-key.pem`) and issues a certificate from it at each start, for `localhost`, `host.docker.internal` and `host.containers.internal` only. Point `ORCHARD_ACORN_CA_FILE` at that CA, copying the file if trellis runs on another host. If the listener cannot start (port taken, say), the gateway logs an error and serves VM and pod groves without it.
- **Your own certificate.** Set `GATEWAY_ACORN_TLS_CERT` and `GATEWAY_ACORN_TLS_KEY`. The certificate must cover the host name in `orchard.gateway.acorn-url`; an engine on another host needs this option. With a private CA, set `ORCHARD_ACORN_CA_FILE` to it; with a public one, leave it blank. Here a listener that cannot start stops the gateway.

A proxy in front of the listener must pass the WebSocket upgrade and connect to the gateway over TLS. Acorn must then trust the proxy's certificate.

## Kubernetes groves

A `kubernetes` instance plants each grove as one pod that is the dev container itself, with one `ReadWriteOnce` PersistentVolumeClaim holding its filesystem. There is no Docker in the pod and no registry to set up.

A plant runs one plant pod in the grove namespace: the devcontainer CLI builds the image with a rootless BuildKit beside it, then unpacks the image and the workspace onto the volume. It is deleted before the grove pod starts.

**Security.** No pod is privileged and none mounts a ServiceAccount token. The grove pod starts as root, under the runtime's default seccomp profile; commands switch to the devcontainer's user. The plant pod's builder container is root with the runtime's default capabilities and the grove's volume. Its BuildKit container runs as UID 1000 with seccomp and AppArmor unconfined, and a repository's `Dockerfile` can inspect and kill processes in that container.

The cluster needs:

- the grove admission policy `orchard-grove-baseline`, a ValidatingAdmissionPolicy and its binding which a cluster admin installs once (Kubernetes 1.30 or later). It ships with the Orchard Helm chart as `files/grove-admission-policy.yaml`. Installing the chart with `groves.enabled=true` applies it; otherwise apply that file yourself;
- a grove namespace labelled `orchard.org/groves=true`, so that the policy applies, and at Pod Security `privileged`, because the plant pod's BuildKit must be unconfined:

  ```bash
  # only if the chart did not install the policy
  kubectl apply -f <chart directory>/files/grove-admission-policy.yaml
  kubectl label namespace orchard-groves orchard.org/groves=true pod-security.kubernetes.io/enforce=privileged
  ```

  Install the policy first. It holds every pod of the namespace (containers, init and ephemeral) to the Pod Security `baseline` rules, with one exception: unconfined seccomp and AppArmor for the container named `buildkitd`, running as UID 1000, in a pod labelled `orchard.org/role=plant`. Before each plant the server asks, as a server-side dry run, to create a privileged pod there, and plants nothing unless that is rejected;
- permission for the server's identity, in that namespace, to create, get, list and delete `pods`, to `get` and `create` `pods/exec`, to create, get, update and delete `persistentvolumeclaims` and to list `events` (used to explain why a pod did not start). It needs no cluster-scoped permission;
- with the Orchard Helm chart and `groves.enabled=true`, that permission comes from RoleBindings to the chart's ClusterRoles in the namespace: the chart makes them for the namespaces listed in `groves.namespaces`, or bind them by hand (the chart's post-install notes give the commands). The namespace is set on the provider instance; a refused call names it;
- an API server that serves the `v5.channel.k8s.io` exec protocol;
- a StorageClass, named by `storageClass` or marked as the cluster default, whose volumes allow `chown` as root and program execution;
- nodes that allow unprivileged user namespaces. Ubuntu 23.10 and later restricts them through AppArmor: if `sysctl kernel.apparmor_restrict_unprivileged_userns` prints `1`, set it to `0`. BuildKit also needs user IDs up to 165535 on the node, which a node that itself runs in a small user namespace does not have;
- network access from plant pods to an apt mirror, an npm registry and the image registries the devcontainer uses.

Orchard does not create NetworkPolicies. A plant pod runs a repository's code in the grove namespace and accepts no connections; keeping it from the rest of the cluster is the operator's to add.

### Planting

- The grove size sets the volume's disk size and the CPU and memory of the grove pod (request and limit). The plant pod requests slightly more (the grove's size for BuildKit, plus 100m and 256Mi for the builder), so that the volume is bound to a node the grove fits on, and each of its containers is limited to the grove's size.
- The volume holds a full copy of the image; layers are not shared between groves.
- The plant pod also uses its node's own disk, up to limits set from the grove's disk size (table below). It requests no `ephemeral-storage`, so the limits do not affect scheduling. Kubernetes evicts a pod that passes a limit; the plant then fails, and the Trellis log names the limit if the eviction is already recorded on the pod. A node whose kubelet has `localStorageCapacityIsolation` off, as it must on a ZFS or btrfs root, enforces none of them. The grove pod has no such limit.
- Each pod has `readyTimeoutSeconds` (5 minutes by default) to become Ready. The plant pod lives for at most `buildTimeoutSeconds` (an hour by default), which covers installing its tools, the clone, `initializeCommand` (or a devfile's `preStart`), the build and the unpacking.
- A failed plant deletes its pods, the grove pod included, and keeps the volume until the grove is cleared.
- `onCreateCommand`, `updateContentCommand`, `postCreateCommand` and `postStartCommand` all run before the grove is ready, and a failing one fails the plant. `postAttachCommand` is not run.
- A process a lifecycle command leaves in the background keeps running until the grove stops. Its output goes to the command's log in the grove, `/.orchard/<hook>.log` (for example `post-start.log`).
- `userEnvProbe` is not performed: variables set only in shell profiles are absent from lifecycle commands and Bees.
- If a plant fails, look in the Trellis log for the cause. A failed clone also sets the grove's `failureReason` code.

Limits on the node's disk, where `D` is the grove's disk size in GiB:

| Volume or container of the plant pod | Limit (GiB) | Holds |
|--------------------------------------|-------------|-------|
| BuildKit state (`emptyDir` and container) | 3 × D | layers and build cache |
| `/out` (`emptyDir`) | 2 × D | the exported image and the workspace archive |
| builder container | 3 × D + 5 | its tools and the clone; the pod's limit, both containers together (6 × D + 5), also covers the `emptyDir`s |

### What a pod grove leaves out

A devcontainer, or one of its features, may ask for something a pod grove does not give. The plant goes on without it, and the Trellis log has a warning naming it and the feature that asked. Nothing below is ever added to a pod:

- `privileged`, `capAdd` and `securityOpt`;
- bind mounts and other mount types; volume and tmpfs mounts work, and `workspaceMount` is not used (the workspace is mounted at `workspaceFolder`);
- `runArgs` other than `--env` and `--shm-size`;
- `build.options` that ask for more than the plant pod gives: `--allow`, `--security-opt`, `--cap-add`, `--device`, `--privileged` and `--network` other than `default` or `none`. A Dockerfile step that needs such a permission still fails the build;
- variables in `containerEnv`, `remoteEnv` or `--env` whose names a shell cannot hold.

A user given as a number (an image's `USER 1001`, or `containerUser` or `remoteUser`) needs no `/etc/passwd` entry. As under docker it runs in group 0 unless a group is named, with `/` as its home; the grove's filesystem gets an entry for it, `orchard-<uid>`.

A feature's `entrypoint` runs when the grove pod starts, in its own subshell; one that fails for lack of privileges leaves the grove running. So a `docker-in-docker` grove starts, without a working Docker daemon.

### Compose devcontainers

No compose service is run. The grove is the one `service` devcontainer.json names, built from its `image` or `build` (`context`, `dockerfile`, `dockerfile_inline`, `target`, `args`) with the devcontainer's features and settings. `docker compose config` in the plant pod resolves the project (`include`, `extends`, overrides, profiles, interpolation from the project's `.env`), with an environment holding only `PATH` and `HOME`. Every service's `env_file` and `depends_on` are left out, so a missing file or service there does not matter.

The other services, and everything else about the chosen one (`volumes`, `environment`, `command`, `ports` and so on), are ignored, with one warning in the Trellis log. The workspace is at `workspaceFolder`, or `/workspaces/<plot id>` when that is unset.

A build whose context is not a directory in the workspace (a URL, for one), or whose Dockerfile is outside it, is not built: the service's `image` is used. Links in those two paths are not checked. The grove is built from `mcr.microsoft.com/devcontainers/base:ubuntu`, with none of devcontainer.json's settings, when compose rejects the project, its output exceeds 1 MiB, or the service has nothing left to build; the Trellis log says which.

### Devfile seeds

A devfile grove behaves as it does on a container grove: the container component's image, the workspace at `/projects`, its `env`, the image's entrypoint, `events.preStart` before the build (in the plant pod, in the workspace) and `events.postStart` in the grove after every start. The pod has the grove size's CPU and memory; `memoryLimit` and `cpuLimit` are not applied.

### Stop, start and clear

| Action | Pod | Volume |
|--------|-----|--------|
| `grove stop` | deleted | kept |
| `grove start` | new pod on the same volume | reused |
| `grove clear` | deleted | claim deleted |

The volume holds the image's top-level directories, so installed packages and changes under them survive a stop. Lost on stop: files written directly in `/`, anything under a top-level directory created after planting, `/proc`, `/sys`, `/dev` and tmpfs mounts. `/etc/hosts`, `/etc/hostname` and `/etc/resolv.conf` come from the kubelet, not the volume, so edits to them do not persist either. Start runs `postStartCommand` again, does not rebuild, and fails if the claim no longer exists. To rebuild, clear the grove and plant again.

### When a grove pod dies

A grove pod is not restarted if it dies: it is evicted, its node reboots or is drained, or an out-of-memory kill takes its first process. Orchard checks running groves only when the server starts and when their provider instance is edited, so until then the grove still shows `FLOURISHING`.

Stop the grove, then start it: `trowel grove stop <id>`, then `trowel grove start <id>`. Stop removes what is left of the pod, and start creates a new one on the same volume, with what [a stop loses](#stop-start-and-clear) gone. A grove that a check has already marked `BLIGHTED` only needs `grove start`.

While the node itself is unreachable, the pod cannot be confirmed gone: stop fails after two minutes and leaves the grove `BLIGHTED`. Stop again once the node is back or the pod has been force-deleted. A volume of a node-local StorageClass is usable only on its node.

### SSH into a Kubernetes grove

The gateway runs commands in the grove's pod over the Kubernetes exec API, as the devcontainer's user in the workspace folder, with a PTY that follows the window size when the client asks for one. It does not use the provider instance's `kubeconfig`: it has its own configuration, the in-cluster ServiceAccount or else its environment's kubeconfig. It therefore serves one cluster, and SSH reaches only groves in that cluster. It repeats a throttled exec as set by `orchard.gateway.kubernetes.api-retries`, `api-retry-delay` and `api-retry-timeout` (environment `GATEWAY_KUBERNETES_API_RETRIES`, `GATEWAY_KUBERNETES_API_RETRY_DELAY` and `GATEWAY_KUBERNETES_API_RETRY_TIMEOUT`; defaults `5`, `100ms`, `8s`). The route trellis sends the gateway changed format after 0.8.0, so upgrade the two together. Its identity needs `get` and `create` on `pods/exec` in the grove namespace.

Limits:

- No sftp and no port forwarding.
- A command passed as `ssh <grove> '...'` is part of the exec request's URL, so it appears in the Kubernetes API server's audit log. Do not put secrets in it.
- Disconnecting drops the exec connection but does not kill processes: one that does not notice keeps running in the grove.
- Without a PTY, the session ends as soon as the command does, and input the command did not read is dropped. Output that a process left in the background writes after that is not delivered: in `ssh <grove> '(sleep 5; echo late) & echo now'`, only `now` arrives. To keep that output, redirect it to a file in the grove, or `wait` for the process.

## Connecting to a Grove

Once a grove reaches FLOURISHING, connect via SSH:

```bash
trowel grove connect <grove-id>
```

For a VM grove you can also connect directly with VS Code Remote SSH (container and Kubernetes groves do not support it), using the SSH config from `trowel grove show`.

`IdentitiesOnly=yes` still offers identities configured in `~/.ssh/config` (such as a `Host *` `IdentityFile`) alongside the target's key.

## Clearing a Grove

When you're done with a workspace:

```bash
trowel grove clear <grove-id>
```

This stops containers, destroys the VM, and transitions the grove to CLEARED.

## Web UI (Canopy)

Orchard also provides a web interface called Canopy for managing groves from your browser. Canopy is a separate application — see the [orchard-ui repository](https://github.com/orchard-cde/orchard-ui) for setup and usage.
