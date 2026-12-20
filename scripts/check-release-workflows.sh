#!/usr/bin/env bash
set -euo pipefail
rel=.github/workflows/release.yml
img=.github/workflows/images.yml
grep -Fq "needs: [build, images]" "$rel"
grep -Fq "'v[0-9]+.[0-9]+.[0-9]+'" "$rel"
grep -Fq -- "-PreleaseVersion=\${GITHUB_REF_NAME#v}" "$img"
echo "release workflows: all checks passed"
