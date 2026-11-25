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
: "${AOO_LOCAL_ACCOUNT_OPERATOR_TOKEN:?account operator token required}"
: "${AOO_LOCAL_ACCOUNT_IDENTITY_SECOND_FACTOR_TOKEN:?account second factor token required}"
: "${AOO_LOCAL_ROOM_AUTHORITY_TOKEN:?room authority token required}"
DB_URL="jdbc:mysql://127.0.0.1:13306/${MYSQL_DATABASE}?useUnicode=true&characterEncoding=UTF-8&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true"
echo "$$" > "$TASK/pids/account.pid"
exec env ACCOUNT_DATABASE_URL="$DB_URL" ACCOUNT_DATABASE_USER="$MYSQL_USER" ACCOUNT_DATABASE_PASSWORD="$AOO_LOCAL_MYSQL_PASSWORD" ACCOUNT_OPERATOR_TOKEN="$AOO_LOCAL_ACCOUNT_OPERATOR_TOKEN" ACCOUNT_IDENTITY_SECOND_FACTOR_TOKEN="$AOO_LOCAL_ACCOUNT_IDENTITY_SECOND_FACTOR_TOKEN" ACCOUNT_REGISTRATION_EXPOSE_CODE=true ACCOUNT_GATEWAY_INTERNAL_URL=http://127.0.0.1:18080 ACCOUNT_GATEWAY_INTERNAL_TOKEN="$AOO_LOCAL_ROOM_AUTHORITY_TOKEN" ACCOUNT_HTTP_PORT=8096 /Users/aoo/Library/Java/JavaVirtualMachines/jdk-25.jdk/Contents/Home/bin/java -Xms64m -Xmx256m -cp "$ROOT/build-only/temporary/local-runtime-classpath/bootstrap-20261120050429-13488/app.jar:$ROOT/build-only/temporary/local-runtime-classpath/bootstrap-20261120050429-13488/lib/*" com.aoo.bcg.bootstrap.BootstrapAPP account
