#!/bin/sh
# Smoke check for an Orchard service image.
#
# Usage: scripts/image-smoke.sh <trellis|gateway|fence|trowel> <image-ref> <positive|negative>
#
# Exit 0 means the check passed for that mode. In negative mode that means the
# expected failure (health never UP) was observed. Any other outcome exits
# non-zero, including a missing container runtime.
#
# Environment:
#   SMOKE_NETWORK      existing container network with a postgres container
#                      named "postgres" on it (default: orchard-smoke); used by
#                      trellis and gateway only
#   SMOKE_DB_PASSWORD  password of the "orchard" database user (default: orchard)
#   SMOKE_TIMEOUT      seconds to poll the health URL, or to let the trowel
#                      container run when `timeout` exists (default: 120)
set -eu

usage() {
    echo "usage: $0 <trellis|gateway|fence|trowel> <image-ref> <positive|negative>" >&2
    exit 2
}

[ "$#" -eq 3 ] || usage
SERVICE=$1
IMAGE=$2
MODE=$3

case "$MODE" in
    positive | negative) ;;
    *) usage ;;
esac

case "$SERVICE" in
    trellis) PORT=8080 ;;
    gateway) PORT=8081 ;;
    fence) PORT=7779 ;;
    trowel) PORT= ;;
    *) usage ;;
esac

# Only trellis and gateway talk to other containers; fence and trowel run alone.
case "$SERVICE" in
    trellis | gateway) NEEDS_NETWORK=1 ;;
    *) NEEDS_NETWORK=0 ;;
esac

# Fence JWKS endpoint. fence/src/main/java sets only the issuer on
# AuthorizationServerSettings (AuthorizationServerConfig.java:101-104), so the path is the
# Spring Authorization Server default; /oauth2/jwks is confirmed in
# AuthorizationServerSettings$Builder of spring-security-oauth2-authorization-server 7.2.0.
FENCE_JWKS_PATH=/oauth2/jwks
# kid baked into the key set mounted for the fence positive check.
FENCE_SMOKE_KID=orchard-smoke-kid
# Exact line SigningKeyConfig.java:34 logs, before the key write fails, when no key exists.
FENCE_KEYGEN_LOG='Generating new signing key at /var/fence-key/signing-key.jwk'

SMOKE_NETWORK=${SMOKE_NETWORK:-orchard-smoke}
SMOKE_DB_PASSWORD=${SMOKE_DB_PASSWORD:-orchard}
SMOKE_TIMEOUT=${SMOKE_TIMEOUT:-120}
HEALTH_URL="http://localhost:${PORT}/actuator/health"

# Resolve the runtime once: docker if the CLI exists and the daemon answers,
# else podman if it answers.
RUNTIME=
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
    RUNTIME=docker
elif command -v podman >/dev/null 2>&1 && podman info >/dev/null 2>&1; then
    RUNTIME=podman
fi
if [ -z "$RUNTIME" ]; then
    echo "FAIL: no usable container runtime (docker and podman are absent or unreachable)" >&2
    exit 3
fi

if [ "$SERVICE" != trowel ]; then
    command -v curl >/dev/null 2>&1 || {
        echo "FAIL: curl is required on the host to poll the health URL" >&2
        exit 3
    }
fi

if [ "$NEEDS_NETWORK" = 1 ] && ! "$RUNTIME" network inspect "$SMOKE_NETWORK" >/dev/null 2>&1; then
    echo "FAIL: network '$SMOKE_NETWORK' does not exist. Create it and start postgres on it:" >&2
    echo "  $RUNTIME network create $SMOKE_NETWORK" >&2
    echo "  $RUNTIME run -d --name postgres --network $SMOKE_NETWORK \\" >&2
    echo "    -e POSTGRES_DB=orchard -e POSTGRES_USER=orchard -e POSTGRES_PASSWORD=$SMOKE_DB_PASSWORD postgres:16-alpine" >&2
    exit 3
fi

WORK=$(mktemp -d "${TMPDIR:-/tmp}/image-smoke.XXXXXX")
NAME="orchard-smoke-${SERVICE}-$$"

