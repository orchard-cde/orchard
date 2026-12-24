#!/bin/sh
# usage: unpack.sh <remote-user[:group]> [volume-mount-target]...
# Turns what fetch.sh downloaded into the grove volume at /v: rootfs/, workspace/ owned by the remote
# user, and mounts/<n> for the n-th target, counting from 0. Prints {"rootDirs":[...]}.
#
# The image is not trusted: nothing here may follow one of its links out of rootfs/.
set -eu

remote_user=$1
shift
dir=/tmp/orchard root=/v/rootfs

fail() {
    echo "unpack.sh: $*" >&2
    exit 1
}

# Sets $resolved to where $1, a path in the image, leads for a process rooted there: relative to $root
# with a leading slash, or empty for the root itself. Sets $climbed if the path tries to go above the
# root, which stays at the root. Fails on a loop of links.
resolve() {
    rest=$1 resolved= climbed= hops=0
    while [ -n "$rest" ]; do
        part=${rest%%/*}
        case $rest in
            */*) rest=${rest#*/} ;;
            *) rest= ;;
        esac
        case $part in
            '' | .) ;;
            ..)
                [ -n "$resolved" ] || climbed=1
                resolved=${resolved%/*}
                ;;
            *)
                if [ -L "$root$resolved/$part" ]; then
                    hops=$((hops + 1))
                    [ "$hops" -le 40 ] || return 1
                    link=$(readlink "$root$resolved/$part")
                    case $link in
                        /*) resolved= ;;
                    esac
                    rest=$link/$rest
                else
                    resolved=$resolved/$part
                fi
                ;;
        esac
    done
}

# Sets $file to the image's regular file at $1.
image_file() {
    resolve "$1" && [ -f "$root$resolved" ] || fail "the image has no file $1"
    file=$root$resolved
}

mkdir -p "$dir/layout"
tar -xf "$dir/image.tar" -C "$dir/layout"
rm "$dir/image.tar"
ref=$(umoci ls --layout "$dir/layout" | head -n 1)
umoci unpack --image "$dir/layout:$ref" /v/bundle >&2
mv /v/bundle/rootfs "$root"
rm -rf /v/bundle

# For enter and its defaults. Whatever the image put there, a link or a directory another user owns,
# would let it redirect or replace them.
rm -rf "$root/.orchard"
mkdir -m 755 "$root/.orchard"

name=${remote_user%%:*} uid= gid=
image_file /etc/passwd
for key in name uid; do
    while IFS=: read -r n x u g rest || [ -n "$n" ]; do
        case $key in
            name) [ "$n" = "$name" ] || continue ;;
            uid) [ "$u" = "$name" ] || continue ;;
        esac
        uid=$u gid=$g
        break
    done <"$file"
    [ -z "$uid" ] || break
done
[ -n "$uid" ] || fail "no user $name in the image's /etc/passwd"
case $remote_user in
    *:*)
        group=${remote_user#*:} gid=
        image_file /etc/group
        while IFS=: read -r n x g rest || [ -n "$n" ]; do
            if [ "$n" = "$group" ] || [ "$g" = "$group" ]; then
                gid=$g
                break
            fi
        done <"$file"
        if [ -z "$gid" ]; then
            case $group in
                '' | *[!0-9]*) fail "no group $group in the image's /etc/group" ;;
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
    case /$target/ in
        */../*) fail "mount target $target has '..' in it" ;;
    esac
    resolve "$target" || fail "mount target $target is a loop of links"
    if [ -d "$root$resolved" ]; then
        cp -a "$root$resolved" "/v/mounts/$n"
    else
        mkdir "/v/mounts/$n"
    fi
    n=$((n + 1))
done

list=
for entry in "$root"/* "$root"/.[!.]* "$root"/..?*; do
    name=${entry##*/}
    # Neither JSON as written here nor a mount path can hold these.
    case $name in
        *[[:cntrl:]:]*)
            echo "unpack.sh: leaving out a top-level name with a control character or ':'" >&2
            continue
            ;;
    esac
    if [ -L "$entry" ]; then
        # The kubelet refuses a subPath that leads out of the volume, so a link is made to name its
        # directory without going through other links. One that climbs above the root is left out.
        resolve "$name" && [ -z "$climbed" ] && [ -n "$resolved" ] && [ -d "$root$resolved" ] || continue
        ln -sfn ".$resolved" "$entry"
    fi
    [ -d "$entry" ] || continue
    name=$(printf '%s' "$name" | sed 's/[\\"]/\\&/g')
    list="$list${list:+,}\"$name\""
done
printf '{"rootDirs":[%s]}\n' "$list"
