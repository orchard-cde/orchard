#!/bin/sh
# usage: build.sh <workspace> <out> [<source> <config>]
# Builds the dev container of the workspace, or of the <config> for the <source> folder, into <out>/image.tar, an OCI layout, with BuildKit at
# /shared/buildkitd.sock, and packs the workspace into <out>/workspace.tar. Prints one JSON line:
# {"label":string|null,"env":[...],"user":string,"entrypoint":[...],"entrypointAndCmd":[...],"imageSha256":...,"workspaceSha256":...}
set -eu

workspace=$1 out=$2 source=${3:-$1} config=${4:-}
mkdir -p "$out/layout"
# An attestation would make the layout's one tag name two manifests.
export BUILDX_NO_DEFAULT_ATTESTATIONS=1

docker buildx create --driver remote unix:///shared/buildkitd.sock --use >&2
devcontainer build --workspace-folder "$source" ${config:+--config "$config"} --image-name orchard/grove:latest \
    --output "type=oci,dest=$out/image.tar" >&2

tar -xf "$out/image.tar" -C "$out/layout"
tar -C "$workspace" -cf "$out/workspace.tar" .
image_sha=$(sha256sum <"$out/image.tar")
workspace_sha=$(sha256sum <"$out/workspace.tar")

node -e '
const fs = require("fs");
const [layout, imageSha256, workspaceSha256] = process.argv.slice(1);
const read = file => JSON.parse(fs.readFileSync(layout + "/" + file));
const blob = descriptor => read("blobs/" + descriptor.digest.replace(":", "/"));
let manifest = read("index.json");
while (manifest.manifests) {
    manifest = blob(manifest.manifests.find(
        m => (m.annotations || {})["vnd.docker.reference.type"] !== "attestation-manifest"));
}
const config = blob(manifest.config).config || {};
console.log(JSON.stringify({
    label: (config.Labels || {})["devcontainer.metadata"] || null,
    env: config.Env || [],
    user: config.User || "",
    entrypoint: config.Entrypoint || [],
    entrypointAndCmd: [...(config.Entrypoint || []), ...(config.Cmd || [])],
    imageSha256,
    workspaceSha256,
}));
' "$out/layout" "${image_sha%% *}" "${workspace_sha%% *}"
