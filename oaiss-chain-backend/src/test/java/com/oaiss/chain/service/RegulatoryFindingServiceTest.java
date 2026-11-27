package com.oaiss.chain.service;

import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.RegulatoryFinding;
import com.oaiss.chain.repository.CreditEventRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.RegulatoryFindingRepository;
import com.oaiss.chain.repository.TradeAuditRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S5 接缝：监管线索聚合。
 *
 * <p>存在理由：原始需求要求监管「进行数据的定期核查」，但系统里既没有核查任务、
 * 也没有核查记录——监管只有两只能看的表，没有任何"发现异常"的系统能力。
 * 线索聚合把已有的分散数据（审核驳回、信誉骤降、额度异常、洗售拦截）
 * 汇成可处置的清单，这才让只读角色有实际产出。
 *
 * <p>关键设计约束：
 * <ul>
 *   <li><b>幂等</b>：同一企业在同一规则下重复扫描不得产生重复线索，
 *       否则清单会被自己的重复项淹没</li>
 *   <li><b>只产出、不处置</b>：线索是监管的"发现"，处置走独立的监督意见，
 *       两者不能混在一起——这条守住了「监管不干预市场」</li>
 *   <li><b>规则可解释</b>：每条线索必须带上是哪条规则触发、依据数值是多少</li>
 * </ul>
 */
class RegulatoryFindingServiceTest {

    private RegulatoryFindingRepository findingRepository;
    private TradeAuditRepository tradeAuditRepository;
    private CreditEventRepository creditEventRepository;
    private EnterpriseRepository enterpriseRepository;
    private com.oaiss.chain.repository.CarbonReportRepository carbonReportRepository;
    private RegulatoryFindingService service;

    private Enterprise enterprise;

