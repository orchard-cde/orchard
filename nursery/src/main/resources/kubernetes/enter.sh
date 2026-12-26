#!/bin/sh
# usage: enter [-u user[:group]] [-w dir] [-e NAME=value]... command...
#
# Runs a command in a pod grove as its devcontainer config asks. Installed as /.orchard/enter.
# /.orchard/defaults sets orchard_user and orchard_workdir, and defines orchard_remote_env(), which
# exports and unsets remoteEnv. Names here start with orchard_ so as not to overwrite the container's.
#
# -P is internal: the PATH to restore after switching user, which su and PAM may reset.

. /.orchard/defaults

# The options are read but not shifted away: switching user passes all of "$@" on.
while getopts u:w:e:P: orchard_option; do
    case $orchard_option in
        u) orchard_user=$OPTARG ;;
        w) orchard_workdir=$OPTARG ;;
        P) PATH=$OPTARG ;;
        e) ;;
        *) exit 2 ;;
    esac
done

orchard_fail() {
    echo "enter: $*" >&2
    exit 126
}

orchard_name=${orchard_user%%:*}
orchard_login=
for orchard_key in name uid; do
    while IFS=: read -r orchard_n orchard_x orchard_u orchard_g orchard_x orchard_h orchard_s || [ -n "$orchard_n" ]; do
        case $orchard_key in
            name) [ "$orchard_n" = "$orchard_name" ] || continue ;;
            uid) [ "$orchard_u" = "$orchard_name" ] || continue ;;
        esac
        orchard_login=$orchard_n orchard_uid=$orchard_u orchard_gid=$orchard_g
        orchard_home=$orchard_h orchard_shell=$orchard_s
        break
    done </etc/passwd
    [ -z "$orchard_login" ] || break
done
[ -n "$orchard_login" ] || orchard_fail "no user $orchard_name in /etc/passwd"

orchard_primary=$orchard_gid
case $orchard_user in
    *:*)
        orchard_group=${orchard_user#*:}
        orchard_gid=
        while IFS=: read -r orchard_n orchard_x orchard_g orchard_x || [ -n "$orchard_n" ]; do
            if [ "$orchard_n" = "$orchard_group" ] || [ "$orchard_g" = "$orchard_group" ]; then
                orchard_gid=$orchard_g
                break
            fi
        done </etc/group
        if [ -z "$orchard_gid" ]; then
            case $orchard_group in
                '' | *[!0-9]*) orchard_fail "no group $orchard_group in /etc/group" ;;
            esac
            orchard_gid=$orchard_group
        fi
        ;;
esac

if [ "$(id -u)" != "$orchard_uid" ] || { [ "$orchard_gid" != "$orchard_primary" ] && [ "$(id -g)" != "$orchard_gid" ]; }; then
    if [ "$orchard_gid" = "$orchard_primary" ]; then
        # The shell runs this file as a script rather than through su -c, which in util-linux starts a
        # new session and so loses the terminal's job control.
        exec su -s /bin/sh -- "$orchard_login" "$0" -P "$PATH" "$@"
    fi
    # su cannot choose a group, and BusyBox's setpriv cannot change ids.
    case $(setpriv --help 2>&1) in
        *--regid*) exec setpriv --reuid="$orchard_uid" --regid="$orchard_gid" --init-groups "$0" "$@" ;;
    esac
    orchard_fail "running as $orchard_user needs util-linux setpriv, which this image lacks"
fi

export HOME="$orchard_home" USER="$orchard_login" LOGNAME="$orchard_login" SHELL="${orchard_shell:-/bin/sh}"
orchard_remote_env

# -e after remoteEnv, so that it wins.
OPTIND=1
while getopts u:w:e:P: orchard_option; do
    [ "$orchard_option" != e ] || export "$OPTARG"
done
shift $((OPTIND - 1))
[ $# -gt 0 ] || orchard_fail "no command"
cd -- "$orchard_workdir" || exit 126
exec "$@"
