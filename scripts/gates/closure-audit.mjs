import fs from 'node:fs'
import path from 'node:path'
import process from 'node:process'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const currentFile = fileURLToPath(import.meta.url)
const root = path.resolve(path.dirname(currentFile), '../..')

function exists(relPath) {
  return fs.existsSync(path.join(root, relPath))
}

function read(relPath) {
  return fs.readFileSync(path.join(root, relPath), 'utf8')
}

function list(relPath) {
  return fs.readdirSync(path.join(root, relPath), { withFileTypes: true })
}

function parseChecklist(relPath) {
  const items = []
  let current = null

  for (const line of read(relPath).split(/\r?\n/)) {
    if (/^- \[[ x]\] /.test(line)) {
      if (current) items.push(current)
      current = {
        checked: line.startsWith('- [x] '),
        text: line.replace(/^- \[[ x]\] /, '').trim(),
      }
      continue
    }

    if (current && /^\s{2,}\S/.test(line)) {
      current.text += ` ${line.trim()}`
    }
  }

  if (current) items.push(current)
  return items
}

// 解析上线闸门表格: | 闸门 | 范围 | 当前状态 | 证据/文档 |
// 上线闸门表（人工维护的验收清单）。
// 棘轮记录（2026-11-29，关闭 closure-audit 的「审计幽灵文件」缺陷）：
//   原实现：解析 'docs/运维部署/上线闸门.md'。该文件**从不存在**，于是 every run 都落到
//           下面那张硬编码的 9 项列表：门禁一直在审自己的常量，从未读过人工维护的清单，
//           而真实清单（手册 §上线闸门：20 行 / 8 项待执行）与它差着 11 行、5 项 external。
//           表现为「closure-audit 报 open 3」——一个既不是文档事实、也不是代码事实的数字。
//   新判据：解析真实清单文件；文件缺失或解析出 0 行 → exit 1（不再有硬编码兜底）。
//           宁可红，也不允许门禁审计一个不存在的文件。
const GATE_DOC = 'docs/运维部署/系统部署与运维手册.md'

function parseGateTable(relPath) {
  if (!exists(relPath)) return null
  const items = []
  for (const line of read(relPath).split(/\r?\n/)) {
    const m = line.match(/^\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*(已完成|待执行)\s*\|/)
    if (!m) continue
    items.push({
      checked: m[3] === '已完成',
      gate: m[1].trim(),
      scope: m[2].trim(),
      text: `${m[1].trim()} (${m[2].trim()})`,
    })
  }
  return items
}

// 豁免台账：external execution 项必须逐条认账（原因 / 关闭证据 / 责任 / 豁免日 / 复审日）。
// 空理由、缺字段、复审日已过期、条目名与清单不逐字对应、把仓库侧工作当外部执行豁免 —— 全部 exit 1。
const WAIVER_DOC = 'docs/运维部署/上线闸门豁免.md'

function parseWaivers(relPath) {
  const errors = []
  const waivers = new Map()
  if (!exists(relPath)) {
    return { waivers, errors: [`${relPath} 不存在——external execution 项必须逐条登记豁免，不能留空`] }
  }
  // 用本地日期：台账里的豁免/复审日期是人写的日历日，用 UTC 会在 +08:00 的凌晨
  // 出现「豁免日期晚于今天」的假红（实测 2026-11-29 02:50 本地 = 2026-11-28 UTC）。
  const now = new Date()
  const today = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')}`
  for (const line of read(relPath).split(/\r?\n/)) {
    const m = line.match(
      /^\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*(\d{4}-\d{2}-\d{2})\s*\|\s*(\d{4}-\d{2}-\d{2})\s*\|/,
    )
    if (!m) continue
    const gate = m[1].trim()
    const reason = m[2].trim()
    const evidence = m[3].trim()
    const granted = m[4]
    const review = m[5]
    if (gate === '上线闸门（与手册表逐字一致）' || /^-+$/.test(gate)) continue // 表头 / 分隔行
    if (waivers.has(gate)) errors.push(`豁免台账重复登记：${gate}`)
    if (reason.length < 10) errors.push(`豁免理由过短（无法判断是不是真阻塞）：${gate}`)
    if (evidence.length < 10) errors.push(`关闭所需证据缺失（写了等于没写）：${gate}`)
    if (!(granted <= today)) errors.push(`豁免日期 ${granted} 晚于今天 ${today}：${gate}`)
    if (!(review > today)) errors.push(`豁免已过期（复审日期 ${review} ≤ 今天 ${today}），需按台账「到期处置」复查：${gate}`)
    waivers.set(gate, { reason, evidence, granted, review })
  }
  if (waivers.size === 0) errors.push(`${relPath} 未解析到任何豁免行`)
  return { waivers, errors }
}

