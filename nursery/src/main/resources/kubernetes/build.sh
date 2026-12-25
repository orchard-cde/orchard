#!/bin/sh
# usage: build.sh <workspace> <out> [<config>]
# Builds the dev container of the workspace, with its own devcontainer.json or with <config>, into
# <out>/layout, an OCI layout, with BuildKit at /shared/buildkitd.sock. Prints one JSON line:
# {"label":string|null,"env":[...],"user":string,"entrypoint":[...],"entrypointAndCmd":[...]}
set -eu

workspace=$1 out=$2 config=${3:-}
# An attestation would make the layout's one tag name two manifests.
export BUILDX_NO_DEFAULT_ATTESTATIONS=1

docker buildx create --driver remote unix:///shared/buildkitd.sock --use >&2
devcontainer build --workspace-folder "$workspace" ${config:+--config "$config"} --image-name orchard/grove:latest \
    --output "type=oci,tar=false,dest=$out/layout" >&2

node -e '
const fs = require("fs");
const [layout] = process.argv.slice(1);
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
}));
' "$out/layout"
