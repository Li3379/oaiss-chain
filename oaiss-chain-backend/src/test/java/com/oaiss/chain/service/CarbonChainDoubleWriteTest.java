package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.ReviewRequest;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.ReportChainRecord;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.ReportReviewHistoryRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 链上双写一致性测试（REQ-D4-04 / T-18-21、T-18-22）。
 *
 * <p><b>为什么必须单独立类</b>：{@code report_chain_record} 是 Phase 17 新建的存证真值表。
 * 若只建表不接线，它就是第四张「存在但没人读写」的死表——启动通过、单测通过，
 * 但那 30 张表里永远有一张没人写。
 *
 * <p>本类守住的不变量（缺一条就等于允许单边状态存在）：
 * <ol>
 *   <li>上链成功 → 存证行的 {@code tx_hash} 必须与主表哈希一致</li>
 *   <li>上链失败 → 主表哈希为空，且存证行<b>不存在</b>（不是「save 没被调用」）</li>
 *   <li>重复上链 → 更新既有行，不撞 {@code uk_entity}</li>
 *   <li>正常上链不写对账字段（{@code block_number} / {@code chain_mark}）</li>
 *   <li><b>upsert 之后</b>的副作用抛异常 → 主表清空的同时存证行也被清掉</li>
 * </ol>
 *
 * <p>第 5 条是 T-18-21 的另一半：顺序约束只保证「哈希赋值 → upsert」这一段，
 * 而信用分/评级抛异常发生在 upsert <b>之后</b>，只有显式清理才能消除单边状态。
 *
 * <p>会漏掉的：真实事务边界（本节为纯 Mockito，不起 Spring 上下文）、
 * 真实 DB 的唯一键约束——那由 {@code ReportChainRecordRepositoryTest} 覆盖。
 */
class CarbonChainDoubleWriteTest {

    private static final Long REPORT_ID = 100L;
    private static final String TX_HASH = "tx_abc";

    private CarbonReportRepository reportRepository;
    private EnterpriseRepository enterpriseRepository;
    private CreditScoreService creditScoreService;
    private EmissionRatingService emissionRatingService;
    private BlockchainServicePort blockchainService;
    private ReportChainRecordRepository reportChainRecordRepository;
    private ReportReviewHistoryRepository reportReviewHistoryRepository;
    private CarbonService carbonService;

    private CarbonReport report;

    @BeforeEach
    void setUp() {
        reportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        creditScoreService = mock(CreditScoreService.class);
        emissionRatingService = mock(EmissionRatingService.class);
        blockchainService = mock(BlockchainServicePort.class);
        reportChainRecordRepository = mock(ReportChainRecordRepository.class);
        reportReviewHistoryRepository = mock(ReportReviewHistoryRepository.class);

        carbonService = new CarbonService(
                reportRepository,
                enterpriseRepository,
                mock(UserRepository.class),
                new ObjectMapper(),
                creditScoreService,
                emissionRatingService,
                blockchainService,
                mock(DigitalSignatureService.class),
                mock(CertificateGateService.class),
                mock(QuotaAllocationService.class),
                mock(com.oaiss.chain.repository.IndustryBenchmarkRepository.class),
                new UnitConversionService(),
                mock(CarbonCoinService.class),
                reportChainRecordRepository,
                reportReviewHistoryRepository);

        report = CarbonReport.builder()
                .reportNo("CR20260101001")
                .enterpriseId(10L)
                .accountingPeriod("2026-Q1")
                .title("双写测试报告")
                .reportType(1)
                .emissionData("{}")
                .status(ReportStatusEnum.APPROVED.getCode())
                .totalEmission(new BigDecimal("1000.0000"))
                .scope1Emission(new BigDecimal("700.0000"))
                .scope2Emission(new BigDecimal("200.0000"))
                .scope3Emission(new BigDecimal("100.0000"))
                .build();
        report.setId(REPORT_ID);

        when(reportRepository.findByIdAndDeletedFalse(REPORT_ID)).thenReturn(Optional.of(report));
        when(reportRepository.save(any(CarbonReport.class))).thenAnswer(i -> i.getArgument(0));
        when(enterpriseRepository.findById(10L)).thenReturn(Optional.of(new Enterprise()));
    }

