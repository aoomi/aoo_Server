#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
MODE="${1:-}"
shift || true
# XML 5100 uses current32, not the legacy workbook/MySQL publisher below.
# Dispatch before the old SQL path acquires any locks or opens a database.
if [[ "$MODE" == local-5100-gate ]]; then
  exec python3 "$ROOT/engineering/local-dev/tool-inputs/local-5100-publication-gate.py" "$@"
fi
ENV_FILE="$ROOT/work/local-runtime/local-dev.env"
SQL_FILE="$(mktemp -t aoo-pdk-room-rules.XXXXXX.sql)"
LOCK_DIR="$ROOT/work/local-runtime/room-rules-publish.lock"
trap 'rm -f "$SQL_FILE"; rmdir "$LOCK_DIR" 2>/dev/null || true' EXIT

resolve_docker() {
  local candidate
  for candidate in "${AOO_DOCKER_BIN:-}" "$(command -v docker 2>/dev/null || true)" \
    /usr/local/bin/docker /opt/homebrew/bin/docker /Applications/Docker.app/Contents/Resources/bin/docker; do
    [[ -n "$candidate" && -x "$candidate" ]] && { printf '%s\n' "$candidate"; return 0; }
  done
  echo '本地规则发布找不到 Docker CLI，请启动 Docker Desktop 或设置 AOO_DOCKER_BIN' >&2
  return 1
}

acquire_lock() {
  mkdir -p "$(dirname "$LOCK_DIR")"
  mkdir "$LOCK_DIR" 2>/dev/null || { echo '房间规则发布正在执行，拒绝并发发布' >&2; exit 75; }
}

run_mysql() {
  if [[ "$MODE" == local || "$MODE" == diagnostic-stream ]]; then
    [[ -f "$ENV_FILE" ]] || { echo "缺少 $ENV_FILE" >&2; exit 2; }
    set -a; source "$ENV_FILE"; set +a
    local container="${AOO_LOCAL_MYSQL_CONTAINER:-aoo-mysql}" database="${AOO_LOCAL_MYSQL_DATABASE:-aoo_login_local}" user="${AOO_LOCAL_MYSQL_USER:-root}"
    local docker_bin
    docker_bin="$(resolve_docker)"
    "$docker_bin" exec -i -e MYSQL_PWD="${AOO_LOCAL_MYSQL_PASSWORD:?local MySQL password required}" "$container" mysql --default-character-set=utf8mb4 -u"$user" "$database" < "$SQL_FILE"
  else
    MYSQL_PWD="${AOO_RULE_DB_PASSWORD:?AOO_RULE_DB_PASSWORD required}" mysql --default-character-set=utf8mb4 -h "${AOO_RULE_DB_HOST:?AOO_RULE_DB_HOST required}" -P "${AOO_RULE_DB_PORT:-3306}" -u "${AOO_RULE_DB_USER:?AOO_RULE_DB_USER required}" "${AOO_RULE_DB_NAME:?AOO_RULE_DB_NAME required}" < "$SQL_FILE"
  fi
}

case "$MODE" in
  check) ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" validate ;;
  generate) ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" generate ;;
  preview) ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" preview ;;
  diagnostic-stream)
    [[ "${AOO_ROOM_RULE_DIAGNOSTIC_STREAM:-}" == 1 ]] || { echo 'diagnostic stream requires explicit opt-in' >&2; exit 2; }
    ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" diagnostic-stream > "$SQL_FILE"; run_mysql ;;
  local)
    acquire_lock
    ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" validate
    ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" generate >/dev/null
    ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" sql > "$SQL_FILE"
    run_mysql
    ;;
  production)
    [[ "${1:-}" == --play-version && -n "${2:-}" ]] || { echo '生产发布必须显式指定 --play-version <版本>' >&2; exit 2; }
    acquire_lock
    ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" validate
    ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" generate >/dev/null
    ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" sql "$2" > "$SQL_FILE"; run_mysql ;;
  rollback)
    [[ "${1:-}" =~ ^[0-9]+$ ]] || { echo '用法: publish-room-rules.sh rollback RELEASE_ID' >&2; exit 2; }
    ruby "$ROOT/engineering/release/tool-inputs/room-rules-publisher.rb" rollback-sql "$1" > "$SQL_FILE"; run_mysql ;;
  *) echo '用法: publish-room-rules.sh {preview|check|generate|local|production --play-version 1.0.0|rollback RELEASE_ID}' >&2; exit 2 ;;
esac
