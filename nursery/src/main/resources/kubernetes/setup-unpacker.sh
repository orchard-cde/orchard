#!/bin/sh
# usage: setup-unpacker.sh
set -eu

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends ca-certificates curl umoci
