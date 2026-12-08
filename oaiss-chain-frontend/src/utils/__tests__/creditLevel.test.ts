import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import {
  CREDIT_LEVEL_META,
  creditLevelLabelKey,
  creditLevelMeta,
  creditLevelText,
} from '../creditLevel'
import { CreditLevelEnum } from '../../types/enums'

/**
 * A2 回归：信用等级的展示词表必须只有一份（本文件是它的看门测试）。
 *
 * 历史缺陷：管理员端 `CertificateManage.vue:545`、`CreditManage.vue:410/:446` 直接用
 * `<el-table-column prop="level" />` 渲染后端枚举 code（EXCELLENT/GOOD/…），
 * 而企业端 `CreditScore.vue` 另有一份页面内局部映射。结果是同一个等级在
 * 「企业看到的」与「管理员看到的」两处呈现不同——英文界面直出 EXCELLENT，
 * 中文界面也是 EXCELLENT，只有企业端是「优秀」。
 */
describe('creditLevel（信用等级 → 展示词表，单一真相源）', () => {
  it('后端 CreditLevelEnum 的 5 个 code 全部有对应词条', () => {
    const codes = Object.values(CreditLevelEnum)
    expect(codes).toHaveLength(5)
    for (const code of codes) {
      expect(CREDIT_LEVEL_META[code]).toBeDefined()
    }
  })

  it('每个 code 映射到既有的 creditScore.level* 词条（不新增 i18n 键）', () => {
    expect(creditLevelLabelKey('EXCELLENT')).toBe('creditScore.levelExcellent')
    expect(creditLevelLabelKey('GOOD')).toBe('creditScore.levelGood')
    expect(creditLevelLabelKey('WARNING')).toBe('creditScore.levelWarning')
    expect(creditLevelLabelKey('DANGER')).toBe('creditScore.levelDanger')
    expect(creditLevelLabelKey('FROZEN')).toBe('creditScore.levelFrozen')
  })

  it('未知 code 与空值不猜：返回 undefined，交给页面回退原始值', () => {
    // 老数据里的字母等级（AAA / D）不属于后端枚举，不能硬翻译成某个等级
    expect(creditLevelMeta('AAA')).toBeUndefined()
    expect(creditLevelLabelKey('D')).toBeUndefined()
    expect(creditLevelMeta(undefined)).toBeUndefined()
    expect(creditLevelMeta(null)).toBeUndefined()
    expect(creditLevelMeta('')).toBeUndefined()
  })

  it('渲染文案走 i18n：已知等级翻译，未知等级回退原始 code，缺值回退占位符', () => {
    const t = (key: string) => `T:${key}`
    expect(creditLevelText('DANGER', t)).toBe('T:creditScore.levelDanger')
    expect(creditLevelText('AAA', t)).toBe('AAA')
    expect(creditLevelText(undefined, t)).toBe('-')
    expect(creditLevelText(null, t, 'N/A')).toBe('N/A')
  })

  it('引用的词条在 zh-CN 与 en-US 均已存在（复用既有键，不新增）', () => {
    const root = join(process.cwd(), 'src/i18n/locales')
    for (const file of ['zh-CN.ts', 'en-US.ts']) {
      const source = readFileSync(join(root, file), 'utf-8')
      for (const [code, meta] of Object.entries(CREDIT_LEVEL_META)) {
        // 类型上允许 undefined（未知 code 是预期内的情况），这里逐个断言必须有值
        expect(meta, `${file} 缺少等级 ${code}`).toBeDefined()
        const labelKey = meta!.labelKey
        const leaf = labelKey.split('.').pop() as string
        expect(source, `${file} 缺少 ${labelKey}`).toContain(`${leaf}:`)
      }
    }
  })
})

/* ==================== A2 回归：三处表格列必须共用同一份等级词表 ====================
 *
 * 历史缺陷的形态是「三处各自渲染」：管理员两页把 code 直接当文本输出，
 * 企业端另有一份页面内局部映射。只要页面还能自己写映射或直接 `prop="level"`，
 * 缺陷就会以另一种样子回来。因此这里锁住两件事：
 *   1) 三个页面都从 `utils/creditLevel` 取词表（单一真相源）；
 *   2) 页面上不存在绕过词表的 `prop="level"` 静默列，也不存在自造映射。
 */
describe('creditLevel：三处等级渲染共用同一份词表（A2 根因回归）', () => {
  const PAGE_SOURCES: Record<string, string> = {
    'admin/CertificateManage.vue': readFileSync(
      join(process.cwd(), 'src/views/admin/CertificateManage.vue'), 'utf-8'),
    'admin/CreditManage.vue': readFileSync(
      join(process.cwd(), 'src/views/admin/CreditManage.vue'), 'utf-8'),
    'enterprise/CreditScore.vue': readFileSync(
      join(process.cwd(), 'src/views/enterprise/CreditScore.vue'), 'utf-8'),
  }

  /** 去掉注释，避免文档里提到 `prop="level"` 造成误报 */
  const stripComments = (source: string) => source
    .replace(/<!--[\s\S]*?-->/g, '')
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/^\s*\/\/.*$/gm, '')

  it.each(Object.keys(PAGE_SOURCES))('%s 从 utils/creditLevel 取等级词表', (page) => {
    expect(stripComments(PAGE_SOURCES[page])).toMatch(/from '\.\.\/\.\.\/utils\/creditLevel'/)
  })

  // 管理员两页的缺陷形态是「只有 prop、没有插槽」，裸 code 直接当文本输出。
  // 企业端排行榜用的是 `prop + 插槽`（插槽已渲染译文，prop 仅供排序/列标识），
  // 不属于缺陷，故不在此列断言。
  it.each(['admin/CertificateManage.vue', 'admin/CreditManage.vue'])(
    '%s 不再用 `prop="level"` 直出枚举 code',
    (page) => {
      expect(stripComments(PAGE_SOURCES[page])).not.toMatch(/prop="level"/)
    },
  )

  it.each(Object.keys(PAGE_SOURCES))('%s 不再自带一份等级 code→文案映射', (page) => {
    const code = stripComments(PAGE_SOURCES[page])
    // 局部映射的特征：同一处同时出现等级 code 字面量与词条前缀
    const hasLocalMap = /levelExcellent/.test(code) && /'EXCELLENT'|EXCELLENT:/.test(code)
    expect(hasLocalMap).toBe(false)
  })
})
