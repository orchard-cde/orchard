#!/bin/sh
# usage: build.sh <workspace> <out>
# Builds the workspace's dev container into <out>/image.tar, an OCI layout, with BuildKit at
# /shared/buildkitd.sock, and packs the workspace into <out>/workspace.tar. Prints one JSON line:
# {"label":string|null,"env":[...],"user":string,"entrypointAndCmd":[...],"imageSha256":...,"workspaceSha256":...}
set -eu

workspace=$1 out=$2
mkdir -p "$out/layout"
# An attestation would make the layout's one tag name two manifests.
export BUILDX_NO_DEFAULT_ATTESTATIONS=1

docker buildx create --driver remote unix:///shared/buildkitd.sock --use >&2
devcontainer build --workspace-folder "$workspace" --image-name orchard/grove:latest \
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
    entrypointAndCmd: [...(config.Entrypoint || []), ...(config.Cmd || [])],
    imageSha256,
    workspaceSha256,
}));
' "$out/layout" "${image_sha%% *}" "${workspace_sha%% *}"
