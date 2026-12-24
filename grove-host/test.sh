#!/bin/sh
# Checks a built grove host image: sh grove-host/test.sh <image>
# Needs a privileged container and network access (apk, and the fixture's base image).
# CONTAINER_ENGINE picks the engine; the default is docker when its daemon answers, else podman.
set -eu

image=${1:?usage: test.sh <image>}
here=$(cd "$(dirname "$0")" && pwd)

engine=${CONTAINER_ENGINE:-}
if [ -z "$engine" ]; then
    if docker info >/dev/null 2>&1; then engine=docker; else engine=podman; fi
fi

pin=$(sed -n 's/^ARG DEVCONTAINER_CLI_VERSION=//p' "$here/Dockerfile")

# The wrapper is read from the source that launches commands, so this test runs exactly what Orchard runs.
watchdog=$(sed -n '/String WATCHDOG = """$/,/""";$/p' "$here/../vine/src/main/java/dev/orchard/vine/PodCommandRunner.java" \
    | sed '1d;$d;s/^        //')
[ -n "$watchdog" ] || { echo "FAIL: WATCHDOG not found in PodCommandRunner.java" >&2; exit 1; }

name=grove-host-test-$$
workspaces=/var/lib/orchard/workspaces
# Smaller than dockerd's default of 1500, like an overlay pod network.
mtu=1450
if "$engine" --version | grep -qi podman; then mtu_option=mtu; else mtu_option=com.docker.network.driver.mtu; fi

