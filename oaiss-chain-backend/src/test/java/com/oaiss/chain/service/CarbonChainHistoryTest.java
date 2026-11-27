package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.dto.ChainReportVersionDto;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BlockchainException;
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
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 链上履历读取路径（REQ-S4-05 / D-22-05 / T-22-13 / T-22-14 / T-22-16）。
 *
 * <p><b>为什么单独立类：</b>这一组行为全部是「静默错值」型——链码异常被吞成空列表、
 * 未展开就打了 Fabric、企业读到了别家的履历、倒序反成了正序。四个都不会抛异常，
 * 在界面上只表现为一句看起来正常的话。只有逐条钉住才能防止回归。</p>
 *
 * <p><b>端口被打桩</b>（{@code mock(BlockchainServicePort.class)}）：本类测的是
 * 「服务层如何消费端口契约」，不是 Fabric 解析——后者在
 * {@code FabricBlockchainServiceTest.queryReportHistory_*} 里断言。</p>
 */
class CarbonChainHistoryTest {

    private static final Long REPORT_ID = 11L;
    private static final Long ENTERPRISE_ID = 5L;
    /** 与下方 report 夹具的 reportNo 逐字一致——服务层必须把 id 与它一起传给端口。 */
    private static final String REPORT_NO = "CR20260101001";
    private static final ReportLedgerRef REF = ReportLedgerRef.of(REPORT_ID, REPORT_NO);

    private final ObjectMapper objectMapper = new ObjectMapper();

    private CarbonReportRepository carbonReportRepository;
    private EnterpriseRepository enterpriseRepository;
    private UserRepository userRepository;
    private ReportReviewHistoryRepository reportReviewHistoryRepository;
    private BlockchainServicePort blockchainService;
    private CarbonService carbonService;

    private JwtUserDetails enterpriseUser;
    private JwtUserDetails reviewerUser;
    private CarbonReport report;

    @BeforeEach
    void setUp() {
        carbonReportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        userRepository = mock(UserRepository.class);
        reportReviewHistoryRepository = mock(ReportReviewHistoryRepository.class);
        blockchainService = mock(BlockchainServicePort.class);

        carbonService = new CarbonService(
                carbonReportRepository,
                enterpriseRepository,
                userRepository,
                objectMapper,
                mock(CreditScoreService.class),
                mock(EmissionRatingService.class),
                blockchainService,
                mock(DigitalSignatureService.class),
                mock(CertificateGateService.class),
                mock(QuotaAllocationService.class),
                mock(IndustryBenchmarkRepository.class),
                new UnitConversionService(),
                mock(CarbonCoinService.class),
                mock(ReportChainRecordRepository.class),
                reportReviewHistoryRepository);

        enterpriseUser = new JwtUserDetails();
        enterpriseUser.setUserId(1L);
        enterpriseUser.setUsername("enterprise");
        enterpriseUser.setRoles(List.of("ENTERPRISE"));

        reviewerUser = new JwtUserDetails();
        reviewerUser.setUserId(2L);
        reviewerUser.setUsername("reviewer");
        reviewerUser.setRoles(List.of("REVIEWER"));

        report = CarbonReport.builder()
                .reportNo(REPORT_NO)
                .enterpriseId(ENTERPRISE_ID)
                .submitterId(1L)
                .accountingPeriod("2026-Q1")
                .title("2026 年一季度碳排放报告")
                .reportType(1)
                .emissionData("{}")
                .status(ReportStatusEnum.APPROVED.getCode())
                .totalEmission(new BigDecimal("9040.36"))
                .build();
        report.setId(REPORT_ID);
        report.setSignatureData(null);

        when(carbonReportRepository.findByIdAndDeletedFalse(REPORT_ID)).thenReturn(Optional.of(report));
        when(carbonReportRepository.findPriorPeriodCandidates(
                any(), any(), any(), any(), any(Pageable.class))).thenReturn(List.of());
        when(reportReviewHistoryRepository.findMaxRoundNoByReportId(REPORT_ID)).thenReturn(Optional.empty());
    }

