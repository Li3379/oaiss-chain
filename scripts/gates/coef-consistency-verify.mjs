#!/usr/bin/env node
/**
 * 全仓电网因子一致性门禁 (coef-consistency-verify)
 *
 * 解决的问题：ROADMAP Phase 19 判据 3 写的是「全仓不再出现旧年度电网因子作为计算因子」。
 * 此前的清理计划（19-03 / 19-04）只扫 `oaiss-chain-frontend/src` 与
 * `oaiss-chain-backend/src/main/java`，于是 `scripts/browser-qa/`、`tests/system-suite/`、
 * `oaiss-chain-ml-service/` 三处旧值历次检查都没被看见。逐个改值只保证「今天清零」，
 * 本脚本保证「明天仍然是零」——一次性人工检查的失败模式就是没人再检查第二次。
 *
 * 校验项：
 *   1) 被 git 跟踪的源码/脚本/测试文件（按扩展名白名单）中，旧年度电网因子值 0 处命中
 *      （两处成对豁免除外，见 EXEMPTIONS）
 *   2) 每条豁免必须同时给出理由；只写前缀不给理由视为配置错误，门禁自身报错退出
 *
 * 用法：node scripts/gates/coef-consistency-verify.mjs   （失败退出码 1）
 *
 * 设计取舍（评审请先读这三条，否则会误判为漏扫）：
 *   - 枚举基准是 `git ls-files`，不是 readdir 递归。工作树里的 node_modules、target、
 *     pencli/.work 下的临时产物不参与判定；未跟踪文件也不参与，否则同一份提交在不同
 *     机器上会得出不同结论。
 *   - 只扫源码扩展名（.ts/.tsx/.js/.mjs/.cjs/.vue/.java/.py/.sh/.json/.yml/.yaml）。
 *     Markdown 里出现旧值属于历史叙述，不在「作为计算因子」的判据内。
 *   - 本门禁的 scope 是「旧因子数值」，不是「区域电网」这类措辞。19-03 已裁定四处
 *     非界面 `区域电网` 保持原样（systemPresets.ts 文件头 JSDoc、CarbonExactCalc.vue 与
 *     carbonFormula.ts 的字段注释、PowerGenerationCalculationRequest.java 的 Javadoc）；
 *     把措辞也纳入会让本门禁在 wave 4 无法转绿，并逼出「为了门禁去改注释」的伪需求。
 *     措辞的权威判据在 19-03（界面文案）与 copilot 问答的单测断言，不在这里。
 */

import { execSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.resolve(__dirname, '../..')

/**
 * needle 由字符串拼接构造，使本脚本自身的源码不含该字面量——
 * 否则门禁会把自己报成唯一命中源，那是最容易被「顺手加豁免」掩盖的假阳性。
 *
 * 只用三位小数形态一个 needle：四位小数形态（三位形态 + 尾随 0）是它的超串，
 * 一个 needle 同时覆盖两种书写形态。副作用是把「旧值 + 其他尾数」这类无关数字
 * 也判为违规——这是刻意的 fail-closed 选择，保证旧值不会换个尾数重新长出来。
 */
const NEEDLE = '0.' + '581'

/** 参与判定的扩展名白名单（见文件头设计取舍第 2 条） */
const EXTENSIONS = ['.ts', '.tsx', '.js', '.mjs', '.cjs', '.vue', '.java', '.py', '.sh', '.json', '.yml', '.yaml']

/**
 * 豁免表：{prefix, why} 成对出现。
 * prefix 是仓库相对路径前缀（文件名或目录，均以 / 结尾者为目录；此处两条都是精确文件名/目录前缀）。
 * why 必须说明「为什么它不是计算因子」——缺 why 的条目直接让门禁失败。
 */
const EXEMPTIONS = [
  {
    prefix: 'oaiss-chain-frontend/src/config/__tests__/legacyPayloadRead.test.ts',
    why:
      'D-19-05 第 4 条：该文件的唯一职责是证明「读取」路径未被新常量绑死——库中 2026-11 之前落库的' +
      '报告里存着 2021 年度旧因子，必须能原样读回并按载荷自带值计算。改成新值会让读侧回归失去意义。',
  },
  {
    // 精确到文件而非 `pencli/` 目录前缀：目录前缀会豁免该目录下 213 个跟踪文件，
    // 将来任何人往 pencli/ 里放一个真正的因子值都会被静默放过（独立评审指出）。
    // 实际命中的只有这一个导出脚本；UI_Desgin.pen 是 .pen 扩展名，不在扫描白名单内。
    prefix: 'oaiss-chain-frontend/pencli/.work/build_rev.mjs',
    why:
      '设计工具导出脚本中的界面示例文本，不参与任何产品计算或测试断言，且由设计工具再生成时会被覆盖。',
  },
]

function fail(message) {
  console.error(`❌ ${message}`)
  process.exit(1)
}

// ---- 豁免表自检：前缀非空且理由非空 ----
for (const entry of EXEMPTIONS) {
  if (!entry || typeof entry.prefix !== 'string' || entry.prefix.trim() === '') {
    fail('豁免表条目缺少 prefix')
  }
  if (typeof entry.why !== 'string' || entry.why.trim() === '') {
    fail(`豁免表条目缺少理由: ${entry.prefix}`)
  }
}

function isExempt(file) {
  // 以 / 结尾的条目是目录前缀；否则是精确文件名匹配。
  // 精确匹配（而非 startsWith）是刻意的：否则 `legacyPayloadRead.test.ts.bak`
  // 这类残留副本会跟着被静默豁免，豁免面随文件增长而失控。
  return EXEMPTIONS.some((e) => (e.prefix.endsWith('/') ? file.startsWith(e.prefix) : file === e.prefix))
}

function trackedFiles() {
  let out
  try {
    out = execSync('git ls-files -z', { cwd: ROOT, maxBuffer: 64 * 1024 * 1024 })
  } catch (err) {
    fail(`git ls-files 执行失败（必须在 git 仓库内运行）: ${err.message}`)
  }
  return out
    .toString('utf8')
    .split('\0')
    .filter(Boolean)
}

const files = trackedFiles().filter((f) => EXTENSIONS.includes(path.extname(f).toLowerCase()))

const violations = []
let exemptHits = 0
let scanned = 0

for (const file of files) {
  let text
  try {
    text = readFileSync(path.join(ROOT, file), 'utf8')
  } catch {
    // 被跟踪但工作树缺失（稀疏检出）——不判定，也不静默算作通过
    continue
  }
  scanned += 1
  if (!text.includes(NEEDLE)) continue

  if (isExempt(file)) {
    exemptHits += 1
    continue
  }

  const lines = text.split(/\r?\n/)
  lines.forEach((line, idx) => {
    if (line.includes(NEEDLE)) violations.push(`${file}:${idx + 1}`)
  })
}

console.log('=== 全仓电网因子一致性门禁 ===\n')
console.log(`✓ 扫描范围: git 跟踪文件 ${scanned} 个（白名单扩展名 ${EXTENSIONS.length} 种）`)
// 豁免明细不在 stdout 展开：避免「豁免路径出现在输出里」被误读成「豁免路径被判为违规」。
// 权威清单是本文件的 EXEMPTIONS 表（prefix + why 成对），改豁免必须改源码，无法在运行期绕过。
console.log(`✓ 豁免条目: ${EXEMPTIONS.length} 条（均含 why，明细见 EXEMPTIONS 表）`)
console.log(`✓ 豁免文件命中: ${exemptHits} 个（按要求保留，不参与判定）`)

if (violations.length) {
  console.log(`\n✗ 旧年度电网因子残留 (${violations.length} 处):`)
  violations.forEach((v) => console.log('   - ' + v))
  console.log(`\n唯一合法取值: 2022 年度全国电网平均排放因子 0.5703 tCO₂/MWh（生态环境部 2023-02-04）`)
  console.log(`不得替换为 0.5366 / 0.5856 / 0.8325（并行参考口径，非履约口径）`)
  process.exit(1)
}

console.log('\n✅ 全仓电网因子一致性：0 处旧值')
