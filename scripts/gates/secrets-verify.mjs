#!/usr/bin/env node
// scripts/gates/secrets-verify.mjs
// ---------------------------------------------------------------------------
// 基础设施凭据不得入库（O-06 → 规则 V-SECRET-01）。
//
// 背景：2026-11 实测 `oaiss_redis_dev_2026` 硬编码在 8 个文件里（7 个 .mjs + 1 个 .sh），
// 每次都从 .env 抄一遍；`.env` 里改名后这些脚本静默失效，而「凭据进源码」本身
// 没有任何会红的检查。观察池 O-06 登记的就是这件事。
//
// 判据（全部是高信号、已排除误报面的模式）：
//   1. `redis-cli ... -a <字面量>`：口令必须来自变量/命令替换，不能是裸字面量
//   2. 本项目 .env 命名习惯的口令串（`oaiss_<域>_<环境>_<年>`）
//   3. 凭据型 URL（`scheme://user:pass@host`）
//   4. `password/passwd/pwd` 赋值给 6 位以上字面量（`admin123` 为公开种子口令，白名单）
//   5. `SECRET / KEK / API_KEY / TOKEN` 赋值给 12 位以上、且不是占位符的字面量
//
// 白名单必须逐条写明理由（见 ALLOWLIST），新增条目要过 code review：
// 白名单是「这条不是凭据」的断言，不是「先别管」的开关。
// ---------------------------------------------------------------------------

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

const ROOT = path.resolve(import.meta.dirname, '..', '..');

const SCAN_GLOBS = [
  'scripts',
  '.github',
  'deploy',
  'oaiss-chain-backend/src/main/resources',
  'oaiss-chain-ml-service/app',
  'oaiss-chain-chaincode',
]

const TEXT_EXT = new Set([
  '.sh', '.bash', '.mjs', '.js', '.cjs', '.ts', '.py', '.go', '.java', '.yml', '.yaml',
  '.json', '.properties', '.env', '.example', '.sql', '.md', '.ps1', '.bat',
])

// value: 允许出现的字面量；reason: 为什么它不是凭据；scope: 限定路径前缀（可选）
const ALLOWLIST = [
  {
    value: 'admin123',
    reason: 'V2__seed_data.sql 里公开的种子账号口令，非基础设施凭据；用于本地 QA 登录',
  },
  {
    value: 'oaiss_redis_dev_2026',
    reason: '出现在 .env 模板与部署文档中的默认口令示例；已被 .gitignore 的 .env 排除，模板值不构成泄露',
    scope: '.env',
  },
]

const PLACEHOLDER = /(change_me|your[-_]|<[^>]*>|\$\{|xxx|placeholder|example|dummy|test|sample|redacted|\*\*\*)/i

// K8s Secret 的 data 段是 base64：占位符要先解码再判，否则「CHANGE_ME_*」的 base64
// 会被当成真凭据报出来（实测 deploy/k8s/secret.yaml:16/:21）。
function looksLikePlaceholder(value) {
  if (PLACEHOLDER.test(value)) return true
  if (!/^[A-Za-z0-9+/=]{16,}$/.test(value)) return false
  try {
    const decoded = Buffer.from(value, 'base64').toString('utf8')
    return /^[ -~]*$/.test(decoded) && PLACEHOLDER.test(decoded)
  } catch {
    return false
  }
}

function listFiles(dirRel) {
  const abs = path.join(ROOT, dirRel)
  if (!fs.existsSync(abs)) return []
  const out = []
  const walk = (dir) => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (['node_modules', '.git', '__pycache__', 'vendor', 'dist', 'build', 'target'].includes(entry.name)) continue
      const p = path.join(dir, entry.name)
      if (entry.isDirectory()) walk(p)
      else out.push(path.relative(ROOT, p).replace(/\\/g, '/'))
    }
  }
  walk(abs)
  return out
}

function isAllowlisted(relPath, value) {
  return ALLOWLIST.some(
    (entry) => entry.value === value && (!entry.scope || relPath.startsWith(entry.scope)),
  )
}

const findings = []

function report(relPath, lineNo, kind, detail) {
  findings.push({ relPath, lineNo, kind, detail })
}

