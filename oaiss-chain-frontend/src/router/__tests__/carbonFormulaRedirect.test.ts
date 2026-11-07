/**
 * 旧计算器路由的重定向契约（15-05 / D-15-13 / REQ-P-07）。
 *
 * ## 为什么断言源码而不是 import 路由表
 *
 * 与 `aiRoutes.test.ts` 同因：路由表里全是动态 `import()`，在本测试环境里加载
 * 全部视图代价过高。源码正则能稳定锁住「这里是纯重定向」这一结构。
 *
 * ## 真正要防的三件事
 *
 *   1. 重定向项被写成带 `name` 的路由——`router.push({ name: 'EnterpriseCarbonFormula' })`
 *      会继续编译通过，但落点语义已经不存在；
 *   2. 重定向项又被挂回一个 `component`——页面删除就白做了；
 *   3. 旧路径被整个删掉——历史收藏与外部引用变成 404。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const root = process.cwd()
const routerSource = readFileSync(join(root, 'src/router/index.ts'), 'utf8')

/**
 * 取旧路径对应的**单个路由对象**源码。
 *
 * 从 `path:` 开始截到该对象的收尾 `},`（缩进 6 空格）——不能定长截取，
 * 否则会把下一条路由的 `name` / `component` 一起带进来，负向断言必然假红。
 */
function routeBlock(routePath: string): string {
  const idx = routerSource.indexOf(`path: '${routePath}'`)
  if (idx < 0) return ''
  const rest = routerSource.slice(idx)
  const end = rest.search(/\n {6}\},/)
  return end < 0 ? rest.slice(0, 400) : rest.slice(0, end)
}

describe('旧计算器路由（/enterprise/carbon-formula）', () => {
  const BLOCK = routeBlock('enterprise/carbon-formula')

  it('路由项仍然存在（历史收藏与外部引用不会 404）', () => {
    expect(BLOCK).not.toBe('')
  })

  it('重定向目标是 /enterprise/carbon/upload', () => {
    expect(BLOCK).toContain("redirect: '/enterprise/carbon/upload'")
  })

  it('是纯 redirect：没有 name、没有 component、没有 meta', () => {
    // 只看 redirect 行之后的部分——注释里会提到 name/component 这两个词，
    // 因此先把注释行剥掉再做负向断言
    const codeOnly = BLOCK
      .split(/\r?\n/)
      .filter((line) => !line.trim().startsWith('//'))
      .join('\n')

    expect(codeOnly).not.toMatch(/\bname:\s*'/)
    expect(codeOnly).not.toMatch(/\bcomponent:/)
    expect(codeOnly).not.toMatch(/\bmeta:\s*\{/)
  })

  it('不再引用已删除的 CarbonFormulaCalculator.vue', () => {
    expect(routerSource).not.toContain('CarbonFormulaCalculator.vue')
  })
})
