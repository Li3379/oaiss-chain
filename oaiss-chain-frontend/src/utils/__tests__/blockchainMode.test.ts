/**
 * 区块链运行模式的展示映射。
 *
 * 回归背景（2026-12-02 全角色实机扫描）：`/admin/blockchain`（链上管理）
 * 与企业端「区块链浏览器」都把后端的 `mode` 原样渲染成 `MOCK` / `FABRIC`。
 * 两处页面各写一份渲染逻辑，导致一处改了另一处漏改——所以映射收到本模块，
 * 两个页面共用，并在这里锁死行为。
 */
import { describe, expect, it } from 'vitest'
import { blockchainModeLabel, isKnownBlockchainMode } from '../blockchainMode'

const t = (key: string) => key

describe('blockchainModeLabel', () => {
  it('已知运行模式映射为词条（MOCK / FABRIC 不再裸出）', () => {
    expect(blockchainModeLabel('MOCK', t)).toBe('blockchain.modeMock')
    expect(blockchainModeLabel('FABRIC', t)).toBe('blockchain.modeFabric')
  })

  it('大小写与首尾空白不影响识别', () => {
    expect(blockchainModeLabel(' mock ', t)).toBe('blockchain.modeMock')
    expect(blockchainModeLabel('Fabric', t)).toBe('blockchain.modeFabric')
    expect(isKnownBlockchainMode('fabric')).toBe(true)
  })

  it('未知模式退回原文，空值给占位符', () => {
    expect(blockchainModeLabel('POLYGON', t)).toBe('POLYGON')
    expect(blockchainModeLabel('', t)).toBe('-')
    expect(blockchainModeLabel(null, t)).toBe('-')
    expect(blockchainModeLabel(undefined, t)).toBe('-')
    expect(isKnownBlockchainMode('POLYGON')).toBe(false)
  })
})
