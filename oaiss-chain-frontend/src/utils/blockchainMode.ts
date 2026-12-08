/**
 * 链状态展示值的翻译。
 *
 * <p><b>为什么单独成模块</b>：`FABRIC` / `MOCK` / `healthy` / `offline` 这些值
 * 由后端 {@code FabricBlockchainService} 与 {@code MockBlockchainService} 原样返回，
 * 不是给终端用户看的文案。此前有两处页面各自渲染原始值（`admin/Blockchain.vue`
 * 与企业端浏览器、`admin/ChainOps.vue` 的链上管理），一处改了另一处漏改——
 * 而实机扫描只能看到当前路由，看不出「另一个组件也有同样问题」。
 *
 * <p>把映射收到这里，两个页面共用同一份判据；未收录的值退回原文，
 * 宁可显示标识符，也不能变成空白——链上状态为空会让运维无从判断。
 */

/** 运行模式标识 → i18n key */
const MODE_I18N: Readonly<Record<string, string>> = {
  FABRIC: 'blockchain.modeFabric',
  MOCK: 'blockchain.modeMock',
}

export type TranslateFn = (key: string) => string

/**
 * 运行模式 → 中文。
 *
 * @param mode 后端 {@code mode} 字段（`FABRIC` / `MOCK`，大小写与空白不敏感）
 * @param t    翻译函数
 * @returns 已知模式的译文；未知或空值退回原文
 */
export function blockchainModeLabel(
  mode: string | null | undefined,
  t: TranslateFn,
): string {
  const raw = String(mode ?? '').trim()
  if (!raw) return '-'
  const key = MODE_I18N[raw.toUpperCase()]
  return key ? t(key) : raw
}

/** 该值是否是可识别的运行模式（供测试与调用方判断是否需要特殊渲染） */
export function isKnownBlockchainMode(mode: string | null | undefined): boolean {
  return MODE_I18N[String(mode ?? '').trim().toUpperCase()] !== undefined
}
