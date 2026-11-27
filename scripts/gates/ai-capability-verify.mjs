/**
 * OAISS CHAIN — AI 能力矩阵跨语言一致性门禁 (ai-capability-verify)
 *
 * 解决的问题：「角色 → 能力」在两侧独立声明（跨语言无法共享代码）：
 *   - 后端 oaiss-chain-backend/src/main/java/com/oaiss/chain/constant/AiCapabilityMatrix.java
 *   - 前端 oaiss-chain-frontend/src/config/aiCapabilities.ts
 * 只改一侧时，页面会显示后端并不授权的能力（或反之），而单元测试各自为政、都绿。
 * 本门禁把两侧的字面集合逐项比对，任一不一致即非零退出。
 *
 * 校验项：
 *   1) 两侧能力键集合相等
 *   2) 两侧各自恰好声明 5 个能力
 *   3) 每个能力的角色集合相等（排序后比对）
 *   4) ADMIN 出现在全部五项能力上（D-05 超管保留全矩阵）
 *
 * 防呆：若 Java 文件里 ROLES.put 匹配数为 0，直接报「解析失败」——
 * 否则正则失配时会「两边都空 → 误判通过」，把真实漂移放行。
 *
 * 用法：node scripts/gates/ai-capability-verify.mjs  （仓库根目录运行；失败退出码 1）
 */
import { readFileSync } from 'node:fs'
import { join, dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = dirname(fileURLToPath(import.meta.url))
const ROOT = resolve(__dirname, '../..')
const JAVA_FILE = join(
  ROOT,
  'oaiss-chain-backend/src/main/java/com/oaiss/chain/constant/AiCapabilityMatrix.java',
)
const TS_FILE = join(ROOT, 'oaiss-chain-frontend/src/config/aiCapabilities.ts')

const EXPECTED_CAPABILITIES = [
  'POLICY_QA',
  'REPORT_ANALYSIS',
  'PROCUREMENT_ADVICE',
  'MARKET_FORECAST',
  'ENTERPRISE_INFERENCE',
]

const errors = []
const ok = []

function readSource(file, label) {
  try {
    return readFileSync(file, 'utf8')
  } catch (e) {
    errors.push(`无法读取 ${label}: ${file}（${e.message}）`)
    return null
  }
}

/**
 * 解析 Java 侧：
 *   ROLES.put(Capability.POLICY_QA, Set.of("ENTERPRISE", "REVIEWER", ...));
 * 返回 Map<能力名, 角色集合>
 */
function parseJava(javaSrc) {
  const map = new Map()
  const putRe = /ROLES\.put\(Capability\.(\w+),\s*Set\.of\(([^)]*)\)\)/g
  let match
  while ((match = putRe.exec(javaSrc)) !== null) {
    const capability = match[1]
    const roles = [...match[2].matchAll(/"([A-Z_]+)"/g)].map((m) => m[1])
    if (map.has(capability)) {
      errors.push(`Java 侧能力 ${capability} 被重复声明（ROLES.put 出现多次）`)
    }
    map.set(capability, roles)
  }
  return map
}

/**
 * 解析 TypeScript 侧：
 *   [AI_CAPABILITY.POLICY_QA]: [ROLE.ENTERPRISE, ROLE.REVIEWER, ...],
 * 返回 Map<能力名, 角色集合>
 */
function parseTs(tsSrc) {
  const map = new Map()
  const entryRe = /\[AI_CAPABILITY\.(\w+)\]:\s*\[([^\]]*)\]/g
  let match
  while ((match = entryRe.exec(tsSrc)) !== null) {
    const capability = match[1]
    const roles = [...match[2].matchAll(/ROLE\.([A-Z_]+)/g)].map((m) => m[1])
    if (map.has(capability)) {
      errors.push(`前端侧能力 ${capability} 被重复声明（AI_CAPABILITY_ROLES 中键重复）`)
    }
    map.set(capability, roles)
  }
  return map
}

const sameSet = (a, b) => {
  const sa = [...new Set(a)].sort()
  const sb = [...new Set(b)].sort()
  return sa.length === sb.length && sa.every((v, i) => v === sb[i])
}

const formatSet = (s) => `{${[...new Set(s)].sort().join(', ')}}`

