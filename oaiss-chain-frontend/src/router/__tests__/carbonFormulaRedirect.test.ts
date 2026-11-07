/**
 * 旧计算器路由的重定向契约（15-05 / D-15-13 / REQ-P-07 / 15-07）。
 *
 * ## 为什么断言源码而不是 import 路由表
 *
 * 与 `aiRoutes.test.ts` 同因：路由表里全是动态 `import()`，在本测试环境里加载
 * 全部视图代价过高。源码正则能稳定锁住「这里是纯重定向」这一结构。
 *
 * ## 为什么必须**真正执行**而不是 `playwright test --list`
 *
 * `--list` 只收集用例、不执行断言。用它证明「旧路径可访问」是无效证据：
 * 即使路由被删成 404，收集依然全绿。本文件的断言会真实跑起来。
 *
 * ## 真正要防的四件事
 *
 *   1. 重定向项被写成带 `name` 的路由——`router.push({ name: 'EnterpriseCarbonFormula' })`
 *      会继续编译通过，但落点语义已经不存在；
 *   2. 重定向项又被挂回一个 `component` / 懒加载 `import()`——页面删除就白做了；
 *   3. 旧路径被整个删掉——历史收藏与外部引用变成 404；
 *   4. 「加了 redirect 但忘了删页面」的半吊子状态——组件文件仍躺在磁盘上，
 *      随时可能被重新挂回某条路由。
 */
import { describe, expect, it } from 'vitest'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

const root = process.cwd()
const routerSource = readFileSync(join(root, 'src/router/index.ts'), 'utf8')

const LEGACY_PATH = 'enterprise/carbon-formula'
const REDIRECT_TARGET = '/enterprise/carbon/upload'

/**
 * 取旧路径对应的**单个路由对象**源码。
 *
 * 定界策略：从 `path:` 所在位置开始，截到该对象收尾的 `},`（缩进 6 空格，
 * 即 `children` 数组元素的闭合缩进）。
 *
 * 不能定长截取（如固定 500 字符）：那样会把下一条路由的 `name` / `component`
 * 一起带进来，负向断言必然假红。截取结果再校验「片段内只有一个 `path:`」，
 * 若定界失效则断言直接失败，而不是静默给出错误结论。
 */
function routeBlock(routePath: string): string {
  const idx = routerSource.indexOf(`path: '${routePath}'`)
  if (idx < 0) return ''
  const rest = routerSource.slice(idx)
  const end = rest.search(/\n {6}\},/)
  return end < 0 ? rest.slice(0, 400) : rest.slice(0, end)
}

/** 剥掉整行注释：注释里会提到 `name` / `component` 这些词，负向断言不该被它们绊倒 */
function stripCommentLines(block: string): string {
  return block
    .split(/\r?\n/)
    .filter((line) => !line.trim().startsWith('//'))
    .join('\n')
}

describe('旧计算器路由（/enterprise/carbon-formula）', () => {
  const BLOCK = routeBlock(LEGACY_PATH)
  const CODE = stripCommentLines(BLOCK)

  it('路由项仍然存在（历史收藏与外部引用不会 404）', () => {
    expect(BLOCK).not.toBe('')
  })

  it('定界有效：片段只含这一条路由，不会把邻居的字段带进来', () => {
    // 若定界失灵（截太长或截太短），后续负向断言就失去意义——
    // 先把「片段确实只描述这一个条目」变成断言本身
    expect((BLOCK.match(/path:/g) ?? []).length).toBe(1)
  })

  it('重定向目标逐字为 /enterprise/carbon/upload', () => {
    expect(CODE).toContain(`redirect: '${REDIRECT_TARGET}'`)
  })

  it('是纯 redirect：没有 name、没有 component、没有 meta', () => {
    expect(CODE).not.toMatch(/\bname:\s*'/)
    expect(CODE).not.toMatch(/\bcomponent:/)
    expect(CODE).not.toMatch(/\bmeta:\s*\{/)
  })

  it('不是懒加载组件：没有 import(', () => {
    expect(CODE).not.toContain('import(')
  })

  it('旧计算器组件已从磁盘删除（防「加了 redirect 但忘了删页面」）', () => {
    const calculator = join(root, 'src/views/enterprise/CarbonFormulaCalculator.vue')
    expect(existsSync(calculator)).toBe(false)
  })

  it('路由源码不再引用已删除的 CarbonFormulaCalculator.vue', () => {
    expect(routerSource).not.toContain('CarbonFormulaCalculator.vue')
  })
})
