#!/bin/sh
# usage: unpack.sh <remote-user[:group]> [volume-mount-target]...
# Turns what fetch.sh downloaded into the grove volume at /v: rootfs/, workspace/ owned by the remote
# user, and mounts/<n> for the n-th target, counting from 0. Prints {"rootDirs":[...]}.
set -eu

remote_user=$1
shift
dir=/tmp/orchard root=/v/rootfs

mkdir -p "$dir/layout"
tar -xf "$dir/image.tar" -C "$dir/layout"
rm "$dir/image.tar"
ref=$(umoci ls --layout "$dir/layout" | head -n 1)
umoci unpack --image "$dir/layout:$ref" /v/bundle >&2
mv /v/bundle/rootfs "$root"
rm -rf /v/bundle

name=${remote_user%%:*} uid= gid=
for key in name uid; do
    while IFS=: read -r n x u g rest; do
        case $key in
            name) [ "$n" = "$name" ] || continue ;;
            uid) [ "$u" = "$name" ] || continue ;;
        esac
        uid=$u gid=$g
        break
    done <"$root/etc/passwd"
    [ -z "$uid" ] || break
done
[ -n "$uid" ] || { echo "unpack.sh: no user $name in the image's /etc/passwd" >&2; exit 1; }
case $remote_user in
    *:*)
        group=${remote_user#*:} gid=
        while IFS=: read -r n x g rest; do
            if [ "$n" = "$group" ] || [ "$g" = "$group" ]; then
                gid=$g
                break
            fi
        done <"$root/etc/group"
        if [ -z "$gid" ]; then
            case $group in
                '' | *[!0-9]*) echo "unpack.sh: no group $group in the image's /etc/group" >&2; exit 1 ;;
            esac
            gid=$group
        fi
        ;;
esac

mkdir /v/workspace
tar -xf "$dir/workspace.tar" -C /v/workspace
chown -R "$uid:$gid" /v/workspace

# Like a new named volume, a mount source starts with what the image has at its target.
mkdir /v/mounts
n=0
for target in "$@"; do
    if [ -d "$root/$target" ] && [ ! -L "$root/$target" ]; then
        cp -a "$root/$target" "/v/mounts/$n"
    else
        mkdir "/v/mounts/$n"
    fi
    n=$((n + 1))
done

# For enter and its defaults, and here so that it is listed below.
mkdir -p "$root/.orchard"

list=
for entry in "$root"/* "$root"/.[!.]* "$root"/..?*; do
    if [ -L "$entry" ]; then
        # A subPath mount must resolve inside the volume, so an absolute link is made relative.
        link=$(readlink "$entry")
        case $link in
            /*) ln -sfn ".$link" "$entry" ;;
        esac
    fi
    # A link that leads to no directory cannot be mounted as one.
    [ -d "$entry" ] || continue
    name=$(printf '%s' "${entry##*/}" | sed 's/[\\"]/\\&/g')
    list="$list${list:+,}\"$name\""
done
printf '{"rootDirs":[%s]}\n' "$list"