# shellcheck disable=SC2329 # invoked via trap
cleanup() {
    # Never alter the exit status: report failures as WARN lines only.
    if ! "$RUNTIME" rm -f "$NAME" >/dev/null 2>&1; then
        if "$RUNTIME" inspect "$NAME" >/dev/null 2>&1; then
            echo "WARN: could not remove container $NAME" >&2
        fi
    fi
    if ! rm -rf "$WORK" 2>/dev/null || [ -e "$WORK" ]; then
        echo "WARN: could not remove temp dir $WORK" >&2
    fi
    return 0
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# Print an RSA private JWK set (kid $1) built from an openssl key dump.
# Needs openssl, xxd, awk, sed, base64.
make_rsa_jwk() {
    jwk_dump=$(openssl genrsa 2048 2>/dev/null | openssl rsa -noout -text 2>/dev/null)
    [ -n "$jwk_dump" ] || {
        echo "FAIL: openssl could not generate an RSA key" >&2
        return 1
    }
    jwk_field() {
        printf '%s\n' "$jwk_dump" |
            awk -v f="$1:" '$0 == f { on = 1; next } /^[^ ]/ { on = 0 } on { print }' |
            tr -d ' :\n' | sed 's/^00//' | xxd -r -p | base64 | tr -d '\n=' | tr '+/' '-_'
    }
    printf '{"keys":[{"kty":"RSA","kid":"%s","e":"AQAB","n":"%s","d":"%s","p":"%s","q":"%s","dp":"%s","dq":"%s","qi":"%s"}]}\n' \
        "$1" "$(jwk_field modulus)" "$(jwk_field privateExponent)" "$(jwk_field prime1)" \
        "$(jwk_field prime2)" "$(jwk_field exponent1)" "$(jwk_field exponent2)" "$(jwk_field coefficient)"
}

# Files are read by UID 10001, which is not the host user: make them world-readable.
chmod 755 "$WORK"

if [ "$SERVICE" = trowel ]; then
    # One-shot CLI: run it, judge exit status and output. A timeout is never a pass.
    if [ "$MODE" = positive ]; then
        TROWEL_ARG=--help
    else
        TROWEL_ARG=--no-such-flag
    fi
    TIMEOUT_CMD=
    if command -v timeout >/dev/null 2>&1; then
        TIMEOUT_CMD="timeout $SMOKE_TIMEOUT"
    fi
    rc=0
    # shellcheck disable=SC2086 # TIMEOUT_CMD is intentionally word-split
    OUT=$($TIMEOUT_CMD "$RUNTIME" run --name "$NAME" \
        --user 10001:10001 --read-only --tmpfs /tmp \
        "$IMAGE" "$TROWEL_ARG" 2>&1) || rc=$?
    if [ "$rc" -eq 124 ] && [ -n "$TIMEOUT_CMD" ]; then
        echo "FAIL: trowel $MODE: timed out after ${SMOKE_TIMEOUT}s" >&2
        exit 1
    fi
    if [ "$MODE" = positive ]; then
        if [ "$rc" -ne 0 ]; then
            echo "FAIL: trowel positive: '$TROWEL_ARG' exited $rc, expected 0" >&2
            printf '%s\n' "$OUT" | tail -n 40 >&2
            exit 1
        fi
        # picocli's usage heading; exit 0 alone proves little.
        if ! printf '%s\n' "$OUT" | grep -Fq 'Usage:'; then
            echo "FAIL: trowel positive: exit 0 but no picocli usage text in output" >&2
            printf '%s\n' "$OUT" | tail -n 40 >&2
            exit 1
        fi
        echo "PASS: trowel positive ($IMAGE '$TROWEL_ARG' exit 0 with usage text)"
        exit 0
    fi
    if [ "$rc" -eq 0 ]; then
        echo "FAIL: trowel negative: '$TROWEL_ARG' exited 0, expected non-zero" >&2
        exit 1
    fi
    # picocli's parameter-error wording (also asserted in ProviderCommandTest). Pattern is
    # not verified against real container output (no runtime here).
    if ! printf '%s\n' "$OUT" | grep -Fq "Unknown option: '--no-such-flag'"; then
        echo "FAIL: trowel negative: exit $rc but no picocli unknown-option message (failed for another reason)" >&2
        printf '%s\n' "$OUT" | tail -n 40 >&2
        exit 1
    fi
    echo "PASS: trowel negative ($IMAGE '$TROWEL_ARG' exit $rc, picocli reports unknown option)"
    exit 0
fi

# Arguments shared by every container, then service-specific ones.
set -- run -d --name "$NAME" \
    --user 10001:10001 --read-only --tmpfs /tmp \
    -p "127.0.0.1:${PORT}:${PORT}"
if [ "$NEEDS_NETWORK" = 1 ]; then
    set -- "$@" --network "$SMOKE_NETWORK"
fi

case "$SERVICE" in
    trellis)
        mkdir "$WORK/data"
        chmod 777 "$WORK/data"
        printf 'SPRING_DATASOURCE_PASSWORD=%s\n' "$SMOKE_DB_PASSWORD" >"$WORK/db.env"
        chmod 644 "$WORK/db.env"
        if [ "$MODE" = positive ]; then
            DB_URL=jdbc:postgresql://postgres:5432/orchard
        else
            DB_URL=jdbc:postgresql://127.0.0.1:1/orchard
        fi
        set -- "$@" \
            --env-file "$WORK/db.env" \
            -e "SPRING_DATASOURCE_URL=$DB_URL" \
            -e SPRING_DATASOURCE_USERNAME=orchard \
            -e ORCHARD_KNOTHOLE_VAULT_PATH=/data/vault \
            -e ORCHARD_KNOTHOLE_MASTER_KEY_PATH=/data/master.key \
            -v "$WORK/data:/data"
        ;;
    gateway)
        set -- "$@" \
            -e SERVER_PORT=8081 \
            -e GATEWAY_SSH_PORT=2222 \
            -e GATEWAY_TRELLIS_BASE_URL=http://trellis:8080 \
            -e GATEWAY_FENCE_ISSUER_URI=http://fence:7779 \
            -e GATEWAY_OAUTH2_CLIENT_ID=smoke \
            -e GATEWAY_OAUTH2_CLIENT_SECRET=smoke-secret \
            -e GATEWAY_HOST_KEY_PATH=/keys/host_key \
            -e GATEWAY_INTERNAL_SSH_KEY_PATH=/keys/internal_key
        if [ "$MODE" = positive ]; then
            command -v ssh-keygen >/dev/null 2>&1 || {
                echo "FAIL: ssh-keygen is required to generate the gateway host key" >&2
                exit 3
            }
            mkdir "$WORK/keys"
            ssh-keygen -q -t ed25519 -N '' -f "$WORK/keys/host_key"
            ssh-keygen -q -t ed25519 -N '' -f "$WORK/keys/internal_key"
            chmod 755 "$WORK/keys"
            chmod 644 "$WORK/keys/host_key" "$WORK/keys/internal_key"
            set -- "$@" -v "$WORK/keys:/keys:ro" \
                -e GATEWAY_ADMIN_PORT=9999 -p 127.0.0.1:9999:9999
        fi
        ;;
    fence)
        # The standalone profile skips the Google OIDC provider lookup, which needs the internet.
        # The path is set explicitly so it does not depend on user.home.
        set -- "$@" \
            -e SPRING_PROFILES_ACTIVE=standalone \
            -e FENCE_SIGNING_KEY_PATH=/var/fence-key/signing-key.jwk
        if [ "$MODE" = positive ]; then
            for tool in openssl xxd; do
                command -v "$tool" >/dev/null 2>&1 || {
                    echo "FAIL: $tool is required to generate the fence signing key" >&2
                    exit 3
                }
            done
            mkdir "$WORK/fence-key"
            make_rsa_jwk "$FENCE_SMOKE_KID" >"$WORK/fence-key/signing-key.jwk" || exit 1
            chmod 755 "$WORK/fence-key"
            chmod 644 "$WORK/fence-key/signing-key.jwk"
            set -- "$@" -v "$WORK/fence-key:/var/fence-key:ro"
        fi
        ;;
