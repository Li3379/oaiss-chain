package com.oaiss.chain.service;

import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.IndustryBenchmark;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.enums.AllocationStateEnum;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.IndustryBenchmarkRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import com.oaiss.chain.repository.QuotaTransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 配额发放服务测试。
 *
 * <p>这一层要守住的核心不变量：
 * <ol>
 *   <li><b>算得对</b>：配额 = 发电量 × 基准值，精度 4 位 HALF_UP</li>
 *   <li><b>只发一次</b>：同一报告重复触发不重复发放（幂等）</li>
 *   <li><b>只算不发</b>：配额只写入报告供审计与盈余计算，账本零写入</li>
 *   <li><b>缺数据就失败</b>：基准值/产量/机组类型缺失，一律抛错而非静默跳过</li>
 * </ol>
 *
 * <p><b>本类不再覆盖冲正</b>：{@code revokeForReport} 已随 REQ-D4-04 在 Phase 18 删除
 * （配额不进企业余额 ⇒「收回」无对象；驳回时回收的是碳币）。它的 4 个 {@code revoke_*}
 * 测试随之删除——保留它们只会测一个不存在的方法。
 *
 * <p>会漏掉的：与上链时序的耦合、真实 DB 的唯一键约束——那需要集成测试。
 */
class QuotaAllocationServiceTest {

    private CarbonReportRepository reportRepository;
    private EnterpriseRepository enterpriseRepository;
    private IndustryBenchmarkRepository benchmarkRepository;
    private QuotaTransactionRepository quotaTransactionRepository;
    private QuotaAccountRepository quotaAccountRepository;
    private QuotaAllocationService allocationService;

    private CarbonReport report;
    private Enterprise enterprise;
    private QuotaAccount account;