cleanup() {
    status=$?
    if [ "$status" -ne 0 ]; then
        echo "--- container log (tail) ---" >&2
        "$engine" logs "$name" 2>&1 | tail -n 40 >&2 || true
    fi
    "$engine" rm -f -v "$name" >/dev/null 2>&1 || true
    "$engine" volume rm -f "$name" >/dev/null 2>&1 || true
    "$engine" network rm "$name" >/dev/null 2>&1 || true
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

pass() { echo "ok - $1"; }
fail() { echo "FAIL: $1" >&2; exit 1; }

as_root() { "$engine" exec "$name" "$@"; }

# orchard_run <timeout-seconds> <script>: the argv of PodCommandRunner.argv
orchard_run() {
    "$engine" exec "$name" setpriv --reuid=orchard --regid=orchard --init-groups \
        env HOME=/home/orchard /bin/sh -c "$watchdog" orchard-exec "$1" "$2"
}

# Succeeds when a process with exactly this command line is running.
running() { as_root ps -o args | grep -Fx "$1" >/dev/null; }

"$engine" volume create "$name" >/dev/null
"$engine" network create --opt "$mtu_option=$mtu" "$name" >/dev/null
"$engine" run -d --privileged --network "$name" --name "$name" -v "$name:$workspaces" "$image" >/dev/null

tries=0
until orchard_run 10 'docker info' >/dev/null 2>&1; do
    tries=$((tries + 1))
    if [ "$tries" -ge 60 ]; then
        orchard_run 10 'docker info' >&2 || true
        fail "docker info does not succeed as orchard"
    fi
    sleep 2
done
pass "docker info succeeds as orchard"

identity=$(orchard_run 10 'echo "$(id -u) $(id -un) $(id -gn) $HOME"; id -Gn')
[ "$(echo "$identity" | head -n 1)" = "1000 orchard orchard /home/orchard" ] || fail "orchard identity: $identity"
echo "$identity" | tail -n 1 | grep -qw docker || fail "orchard is not in group docker: $identity"
pass "commands run as orchard (uid 1000) in group docker"

version=$(orchard_run 30 'devcontainer --version')
[ -n "$pin" ] && [ "$version" = "$pin" ] || fail "devcontainer version '$version' differs from the pin '$pin'"
pass "devcontainer --version is the pinned $pin"

orchard_run 30 'git --version && ssh -V && node --version && docker compose version && docker buildx version' \
    >/dev/null 2>&1 || fail "a required tool is missing"
pass "git, ssh, node, compose and buildx run"

as_root apk add --no-cache -q iproute2-ss >/dev/null
no_tcp_listener() {
    listeners=$(as_root ss -Hlnt)
    [ -z "$listeners" ] || fail "TCP listener inside the grove host:
$listeners"
}
no_tcp_listener
"$engine" exec -d "$name" nc -l -p 12345 >/dev/null
sleep 1
as_root ss -Hlnt | grep -q ':12345 ' || fail "control: ss does not report a listener that exists"
as_root pkill -f 'nc -l -p 12345'
pass "no TCP listener"

orchard_run 30 "cd $workspaces && mkdir probe && echo hello > probe/file && cat probe/file" | grep -Fx hello >/dev/null \
    || fail "orchard cannot create a directory and file under $workspaces"
pass "orchard can write to a fresh workspaces volume"

# GNU env: the wrapper starts timeout from a background job and needs SIGINT and SIGQUIT restored.
ignored=$(orchard_run 10 'grep SigIgn /proc/self/status' | awk '{print $2}')
[ -n "$ignored" ] && [ $((0x$ignored & 0x6)) -eq 0 ] || fail "SIGINT or SIGQUIT ignored in a wrapped command: $ignored"
orchard_run 10 'env --default-signal=INT,QUIT true' || fail "env --default-signal fails as orchard"
pass "env --default-signal works as orchard"

[ "$(printf 'fed\n' | "$engine" exec -i "$name" setpriv --reuid=orchard --regid=orchard --init-groups \
    env HOME=/home/orchard /bin/sh -c "$watchdog" orchard-exec 10 'head -c 4')" = fed ] \
    || fail "stdin does not reach a wrapped command"
pass "stdin reaches a wrapped command"

"$engine" exec -d "$name" sleep 29 >/dev/null
sleep 1
running 'sleep 29' || fail "control: ps does not show a running sleep"

status=0
as_root setpriv --reuid=orchard --regid=orchard --init-groups timeout 2 sh -c 'sleep 30 & wait' || status=$?
[ "$status" -eq 124 ] || fail "timeout exited $status, expected 124"
! running 'sleep 30' || fail "a sleep survived timeout"
pass "timeout exits 124 and leaves no sleep"

status=0
orchard_run 2 'sleep 31 & wait' || status=$?
[ "$status" -eq 124 ] || fail "wrapper exited $status, expected 124"
! running 'sleep 31' || fail "a sleep survived the wrapper"
pass "wrapped command times out with 124 and leaves no sleep"

# The descendant ignores SIGTERM and outlives its shell, so only the wrapper's group kill removes it.
status=0
orchard_run 2 'sh -c "trap \"\" TERM; exec sleep 32" & wait' || status=$?
[ "$status" -eq 124 ] || fail "wrapper exited $status, expected 124"
sleep 1
! running 'sleep 32' || fail "a sleep ignoring SIGTERM survived the wrapper"
pass "wrapper kills a descendant that ignores SIGTERM"

fixture=$workspaces/fixture
orchard_run 30 "mkdir -p $fixture/.devcontainer && cd $fixture/.devcontainer \
    && printf 'FROM alpine:3.23\nRUN adduser -D -u 1234 dev\n' > Dockerfile \
    && echo '{\"build\":{\"dockerfile\":\"Dockerfile\"},\"remoteUser\":\"dev\"}' > devcontainer.json"
up=$(orchard_run 600 "devcontainer up --workspace-folder $fixture 2>&1") || fail "devcontainer up failed:
$up"
pass "devcontainer up builds and starts the fixture"
orchard_run 60 "devcontainer exec --workspace-folder $fixture sh -c 'id -un > written'" \
    || fail "devcontainer exec failed"
written=$(orchard_run 10 "cat $fixture/written")
[ "$written" = dev ] || fail "expected the file devcontainer exec wrote to say 'dev', got '$written'"
pass "orchard reads back the file the remote user wrote"

no_tcp_listener
pass "no TCP listener with a devcontainer running"

outer=$(as_root cat /sys/class/net/eth0/mtu)
[ "$outer" = "$mtu" ] || fail "control: the outer network gave MTU $outer, expected $mtu"
inner=$(orchard_run 120 'docker run --rm alpine:3.23 cat /sys/class/net/eth0/mtu')
[ "$inner" = "$mtu" ] || fail "default bridge MTU is '$inner', expected $mtu"
inner=$(orchard_run 120 'docker network create mtu-probe >/dev/null \
    && docker run --rm --network mtu-probe alpine:3.23 cat /sys/class/net/eth0/mtu')
[ "$inner" = "$mtu" ] || fail "user-defined network MTU is '$inner', expected $mtu"
pass "default-bridge and user-defined networks take the MTU of the pod's interface"
