# Using the Dev Server

This guide covers running Orchard locally on your machine to provision development environments using the local QEMU-based VM provider or the container provider.

For the themed naming glossary, see [README.md](../../README.md#themed-glossary).

## Quick Start (recommended)

The fastest way to run the full stack locally is the `trowel dev-server` command, which launches the core API and the Canopy UI together using an embedded H2 database (no PostgreSQL required):

```bash
trowel dev-server start        # core API on :17778, Canopy UI on :17777
trowel dev-server start --no-ui  # core API only on :17778
trowel dev-server start --provider container  # make the seeded container instance the default (applied only when given)
```

`trowel dev-server start` enforces sign-in. `trowel login` needs the running core, so run it after the start. `--provider` and the connect-key setup need that login, and the start has already tried both by then. Without a login the start prints `--provider needs a login: run trowel login, then trowel provider default <name>` and `connect needs a registered key: run trowel login, then trowel ssh-key add`. Run `trowel login`, then the command each hint names; the dev-server keeps running throughout.

It runs `~/.orchard/bin/orchard-server.jar`. Install it with `./gradlew install`, or build it with `./gradlew :trellis:bootJar` and copy `trellis/build/libs/trellis-<version>.jar` there.

Open <http://localhost:17777> for the UI. It signs in through the dev-server's fence unless you pass `--no-auth`. The CLI's default `server` (written by `trowel config init`) is `http://localhost:17778`, so it talks to this core automatically. See the [README](../../README.md#start-the-platform) for details.

The rest of this guide covers the **manual contributor workflow** — running Trellis from source — which is useful when developing the server itself.

## Prerequisites

| Requirement | Version | Purpose |
|-------------|---------|---------|
| Java | 25+, a Java 25 `java` on `PATH` | Backend (Trellis) and CLI (Trowel); `trowel dev-server` runs orchard-server, fence and the gateway with `java -jar` |
| Docker & Docker Compose | Latest | PostgreSQL and devcontainer runtime |
| Go | 1.26+ | Building Trellis, which compiles the acorn daemon and records its checksums |
| QEMU | Latest | VM engine for the `qemu-local` instance |
| docker or podman | Latest | Container engine for the `container` instance; groves run on it. It must be reachable (`docker info` or `podman info` succeeds) |
| devcontainer CLI | 0.93.0 | Used by the `container` instance to build and start each grove's devcontainer on that engine: `npm install -g @devcontainers/cli@0.93.0` |
| Node.js | 18+ | Web UI (Canopy) — optional |

## Starting the Backend

### 1. Start PostgreSQL

```bash
docker compose up -d postgres
```

This starts PostgreSQL on `localhost:5432` with database `orchard`, user `orchard`, password `orchard`.

### 2. Build the Project

```bash
./gradlew build -x test
```

### 3. Run Trellis (API Server)

```bash
./gradlew :trellis:bootRun
```

`bootRun` points Trellis at the acorn binaries it just built, unless `ORCHARD_ACORN_BINARY_DIR` is set. Running the jar with `java -jar` instead, set it yourself, [as for any source build](using-orchard.md#acorn-binaries).

Trellis starts on **port 8080**. It runs Flyway migrations on startup to create the database schema.

### Configuration

Datasource settings are in `trellis/src/main/resources/application.yml`:

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/orchard
    username: orchard
    password: orchard
```

Provider settings are not in `application.yml`. On first start Trellis seeds two [provider instances](using-orchard.md#providers) from platform defaults: `qemu-local` (the default) and `container`. Edit the QEMU instance with the server running:

```bash
trowel provider edit qemu-local qemu-local --base-image-path /var/lib/orchard/images/base.qcow2 \
    --vm-storage-path /var/lib/orchard/vms --enable-kvm
```

- `--base-image-path`: the base QCOW2 VM image
- `--vm-storage-path`: directory for VM disk images; it cannot change while the instance owns groves
- `--enable-kvm` / `--no-enable-kvm`: KVM hardware acceleration (Linux only)

`trowel dev-server start --provider qemu|container` only chooses which seeded instance is the default; it sets that through the API once core is healthy, with or without the gateway or auth. Without the flag the start leaves the default as it is.

On a fresh machine `/api/health/ready` reports the default provider unavailable (503) until the first QEMU plant has provisioned the base image, because environment initialisation runs at the first plant rather than at startup.

## Container Provider

The `container` instance (`trowel dev-server start --provider container` makes it the default; `trowel grove plant --provider container` selects it per grove) plants groves on the local machine instead of in a VM. Each plot is a bind-mounted workspace directory under the instance's `workspaceRoot` (default `~/.orchard/plots`) and the fruit is a devcontainer started by the host's `devcontainer` CLI on the docker or podman engine. Git and the container CLIs run on the host; commands into the grove run through `<runtime> exec`. The instance's `engineUrl` (`unix://…` or `tcp://…`) points the container provider and the gateway at a specific engine; by default they use the local environment's engine. Set both with `trowel provider edit container container --workspace-root … --engine-url …`.

The container provider runs repository-controlled commands and mounts with the trellis user's rights on the host: a repo's `initializeCommand` or devfile `preStart` runs in the host shell, and `devcontainer up` honours its `runArgs` and `mounts`. Use it single-tenant, with trusted repositories only. Container groves clone once at plant time, on the host, with no host git configuration, credential helpers or hooks. HTTPS URLs are the default; `ssh://` and `git@host:path` URLs also work and use the trellis host's SSH setup.

`trowel login` asks the Orchard server for its fence issuer (`GET /api/auth/config`). `--fence-server` or `FENCE_SERVER_URL` override it. `trowel login` trusts the issuer published by the configured Orchard server, so only point trowel at servers you trust.

`trowel grove connect <id>` goes through the gateway for every grove and authenticates with the target's provisioned key only (`IdentitiesOnly=yes`). `trowel ssh-key add` records that key. With the fence enabled, `dev-server start` (background or `-f`) registers a `dev-server` key once core and the gateway are healthy, when you have logged in; otherwise it prints `connect needs a registered key: run trowel login, then trowel ssh-key add`. It does nothing when the active target points at another server. `--no-auth` and `--no-gateway` disable connect. The gateway address comes from `orchard.gateway.ssh-host` and `orchard.gateway.ssh-port`; on any non-local deployment set `orchard.gateway.ssh-host` to the gateway's public host.

### Container grove SSH

Through the gateway, container groves support shell (with window resize), exec, sftp and `-L` port forwarding. A daemon in the grove, [acorn](using-orchard.md#ssh-into-container-groves-acorn), dials out to the gateway for this. Clear and replant container groves that were planted before acorn. `--no-auth` and `--no-gateway` neither install nor start it.

A released `orchard-server.jar` [downloads the daemon's binaries](using-orchard.md#acorn-binaries). One built from source cannot: `./gradlew install` puts them in `~/.orchard/bin/acorn/`, and `dev-server start` points a `-SNAPSHOT` server there unless `ORCHARD_ACORN_BINARY_DIR` is set. If you copy the server jar by hand, copy `acorn/build/agent/<version>/orchard-acorn-linux-*` to that directory too, and again after changing acorn.

When `dev-server start` runs the gateway it enables acorn, generates a secret for trellis to authenticate to fence with (new at each start, passed in the environment) and hands trellis the gateway's generated CA.

- **Port:** the gateway listens for acorn on `8443`. To change it, export `GATEWAY_ACORN_PORT` before `dev-server start` and `ORCHARD_GATEWAY_ACORN_URL=wss://host.docker.internal:<port>/acorn/v1/connect`.
- **Firewall:** the listener binds `0.0.0.0` so that containers can reach it, which also opens it to your network. Block the port from outside the host. `GATEWAY_ACORN_BIND_ADDRESS` narrows it; `127.0.0.1` does not work.
- **TLS:** dev-server always uses the generated CA, `~/.orchard/gateway-ca.pem`. Do not set `GATEWAY_ACORN_TLS_CERT` with it: trellis is still pointed at the generated CA, not at yours. For your own certificate, [run the components yourself](using-orchard.md#tls).

## Starting the Web UI (Optional)

The Canopy web UI is in a separate repository: [orchard-cde/orchard-ui](https://github.com/orchard-cde/orchard-ui). See that repository's README for setup instructions. By default, Canopy connects to Trellis at `http://localhost:8080`.

## Using the CLI

### Build the CLI

```bash
./gradlew :trowel:fatJar
```

### Configure for Local Server

```bash
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar config init
```

`trowel config init` defaults the server to `http://localhost:17778` (the `trowel dev-server` core port). When running Trellis manually via `bootRun` it listens on `8080`, so point the CLI at it explicitly:

```bash
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar config set --server http://localhost:8080
```

### Verify Connectivity

```bash
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar status
```

### Plant a Grove

```bash
java -jar trowel/build/libs/trowel-0.1.0-SNAPSHOT-all.jar grove plant https://github.com/user/repo
```

This provisions a VM on the default provider instance (`qemu-local` when seeded), clones the repository, and starts the devcontainer. See [Using Orchard](using-orchard.md) for the full CLI reference.

## SSH Key Setup

Orchard uses an ED25519 SSH key pair for VM access. If you don't already have one:

```bash
ssh-keygen -t ed25519 -f ~/.ssh/orchard_ed25519 -N ""
```

The key path is the `sshKeyPath` field of the `qemu-local` instance; to inject a specific public key instead, run `trowel provider edit qemu-local qemu-local --ssh-public-key "<key>"`.

## Troubleshooting

| Symptom | Cause | Fix |
|---------|-------|-----|
| Container grove BLIGHTED at plant | No reachable engine or wrong devcontainer CLI version | Check `docker info`/`podman info` and `devcontainer --version` prints `0.93.0` |
| `acorn is not connected` over SSH | The grove's daemon cannot reach the gateway, or has not yet | Retry after a minute; then check `~/.orchard-acorn/daemon.log` in the grove, that the gateway log shows the acorn listener, and the host firewall |
| Container grove BLIGHTED with `acorn binary ... is unavailable` | Trellis could not download acorn, or `ORCHARD_ACORN_BINARY_DIR` lacks it | See [acorn binaries](using-orchard.md#acorn-binaries) |
| VM stuck in SPROUTING | QEMU not installed or base image missing | Verify `qemu-system-x86_64` is on PATH and base image exists |
| Connection refused on :8080 | Trellis not running | Run `./gradlew :trellis:bootRun` |
| PostgreSQL connection error | Database not started | Run `docker compose up -d postgres` |
| KVM permission denied | User not in kvm group (Linux) | `sudo usermod -aG kvm $USER` or run `trowel provider edit qemu-local qemu-local --no-enable-kvm` |
