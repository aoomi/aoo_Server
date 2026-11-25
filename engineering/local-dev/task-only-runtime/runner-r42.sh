#!/bin/bash
set -Eeuo pipefail
umask 077
HERE="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)"
PY="${R42_PYTHON_BIN:-/usr/bin/python3}"
CONTROL="$HERE/runtime-control-r42.py"
usage(){ echo 'usage: runner-r42.sh prepare PLAN ATTEMPT | {preflight|status|start|stop|cleanup|purge-data} CONFIG' >&2; exit 64; }
[[ -f "$CONTROL" && ! -L "$CONTROL" ]] || { echo '{"code":"CONTROL_MISSING","status":"BLOCKED"}' >&2; exit 20; }
action="${1:-}"
case "$action" in
 prepare) [[ $# -eq 3 ]]||usage; exec "$PY" "$CONTROL" prepare "$2" "$3";;
 preflight|status|start|stop|cleanup|purge-data) [[ $# -eq 2 ]]||usage; exec "$PY" "$CONTROL" "$action" "$2";;
 *) usage;;
esac
