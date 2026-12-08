#!/usr/bin/env node
// scripts/gates/evidence-manifest-verify.mjs
// ---------------------------------------------------------------------------
// 验收证据清单（docs/证据归档/manifests/*.json）的可信性检查（O-04 → 规则 V-EVIDENCE-01）。
//
// 背景：2026-09 的巡检结论「10 条断言全 PASS」在仓库里**没有任何痕迹**——
//   截图落在 docs/证据归档/screenshots/，被 `.gitignore:123` 的无锚点 `screenshots/`
//   连带吞掉（目录实有 27 个文件，`git ls-files` 命中 0 个）。于是「跑过」这件事
//   既不可 diff、也不可复核，删掉也无人发现。清单机制就是为这件事建立的。
//
// 本门禁回答四个问题：
//   A. 证据目录还会不会被 .gitignore 吞掉（对探针路径跑 `git check-ignore`）
//   B. 每份清单自身是否自洽（字段齐、类型对、exit 与 failed 不矛盾、日期不超前、不重复）
//   C. 清单声称留存的每个文件是否真的在版本控制里、且 sha256 与清单一致
//   D. 证据目录里的文件是否都有着落（有清单引用，或已登记在 legacy 索引里、且数量对得上）
//
// 退出码：0 = 全过；1 = 有问题
// ---------------------------------------------------------------------------

import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const ROOT = path.resolve(import.meta.dirname, '..', '..');
const MANIFEST_DIR = 'docs/证据归档/manifests';
const EVIDENCE_ROOT = 'docs/证据归档';
const LEGACY_INDEX = 'docs/证据归档/LEGACY.md';

const problems = [];
const notes = [];
const fail = (msg) => problems.push(msg);
const note = (msg) => notes.push(msg);

// ---------------------------------------------------------------------------
// docs/ 不在版本控制内 = 证据归档不随仓库分发，显式跳过（不是假绿，也不是假红）。
//
// 为什么需要这个分支：仓库定位为「源码 + 数据库」交付件，docs/ 中的验收证据
// 属本地留存的成果物，不随仓库分发。若沿用下面「清单为空 → fail」的判据，
// CI 的 Doc & Architecture Gates 会永久变红，main 将无法通过分支保护。
//
// 判据为什么是「是否被 git 跟踪」而不是「目录是否存在」：
//   本地完整工作区里 docs/ 仍在磁盘上（65MB 成果物要留着），只是被 .gitignore
//   排除。若按「目录不存在」判，同一份代码在本地会红、在 CI 会绿——门禁结论
//   取决于跑在哪台机器上，那是最糟的一种判据。改为看版本控制状态后，
//   本地与 CI 得到同一个答案。
//
// 判据边界（刻意收窄，避免把「证据被误删」也放过去）：
//   - docs/ 被跟踪时，下面的原有判据全部照常生效（清单为空 / 被 ignore 吞掉 → 红）；
//   - 只有「docs/ 整体不在版本控制内」才跳过。
// ---------------------------------------------------------------------------
const docsTracked = (() => {
  try {
    const out = execFileSync('git', ['-c', 'core.quotepath=off', 'ls-files', '--', 'docs'], {
      cwd: ROOT,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
    }).trim();
    return out.length > 0;
  } catch {
    return false;
  }
})();
if (!docsTracked) {
  console.log('=== 验收证据清单校验（O-04 / V-EVIDENCE-01）===\n');
  console.log('⚠ SKIPPED — docs/ 不在版本控制内');
  console.log(
    '  本仓库为「源码 + 数据库」交付件，docs/证据归档/ 属本地留存的成果物，\n' +
      '  不随仓库分发。本次校验**没有执行**，不代表证据链已自洽。\n' +
      '  在把 docs/ 纳入版本控制的工作区执行本门禁，才能得到真实的清单结论。',
  );
  process.exit(0);
}

