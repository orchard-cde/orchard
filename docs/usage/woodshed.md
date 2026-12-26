# Woodshed

Woodshed is a pull-through OCI image cache for QEMU groves. A new VM starts with an empty image store; with Woodshed, a layer that one grove has pulled is served to the next from local disk. It is a separate Spring Boot app, and groves do not depend on it unless the server or a QEMU provider instance is pointed at it.

## Limits

- **Pulls only, anonymous, no authentication.** `GET` and `HEAD` are served; other methods on `/v2/` get 405. Woodshed asks for no credentials and uses none upstream, so private images are not available through it. Anyone who can reach the port can pull through it and read its health, info and metrics endpoints.
- **No eviction: disk grows without limit.** Woodshed does not start storing a new blob, and only passes it through, when less than 1 GiB is free, or when the blob's declared size would leave less than that. The floor is best effort: space is not reserved, a blob of unknown length counts as 0 bytes, and manifests and tags are still written. To reclaim space, stop it and delete the storage directory.
- **Wrong bytes from upstream fail that pull.** On a miss the blob streams to the client while it is being verified, so a mismatch is found only after most of it has been sent: Woodshed cuts the response, stores nothing, and that first pull fails. A retry succeeds. A stored blob is checked before any of it is served; a damaged one is discarded and fetched again.
- **The real registry must still be reachable.** Docker sends some requests (referrers) straight to it even when the mirror is healthy, and `devcontainer up` queries registries directly. Woodshed therefore does not carry groves through an upstream outage, and does not solve Docker Hub rate limits.
- **Devcontainer features are not cached.** `@devcontainers/cli` downloads them itself, not through Docker.
- **The VM's health check runs once, at first boot.** It is not repeated on stop and start. A stopped Woodshed refuses the connection and Docker falls back to the real registry, but Docker does not give up on a mirror that accepts a request and never answers: a Woodshed that wedges during a pull fails the grove at the `devcontainer up` timeout.
- **An unreachable Woodshed on another host slows pulls.** If packets to it are dropped, not refused, after the VM's first boot, Docker waits on the mirror before falling back to the real registry: about 150 s was measured for a small image.
- **A custom base image's `/etc/docker/daemon.json` is overwritten** when Woodshed is on for the provider instance.

## Running it

From source:

```bash
./gradlew :woodshed:bootRun
curl -f http://localhost:5050/actuator/health
```

A release also ships `woodshed-<version>.jar` (run with `java -jar`, Java 25) and the image `ghcr.io/orchard-cde/orchard-woodshed:vX.Y.Z`.

By default it listens on `127.0.0.1:5050`. A QEMU guest reaches the host's loopback at `10.0.2.2`, so for VMs on the same host the guest-side address is `http://10.0.2.2:5050` and nothing needs to be exposed to the network.

### In a container

The container needs `SERVER_ADDRESS=0.0.0.0`, because a loopback bind inside the container is unreachable from outside it, and `ORCHARD_WOODSHED_STORAGE_FILE_BASE_PATH` on a volume writable by uid 10001. Publish the port on the host's loopback only:

```bash
sudo install -d -o 10001 -g 10001 /srv/woodshed
docker run -d --name woodshed -p 127.0.0.1:5050:5050 \
    -e SERVER_ADDRESS=0.0.0.0 \
    -e ORCHARD_WOODSHED_STORAGE_FILE_BASE_PATH=/var/lib/woodshed \
    -v /srv/woodshed:/var/lib/woodshed \
    ghcr.io/orchard-cde/orchard-woodshed:vX.Y.Z
```

With rootless podman, use a named volume with the `U` option (`-v woodshed:/var/lib/woodshed:U`) instead of the host directory.

## Properties

| Property | Default | Meaning |
|----------|---------|---------|
| `server.address` | `127.0.0.1` | Bind address. Binding wider exposes an unauthenticated service. |
| `server.port` | `5050` | |
| `orchard.woodshed.storage.type` | `file` | Storage backend. Only `file` (local disk) exists. |
| `orchard.woodshed.storage.file.base-path` | `${user.home}/.orchard/woodshed` | Cache directory. It survives restarts. |
| `orchard.woodshed.upstreams` | `docker.io`, `mcr.microsoft.com`, `ghcr.io` | Registry name to `url`. Requests for any other registry get 404. |
| `orchard.woodshed.connect-timeout` | `5s` | Upstream connect timeout. |
| `orchard.woodshed.idle-read-timeout` | `30s` | Upstream idle-read timeout. |

To add a registry, pass a file with `--spring.config.additional-location=file:/path/to/woodshed.yml`, keeping the brackets so that Spring does not strip the dots, and add the same host to the registries the VMs pull through (below):

```yaml
orchard:
  woodshed:
    upstreams:
      "[quay.io]":
        url: https://quay.io
```

Bytes served are counted in the `woodshed.bytes.served` metric, tagged `source` (`cache` or `upstream`) and `upstream`:

```bash
curl 'http://localhost:5050/actuator/metrics/woodshed.bytes.served?tag=source:cache'
```

A tag value such as `source:cache`, like the metric itself, does not exist until something has been served with it.

## Pointing QEMU groves at it

Woodshed is normally one service for the whole deployment, so set it once on the Orchard server:

| Server property | Environment variable | Default | Meaning |
|-----------------|----------------------|---------|---------|
| `orchard.woodshed.url` | `ORCHARD_WOODSHED_URL` | unset (off) | `http(s)://host[:port]` of Woodshed as the VM reaches it. For local QEMU with Woodshed on the same host: `http://10.0.2.2:5050`. |
| `orchard.woodshed.registries` | `ORCHARD_WOODSHED_REGISTRIES` | `docker.io,mcr.microsoft.com,ghcr.io` | Registries the VM pulls through Woodshed. Comma-separated, no spaces. Empty or blank counts as unset. |

```bash
ORCHARD_WOODSHED_URL=http://10.0.2.2:5050 ./gradlew :trellis:bootRun
```

An empty or blank value of either counts as unset. The server does not start with any other value that a provider instance would refuse.

These are defaults that every `qemu-local` [provider instance](using-orchard.md#providers) falls back to. An instance's own `woodshedUrl` or `woodshedRegistries` overrides the server's, each on its own. An instance cannot turn Woodshed off while the server sets `orchard.woodshed.url`: an unset or blank `woodshedUrl` means the server's. The fallback is not written into the instance, so `trowel provider show` prints only its own values.

For one instance only:

```bash
trowel provider edit qemu-local qemu-local --woodshed-url http://10.0.2.2:5050
```

`trowel provider add qemu-local` takes `--woodshed-url` and `--woodshed-registries` too. `--clear-woodshed-url` and `--clear-woodshed-registries` return the instance to the server's setting.

A change applies to groves planted afterwards; an existing VM keeps what it was given at first boot. At boot the VM requests `<url>/v2/` with a 5 second limit and drops the mirror configuration if that fails, so a Woodshed that is down at that moment does not stop the grove.
