# Woodshed

Woodshed is Orchard's pull-through OCI image cache: a layer that one grove has pulled is served to the next from local disk. It is a separate Spring Boot app, and groves do not depend on it unless Orchard is pointed at it.

## Limits

- **Pulls only, anonymous, no authentication.** `GET` and `HEAD` are served; other methods on `/v2/` get 405. Woodshed asks for no credentials and uses none upstream, so private images are not available through it. Anyone who can reach the port can pull through it and read its health, info and metrics endpoints.
- **No eviction: disk grows without limit.** Woodshed does not start storing a new blob, and only passes it through, when less than 1 GiB is free, or when the blob's declared size would leave less than that. The floor is best effort: space is not reserved, a blob of unknown length counts as 0 bytes, and manifests and tags are still written. To reclaim space, stop it and delete the storage directory.
- **Wrong bytes from upstream fail that pull.** On a miss the blob streams to the client while it is being verified, so a mismatch is found only after most of it has been sent: Woodshed cuts the response, stores nothing, and that first pull fails. A retry succeeds. A stored blob is checked before any of it is served; a damaged one is discarded and fetched again.
- **The real registry must still be reachable.** Docker sends some requests (referrers) straight to it even when the mirror is healthy, and the devcontainer CLI queries registries directly. Woodshed therefore does not carry groves through an upstream outage, and does not solve Docker Hub rate limits.
- **Devcontainer features are not cached.** `@devcontainers/cli` downloads them itself, not through Docker.
- **Reachability is checked once per boot or plant.** A VM asks Woodshed for `/v2/` at its first boot, not again on stop and start; a Kubernetes plant pod asks before it starts BuildKit. Each waits 5 seconds and goes without the mirror if there is no answer. After the check, a stopped Woodshed refuses the connection and pulls fall back to the real registry, but neither Docker nor BuildKit gives up on a mirror that accepts a request and never answers: a Woodshed that wedges then holds the grove until its build times out (`devcontainer up` in a VM, `buildTimeoutSeconds` in a plant pod).
- **An unreachable Woodshed on another host slows pulls.** If packets to it are dropped, not refused, after the check, Docker and BuildKit wait on the mirror before falling back to the real registry: about 150 s was measured for a small image with each.
- **Configuration in the image is replaced.** With Woodshed on, a VM image's `/etc/docker/daemon.json` is overwritten. A plant pod whose BuildKit mirror is set up reads the ConfigMap's `buildkitd.toml` instead of the `buildkitImage`'s own.

## Running it

From source:

```bash
./gradlew :woodshed:bootRun
curl -f http://localhost:5050/actuator/health
```

A release also ships `woodshed-<version>.jar` (run with `java -jar`, Java 25) and the image `ghcr.io/orchard-cde/orchard-woodshed:vX.Y.Z`.

By default it listens on `127.0.0.1:5050`.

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
| `orchard.woodshed.cache-entries` | `256` | Entries per upstream cache (repository scopes and tokens); the least recently used is dropped past this. |
| `orchard.woodshed.token-default-lifetime` | `60s` | Lifetime of an upstream token that does not say how long it lasts. |
| `orchard.woodshed.token-max-lifetime` | `24h` | Longest an upstream token is kept, however long it says it lasts. |
| `orchard.woodshed.token-max-size` | `1MB` | Largest upstream token response that is read. |
| `orchard.woodshed.min-free-space` | `1GB` | Free space the store keeps; a blob that would leave less is proxied, not stored. |
| `orchard.woodshed.abort-window` | `60s` | How long a digest answers 500 after a response for it was cut off. |
| `orchard.woodshed.write-failure-entries` | `1024` | Digests remembered as unstorable; the least recently used is dropped past this. |
| `orchard.woodshed.write-failure-window` | `1h` | How long a digest that could not be written is proxied before the store is tried again. |
| `orchard.woodshed.minimum-progress` | `64KB` | Bytes a blob or manifest download must bring in each 60 s window, or it is failed. |
| `orchard.woodshed.hold-back` | `64KB` | Tail of a verified download held back until its digest has matched. Must be at least 1 byte. |
| `orchard.woodshed.chunk-size` | `64KB` | Size of each read and write when a blob is copied. |

To add a registry, pass a file with `--spring.config.additional-location=file:/path/to/woodshed.yml`, keeping the brackets so that Spring does not strip the dots, and add the same host to the registries pulled through Woodshed (below):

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

## Pointing Orchard at it

Woodshed is part of the Orchard platform, not of any provider: set it once on the server.

| Server property | Environment variable | Default | Meaning |
|-----------------|----------------------|---------|---------|
| `orchard.woodshed.url` | `ORCHARD_WOODSHED_URL` | unset (off) | `http(s)://host[:port]` of Woodshed as the groves' image pulls reach it (see [setup](#setup-by-provider)). |
| `orchard.woodshed.registries` | `ORCHARD_WOODSHED_REGISTRIES` | `docker.io,mcr.microsoft.com,ghcr.io` | Registries pulled through Woodshed. Comma-separated, no spaces. |
| `orchard.woodshed.buildkit-config-map` | `ORCHARD_WOODSHED_BUILDKIT_CONFIG_MAP` | unset (no mirror for plant pods) | Name of the ConfigMap, in each grove namespace, that holds the plant pod's BuildKit mirror config (see [Kubernetes](#kubernetes)). |
| `orchard.woodshed.buildkit-config-key` | `ORCHARD_WOODSHED_BUILDKIT_CONFIG_KEY` | `buildkitd.toml` | Key of that config in the ConfigMap. Needs `buildkit-config-map`. |

