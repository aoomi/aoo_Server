#!/usr/bin/env bash
set -euo pipefail
TASK="$(cd "$(dirname "$0")" && pwd -P)"
[[ "$TASK" == "/Users/aoo/Code/Game/aoo/Server/engineering/local-dev/work/local-runtime/backend-min-runtime-b1" ]]
for svc in version account hall gateway; do
  label="com.aoo.bcg.local.backend-min-runtime-b1.$svc"; plist="$TASK/$svc.plist"; pidfile="$TASK/pids/$svc.pid"
  state="$(launchctl print "gui/$(id -u)/$label" 2>/dev/null)" || { echo "$svc STOPPED"; continue; }
  grep -Fq "path = $plist" <<<"$state" || exit 20
  pid="$(awk '/^[[:space:]]*pid = /{print $3; exit}' <<<"$state")"; [[ "$pid" =~ ^[0-9]+$ ]]
  [[ "$(<"$pidfile")" == "$pid" ]]
  argv="$(ps -p "$pid" -o command=)"; [[ "$argv" == *"backend-min-runtime-b1"* || "$argv" == *"bootstrap-20261120"* ]]
  echo "$svc RUNNING pid=$pid"
done
