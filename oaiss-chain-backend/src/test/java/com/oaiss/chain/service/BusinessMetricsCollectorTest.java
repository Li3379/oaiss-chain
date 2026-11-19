package com.oaiss.chain.service;

import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.TransactionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * 覆盖「积压指标采集器」把真实库计数写进 gauge 的契约。
 *
 * <p>这不是存在性测试：断言的是**具体写入了什么值**，因为这两个 gauge
 * 分别驱动 Prometheus 告警 HighPendingCarbonCredits / HighPendingTrades，
 * 写错一个数就意味着告警在错误的阈值上响或者永远不响。
 */
@ExtendWith(MockitoExtension.class)
class BusinessMetricsCollectorTest {

    @Mock
    private MetricsService metricsService;

    @Mock
    private CarbonReportRepository carbonReportRepository;

    @Mock
    private TransactionRepository transactionRepository;

    @InjectMocks
    private BusinessMetricsCollector collector;

    @Test
    @DisplayName("待审报告数 = 已提交 + 审核中，写入 oaiss.carbon.pending")
    void collectPendingBacklog_sumsSubmittedAndUnderReview() {
        when(carbonReportRepository.countByStatusAndDeletedFalse(ReportStatusEnum.SUBMITTED.getCode()))
                .thenReturn(7L);
        when(carbonReportRepository.countByStatusAndDeletedFalse(ReportStatusEnum.UNDER_REVIEW.getCode()))
                .thenReturn(3L);
        when(transactionRepository.countByStatusAndDeletedFalse(anyInt())).thenReturn(0L);

        collector.collectPendingBacklog();

        verify(metricsService).updatePendingCarbonCredit(10L);
    }

    @Test
    @DisplayName("待处理交易数 = 待处理 + 处理中，写入 oaiss.trade.pending")
    void collectPendingBacklog_sumsPendingAndProcessing() {
        when(carbonReportRepository.countByStatusAndDeletedFalse(anyInt())).thenReturn(0L);
        when(transactionRepository.countByStatusAndDeletedFalse(TradeStatusEnum.PENDING.getCode()))
                .thenReturn(40L);
        when(transactionRepository.countByStatusAndDeletedFalse(TradeStatusEnum.PROCESSING.getCode()))
                .thenReturn(12L);

        collector.collectPendingBacklog();

        verify(metricsService).updatePendingTrade(52L);
    }

    @Test
    @DisplayName("库查询异常时不抛出，也不写脏值")
    void collectPendingBacklog_swallowsRepositoryFailure() {
        when(carbonReportRepository.countByStatusAndDeletedFalse(anyInt()))
                .thenThrow(new RuntimeException("db down"));

        collector.collectPendingBacklog();

        verify(metricsService, never()).updatePendingCarbonCredit(anyLong());
        verify(metricsService, never()).updatePendingTrade(anyLong());
    }
}