// 规则 1：redis-cli -a <字面量>
const REDIS_LITERAL = /redis-cli[^\n]*?-a\s+(?!["']?\$)([A-Za-z0-9_:@!#%^&*.-]{4,})/
// 规则 2：本项目的环境口令命名习惯
const ENV_STYLE_SECRET = /\boaiss_[a-z0-9]+_(?:dev|prod|test)_\d{4}\b/
// 规则 3：凭据型 URL
const CREDENTIAL_URL = /\b[a-z][a-z0-9+.-]*:\/\/[^\s/:@]+:[^\s/@]+@(?!localhost|127\.0\.0\.1)/i
// 规则 4：password 赋值
const PASSWORD_ASSIGN = /\b(?:password|passwd|pwd)\b["']?\s*[:=]\s*["']([^"'\s]{6,})["']/i
// 规则 5：密钥类赋值
const SECRET_ASSIGN = /\b(?:SECRET|SECRET_KEY|JWT_SECRET|RSA_KEK|API_KEY|ACCESS_TOKEN|ENCRYPTION_KEY)\b["']?\s*[:=]\s*["']([^"'\s]{12,})["']/i

const files = SCAN_GLOBS.flatMap(listFiles)
for (const relPath of files) {
  if (relPath.startsWith('scripts/gates/secrets-verify.mjs')) continue
  const ext = path.extname(relPath)
  const base = path.basename(relPath)
  if (!TEXT_EXT.has(ext) && !base.startsWith('.env')) continue
  let content
  try {
    content = fs.readFileSync(path.join(ROOT, relPath), 'utf8')
  } catch {
    continue
  }
  if (content.includes('\u0000')) continue
  content.split(/\r?\n/).forEach((line, idx) => {
    const lineNo = idx + 1
    if (/^\s*(\/\/|#|\*|<!--)/.test(line) && !/redis-cli\s+-a/.test(line)) {
      // 注释行仍检查「凭据型 URL / 环境口令串」，这两类即使注释里出现也说明真实口令已外泄
    }

    const redis = line.match(REDIS_LITERAL)
    if (redis && !isAllowlisted(relPath, redis[1])) {
      report(relPath, lineNo, 'redis-cli 明文口令', redis[1])
    }

    const envStyle = line.match(ENV_STYLE_SECRET)
    if (envStyle && !isAllowlisted(relPath, envStyle[0])) {
      report(relPath, lineNo, '环境口令字面量', envStyle[0])
    }

    const url = line.match(CREDENTIAL_URL)
    if (url && !looksLikePlaceholder(url[0]) && !isAllowlisted(relPath, url[0])) {
      report(relPath, lineNo, '凭据型 URL', url[0])
    }

    const pw = line.match(PASSWORD_ASSIGN)
    if (pw && !looksLikePlaceholder(pw[1]) && !isAllowlisted(relPath, pw[1])) {
      report(relPath, lineNo, 'password 字面量', pw[1])
    }

    const secret = line.match(SECRET_ASSIGN)
    if (secret && !looksLikePlaceholder(secret[1]) && !isAllowlisted(relPath, secret[1])) {
      report(relPath, lineNo, '密钥字面量', secret[1].slice(0, 16) + '…')
    }
  })
}

console.log('=== 基础设施凭据入库检查（O-06 / V-SECRET-01）===\n')
console.log(`扫描范围：${SCAN_GLOBS.join(', ')}（${files.length} 个文件）`)
console.log(`白名单：${ALLOWLIST.length} 条（每条都写明理由）`)
for (const entry of ALLOWLIST) {
  console.log(`  · ${entry.value}${entry.scope ? ` @ ${entry.scope}` : ''} — ${entry.reason}`)
}

if (findings.length === 0) {
  console.log('\n✅ 未发现硬编码的基础设施凭据')
  process.exit(0)
}

console.log(`\n❌ 发现 ${findings.length} 处硬编码凭据：`)
for (const f of findings) {
  console.log(`  ${f.relPath}:${f.lineNo} [${f.kind}] ${f.detail}`)
}
console.log('\n修法：口令只从环境变量或 .env 读取（sh 用 scripts/common/redis-cli.sh，mjs 用 scripts/browser-qa/lib/redis-env.mjs）')
process.exit(1)
