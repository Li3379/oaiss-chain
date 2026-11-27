// scripts/browser-qa/login-lockout-verify.mjs
//
// Phase 10「登录三态」的用户层验收（一次性证据，不进 CI）
//
// 证明的不是 API 契约（那由 scripts/api/login-3state-test.sh 用隔离实例 + DB15 证明），
// 而是**用户在界面上能否看见并分辨锁定**：连续 5 次密码错后，登录页表单内出现
// 常驻 el-alert（login.lockedWait，含剩余分钟），而不是只有 2 秒就消失的 toast。
//
// 为什么直接打 8080 + 5173（不复用隔离实例）：
//   vite.config.js:147,155 把 /api **硬编码**代理到 localhost:8080，API_BASE_URL 对
//   浏览器无效。若让 UI 连 8080、断言打别的端口，就会出现「页面弹了 alert、隔离实例
//   零流量」的假绿。UI 与断言同源是唯一不会假绿的做法。
//
// 隔离只靠探针用户名 __probe_ui__：
//   - 不碰真实账号；不做登出（避免 8080 上 logout 触发的全局会话吊销）；
//   - 收尾 DEL login_fail:__probe_ui__，锁定状态全在 Redis，删除即恢复；
//   - 每轮必须重新取码：验证码一次性消费，且失败后页面会 refreshCaptcha()。
//
// 用法（必须从 scripts/ 目录运行，playwright 由 scripts/package.json 声明）：
//   cd scripts && node browser-qa/login-lockout-verify.mjs
//   BASE_URL=http://localhost:5173 API_BASE_URL=http://localhost:8080/api/v1 node ...
//
// 退出码：0 通过 / 2 环境不满足 / 3 前置不成立（8080 不是含 2018 的构建）/ 4 断言失败

import { chromium } from 'playwright';
import { execFileSync } from 'child_process';
import fs from 'fs';
import path from 'path';

const REPO_ROOT = path.resolve(import.meta.dirname ?? path.dirname(new URL(import.meta.url).pathname), '../..');
const BASE_URL = process.env.BASE_URL || 'http://localhost:5173';
const API_BASE = process.env.API_BASE_URL || 'http://localhost:8080/api/v1';
const PROBE = '__probe_ui__';
const PRECHECK = '__probe_precheck__';
const WRONG_PASSWORD = 'wrong-pass-123';
const REPORT_DIR = path.join(REPO_ROOT, '.reports');
const CAPTCHA_SCRIPT = path.join(REPO_ROOT, 'scripts', 'common', 'captcha-code.sh');

const log = (m) => console.log(m);
const fail = (code, m) => { console.error(`[FATAL] ${m}`); process.exit(code); };

function ensureEnv() {
  if (!fs.existsSync(CAPTCHA_SCRIPT)) fail(2, `缺少取码脚本：${CAPTCHA_SCRIPT}`);
  fs.mkdirSync(REPORT_DIR, { recursive: true });
}

function captchaCode(key) {
  for (let i = 0; i < 3; i += 1) {
    try {
      return execFileSync('bash', [CAPTCHA_SCRIPT, '--db', '0', key], {
        cwd: REPO_ROOT,
        encoding: 'utf8',
        stdio: ['ignore', 'pipe', 'pipe'],
      }).trim();
    } catch {
      // 键可能还没落到 Redis（或已被消费），短暂重试
    }
  }
  return '';
}

function redisCli(args) {
  return execFileSync('bash', ['-c', `source '${REPO_ROOT}/scripts/common/redis-cli.sh' && redis_cli 0 ${args.join(' ')}`], {
    cwd: REPO_ROOT,
    encoding: 'utf8',
  }).trim();
}

async function freshCaptchaKey() {
  const res = await fetch(`${API_BASE}/auth/captcha`, { method: 'POST' });
  const body = await res.json();
  return body?.data?.captchaKey ?? '';
}

