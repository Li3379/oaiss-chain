package com.oaiss.chain.service;

import java.util.Objects;

/**
 * 一份碳报告在链上的<b>身份</b>：数据库自增 ID + 业务唯一号 reportNo。
 *
 * <p><b>为什么不能只传一个键（Phase 22 读回键缺陷）：</b>写侧在 Phase 22 起用
 * {@code reportNo} 做链上 state key（见 {@code FabricBlockchainService#commitReportSnapshot}），
 * 但存量记录仍在数字键（自增 ID）下——主题 ids 6/7/8/12/13 的链上版本
 * <b>只</b>存在于数字键，而 id=5 的两版则一版在数字键、一版在 reportNo 键。
 * 只传一个键必然少一版；少一版的成功比失败更危险（前端会把它当成「没被重提过」）。</p>
 *
 * <p>用 {@code record} 而非普通类：适配器测试用 Mockito
 * {@code eq(ReportLedgerRef.of(...))} 匹配入参，依赖值相等；普通类会退化成
 * 同一性比较，测试会静默匹配不上（变成「桩没被调用」，而不是编译错误）。</p>
 *
 * <p>刻意不提供 {@code of(CarbonReport)}：{@code dto}/{@code service} 值对象不反向依赖实体，
 * 调用方传两个字段，避免实体变更牵动端口签名。</p>
 *
 * @param reportId 数据库报告 ID（数字键回退用）；必填
 * @param reportNo 链上业务主键；{@code null}/空串表示「无可归属期望值」
 */
public record ReportLedgerRef(Long reportId, String reportNo) {

    public ReportLedgerRef {
        Objects.requireNonNull(reportId, "reportId");
        // DB report_no 是 NOT NULL 但允许空串：空白归一为 null，语义是「没有可用主键」，
        // 而不是「主键是空字符串」（空串会被当成候选键去查账本，必然读空且掩盖真实原因）。
        reportNo = (reportNo == null || reportNo.isBlank()) ? null : reportNo.trim();
    }

    public static ReportLedgerRef of(Long reportId, String reportNo) {
        return new ReportLedgerRef(reportId, reportNo);
    }
}