function printSection(title) {
  console.log(`\n## ${title}`)
}

function printItem(prefix, text) {
  console.log(`${prefix} ${text}`)
}

function isExternalEvidenceItem(text) {
  if (/external execution/i.test(text)) return true
  return /(GHCR|GitHub `staging`|GitHub `production`|Remote staging|Fabric secrets|staging deployment|Staging health checks|Staging business rehearsal|Staging rollback rehearsal|Production deployment|Production health checks|Production observation window|Production rollback path|authoritative evidence|100% closed-loop)/i.test(
    text,
  )
}

const requiredRepoArtifacts = [
  '.github/workflows/e2e-tests.yml',
  '.github/workflows/release-images.yml',
  '.github/workflows/deploy-release.yml',
  '.env.prod.example',
  '.env.staging.example',
  'deploy/compose/docker-compose.prod.yml',
  'deploy/compose/docker-compose.release.yml',
  'scripts/prod-compose.sh',
  'scripts/prod-compose.ps1',
  'scripts/validate-prod-env.mjs',
  'scripts/bootstrap-remote-release-host.sh',
  'docs/运维部署/系统部署与运维手册.docx',
  'docs/项目概览/系统设计与架构规格书.docx',
  'docs/接口参考/系统API接口参考规范.docx',
  'docs/开发指南/全栈开发与技术规格指南.docx',
  'docs/质量保证/质量保证与验收规范.docx',
  'docs/开发手册/OAISS_CHAIN_项目完整介绍与实操校验手册.docx',
  'docs/软件学院2026届学生毕业设计成果_OAISS_CHAIN双碳链动系统(企软方向).docx',
  'docs/软件学院2026届学生毕业设计成果展示_OAISS_CHAIN双碳链动系统.docx',
  'docs/软件学院2026届学生毕业设计任务书_OAISS_CHAIN双碳链动系统.docx',
]

// ---------------------------------------------------------------------------
// docs/ 不在版本控制内 = 该门禁无审计对象，显式跳过（不是假绿，也不是假红）。
//
// 为什么需要这个分支：仓库定位为「源码 + 数据库」交付件，docs/ 中的论文、架构图、
// 验收证据属本地留存的成果物，不随仓库分发。此时上线闸门表、豁免台账、
// 9 份规范 docx 全部不在树内——若沿用上面「读不到就 exit 1」的判据，
// CI 的 Doc & Architecture Gates 会永久变红，main 将无法通过分支保护。
//
// 判据为什么是「是否被 git 跟踪」而不是「目录是否存在」：
//   本地完整工作区里 docs/ 仍在磁盘上（成果物要留着），只是被 .gitignore 排除。
//   若按「目录不存在」判，同一份代码在本地会红、在 CI 会绿——门禁结论取决于
//   跑在哪台机器上，那是最糟的一种判据。改为看版本控制状态后两边答案一致。
//
// 判据边界（刻意收窄，避免把「文档被误删」也放过去）：
//   - docs/ 被跟踪时，下面的原有判据全部照常生效（清单缺失 / 解析 0 行 → 红）；
//   - 只有「docs/ 整体不在版本控制内」才跳过。
// 两种情形在输出里用不同措辞区分，读日志的人不会把「未分发」当成「已通过」。
// ---------------------------------------------------------------------------
const docsTracked = (() => {
  try {
    return execFileSync('git', ['-c', 'core.quotepath=off', 'ls-files', '--', 'docs'], {
      cwd: root,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
    }).trim().length > 0
  } catch {
    return false
  }
})()
if (!docsTracked) {
  console.log('# OAISS CHAIN Closure Audit')
  console.log('\n⚠ SKIPPED — docs/ 不在版本控制内')
  console.log(
    '  本仓库为「源码 + 数据库」交付件，docs/（含上线闸门表与豁免台账）属本地留存的\n' +
      '  成果物，不随仓库分发。本次审计**没有执行**，不代表「零未决项」。\n' +
      '  在把 docs/ 纳入版本控制的工作区执行本门禁，才能得到真实的 open/waived 结论。',
  )
  process.exit(0)
}

