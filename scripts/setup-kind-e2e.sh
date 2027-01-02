#!/bin/sh
# Prepares the cluster KubernetesGroveE2ETest runs against: a kind cluster.
# Safe to run again; the cluster is reused.
#
#   ORCHARD_GROVE_POLICY     required: the grove admission policy file (the Orchard Helm chart's
#                            files/grove-admission-policy.yaml)
#   ORCHARD_KIND_CLUSTER     cluster name (default orchard-e2e)
#   ORCHARD_E2E_KUBECONFIG   kubeconfig written for the test (default ~/.kube/orchard-e2e.config)
#   CONTAINER_ENGINE         docker or podman; the default is docker when its daemon answers, else podman
#
# Delete the cluster with: kind delete cluster --name "$ORCHARD_KIND_CLUSTER"
set -eu

root=$(cd "$(dirname "$0")/.." && pwd)
cluster=${ORCHARD_KIND_CLUSTER:-orchard-e2e}
kubeconfig=${ORCHARD_E2E_KUBECONFIG:-$HOME/.kube/orchard-e2e.config}
policy=${ORCHARD_GROVE_POLICY:-}
[ -f "$policy" ] || { echo "set ORCHARD_GROVE_POLICY to the grove admission policy file" >&2; exit 1; }

engine=${CONTAINER_ENGINE:-}
if [ -z "$engine" ]; then
    if docker info >/dev/null 2>&1; then engine=docker; else engine=podman; fi
fi
for tool in kind kubectl "$engine"; do
    command -v "$tool" >/dev/null 2>&1 || { echo "$tool is required" >&2; exit 1; }
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# A ZFS or btrfs root gives the kubelet no filesystem statistics, which fails its start-up unless it
# is told not to isolate local storage.
cat >"$work/kind.yaml" <<'EOF'
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
kubeadmConfigPatches:
  - |
    kind: KubeletConfiguration
    localStorageCapacityIsolation: false
EOF

kind_cmd() {
    if [ "$engine" = podman ]; then
        KIND_EXPERIMENTAL_PROVIDER=podman kind "$@"
    else
        kind "$@"
    fi
}

mkdir -p "$(dirname "$kubeconfig")"
if kind_cmd get clusters | grep -Fx "$cluster" >/dev/null; then
    kind_cmd export kubeconfig --name "$cluster" --kubeconfig "$kubeconfig"
elif [ "$engine" = podman ] && [ "$(id -u)" -ne 0 ] && command -v systemd-run >/dev/null 2>&1; then
    # Rootless podman needs a delegated cgroup scope to run a kind node.
    KIND_EXPERIMENTAL_PROVIDER=podman systemd-run --scope --user -p Delegate=yes \
        kind create cluster --name "$cluster" --config "$work/kind.yaml" --kubeconfig "$kubeconfig"
else
    kind_cmd create cluster --name "$cluster" --config "$work/kind.yaml" --kubeconfig "$kubeconfig"
fi

# CoreDNS is ready only once it reaches the API server through its Service, which kube-proxy provides.
# Without it pods have no DNS, and every clone and image pull fails.
if ! kubectl --kubeconfig "$kubeconfig" -n kube-system rollout status deployment/coredns --timeout=180s; then
    echo "Cluster DNS did not start. If the kube-proxy log says 'too many open files', raise the" >&2
    echo "host's fs.inotify.max_user_instances." >&2
    exit 1
fi

# What a cluster admin installs for grove namespaces.
kubectl --kubeconfig "$kubeconfig" apply -f "$policy"

# A rootless engine gives the node too few user ids for the ranges in BuildKit's /etc/subuid, so such a
# node gets the same image with ranges that fit in 65536 ids, under the name the plant pods ask for.
# The engine's own copy of that name is left alone.
# shellcheck disable=SC2016 # awk's fields, not the shell's
if ! "$engine" exec "$cluster-control-plane" \
        awk '$1 <= 100000 && $1 + $3 >= 165536 { ok = 1 } END { exit !ok }' /proc/self/uid_map; then
    # The provider's default image. The node keeps the retagged copy because Kubernetes pulls a tag other
    # than 'latest' only when the node lacks it; a 'latest' or untagged default would replace it.
    buildkit=docker.io/$(sed -n 's/.*DEFAULT_BUILDKIT_IMAGE = "\(.*\)";.*/\1/p' \
        "$root/nursery/src/main/java/org/orchard/nursery/kubernetes/KubernetesConfig.java")
    cat >"$work/Containerfile" <<EOF
FROM $buildkit
USER 0
RUN printf 'user:1:999\\nuser:1001:64536\\n' | tee /etc/subuid >/etc/subgid
USER 1000
EOF
    narrowed=localhost/orchard-buildkit-e2e:latest
    # The default tag floats, and the engine's copy of it may be old.
    "$engine" build --pull -t "$narrowed" -f "$work/Containerfile" "$work"
    "$engine" save -o "$work/buildkit.tar" "$narrowed"
    kind_cmd load image-archive "$work/buildkit.tar" --name "$cluster"
    "$engine" exec "$cluster-control-plane" ctr --namespace k8s.io images tag --force "$narrowed" "$buildkit"
fi

echo "cluster $cluster is ready; kubeconfig $kubeconfig"
