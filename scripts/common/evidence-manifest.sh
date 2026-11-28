#!/usr/bin/env bash
# ============================================================================
# 证据清单（evidence manifest）—— 把"跑过"变成"git 能命中的事实"
#
# 为什么不用截图当证据：
#   ① PNG 不可 diff，审阅者看不到差异；
#   ② 实测同一脚本两次运行产出的 recovered.png **sha256 完全相同**（e6121064…），
#      图根本区分不了两次运行；
#   ③ 截图落点（.reports/ 等）被 .gitignore 忽略，"10 条断言全 PASS"在仓库里
#      没有任何可 `git ls-files` 命中的痕迹。
#
# 做法：每次验收运行写一份 JSON 到**受跟踪**目录 docs/证据归档/manifests/，
# 记录：主题、时间、退出码、断言数、失败数、关键事实、以及要留存的产物 sha256。
#
# 用法（source 后调用）：
#   source scripts/common/evidence-manifest.sh
#   write_evidence_manifest <topic> <exit> <assertions> <failed> '<json-keyfacts>' [证据文件…]
#
# 历史教训（2026-11-29，两次踩在同一处）：
#   ① 原先用 printf 手拼 JSON；② 更隐蔽的是 `local keyfacts="${5:-{}}"` ——
#      bash 把 `:-` 后面的 `{}}` 解析成「默认值 {} 」+ 一个字面 `}`，**即使 $5 已提供
#      也会给值尾部粘一个 `}`**。于是 3 份 login-3state 清单在磁盘上是非法 JSON，
#      而没有任何解析器读过它们，所以没人发现（evidence-manifest-verify.mjs 上线才报）。
#   现在：keyFacts 用 `${5-}` 取原值、由 node 生成 JSON 并在写完后立即 JSON.parse 自校验，
#   写坏就删文件并返回非零——不再可能静默产出一份读不出来的「证据」。
# ============================================================================

write_evidence_manifest() {
    local topic="$1" exit_code="$2" assertions="$3" failed="$4"
    local keyfacts="${5-}"
    [[ -n "$keyfacts" ]] || keyfacts='{}'
    shift 5 2>/dev/null || shift $#
    local files=("$@")
    local root="${PROJECT_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
    local dir="$root/docs/证据归档/manifests"
    mkdir -p "$dir"
    local ts out
    ts="$(date +%Y%m%d-%H%M%S)"
    out="$dir/${topic}-${ts}.json"

    # 证据文件 → {仓库相对路径: sha256}
    local files_json="{}"
    if (( ${#files[@]} > 0 )); then
        files_json="$(cd "$root" && printf '%s\n' "${files[@]}" | node -e '
const fs = require("fs"), crypto = require("crypto");
const out = {};
for (const line of fs.readFileSync(0, "utf8").split("\n").filter(Boolean)) {
  try { out[line] = crypto.createHash("sha256").update(fs.readFileSync(line)).digest("hex"); }
  catch { console.error(`  [manifest] 证据文件不可读，未计入：${line}`); }
}
process.stdout.write(JSON.stringify(out));
')"
    fi

    MANIFEST_OUT="$out" MANIFEST_TOPIC="$topic" MANIFEST_AT="$(date -Iseconds)" \
    MANIFEST_EXIT="$exit_code" MANIFEST_ASSERTIONS="$assertions" MANIFEST_FAILED="$failed" \
    MANIFEST_HOST="$(hostname 2>/dev/null || echo unknown)" \
    MANIFEST_KEYFACTS="$keyfacts" MANIFEST_FILES="$files_json" node -e '
const fs = require("fs");
const e = process.env;
const obj = {
  topic: e.MANIFEST_TOPIC,
  at: e.MANIFEST_AT,
  exit: Number(e.MANIFEST_EXIT),
  assertions: Number(e.MANIFEST_ASSERTIONS),
  failed: Number(e.MANIFEST_FAILED),
  host: e.MANIFEST_HOST,
  keyFacts: JSON.parse(e.MANIFEST_KEYFACTS),
};
const files = JSON.parse(e.MANIFEST_FILES || "{}");
if (Object.keys(files).length > 0) obj.files = files;
fs.writeFileSync(e.MANIFEST_OUT, JSON.stringify(obj, null, 2) + "\n");
JSON.parse(fs.readFileSync(e.MANIFEST_OUT, "utf8"));
' || {
        rm -f "$out"
        echo "✗ 证据清单生成失败（keyFacts 不是合法 JSON？）：$out" >&2
        return 1
    }

    printf '  [manifest] %s\n' "$out"
}
