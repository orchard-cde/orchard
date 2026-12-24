#!/bin/sh
# usage: setup-builder.sh <devcontainer-cli-version>
# Installs the build pod's tools on a stock Ubuntu image. The Docker daemon is installed but never run.
set -eu

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends nodejs npm git ca-certificates curl docker.io docker-buildx
npm install -g "@devcontainers/cli@$1"
