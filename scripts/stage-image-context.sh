#!/bin/sh
# Stage a built service jar into the image build context as dist/<service>/app.jar.
# Usage: scripts/stage-image-context.sh <service> <source-jar>
set -eu

if [ "$#" -ne 2 ]; then
  echo "usage: $0 <trellis|fence|gateway|trowel> <source-jar>" >&2
  exit 2
fi

service=$1
source_jar=$2

case "$service" in
  trellis|fence|gateway|trowel) ;;
  *)
    echo "error: unknown service '$service' (expected trellis, fence, gateway or trowel)" >&2
    exit 2
    ;;
esac

if [ ! -f "$source_jar" ]; then
  echo "error: source jar not found or not a regular file: $source_jar" >&2
  exit 1
fi

if [ -z "${SOURCE_DATE_EPOCH:-}" ]; then
  SOURCE_DATE_EPOCH=$(git log -1 --format=%ct)
  export SOURCE_DATE_EPOCH
fi

mkdir -p "dist/$service"
cp "$source_jar" "dist/$service/app.jar"
echo "staged $source_jar -> dist/$service/app.jar (SOURCE_DATE_EPOCH=$SOURCE_DATE_EPOCH)"