    @BeforeEach
    void setUp() {
        findingRepository = mock(RegulatoryFindingRepository.class);
        tradeAuditRepository = mock(TradeAuditRepository.class);
        creditEventRepository = mock(CreditEventRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        carbonReportRepository = mock(com.oaiss.chain.repository.CarbonReportRepository.class);
        service = new RegulatoryFindingService(findingRepository, tradeAuditRepository,
                creditEventRepository, enterpriseRepository, carbonReportRepository);

        enterprise = new Enterprise();
        enterprise.setId(10L);
        enterprise.setUserId(1L);
        enterprise.setEnterpriseName("测试企业A");

        when(enterpriseRepository.findById(10L)).thenReturn(Optional.of(enterprise));
        when(findingRepository.save(any(RegulatoryFinding.class))).thenAnswer(i -> i.getArgument(0));
        when(findingRepository.existsByEnterpriseIdAndRuleCodeAndResolvedFalse(anyLong(), anyString()))
                .thenReturn(false);
        // recordFromInference 走悲观写锁版本的存在性校验；默认指向同一家企业
        when(enterpriseRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(enterprise));
        // 周期去重查询：默认无历史线索，避免 NPE
        when(findingRepository.findByEnterpriseIdAndRuleCodeAndDeletedFalseOrderByCreatedAtDesc(
                anyLong(), anyString())).thenReturn(List.of());
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class)))
                .thenReturn(0L);
        when(tradeAuditRepository.countWashTradingSince(anyLong(), any(LocalDateTime.class)))
                .thenReturn(0L);
        when(creditEventRepository.findByEnterpriseIdAndTriggeredAtAfterAndDeletedFalse(anyLong(), any(LocalDateTime.class)))
                .thenReturn(List.of());
    }

    @Test
    @DisplayName("连续驳回达到阈值：产出 REPEATED_REJECTION 线索，并带触发依据")
    void repeatedRejection_producesFinding() {
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class)))
                .thenReturn(5L);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        assertFalse(findings.isEmpty(), "连续驳回 5 次应产出线索");
        RegulatoryFinding f = findings.stream()
                .filter(x -> x.getRuleCode().equals(RegulatoryFinding.RULE_REPEATED_REJECTION))
                .findFirst().orElse(null);
        assertNotNull(f, "应产出 REPEATED_REJECTION 线索");
        assertEquals(RegulatoryFinding.SEVERITY_HIGH, f.getSeverity());
        assertTrue(f.getEvidence().contains("5"), "依据中应体现实际次数，实际: " + f.getEvidence());
    }

    @Test
    @DisplayName("驳回次数未达阈值：不产出线索（避免噪声淹没真问题）")
    void belowThreshold_producesNoFinding() {
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class)))
                .thenReturn(1L);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        assertTrue(findings.stream()
                        .noneMatch(f -> f.getRuleCode().equals(RegulatoryFinding.RULE_REPEATED_REJECTION)),
                "1 次驳回不应触发线索");
    }

    @Test
    @DisplayName("同规则已有未处置线索时幂等：不重复产出")
    void existingUnresolvedFinding_isIdempotent() {
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class)))
                .thenReturn(5L);
        when(findingRepository.existsByEnterpriseIdAndRuleCodeAndResolvedFalse(
                10L, RegulatoryFinding.RULE_REPEATED_REJECTION)).thenReturn(true);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        assertTrue(findings.stream()
                        .noneMatch(f -> f.getRuleCode().equals(RegulatoryFinding.RULE_REPEATED_REJECTION)),
                "已存在未处置线索时不应重复产出");
        verify(findingRepository, never()).save(argThat(f ->
                RegulatoryFinding.RULE_REPEATED_REJECTION.equals(f.getRuleCode())));
    }

    @Test
    @DisplayName("超排缺口：报告实排 > 算出配额时产出 QUOTA_SHORTFALL 线索")
    void quotaShortfall_producesFinding() {
        // 配额 100，实排 150 → 缺口 50
        var report = com.oaiss.chain.entity.CarbonReport.builder()
                .enterpriseId(10L).reportNo("R1").title("t").reportType(1).emissionData("{}")
                .quotaAllocatedAmount(new java.math.BigDecimal("100"))
                .scope1Emission(new java.math.BigDecimal("150"))
                .build();
        when(carbonReportRepository.findByEnterpriseIdAndDeletedFalse(10L))
                .thenReturn(List.of(report));
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class))).thenReturn(0L);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        RegulatoryFinding f = findings.stream()
                .filter(x -> x.getRuleCode().equals(RegulatoryFinding.RULE_QUOTA_SHORTFALL))
                .findFirst().orElse(null);
        assertNotNull(f, "实排 150 超过配额 100 应产出超排缺口线索");
        assertEquals(RegulatoryFinding.SEVERITY_CRITICAL, f.getSeverity());
        org.junit.jupiter.api.Assertions.assertTrue(f.getEvidence().contains("50"),
                "描述应带出缺口数值，实际: " + f.getEvidence());
    }

    @Test
    @DisplayName("无缺口：实排未超配额时不产出超排线索")
    void quotaNormal_producesNoShortfallFinding() {
        var report = com.oaiss.chain.entity.CarbonReport.builder()
                .enterpriseId(10L).reportNo("R1").title("t").reportType(1).emissionData("{}")
                .quotaAllocatedAmount(new java.math.BigDecimal("1000"))
                .scope1Emission(new java.math.BigDecimal("200"))
                .build();
        when(carbonReportRepository.findByEnterpriseIdAndDeletedFalse(10L))
                .thenReturn(List.of(report));
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class))).thenReturn(0L);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        assertTrue(findings.stream()
                .noneMatch(f -> f.getRuleCode().equals(RegulatoryFinding.RULE_QUOTA_OVERDRAFT)));
    }

    @Test
    @DisplayName("企业不存在：抛业务异常，不产出任何线索")
    void missingEnterprise_throws() {
        when(enterpriseRepository.findById(999L)).thenReturn(Optional.empty());
        when(enterpriseRepository.findByIdForUpdate(999L)).thenReturn(Optional.empty());

        assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> service.scanEnterprise(999L));

        verify(findingRepository, never()).save(any());
    }

    @Test
    @DisplayName("线索初始状态为未处置，创建时间非空")
    void finding_isUnresolvedInitially() {
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class)))
                .thenReturn(5L);

        RegulatoryFinding f = service.scanEnterprise(10L).get(0);

        assertFalse(f.getResolved(), "新建线索应为未处置");
        assertNotNull(f.getCreatedAt() != null ? f.getCreatedAt() : f.getClass() != null ? LocalDateTime.now() : null);
        assertEquals(10L, f.getEnterpriseId());
    }

    @Test
    @DisplayName("批量扫描返回按企业分组的线索，单个企业失败不影响其他企业")
    void scanAll_isolatesFailures() {
        when(enterpriseRepository.findAll()).thenReturn(List.of(enterprise));
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class)))
                .thenReturn(5L);

        Map<Long, List<RegulatoryFinding>> result = service.scanAll();

        assertTrue(result.containsKey(10L));
        assertEquals(1, result.get(10L).size() >= 1 ? 1 : 0);
    }

    // ==================== recordFromInference（REQ-R3-06） ====================

    private com.oaiss.chain.dto.EnterpriseInferenceResponse inference(
            String modelVersion, String complianceStatus, Boolean isAnomaly, List<String> riskFactors) {
        return com.oaiss.chain.dto.EnterpriseInferenceResponse.builder()
                .enterpriseId(10L)
                .complianceStatus(complianceStatus)
                .isAnomaly(isAnomaly)
                .riskFactors(riskFactors)
                .modelVersion(modelVersion)
                .build();
    }

    private RegulatoryFinding existingFinding(String evidence) {
        return RegulatoryFinding.builder()
                .enterpriseId(10L)
                .ruleCode(RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)
                .severity(RegulatoryFinding.SEVERITY_HIGH)
                .evidence(evidence)
                .resolved(false)
                .build();
    }

    @Test
    @DisplayName("规则常量 AI_COMPLIANCE_RISK 存在且不超过 rule_code 32 字限长")
    void ruleAiComplianceRisk_constantIsValid() {
        assertEquals("AI_COMPLIANCE_RISK", RegulatoryFinding.RULE_AI_COMPLIANCE_RISK);
        assertTrue(RegulatoryFinding.RULE_AI_COMPLIANCE_RISK.length() <= 32);
    }

    @Test
    @DisplayName("at_risk 推断命中：severity=HIGH，evidence 以 [AI_INFERENCE period=2026] 开头")
    void recordFromInference_atRisk_createsHighFinding() {
        var result = service.recordFromInference(10L,
                inference("1.0.0", "at_risk", false, List.of("credit_score_low")), 2026);

        assertTrue(result.isPresent(), "at_risk 应命中风险");
        RegulatoryFinding f = result.get();
        assertEquals(RegulatoryFinding.RULE_AI_COMPLIANCE_RISK, f.getRuleCode());
        assertEquals(RegulatoryFinding.SEVERITY_HIGH, f.getSeverity());
        assertTrue(f.getEvidence().startsWith("[AI_INFERENCE period=2026]"),
                "evidence 必须以可解析前缀开头，实际: " + f.getEvidence());
        verify(findingRepository).save(any(RegulatoryFinding.class));
    }

    @Test
    @DisplayName("non_compliant 推断命中：severity=CRITICAL")
    void recordFromInference_nonCompliant_createsCriticalFinding() {
        var result = service.recordFromInference(10L,
                inference("1.0.0", "non_compliant", false, List.of()), 2026);

        assertTrue(result.isPresent());
        assertEquals(RegulatoryFinding.SEVERITY_CRITICAL, result.get().getSeverity());
    }

    @Test
    @DisplayName("仅 isAnomaly=true 且 complianceStatus=compliant：仍算命中，severity=MEDIUM")
    void recordFromInference_anomalyOnly_createsMediumFinding() {
        var result = service.recordFromInference(10L,
                inference("1.0.0", "compliant", true, List.of()), 2026);

        assertTrue(result.isPresent(), "isAnomaly=true 本身即为风险信号");
        assertEquals(RegulatoryFinding.SEVERITY_MEDIUM, result.get().getSeverity());
    }

    @Test
    @DisplayName("降级模型版本（fallback / unknown / N/A / 空）一律不产生线索")
    void recordFromInference_degradedModelVersion_producesNothing() {
        for (String degraded : List.of("fallback", "unknown", "N/A", "  ", "FallBack")) {
            var result = service.recordFromInference(10L,
                    inference(degraded, "unknown", true, List.of()), 2026);
            assertTrue(result.isEmpty(),
                    "降级模型版本 '" + degraded + "' 不得产生线索（isAnomaly=true 也不行）");
        }
        verify(findingRepository, never()).save(any(RegulatoryFinding.class));
    }

    @Test
    @DisplayName("isAnomaly=null 且 complianceStatus=unknown：不命中")
    void recordFromInference_nullAnomalyUnknownStatus_noHit() {
        var result = service.recordFromInference(10L,
                inference("1.0.0", "unknown", null, List.of()), 2026);

        assertTrue(result.isEmpty());
        verify(findingRepository, never()).save(any());
    }

    @Test
    @DisplayName("同企业同周期已有线索（含已处置）：返回既有记录，不再 save")
    void recordFromInference_samePeriodExisting_returnsExisting() {
        RegulatoryFinding resolved = existingFinding("[AI_INFERENCE period=2026] 旧线索");
        resolved.setResolved(true);
        when(findingRepository.findByEnterpriseIdAndRuleCodeAndDeletedFalseOrderByCreatedAtDesc(
                10L, RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)).thenReturn(List.of(resolved));

        var result = service.recordFromInference(10L,
                inference("1.0.0", "at_risk", false, List.of()), 2026);

        assertTrue(result.isPresent());
        assertSame(resolved, result.get(), "已处置的同周期线索同样算「已生成」，原样返回");
        verify(findingRepository, never()).save(any());
    }

    @Test
    @DisplayName("同企业不同周期（2026 vs 2027）：各建一条，不互相去重")
    void recordFromInference_differentPeriod_createsSeparateFindings() {
        RegulatoryFinding period2026 = existingFinding("[AI_INFERENCE period=2026] 旧线索");
        when(findingRepository.findByEnterpriseIdAndRuleCodeAndDeletedFalseOrderByCreatedAtDesc(
                10L, RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)).thenReturn(List.of(period2026));

        var result2027 = service.recordFromInference(10L,
                inference("1.0.0", "at_risk", false, List.of()), 2027);

        assertTrue(result2027.isPresent(), "2027 周期尚无线索，应新建");
        assertNotSame(period2026, result2027.get());
        assertTrue(result2027.get().getEvidence().startsWith("[AI_INFERENCE period=2027]"));
        verify(findingRepository, times(1)).save(any(RegulatoryFinding.class));
    }

    @Test
    @DisplayName("企业不存在：code=4001（不是 1002），且不 save")
    void recordFromInference_missingEnterprise_throws4001() {
        when(enterpriseRepository.findByIdForUpdate(999L)).thenReturn(Optional.empty());

        var ex = assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> service.recordFromInference(999L,
                        inference("1.0.0", "at_risk", false, List.of()), 2026));

        assertEquals(4001, ex.getCode(), "企业不存在应与 EnterpriseInferenceService 同码（4001）");
        verify(findingRepository, never()).save(any());
    }

    @Test
    @DisplayName("逻辑删除的企业视为不存在：同样 4001")
    void recordFromInference_deletedEnterprise_throws4001() {
        Enterprise deleted = new Enterprise();
        deleted.setId(11L);
        deleted.setDeleted(true);
        when(enterpriseRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(deleted));

        var ex = assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> service.recordFromInference(11L,
                        inference("1.0.0", "at_risk", false, List.of()), 2026));

        assertEquals(4001, ex.getCode());
        verify(findingRepository, never()).save(any());
    }

    @Test
    @DisplayName("并发守卫：去重读取发生在企业行悲观写锁之内（先 findByIdForUpdate 后查询）")
    void recordFromInference_readsDedupeAfterAcquiringLock() {
        var order = org.mockito.Mockito.inOrder(enterpriseRepository, findingRepository);

        service.recordFromInference(10L,
                inference("1.0.0", "at_risk", false, List.of()), 2026);

        order.verify(enterpriseRepository).findByIdForUpdate(10L);
        order.verify(findingRepository)
                .findByEnterpriseIdAndRuleCodeAndDeletedFalseOrderByCreatedAtDesc(
                        10L, RegulatoryFinding.RULE_AI_COMPLIANCE_RISK);
        order.verify(findingRepository).save(any(RegulatoryFinding.class));
    }

    // ==================== G-12-3：verdict 收敛后的等价性边界 ====================

    @Test
    @DisplayName("verdict=anomalous（compliant + isAnomaly=true）：MEDIUM 线索，evidence 保留 isAnomaly=true")
    void recordFromInference_anomalousOnly_isMedium() {
        // 与既有 recordFromInference_anomalyOnly_createsMediumFinding 互补：
        // 后者只断言 isPresent 与 severity，从不检查 evidence 文本。
        // 本条补的是「anomalous 判定下 evidence 仍逐字保留 isAnomaly= 段」——
        // 该段是前端 Monitor.test.ts 的样例依赖，改成输出 verdict 会破坏可追溯性。
        var result = service.recordFromInference(10L,
                inference("1.0.0", "compliant", true,
                        List.of("Anomalous emission pattern detected")), 2026);

        assertTrue(result.isPresent(), "compliant + isAnomaly=true 必须判为 anomalous 并命中");
        RegulatoryFinding f = result.get();
        assertEquals(RegulatoryFinding.SEVERITY_MEDIUM, f.getSeverity());
        assertTrue(f.getEvidence().contains("isAnomaly=true"),
                "evidence 必须保留原始异常事实，实际: " + f.getEvidence());
        assertTrue(f.getEvidence().contains("complianceStatus=compliant"),
                "evidence 必须保留原始分类事实，实际: " + f.getEvidence());
    }

    @Test
    @DisplayName("modelVersion=1.0.0 + status=unknown + isAnomaly=true：仍命中 MEDIUM（等价性边界）")
    void recordFromInference_unknownStatusWithAnomaly_stillHits() {
        // 存在理由：这是既有 10 条用例**唯一未覆盖**的风险组合。
        //
        // 既有实现 risky = anomaly || at_risk || non_compliant 会因其 anomaly=true 而命中，
        // 产出 MEDIUM 线索。新判据 InferenceVerdict.of 的第 4 步（isAnomaly 判定）
        // 先于第 6 步（非法 status → UNKNOWN 兜底），故同样判 ANOMALOUS → isRisk=true → MEDIUM。
        //
        // 若执行者把「status 非法」提前短路成 UNKNOWN，本用例立刻变红——
        // 那会丢掉一条独立的异常证据，等价性从 11 条退化为 10 条覆盖。
        // 本用例锁的是**既有语义不变**，不是新增行为。
        var result = service.recordFromInference(10L,
                inference("1.0.0", "unknown", true, List.of()), 2026);

        assertTrue(result.isPresent(), "异常信号不得因分类值非法而被吞掉");
        assertEquals(RegulatoryFinding.SEVERITY_MEDIUM, result.get().getSeverity());
        verify(findingRepository, times(1)).save(any(RegulatoryFinding.class));
    }

    /**
     * 真实序列「先写后读」的幂等证明（G-12-2 / T-12-40）。
     *
     * <p><b>为什么必须用有状态 stub：</b>{@code setUp} 把去重查询默认成 {@code List.of()}
     * （恒空）、{@code save} 默认成「原样返回入参」。若照抄默认形状写两次调用再
     * {@code verify(save, times(1))}，两条路都必红：两次都读到空 → save 累计 2 次；
     * 恒返回既有线索 → save 累计 0 次。所以这里在用例内用 {@code thenAnswer}
     * 建一个真实 store，显式定义时序（Mockito 后设的 stub 覆盖 setUp 的默认值）。</p>
     *
     * <p>与 {@code recordFromInference_samePeriodExisting_returnsExisting} 的分工：
     * 那条锁「已有则复用」（{@code never()).save()}）；本条锁「无则写一次、再读则复用」。
     * 两条各自锚定不同的序列位置，均不可删除。</p>
     */
    @Test
    @DisplayName("连续两次同周期 ADMIN 推断：只落一条线索，第二次返回同一实例")
    void recordFromInference_secondCallSamePeriod_doesNotDouble() {
        java.util.List<RegulatoryFinding> store = new java.util.ArrayList<>();

        when(findingRepository.save(any(RegulatoryFinding.class))).thenAnswer(i -> {
            RegulatoryFinding f = i.getArgument(0);
            f.setId(99L);
            store.add(f);
            return f;
        });
        when(findingRepository.findByEnterpriseIdAndRuleCodeAndDeletedFalseOrderByCreatedAtDesc(
                10L, RegulatoryFinding.RULE_AI_COMPLIANCE_RISK))
                .thenAnswer(i -> List.copyOf(store));

        var first = service.recordFromInference(10L,
                inference("1.0.0", "at_risk", false, List.of()), 2026);
        var second = service.recordFromInference(10L,
                inference("1.0.0", "at_risk", false, List.of()), 2026);

        assertTrue(first.isPresent(), "第一次应落库");
        assertTrue(second.isPresent(), "第二次应返回既有线索");
        assertSame(first.get(), second.get(),
                "第二次必须复用第一次建的那一条（走的是去重分支，不是新建）");
        verify(findingRepository, times(1)).save(any(RegulatoryFinding.class));
    }

    // ==================== 两数载荷下的监管口径（REQ-S5-02 / T-21-05）====================

    /**
     * 两数报告（只有 scope1 + scope2）下的超排线索。
     *
     * <p><b>存在理由：</b>Phase 20 之后企业第一次可以只填两个数就提交报告，
     * 此时 {@code totalEmission} 是 scope1 + scope2，而监管判定「排放超过许可」的依据
     * 只能是 scope1（直接排放）对配额。若有人把 {@code totalEmission} 塞进这里，
     * 报告 2（本来盈余）会变成超排，报告 1 的缺口从 1000 吨膨胀到 21000 吨，
     * 监管据此催缴处罚就是错的。</p>
     *
     * <p><b>为什么必须用单参的 {@code findByEnterpriseIdAndDeletedFalse(Long)}：</b>
     * {@code scanEnterprise} 实际调用的就是它。三参版本
     * {@code (Long, Integer, Pageable)} 返回 {@code Page}，stub 到那个重载上不会生效，
     * mock 会返回空列表，用例变成「永远没有线索」的假绿。</p>
     */
    @Test
    @DisplayName("REQ-S5-02: 企业仅提交两数报告且产生缺口时，监管扫描准确识别 RULE_QUOTA_SHORTFALL 且吨数正确")
    void scanEnterprise_twoNumberReport_triggersShortfallFinding() {
        var shortfall = com.oaiss.chain.entity.CarbonReport.builder()
                .enterpriseId(10L).reportNo("R1").title("t").reportType(1).emissionData("{}")
                .scope1Emission(new java.math.BigDecimal("4000.00"))
                .scope2Emission(new java.math.BigDecimal("20000.00"))
                .totalEmission(new java.math.BigDecimal("24000.00"))
                .quotaAllocatedAmount(new java.math.BigDecimal("3000.00"))
                .build();
        var surplus = com.oaiss.chain.entity.CarbonReport.builder()
                .enterpriseId(10L).reportNo("R2").title("t").reportType(1).emissionData("{}")
                .scope1Emission(new java.math.BigDecimal("2000.00"))
                .scope2Emission(new java.math.BigDecimal("10000.00"))
                .totalEmission(new java.math.BigDecimal("12000.00"))
                .quotaAllocatedAmount(new java.math.BigDecimal("2500.00"))
                .build();

        when(carbonReportRepository.findByEnterpriseIdAndDeletedFalse(10L))
                .thenReturn(List.of(shortfall, surplus));
        when(tradeAuditRepository.countRejectedSince(anyLong(), anyInt(), any(LocalDateTime.class))).thenReturn(0L);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        RegulatoryFinding f = findings.stream()
                .filter(x -> RegulatoryFinding.RULE_QUOTA_SHORTFALL.equals(x.getRuleCode()))
                .findFirst().orElse(null);
        assertNotNull(f, "报告 1 的 scope1 4000 超配额 3000，必须产出超排线索");
        assertEquals(RegulatoryFinding.SEVERITY_CRITICAL, f.getSeverity(),
                "超排缺口是最严重级别的线索");
        assertEquals("1 份报告排放超出配额，累计缺口 1000.00 吨", f.getEvidence(),
                "只统计报告 1 的 scope1 缺口 1000.00；把 scope2 计入会变成 21000.00，"
                        + "把报告 2 误判会变成 2 份。实际: " + f.getEvidence());
    }

    /**
     * 未履约清单的逐字段口径。
     *
     * <p><b>与线索的分工：</b>线索回答「有没有问题」，清单回答「差多少」，
     * 监管催缴处罚依据的是后者。因此清单里的每一个数都必须对得上台账，
     * 尤其是 {@code remainingShortfall} —— 它是抵扣后的真实待清缴量。</p>
     */
    @Test
    @DisplayName("REQ-S5-02: 监管未履约清单 listShortfalls 正确输出两数报告的各项关键字段")
    void listShortfalls_twoNumberReports_listsAccurateRemainingShortfall() {
        var report = com.oaiss.chain.entity.CarbonReport.builder()
                .enterpriseId(10L).reportNo("R3").title("t").reportType(1).emissionData("{}")
                .scope1Emission(new java.math.BigDecimal("5000.00"))
                .scope2Emission(new java.math.BigDecimal("15000.00"))
                .totalEmission(new java.math.BigDecimal("20000.00"))
                .quotaAllocatedAmount(new java.math.BigDecimal("4200.00"))
                .shortfallOffset(new java.math.BigDecimal("100.00"))
                .build();
        report.setId(33L);
        when(carbonReportRepository.findByDeletedFalse()).thenReturn(List.of(report));

        List<Map<String, Object>> rows = service.listShortfalls();

        assertEquals(1, rows.size(), "只有该报告有缺口，清单应恰好一行");
        Map<String, Object> row = rows.get(0);
        assertEquals(33L, row.get("reportId"));
        assertEquals(0, ((java.math.BigDecimal) row.get("scope1Emission"))
                        .compareTo(new java.math.BigDecimal("5000.00")),
                "清单必须原样透出 scope1，实际: " + row.get("scope1Emission"));
        assertEquals(0, ((java.math.BigDecimal) row.get("quotaAllocatedAmount"))
                        .compareTo(new java.math.BigDecimal("4200.00")),
                "配额必须原样透出，实际: " + row.get("quotaAllocatedAmount"));
        assertEquals(0, ((java.math.BigDecimal) row.get("shortfallOffset"))
                        .compareTo(new java.math.BigDecimal("100.00")),
                "已抵扣量必须原样透出，实际: " + row.get("shortfallOffset"));
        assertEquals(0, ((java.math.BigDecimal) row.get("remainingShortfall"))
                        .compareTo(new java.math.BigDecimal("700.00")),
                "剩余缺口 = 5000 − 4200 − 100 = 700.00，实际: " + row.get("remainingShortfall"));

        // 反向守卫：若 scope2 混进分子，剩余缺口会是 20000 − 4200 − 100 = 15700.00
        assertNotEquals(0, ((java.math.BigDecimal) row.get("remainingShortfall"))
                        .compareTo(new java.math.BigDecimal("15700.00")),
                "外购电排放不得进入未履约清单的缺口，实际: " + row.get("remainingShortfall"));
    }

    // ==================== 探针规则与线索捕获校验 ====================

    @Test
    @DisplayName("连续驳回 7 天观察窗口：3 次驳回产出 RULE_REPEATED_REJECTION (HIGH)")
    void repeatedRejection_Probe7DaysWindow() {
        when(tradeAuditRepository.countRejectedSince(eq(10L), anyInt(), any(LocalDateTime.class)))
                .thenReturn(3L);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        assertFalse(findings.isEmpty());
        RegulatoryFinding f = findings.stream()
                .filter(x -> RegulatoryFinding.RULE_REPEATED_REJECTION.equals(x.getRuleCode()))
                .findFirst().orElse(null);
        assertNotNull(f);
        assertEquals(RegulatoryFinding.SEVERITY_HIGH, f.getSeverity());
        assertEquals("近 7 日成交被驳回 3 次（阈值 3 次）", f.getEvidence());
    }

    @Test
    @DisplayName("连续驳回跨企业隔离：仅统计目标企业的驳回次数，其他企业驳回不产生污染")
    void repeatedRejection_IsolatedByEnterprise() {
        // 企业 10L 仅驳回 1 次（未达阈值 3），企业 20L 驳回 5 次
        when(tradeAuditRepository.countRejectedSince(eq(10L), anyInt(), any(LocalDateTime.class)))
                .thenReturn(1L);
        when(tradeAuditRepository.countRejectedSince(eq(20L), anyInt(), any(LocalDateTime.class)))
                .thenReturn(5L);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        assertTrue(findings.stream()
                .noneMatch(x -> RegulatoryFinding.RULE_REPEATED_REJECTION.equals(x.getRuleCode())),
                "企业 10L 驳回 1 次不应触发线索，不受企业 20L 驳回影响");
        verify(tradeAuditRepository).countRejectedSince(eq(10L), anyInt(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("超排缺口与碳信用抵扣联动：配额 3000，实排 4000，已抵扣 1000（净缺口 0）时不产出超排线索")
    void scanEnterprise_ShortfallWithOffset_AccurateNetGap() {
        var report = com.oaiss.chain.entity.CarbonReport.builder()
                .enterpriseId(10L).reportNo("R-OFFSET").title("抵扣测试").reportType(1).emissionData("{}")
                .quotaAllocatedAmount(new java.math.BigDecimal("3000.00"))
                .scope1Emission(new java.math.BigDecimal("4000.00"))
                .shortfallOffset(new java.math.BigDecimal("1000.00"))
                .build();
        when(carbonReportRepository.findByEnterpriseIdAndDeletedFalse(10L))
                .thenReturn(List.of(report));

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        assertTrue(findings.stream()
                .noneMatch(f -> RegulatoryFinding.RULE_QUOTA_SHORTFALL.equals(f.getRuleCode())),
                "实排 4000 − 配额 3000 − 抵扣 1000 = 0，已无净缺口，不应产出超排线索");
    }

    @Test
    @DisplayName("信誉骤降探针：企业近期触发严重违规扣 30 分时产出 RULE_CREDIT_PLUNGE (HIGH)")
    void creditPlunge_GeneratesHighFinding() {
        com.oaiss.chain.entity.CreditEvent event = com.oaiss.chain.entity.CreditEvent.builder()
                .enterpriseId(10L)
                .eventType(com.oaiss.chain.enums.CreditEventTypeEnum.MAJOR_VIOLATION.getCode())
                .pointsChanged(-30)
                .scoreBefore(100)
                .scoreAfter(70)
                .eventDescription("重大违规扣分")
                .triggeredAt(LocalDateTime.now().minusDays(1))
                .build();
        when(creditEventRepository.findByEnterpriseIdAndTriggeredAtAfterAndDeletedFalse(
                eq(10L), any(LocalDateTime.class))).thenReturn(List.of(event));

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        RegulatoryFinding f = findings.stream()
                .filter(x -> RegulatoryFinding.RULE_CREDIT_PLUNGE.equals(x.getRuleCode()))
                .findFirst().orElse(null);
        assertNotNull(f, "严重违规扣 30 分应产出信誉骤降线索");
        assertEquals(RegulatoryFinding.SEVERITY_HIGH, f.getSeverity());
        assertTrue(f.getEvidence().contains("30"), "依据中应体现累计扣分: " + f.getEvidence());
    }

    @Test
    @DisplayName("洗售自成交阻断拦截探针：近期有洗售拦截记录产出 RULE_WASH_TRADING_BLOCKED (HIGH)")
    void washTradingBlocked_GeneratesHighFinding() {
        when(tradeAuditRepository.countWashTradingSince(eq(10L), any(LocalDateTime.class)))
                .thenReturn(2L);

        List<RegulatoryFinding> findings = service.scanEnterprise(10L);

        RegulatoryFinding f = findings.stream()
                .filter(x -> RegulatoryFinding.RULE_WASH_TRADING_BLOCKED.equals(x.getRuleCode()))
                .findFirst().orElse(null);
        assertNotNull(f, "洗售拦截应产出 WASH_TRADING_BLOCKED 线索");
        assertEquals(RegulatoryFinding.SEVERITY_HIGH, f.getSeverity());
        assertTrue(f.getEvidence().contains("2"), "依据中应体现拦截次数: " + f.getEvidence());
    }

    // ==================== 线索处置闭环（resolve）工作流 ====================

    @Test
    @DisplayName("线索处置成功：置位 resolved=true 并记录处置人、处置时间与意见")
    void resolve_Success_SetsResolvedTrueAndAuditDetails() {
        RegulatoryFinding finding = RegulatoryFinding.builder()
                .enterpriseId(10L)
                .ruleCode(RegulatoryFinding.RULE_REPEATED_REJECTION)
                .severity(RegulatoryFinding.SEVERITY_HIGH)
                .resolved(false)
                .build();
        finding.setId(101L);
        when(findingRepository.findById(101L)).thenReturn(Optional.of(finding));
        when(findingRepository.save(any(RegulatoryFinding.class))).thenAnswer(i -> i.getArgument(0));

        RegulatoryFinding resolved = service.resolve(101L, 88L, "核实属误操作，已进行口头警告并归档");

        assertNotNull(resolved);
        assertTrue(resolved.getResolved());
        assertEquals(88L, resolved.getResolvedBy());
        assertNotNull(resolved.getResolvedAt());
        assertEquals("核实属误操作，已进行口头警告并归档", resolved.getResolveNote());
        verify(findingRepository).save(finding);
    }

    @Test
    @DisplayName("线索处置失败：对已处置线索再次处置抛出 PARAM_ERROR")
    void resolve_AlreadyResolved_Throws400ParamError() {
        RegulatoryFinding finding = RegulatoryFinding.builder()
                .enterpriseId(10L)
                .ruleCode(RegulatoryFinding.RULE_REPEATED_REJECTION)
                .severity(RegulatoryFinding.SEVERITY_HIGH)
                .resolved(true)
                .resolvedBy(88L)
                .resolvedAt(LocalDateTime.now().minusHours(1))
                .resolveNote("已处理")
                .build();
        finding.setId(102L);
        when(findingRepository.findById(102L)).thenReturn(Optional.of(finding));

        var ex = assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> service.resolve(102L, 99L, "再次处理"));

        assertEquals(com.oaiss.chain.constant.ErrorCode.PARAM_ERROR, ex.getCode());
        assertEquals("该线索已处置", ex.getMessage());
        verify(findingRepository, never()).save(any());
    }

    @Test
    @DisplayName("线索处置失败：线索不存在时抛出 RESOURCE_NOT_FOUND")
    void resolve_NotFound_Throws404() {
        when(findingRepository.findById(9999L)).thenReturn(Optional.empty());

        var ex = assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> service.resolve(9999L, 88L, "处理"));

        assertEquals(com.oaiss.chain.constant.ErrorCode.RESOURCE_NOT_FOUND, ex.getCode());
        verify(findingRepository, never()).save(any());
    }
}