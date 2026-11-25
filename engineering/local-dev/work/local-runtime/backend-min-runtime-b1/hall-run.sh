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
: "${AOO_LOCAL_HALL_AUTH_SECRET:?hall auth secret required}"
: "${AOO_LOCAL_HALL_INTERNAL_TOKEN:?hall internal token required}"
: "${AOO_LOCAL_INVITE_SIGNING_KEY:?invite signing key required}"
: "${AOO_LOCAL_INVITE_REFERRAL_TOKEN:?invite referral token required}"
: "${AOO_LOCAL_ROOM_AUTHORITY_TOKEN:?room authority token required}"
DB_URL="jdbc:mysql://127.0.0.1:13306/${MYSQL_DATABASE}?useUnicode=true&characterEncoding=UTF-8&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true"
echo "$$" > "$TASK/pids/hall.pid"
exec env HALL_DATABASE_URL="$DB_URL" HALL_DATABASE_USER="$MYSQL_USER" HALL_DATABASE_PASSWORD="$AOO_LOCAL_MYSQL_PASSWORD" HALL_AUTH_SECRET="$AOO_LOCAL_HALL_AUTH_SECRET" HALL_INTERNAL_TOKEN="$AOO_LOCAL_HALL_INTERNAL_TOKEN" HALL_HTTP_PORT=8093 INVITE_SIGNING_KEY="$AOO_LOCAL_INVITE_SIGNING_KEY" INVITE_REFERRAL_URL=http://127.0.0.1:8096 INVITE_REFERRAL_TOKEN="$AOO_LOCAL_INVITE_REFERRAL_TOKEN" HALL_ROOM_AUTHORITY_URL=http://127.0.0.1:18080 HALL_ROOM_AUTHORITY_TOKEN="$AOO_LOCAL_ROOM_AUTHORITY_TOKEN" /Users/aoo/Library/Java/JavaVirtualMachines/jdk-25.jdk/Contents/Home/bin/java -Xms64m -Xmx256m -cp "$ROOT/build-only/temporary/local-runtime-classpath/bootstrap-20261120050904-16034/app.jar:$ROOT/build-only/temporary/local-runtime-classpath/bootstrap-20261120050904-16034/lib/*" com.aoo.bcg.bootstrap.BootstrapAPP hall
