package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.dto.ReviewRequest;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.ReportReviewHistory;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.exception.BlockchainException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.IndustryBenchmarkRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.ReportReviewHistoryRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 审核事件写入测试（REQ-S6-03 地基 / D-22-01）。
 *
 * <p><b>为什么必须单独立类</b>：{@code report_review_history} 是 Phase 22 重建的
 * 「审核事实源」。若只建表不接线，它就会重演 Phase 17/18 的结局——第二次被当作
 * 「零读写死表」删掉。本类锁住的是「每次审核是否真的留了一行、轮次是否正确」，
 * 而不是「save 是否被调用过一次」。</p>
 *
 * <p><b>为什么是纯 Mockito 而不是 {@code @SpringBootTest}：</b>需要
 * {@link InOrder} 精确断言「历史行写在报告 save 之前」。走 Spring 上下文既拿不到
 * 可靠的调用顺序（代理层插入的额外调用会打乱 verify），又慢一个数量级。</p>
 *
 * <p>本类守住的不变量：
 * <ol>
 *   <li>通过写一行，{@code decision=3}，{@code roundNo=1}</li>
 *   <li>驳回写一行，{@code decision=4}，{@code roundNo=1}</li>
 *   <li>第二轮写 {@code roundNo=2}（轮次来自 MAX+1，不是「一次审核必为 1」）</li>
 *   <li>上链失败仍然写一行且 {@code decision=3}（事件语义不随链端抖动漂移）</li>
 *   <li>报告不存在 / 状态不可审时<b>一行都不写</b>（失败请求不得留痕）</li>
 *   <li>历史行在 {@code carbonReportRepository.save} 之前（否则「报告已改状态但没有事件」）</li>
 * </ol>
 */
class ReportReviewHistoryWriteTest {

    private static final Long REPORT_ID = 1L;
    private static final Long REVIEWER_ID = 4L;

    private CarbonReportRepository carbonReportRepository;
    private EnterpriseRepository enterpriseRepository;
    private BlockchainServicePort blockchainService;
    private ReportChainRecordRepository reportChainRecordRepository;
    private ReportReviewHistoryRepository reportReviewHistoryRepository;
    private CarbonService carbonService;

    private JwtUserDetails currentUser;
    private CarbonReport report;

