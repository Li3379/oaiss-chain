import { describe, it, expect } from 'vitest'
import {
  formatAttachmentSize,
  formatChainTime,
  formatDateTime,
  formatNumber,
  formatNumberWithUnit,
} from '../format'

describe('formatChainTime 链上 UTC 时间按本地时区展示', () => {
  it('不再把 UTC 当成本地时间原样截断（8 小时错位的那个 bug）', () => {
    const utc = '2026-11-27T09:47:49Z'
    // 期望值由运行环境的本地时区推出，避免测试机时区不同就红
    const local = new Date(utc)
    const pad = (n: number) => String(n).padStart(2, '0')
    const expected =
      `${local.getFullYear()}-${pad(local.getMonth() + 1)}-${pad(local.getDate())} ` +
      `${pad(local.getHours())}:${pad(local.getMinutes())}:${pad(local.getSeconds())}`
    expect(formatChainTime(utc)).toBe(expected)
  })

  it('带偏移量的时间同样按本地时区展示', () => {
    const local = new Date('2026-11-27T17:47:49+08:00')
    const pad = (n: number) => String(n).padStart(2, '0')
    expect(formatChainTime('2026-11-27T17:47:49+08:00')).toBe(
      `${local.getFullYear()}-${pad(local.getMonth() + 1)}-${pad(local.getDate())} ` +
        `${pad(local.getHours())}:${pad(local.getMinutes())}:${pad(local.getSeconds())}`,
    )
  })

  it('无时区标记的链上时间按 UTC 解释', () => {
    expect(formatChainTime('2026-11-27T09:47:49')).toBe(formatChainTime('2026-11-27T09:47:49Z'))
  })

  it('空值返回空串，不可解析时退回截断而不是空白', () => {
    expect(formatChainTime(null)).toBe('')
    expect(formatChainTime(undefined)).toBe('')
    expect(formatChainTime('not-a-date')).toBe('not-a-date')
  })
})

describe('formatNumber 数字千分位规范化', () => {
  it('千位以上加分隔符，避免长数字难读', () => {
    expect(formatNumber(50000)).toBe('50,000')
    expect(formatNumber(37935)).toBe('37,935')
    expect(formatNumber('12065')).toBe('12,065')
  })

  it('千位以下保持原样', () => {
    expect(formatNumber(0)).toBe('0')
    expect(formatNumber(999)).toBe('999')
    expect(formatNumber(21.6)).toBe('21.6')
  })

  it('保留小数并去掉无意义尾零', () => {
    expect(formatNumber(9449.98)).toBe('9,449.98')
    expect(formatNumber(1100.0)).toBe('1,100')
    expect(formatNumber(1.005, '-', 2)).toBe('1.01')
  })

  it('空值/非法值回退占位符，不出现 NaN', () => {
    expect(formatNumber(null)).toBe('-')
    expect(formatNumber(undefined)).toBe('-')
    expect(formatNumber('')).toBe('-')
    expect(formatNumber('abc')).toBe('-')
    expect(formatNumber(NaN)).toBe('-')
    expect(formatNumber(null, '—')).toBe('—')
  })

  it('带单位展示', () => {
    expect(formatNumberWithUnit(5230, 'tCO₂e')).toBe('5,230 tCO₂e')
    expect(formatNumberWithUnit(null, 'tCO₂e')).toBe('-')
  })
})

describe('formatDateTime 日期规范化', () => {
  it('ISO 转可读格式并清理纳秒/时区', () => {
    expect(formatDateTime('2026-05-14T17:22:28')).toBe('2026-05-14 17:22:28')
    expect(formatDateTime('2026-09-11T09:12:30.212424100+08:00')).toBe('2026-09-11 09:12:30')
  })

  it('空值返回空串', () => {
    expect(formatDateTime(null)).toBe('')
    expect(formatDateTime(undefined)).toBe('')
  })
})

describe('formatAttachmentSize 附件体积', () => {
  it('按量级选择 B / KB / MB', () => {
    expect(formatAttachmentSize(0)).toBe('0 B')
    expect(formatAttachmentSize(512)).toBe('512 B')
    expect(formatAttachmentSize(1024)).toBe('1 KB')
    expect(formatAttachmentSize(1536)).toBe('2 KB')
    expect(formatAttachmentSize(1024 * 1024)).toBe('1.0 MB')
    expect(formatAttachmentSize(3145728)).toBe('3.0 MB')
  })

  it('空值与负数统一兜底，不渲染成 "-1 B"', () => {
    expect(formatAttachmentSize(null)).toBe('-')
    expect(formatAttachmentSize(undefined)).toBe('-')
    expect(formatAttachmentSize(-1)).toBe('-')
    expect(formatAttachmentSize(Number.NaN)).toBe('-')
    expect(formatAttachmentSize(null, '—')).toBe('—')
  })
})