    /** 账本顺序（旧 → 新），与端口契约一致。 */
    private List<ChainReportVersionDto> ledgerOrderedVersions() {
        return List.of(
                ChainReportVersionDto.builder().createdAt("2026-03-01T00:00:00Z")
                        .schemaVersion("v1").build(),
                ChainReportVersionDto.builder().createdAt("2026-06-01T00:00:00Z")
                        .accountingPeriod("2026-Q1").totalEmission("8000")
                        .schemaVersion("v2").build(),
                ChainReportVersionDto.builder().createdAt("2026-09-01T00:00:00Z")
                        .accountingPeriod("2026-Q2").totalEmission("9040.36")
                        .schemaVersion("v2").build());
    }

    @Test
    @DisplayName("有 3 个版本 → 反转成「最新在前」返回（第 0 条是 2026-09）")
    void chainHistory_isReturnedNewestFirst() {
        when(blockchainService.queryReportHistory(REF)).thenReturn(ledgerOrderedVersions());

        List<ChainReportVersionDto> versions = carbonService.getReportChainHistory(reviewerUser, REPORT_ID);

        assertEquals(3, versions.size());
        assertEquals("2026-09-01T00:00:00Z", versions.get(0).getCreatedAt(),
                "第一行必须是最新一版；若拿到最老一版，就是 Wave 1 修过的排序 bug 的镜像");
        assertEquals("2026-06-01T00:00:00Z", versions.get(1).getCreatedAt());
        assertEquals("2026-03-01T00:00:00Z", versions.get(2).getCreatedAt());
        assertEquals("v1", versions.get(2).getSchemaVersion());
    }

    @Test
    @DisplayName("端口返回空列表 → 返回空列表（不是 null、不是异常）")
    void chainHistory_emptyStaysEmpty() {
        when(blockchainService.queryReportHistory(REF)).thenReturn(List.of());

        List<ChainReportVersionDto> versions = carbonService.getReportChainHistory(reviewerUser, REPORT_ID);

        assertNotNull(versions);
        assertTrue(versions.isEmpty());
    }

    @Test
    @DisplayName("端口返回 null（违反契约）→ 抛异常，不归一成空列表「链上确实没有」")
    void chainHistory_nullFromPortFailsClosed() {
        // 端口契约（BlockchainServicePort#queryReportHistory 第 3 条）：null 只表示调用失败，
        // 失败必须以异常表达。门面若把 null 归一成 List.of()，前端就会把一次故障
        // 渲染成中性的「链上暂无版本记录」——这正是 T-22-16 要消除的混同。
        // 这条守卫是「退回归一写法」时会变红的那一条。
        when(blockchainService.queryReportHistory(REF)).thenReturn(null);

        BlockchainException ex = assertThrows(BlockchainException.class,
                () -> carbonService.getReportChainHistory(reviewerUser, REPORT_ID),
                "null 必须冒泡成异常；写成空列表等于把「读不到」说成「没有」");
        assertTrue(ex.getMessage().contains("null"), "异常信息应点明端口返回了 null：" + ex.getMessage());
    }

    @Test
    @DisplayName("includeChainHistory=true 且端口抛 BlockchainException → 详情仍返回，chainVersions 为 null")
    void detailSurvivesChainOutageWithNullChainVersions() {
        when(blockchainService.queryReportHistory(REF))
                .thenThrow(BlockchainException.chaincodeInvokeFailed("QueryReportHistory", "peer down"));

        CarbonReportResponse response = carbonService.getReport(reviewerUser, REPORT_ID, true);

        // 主数据必须完好：履历是辅助信息，不能让一次 Fabric 抖动使企业看不到自己的报告
        assertEquals(REPORT_ID, response.getId());
        assertEquals("2026 年一季度碳排放报告", response.getTitle());
        // null ≠ 空列表：前端据此走 error 态 + 刷新，而不是中性的「暂无版本」
        assertNull(response.getChainVersions(),
                "链不可用时 chainVersions 必须是 null；写成空列表会把「取不到」伪装成「确实没有」（T-22-16）");
    }

