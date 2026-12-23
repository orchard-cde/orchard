#!/bin/sh
set -eu

# Done at start, not at build: the volume mounted here hides any ownership set in the image.
# Not recursive, so the files of an existing grove keep their owners across restarts.
mkdir -p /var/lib/orchard/workspaces
chown orchard:orchard /var/lib/orchard/workspaces

# Given the dockerd command, the base entrypoint adds no listeners of its own; it supplies the init
# process, cgroup nesting and iptables selection that Docker-in-Docker needs.
exec dockerd-entrypoint.sh dockerd --host=unix:///var/run/docker.sock