```bash
ORCHARD_WOODSHED_URL=http://10.0.2.2:5050 ./gradlew :trellis:bootRun
```

An empty or blank value of either counts as unset. The server does not start with a malformed one.

A change applies to groves planted after the server restarts; an existing VM keeps what it was given at first boot. There is one URL for the server, so it has to reach Woodshed from everywhere images are pulled: every provider's VMs and pods.

## Setup by provider

Woodshed has no authentication. Wherever it listens beyond loopback, restrict who can reach its port with network controls (firewall, security group, `NetworkPolicy`).

### QEMU

A guest reaches the host's loopback at `10.0.2.2`, so with Woodshed on the same host the address is `http://10.0.2.2:5050` and nothing is exposed to the network.

### AWS EC2

Run Woodshed on a host the instances reach, such as one in the same VPC, with `SERVER_ADDRESS=0.0.0.0` (or that host's private address), and give its private name: `ORCHARD_WOODSHED_URL=http://woodshed.internal.example:5050`. Allow inbound TCP 5050 from the grove instances' security group only, and do not give the host a public route to the port.

### Kubernetes

Run Woodshed in the cluster behind a Service, or anywhere the plant pods can reach, bound with `SERVER_ADDRESS=0.0.0.0`, and give the address as a pod resolves it: `ORCHARD_WOODSHED_URL=http://woodshed.woodshed.svc.cluster.local:5050`. The plant pod's BuildKit uses it as a registry mirror. The pull is from the plant pod, not the node, so node-level mirror settings are not involved.

The mirror config is a ConfigMap that the deployment creates in each grove namespace. Deployments from the public [Arboretum](https://github.com/orchard-cde/arboretum) templates can create it and set these values. Orchard does not render it; set `ORCHARD_WOODSHED_BUILDKIT_CONFIG_MAP` to its name, and `ORCHARD_WOODSHED_BUILDKIT_CONFIG_KEY` to its key if that is not `buildkitd.toml`. Set the name, or plant pods build without the mirror even with Woodshed on. The config routes every registry in `ORCHARD_WOODSHED_REGISTRIES` through the Woodshed host, and marks a plain-HTTP host with `http = true`:

```yaml
apiVersion: v1
kind: ConfigMap
metadata:
  name: woodshed-mirror
data:
  buildkitd.toml: |
    [registry."docker.io"]
      mirrors = ["woodshed.woodshed.svc.cluster.local:5050"]
    [registry."mcr.microsoft.com"]
      mirrors = ["woodshed.woodshed.svc.cluster.local:5050"]
    [registry."ghcr.io"]
      mirrors = ["woodshed.woodshed.svc.cluster.local:5050"]
    [registry."woodshed.woodshed.svc.cluster.local:5050"]
      http = true
```

Orchard does not check that Woodshed is reachable. Setting the ConfigMap name is the statement that plant pods can reach it. If Woodshed is down or unreachable, a plant's BuildKit waits on the mirror until `buildTimeoutSeconds`, so keep that bound reasonable. A ConfigMap that is named but missing fails the plant with a message that names it. Orchard reads the ConfigMap to check it exists, so the Trellis service account needs `get` on `configmaps` in each grove namespace.

Only plant pods need to reach it. For a Woodshed in namespace `woodshed` with the label `app: woodshed`:

```yaml
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: woodshed-from-plant-pods
  namespace: woodshed
spec:
  podSelector:
    matchLabels:
      app: woodshed
  policyTypes: [Ingress]
  ingress:
    - from:
        - namespaceSelector:
            matchLabels:
              orchard.org/groves: "true"
          podSelector:
            matchLabels:
              orchard.org/role: plant
      ports:
        - port: 5050
```

It takes effect only with a network plugin that enforces `NetworkPolicy`, and Woodshed still needs egress to the registries. Where the grove namespace restricts egress, also allow plant pods to reach Woodshed. The grove admission policy needs no change.

### Container engine

Container groves are built by the engine on the server's host, so set that engine up to pull through Woodshed. For a Docker engine on the same host as Woodshed (tested with Docker Engine 29):

1. Merge this into `/etc/docker/daemon.json`. Switching an engine to the containerd image store hides the images and containers it already has until you switch back.

    ```json
    { "features": { "containerd-snapshotter": true } }
    ```

2. For each registry, create `/etc/docker/certs.d/<registry>/hosts.toml`. For `mcr.microsoft.com`:

    ```toml
    server = "https://mcr.microsoft.com"

    [host."http://127.0.0.1:5050"]
      capabilities = ["pull", "resolve"]
    ```

    For `docker.io`, `server` is `https://registry-1.docker.io`.

3. Restart Docker.

`docker pull` and `docker build` then go through Woodshed. The limits above about a mirror that never answers apply.

## Benchmarks

JMH benchmarks for Woodshed run from source:

```bash
./gradlew :woodshed:jmh
```

Results are written to `woodshed/build/results/jmh/results.json`. `-Pjmh.include=<regex,...>` runs only the benchmarks that match. `-Pjmh.quick` is a smoke run that checks they work; its numbers mean nothing.
