/**
 * AI 上下文卡片：展示层不允许裸出英文标识符。
 *
 * 回归背景（2026-12-02 全角色实机扫描）：卡片头部直接渲染后端 {@code entityType}
 * （`enterprise`），摘要区直接渲染后端 summary 的驼峰键（`enterpriseName`、
 * `industry`、`scale`、`certStatus`）。用户在中文界面上看到的是英文标识符，
 * 与页面其余中文文案混排——这是「数据即文案」的典型漏接。
 *
 * 判据：已知标识必须出中文；未知标识退回原文（不能变成空白，否则丢事实）。
 */
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import AiContextChip from '../AiContextChip.vue'

/** 用 key 作译文的最小 i18n 替身；映射缺失时组件会渲染原始键名，便于断言 */
vi.mock('vue-i18n', () => ({
  useI18n: () => ({ t: (key: string) => key }),
}))

const baseProps = {
  loading: false,
  forbiddenReason: '',
}

function mountChip(overrides: Record<string, unknown> = {}) {
  return mount(AiContextChip, {
    props: {
      ...baseProps,
      context: { entityType: 'ENTERPRISE', entityId: 1, page: 'x' },
      resolved: {
        page: 'x',
        entityType: 'ENTERPRISE',
        entityId: 1,
        label: '绿色能源科技有限公司',
        statusCode: 2,
        statusText: '已认证',
        capabilities: [],
        summary: {
          enterpriseName: '绿色能源科技有限公司',
          industry: '新能源',
          scale: '中型',
          certStatus: 2,
        },
      },
      ...overrides,
    } as never,
  })
}

describe('AiContextChip — 英文标识不得裸出', () => {
  it('实体类型标识映射为词条（不再是 ENTERPRISE）', () => {
    const wrapper = mountChip()
    const entity = wrapper.find('.ai-chip__entity')

    expect(entity.text()).toBe('aiAssistant.entityEnterprise')
    expect(entity.text()).not.toContain('ENTERPRISE')
    wrapper.unmount()
  })

  it('摘要字段名映射为词条（不再是 enterpriseName / industry 等驼峰键）', () => {
    const wrapper = mountChip()
    const keys = wrapper.findAll('.ai-chip__key').map((n) => n.text())

    expect(keys).toEqual([
      'aiAssistant.ctxEnterpriseName',
      'aiAssistant.ctxIndustry',
      'aiAssistant.ctxScale',
      'aiAssistant.ctxCertStatus',
    ])
    for (const raw of ['enterpriseName', 'industry', 'scale', 'certStatus']) {
      expect(keys).not.toContain(raw)
    }
    wrapper.unmount()
  })

  it('未知实体类型 / 未知字段名退回原文，不渲染空白', () => {
    const wrapper = mountChip({
      context: { entityType: 'SOMETHING_NEW', entityId: 1, page: 'x' },
      resolved: {
        page: 'x',
        entityType: 'SOMETHING_NEW',
        entityId: 1,
        label: 'X',
        statusCode: 1,
        statusText: '正常',
        capabilities: [],
        summary: { unknownField: 'v' },
      },
    })

    expect(wrapper.find('.ai-chip__entity').text()).toBe('SOMETHING_NEW')
    expect(wrapper.find('.ai-chip__key').text()).toBe('unknownField')
    wrapper.unmount()
  })
})
