#!/usr/bin/env bash
set -euo pipefail
TASK="$(cd "$(dirname "$0")" && pwd -P)"
[[ "$TASK" == "/Users/aoo/Code/Game/aoo/Server/engineering/local-dev/work/local-runtime/backend-min-runtime-b1" ]]
for svc in gateway hall account version; do
 label="com.aoo.bcg.local.backend-min-runtime-b1.$svc"; plist="$TASK/$svc.plist"; pidfile="$TASK/pids/$svc.pid"
 state="$(launchctl print "gui/$(id -u)/$label" 2>/dev/null)" || continue
 grep -Fq "path = $plist" <<<"$state" || exit 20
 pid="$(awk '/^[[:space:]]*pid = /{print $3; exit}' <<<"$state")"; [[ "$pid" =~ ^[0-9]+$ ]] || exit 21
 [[ "$(<"$pidfile")" == "$pid" ]] || exit 22
 launchctl bootout "gui/$(id -u)/$label"
done