async function loginViaApi(username, password, captchaKey, captcha) {
  const payload = captchaKey
    ? { username, password, captchaKey, captcha }
    : { username, password };
  const res = await fetch(`${API_BASE}/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
  let body = {};
  try { body = await res.json(); } catch { /* 非 JSON */ }
  return { status: res.status, code: body?.code, retryAfterMinutes: body?.data?.retryAfterMinutes };
}

// ── 前置 1：8080 必须跑的是含 2018 的构建 ────────────────────────────────────
// HEAD 的 ErrorCode 只有 2000/2001；若 8080 是旧构建，第 5 次仍是 2001，页面上
// 永远不会出现锁定提示 —— 这是假红。用独立探针账号 (__probe_precheck__) 试一次。
async function precheck() {
  redisCli(['DEL', `login_fail:${PRECHECK}`]);
  let last = null;
  for (let i = 1; i <= 5; i += 1) {
    const key = await freshCaptchaKey();
    const code = captchaCode(key);
    if (!code) fail(3, `第 ${i} 次取码失败（Redis DB0 无该键，可能是验证码已消费或 Redis 抖动）`);
    last = await loginViaApi(PRECHECK, WRONG_PASSWORD, key, code);
  }
  redisCli(['DEL', `login_fail:${PRECHECK}`]);
  if (last?.code !== 2018) {
    fail(3, `8080 第 5 次失败返回 code=${last?.code}（期望 2018）。当前 8080 不是含三态实现的构建，`
      + '先构建/重启后端再跑本验收；否则页面永远等不到锁定提示。');
  }
  log(`  [PASS] 前置：8080 第 5 次失败 → 2018（构建正确）`);
}

// ── 子流程 ─────────────────────────────────────────────────────────────────
async function main() {
  ensureEnv();
  log(`Phase 10 用户层验收：${BASE_URL} / ${API_BASE}`);

  const health = await fetch(`${API_BASE}/actuator/health`).then((r) => r.status).catch(() => 0);
  if (health !== 200 && health !== 503) fail(2, `后端不可达（${API_BASE}，health=${health}）`);
  const front = await fetch(BASE_URL).then((r) => r.status).catch(() => 0);
  if (front !== 200) fail(2, `前端 dev server 不可达（${BASE_URL}，status=${front}）；先在 oaiss-chain-frontend 跑 npm run dev`);

  await precheck();
  redisCli(['DEL', `login_fail:${PROBE}`]);

  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });

  // 抓页面自己那一把 captchaKey（它只存在 Vue ref 里，DOM 中拿不到）
  let latestKey = '';
  page.on('response', async (res) => {
    if (!res.url().includes('/captcha/generate')) return;
    try {
      const body = await res.json();
      if (body?.data?.captchaKey) latestKey = body.data.captchaKey;
    } catch { /* ignore */ }
  });

  await page.goto(`${BASE_URL}/login`, { waitUntil: 'networkidle' });

  const accountInput = page.locator('input[placeholder="请输入账号"]');
  const passwordInput = page.locator('input[placeholder="请输入密码"]');
  const captchaInput = page.locator('input[placeholder="请输入验证码"]');
  const submitBtn = page.locator('button.submit-btn');
  const lockAlert = page.locator('.lock-notice');

  for (let attempt = 1; attempt <= 5; attempt += 1) {
    // 等页面拿到当前这轮的 key（首屏或失败后的 refreshCaptcha）
    for (let wait = 0; wait < 20 && !latestKey; wait += 1) await page.waitForTimeout(100);
    if (!latestKey) fail(4, `第 ${attempt} 次：页面未取得 captchaKey（未观察到 /captcha/generate 响应）`);
    const code = captchaCode(latestKey);
    if (!code) fail(4, `第 ${attempt} 次：无法从 Redis 取到 ${latestKey} 的验证码`);

    await accountInput.fill(PROBE);
    await passwordInput.fill(WRONG_PASSWORD);
    await captchaInput.fill(code);
    const consumedKey = latestKey;
    latestKey = ''; // 失败后页面会刷新验证码，等新的 key
    await submitBtn.click();

    // 等本轮结果：要么出现「还可再试 N 次」toast，要么出现锁定常驻提示
    await page.waitForTimeout(1200);
    const locked = await lockAlert.isVisible().catch(() => false);
    log(`  第 ${attempt} 次：key=${consumedKey}${locked ? ' → 出现锁定提示' : ''}`);
  }

  // ── 断言：锁定常驻提示 ────────────────────────────────────────────────────
  let passed = 0;
  let failed = 0;
  const check = (cond, msg) => { if (cond) { passed += 1; log(`  [PASS] ${msg}`); } else { failed += 1; log(`  [FAIL] ${msg}`); } };

  const visible = await lockAlert.isVisible().catch(() => false);
  check(visible, '登录页出现表单内常驻锁定提示（.lock-notice / el-alert）');
  const text = visible ? (await lockAlert.innerText()).replace(/\s+/g, ' ').trim() : '';
  check(/密码错误次数过多/.test(text), `提示文案含「密码错误次数过多」（实际：${text || '<空>'}）`);
  check(/\d+\s*分钟/.test(text), `提示文案含剩余分钟（实际：${text || '<空>'}）`);

  const ts = new Date().toISOString().replace(/[:.]/g, '-');
  const shot = path.join(REPORT_DIR, `login-lockout-${ts}.png`);
  await page.screenshot({ path: shot, fullPage: false });
  log(`  截图：${shot}`);

  await browser.close();
  redisCli(['DEL', `login_fail:${PROBE}`]);
  log(`  [cleanup] login_fail:${PROBE} 已删除`);

  log(`\n  断言 ${passed + failed} 条 / 失败 ${failed} 条`);
  if (failed > 0) fail(4, `用户层验收未通过（${failed} 条断言失败）`);
  log('  结论：PASS');
}

main().catch((e) => fail(4, `未捕获异常：${e?.stack || e}`));