esac

set -- "$@" "$IMAGE"

"$RUNTIME" "$@" >/dev/null || {
    echo "FAIL: could not start container from $IMAGE" >&2
    exit 1
}

# Poll until UP, a definite failure (DOWN body or exited container), or timeout.
# RESULT: up | down | exited | timeout
RESULT="timeout"
elapsed=0
while [ "$elapsed" -lt "$SMOKE_TIMEOUT" ]; do
    running=$("$RUNTIME" inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null || echo false)
    if [ "$running" != true ]; then
        RESULT=exited
        break
    fi
    body=$(curl -s --max-time 3 "$HEALTH_URL" 2>/dev/null || true)
    case "$body" in
        *'"status":"UP"'*)
            RESULT=up
            break
            ;;
        *'"status":"DOWN"'* | *'"status":"OUT_OF_SERVICE"'*)
            RESULT=down
            break
            ;;
    esac
    sleep 2
    elapsed=$((elapsed + 2))
done

LOGS=$("$RUNTIME" logs "$NAME" 2>&1 || true)

# A gateway that generates a host key itself instead of failing is a finding,
# in both modes.
if [ "$SERVICE" = gateway ]; then
    if printf '%s\n' "$LOGS" | grep -Eiq 'generat[a-z]* .*host.?key|host.?key.*generat'; then
        echo "FINDING: generated host key"
        printf '%s\n' "$LOGS" | tail -n 20 >&2
        exit 1
    fi
    if [ "$MODE" = negative ] && [ "$RESULT" = up ]; then
        echo "FINDING: generated host key (gateway reached UP with no host-key mount)"
        exit 1
    fi
fi

