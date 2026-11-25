#!/usr/bin/env bash
set -euo pipefail
TASK="$(cd "$(dirname "$0")" && pwd -P)"
"$TASK/status.sh" >/dev/null
check(){ local url="$1" expr="$2" body; body="$(curl --noproxy '*' -fsS --connect-timeout 2 --max-time 5 "$url")"; python3 -c 'import json,sys; d=json.loads(sys.stdin.read()); e=sys.argv[1].split(","); assert all(str(d.get(k))==v for k,v in (x.split("=",1) for x in e))' "$expr" <<<"$body"; }
check http://127.0.0.1:8095/health/version 'status=UP,persistence=jdbc,signingKeyCustody=external'
check http://127.0.0.1:8096/health/account 'status=UP,persistence=jdbc'
check http://127.0.0.1:8093/health/hall 'status=UP,persistence=jdbc,roomCreateSaga=UP,recordReplay=UP'
check http://127.0.0.1:8080/health/gateway 'status=ready,code=GATEWAY_READY'
set -a; source /Users/aoo/Code/Game/aoo/Server/work/local-runtime/local-dev.env; set +a
: "${AOO_LOCAL_ROOM_AUTHORITY_TOKEN:?room authority token required}"
token="$AOO_LOCAL_ROOM_AUTHORITY_TOKEN"
body="$(curl --noproxy '*' -fsS --connect-timeout 2 --max-time 5 -H "X-Aoo-Internal-Token: $token" http://127.0.0.1:18080/internal/v1/health/room-authority)"
unset token
python3 -c 'import json,sys; d=json.load(sys.stdin); assert d.get("status")=="ready" and d.get("code")=="ROOM_AUTHORITY_READY"' <<<"$body"
echo HEALTH_PASS
