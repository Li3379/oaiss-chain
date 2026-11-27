#!/usr/bin/env node
/**
 * OAISS CHAIN — 资产字段写入收敛门禁 (quota-ledger-verify)
 *
 * 解决的问题：配额四列（{@code quota_account.total/used/tradable/frozen}）与碳币两列
 * （{@code carbon_coin_account.balance/frozen_balance}）此前在交易结算路径里就地加减
 * （共 8 个逻辑写点 / 16 次 setter），导致资产变动事后无法逐笔归因。
 *
 * 校验口径（两部分都要过）：
 *   A) 配额：setTradable/setFrozen/setTotal/setUsed 只允许出现在 QuotaLedgerService
 *   B) 碳币：setBalance/setFrozenBalance 只允许出现在 CarbonCoinService
 *
 * ── 为什么本文件在 2026-11 被整段重写 ─────────────────────────────────────────
 * 上一版查的是 {@code setCarbonTradable/setCarbonFrozen/setCarbonUsed/setCarbonQuota}——
 * Phase 18 把余额从 enterprise 的 carbon_* 四列迁到 quota_account 后，那族字段名已不存在。
 * 于是脚本零命中、永远绿灯，而同一时刻代码里有 16 次真实绕过。「查一个不存在的字段族」
 * 是本门禁最大的失败模式，因此新增 **自检段**：若在合法入口里一处都找不到该 setter，
 * 直接判定门禁失效并红——宁可吵闹，不可假绿。
 *
 * ── 关于 LEGACY_ALLOWLIST ────────────────────────────────────────────────────
 * 上一版留了一份「存量内联写点」豁免清单。本轮 8 个写点已全部迁入账本，清单清空并删除：
 * 它的存在意义只在迁移期间，留着它会成为下一次绕过的许可证。若将来又需要临时豁免，
 * 必须写明技术债编号与理由，且**只允许缩短**。
 *
 * 用法：node scripts/gates/quota-ledger-verify.mjs  （仓库根目录运行；失败退出码 1）
 */
import { readFileSync, readdirSync, statSync } from 'node:fs'
import { join, dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = dirname(fileURLToPath(import.meta.url))
const ROOT = resolve(__dirname, '../..')
const SRC_DIR = join(ROOT, 'oaiss-chain-backend/src/main/java')
const SERVICE_REL = 'com/oaiss/chain/service/'
const LEDGER_SERVICE = join(SRC_DIR, SERVICE_REL + 'QuotaLedgerService.java')
const COIN_SERVICE = join(SRC_DIR, SERVICE_REL + 'CarbonCoinService.java')

/** 配额四列的 setter（QuotaAccount: total/used/tradable/frozen，Lombok @Setter 生成） */
const QUOTA_SETTERS = ['setTradable', 'setFrozen', 'setTotal', 'setUsed']

/** 碳币两列的 setter（CarbonCoinAccount: balance/frozenBalance） */
const COIN_SETTERS = ['setBalance', 'setFrozenBalance']

/**
 * 门禁自检下界：合法写入口里的命中数。
 *
 * <p>数字取「小于当前真实值的安全区」，不是「等于当前值」——否则每次在账本里
 * 多加一个语义化方法都要改门禁，门禁就会被人顺手删掉。只要不是 0，就说明
 * 字段名仍然对得上，A/B 两段的判定是有效的。
 */
const MIN_LEDGER_HITS = 4
const MIN_COIN_HITS = 2

const errors = []
const ok = []

function walk(dir, acc = []) {
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry)
    if (statSync(full).isDirectory()) {
      walk(full, acc)
    } else if (entry.endsWith('.java')) {
      acc.push(full)
    }
  }
  return acc
}