    @BeforeEach
    void setUp() {
        carbonReportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        blockchainService = mock(BlockchainServicePort.class);
        reportChainRecordRepository = mock(ReportChainRecordRepository.class);
        reportReviewHistoryRepository = mock(ReportReviewHistoryRepository.class);

        carbonService = new CarbonService(
                carbonReportRepository,
                enterpriseRepository,
                mock(UserRepository.class),
                new ObjectMapper(),
                mock(CreditScoreService.class),
                mock(EmissionRatingService.class),
                blockchainService,
                mock(DigitalSignatureService.class),
                mock(CertificateGateService.class),
                mock(QuotaAllocationService.class),
                mock(IndustryBenchmarkRepository.class),
                new UnitConversionService(),
                mock(CarbonCoinService.class),
                reportChainRecordRepository,
                reportReviewHistoryRepository);

        currentUser = new JwtUserDetails();
        currentUser.setUserId(REVIEWER_ID);
        currentUser.setUsername("reviewer001");

        report = CarbonReport.builder()
                .reportNo("CR20260101001")
                .enterpriseId(10L)
                .accountingPeriod("2026-Q1")
                .title("审核事件测试报告")
                .emissionData("{\"scope1\":{\"activity_data\":100,\"emission_factor\":1}}")
                .status(ReportStatusEnum.SUBMITTED.getCode())
                .build();
        report.setId(REPORT_ID);

        when(carbonReportRepository.findByIdAndDeletedFalse(REPORT_ID)).thenReturn(Optional.of(report));
        when(carbonReportRepository.save(any(CarbonReport.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        // 默认：尚无历史（首次审核）
        lenient().when(reportReviewHistoryRepository.findMaxRoundNoByReportId(REPORT_ID))
                .thenReturn(Optional.empty());
    }

    @Test
    @DisplayName("审核通过 → 写一行 decision=3 / roundNo=1，reviewer 与 reviewedAt 与报告一致")
    void approveWritesOneRowWithRoundOne() {
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-approve");

        carbonService.reviewReport(currentUser,
                new ReviewRequest(REPORT_ID, ReportStatusEnum.APPROVED.getCode(), "通过"));

        ReportReviewHistory saved = captureSingleHistoryRow();
        assertEquals(1, saved.getRoundNo(), "首次审核轮次必须是 1");
        assertEquals(ReportStatusEnum.APPROVED.getCode(), saved.getDecision(),
                "通过事件的 decision 必须是 3，不能取写库后的 status（可能是 5）");
        assertEquals(REVIEWER_ID, saved.getReviewerId(), "审核人取自报告的 reviewerId");
        assertNotNull(saved.getReviewedAt(), "审核时间必须落库");
        assertEquals(REPORT_ID, saved.getReportId());
    }

    @Test
    @DisplayName("审核驳回 → 写一行 decision=4，且历史行在报告 save 之前")
    void rejectWritesOneRowBeforeReportSave() {
        carbonService.reviewReport(currentUser,
                new ReviewRequest(REPORT_ID, ReportStatusEnum.REJECTED.getCode(), "数据不实"));

        ReportReviewHistory saved = captureSingleHistoryRow();
        assertEquals(ReportStatusEnum.REJECTED.getCode(), saved.getDecision());
        assertEquals(1, saved.getRoundNo());

        // 顺序断言：报告 save 之前必须先有事件行。
        // 反过来的顺序会留下「报告已改状态但没有事件」的窗口——通过率少一次，
        // 而报告状态看起来完全正常，是最难查的那种。
        InOrder inOrder = inOrder(reportReviewHistoryRepository, carbonReportRepository);
        inOrder.verify(reportReviewHistoryRepository).save(any(ReportReviewHistory.class));
        inOrder.verify(carbonReportRepository).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("重提后第二轮 → roundNo=2（轮次来自 MAX+1，不是恒为 1）")
    void secondRoundUsesMaxPlusOne() {
        when(reportReviewHistoryRepository.findMaxRoundNoByReportId(REPORT_ID))
                .thenReturn(Optional.of(1));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-second");

        carbonService.reviewReport(currentUser,
                new ReviewRequest(REPORT_ID, ReportStatusEnum.APPROVED.getCode(), "重提后通过"));

        ReportReviewHistory saved = captureSingleHistoryRow();
        assertEquals(2, saved.getRoundNo(),
                "第二轮必须是 2；若恒为 1，说明没有走 MAX(round_no)+1，"
                        + "唯一键会在真实库上撞车，而单测永远绿");
    }

    @Test
    @DisplayName("通过但上链失败 → 仍写一行 decision=3（事件语义不随链端抖动漂移）")
    void approveWithChainFailureStillWritesApproveEvent() {
        when(blockchainService.commitReportSnapshot(any()))
                .thenThrow(BlockchainException.connectionFailed("peer unreachable"));

        CarbonReportResponse response = carbonService.reviewReport(currentUser,
                new ReviewRequest(REPORT_ID, ReportStatusEnum.APPROVED.getCode(), "通过"));

        // 报告停在 APPROVED（未上链），但审核决定本身已经发生 —— 必须留痕
        assertEquals(ReportStatusEnum.APPROVED.getCode(), response.getStatus());
        ReportReviewHistory saved = captureSingleHistoryRow();
        assertEquals(ReportStatusEnum.APPROVED.getCode(), saved.getDecision(),
                "若 decision 直取 status，这次通过会因链失败落成 3、成功落成 5，"
                        + "按 decision 聚合就漏掉一半通过事件");
        assertEquals(1, saved.getRoundNo());
    }

    @Test
    @DisplayName("报告不存在 → 一行都不写")
    void missingReportWritesNothing() {
        when(carbonReportRepository.findByIdAndDeletedFalse(REPORT_ID)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser,
                new ReviewRequest(REPORT_ID, ReportStatusEnum.APPROVED.getCode(), "通过")));

        verify(reportReviewHistoryRepository, never()).save(any(ReportReviewHistory.class));
    }

    @Test
    @DisplayName("状态不可审（已上链）→ 一行都不写")
    void nonReviewableStatusWritesNothing() {
        report.setStatus(ReportStatusEnum.ON_CHAIN.getCode());

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser,
                new ReviewRequest(REPORT_ID, ReportStatusEnum.APPROVED.getCode(), "通过")));

        verify(reportReviewHistoryRepository, never()).save(any(ReportReviewHistory.class));
    }

    @Test
    @DisplayName("审核决定非法（非 3/4）→ 一行都不写")
    void invalidDecisionWritesNothing() {
        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser,
                new ReviewRequest(REPORT_ID, 99, "乱填的决定")));

        verify(reportReviewHistoryRepository, never()).save(any(ReportReviewHistory.class));
    }

    /** 抓取唯一一次历史写入，并断言「恰好一次」——多写一次就是重复记事件。 */
    private ReportReviewHistory captureSingleHistoryRow() {
        ArgumentCaptor<ReportReviewHistory> captor =
                ArgumentCaptor.forClass(ReportReviewHistory.class);
        verify(reportReviewHistoryRepository, times(1)).save(captor.capture());
        return captor.getValue();
    }
}
