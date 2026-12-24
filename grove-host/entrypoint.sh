#!/bin/sh
set -eu

# Done at start, not at build: the volume mounted here hides any ownership set in the image.
# Not recursive, so the files of an existing grove keep their owners across restarts.
mkdir -p /var/lib/orchard/workspaces
chown orchard:orchard /var/lib/orchard/workspaces

# dockerd assumes 1500, which loses large packets on a pod network with a smaller MTU. Give its
# networks the MTU of the default route's interface: --mtu covers the default bridge, the network
# option covers user-defined ones, Compose's among them.
uplink=$({ ip -4 route show default; ip -6 route show default; } \
    | awk '{for (i = 1; i < NF; i++) if ($i == "dev") { print $(i + 1); exit }}')
if [ -n "$uplink" ]; then
    mtu=$(cat "/sys/class/net/$uplink/mtu")
    set -- "--mtu=$mtu" "--default-network-opt=bridge=com.docker.network.driver.mtu=$mtu"
fi

# Given the dockerd command, the base entrypoint adds no listeners of its own; it supplies the init
# process, cgroup nesting and iptables selection that Docker-in-Docker needs.
exec dockerd-entrypoint.sh dockerd --host=unix:///var/run/docker.sock "$@"
