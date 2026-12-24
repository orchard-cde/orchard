#!/bin/sh
# usage: place.sh <copy> <path>
# Writes standard input to <path>, relative to <copy>, a throwaway copy of a repository, without writing
# through any of the repository's links: a linked directory on the way is replaced by a real one holding
# what the link led to, if that was inside the copy.
set -eu

case /$2/ in
    //* | */../*) echo "not a path inside the copy: $2" >&2; exit 1 ;;
esac
root=$(realpath -e -- "$1")
dir=$root
rest=$2
while [ "$rest" != "${rest#*/}" ]; do
    dir=$dir/${rest%%/*}
    rest=${rest#*/}
    if [ -L "$dir" ]; then
        target=$(realpath -e -- "$dir" 2>/dev/null) || target=
        rm -- "$dir"
        mkdir -- "$dir"
        case $dir/ in
            # A link to one of its own parents cannot be copied into itself.
            "$target"/*) ;;
            *)
                case $target in
                    "$root"/*) [ ! -d "$target" ] || cp -a -- "$target/." "$dir/" ;;
                esac
                ;;
        esac
    else
        mkdir -p -- "$dir"
    fi
done
rm -f -- "$dir/$rest"
cat >"$dir/$rest"