    /** 通过反射调私有方法：绕开 certify 的状态机与验签前置校验，只测双写本身 */
    private void invokeSideEffects() {
        ReflectionTestUtils.invokeMethod(carbonService, "applyApprovedReportSideEffects", report, 7L);
    }

    /** 同上，返回 boolean 便于断言失败分支 */
    private boolean invokeAutoCommit() {
        // Phase 22 起 autoCommitToChain 多了一个 String[] 出参（回传上链失败原因，
        // 供审核响应带出可操作提示）。反射调用必须同步这个签名，否则报
        // "Method not found"——那是签名漂移，不是双写逻辑的问题。
        Boolean result = ReflectionTestUtils.invokeMethod(
                carbonService, "autoCommitToChain", report, 7L, new String[1]);
        return Boolean.TRUE.equals(result);
    }

    private ReportChainRecord captureSavedRecord() {
        ArgumentCaptor<ReportChainRecord> captor = ArgumentCaptor.forClass(ReportChainRecord.class);
        verify(reportChainRecordRepository, atLeastOnce()).save(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("上链成功 → 存证行的 txHash 与主表哈希一致")
    void successfulChain_createsChainRecordWithSameTxHash() {
        when(blockchainService.commitReportSnapshot(any())).thenReturn(TX_HASH);

        invokeSideEffects();

        ReportChainRecord saved = captureSavedRecord();
        assertEquals(ReportChainRecord.ENTITY_TYPE_REPORT, saved.getEntityType());
        assertEquals(REPORT_ID, saved.getEntityId());
        assertEquals(TX_HASH, saved.getTxHash());
        assertEquals(TX_HASH, report.getBlockchainTxHash(), "存证行与主表必须是同一个哈希");
        assertNotNull(saved.getMarkedAt(), "上链时间必须写入，否则无法审计");
        assertEquals(7L, saved.getMarkedBy());
    }

    @Test
    @DisplayName("上链失败 → 主表哈希为空，且存证行不存在（不是 save 未调用）")
    void chainFailure_leavesBothSidesEmpty() {
        when(blockchainService.commitReportSnapshot(any()))
                .thenThrow(new RuntimeException("链上节点不可用"));

        assertFalse(invokeAutoCommit(), "上链失败必须返回 false，让报告保持 APPROVED 等待补救");

        assertNull(report.getBlockchainTxHash(), "失败路径不得留下哈希");
        assertNull(report.getOnChainAt(), "失败路径不得留下上链时间");
        // 关键：断言的是「没有任何存证行落地」，而不只是「save 未被调用」——
        // 后者只覆盖 upsert 之前失败，覆盖不到「已写入后回滚」这一半。
        verify(reportChainRecordRepository, never()).save(any(ReportChainRecord.class));
    }

    @Test
    @DisplayName("重复上链 → 更新既有行（复用同一实例），不撞 uk_entity")
    void repeatedChain_updatesExistingRowInsteadOfInserting() {
        ReportChainRecord existing = ReportChainRecord.builder()
                .entityType(ReportChainRecord.ENTITY_TYPE_REPORT)
                .entityId(REPORT_ID)
                .txHash("tx_old")
                .build();
        existing.setId(55L);
        when(reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, REPORT_ID))
                .thenReturn(Optional.of(existing));
        when(blockchainService.commitReportSnapshot(any())).thenReturn(TX_HASH);

        invokeSideEffects();

        ReportChainRecord saved = captureSavedRecord();
        assertSame(existing, saved, "必须复用查到的实例（upsert），裸 builder 插入会撞 uk_entity");
        assertEquals(TX_HASH, saved.getTxHash());
        assertEquals(55L, saved.getId(), "主键必须保持不变——更新而不是新建");
    }

    @Test
    @DisplayName("正常上链不写对账字段（block_number / chain_mark 归对账任务）")
    void chainRecord_doesNotSetBlockNumberOrChainMark() {
        when(blockchainService.commitReportSnapshot(any())).thenReturn(TX_HASH);

        invokeSideEffects();

        ReportChainRecord saved = captureSavedRecord();
        assertNull(saved.getChainMark(), "chainMark 归 ChainReconciliationService，正常上链不得写");
        assertNull(saved.getChainMarkReason(), "chainMarkReason 同上");
    }

    @Test
    @DisplayName("upsert 之后副作用抛异常 → 主表哈希与存证行同时归零")
    void postUpsertFailure_clearsChainRecordToo() {
        ReportChainRecord existing = ReportChainRecord.builder()
                .entityType(ReportChainRecord.ENTITY_TYPE_REPORT)
                .entityId(REPORT_ID)
                .txHash("tx_old")
                .build();
        existing.setId(55L);
        when(reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, REPORT_ID))
                .thenReturn(Optional.of(existing));
        when(blockchainService.commitReportSnapshot(any())).thenReturn(TX_HASH);
        // 信用分加分在 upsert 之后抛异常——这是「chain_record 有、主表哈希为 null」的标准触发器
        doThrow(new RuntimeException("信用分服务不可用"))
                .when(creditScoreService).addBonusPoints(any(), anyInt(), anyString(), any());

        assertFalse(invokeAutoCommit(), "副作用失败必须返回 false");

        assertNull(report.getBlockchainTxHash(), "catch 必须清空哈希");
        assertNull(report.getOnChainAt(), "catch 必须清空上链时间");
        // 关键断言：已写入的存证行必须被同一分支清掉，否则留下单边状态（T-18-21）
        verify(reportChainRecordRepository).delete(existing);
    }

