#!/bin/sh
# usage: compose.sh <service> <compose-file>...
# Prints the project as compose resolves it for the service, or, when compose rejects it, what compose
# said, which does not start with '{'.
#
# No service keeps its env_file or depends_on: a grove uses neither, and compose would reject the whole
# project for a file or a service that is not there.
set -eu

service=$1
shift
override=/tmp/orchard/override.yml
errors=/tmp/orchard/compose.err
count=$#
for file; do
    set -- "$@" -f "$file"
done
shift "$count"

# A clean environment: interpolation sees the project's .env and nothing of the pod's.
compose() {
    env -i PATH="$PATH" HOME="${HOME:-/root}" docker compose "$@" 2>"$errors"
}

reset() {
    echo 'services:'
    for name; do
        printf '  "%s":\n    env_file: !reset []\n    depends_on: !reset []\n' "$name"
    done
}

reset "$service" >"$override"
if services=$(compose "$@" -f "$override" --profile '*' config --services --no-env-resolution --no-consistency); then
    # shellcheck disable=SC2046,SC2086 # one word for each service: names have no spaces
    reset $(printf '%s\n' "$service" $services | sort -u) >"$override"
    if config=$(compose "$@" -f "$override" config --format json --no-consistency -- "$service"); then
        # Trellis holds what is printed here.
        if [ ${#config} -gt 1048576 ]; then
            echo "compose's output is larger than 1 MiB"
        else
            printf '%s\n' "$config"
        fi
        exit 0
    fi
fi
tail -c 4096 "$errors"