    @Test
    @DisplayName("includeChainHistory=true 且端口正常 → chainVersions 填充且最新在前")
    void detailFillsChainVersionsWhenRequested() {
        when(blockchainService.queryReportHistory(REF)).thenReturn(ledgerOrderedVersions());

        CarbonReportResponse response = carbonService.getReport(reviewerUser, REPORT_ID, true);

        assertNotNull(response.getChainVersions());
        assertEquals(3, response.getChainVersions().size());
        assertEquals("2026-09-01T00:00:00Z", response.getChainVersions().get(0).getCreatedAt());
    }

    @Test
    @DisplayName("includeChainHistory=false（含 2 参重载）→ 从不调用端口（不展开就不打 Fabric）")
    void detailDoesNotTouchChainWhenNotRequested() {
        CarbonReportResponse viaOverload = carbonService.getReport(reviewerUser, REPORT_ID);
        CarbonReportResponse viaExplicitFalse = carbonService.getReport(reviewerUser, REPORT_ID, false);

        assertNotNull(viaOverload);
        assertNotNull(viaExplicitFalse);
        assertNull(viaOverload.getChainVersions());
        assertNull(viaExplicitFalse.getChainVersions());
        verify(blockchainService, never()).queryReportHistory(any());
    }

    @Test
    @DisplayName("2 参重载仍执行 22-02 的 enrichReviewScreenFields（lastReviewRound 不因签名变更丢失）")
    void twoArgOverloadStillEnrichesReviewScreenFields() {
        when(reportReviewHistoryRepository.findMaxRoundNoByReportId(REPORT_ID)).thenReturn(Optional.of(2));

        CarbonReportResponse response = carbonService.getReport(reviewerUser, REPORT_ID);

        assertEquals(Integer.valueOf(2), response.getLastReviewRound(),
                "方法体搬进 3 参重载后，2 参委托路径必须仍然补上轮次；否则 22-02 的 DTO 契约静默失效");
    }

    @Test
    @DisplayName("企业请求他人报告履历 → 抛权限异常，且不访问链码（T-22-13）")
    void enterpriseCannotReadOtherEnterprisesChainHistory() {
        Enterprise otherEnterprise = Enterprise.builder()
                .userId(99L)
                .enterpriseName("Other Corp")
                .creditCode("123456789012345678")
                .build();
        otherEnterprise.setId(99L);
        // 当前企业用户关联的是 99，而报告属于 5
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(otherEnterprise));

        assertThrows(AuthorizationException.class,
                () -> carbonService.getReportChainHistory(enterpriseUser, REPORT_ID));

