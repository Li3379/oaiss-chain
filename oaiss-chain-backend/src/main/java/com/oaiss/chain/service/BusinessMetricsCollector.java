package com.oaiss.chain.service;

import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * ==============================================================================
 * 【业务模块】：系统可观测性 — 业务积压指标采集器 (Business Backlog Metrics)
 * 【服务角色】：系统后台（无用户主体）
 * 【设计意图】：
 *   {@link MetricsService#updatePendingCarbonCredit} 与
 *   {@link MetricsService#updatePendingTrade} 自实现以来**从未有调用方**，
 *   对应的两个 gauge 因此恒为 0。而 deploy/monitoring 中确有两条告警规则在消费它们：
 *     - HighPendingCarbonCredits: oaiss_carbon_pending > 100  (for 30m)
 *     - HighPendingTrades:        oaiss_trade_pending  > 50   (for 30m)
 *   也就是说：**待审积压堆到上万条，这两条告警也永远不会响**。
 *   本采集器把真实库计数定期写进 gauge，让告警恢复语义。
 *
 * 【为何是定时轮询而非事件驱动】：积压数是一个「当前态」而不是「增量」，
 *   在每一次提交/审核/撤单处打点需要改动十余个业务方法且极易漏；
 *   轮询一次 count 查询的成本远低于漏打点的风险。gauge 本就适合被周期性采样。
 *
 * 【失败隔离】：单次计数异常只记 warn，不抛出——监控管道的中断不应影响业务线程。
 * ==============================================================================
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(
        name = "app.metrics.backlog.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class BusinessMetricsCollector {

    private final MetricsService metricsService;
    private final CarbonReportRepository carbonReportRepository;
    private final TransactionRepository transactionRepository;

    /**
     * 采集待审报告数与待处理交易数。
     *
     * <p>fixedDelay 从上一次执行结束计时，避免慢查询时任务堆积；
     * initialDelay 给应用启动留出预热窗口（Flyway 就绪后再跑第一轮）。
     */
    @Scheduled(
            fixedDelayString = "${app.metrics.backlog.interval-ms:60000}",
            initialDelayString = "${app.metrics.backlog.initial-delay-ms:60000}")
    public void collectPendingBacklog() {
        try {
            // 待审报告 = 已提交(1) + 审核中(2)：两者都在审核员待办池里
            long pendingReports =
                    carbonReportRepository.countByStatusAndDeletedFalse(
                            ReportStatusEnum.SUBMITTED.getCode())
                            + carbonReportRepository.countByStatusAndDeletedFalse(
                                    ReportStatusEnum.UNDER_REVIEW.getCode());
            metricsService.updatePendingCarbonCredit(pendingReports);

            // 待处理交易 = 待处理(0) + 处理中(1)
            long pendingTrades =
                    transactionRepository.countByStatusAndDeletedFalse(
                            TradeStatusEnum.PENDING.getCode())
                            + transactionRepository.countByStatusAndDeletedFalse(
                                    TradeStatusEnum.PROCESSING.getCode());
            metricsService.updatePendingTrade(pendingTrades);

            log.debug("Backlog metrics collected: pendingReports={}, pendingTrades={}",
                    pendingReports, pendingTrades);
        } catch (RuntimeException e) {
            // 监控采集失败绝不能影响业务；下一次 tick 自然重试
            log.warn("Failed to collect backlog metrics: {}", e.getMessage());
        }
    }
}
