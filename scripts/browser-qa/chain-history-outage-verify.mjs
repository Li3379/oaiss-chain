#!/usr/bin/env node
// scripts/browser-qa/chain-history-outage-verify.mjs
//
// 「上链履历」在 Fabric 真实停机时的用户层验收（一次性证据，不进 CI）
//
// 证明的是**依赖真的挂了时界面会不会撒谎**：
//   停 peer → 打开报告详情 → 展开「上链履历」→ 必须显示「上链履历暂不可用」+ 刷新按钮，
//   而不是把「读不到」渲染成中性的「链上暂无版本记录」；起回 peer → 点刷新 → 履历恢复；
//   最后断言后端 /actuator/health 回到 200。
//
// 为什么必须真停容器（而不是 mock 一个 500）：
//   mock 只能证明「我的 catch 块会执行」，不能证明 Fabric 掉线时系统会怎样。
//   真实行为见 CarbonService.getReport：BlockchainException 被 catch，chainVersions 留 null
//   （≠ 空列表），前端 chainHistoryState 因此进 error 态。空列表才是「链上确实没有版本」。
//
// 安全性/可恢复性（本脚本的第一原则）：
//   1. 开跑前先快照 peer 的初始状态；**初始就没在跑** → 直接退出 2，绝不替用户做决定；
//   2. 开跑前用 `docker start <peer>` 做一次幂等预检，证明「我们真的有能力把它起回来」；
//   3. stop 之后，无论正常结束、断言失败、未捕获异常还是 Ctrl-C/SIGTERM，
//      都经由 process 'exit' / 信号处理器把 peer 起回来；起不回来以退出码 8 大声失败，
//      绝不静默留在「peer 已停」的环境里。
//
// 为什么打 8080 + 5173（与 login-lockout-verify 同因）：
//   vite 把 /api 硬编码代理到 localhost:8080，让 UI 连一个实例、断言打另一个实例会假绿。
//
// 凭据：本脚本不内置任何口令。必须显式提供 TEST_PASSWORD（企业账号密码），
//       否则退出 2 —— 新增文件不得再往仓库里写明文口令。
//
// 用法（从 scripts/ 目录运行，playwright 由 scripts/package.json 声明）：
//   cd scripts
//   TEST_PASSWORD=*** node browser-qa/chain-history-outage-verify.mjs
//   BASE_URL=http://localhost:5173 API_BASE_URL=http://localhost:8080/api/v1 \
//     ENTERPRISE_USERNAME=enterprise001 REPORT_ID=17 TEST_PASSWORD=*** node ...
//
// 退出码：
//   0  通过
//   2  环境不满足（缺依赖 / 前端或后端不可达 / 缺 TEST_PASSWORD / 找不到可打开的报告）
//   3  前置不成立（peer 初始未运行 / 停机前履历就读不出来 —— 此时结论不可信）
//   4  断言失败
//   8  恢复失败（peer 未能起回；环境需要人工介入）

import { chromium } from 'playwright';
import { execFileSync } from 'child_process';
import os from 'os';
import fs from 'fs';
import path from 'path';

const REPO_ROOT = path.resolve(import.meta.dirname ?? path.dirname(new URL(import.meta.url).pathname), '../..');
const BASE_URL = process.env.BASE_URL || 'http://localhost:5173';
const API_BASE = process.env.API_BASE_URL || 'http://localhost:8080/api/v1';
const PEER_CONTAINER = process.env.PEER_CONTAINER || 'peer0.org1.example.com';
const ENTERPRISE_USERNAME = process.env.ENTERPRISE_USERNAME || 'enterprise001';
const PASSWORD = process.env.TEST_PASSWORD;
const PINNED_REPORT_ID = process.env.REPORT_ID ? Number(process.env.REPORT_ID) : null;

const REPORT_DIR = path.join(REPO_ROOT, '.reports');
const CAPTCHA_SCRIPT = path.join(REPO_ROOT, 'scripts', 'common', 'captcha-code.sh');
const TS = new Date().toISOString().replace(/[:.]/g, '-');
const ARTIFACT_DIR = path.join(REPORT_DIR, `chain-history-outage-${TS}`);

const log = (m) => console.log(m);

class Fail extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

// ── 恢复机制（同步版：'exit' 事件里只能跑同步代码）────────────────────────────
let peerStoppedByUs = false;
let restoreAttempted = false;

function syncSleep(ms) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
}