/** 扫描一个文件里指定 setter 族的命中行（跳过纯注释行，避免把文档说明判为写入） */
function findSetterHits(src, setters) {
  const hits = []
  src.split(/\r?\n/).forEach((line, idx) => {
    const trimmed = line.trim()
    if (trimmed.startsWith('*') || trimmed.startsWith('//') || trimmed.startsWith('/*')) return
    for (const setter of setters) {
      if (line.includes(setter + '(')) {
        hits.push({ setter, line: idx + 1 })
      }
    }
  })
  return hits
}

const files = walk(SRC_DIR)

/** A/B 两段共用：返回违规文件清单与合法入口命中数 */
function verifyFamily({ setters, allowedFile, label, hint }) {
  let allowedHits = 0
  for (const file of files) {
    const rel = file.replace(/\\/g, '/').split('src/main/java/')[1]
    const hits = findSetterHits(readFileSync(file, 'utf8'), setters)
    if (hits.length === 0) continue

    if (file === allowedFile) {
      allowedHits += hits.length
      continue
    }

    errors.push(
      `${rel}: 未申报的${label}字段写入（共 ${hits.length} 处）` +
        `\n     - ` +
        hits.map((h) => `${h.setter} 第 ${h.line} 行`).join('\n     - ') +
        `\n     ${hint}`
    )
  }
  return allowedHits
}

const ledgerHits = verifyFamily({
  setters: QUOTA_SETTERS,
  allowedFile: LEDGER_SERVICE,
  label: '配额',
  hint: '配额变动必须走 QuotaLedgerService（freeze/unfreeze/transfer/increase）以保证逐笔可归因',
})

const coinHits = verifyFamily({
  setters: COIN_SETTERS,
  allowedFile: COIN_SERVICE,
  label: '碳币',
  hint: '碳币变动必须走 CarbonCoinService（freezeBalance/unfreezeBalance/deductFrozenBalance/transferFrozen）以保证逐笔可归因',
})

// ── 自检：合法入口里必须真的找得到字段 ─────────────────────────────────────
if (ledgerHits < MIN_LEDGER_HITS) {
  errors.push(
    `门禁自检失败：QuotaLedgerService 内仅命中 ${ledgerHits} 处配额 setter（下界 ${MIN_LEDGER_HITS}）。` +
      `\n     这意味着 QUOTA_SETTERS 可能已与实际字段名漂移——此时 A 段判定会静默变成「永远通过」，` +
      `\n     这正是 2026-11 之前那版门禁的失效方式。请先核对 QuotaAccount 的真实字段名。`
  )
} else {
  ok.push(`配额写入口自检：QuotaLedgerService 内命中 ${ledgerHits} 处（字段名有效）`)
}

if (coinHits < MIN_COIN_HITS) {
  errors.push(
    `门禁自检失败：CarbonCoinService 内仅命中 ${coinHits} 处碳币 setter（下界 ${MIN_COIN_HITS}）。` +
      `\n     这意味着 COIN_SETTERS 可能已与实际字段名漂移，B 段判定会静默变成「永远通过」。` +
      `\n     请先核对 CarbonCoinAccount 的真实字段名。`
  )
} else {
  ok.push(`碳币写入口自检：CarbonCoinService 内命中 ${coinHits} 处（字段名有效）`)
}

if (errors.length) {
  console.log('=== OAISS CHAIN 资产账本门禁 ===\n')
  errors.forEach((e) => console.log('✗ ' + e))
  console.log(`\n❌ ${errors.length} 项违规 — 资产写入必须收敛到账本服务`)
  process.exit(1)
}

console.log('=== OAISS CHAIN 资产账本门禁 ===\n')
console.log('✓ 配额四列写入仅出现在 QuotaLedgerService（唯一合法写入口）')
console.log('✓ 碳币两列写入仅出现在 CarbonCoinService（唯一合法写入口）')
ok.forEach((line) => console.log('✓ ' + line))
console.log('✓ 存量内联写点：0 处（LEGACY_ALLOWLIST 已清空并移除）')
console.log('\n✅ 全部通过 — 配额与碳币变动可逐笔归因')