const acceptanceItems = parseGateTable(GATE_DOC)
if (!acceptanceItems || acceptanceItems.length === 0) {
  console.log('# OAISS CHAIN Closure Audit')
  console.error(
    `✗ 上线闸门表读不到：${GATE_DOC} ${acceptanceItems === null ? '不存在' : '里没有可解析的「| 闸门 | 范围 | 已完成/待执行 |」行'}。` +
      'docs/ 目录在树内，但清单文件缺失——这属于文档被误删，必须恢复。' +
      '本门禁不使用硬编码兜底，否则「open N 项」这个数字没有任何依据。',
  )
  process.exit(1)
}
const repoReady = acceptanceItems.filter((item) => item.checked)
const stillOpen = acceptanceItems.filter((item) => !item.checked)

const { waivers, errors: waiverErrors } = parseWaivers(WAIVER_DOC)
const openExternalAcceptanceItemsRaw = stillOpen.filter((item) => isExternalEvidenceItem(item.text))
const waivedOpenItems = []
const unaccountedOpenItems = []
for (const item of stillOpen) {
  if (item.checked) continue
  const waiver = waivers.get(item.gate)
  if (!waiver) {
    unaccountedOpenItems.push(item)
    continue
  }
  // 只允许豁免「外部执行」类；仓库侧能做的工作不许用豁免挡过去。
  if (!isExternalEvidenceItem(item.text) && !/external execution/i.test(item.scope)) {
    waiverErrors.push(`不允许豁免仓库侧工作（scope=${item.scope}）：${item.gate}`)
    unaccountedOpenItems.push(item)
    continue
  }
  waivedOpenItems.push({ item, waiver })
}
// 台账里登记了清单中不存在的条目 → 说明台账已与清单脱节
for (const gate of waivers.keys()) {
  const hit = acceptanceItems.find((item) => item.gate === gate)
  if (!hit) {
    waiverErrors.push(`豁免台账登记的条目不在上线闸门表中（可能已改名或已删除）：${gate}`)
  } else if (hit.checked) {
    waiverErrors.push(`条目已标记「已完成」，仍留在豁免台账里：${gate}`)
  }
}

const evidenceDir = 'docs/证据归档'
const evidenceEntries = exists(evidenceDir)
  ? list(evidenceDir)
      .filter((entry) => entry.isFile() && entry.name.endsWith('.md'))
      .map((entry) => entry.name)
      .sort()
  : []
const skeletonEvidenceFiles = evidenceEntries.filter((name) => /模板|YYYY-MM-DD/i.test(name))
// LEGACY.md 是「历史证据批次索引」，不是某次运行的证据——它天然不含验收勾选项，
// 按证据文件解析会必然报 'contains no checked acceptance items'（假红）。
const EVIDENCE_INDEX_FILES = new Set(['README.md', 'LEGACY.md'])
const archivedEvidenceFiles = evidenceEntries.filter(
  (name) => !EVIDENCE_INDEX_FILES.has(name) && !/模板/i.test(name),
)
const acceptanceIndex = new Map(acceptanceItems.map((item) => [item.text, item]))
const externalAcceptanceItems = acceptanceItems.filter((item) => isExternalEvidenceItem(item.text))
const checkedExternalAcceptanceItems = externalAcceptanceItems.filter((item) => item.checked)
const openExternalAcceptanceItems = externalAcceptanceItems.filter((item) => !item.checked)
const evidenceCoverage = new Map()
const evidenceWarnings = []

for (const file of archivedEvidenceFiles) {
  const relPath = `${evidenceDir}/${file}`
  const evidenceItems = parseChecklist(relPath)
  const checkedItems = evidenceItems.filter((item) => item.checked)

  if (checkedItems.length === 0) {
    evidenceWarnings.push(`${relPath} contains no checked acceptance items`)
    continue
  }

  for (const item of checkedItems) {
    if (!acceptanceIndex.has(item.text)) {
      evidenceWarnings.push(`${relPath} checks an unknown acceptance item: ${item.text}`)
      continue
    }

    const coveredBy = evidenceCoverage.get(item.text) ?? []
    coveredBy.push(relPath)
    evidenceCoverage.set(item.text, coveredBy)
  }
}

console.log('# OAISS CHAIN Closure Audit')
console.log(`Generated: ${new Date().toISOString()}`)

printSection('Repository Artifacts')
let missingArtifacts = 0
for (const relPath of requiredRepoArtifacts) {
  if (exists(relPath)) {
    printItem('[ok]', relPath)
  } else {
    missingArtifacts += 1
    printItem('[missing]', relPath)
  }
}