    @BeforeEach
    void setUp() {
        reportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        benchmarkRepository = mock(IndustryBenchmarkRepository.class);
        quotaTransactionRepository = mock(QuotaTransactionRepository.class);
        quotaAccountRepository = mock(QuotaAccountRepository.class);

        allocationService = new QuotaAllocationService(reportRepository, enterpriseRepository,
                benchmarkRepository, quotaTransactionRepository, quotaAccountRepository);

        report = new CarbonReport();
        report.setId(100L);
        report.setEnterpriseId(10L);
        report.setOutputQuantity(new BigDecimal("1000.0000"));
        report.setOutputUnit("MWh");
        report.setUnitType("II");
        report.setPeriodYear(2026);
        report.setPeriodQuarter(1);
        report.setScope1Emission(new BigDecimal("700.0000"));

        enterprise = new Enterprise();
        enterprise.setId(10L);

        // 余额的唯一真相源是 quota_account（enterprise 的四个余额列已在 Phase 17 删除）
        account = QuotaAccount.builder()
                .enterpriseId(10L)
                .total(new BigDecimal("5000.0000"))
                .used(BigDecimal.ZERO)
                .tradable(new BigDecimal("5000.0000"))
                .frozen(BigDecimal.ZERO)
                .build();

        when(reportRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(report));
        when(enterpriseRepository.findById(10L)).thenReturn(Optional.of(enterprise));
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(10L))
                .thenReturn(Optional.of(account));
        when(reportRepository.save(any(CarbonReport.class))).thenAnswer(i -> i.getArgument(0));
    }

    private IndustryBenchmark benchmark(String value) {
        return IndustryBenchmark.builder()
                .industryCode("POWER")
                .unitType("II")
                .benchmarkYear(2026)
                .benchmarkKind("GENERATION_BENCHMARK")
                .benchmarkValue(new BigDecimal(value))
                .benchmarkUnit("tCO2/MWh")
                .build();
    }

    // ==================== 计算正确性 ====================

    @Test
    @DisplayName("配额 = 发电量 × 基准值，精度 4 位 HALF_UP")
    void allocate_computesQuotaWithCorrectScale() {
        when(benchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        "POWER", "II", 2026, "GENERATION_BENCHMARK"))
                .thenReturn(Optional.of(benchmark("0.7985")));

        QuotaAllocationService.AllocationResult result =
                allocationService.allocateForReport(100L, 7L);

        // 1000 × 0.7985 = 798.5000
        assertEquals(new BigDecimal("798.5000"), result.getQuotaAmount());
        assertEquals(4, result.getQuotaAmount().scale());
    }

    @Test
    @DisplayName("精度：产品超过 4 位小数时 HALF_UP 舍入")
    void allocate_roundsHalfUp() {
        report.setOutputQuantity(new BigDecimal("1234.5678"));
        when(benchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(Optional.of(benchmark("0.7985")));

        QuotaAllocationService.AllocationResult result =
                allocationService.allocateForReport(100L, 7L);

        // 1234.5678 × 0.7985 = 985.80238830 → 4 位 HALF_UP = 985.8024
        assertEquals(4, result.getQuotaAmount().scale());
        assertEquals(new BigDecimal("985.8024"), result.getQuotaAmount());
    }

    // ==================== 幂等 ====================

    @Test
    @DisplayName("已发放（ALLOCATED）→ 幂等返回，不重复写库")
    void allocate_isIdempotentWhenAlreadyAllocated() {
        report.setAllocationState(AllocationStateEnum.ALLOCATED.getCode());
        report.setQuotaAllocatedAmount(new BigDecimal("798.5000"));

        QuotaAllocationService.AllocationResult result =
                allocationService.allocateForReport(100L, 7L);

        assertEquals(new BigDecimal("798.5000"), result.getQuotaAmount());
        assertTrue(result.isIdempotentSkip());
        // 幂等的证据：报告未被重写、金额未变（本类已无账本依赖可 verify——
        // QuotaAllocationService 不再持有 quotaLedgerService，本身就是
        // 「配额只算不发」在结构上的证明）。
        verify(reportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("已冲正（REVOKED）→ 允许重发，序号递增（配额只算不发）")
    void allocate_reallocatesAfterRevokeWithIncrementedSeq() {
        report.setAllocationState(AllocationStateEnum.REVOKED.getCode());
        when(quotaTransactionRepository.countByRelatedReportIdAndAllocationSeqIsNotNull(100L))
                .thenReturn(1L);
        when(benchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(Optional.of(benchmark("0.7985")));

        allocationService.allocateForReport(100L, 7L);

        // 2026-11-03 语义变更：配额只算不发。
        // 结构上的证明已经内建——QuotaAllocationService 不再持有账本依赖。
        // 序号仍应为 2（已发过 1 次）——它是「该报告是否已结算」的幂等真相源
        assertEquals(2, report.getAllocationSeq());
        // 配额值仍被算出并记录（盈余 = 配额 − 实排 依赖它）
        assertEquals(0, new BigDecimal("798.5000").compareTo(report.getQuotaAllocatedAmount()));
    }

    // ==================== 缺数据 ====================

    @Test
    @DisplayName("基准值缺失 → 抛错，指明行业/年度/机组类型")
    void allocate_failsWhenBenchmarkMissing() {
        when(benchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> allocationService.allocateForReport(100L, 7L));

        String msg = ex.getMessage();
        assertTrue(msg.contains("2026") || msg.contains("基准值"),
                "错误信息应指明缺失的年度或基准值，实际: " + msg);
    }

    @Test
    @DisplayName("产量为空 → 抛错")
    void allocate_failsWhenOutputMissing() {
        report.setOutputQuantity(null);

        assertThrows(BusinessException.class,
                () -> allocationService.allocateForReport(100L, 7L));
    }

    @Test
    @DisplayName("产量 ≤ 0 → 抛错")
    void allocate_failsWhenOutputNonPositive() {
        report.setOutputQuantity(BigDecimal.ZERO);

        assertThrows(BusinessException.class,
                () -> allocationService.allocateForReport(100L, 7L));
    }

    @Test
    @DisplayName("机组类型为空 → 抛错")
    void allocate_failsWhenUnitTypeMissing() {
        report.setUnitType(null);

        assertThrows(BusinessException.class,
                () -> allocationService.allocateForReport(100L, 7L));
    }

    @Test
    @DisplayName("核算年度为空 → 抛错")
    void allocate_failsWhenPeriodYearMissing() {
        report.setPeriodYear(null);

        assertThrows(BusinessException.class,
                () -> allocationService.allocateForReport(100L, 7L));
    }

    @Test
    @DisplayName("报告不存在 → 抛错")
    void allocate_failsWhenReportNotFound() {
        when(reportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());

        assertThrows(BusinessException.class,
                () -> allocationService.allocateForReport(999L, 7L));
    }

    // ==================== 盈余判定 ====================

    @Test
    @DisplayName("实排 < 配额 → SURPLUS")
    void judgement_surplus() {
        when(benchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(Optional.of(benchmark("0.7985")));

        QuotaAllocationService.AllocationResult r = allocationService.allocateForReport(100L, 7L);

        // 配额 798.5，范围一排放 700 → 盈余 98.5
        assertEquals(QuotaAllocationService.Judgement.SURPLUS, r.getJudgement());
        assertEquals(new BigDecimal("98.5000"), r.getSurplusOrGap());
    }

    @Test
    @DisplayName("实排 > 配额 → SHORTFALL")
    void judgement_shortfall() {
        report.setScope1Emission(new BigDecimal("900.0000"));
        when(benchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(Optional.of(benchmark("0.7985")));

        QuotaAllocationService.AllocationResult r = allocationService.allocateForReport(100L, 7L);

        assertEquals(QuotaAllocationService.Judgement.SHORTFALL, r.getJudgement());
    }

    @Test
    @DisplayName("范围一排放为空 → UNDETERMINED（不是默认无盈余）")
    void judgement_undeterminedWhenScope1Missing() {
        report.setScope1Emission(null);
        when(benchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(Optional.of(benchmark("0.7985")));

        QuotaAllocationService.AllocationResult r = allocationService.allocateForReport(100L, 7L);

        assertEquals(QuotaAllocationService.Judgement.UNDETERMINED, r.getJudgement());
        assertNull(r.getSurplusOrGap());
    }
}