        verify(blockchainService, never()).queryReportHistory(any());
    }

    @Test
    @DisplayName("企业请求本企业报告履历 → 允许")
    void enterpriseCanReadOwnChainHistory() {
        Enterprise ownEnterprise = Enterprise.builder()
                .userId(1L)
                .enterpriseName("Own Corp")
                .creditCode("123456789012345678")
                .build();
        ownEnterprise.setId(ENTERPRISE_ID);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(ownEnterprise));
        when(blockchainService.queryReportHistory(REF)).thenReturn(List.of());

        assertNotNull(carbonService.getReportChainHistory(enterpriseUser, REPORT_ID));
        verify(blockchainService).queryReportHistory(eq(REF));
    }

    @Test
    @DisplayName("报告不存在 → 抛 CarbonException（不是 500），不访问链码")
    void missingReportThrows() {
        when(carbonReportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());

        assertThrows(RuntimeException.class,
                () -> carbonService.getReportChainHistory(reviewerUser, 999L));
        verify(blockchainService, never()).queryReportHistory(any());
    }

    // ==================== Phase 22 读回键：服务层必须交出完整身份 ====================
    //
    // 棘轮记录（2026-11-27）：
    //   改前：`queryReportHistory(reportId)`——服务层只传数据库 ID，适配器只能查数字键。
    //        写侧已按 reportNo 写链，于是「链上确实有版本」被读成空/旧版，
    //        而详情页显示得像是「暂无版本」。
    //   新判据：入参必须是 `ReportLedgerRef.of(reportId, report.getReportNo())` 这一对。
    //   变红方式：退回只传 id（编译红）、传 `of(id, null)`（此处 reportNo 断言红 /
    //        桩不匹配导致返回空）、或忘了解析实体上的 reportNo。

    @Test
    @DisplayName("端口入参是 (id, reportNo) 这一对，不是裸 ID")
    void servicePassesFullLedgerIdentityToPort() {
        when(blockchainService.queryReportHistory(REF)).thenReturn(List.of());

        carbonService.getReportChainHistory(reviewerUser, REPORT_ID);

        org.mockito.ArgumentCaptor<ReportLedgerRef> captor =
                org.mockito.ArgumentCaptor.forClass(ReportLedgerRef.class);
        verify(blockchainService).queryReportHistory(captor.capture());
        assertEquals(REPORT_ID, captor.getValue().reportId());
        assertEquals(REPORT_NO, captor.getValue().reportNo(),
                "reportNo 必须来自库内实体；传 null 时适配器无法把任何链上版本归属给这份报告");
    }

    @Test
    @DisplayName("详情 includeChainHistory=true 传同一份身份，且不再二次查库")
    void detailPathUsesSameIdentityWithoutSecondRepositoryLookup() {
        when(blockchainService.queryReportHistory(REF)).thenReturn(ledgerOrderedVersions());

        CarbonReportResponse response = carbonService.getReport(reviewerUser, REPORT_ID, true);

        assertNotNull(response.getChainVersions());
        verify(blockchainService, times(1)).queryReportHistory(eq(REF));
        // 改前详情路径调 getReportChainHistory，等于同一请求查库两次、校验两次。
        verify(carbonReportRepository, times(1)).findByIdAndDeletedFalse(REPORT_ID);
    }

    // ==================== 穿透端点服务半边：GET /blockchain/report/{id} ====================

    @Test
    @DisplayName("穿透端点：库内有报告 → 用库内 reportNo 查链，返回快照")
    void snapshotEndpointResolvesReportNoFromDatabase() {
        when(blockchainService.queryReportSnapshot(REF)).thenReturn("{\"reportNo\":\"CR20260101001\"}");

        String snapshot = carbonService.getReportChainSnapshot(reviewerUser, REPORT_ID);

        assertEquals("{\"reportNo\":\"CR20260101001\"}", snapshot);
        verify(blockchainService).queryReportSnapshot(eq(REF));
    }

    @Test
    @DisplayName("穿透端点：库内无此报告 → REPORT_NOT_FOUND，不再伪装成「链上查无」")
    void snapshotEndpointThrowsWhenReportMissing() {
        // 判据 4(b)：链上身份是 (id, reportNo)，库里没有这个 ID 就没有任何可归属的期望值。
        // 此前这里返回 data:null，与「库内有报告但链上无版本」在最外层完全同形——
        // 监管分不清「这份报告从没上链」和「这个 ID 根本不存在」。
        when(carbonReportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());

        assertThrows(com.oaiss.chain.exception.CarbonException.class,
                () -> carbonService.getReportChainSnapshot(reviewerUser, 999L),
                "库内无此报告必须给业务错误码，不能返回 null");
        // 既然答案已经确定，就不该再去问链（省一次 RPC，也避免把「对象不存在」说成「链上查无」）
        verify(blockchainService, never()).queryReportSnapshot(any());
    }

    @Test
    @DisplayName("穿透端点：企业用户读他人报告快照 → 权限异常，且不访问链码")
    void snapshotEndpointRejectsCrossEnterpriseRead() {
        Enterprise otherEnterprise = Enterprise.builder()
                .userId(99L)
                .enterpriseName("Other Corp")
                .creditCode("123456789012345678")
                .build();
        otherEnterprise.setId(99L);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(otherEnterprise));

        assertThrows(AuthorizationException.class,
                () -> carbonService.getReportChainSnapshot(enterpriseUser, REPORT_ID));

        verify(blockchainService, never()).queryReportSnapshot(any());
    }
}
