#!/bin/sh
# usage: fetch.sh <url> <image-sha256> <workspace-sha256>, with the token on stdin
# Downloads <url>/image.tar and <url>/workspace.tar into /tmp/orchard and checks them.
set -eu

url=$1 dir=/tmp/orchard
token=$(cat)
[ -n "$token" ] || { echo "fetch.sh: no token on stdin" >&2; exit 1; }
mkdir -p "$dir"
for name in image.tar workspace.tar; do
    # The header goes on stdin so that the token is on no command line.
    printf 'Authorization: Bearer %s\n' "$token" \
        | curl -fsS --connect-timeout 10 --retry 5 --retry-connrefused -H @- -o "$dir/$name" "$url/$name"
done
printf '%s  %s\n' "$2" "$dir/image.tar" "$3" "$dir/workspace.tar" | sha256sum -c >&2