function docker(args, opts = {}) {
  return execFileSync('docker', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], ...opts }).trim();
}

function peerRunning() {
  try {
    return docker(['inspect', '-f', '{{.State.Running}}', PEER_CONTAINER]) === 'true';
  } catch {
    return false;
  }
}

/**
 * 把 peer 起回来并确认 Running=true。
 * 只能同步执行：process 'exit' 里不允许 await。
 */
function restorePeerSync() {
  if (!peerStoppedByUs || restoreAttempted) return;
  restoreAttempted = true;

  // 刻意**不**用「当前 peerRunning()」做提前返回。
  // 旧写法的问题：docker stop 被 execFileSync timeout 掐掉时，daemon 可能在脚本
  // 已判 Fail 退出之后才真正停完 —— 那一刻 peerRunning() 还是 true，于是直接 return，
  // 进程退出后 peer 永久停在停机态。docker start 对已在运行的容器是成功的 no-op，
  // 所以无条件 start 才安全。
  log(`\n[restore] 正在确保 ${PEER_CONTAINER} 处于运行态 …`);
  try {
    docker(['start', PEER_CONTAINER]);
  } catch (e) {
    console.error(`[RESTORE-FAIL] docker start ${PEER_CONTAINER} 失败：${e.message.split('\n')[0]}`);
    console.error('[RESTORE-FAIL] 环境目前处于「peer 已停」状态，需要人工执行：');
    console.error(`  docker start ${PEER_CONTAINER}`);
    process.exitCode = 8;
    return;
  }

  const deadline = Date.now() + 120_000;
  while (Date.now() < deadline) {
    if (peerRunning()) {
      log(`[restore] ${PEER_CONTAINER} 已启动（Running=true）`);
      // 容器 Running 不等于 peer 可应答；上层会用「履历刷新成功」做真正的恢复断言。
      return;
    }
    syncSleep(2000);
  }
  console.error(`[RESTORE-FAIL] ${PEER_CONTAINER} 在 120s 内未回到 Running=true，需要人工介入`);
  process.exitCode = 8;
}

process.on('exit', restorePeerSync);
process.on('SIGINT', () => {
  log('\n[signal] 收到 SIGINT，开始恢复环境 …');
  restorePeerSync();
  process.exit(process.exitCode || 130);
});
process.on('SIGTERM', () => {
  log('\n[signal] 收到 SIGTERM，开始恢复环境 …');
  restorePeerSync();
  process.exit(process.exitCode || 143);
});
// Windows 上 Ctrl+Break、关闭控制台窗口、部分 taskkill 走的是 SIGBREAK 而不是 SIGINT/SIGTERM。
// 缺这个处理器时，那条路径会让 peer 留在停机态（旧版就漏了它）。
process.on('SIGBREAK', () => {
  log('\n[signal] 收到 SIGBREAK（win32），开始恢复环境 …');
  restorePeerSync();
  process.exit(process.exitCode || 149);
});

// ── HTTP / Redis 小工具 ────────────────────────────────────────────────────
function captchaCode(key) {
  for (let i = 0; i < 3; i += 1) {
    try {
      return execFileSync('bash', [CAPTCHA_SCRIPT, '--db', '0', key], {
        cwd: REPO_ROOT,
        encoding: 'utf8',
        stdio: ['ignore', 'pipe', 'pipe'],
      }).trim();
    } catch {
      // 键可能还没写进 Redis，短暂重试
    }
  }
  return '';
}

