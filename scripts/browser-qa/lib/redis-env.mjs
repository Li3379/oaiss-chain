// scripts/browser-qa/lib/redis-env.mjs
// ---------------------------------------------------------------------------
// 浏览器 QA 脚本取 Redis 密码/读键的唯一入口。
//
// 为什么要有这个文件：2026-11 之前有 7 个 .mjs 各自写
//   `docker exec oaiss-redis redis-cli -a <明文口令> get "captcha:..."`，
// 把基础设施口令抄进源码（O-06）。口令只在 .env 里有一份真相源，抄进来既会过期，
// 也让 `scripts/gates/secrets-verify.mjs` 无法把「基础设施凭据不得入库」变成会红的断言。
//
// 读取顺序：process.env.REDIS_PASSWORD → <repo>/.env 的 REDIS_PASSWORD 行。
// 不 source / 不 eval .env（那会执行文件内容并污染调用方环境）。
// ---------------------------------------------------------------------------

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

const REPO_ROOT = path.resolve(import.meta.dirname, '..', '..', '..');

export function redisPassword() {
  if (process.env.REDIS_PASSWORD) return process.env.REDIS_PASSWORD;
  const envPath = path.join(REPO_ROOT, '.env');
  if (!fs.existsSync(envPath)) return '';
  for (const rawLine of fs.readFileSync(envPath, 'utf8').split(/\r?\n/)) {
    const m = rawLine.match(/^REDIS_PASSWORD=(.*)$/);
    if (!m) continue;
    return m[1].trim().replace(/^["']|["']$/g, '');
  }
  return '';
}

/** 在指定库执行一条 redis-cli 命令，返回去掉 \r 的标准输出（失败返回空串）。 */
export function redisCli(db, ...args) {
  const pw = redisPassword();
  if (!pw) return '';
  try {
    return execFileSync(
      'docker',
      ['exec', process.env.REDIS_CONTAINER || 'oaiss-redis', 'redis-cli', '-n', String(db), '-a', pw, '--no-auth-warning', ...args],
      { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] },
    ).replace(/\r/g, '');
  } catch {
    return '';
  }
}

/** 读取图形验证码明文（fail 时返回空串，调用方自行判定）。 */
export function captchaCode(key) {
  return redisCli(0, 'GET', `captcha:${key}`).trim().split('\n').pop().trim();
}
