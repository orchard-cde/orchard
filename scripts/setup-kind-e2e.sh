#!/bin/sh
# Prepares the cluster KubernetesGroveE2ETest runs against: a kind cluster with the grove host image loaded.
# Safe to run again; the cluster is reused and the image rebuilt and reloaded.
#
#   ORCHARD_KIND_CLUSTER     cluster name (default orchard-e2e)
#   ORCHARD_E2E_KUBECONFIG   kubeconfig written for the test (default ~/.kube/orchard-e2e.config)
#   CONTAINER_ENGINE         docker or podman; the default is docker when its daemon answers, else podman
#
# Delete the cluster with: kind delete cluster --name "$ORCHARD_KIND_CLUSTER"
set -eu

root=$(cd "$(dirname "$0")/.." && pwd)
cluster=${ORCHARD_KIND_CLUSTER:-orchard-e2e}
kubeconfig=${ORCHARD_E2E_KUBECONFIG:-$HOME/.kube/orchard-e2e.config}
namespace=orchard-groves
image=localhost/orchard-grove-host:e2e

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

"$engine" build -t "$image" "$root/grove-host"
"$engine" save -o "$work/grove-host.tar" "$image"
kind_cmd load image-archive "$work/grove-host.tar" --name "$cluster"

kubectl --kubeconfig "$kubeconfig" get namespace "$namespace" >/dev/null 2>&1 \
    || kubectl --kubeconfig "$kubeconfig" create namespace "$namespace"

echo "cluster $cluster is ready; kubeconfig $kubeconfig, image $image"