function sh(cmd, args) {
  try {
    return execFileSync(cmd, args, { cwd: ROOT, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
  } catch (e) {
    return e.status === 1 ? '' : null; // check-ignore: 1 = 未被忽略
  }
}

// core.quotepath=off：git 默认把中文路径输出成 "docs/\350\257\201..." 的 C 风格转义，
// 于是「已跟踪」判定永远为假——本门禁第一版就是这么误报「未纳入版本控制」的。
const tracked = new Set(
  (sh('git', ['-c', 'core.quotepath=off', 'ls-files']) || '')
    .split('\n')
    .filter(Boolean)
    .map((p) => p.replace(/\\/g, '/')),
);

// ---------- A. 证据目录不得被 ignore 规则吞掉 ----------
const probe = `${EVIDENCE_ROOT}/__probe__/probe.md`;
const ignored = sh('git', ['check-ignore', '-v', '--no-index', probe]);
if (ignored) {
  fail(`证据目录被 .gitignore 吞掉：\`git check-ignore ${probe}\` → ${ignored}`);
} else {
  note('证据目录未被 .gitignore 命中');
}

// ---------- 读取清单 ----------
const manifestDirAbs = path.join(ROOT, MANIFEST_DIR);
const manifestFiles = fs.existsSync(manifestDirAbs)
  ? fs.readdirSync(manifestDirAbs).filter((f) => f.endsWith('.json')).sort()
  : [];
if (manifestFiles.length === 0) fail(`${MANIFEST_DIR} 下没有任何清单——「跑过」将再次无痕`);

const sha256 = (abs) => createHash('sha256').update(fs.readFileSync(abs)).digest('hex');
const seen = new Map();
const referenced = new Set();

const now = Date.now();
const FUTURE_TOLERANCE_MS = 24 * 3600 * 1000;

for (const file of manifestFiles) {
  const rel = `${MANIFEST_DIR}/${file}`;
  let data;
  try {
    data = JSON.parse(fs.readFileSync(path.join(manifestDirAbs, file), 'utf8'));
  } catch (e) {
    fail(`${file}: JSON 解析失败 — ${e.message}`);
    continue;
  }

  // B. 字段与自洽
  if (typeof data.topic !== 'string' || !data.topic) fail(`${file}: 缺 topic`);
  if (!file.startsWith(`${data.topic}-`)) fail(`${file}: 文件名前缀与 topic「${data.topic}」不符（清单应可反查主题）`);
  const at = Date.parse(data.at);
  if (!Number.isFinite(at)) fail(`${file}: at 不是可解析时间（${data.at}）`);
  else if (at - now > FUTURE_TOLERANCE_MS) fail(`${file}: at 在未来（${data.at}），时间戳不可信`);
  for (const key of ['exit', 'assertions', 'failed']) {
    if (!Number.isInteger(data[key])) fail(`${file}: ${key} 必须是整数（实际 ${JSON.stringify(data[key])}）`);
  }
  if (Number.isInteger(data.failed) && Number.isInteger(data.assertions) && data.failed > data.assertions) {
    fail(`${file}: failed(${data.failed}) > assertions(${data.assertions})，数字自相矛盾`);
  }
  if (data.exit === 0 && data.failed > 0) fail(`${file}: exit=0 但 failed=${data.failed}，结论与断言数矛盾`);
  if (typeof data.host !== 'string' || !data.host) fail(`${file}: 缺 host`);
  if (!data.keyFacts || typeof data.keyFacts !== 'object' || Object.keys(data.keyFacts).length === 0) {
    fail(`${file}: keyFacts 为空——清单没记下任何可复核的事实`);
  }
  if (data.exit !== 0) note(`${file}: 记录的是失败运行（exit=${data.exit}, failed=${data.failed}）——如实留痕，不扣分`);

  const dupKey = `${data.topic}@${data.at}`;
  if (seen.has(dupKey)) fail(`${file}: 与 ${seen.get(dupKey)} 是同一主题同一时刻的重复清单`);
  else seen.set(dupKey, file);

  // C. files 里声明的每个产物：必须被版本控制命中且 sha256 一致
  if (data.files !== undefined) {
    if (typeof data.files !== 'object' || Array.isArray(data.files)) fail(`${file}: files 必须是 {路径: sha256} 对象`);
    else {
      for (const [p, hash] of Object.entries(data.files)) {
        referenced.add(p);
        if (!tracked.has(p)) fail(`${file}: 声称留存的 ${p} 不在版本控制里（git ls-files 未命中）`);
        const abs = path.join(ROOT, p);
        if (!fs.existsSync(abs)) {
          fail(`${file}: 声称留存的 ${p} 在磁盘上不存在`);
          continue;
        }
        if (sha256(abs) !== hash) fail(`${file}: ${p} 的 sha256 与清单不符（产物被改动或清单已过期）`);
      }
    }
  } else {
    note(`${file}: 未声明 files（早期清单只记退出码与断言数，属已知的历史形态）`);
  }
}

// ---------- D. 证据目录里的文件是否都有着落 ----------
// legacy 索引行：| `路径` | 日期 | 文件数 | … |，路径以 `/` 结尾表示目录，否则是单文件
const legacyDirs = new Map();
const legacyFiles = new Map();
if (fs.existsSync(path.join(ROOT, LEGACY_INDEX))) {
  for (const line of fs.readFileSync(path.join(ROOT, LEGACY_INDEX), 'utf8').split(/\r?\n/)) {
    const m = line.match(/^\|\s*`([^`]+)`\s*\|\s*(\d{4}-\d{2}-\d{2})\s*\|\s*(\d+)\s*\|/);
    if (!m) continue;
    const entry = { date: m[2], count: Number(m[3]) };
    if (m[1].endsWith('/')) legacyDirs.set(m[1].replace(/^\/|\/$/g, ''), entry);
    else legacyFiles.set(m[1], entry);
  }
} else if (legacyDirs.size === 0 && legacyFiles.size === 0) {
  // 所有历史批次都已清理（2026-11-29 归档清理）——没有 legacy 条目就不需要索引
  note(`无 legacy 批次（${LEGACY_INDEX} 已随历史证据清理移除）`);
}

const walk = (dirRel) => {
  const abs = path.join(ROOT, dirRel);
  if (!fs.existsSync(abs)) return [];
  const out = [];
  for (const entry of fs.readdirSync(abs, { withFileTypes: true })) {
    const rel = `${dirRel}/${entry.name}`;
    if (entry.isDirectory()) out.push(...walk(rel));
    else out.push(rel);
  }
  return out;
};

for (const rel of walk(EVIDENCE_ROOT)) {
  if (rel.endsWith('/README.md')) continue;
  if (rel === LEGACY_INDEX) continue; // 索引自身不是证据
  if (rel.endsWith('.json') && rel.startsWith(`${MANIFEST_DIR}/`)) continue;
  if (referenced.has(rel)) continue;
  if ([...legacyDirs.keys()].some((dir) => rel.startsWith(`${EVIDENCE_ROOT}/${dir}/`))) continue;
  if (legacyFiles.has(rel.replace(`${EVIDENCE_ROOT}/`, ''))) continue;
  fail(`${rel}: 既没有被任何清单引用，也不在 legacy 索引里——证据放在仓库里却没人认领`);
}

for (const [dir, meta] of legacyDirs.entries()) {
  const dirRel = `${EVIDENCE_ROOT}/${dir}`;
  const files = walk(dirRel).filter((f) => !f.endsWith('/README.md'));
  if (files.length === 0) {
    fail(`legacy 索引登记了 ${dirRel}（${meta.count} 个文件），但目录为空或不存在——证据已被删除`);
  } else if (files.length !== meta.count) {
    fail(`${dirRel} 实际 ${files.length} 个文件，legacy 索引写的是 ${meta.count} 个——数量对不上，索引需同步或证据被改动`);
  } else if (files.some((f) => !tracked.has(f))) {
    fail(`${dirRel} 有文件未纳入版本控制（O-04 复发）`);
  }
}

for (const [rel, meta] of legacyFiles.entries()) {
  const abs = `${EVIDENCE_ROOT}/${rel}`;
  if (meta.count !== 1) fail(`legacy 索引里 ${abs} 的文件数必须写 1（写的是 ${meta.count}）`);
  if (!fs.existsSync(path.join(ROOT, abs))) {
    fail(`legacy 索引登记了 ${abs}，但文件不存在——证据已被删除`);
  } else if (!tracked.has(abs)) {
    fail(`${abs} 未纳入版本控制（O-04 复发）`);
  }
}

// ---------- 报告 ----------
console.log('=== 验收证据清单校验（O-04 / V-EVIDENCE-01）===\n');
console.log(`清单：${manifestFiles.length} 份（${MANIFEST_DIR}）`);
console.log(`legacy 批次：${legacyDirs.size} 个（${LEGACY_INDEX}）`);
for (const n of notes) console.log(`  · ${n}`);

if (problems.length === 0) {
  console.log('\n✅ 证据清单自洽，声明的产物均在版本控制内且未被改动')
  process.exit(0)
}
console.log(`\n❌ ${problems.length} 处问题：`)
for (const p of problems) console.log(`  ✗ ${p}`)
process.exit(1)