    @Test
    @DisplayName("G-05: certifyReport 驳回清空主表哈希时，将既有存证记录标记为 CERTIFY_REJECTED 且保留历史 txHash")
    void certifyReject_marksExistingChainRecordAsCertifyRejected() {
        report.setStatus(ReportStatusEnum.ON_CHAIN.getCode());
        report.setBlockchainTxHash(TX_HASH);
        report.setOnChainAt(LocalDateTime.now());

        ReportChainRecord existing = ReportChainRecord.builder()
                .entityType(ReportChainRecord.ENTITY_TYPE_REPORT)
                .entityId(REPORT_ID)
                .txHash(TX_HASH)
                .build();
        existing.setId(55L);
        when(reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, REPORT_ID))
                .thenReturn(Optional.of(existing));

        JwtUserDetails adminUser = JwtUserDetails.builder()
                .userId(99L)
                .username("admin")
                .roles(List.of("ADMIN"))
                .build();
        ReviewRequest rejectRequest = new ReviewRequest(
                REPORT_ID, ReportStatusEnum.REJECTED.getCode(), "核查复核驳回");

        carbonService.certifyReport(adminUser, rejectRequest);

        assertEquals(ReportStatusEnum.REJECTED.getCode(), report.getStatus());
        assertNull(report.getBlockchainTxHash(), "驳回必须清空主表哈希");
        assertNull(report.getOnChainAt(), "驳回必须清空主表上链时间");

        ReportChainRecord saved = captureSavedRecord();
        assertSame(existing, saved);
        assertEquals(TX_HASH, saved.getTxHash(), "存证行必须保留历史 txHash 审计线索");
        assertEquals("CERTIFY_REJECTED", saved.getChainMark());
        assertEquals("认证复核驳回，主表哈希已清理", saved.getChainMarkReason());
        assertEquals(99L, saved.getMarkedBy());
    }

    @Test
    @DisplayName("G-05: 原 CERTIFY_REJECTED 记录重新上链后显式清零 chainMark 与 chainMarkReason")
    void rechainAfterCertifyRejected_clearsChainMarkAndReason() {
        ReportChainRecord rejectedRecord = ReportChainRecord.builder()
                .entityType(ReportChainRecord.ENTITY_TYPE_REPORT)
                .entityId(REPORT_ID)
                .txHash("tx_old_rejected")
                .chainMark("CERTIFY_REJECTED")
                .chainMarkReason("认证复核驳回，主表哈希已清理")
                .build();
        rejectedRecord.setId(55L);
        when(reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, REPORT_ID))
                .thenReturn(Optional.of(rejectedRecord));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx_rechained_new");

        invokeSideEffects();

        ReportChainRecord saved = captureSavedRecord();
        assertSame(rejectedRecord, saved);
        assertEquals("tx_rechained_new", saved.getTxHash());
        assertNull(saved.getChainMark(), "重新上链后 chainMark 必须被显式清零");
        assertNull(saved.getChainMarkReason(), "重新上链后 chainMarkReason 必须被显式清零");
    }
}