const javaSrc = readSource(JAVA_FILE, 'AiCapabilityMatrix.java')
const tsSrc = readSource(TS_FILE, 'aiCapabilities.ts')

if (javaSrc !== null && tsSrc !== null) {
  const javaMatrix = parseJava(javaSrc)
  const tsMatrix = parseTs(tsSrc)

  // 防呆：正则失配时「两边都空」会误判通过
  if (javaMatrix.size === 0) {
    errors.push(
      '解析失败：矩阵声明格式已变更 —— 未从 AiCapabilityMatrix.java 匹配到任何 ' +
        'ROLES.put(Capability.X, Set.of(...))。门禁正则需要随格式同步更新。',
    )
  }
  if (tsMatrix.size === 0) {
    errors.push(
      '解析失败：矩阵声明格式已变更 —— 未从 aiCapabilities.ts 匹配到任何 ' +
        '[AI_CAPABILITY.X]: [...]。门禁正则需要随格式同步更新。',
    )
  }

  if (errors.length === 0) {
    // 1) 各自恰好 5 个能力
    if (javaMatrix.size !== 5) {
      errors.push(`Java 侧能力数量应为 5，实际 ${javaMatrix.size}：${[...javaMatrix.keys()].join(', ')}`)
    }
    if (tsMatrix.size !== 5) {
      errors.push(`前端侧能力数量应为 5，实际 ${tsMatrix.size}：${[...tsMatrix.keys()].join(', ')}`)
    }

    // 2) 能力键集合相等
    const javaKeys = [...javaMatrix.keys()].sort()
    const tsKeys = [...tsMatrix.keys()].sort()
    const missingInTs = javaKeys.filter((k) => !tsMatrix.has(k))
    const missingInJava = tsKeys.filter((k) => !javaMatrix.has(k))
    if (missingInTs.length || missingInJava.length) {
      if (missingInTs.length) errors.push(`前端缺少能力键：${missingInTs.join(', ')}`)
      if (missingInJava.length) errors.push(`后端缺少能力键：${missingInJava.join(', ')}`)
    } else {
      ok.push(`能力键集合一致（5 项：${javaKeys.join(', ')}）`)
    }

    // 3) 逐能力角色集合比对
    for (const capability of EXPECTED_CAPABILITIES) {
      const javaRoles = javaMatrix.get(capability)
      const tsRoles = tsMatrix.get(capability)
      if (!javaRoles || !tsRoles) {
        errors.push(`能力 ${capability} 在一侧缺失，无法比对角色集合`)
        continue
      }
      if (!sameSet(javaRoles, tsRoles)) {
        errors.push(
          `能力 ${capability} 角色集合不一致：` +
            `后端=${formatSet(javaRoles)} 前端=${formatSet(tsRoles)}`,
        )
      } else {
        ok.push(`${capability} 角色一致 ${formatSet(javaRoles)}`)
      }
    }

    // 4) ADMIN 必须是全矩阵超管（D-05）
    for (const capability of EXPECTED_CAPABILITIES) {
      const javaRoles = javaMatrix.get(capability) ?? []
      const tsRoles = tsMatrix.get(capability) ?? []
      if (!javaRoles.includes('ADMIN')) {
        errors.push(`后端能力 ${capability} 缺少 ADMIN（D-05 超管必须保留全部能力）`)
      }
      if (!tsRoles.includes('ADMIN')) {
        errors.push(`前端能力 ${capability} 缺少 ADMIN（D-05 超管必须保留全部能力）`)
      }
    }
    if (EXPECTED_CAPABILITIES.every((c) => (javaMatrix.get(c) ?? []).includes('ADMIN'))) {
      ok.push('ADMIN 在全部五项能力上（D-05 超管全矩阵）')
    }
  }
}

console.log('=== OAISS CHAIN AI 能力矩阵一致性门禁 ===')
console.log('')
for (const o of ok) console.log('✓ ' + o)

if (errors.length) {
  console.log('')
  console.log('✗ 校验失败（' + errors.length + ' 项）：')
  for (const e of errors) console.log('   - ' + e)
  console.log('')
  console.log('❌ AI 能力矩阵漂移——请同步 AiCapabilityMatrix.java 与 aiCapabilities.ts')
  process.exit(1)
}

console.log('')
console.log('✅ 全部通过 — 前后端能力矩阵逐项一致')
