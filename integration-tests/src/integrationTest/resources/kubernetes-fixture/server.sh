#!/bin/sh
# Makes /srv/fixture.git from /fixture, one branch per directory, and serves it.
set -eu
git init -q --bare /srv/fixture.git
for branch in main dind compose devfile; do
    mkdir -p "/tmp/$branch"
    # -L: a ConfigMap's files are links.
    cp -RL "/fixture/$branch/." "/tmp/$branch"
    git -C "/tmp/$branch" init -q -b "$branch"
    git -C "/tmp/$branch" add -A
    git -C "/tmp/$branch" -c user.name=e2e -c user.email=e2e@example.invalid commit -qm fixture
    git -C "/tmp/$branch" push -q /srv/fixture.git "$branch"
done
exec node /fixture/server.js
