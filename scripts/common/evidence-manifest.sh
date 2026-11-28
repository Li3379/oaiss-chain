#!/usr/bin/env bash
# ============================================================================
# 证据清单（evidence manifest）—— 把"跑过"变成"git 能命中的事实"
#
# 为什么不用截图当证据：
#   ① PNG 不可 diff，审阅者看不到差异；
#   ② 实测同一脚本两次运行产出的 recovered.png **sha256 完全相同**（e6121064…），
#      图根本区分不了两次运行；
#   ③ 截图落点（.reports/、docs/证据归档/screenshots/）都被 .gitignore 忽略
#      （后者是被 .gitignore:123 的无锚点 `screenshots/` 顺带吞掉的），
#      于是"10 条断言全 PASS"在仓库里没有任何可 `git ls-files` 命中的痕迹。
#
# 做法：每次验收运行写一份 JSON 到**受跟踪**目录 docs/证据归档/manifests/，
# 记录：主题、时间、命令、退出码、断言数、失败数、关键事实、产物 sha256。
# 截图仍留本地（供人眼看），但"这次跑过什么、结果如何"以清单为准。
#
# 用法（source 后调用）：
#   source scripts/common/evidence-manifest.sh
#   write_evidence_manifest <topic> <exit> <assertions> <failed> '<json-object-keyfacts>'
# ============================================================================

write_evidence_manifest() {
    local topic="$1" exit_code="$2" assertions="$3" failed="$4" keyfacts="${5:-{}}"
    local root="${PROJECT_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
    local dir="$root/docs/证据归档/manifests"
    mkdir -p "$dir"
    local ts out
    ts="$(date +%Y%m%d-%H%M%S)"
    out="$dir/${topic}-${ts}.json"
    # 清单本身必须每次不同，否则它和截图犯同一个错
    {
        printf '{\n'
        printf '  "topic": "%s",\n' "$topic"
        printf '  "at": "%s",\n' "$(date -Iseconds)"
        printf '  "exit": %s,\n' "$exit_code"
        printf '  "assertions": %s,\n' "$assertions"
        printf '  "failed": %s,\n' "$failed"
        printf '  "host": "%s",\n' "$(hostname 2>/dev/null || echo unknown)"
        printf '  "keyFacts": %s\n' "$keyfacts"
        printf '}\n'
    } > "$out"
    printf '  [manifest] %s\n' "$out"
}
