#!/bin/sh
# usage: unpack.sh <remote-user[:group]> <container-user[:group]> [volume-mount-target]...
# Turns what fetch.sh downloaded into the grove volume at /v: rootfs/, workspace/ owned by the remote
# user, and mounts/<n> for the n-th target, counting from 0. Prints {"rootDirs":[...]}.
# A user given as a number that the image's /etc/passwd does not list is added to it, as docker runs one:
# in group 0 unless a group is named, with / as its home.
#
# The image is not trusted: nothing here may follow one of its links out of rootfs/.
set -eu

remote_user=$1 container_user=$2
shift 2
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

# Sets $gid to the id of the image's group $1, a name or a number.
group_id() {
    gid=
    if resolve /etc/group && [ -f "$root$resolved" ]; then
        while IFS=: read -r n x g rest || [ -n "$n" ]; do
            if [ "$n" = "$1" ] || [ "$g" = "$1" ]; then
                gid=$g
                break
            fi
        done <"$root$resolved"
    fi
    if [ -z "$gid" ]; then
        case $1 in
            '' | *[!0-9]*) fail "no group $1 in the image's /etc/group" ;;
        esac
        gid=$1
    fi
}

# Sets $uid and $gid to those of $1, user[:group].
user_ids() {
    name=${1%%:*} group= uid= gid=
    case $1 in
        *:*)
            group_id "${1#*:}"
            group=$gid gid=
            ;;
    esac
    resolve /etc/passwd || fail "the image's /etc/passwd is a loop of links"
    # No part of this path is a link, so reading and replacing it stays in the image.
    file=$root$resolved
    if [ -f "$file" ]; then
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
    fi
    if [ -z "$uid" ]; then
        case $name in
            '' | *[!0-9]*) fail "no user $name in the image's /etc/passwd" ;;
        esac
        uid=$name gid=${group:-0}
        add_user "$file"
    fi
    [ -z "$group" ] || gid=$group
}

# Lists $uid and $gid in the passwd file $1, which has no links on its path. A new file replaces it.
add_user() {
    [ ! -e "$1" ] || [ -f "$1" ] || fail "the image's /etc/passwd is not a regular file"
    mkdir -p "${1%/*}"
    new=$root/.orchard/passwd
    if [ -f "$1" ]; then
        cp -p "$1" "$new"
    else
        : >"$new"
        chmod 644 "$new"
    fi
    [ ! -s "$new" ] || [ -z "$(tail -c 1 "$new")" ] || echo >>"$new"
    # Not 'x', for which PAM would want a shadow entry.
    echo "orchard-$uid:*:$uid:$gid::/:/bin/sh" >>"$new"
    mv "$new" "$1"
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

user_ids "$remote_user"
owner=$uid:$gid
user_ids "$container_user"

mkdir /v/workspace
tar -xf "$dir/workspace.tar" -C /v/workspace
chown -R "$owner" /v/workspace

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
