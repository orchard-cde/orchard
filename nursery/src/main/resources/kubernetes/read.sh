#!/bin/sh
# usage: read.sh <workspace> <file>
# Prints <file> if, after following its links, it is a regular file inside <workspace>: at most 1 MiB and
# one byte more, which tells the caller that the file is too large. Prints nothing otherwise.
set -eu

root=$(realpath -e -- "$1")
file=$(realpath -e -- "$2" 2>/dev/null) || exit 0
case $file in
    "$root"/*) [ ! -f "$file" ] || head -c 1048577 -- "$file" ;;
esac
