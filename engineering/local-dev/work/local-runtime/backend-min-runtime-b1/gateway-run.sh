#!/usr/bin/env bash
set -euo pipefail
ROOT="/Users/aoo/Code/Game/aoo/Server"
TASK="$ROOT/engineering/local-dev/work/local-runtime/backend-min-runtime-b1"
ENV_FILE="$ROOT/work/local-runtime/local-dev.env"
[[ -f "$ENV_FILE" ]] || exit 2
set -a
source "$ENV_FILE"
set +a
MYSQL_DATABASE="${AOO_LOCAL_MYSQL_DATABASE:-aoo_login_local}"
MYSQL_USER="${AOO_LOCAL_MYSQL_USER:-root}"
: "${AOO_LOCAL_MYSQL_PASSWORD:?local MySQL password required}"
: "${AOO_LOCAL_ORIGINS:?gateway origins required}"
: "${AOO_LOCAL_HALL_INTERNAL_TOKEN:?hall internal token required}"
: "${AOO_LOCAL_MEDIA_ROOM_TOKEN:?media room token required}"
: "${AOO_LOCAL_ROOM_AUTHORITY_TOKEN:?room authority token required}"
DB_URL="jdbc:mysql://127.0.0.1:13306/${MYSQL_DATABASE}?useUnicode=true&characterEncoding=UTF-8&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true"
echo "$$" > "$TASK/pids/gateway.pid"
exec env JAVA_TOOL_OPTIONS=-Dio.netty.eventLoopThreads=4 GATEWAY_DATABASE_URL="$DB_URL" GATEWAY_DATABASE_USER="$MYSQL_USER" GATEWAY_DATABASE_PASSWORD="$AOO_LOCAL_MYSQL_PASSWORD" GATEWAY_OFFICIAL_ORIGINS="$AOO_LOCAL_ORIGINS" GATEWAY_ALLOW_INSECURE_LAN_PREVIEW=true GATEWAY_VERSION_URL=http://127.0.0.1:8095 GATEWAY_ACCOUNT_URL=http://127.0.0.1:8096 GATEWAY_HALL_URL=http://127.0.0.1:8093 HALL_INTERNAL_URL=http://127.0.0.1:8093 HALL_INTERNAL_TOKEN="$AOO_LOCAL_HALL_INTERNAL_TOKEN" GATEWAY_SOCIAL_URL=http://127.0.0.1:8097 GATEWAY_MEDIA_URL=http://127.0.0.1:8102 AOO_MEDIA_INTERNAL_URL=http://127.0.0.1:8102 AOO_MEDIA_ROOM_TOKEN="$AOO_LOCAL_MEDIA_ROOM_TOKEN" GATEWAY_INTERNAL_TOKEN="$AOO_LOCAL_ROOM_AUTHORITY_TOKEN" GATEWAY_INTERNAL_PORT=18080 GATEWAY_HTTP_PORT=8080 /Users/aoo/Library/Java/JavaVirtualMachines/jdk-25.jdk/Contents/Home/bin/java -Xms64m -Xmx256m -cp "$ROOT/build-only/temporary/local-runtime-classpath/bootstrap-20261120050938-16429/app.jar:$ROOT/build-only/temporary/local-runtime-classpath/bootstrap-20261120050938-16429/lib/*" com.aoo.bcg.gateway.GatewayApplication gateway
