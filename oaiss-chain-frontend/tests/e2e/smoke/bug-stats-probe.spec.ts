import { test, type APIRequestContext, type Page } from '@playwright/test'
import fs from 'node:fs'
import path from 'node:path'

const BASE_URL = process.env.BASE_URL || 'http://localhost:5173'
const API_BASE = process.env.API_BASE_URL || 'http://localhost:8080/api/v1'

const USER = { username: 'enterprise001', password: 'admin123' }

type ProbeStatus = 'PASS' | 'FAIL'
interface ProbeResult {
  id: string
  module: string
  status: ProbeStatus
  evidence: string
  actual: string
}

const runId = new Date().toISOString().replace(/[:.]/g, '-')
const outDir = path.join(process.cwd(), 'test-results', `oaiss-bug-stats-${runId}`)
const shotDir = path.join(outDir, 'screenshots')
const results: ProbeResult[] = []
const PROBE_TIMEOUT_MS = 25_000

function ensureDirs() {
  fs.mkdirSync(shotDir, { recursive: true })
}

async function shot(page: Page, name: string): Promise<string> {
  const safe = name.replace(/[^a-zA-Z0-9_-]+/g, '-')
  const file = path.join(shotDir, `${safe}.png`)
  await page.screenshot({ path: file, fullPage: true })
  return path.relative(outDir, file).replace(/\\/g, '/')
}

async function settle(page: Page) {
  await page.waitForLoadState('domcontentloaded', { timeout: 5000 }).catch(() => {})
  await page.waitForTimeout(300)
}

async function apiLogin(request: APIRequestContext): Promise<{ accessToken: string; refreshToken: string }> {
  const r = await request.post(`${API_BASE}/auth/login`, {
    data: { username: USER.username, password: USER.password },
  })
  const body = await r.json()
  if (!r.ok() || !body?.data?.accessToken) throw new Error(`login failed: ${r.status()}`)
  return body.data
}

async function loginAsEnterprise(page: Page, request: APIRequestContext) {
  const tokens = await apiLogin(request)
  await page.goto(BASE_URL, { waitUntil: 'domcontentloaded' })
  await page.evaluate(({ accessToken, refreshToken }) => {
    localStorage.setItem('access_token', accessToken)
    localStorage.setItem('refresh_token', refreshToken)
    sessionStorage.setItem('access_token', accessToken)
    sessionStorage.setItem('refresh_token', refreshToken)
    localStorage.setItem('remember_me', 'true')
  }, tokens)
}

async function record(id: string, module: string, page: Page, fn: () => Promise<string>) {
  let status: ProbeStatus = 'PASS'
  let actual = ''
  try {
    actual = await Promise.race<string>([
      fn(),
      new Promise<string>((_, reject) => {
        setTimeout(() => reject(new Error(`probe timeout after ${PROBE_TIMEOUT_MS}ms`)), PROBE_TIMEOUT_MS)
      }),
    ])
  } catch (e) {
    status = 'FAIL'
    actual = e instanceof Error ? e.message : String(e)
  }
  const evidence = await shot(page, id)
  results.push({ id, module, status, evidence, actual })
}

function writeReport() {
  const jsonPath = path.join(outDir, 'bug-stats-report.json')
  fs.writeFileSync(jsonPath, JSON.stringify({ runId, results }, null, 2))
}

test('bug stats probe', async ({ page, request }) => {
  test.setTimeout(8 * 60 * 1000)
  ensureDirs()
  try {
    await loginAsEnterprise(page, request)

    await record('B1', 'Dashboard', page, async () => {
    await page.goto(`${BASE_URL}/enterprise/company/dashboard`)
    await settle(page)
    const charts = await page.locator('.chart-box').count()
    const cards = await page.locator('.overview-card').count()
    if (charts < 1) throw new Error(`chart-box count=${charts}`)
    if (cards < 1) throw new Error(`overview-card count=${cards}`)
    return `charts=${charts}; cards=${cards}`
  })

    // B2/B3（计算器发电/电网公式）随 15-05 / D-15-13 删除计算器页面而移除：
    // 它们断言的 tab、spinbutton 与结果描述区都已不存在。旧路径现在只是
    // 一条纯重定向，「旧路径可访问」由
    // tests/e2e/v1.1/blockchain-formula-flow.spec.ts 与 S12-01 覆盖。

    await record('B4', 'Market Prediction', page, async () => {
    const consoleErrors: string[] = []
    const onConsole = (msg: { type: () => string; text: () => string }) => {
      if (msg.type() === 'error') consoleErrors.push(msg.text())
    }
    page.on('console', onConsole as never)
    // 16-04 / D-16-05：预测页已删除，图表能力并入交易页的行情走势折叠区。
    // 本探针只做诊断输出（不断言页面结构），改指落点页即可继续捕获 console 错误。
    await page.goto(`${BASE_URL}/enterprise/trading/market`)
    await settle(page)
    await page.waitForTimeout(1500)
    const hasNullMapError = consoleErrors.some(e => e.includes('reading') && e.includes('map'))
    page.off('console', onConsole as never)
    if (hasNullMapError) throw new Error('console has null map runtime error')
    return `consoleErrors=${consoleErrors.length}`
  })

    await record('B5', 'P2P API', page, async () => {
    const tokens = await apiLogin(request)
    const res = await request.post(`${API_BASE}/trade/p2p`, {
      headers: { Authorization: `Bearer ${tokens.accessToken}` },
      data: { tradeType: 2, quantity: 1, unitPrice: 1, remark: 'bug stats probe' },
    })
    const txt = await res.text()
    if (res.status() >= 500) throw new Error(`HTTP ${res.status()} ${txt.slice(0, 240)}`)
    return `status=${res.status()}`
  })

  } finally {
    writeReport()
  }
})
