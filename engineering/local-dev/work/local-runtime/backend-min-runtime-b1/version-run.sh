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
: "${AOO_LOCAL_VERSION_INTERNAL_TOKEN:?version internal token required}"
: "${AOO_LOCAL_VERSION_CLIENT_TOKEN:?version client token required}"
DB_URL="jdbc:mysql://127.0.0.1:13306/${MYSQL_DATABASE}?useUnicode=true&characterEncoding=UTF-8&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true"
echo "$$" > "$TASK/pids/version.pid"
exec env VERSION_DATABASE_URL="$DB_URL" VERSION_DATABASE_USER="$MYSQL_USER" VERSION_DATABASE_PASSWORD="$AOO_LOCAL_MYSQL_PASSWORD" VERSION_INTERNAL_TOKEN="$AOO_LOCAL_VERSION_INTERNAL_TOKEN" VERSION_CLIENT_TOKEN="$AOO_LOCAL_VERSION_CLIENT_TOKEN" VERSION_HTTP_PORT=8095 /Users/aoo/Library/Java/JavaVirtualMachines/jdk-25.jdk/Contents/Home/bin/java -Xms64m -Xmx256m -cp "$ROOT/build-only/temporary/local-runtime-classpath/bootstrap-20261120051201-17450/app.jar:$ROOT/build-only/temporary/local-runtime-classpath/bootstrap-20261120051201-17450/lib/*" com.aoo.bcg.bootstrap.BootstrapAPP version
