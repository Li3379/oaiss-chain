/**
 * 壳层导航结构的回归门禁。
 *
 * 背景（两次真实事故）：
 *   1) 管理员新增「链上管理」菜单时用了 tab: 'chain'，但 TAB_LABEL 里没有 chain，
 *      导航栏渲染出字面量 "chain"。类型检查发现不了（tab 是普通 string），
 *      只有 E2E 截图才看得出。
 *   2) 审核/监管/管理员三端每个叶子都声明 tab，顶栏因此渲染 6~7 个一级页签，
 *      与左侧图标栏一一重复；1280px 下溢出裁切，选中态出现两条下划线。
 *
 * 现在四个角色共用「图标栏 + 当前分组二级导航」一个模型，页签机制整体删除。
 * 这两个断言就守在这个模型上：有人把页签加回来，测试立刻红。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const root = process.cwd()

function readSource(rel: string): string {
  return readFileSync(join(root, rel), 'utf8')
}

describe('壳层导航：只有一套导航模型', () => {
  it('菜单数据不再携带 tab / rail 字段（页签机制已删除）', () => {
    const src = readSource('src/config/menu.ts')
    const offenders = [...src.matchAll(/^\s*(tab|rail):/gm)].map((m) => m[0].trim())

    expect(
      offenders,
      '菜单项声明 tab 会让顶栏冒出第二套一级导航；声明 rail 是已废弃的图标栏落位字段',
    ).toEqual([])
  })

  it('layout 不再渲染一级页签（.top-tab / TAB_LABEL 均已移除）', () => {
    const src = readSource('src/layout/index.vue')

    expect(src, '顶栏一级页签已随导航对齐删除，不要加回来').not.toContain('TAB_LABEL')
    expect(src, '一级页签容器 .top-tabs 已删除').not.toContain('class="top-tabs"')
    expect(src, '一级页签样式 .top-tab 已删除').not.toContain('.top-tab {')
  })
})