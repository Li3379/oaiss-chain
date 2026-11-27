#!/usr/bin/env bash
# ============================================================================
# AC-1：存量碳报告 signature_key_id 回填（默认 dry-run）
#
# 为什么是 Java 工具而不是纯 SQL / Python：
#   判定是 RSA 验签。用 SQL 做不了；用 Python/openssl 复刻 signaturePayload
#   就是第二份载荷实现——CarbonService 的 D-19-01/D-19-02 规则再动一次，
#   回填就会静默错，而症状是「15 份全部未命中」，看起来像数据问题。
#   所以本脚本只负责取参/建 classpath/转发，验签与载荷都复用生产代码：
#     com.oaiss.chain.util.SignaturePayloads
#     com.oaiss.chain.service.DigitalSignatureService#findMatchingKeys
#
# 不重签（口径 4）由代码形状保证：
#   - 工具从不在 SELECT 里取 private_key，物理上无法签名
#   - 全工具只有一条 UPDATE（带 IS NULL + BINARY signature_data 条件）
#   - 不调用 signReport
#
# 用法：
#   bash scripts/db/backfill-signature-key-id.sh                  # dry-run（默认）
#   bash scripts/db/backfill-signature-key-id.sh --apply          # 真写
#   bash scripts/db/backfill-signature-key-id.sh --verify-mode=traverse
#   bash scripts/db/backfill-signature-key-id.sh --apply --strict
#
# 参数（与 Java 工具同义，本脚本只做转发）：
#   --dry-run（默认） / --apply
#   --verify-mode=keyid|traverse|both  默认 both
#   --report=<csv 路径>                默认 .reports/backfill-signature-key-id-<UTC>.csv
#   --strict                          apply 后仍有未命中/歧义/冲突 → 退出码 3
#
# 数据库连接：读 DB_HOST / DB_PORT / DB_NAME / DB_USERNAME / DB_PASSWORD
#   （.env.example:14-18）。docker-compose 已把 MySQL 发布到 127.0.0.1:3306，
#   宿主机直连即可，不需要把 JVM 塞进容器里。
#
# 退出码：0 正常 / 2 参数错误 / 3 --strict 下有遗留 / 4 运行失败（含 V4 未执行）
# ============================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"

MODE="--dry-run"
PASSTHROUGH=()

for arg in "$@"; do
    case "$arg" in
        --apply)
            MODE="--apply"
            ;;
        --dry-run)
            MODE="--dry-run"
            ;;
        --strict|--verify-mode=*|--report=*|--jdbc-url=*|--host=*|--port=*|--db=*|--user=*|--password=*|--help|-h)
            PASSTHROUGH+=("$arg")
            ;;
        *)
            echo "未知参数: $arg" >&2
            echo "可用：--dry-run（默认） --apply --verify-mode=keyid|traverse|both --report=<csv> --strict" >&2
            exit 2
            ;;
    esac
done

echo "=========================================="
echo " AC-1 signature_key_id 回填（mode=$MODE）"
echo "=========================================="

# ---- 1) 编译（失败即停：不要用上一次的 class 文件做判定）----
echo "[1/3] 编译后端…"
mvn -q -B -pl oaiss-chain-backend -DskipTests compile

# ---- 2) 解析运行期 classpath（不新增 pom 插件、不改任何配置文件）----
# -pl 下 mdep.outputFile 相对于模块目录，所以写 target/...，落在 oaiss-chain-backend/target/
CP_FILE="oaiss-chain-backend/target/backfill-cp.txt"
echo "[2/3] 解析依赖 classpath…"
mvn -q -B -pl oaiss-chain-backend dependency:build-classpath \
    -Dmdep.outputFile=target/backfill-cp.txt -Dmdep.includeScope=runtime

if [ ! -f "$CP_FILE" ]; then
    echo "无法生成 classpath 文件: $CP_FILE" >&2
    exit 4
fi

DEP_CP="$(cat "$CP_FILE")"
case "$(uname -s)" in
    CYGWIN*|MINGW*|MSYS*) SEP=";" ;;
    *)                    SEP=":" ;;
esac
RUN_CP="oaiss-chain-backend/target/classes${SEP}${DEP_CP}"

# ---- 3) 转发给 Java 工具 ----
echo "[3/3] 执行判定（Java 工具；验签与载荷复用生产代码）…"
echo
set +e
java -cp "$RUN_CP" com.oaiss.chain.tools.SignatureKeyBackfill "$MODE" "${PASSTHROUGH[@]+"${PASSTHROUGH[@]}"}"
RC=$?
set -e
echo
echo "退出码: $RC"
exit "$RC"