if [ "$MODE" = positive ]; then
    if [ "$RESULT" = up ]; then
        if [ "$SERVICE" = gateway ]; then
            # SERVER_PORT=8081 must win over GATEWAY_ADMIN_PORT=9999: nothing may answer on 9999.
            other=$(curl -s --max-time 3 "http://localhost:9999/actuator/health" 2>/dev/null || true)
            if [ -n "$other" ]; then
                echo "FAIL: gateway positive: health also answered on 9999 (GATEWAY_ADMIN_PORT), got: $other" >&2
                exit 1
            fi
        fi
        if [ "$SERVICE" = fence ]; then
            jwks=$(curl -s --max-time 5 "http://localhost:${PORT}${FENCE_JWKS_PATH}" 2>/dev/null || true)
            if ! printf '%s\n' "$jwks" | grep -Eq "\"kid\" *: *\"${FENCE_SMOKE_KID}\""; then
                echo "FAIL: fence positive: ${FENCE_JWKS_PATH} did not return kid '$FENCE_SMOKE_KID', got: $jwks" >&2
                exit 1
            fi
        fi
        echo "PASS: $SERVICE positive ($IMAGE health UP after ${elapsed}s)"
        exit 0
    fi
    echo "FAIL: $SERVICE positive: health result '$RESULT' (expected up)" >&2
    printf '%s\n' "$LOGS" | tail -n 40 >&2
    exit 1
fi

# negative
if [ "$RESULT" = up ]; then
    echo "FAIL: $SERVICE negative: health reached UP, expected failure" >&2
    exit 1
fi
if [ "$SERVICE" = trellis ]; then
    # Evidence of the intended cause: pgjdbc logs "Connection to 127.0.0.1:1 refused".
    # Only the closed-port address is matched; a bare "Connection refused" could come from elsewhere.
    # Pattern is unverified against real output (no runtime here).
    if [ "$RESULT" = timeout ]; then
        echo "FAIL: $SERVICE negative: never observed the cause (no failure within ${SMOKE_TIMEOUT}s)" >&2
        printf '%s\n' "$LOGS" | tail -n 40 >&2
        exit 1
    fi
    if ! printf '%s\n' "$LOGS" | grep -Eq '127\.0\.0\.1:1 refused'; then
        echo "FAIL: $SERVICE negative: control passed for the wrong reason (result '$RESULT', no datasource connection-refused evidence in logs)" >&2
        printf '%s\n' "$LOGS" | tail -n 40 >&2
        exit 1
    fi
    echo "PASS: $SERVICE negative ($IMAGE health not UP, observed '$RESULT', logs show connection refused to 127.0.0.1:1)"
    exit 0
fi
if [ "$SERVICE" = fence ]; then
    # SigningKeyConfig logs "Generating new signing key at <path>" and then fails to write
    # under the read-only root. The whole line is matched, not just the path: a generic
    # failure elsewhere could mention the path. Not verified against real output (no runtime here).
    if [ "$RESULT" = timeout ]; then
        echo "FAIL: $SERVICE negative: never observed the cause (no failure within ${SMOKE_TIMEOUT}s)" >&2
        printf '%s\n' "$LOGS" | tail -n 40 >&2
        exit 1
    fi
    if ! printf '%s\n' "$LOGS" | grep -Fq "$FENCE_KEYGEN_LOG"; then
        echo "FAIL: $SERVICE negative: control passed for the wrong reason (result '$RESULT', no signing-key generation line in logs)" >&2
        printf '%s\n' "$LOGS" | tail -n 40 >&2
        exit 1
    fi
    echo "PASS: $SERVICE negative ($IMAGE health not UP, observed '$RESULT', logs show signing-key generation at the unwritable path)"
    exit 0
fi
# gateway: HostKeyProvider throws "Failed to create host key directory /keys" when the
# parent of the host-key path cannot be created (read-only root, no mount). Pattern is
# from reading HostKeyProvider.java, not verified against real output (no runtime here).
# The gateway does not log key generation, so a generated key shows up as health UP,
# which is reported as FINDING above.
if [ "$RESULT" = timeout ]; then
    echo "FAIL: $SERVICE negative: never observed the cause (no failure within ${SMOKE_TIMEOUT}s)" >&2
    printf '%s\n' "$LOGS" | tail -n 40 >&2
    exit 1
fi
if ! printf '%s\n' "$LOGS" | grep -Fq 'Failed to create host key directory /keys'; then
    echo "FAIL: $SERVICE negative: control passed for the wrong reason (result '$RESULT', no host-key failure evidence in logs)" >&2
    printf '%s\n' "$LOGS" | tail -n 40 >&2
    exit 1
fi
echo "PASS: $SERVICE negative ($IMAGE health not UP, observed '$RESULT', logs show host-key failure)"
exit 0
