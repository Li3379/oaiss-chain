/**
 * 四条 AI 助手路由的契约测试。
 *
 * 断言对着 `src/router/index.ts` 的**源码写法**做（相对 path / PascalCase name /
 * `ROLE.X` 常量），而不是 import 路由表：路由表里有动态 import，
 * 在本测试环境里加载全部视图代价过高，而源码正则能稳定锁住这四条的结构。
 *
 * 真正要防的三件事：
 *   1. 某条路由缺失（角色入口不可达）
 *   2. meta.roles 混入多个角色（越权看到别人页面的壳）
 *   3. 某条指向了别的组件（四份复制的页面就会这样退化）
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const root = process.cwd()
const routerSource = readFileSync(join(root, 'src/router/index.ts'), 'utf8')

const ROUTES = [
  { path: 'enterprise/ai-assistant', name: 'EnterpriseAiAssistant', role: 'ENTERPRISE' },
  { path: 'auditor/ai-assistant', name: 'AuditorAiAssistant', role: 'REVIEWER' },
  { path: 'third-party/ai-assistant', name: 'ThirdPartyAiAssistant', role: 'THIRD_PARTY' },
  { path: 'admin/ai-assistant', name: 'AdminAiAssistant', role: 'ADMIN' },
]

/** 取某条路由从 `path:` 开始的一段源码（足够覆盖 name/component/meta 三行） */
function routeBlock(routePath: string): string {
  const idx = routerSource.indexOf(`path: '${routePath}'`)
  if (idx < 0) return ''
  return routerSource.slice(idx, idx + 500)
}

describe('AI 助手路由', () => {
  it.each(ROUTES)('$name 的 path 为相对路径 $path', ({ path }) => {
    expect(routeBlock(path)).not.toBe('')
  })

  it.each(ROUTES)('$name 的 name 串存在', ({ name }) => {
    expect(routerSource).toContain(`name: '${name}'`)
  })

  it.each(ROUTES)('$name 的 meta.roles 只含 ROLE.$role', ({ path, role }) => {
    const block = routeBlock(path)
    const roleMatch = /roles:\s*\[([^\]]*)\]/.exec(block)
    expect(roleMatch).not.toBeNull()
    const roles = roleMatch![1]
      .split(',')
      .map((item) => item.trim())
      .filter(Boolean)
    expect(roles).toEqual([`ROLE.${role}`])
  })

  it.each(ROUTES)('$name 指向共享组件 views/ai/AiAssistant.vue', ({ path }) => {
    expect(routeBlock(path)).toContain("import('../views/ai/AiAssistant.vue')")
  })

  it('四条路由共用同一个组件文件（不存在每个角色一份的副本）', () => {
    const references = routerSource.match(/import\('\.\.\/views\/ai\/AiAssistant\.vue'\)/g) ?? []
    expect(references).toHaveLength(4)
  })
})
