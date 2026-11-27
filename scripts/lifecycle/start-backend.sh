#!/usr/bin/env bash
# OAISS CHAIN - 后端启动脚本
# 用法: ./scripts/start-backend.sh [选项]
#   --with-fabric    使用 local,fabric profiles
#   --port <端口>    覆盖默认 server.port，便于并行验证不同 profile

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

WITH_FABRIC=false
SERVER_PORT=""
NO_CAPTCHA=false

while [[ $# -gt 0 ]]; do
    case "$1" in
        --with-fabric)
            WITH_FABRIC=true
            shift
            ;;
        --no-captcha)
            NO_CAPTCHA=true
            shift
            ;;
        --port)
            if [[ $# -lt 2 ]]; then
                echo "缺少 --port 的端口值"
                exit 1
            fi
            SERVER_PORT="$2"
            shift 2
            ;;
        *)
            echo "未知参数: $1"
            exit 1
            ;;
    esac
done

if [[ -f "$PROJECT_ROOT/.env" ]]; then
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line%$'\r'}"
        if [[ -n "$line" && ! "$line" =~ ^[[:space:]]*# && "$line" =~ ^([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
            export "${BASH_REMATCH[1]}=${BASH_REMATCH[2]}"
        fi
    done < "$PROJECT_ROOT/.env"
fi

if [[ "$WITH_FABRIC" == true ]]; then
    export SPRING_PROFILES_ACTIVE=local,fabric
    SPRING_ARGS=(-Dspring-boot.run.profiles=local,fabric)
else
    # 不带 --with-fabric 时没有 fabric profile，SecurityStartupValidator 会按
    # 「全真」原则拒绝启动（MockBlockchainService 曾伪造 tx_mock_ 哈希写进库）。
    export SPRING_PROFILES_ACTIVE=local
    SPRING_ARGS=(-Dspring-boot.run.profiles=local)

    if [[ "${OAISS_ALLOW_MOCK_CHAIN:-false}" != "true" ]]; then
        echo
        echo "⚠  未指定 --with-fabric：本次启动将没有 'fabric' profile。"
        echo "   后端会拒绝启动（SecurityStartupValidator 防止伪造链上存证）。"
        echo
        echo "   选择一（推荐，真实存证）："
        echo "     ./scripts/start-backend.sh --with-fabric"
        echo "   选择二（纯业务调试，不上链）："
        echo "     OAISS_ALLOW_MOCK_CHAIN=true ./scripts/start-backend.sh"
        echo "     （该模式不产出任何 txHash，报告停留「审核通过」）"
        echo
        exit 1
    fi
fi

if [[ "$NO_CAPTCHA" == true ]]; then
    export SECURITY_CAPTCHA_ENABLED=false
    SPRING_ARGS+=(-Dapp.security.captcha.enabled=false)
fi

if [[ -n "$SERVER_PORT" ]]; then
    SPRING_ARGS+=("-Dspring-boot.run.arguments=--server.port=${SERVER_PORT}")
fi

echo
echo "========================================"
echo " OAISS CHAIN Backend"
echo " Profiles: $SPRING_PROFILES_ACTIVE"
if [[ -n "$SERVER_PORT" ]]; then
    echo " Port: $SERVER_PORT"
fi
echo "========================================"
echo

# ── JAVA_HOME 归一 ──────────────────────────────────────────────────────────
# 症状（2026-11-27 真实发生）：日志里只有上面这段 banner，紧跟两行
#   The JAVA_HOME environment variable is not defined correctly,
#   this environment variable is needed to run this program.
# 然后进程立即退出。调用方（如 scripts/api/phase22-resubmit-chain.sh）等满 180 秒
# 后报「未出现 Started OaissChainApplication」并以退出码 4 结束——
# 看起来像后端启动失败，实际 Spring Boot 连编译都没开始。
#
# 根因在 Maven 3.8 的 `mvn` POSIX 启动脚本，不在本项目代码：
#   · MinGW 分支会先 `cd "$JAVA_HOME"` 规范化路径，然后要求 "$JAVA_HOME/bin/java" 可执行；
#   · JAVA_HOME 若指向 JDK 的 **bin 目录本身**（.../jdk-17/bin）、
#   · 或带尾随 CR/空白（本脚本会把 .env 逐行 export，行尾 \r 很容易进到值里），
#   · 或是一个 bash 解析不了的 Windows 路径（如含空格），
#   ／bin/java 就取不到 → mvn 立即 exit 1。
#
# 处理顺序：① 原值可用就用原值（不覆盖用户正确配置）；② 若值是 bin 目录，取其父目录；
# ③ 退回 PATH 上 java 所在 JDK 根（等价于 mvn 在 JAVA_HOME 未设置时的行为）。
# 只有真的改动了才打印一行说明，便于对照日志。
normalize_java_home() {
    local candidate="${JAVA_HOME:-}"
    # 去 CR 与尾随空白：.env 逐行 export 时 \r 会被带进值里
    candidate="$(printf '%s' "$candidate" | tr -d '\r' | sed -e 's/[[:space:]]*$//')"

    if [[ -n "$candidate" && -x "$candidate/bin/java" ]]; then
        export JAVA_HOME="$candidate"
        return 0
    fi

    # 值是 JDK 的 bin 目录本身
    if [[ -n "$candidate" && -x "$candidate/java" ]]; then
        local parent
        parent="$(cd "$candidate/.." 2>/dev/null && pwd)"
        if [[ -n "$parent" && -x "$parent/bin/java" ]]; then
            export JAVA_HOME="$parent"
            echo "  [env] JAVA_HOME 原值指向 bin 目录，已归一为 $JAVA_HOME"
            return 0
        fi
    fi

    # 退回 PATH 上的 java 所在 JDK 根
    local java_path java_bin java_root
    java_path="$(command -v java 2>/dev/null || true)"
    if [[ -n "$java_path" ]]; then
        java_bin="$(cd "$(dirname "$java_path")" 2>/dev/null && pwd)"
        java_root="$(cd "${java_bin:-/nonexistent}/.." 2>/dev/null && pwd)"
        if [[ -n "$java_root" && -x "$java_root/bin/java" ]]; then
            if [[ -n "$candidate" && "$candidate" != "$java_root" ]]; then
                echo "  [env] JAVA_HOME='$candidate' 无法用于 Maven，改用 PATH 上 java 所在的 $java_root"
            fi
            export JAVA_HOME="$java_root"
            return 0
        fi
    fi

    # 都失败：不改原值，让 mvn 自己报错，并给出可执行的下一步
    echo "  [env] 警告：找不到可用的 JAVA_HOME（当前值：'${JAVA_HOME:-<未设置>}'），mvn 可能无法启动。" >&2
    echo "        请把 JAVA_HOME 指向 JDK 根目录（其下应有 bin/java），而不是 bin 目录本身。" >&2
    return 1
}
normalize_java_home || true

cd "$PROJECT_ROOT/oaiss-chain-backend"
exec mvn spring-boot:run "${SPRING_ARGS[@]}"