printSection('Evidence Archive')
if (!exists(evidenceDir)) {
  printItem('[warn]', `${evidenceDir} is missing`)
  process.exitCode = 1
} else {
  printItem('[ok]', evidenceDir)
  printItem('[info]', `archive guide: docs/证据归档/README.md`)
  printItem('[info]', `skeleton files: ${skeletonEvidenceFiles.length}`)
  for (const file of skeletonEvidenceFiles) {
    printItem('[info]', `skeleton -> docs/证据归档/${file}`)
  }

  printItem('[info]', `real evidence files: ${archivedEvidenceFiles.length}`)
  if (archivedEvidenceFiles.length === 0) {
    printItem('[info]', 'no real external execution evidence is archived yet')
  } else {
    for (const file of archivedEvidenceFiles) {
      printItem('[ok]', `archived evidence -> docs/证据归档/${file}`)
    }
  }
}

printSection('Evidence Coverage')
printItem('[info]', `external acceptance items: ${externalAcceptanceItems.length}`)
printItem('[info]', `checked external acceptance items: ${checkedExternalAcceptanceItems.length}`)
printItem('[info]', `open external acceptance items: ${openExternalAcceptanceItems.length}`)

if (archivedEvidenceFiles.length === 0) {
  printItem('[info]', 'no archived evidence files are available for acceptance cross-checking yet')
} else {
  for (const item of externalAcceptanceItems) {
    const coveredBy = evidenceCoverage.get(item.text) ?? []

    if (coveredBy.length === 0) {
      if (item.checked) {
        printItem('[warn]', `checked acceptance item lacks archived evidence: ${item.text}`)
        process.exitCode = 1
      } else {
        printItem('[open]', `no archived evidence yet: ${item.text}`)
      }
      continue
    }

    if (item.checked) {
      printItem('[ok]', `checked acceptance item is backed by ${coveredBy.join(', ')}`)
    } else {
      printItem('[review]', `archived evidence exists but acceptance item is still open: ${item.text} <- ${coveredBy.join(', ')}`)
    }
  }
}

if (evidenceWarnings.length > 0) {
  for (const warning of evidenceWarnings) {
    printItem('[warn]', warning)
  }
  process.exitCode = 1
}

printSection('Acceptance Summary')
printItem('[info]', `checked items: ${repoReady.length}`)
printItem('[info]', `open items: ${stillOpen.length}`)
printItem('[info]', `open items formally waived (documented blockers): ${waivedOpenItems.length}`)
printItem('[info]', `open items with no disposition: ${unaccountedOpenItems.length}`)
printItem('[info]', `waiver ledger: ${waivedOpenItems.length > 0 || waiverErrors.length > 0 ? WAIVER_DOC : '(not needed)'}`)

if (waiverErrors.length > 0) {
  for (const err of waiverErrors) printItem('[warn]', `waiver ledger: ${err}`)
  process.exitCode = 1
}

printSection('Open Items')
for (const item of stillOpen) {
  const waiver = waivers.get(item.gate)
  if (waiver) {
    printItem('[waived]', `${item.text} — 未执行；复审 ${waiver.review}；关闭证据：${waiver.evidence}`)
  } else {
    printItem('[open]', `${item.text} — 无处置`)
  }
}

printSection('Assessment')
if (missingArtifacts > 0) {
  printItem('[warn]', `repository artifact gaps detected: ${missingArtifacts}`)
  process.exitCode = 1
} else if (stillOpen.length === 0) {
  printItem('[warn]', 'acceptance checklist is fully checked; verify that external execution evidence truly exists before claiming 100% completion')
} else if (unaccountedOpenItems.length === 0 && waiverErrors.length === 0) {
  printItem(
    '[ok]',
    `repository-side audit is structurally complete; remaining ${waivedOpenItems.length} item(s) are external execution, each with a documented blocker, owner, evidence-to-close and a review date (${WAIVER_DOC})`,
  )
  printItem('[info]', 'waived ≠ executed：这些项没有执行过，仓库侧无法代替；可交付口径为「仓库侧就绪」')
} else if (waiverErrors.length > 0) {
  printItem('[warn]', `waiver ledger has ${waiverErrors.length} problem(s): ${WAIVER_DOC}（见上方 [warn]）`)
  process.exitCode = 1
} else {
  printItem('[warn]', `some open checklist items have no disposition: ${unaccountedOpenItems.map((item) => item.text).join('; ')}`)
  process.exitCode = 1
}
