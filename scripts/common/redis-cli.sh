#!/usr/bin/env bash
# ============================================================================
# Redis 访问小工具（source 使用）—— 只解决两件事：拿到密码、按库号执行命令
#
#   source "$PROJECT_ROOT/scripts/common/redis-cli.sh"
#   redis_cli 15 GET  login_fail:enterprise003
#   redis_cli 0  DEL  login_fail:__probe_ui__
#   redis_ttl 15 login_fail:enterprise003
#
# 为什么单独一个文件：oosiss-redis 是 `--requirepass` 启动的（docker-compose.yml:25），
# 裸 `redis-cli` 会返回 NOAUTH；而密码在 .env 里，任何要查 Redis 的脚本都得重复这段
# 读取+剥离 \r+加 -a 的逻辑。集中一处，避免每个脚本各写一份（DRY）。
#
# 注意：不 source .env（会执行文件内容并污染调用方环境），只逐行解析需要的键。
# ============================================================================

oaiss_redis_password() {
    if [[ -n "${REDIS_PASSWORD:-}" ]]; then
        printf '%s\n' "$REDIS_PASSWORD"
        return 0
    fi
    local root="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
    [[ -f "$root/.env" ]] || return 1
    local line pw=""
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line%$'\r'}"
        if [[ "$line" =~ ^REDIS_PASSWORD=(.*)$ ]]; then
            pw="${BASH_REMATCH[1]}"
            pw="${pw%\"}"; pw="${pw#\"}"
            pw="${pw%\'}"; pw="${pw#\'}"
            break
        fi
    done < "$root/.env"
    [[ -n "$pw" ]] || return 1
    printf '%s\n' "$pw"
}

# redis_cli <db> <redis-cli 参数...>
redis_cli() {
    local db="$1"; shift
    local pw
    pw="$(oaiss_redis_password)" || { echo "未读到 REDIS_PASSWORD" >&2; return 4; }
    # MSYS_NO_PATHCONV=1：Git Bash 会把 `captcha:xxx` 这类含冒号的参数当路径列表改写
    MSYS_NO_PATHCONV=1 docker exec "${REDIS_CONTAINER:-oaiss-redis}" redis-cli \
        -n "$db" -a "$pw" --no-auth-warning "$@" 2>/dev/null | tr -d '\r'
}

redis_ttl() {
    local db="$1" key="$2"
    redis_cli "$db" TTL "$key"
}