async function apiLogin() {
  const capRes = await fetch(`${API_BASE}/auth/captcha`, { method: 'POST' });
  const capBody = await capRes.json().catch(() => ({}));
  const key = capBody?.data?.captchaKey;
  if (!key) throw new Fail(2, `取验证码失败（${API_BASE}/auth/captcha）`);
  const code = captchaCode(key);
  if (!code) throw new Fail(2, `无法从 Redis DB0 取到验证码明文（key=${key}）`);

  const res = await fetch(`${API_BASE}/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      username: ENTERPRISE_USERNAME,
      password: PASSWORD,
      captchaKey: key,
      captcha: code,
    }),
  });
  const body = await res.json().catch(() => ({}));
  const token = body?.data?.accessToken;
  if (!token) throw new Fail(2, `登录失败：HTTP ${res.status} code=${body?.code}（TEST_PASSWORD 是否正确？）`);
  return { token, refreshToken: body?.data?.refreshToken || '' };
}

async function pickReportId(token) {
  if (PINNED_REPORT_ID) return PINNED_REPORT_ID;
  const res = await fetch(`${API_BASE}/carbon/my-reports?page=1&size=50`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  const body = await res.json().catch(() => ({}));
  const records = body?.data?.content ?? [];
  if (records.length === 0) {
    throw new Fail(2, `${ENTERPRISE_USERNAME} 名下没有碳报告，无法打开详情页；先造一份或显式指定 REPORT_ID`);
  }
  // 优先选已上链（有 txHash）的报告：这样「恢复后」能看到真实版本行，而不只是空态。
  const onChain = records.find((r) => r?.blockchainTxHash);
  return (onChain ?? records[0]).id;
}

async function fetchChainVersions(token, reportId) {
  const res = await fetch(`${API_BASE}/carbon/reports/${reportId}?includeChainHistory=true`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  const body = await res.json().catch(() => ({}));
  return {
    status: res.status,
    code: body?.code,
    hasField: body?.data ? Object.prototype.hasOwnProperty.call(body.data, 'chainVersions') : false,
    versions: body?.data?.chainVersions ?? null,
  };
}

async function healthStatus() {
  try {
    const res = await fetch(`${API_BASE}/actuator/health`, { signal: AbortSignal.timeout(10_000) });
    return res.status;
  } catch {
    return 0;
  }
}

// ── 主流程 ─────────────────────────────────────────────────────────────────
async function main() {
  if (!fs.existsSync(CAPTCHA_SCRIPT)) throw new Fail(2, `缺少取码脚本：${CAPTCHA_SCRIPT}`);
  if (!PASSWORD) {
    throw new Fail(2, '缺少 TEST_PASSWORD 环境变量。本脚本不内置口令：请 TEST_PASSWORD=… 显式传入');
  }
  fs.mkdirSync(ARTIFACT_DIR, { recursive: true });

  let passed = 0;
  let failed = 0;
  const check = (cond, msg) => {
    if (cond) { passed += 1; log(`  [PASS] ${msg}`); }
    else { failed += 1; log(`  [FAIL] ${msg}`); }
    return cond;
  };

  log(`链路停机验收：${BASE_URL} / ${API_BASE} / peer=${PEER_CONTAINER}`);
  log(`产物目录：${ARTIFACT_DIR}`);

  // ── 0. 快照初始状态 + 恢复能力预检 ──────────────────────────────────────
  log('\n【0】初始状态与恢复能力预检');
  const wasRunning = peerRunning();
  if (!wasRunning) {
    throw new Fail(3, `${PEER_CONTAINER} 初始就未运行。本脚本不会替你启动一个你没启动的容器；`
      + ` 请先 docker start ${PEER_CONTAINER} 再跑`);
  }
  log(`  [PASS] ${PEER_CONTAINER} 初始 Running=true（脚本停止后必须恢复到这个状态）`);

  // 幂等预检：容器已在跑时 docker start 是 no-op，但能证明命令可用、权限足够。
  try {
    docker(['start', PEER_CONTAINER]);
    log('  [PASS] `docker start` 预检成功（证明脚本有能力把 peer 起回来）');
  } catch (e) {
    throw new Fail(3, `\`docker start ${PEER_CONTAINER}\` 预检失败，先修权限/容器再跑：${e.message.split('\n')[0]}`);
  }

  const healthBefore = await healthStatus();
  if (healthBefore !== 200 && healthBefore !== 503) throw new Fail(2, `后端不可达（health=${healthBefore}）`);
  log(`  [PASS] 后端健康端点可达（${healthBefore}）`);

  const frontStatus = await fetch(BASE_URL).then((r) => r.status).catch(() => 0);
  if (frontStatus !== 200) {
    throw new Fail(2, `前端 dev server 不可达（${BASE_URL}，status=${frontStatus}）；先在 oaiss-chain-frontend 跑 npm run dev`);
  }
  log(`  [PASS] 前端可达（${frontStatus}）`);

  const { token, refreshToken } = await apiLogin();
  log(`  [PASS] ${ENTERPRISE_USERNAME} 登录成功`);

  const reportId = await pickReportId(token);
  log(`  使用报告 ID=${reportId}`);

  // ── 1. 停机前：履历必须真的读得出来（否则「暂不可用」毫无信息量）────────
  log('\n【1】停机前基线：履历读得出来');
  const before = await fetchChainVersions(token, reportId);
  if (!(before.status === 200 && before.versions !== null)) {
    throw new Fail(3, `停机前履历就读不出来（HTTP ${before.status}, chainVersions=${JSON.stringify(before.versions)}），`
      + '无法把「暂不可用」归因于停机。先确认 Fabric/链码正常再跑');
  }
  log(`  [PASS] 停机前 chainVersions 非 null（${before.versions.length} 个版本）`);

  // ── 2. 停 peer ───────────────────────────────────────────────────────────
  log('\n【2】停止 peer（此时起，任何退出路径都必须恢复）');
  peerStoppedByUs = true;
  try {
    docker(['stop', PEER_CONTAINER], { timeout: 120_000 });
  } catch (e) {
    // docker stop 可能在超时边缘返回非 0；以实际状态为准
    log(`  [warn] docker stop 返回非 0：${e.message.split('\n')[0]}`);
  }
  let stopDeadline = Date.now() + 60_000;
  while (Date.now() < stopDeadline && peerRunning()) await new Promise((r) => setTimeout(r, 1000));
  if (!check(!peerRunning(), `${PEER_CONTAINER} 已停止（Running=false）`)) {
    throw new Fail(3, 'peer 未能在 60s 内停止，停机场景不成立');
  }

  // 后端契约：HTTP 200 + chainVersions 字段在、值为 null（≠ 空数组）
  const during = await fetchChainVersions(token, reportId);
  check(during.status === 200, `停机时详情端点仍 200（辅助信息不拖垮主数据），实际 ${during.status}`);
  check(during.hasField && during.versions === null,
    `停机时 chainVersions 为 null（≠ []），实际 hasField=${during.hasField} value=${JSON.stringify(during.versions)}`);

  // ── 3. 浏览器：打开详情 → 展开上链履历 → 断言 error 态 ─────────────────
  log('\n【3】用户层：展开「上链履历」应显示「暂不可用」+ 刷新按钮');
  const browser = await chromium.launch();
  let page;
  try {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    // 在任何页面脚本之前注入登录态（键名对齐 utils/auth.ts）
    // 同时把「新用户 3 步上手」标记为已完成：那个 el-dialog 会盖住整页、
    // 拦截所有点击（layout/index.vue:180 的键按 userId 隔离）。
    await context.addInitScript(({ access, refresh }) => {
      localStorage.setItem('access_token', access);
      if (refresh) localStorage.setItem('refresh_token', refresh);
      localStorage.setItem('remember_me', 'true');
      try {
        const payload = JSON.parse(atob(access.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')));
        if (payload?.exp) localStorage.setItem('token_expiry', String(payload.exp * 1000));
        localStorage.setItem('oaiss_guided_tour_done', '1');
        if (payload?.userId) localStorage.setItem(`oaiss_guided_tour_done:${payload.userId}`, '1');
      } catch { /* 非 JWT 就交给页面自己处理 */ }
    }, { access: token, refresh: refreshToken });

    page = await context.newPage();
    await page.goto(`${BASE_URL}/enterprise/carbon/reports/${reportId}`, {
      waitUntil: 'domcontentloaded',
      timeout: 60_000,
    });

    // 双保险：即便引导仍弹出（存储被重置等），也要先关掉它再继续。
    const tourSkip = page.locator('.guided-tour-dialog').getByRole('button', { name: '跳过' });
    if (await tourSkip.isVisible().catch(() => false)) {
      await tourSkip.click().catch(() => {});
      await page.waitForTimeout(300);
    }

    const collapse = page.locator('[data-testid="chain-history"] .el-collapse-item__header');
    await collapse.waitFor({ state: 'visible', timeout: 60_000 });
    await collapse.click();

    // error 态：文案 + 刷新按钮（axios 超时 15s×3 次重试，给足 120s）
    const errorBox = page.locator('.chain-history-state', { hasText: '上链履历暂不可用' });
    await errorBox.waitFor({ state: 'visible', timeout: 120_000 });
    check(true, '出现「上链履历暂不可用」');
    const refreshBtn = errorBox.getByRole('button', { name: '刷新' });
    check(await refreshBtn.isVisible().catch(() => false), 'error 态内有「刷新」按钮');
    const tableCount = await page.locator('.chain-history-table').count();
    check(tableCount === 0, '停机时没有渲染版本表格（读不到 ≠ 空列表）');

    await page.screenshot({ path: path.join(ARTIFACT_DIR, 'outage.png'), fullPage: false });

    // ── 4. 起回 peer ─────────────────────────────────────────────────────
    log(`\n【4】恢复 ${PEER_CONTAINER}`);
    docker(['start', PEER_CONTAINER]);
    stopDeadline = Date.now() + 120_000;
    while (Date.now() < stopDeadline && !peerRunning()) await new Promise((r) => setTimeout(r, 1000));
    if (!check(peerRunning(), `${PEER_CONTAINER} 已恢复 Running=true`)) {
      throw new Fail(8, 'peer 未能在 120s 内恢复；环境需要人工介入');
    }

    // 容器 Running 只是第一步；真正的恢复断言是「点刷新后履历回来了」。
    let recovered = false;
    for (let attempt = 1; attempt <= 6 && !recovered; attempt += 1) {
      const stillError = await errorBox.isVisible().catch(() => false);
      if (stillError) {
        await refreshBtn.click({ timeout: 10_000 }).catch(() => {});
      }
      const deadline = Date.now() + 40_000;
      while (Date.now() < deadline) {
        const errVisible = await errorBox.isVisible().catch(() => false);
        const tableVisible = await page.locator('.chain-history-table').isVisible().catch(() => false);
        const emptyVisible = await page.getByText('链上暂无该报告的版本记录').isVisible().catch(() => false);
        if (!errVisible && (tableVisible || emptyVisible)) { recovered = true; break; }
        await page.waitForTimeout(1000);
      }
      if (!recovered) log(`  第 ${attempt} 次刷新后仍未恢复，重试 …`);
    }
    check(recovered, '起回 peer 后点「刷新」：error 态消失，履历恢复（表格或空态）');
    await page.screenshot({ path: path.join(ARTIFACT_DIR, 'recovered.png'), fullPage: false });

    // 恢复后的后端事实（防止只是 UI 缓存变了）
    const after = await fetchChainVersions(token, reportId);
    check(after.status === 200 && after.versions !== null,
      `恢复后 chainVersions 非 null（${Array.isArray(after.versions) ? after.versions.length : after.versions} 个版本）`);

    // ── 5. health 200 ────────────────────────────────────────────────────
    log('\n【5】后端健康端点');
    let health = 0;
    for (let i = 0; i < 12; i += 1) {
      health = await healthStatus();
      if (health === 200) break;
      await page.waitForTimeout(3000);
    }
    check(health === 200, `起回 peer 后 /actuator/health = 200（实际 ${health}）`);
  } finally {
    await browser.close().catch(() => {});
  }

  log(`\n  断言 ${passed + failed} 条 / 失败 ${failed} 条`);
  log(`  产物：${ARTIFACT_DIR}`);

  // 证据清单（受跟踪）：截图不可 diff、且两次运行 sha 相同，所以"跑过且通过"以这份 JSON 为准。
  // 见 docs/证据归档/manifests/README.md
  const manifestDir = path.join(REPO_ROOT, 'docs', '证据归档', 'manifests');
  fs.mkdirSync(manifestDir, { recursive: true });
  const manifestPath = path.join(
    manifestDir,
    `chain-history-outage-${new Date().toISOString().replace(/[:.]/g, '-')}.json`,
  );
  fs.writeFileSync(
    manifestPath,
    `${JSON.stringify({
      topic: 'chain-history-outage',
      at: new Date().toISOString(),
      exit: failed > 0 ? 4 : 0,
      assertions: passed + failed,
      failed,
      host: os.hostname(),
      keyFacts: { peerContainer: PEER_CONTAINER, reportId, artifactDir: ARTIFACT_DIR },
    }, null, 2)}\n`,
    'utf8',
  );
  log(`  [manifest] ${manifestPath}`);

  if (failed > 0) throw new Fail(4, `用户层验收未通过（${failed} 条断言失败）`);
}

main()
  .then(() => {
    log('  结论：PASS');
  })
  .catch((e) => {
    if (e instanceof Fail) {
      console.error(`\n[FATAL] ${e.message}`);
      process.exitCode = e.code;
    } else {
      console.error(`\n[FATAL] 未捕获异常：${e?.stack || e}`);
      process.exitCode = 4;
    }
  })
  .finally(() => {
    // 双保险：main 正常/异常都会走到这里；'exit' 处理器再做一次（有 restoreAttempted 去重）
    restorePeerSync();
  });
