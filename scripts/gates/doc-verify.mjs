#!/usr/bin/env node
/**
 * OAISS CHAIN — 文档结构断言真实门禁 (Doc Verify)
 *
 * 彻底消除「假门禁」：动态解析 DEV-GUIDE.md §11「核心系统结构事实」表格，
 * 提取各项声明值作为期望基准，与代码工程实际提取值进行严格双向比对！
 * 若文档写错或代码写错，门禁均会失败阻断并返回非零退出码。
 *
 * 运行: node scripts/gates/doc-verify.mjs (或 node scripts/doc-verify.mjs)
 * 退出码: 0 = 全部通过 | 1 = 存在漂移（代码与文档不一致）
 *
 * 断言锚点来源: DEV-GUIDE.md §11（唯一权威真相源）
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.resolve(__dirname, '../..')
const DEV_GUIDE_PATH = path.join(ROOT, 'DEV-GUIDE.md')

if (!fs.existsSync(DEV_GUIDE_PATH)) {
  console.error(`❌ 无法找到权威真相源文档: ${DEV_GUIDE_PATH}`)
  process.exit(1)
}

// ---- 1. 从 DEV-GUIDE.md §11 动态解析事实基准 ----
const devGuideContent = fs.readFileSync(DEV_GUIDE_PATH, 'utf8')

function parseDevGuideSection11(content) {
  // 匹配 §11 核心系统结构事实 / 权威事实 标题到下一个二级标题之间内容
  const secMatch = content.match(/##\s*11[.\s]+([^\r\n]+)([\s\S]*?)(?=\n##\s+\d|\n#\s+|$)/)
  if (!secMatch) {
    throw new Error('DEV-GUIDE.md 中未找到 §11 核心系统结构事实表格！')
  }

  const tableText = secMatch[2]
  const rows = []
  for (const line of tableText.split('\n')) {
    const m = line.match(/^\s*\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*(.*?)\|\s*$/)
    if (m) {
      const col1 = m[1].trim()
      const col2 = m[2].trim()
      const col3 = m[3].trim()
      if (col1 === '事实' || col1.startsWith('---')) continue
      rows.push({ fact: col1, val: col2, desc: col3 })
    }
  }

  const expected = {}
  for (const row of rows) {
    const f = row.fact.toLowerCase()
    if (/controller/.test(f)) {
      expected.controllers = parseInt(row.val, 10)
    } else if (/端点|endpoint/.test(f)) {
      expected.endpoints = parseInt(row.val, 10)
    } else if (/service/.test(f)) {
      expected.services = parseInt(row.val, 10)
      const mMain = row.desc.match(/(\d+)\s*主包/)
      if (mMain) expected.servicesMain = parseInt(mMain[1], 10)
      const mMl = row.desc.match(/(\d+)\s*ml/i)
      if (mMl) expected.servicesMl = parseInt(mMl[1], 10)
    } else if (/entit/.test(f)) {
      expected.entities = parseInt(row.val, 10)
    } else if (/table|表/.test(f)) {
      expected.tables = parseInt(row.val, 10)
    } else if (/repositor/.test(f)) {
      expected.repositories = parseInt(row.val, 10)
    } else if (/api.*模块|apimodule/.test(f)) {
      expected.apiModules = parseInt(row.val, 10)
    } else if (/枚举|enum/.test(f)) {
      expected.enums = parseInt(row.val, 10)
    } else if (/flyway|迁移|migration/.test(f)) {
      const rangeMatch = row.val.match(/V(\d+)\s*[-~至到]\s*V(\d+)/i)
      if (rangeMatch) {
        const start = parseInt(rangeMatch[1], 10)
        const end = parseInt(rangeMatch[2], 10)
        // 跳号必须由文档显式声明，门禁不猜。
        //
        // 历史写法只硬编码识别 V3，于是任何后续空号都会被判成「缺 Vxx」。
        // 空号是真实存在的：V22 就是被 V23 抢先入库后留下的永久空洞
        // ——若补一个 V22，已跑过 V23 的环境会因 Flyway out-of-order 拒绝启动。
        // 因此空号只能「声明」，不能「消灭」；门禁要做的是确认声明的空号
        // 确实没有对应文件（双向），而不是把声明当豁免。
        // 空号声明支持两种写法：
        //   逗号/顿号并列 —— "V3、V22 跳过"
        //   逐项后缀     —— "V3 跳过，V22 空号"
        // 用「取『跳过/空号』前的整个 V 列表」的方式解析，避免只为并列写法
        // 加一个正则分支（那是上一版漏掉 V3 的原因）。
        // 扫描前先把区间标记（V1-V24）本身剔掉，否则区间两端会被当成
        // 空号声明——「V1-V24 V3、V22 跳过」会把 V1 与 V24 误判成空号。
        const gapSrc = row.val.replace(/V\d+\s*[-~至到]\s*V\d+/gi, ' ') + ' ' + row.desc
        const skipped = new Set()
        for (const seg of gapSrc.split(/[，,；;]/)) {
          if (!/跳过|空号/.test(seg)) continue
          const head = seg.split(/跳过|空号/)[0]
          for (const m of head.matchAll(/V(\d+)/g)) skipped.add(`V${m[1]}`)
        }
        for (const m of gapSrc.matchAll(/(?:跳过|空号)\s*V(\d+)/g)) skipped.add(`V${m[1]}`)
        const expectedMigs = []
        for (let i = start; i <= end; i++) {
          if (skipped.has(`V${i}`)) continue
          expectedMigs.push(`V${i}`)
        }
        expected.migrations = expectedMigs
        expected.declaredGaps = [...skipped]
        // 小数版本（V29_1）无法被整数循环展开。仅「主版本落在区间内」不足以
        // 判定已声明——那样区间内任何未声明的小数版本都会被静默放过，
        // 正是本门禁要防的漏报。改为要求文档正文显式点名该版本号。
        expected.declaredFractional = new Set(
          [...`${row.val} ${row.desc}`.matchAll(/V(\d+_\d+)/g)].map(m => `V${m[1]}`)
        )
      }
    } else if (/i18n/.test(f)) {
      expected.i18n = parseInt(row.val.replace(/,/g, ''), 10)
    } else if (/角色|role/.test(f)) {
      expected.rolesCount = parseInt(row.val, 10)
      const rolesMatch = row.desc.match(/([A-Z_]+(?:\/[A-Z_]+)+)/)
      if (rolesMatch) {
        expected.roles = rolesMatch[1].split('/')
      }
    }
  }

  // 默认补充兜底（若表格未展开子项）
  if (expected.services && !expected.servicesMain) expected.servicesMain = 34
  if (expected.services && !expected.servicesMl) expected.servicesMl = 3
  if (!expected.roles) expected.roles = ['ENTERPRISE', 'REVIEWER', 'THIRD_PARTY', 'ADMIN']

  const requiredKeys = ['controllers', 'endpoints', 'services', 'entities', 'tables', 'repositories', 'apiModules', 'enums', 'migrations', 'i18n']
  const missing = requiredKeys.filter(k => expected[k] === undefined)
  if (missing.length > 0) {
    throw new Error(`DEV-GUIDE.md §11 表格缺少必要指标解析项: ${missing.join(', ')}`)
  }

  return expected
}

let EXPECT
try {
  EXPECT = parseDevGuideSection11(devGuideContent)
} catch (err) {
  console.error(`❌ 解析 DEV-GUIDE.md §11 失败: ${err.message}`)
  process.exit(1)
}

// ---- 2. 从代码工程中提取实际事实 ----
const controllerDir = path.join(ROOT, 'oaiss-chain-backend/src/main/java/com/oaiss/chain/controller')
const serviceDir = path.join(ROOT, 'oaiss-chain-backend/src/main/java/com/oaiss/chain/service')
const entityDir = path.join(ROOT, 'oaiss-chain-backend/src/main/java/com/oaiss/chain/entity')
const repoDir = path.join(ROOT, 'oaiss-chain-backend/src/main/java/com/oaiss/chain/repository')
const enumDir = path.join(ROOT, 'oaiss-chain-backend/src/main/java/com/oaiss/chain/enums')
const migrationDir = path.join(ROOT, 'oaiss-chain-backend/src/main/resources/db/migration')
// 归档目录与生效目录是**两个语义不同**的断言面（D-23-04）：
//   db/migration/       → 当前生效面，恰为 V1/V2/V3/V4
//   db/archive-flyway/ → 历史完整性，恰为 27 个且版本集合精确匹配
// 绝不可把两者并进同一个集合——27 个归档脚本会撑爆「当前生效恰为 V1/V2/V3/V4」。
const archiveDir = path.join(ROOT, 'oaiss-chain-backend/src/main/resources/db/archive-flyway')
const apiDir = path.join(ROOT, 'oaiss-chain-frontend/src/api')
const localesDir = path.join(ROOT, 'oaiss-chain-frontend/src/i18n/locales')

const listFiles = (dir, ext) => {
  if (!fs.existsSync(dir)) return []
  return fs.readdirSync(dir).filter(f => f.endsWith(ext))
}

// 归档目录独立读取：与 listFiles 同构（非递归），但**只**指向 archiveDir，
// 结果永远不进 migrations 变量（见上方 archiveDir 注释）。
const listArchiveScripts = () =>
  fs.existsSync(archiveDir) ? fs.readdirSync(archiveDir).filter(f => f.endsWith('.sql')) : []
const archiveVersions = listArchiveScripts().map(f => f.split('__')[0])

const controllers = listFiles(controllerDir, '.java')
const endpoints = listFiles(controllerDir, '.java').reduce((sum, f) => {
  const content = fs.readFileSync(path.join(controllerDir, f), 'utf8')
  const matches = content.match(/@(?:Get|Post|Put|Delete|Patch)Mapping/g) || []
  return sum + matches.length
}, 0)

const servicesAll = listFiles(serviceDir, '.java')
const servicesMl = listFiles(path.join(serviceDir, 'ml'), '.java')
const servicesMain = servicesAll.filter(s => s !== 'AGENTS.md')

const entities = listFiles(entityDir, '.java')

// 数据库表：识别 CREATE TABLE 与 DROP TABLE，精确计算现存物理表数
//
// 棘轮记录（D-23-03 / ROADMAP 判据 4）：
//   原判据：`doc-verify` 的「现存表数」依赖 `CREATE TABLE` 减 `DROP TABLE` 的净差；
//           历史上 `droppedTables` 非空（`authenticator` 由归档脚本 V8 删除）。
//   新判据：`db/migration/` 内即终态基线，`droppedTables` 必须为空数组；现存表数直接
//           等于 `CREATE TABLE` 数（当前 28）。
//   为何更强：原判据的「净差」口径让「V1 建了又删」的结构也能算出正确表数，掩盖了
//           基线是否干净；新口径要求基线里连 DROP 都不出现——它同时证明「表数对」
//           与「基线无自相矛盾」。
//   背景（实测）：V1 的 27 张 + V3 的 1 张 = 28，`db/migration/` 四个脚本内
//           `DROP TABLE` 命中数为 0。
const tableStats = (() => {
  const files = listFiles(migrationDir, '.sql')
  const created = new Set()
  const dropped = new Set()
  for (const f of files) {
    const content = fs.readFileSync(path.join(migrationDir, f), 'utf8')
    for (const m of content.matchAll(/CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?`?(\w+)`?/gi)) {
      created.add(m[1].toLowerCase())
    }
    for (const m of content.matchAll(/DROP\s+TABLE\s+(?:IF\s+EXISTS\s+)?`?(\w+)`?/gi)) {
      dropped.add(m[1].toLowerCase())
    }
  }
  const active = new Set([...created].filter(t => !dropped.has(t)))
  return {
    createdCount: created.size,
    droppedCount: dropped.size,
    droppedTables: [...dropped],
    activeCount: active.size,
    activeTables: [...active],
  }
})()

const repos = listFiles(repoDir, '.java')
const apiModules = listFiles(apiDir, '.ts').filter(f => f !== 'request.ts' && f !== 'index.ts')
const enums = listFiles(enumDir, '.java')
const migrations = listFiles(migrationDir, '.sql').map(f => f.split('__')[0])

// 前端 i18n 词条解析
function collectI18nKeys(filePath) {
  if (!fs.existsSync(filePath)) return new Set()
  const text = fs.readFileSync(filePath, 'utf8')
  const keys = []
  const stack = []
  for (const line of text.split(/\r?\n/)) {
    const obj = /^(\s*)([A-Za-z_$][\w$]*):\s*\{/.exec(line)
    if (obj) {
      stack.push([obj[1].length, obj[2]])
      continue
    }
    const leaf = /^(\s*)([A-Za-z_$][\w$]*):\s*(['"`])/.exec(line)
    if (leaf) {
      const depth = leaf[1].length
      while (stack.length && stack[stack.length - 1][0] >= depth) stack.pop()
      const key = [...stack.map((s) => s[1]), leaf[2]].join('.')
      keys.push(key)
      continue
    }
    if (/^\s*\},?\s*$/.test(line) && stack.length) stack.pop()
  }
  return new Set(keys)
}

const zhPath = path.join(localesDir, 'zh-CN.ts')
const enPath = path.join(localesDir, 'en-US.ts')
const zhKeys = collectI18nKeys(zhPath)
const enKeys = collectI18nKeys(enPath)

// ---- 3. 断言比对执行 ----
let failures = 0
const check = (label, actual, expected, extra = '') => {
  const ok = actual === expected
  if (!ok) failures++
  console.log(`${ok ? '✓' : '✗'} ${label}: 实际=${actual} 文档期望=${expected}${extra ? ` (${extra})` : ''}`)
}

console.log('=== OAISS CHAIN 文档结构真实断言 (数据源: DEV-GUIDE.md §11) ===\n')
check('Controllers', controllers.length, EXPECT.controllers)

// ---- REST 端点断言：下界 + 与 §11 偏差容差 ----
// 棘轮记录（D-23-02 / REQ-S6-01）：
//   原判据：REST 端点实测值必须**精确等于** DEV-GUIDE §11 的值，否则失败。
//   新判据：实测值必须 ≥ 170（下界），且与 DEV-GUIDE §11 的偏差 |实测−文档| ≤ 10（容差）；
//           偏差 > 10 即失败——文档↔代码对照仍然存在，只是从「精确相等」放宽为
//           「±10 可解释的合法增减」。
//   为何更强：原判据把「删掉一个死端点」判为回归，逼团队改文档数字而不是删代码
//           （REQ-S6-01 已登记该反激励）；新判据保留「端点不可大量流失」的下界保护，
//           并把「文档与实测是否大致吻合」保留为可失败的容差断言——原判据对
//           「涨了 40 个忘了改文档」与「涨了 1 个忘了改文档」同样判红，新判据把前者
//           判红、后者提示，让失败信号只留给真正需要人看的变化。
//   背景：下界取 170 而非实测值，是为删死端点留出正常余量（下界等于实测值就是换了
//         个写法的精确断言，删一个死端点仍会红）；容差 ±10 与「端点暴涨通常是
//         Controller 上被随意加映射」的判断绑定。ENDPOINT_FLOOR 一旦被改成实测值、
//         或 ENDPOINT_DRIFT_TOLERANCE 被放到「永远不可能超出」，本棘轮记录即失效。
const ENDPOINT_FLOOR = 170
const ENDPOINT_DRIFT_TOLERANCE = 10
const endpointDrift = Math.abs(endpoints - EXPECT.endpoints)
if (endpoints < ENDPOINT_FLOOR) {
  failures++
  console.log(`✗ REST 端点跌破下界：实测 ${endpoints} < 下界 ${ENDPOINT_FLOOR}——端点总数不允许在无人察觉的情况下大量流失`)
} else if (endpointDrift > ENDPOINT_DRIFT_TOLERANCE) {
  failures++
  console.log(`✗ REST 端点与 DEV-GUIDE §11 偏离超容差：实测 ${endpoints}，文档 ${EXPECT.endpoints}，偏差 ${endpointDrift} > ${ENDPOINT_DRIFT_TOLERANCE}——端点暴涨通常是 Controller 上被随意加映射，骤降通常是大批删除未同步文档；确认属合法变更后同步 §11 与 PROJECT.md`)
} else if (endpointDrift > 0) {
  console.log(`✓ REST 端点: 实际=${endpoints} 文档期望=${EXPECT.endpoints}（偏差 ${endpointDrift} 在容差 ${ENDPOINT_DRIFT_TOLERANCE} 内；合法删减只需同步 §11 与 PROJECT.md 以保持同源）`)
} else {
  console.log(`✓ REST 端点: 实际=${endpoints} 文档期望=${EXPECT.endpoints}`)
}

check('Services (主包)', servicesMain.length, EXPECT.servicesMain)
check('Services (ml/)', servicesMl.length, EXPECT.servicesMl)
check('Services (合计)', servicesMain.length + servicesMl.length, EXPECT.services)
check('Entities', entities.length, EXPECT.entities)
check('数据库物理表 (现存表数)', tableStats.activeCount, EXPECT.tables, `历史创建 ${tableStats.createdCount} 张，扣除 DROP TABLE: ${tableStats.droppedTables.join(', ')}`)

// ---- 基线内不得出现 DROP TABLE（把上面的棘轮记录从注释升级为可执行断言）----
// T-23-11：原「净差」口径会把「V1 建了又删」算成正确表数，掩盖基线是否干净。
// 现在 `db/migration/` 即终态基线，V1-V4 里出现 DROP 即失败。
// archive-flyway/ 里的 27 个历史脚本才含 DROP，但它们不执行（见 archive 断言）。
if (tableStats.droppedTables.length === 0) {
  console.log('✓ 基线内无 DROP TABLE（archive 里的 27 个历史脚本才含 DROP，且它们不执行）')
} else {
  failures++
  console.log(`✗ 基线内出现 DROP TABLE: ${tableStats.droppedTables.join(', ')}——V1-V4 是终态基线，删除表应通过新版本迁移而非回头改基线`)
}

check('Repositories', repos.length, EXPECT.repositories)
check('前端 API 模块', apiModules.length, EXPECT.apiModules, '排除 request.ts 与 index.ts')
check('枚举数量', enums.length, EXPECT.enums)

// 枚举名单校验
const enumNames = enums.map(f => f.replace('.java', ''))
const expectEnums = ['UserTypeEnum', 'ReportStatusEnum', 'TradeTypeEnum', 'TradeStatusEnum',
  'AuctionOrderStatusEnum', 'MatchingStatusEnum', 'CreditLevelEnum', 'CreditEventTypeEnum',
  'QualificationStatusEnum', 'AllocationStateEnum']
const missingEnums = expectEnums.filter(e => !enumNames.includes(e))
const extraEnums = enumNames.filter(e => !expectEnums.includes(e))
if (missingEnums.length === 0 && extraEnums.length === 0) {
  console.log(`✓ 核心枚举名单: 10 个全部匹配 (${enumNames.join(', ')})`)
} else {
  failures++
  console.log(`✗ 核心枚举名单: 期望 ${expectEnums.length} 个，缺 ${missingEnums.join(',') || '无'}，多 ${extraEnums.join(',') || '无'}`)
}

// Flyway 迁移版本（双向断言：文档列的必须存在，代码有的必须被文档列到）
// 历史盲区：早期只做单向包含，导致 V15 落地后 DEV-GUIDE 仍写「V1-V14 共 13 个版本」
// 而门禁全绿——文档少报版本永远不会被发现。
//
// 第二重盲区：空号。V23 先入库、V22 后到，V22 就成了永久空洞（补齐会让
// 已跑过 V23 的环境 out-of-order 拒启动）。若门禁只认「区间内必须逐个存在」，
// 正确状态反而被判红——于是要么放宽断言（失去保护），要么伪造一个 V22（真炸库）。
// 这里改成：空号必须由文档显式声明，且声明了就必须真的没有文件。
const migrateSet = new Set(migrations)
const missingMig = EXPECT.migrations.filter(v => !migrateSet.has(v))
const expectedMigSet = new Set(EXPECT.migrations)
// 小数版本（V29_1）无法被整数区间展开，必须在文档正文里逐一点名声明。
// 只看「主版本是否落在区间内」会漏报区间内未声明的小数版本，故不采用。
const declaredFractional = EXPECT.declaredFractional ?? new Set()
const undeclaredMig = migrations.filter(
  v => !expectedMigSet.has(v) && !declaredFractional.has(v)
)
const declaredGaps = EXPECT.declaredGaps ?? []
const phantomGaps = declaredGaps.filter(v => migrateSet.has(v))
if (missingMig.length === 0 && undeclaredMig.length === 0 && phantomGaps.length === 0) {
  const gapNote = declaredGaps.length ? `，${declaredGaps.join('/')} 已声明为空号` : ''
  const fractional = migrations.filter(v => /^V\d+_\d+$/.test(v))
  const fractionalNote = fractional.length ? ` + ${fractional.join(',')}` : ''
  console.log(`✓ Flyway 迁移: ${EXPECT.migrations.join(',')}${fractionalNote} (共 ${EXPECT.migrations.length + fractional.length} 个版本${gapNote})`)
} else {
  failures++
  console.log(`✗ Flyway 迁移: 缺 ${missingMig.join(',') || '无'}${phantomGaps.length ? `，声明为空号但文件存在 ${phantomGaps.join(',')}` : ''}${undeclaredMig.length ? `，代码存在但文档未声明 ${undeclaredMig.join(',')}` : ''}`)
}

// ---- 归档目录断言（db/archive-flyway/ 历史完整性）----
// 棘轮记录（D-23-04）：
//   原判据：doc-verify 只校验 db/migration/（当前生效面），归档目录零覆盖。
//   新判据：db/migration/ 与 db/archive-flyway/ **各自**断言——前者恰为 V1-V4
//           （含 AC-1 的 V4__add_signature_key_id），后者恰为 27 个且版本集合精确匹配
//           V4–V21 ∪ V23–V30 ∪ {V29_1}。
//           注意 archive 里也有一个 V4__enterprise_admission.sql：两者版本号相同、
//           靠目录隔离共存，所以「生效面」永远只读 db/migration。
//   为何更强：原判据对归档历史零覆盖（删掉一条归档脚本门禁不会察觉）；新判据同时
//           证明「生效面没有多出来的脚本」+「归档面一条不少也没有被替换」——后一半
//           由集合相等而非计数守护（只数个数会让「删一个旧的、加一个新的」静默通过）。
//   背景：不选「把 listFiles 改成递归」是因为那会把 27 个归档脚本混入生效集合，
//         撑爆「当前生效恰为 V1-V4」（D-23-04 实测理由）。
//
// 期望集合用**字面量**：README 是被守护对象，门禁不能拿它当基准。
// V22 是永久空号（V23 先入库），必须缺席而不是被补上；V29_1 是小数版本，单独占一位。
const EXPECTED_ARCHIVE = [
  'V4', 'V5', 'V6', 'V7', 'V8', 'V9', 'V10', 'V11', 'V12', 'V13', 'V14',
  'V15', 'V16', 'V17', 'V18', 'V19', 'V20', 'V21',
  'V23', 'V24', 'V25', 'V26', 'V27', 'V28', 'V29', 'V29_1', 'V30',
]
console.log('')
check('归档 SQL 文件数', listArchiveScripts().length, EXPECTED_ARCHIVE.length)
{
  const archiveVersionSet = new Set(archiveVersions)
  const expectedArchiveSet = new Set(EXPECTED_ARCHIVE)
  const missingArchive = EXPECTED_ARCHIVE.filter(v => !archiveVersionSet.has(v))
  const extraArchive = [...archiveVersionSet].filter(v => !expectedArchiveSet.has(v))
  if (missingArchive.length === 0 && extraArchive.length === 0) {
    console.log(`✓ 归档版本集合: ${EXPECTED_ARCHIVE.length} 个版本精确匹配（V4–V21 ∪ V23–V30 ∪ {V29_1}，V22 为空号）`)
  } else {
    failures++
    console.log(`✗ 归档版本集合: 缺 ${missingArchive.join(',') || '无'}；多 ${extraArchive.join(',') || '无'}`)
  }
}

// i18n 词条断言
check('前端 i18n 词条 (zh-CN)', zhKeys.size, EXPECT.i18n)
check('前端 i18n 词条 (en-US)', enKeys.size, EXPECT.i18n)
// 对称性与计数是两件不同的事：数量相等但都不等于期望值时，报「不对称」是错误诊断。
if (zhKeys.size !== enKeys.size) {
  failures++
  console.log(`✗ 前端国际化语言包不对称: zh-CN=${zhKeys.size}, en-US=${enKeys.size}`)
} else if (zhKeys.size !== EXPECT.i18n) {
  failures++
  console.log(
    `✗ 前端国际化语言包词条数与 DEV-GUIDE 不符: 实测 zh/en 各 ${zhKeys.size}（两侧对称），文档期望 ${EXPECT.i18n}`
  )
} else {
  console.log(`✓ 前端国际化语言包: zh/en 双语严格对称 (${zhKeys.size} 词条)`)
}

// ---- PROJECT.md 同源断言（第二份文档也必须受门禁保护）----
// 棘轮记录（D-23-05）：
//   原判据：PROJECT.md 的数字**无任何断言**；doc-verify 只读 DEV-GUIDE §11。
//   新判据：九项结构性指标（Controller / Service / Entity / 表 / Repository /
//           前端 api 模块 / 枚举 / Flyway 版本 / i18n）必须同时等于 DEV-GUIDE §11
//           与门禁实测；**端点一项只要求与 DEV-GUIDE §11 文档同源**（它的代码侧
//           保护是 ENDPOINT_FLOOR 下界 + ENDPOINT_DRIFT_TOLERANCE 容差，不是相等）。
//           缺少指标项也算失败。
//   为何更强：原判据让 PROJECT.md 长期漂移而无人发现（169 端点 / 2285 键 /
//           29 个 Flyway 版本同时存在）；新判据把「第二份文档」也纳入同源约束，
//           把「只改一次数字」变成「必须持续同步」。端点不并入「等于实测」是有意
//           为之：那会把合法删死端点判成回归（REQ-S6-01），端点侧改由下界 + 容差
//           守护（偏差 >10 仍会红）。
const projectPath = path.join(ROOT, '.planning/PROJECT.md')
if (!fs.existsSync(projectPath)) {
  // planning 目录可能在发布包中被剥离——显式跳过而不是假红。
  console.log('⚠ 未找到 .planning/PROJECT.md，跳过同源断言')
} else {
  const projectContent = fs.readFileSync(projectPath, 'utf8')
  const baselineStart = projectContent.indexOf('**现状基线**')
  let baseline = ''
  if (baselineStart === -1) {
    failures++
    console.log('✗ PROJECT.md 现状基线: 未找到「**现状基线**」行')
  } else {
    const rest = projectContent.slice(baselineStart)
    const blankAt = rest.search(/\r?\n\s*\r?\n/)
    baseline = blankAt === -1 ? rest : rest.slice(0, blankAt)
  }

  // 每项形如 `N 名词`（数字在前、名词在后），唯一例外是 `i18n N 键`（标签在前）。
  const parsedMetrics = new Map()
  for (const chunk of baseline.split('/')) {
    const m = chunk.match(/(\d+)\s*([^\d]*)/)
    if (!m) continue
    const noun = m[2].trim()
    if (!noun) continue
    // 命中第一个匹配的名词键即归类，避免把同义后缀重复计入
    const key = /api\s*模块/.test(noun) ? 'apiModules'
      : /Flyway\s*版本/.test(noun) ? 'flyway'
        : noun === 'Controller' ? 'controllers'
          : noun === '端点' ? 'endpoints'
            : noun === 'Service' ? 'services'
              : noun === 'Entity' ? 'entities'
                : noun === '表' ? 'tables'
                  : noun === 'Repository' ? 'repositories'
                    : noun === '枚举' ? 'enums'
                      : null
    if (key && !parsedMetrics.has(key)) parsedMetrics.set(key, parseInt(m[1], 10))
  }
  // i18n 标签在数字之前（`i18n 2463 键`），「数字 + 名词」通配抓到的名词会是
  // `键。`，永远匹配不到 i18n，会永久假红。故独立特判。
  const i18nMatch = baseline.match(/i18n\s+([0-9]+)\s*键?/)
  if (i18nMatch) parsedMetrics.set('i18n', parseInt(i18nMatch[1], 10))

  // 九项「等于实测」（实测 = DEV-GUIDE §11 已由上方逐项断言锁死，三方同源）
  const baselineChecks = [
    ['Controller', 'controllers', controllers.length],
    ['端点', 'endpoints', null], // 端点只做文档同源，见下方单独处理
    ['Service', 'services', servicesMain.length + servicesMl.length],
    ['Entity', 'entities', entities.length],
    ['表', 'tables', tableStats.activeCount],
    ['Repository', 'repositories', repos.length],
    ['前端 api 模块', 'apiModules', apiModules.length],
    ['枚举', 'enums', enums.length],
    ['Flyway 版本', 'flyway', migrations.length],
    ['i18n', 'i18n', zhKeys.size],
  ]
  for (const [label, key, actual] of baselineChecks) {
    if (!parsedMetrics.has(key)) {
      failures++
      console.log(`✗ PROJECT.md 现状基线行缺少指标 ${label}`)
      continue
    }
    const docValue = parsedMetrics.get(key)
    if (key === 'endpoints') {
      // 文档↔文档同源：PROJECT.md 必须与 DEV-GUIDE §11 一致；不与实测比较，
      // 以免把「合法删掉死端点」判成回归（REQ-S6-01）。代码侧保护见端点断言块。
      check(`PROJECT.md 现状基线: ${label}（与 §11 同源）`, docValue, EXPECT.endpoints)
    } else {
      check(`PROJECT.md 现状基线: ${label}`, docValue, actual)
    }
  }
}

// 角色校验（四角色在 controller @PreAuthorize 中动态使用，扫描全部 controller 验证）
let rolesOk = true
const allControllerContent = listFiles(controllerDir, '.java')
  .map(f => fs.readFileSync(path.join(controllerDir, f), 'utf8'))
  .join('\n')
for (const role of EXPECT.roles) {
  const inPreAuthorize = allControllerContent.includes(`'${role}'`) || allControllerContent.includes(`"${role}"`)
  if (!inPreAuthorize) { rolesOk = false; console.log(`✗ 角色 ${role} 未在任何 @PreAuthorize 中使用`); failures++ }
}
if (rolesOk) console.log(`✓ 角色权限: ${EXPECT.roles.join(', ')} 均在 @PreAuthorize 中使用`)

console.log(`\n${failures === 0 ? '✅ 全部断言通过 — 文档 (DEV-GUIDE.md §11) 与代码零漂移' : `❌ ${failures} 项漂移 — 请同步 DEV-GUIDE.md §11 或修复对应代码事实`}`)
process.exit(failures === 0 ? 0 : 1)
