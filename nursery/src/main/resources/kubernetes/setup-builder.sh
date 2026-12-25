#!/bin/sh
# usage: setup-builder.sh <devcontainer-cli-version>
# Installs the plant pod's tools on a stock Ubuntu image. The Docker daemon is installed but never run;
# compose only reads projects.
set -eu

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends nodejs npm git ca-certificates curl docker.io docker-buildx docker-compose-v2 umoci
npm install -g "@devcontainers/cli@$1"
