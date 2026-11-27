package com.oaiss.chain.service;

import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.RegulatoryFinding;
import com.oaiss.chain.repository.CreditEventRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.RegulatoryFindingRepository;
import com.oaiss.chain.repository.TradeAuditRepository;
import com.oaiss.chain.util.InferenceVerdict;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 监管线索聚合服务。
 *
 * <p>把分散在审核驳回、额度字段、信誉事件里的异常信号，汇成监管可处置的清单。
 * 这是「监管只读」真正有价值的地方——不是多一个查询页面，而是系统替监管做筛选。
 *
 * <p>三条设计约束：
 * <ul>
 *   <li><b>幂等</b>：同企业同规则若已有未处置线索则不再产出。否则定时扫描会让
 *       清单被自身重复项淹没，监管实际无法使用</li>
 *   <li><b>只产出不处置</b>：线索不改变任何业务状态，处置走独立监督意见</li>
 *   <li><b>可解释</b>：每条线索带实际数值（如"近 30 日被驳回 5 次"），
 *       监管要能回答"凭什么"</li>
 * </ul>
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RegulatoryFindingService {

    /** 连续驳回阈值（窗口内次数） */
    static final int REJECTION_THRESHOLD = 3;
    /** 连续驳回观察窗口天数 */
    static final int REJECTION_WINDOW_DAYS = 7;

    /**
     * AI 推断线索的 evidence 前缀（含观察周期）。
     *
     * <p>这是**去重键的一部分**：格式一旦漂移，同周期的重复生成就会静默落库。
     * 完整形态为 {@code [AI_INFERENCE period=YYYY] ...}，企业表不新增列。</p>
     */
    static final String AI_INFERENCE_EVIDENCE_PREFIX = "[AI_INFERENCE period=";

    private final RegulatoryFindingRepository findingRepository;
    private final TradeAuditRepository tradeAuditRepository;
    private final CreditEventRepository creditEventRepository;
    private final EnterpriseRepository enterpriseRepository;
    /** 缺口判定改为按报告：配额 = 产量×基准值 只在报告上，不在企业余额上 */
    private final com.oaiss.chain.repository.CarbonReportRepository carbonReportRepository;

    /**
     * 扫描单个企业，产出（通过幂等判据后）新的线索。
     *
     * @return 本次新产出的线索（已有未处置同类线索的不计入）
     */
    @Transactional
    public List<RegulatoryFinding> scanEnterprise(Long enterpriseId) {
        // 存在性校验 + 行级悲观写锁防并发扫描冲突
        enterpriseRepository.findByIdForUpdate(enterpriseId)
                .or(() -> enterpriseRepository.findById(enterpriseId))
                .filter(e -> !Boolean.TRUE.equals(e.getDeleted()))
                .orElseThrow(() -> new com.oaiss.chain.exception.BusinessException(
                        com.oaiss.chain.constant.ErrorCode.RESOURCE_NOT_FOUND,
                        "企业不存在: " + enterpriseId));

        List<RegulatoryFinding> produced = new ArrayList<>();

        // 规则 1：连续成交驳回（7天滑动窗口内驳回达到阈值，精准按目标企业过滤）
        long rejected = tradeAuditRepository.countRejectedSince(
                enterpriseId,
                com.oaiss.chain.entity.TradeAudit.AUDIT_REJECTED,
                LocalDateTime.now().minusDays(REJECTION_WINDOW_DAYS));
        if (rejected >= REJECTION_THRESHOLD) {
            addIfAbsent(produced, enterpriseId, RegulatoryFinding.RULE_REPEATED_REJECTION,
                    RegulatoryFinding.SEVERITY_HIGH,
                    String.format("近 %d 日成交被驳回 %d 次（阈值 %d 次）",
                            REJECTION_WINDOW_DAYS, rejected, REJECTION_THRESHOLD));
        }

        // 规则 2：超排缺口（配额 < 实排，且抵扣 shortfallOffset 后仍有净缺口）
        //
        // 2026-11-03 变更：原判据是「carbon_used > carbon_quota」（企业余额口径）。
        // 配额退出资产层后 carbon_quota 不再增长，该判据恒为假——规则静默失效。
        //
        // 改为按**报告**判：配额 = 产量 × 基准值，记在 quotaAllocatedAmount；
        // 缺口 = scope1Emission − quotaAllocatedAmount − shortfallOffset > 0。
        // 这是唯一仍能真实反映「排放超过许可」的地方。
        List<com.oaiss.chain.entity.CarbonReport> reports =
                carbonReportRepository.findByEnterpriseIdAndDeletedFalse(enterpriseId);
        BigDecimal totalGap = BigDecimal.ZERO;
        int shortfallReports = 0;
        for (com.oaiss.chain.entity.CarbonReport r : reports) {
            BigDecimal allocated = r.getQuotaAllocatedAmount();
            if (allocated == null) {
                continue; // 未结算的报告没有配额基准，判不了
            }
            BigDecimal gap = nz(r.getScope1Emission())
                    .subtract(allocated)
                    .subtract(nz(r.getShortfallOffset()));
            if (gap.compareTo(BigDecimal.ZERO) > 0) {
                totalGap = totalGap.add(gap);
                shortfallReports++;
            }
        }
        if (shortfallReports > 0) {
            addIfAbsent(produced, enterpriseId, RegulatoryFinding.RULE_QUOTA_SHORTFALL,
                    RegulatoryFinding.SEVERITY_CRITICAL,
                    String.format("%d 份报告排放超出配额，累计缺口 %s 吨",
                            shortfallReports, totalGap.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()));
        }

        // 规则 3：信誉分骤降（7日内触发严重违规扣30分或区间累计扣分 >= 30分）
        LocalDateTime plungeSince = LocalDateTime.now().minusDays(7);
        List<com.oaiss.chain.entity.CreditEvent> recentEvents =
                creditEventRepository.findByEnterpriseIdAndTriggeredAtAfterAndDeletedFalse(enterpriseId, plungeSince);
        if (recentEvents != null && !recentEvents.isEmpty()) {
            boolean hasMajor = recentEvents.stream().anyMatch(e ->
                    Integer.valueOf(com.oaiss.chain.enums.CreditEventTypeEnum.MAJOR_VIOLATION.getCode()).equals(e.getEventType())
                            || (e.getPointsChanged() != null && e.getPointsChanged() <= -30));
            int totalDeduct = recentEvents.stream()
                    .filter(e -> e.getPointsChanged() != null && e.getPointsChanged() < 0)
                    .mapToInt(e -> Math.abs(e.getPointsChanged()))
                    .sum();
            if (hasMajor || totalDeduct >= 30) {
                addIfAbsent(produced, enterpriseId, RegulatoryFinding.RULE_CREDIT_PLUNGE,
                        RegulatoryFinding.SEVERITY_HIGH,
                        String.format("近 7 日信誉分骤降（累计扣分 %d 分）", totalDeduct));
            }
        }

        // 规则 4：洗售自成交阻断拦截
        LocalDateTime washSince = LocalDateTime.now().minusDays(7);
        long washCount = tradeAuditRepository.countWashTradingSince(enterpriseId, washSince);
        if (washCount > 0) {
            addIfAbsent(produced, enterpriseId, RegulatoryFinding.RULE_WASH_TRADING_BLOCKED,
                    RegulatoryFinding.SEVERITY_HIGH,
                    String.format("近 7 日检测到自成交/洗售交易阻断 %d 次", washCount));
        }

        for (RegulatoryFinding f : produced) {
            log.info("监管线索产出: enterprise={}, rule={}, severity={}",
                    enterpriseId, f.getRuleCode(), f.getSeverity());
        }
        return produced;
    }

    /**
     * 全量扫描（定时任务入口）。
     *
     * <p>单个企业失败不阻断其他企业——一个数据异常的企业不应该让整轮核查停摆，
     * 失败会在日志里留痕并在下一轮重试。
     *
     * @return 企业ID → 本轮新产出的线索
     */
    @Transactional
    public Map<Long, List<RegulatoryFinding>> scanAll() {
        Map<Long, List<RegulatoryFinding>> result = new LinkedHashMap<>();
        List<Enterprise> enterprises = enterpriseRepository.findAll();
        for (Enterprise e : enterprises) {
            try {
                List<RegulatoryFinding> findings = scanEnterprise(e.getId());
                if (!findings.isEmpty()) {
                    result.put(e.getId(), findings);
                }
            } catch (Exception ex) {
                log.warn("监管线索扫描失败，跳过该企业: enterpriseId={}, error={}",
                        e.getId(), ex.getMessage());
            }
        }
        log.info("监管线索全量扫描完成: 企业 {} 家，产出线索 {} 家",
                enterprises.size(), result.size());
        return result;
    }

    /**
     * 分页查询未处置线索（监管工作台主视图）。
     */
    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<RegulatoryFinding> listUnresolved(
            Integer page, Integer size) {
        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = size == null || size < 1 ? 20 : Math.min(size, 200);
        org.springframework.data.domain.Pageable pageable =
                org.springframework.data.domain.PageRequest.of(safePage - 1, safeSize);
        return findingRepository.findByResolvedFalseAndDeletedFalseOrderByCreatedAtDesc(pageable);
    }

    /**
     * 处置线索（标记已处置）。线索本身不改变业务状态，这里只记录监管的处理动作。
     */
    @Transactional
    public RegulatoryFinding resolve(Long findingId, Long regulatorId, String note) {
        RegulatoryFinding finding = findingRepository.findById(findingId)
                .orElseThrow(() -> new com.oaiss.chain.exception.BusinessException(
                        com.oaiss.chain.constant.ErrorCode.RESOURCE_NOT_FOUND,
                        "线索不存在: " + findingId));
        if (Boolean.TRUE.equals(finding.getResolved())) {
            throw new com.oaiss.chain.exception.BusinessException(
                    com.oaiss.chain.constant.ErrorCode.PARAM_ERROR, "该线索已处置");
        }
        finding.setResolved(true);
        finding.setResolvedBy(regulatorId);
        finding.setResolvedAt(LocalDateTime.now());
        finding.setResolveNote(note);
        return findingRepository.save(finding);
    }

    /**
     * 由企业境况推断结果生成监管线索（REQ-R3-06）。
     *
     * <p><b>错误码分层（T-12-25）：</b>企业存在性与 4001 只在本方法判定一次。
     * {@code EnterpriseInferenceService#inferEnterprise} 已确立 4001 为「企业不存在」，
     * 同批推断入口对外必须报同一码，否则前端按码分流时会分裂。
     * 控制器**不重复判定、也不捕获改写**本方法抛出的异常。</p>
     *
     * <p><b>并发守卫（T-12-24）：</b>先对企业行加悲观写锁
     * （{@link EnterpriseRepository#findByIdForUpdate}），锁持有到事务提交，
     * 因此「读去重表 → 判定 → 落库」整体原子。ADMIN 手动触发天然可能双击或双标签并发；
     * {@code synchronized} 只在单 JVM 内有效，故不使用。</p>
     *
     * <p><b>去重语义（T-12-11）：</b>同企业 + 同规则 + 同观察周期返回既有记录，
     * <b>含已处置记录</b>。既有 {@code existsByEnterpriseIdAndRuleCodeAndResolvedFalse}
     * 不含周期且已处置后不再拦截，会漏掉「同周期重复生成」，故不采用。</p>
     *
     * <p><b>降级排除（T-12-10）：</b>modelVersion 属于 fallback / unknown / N/A / 空
     * 时一律返回空——把熔断响应当成风险或合规都会误导监管。</p>
     *
     * <p><b>唯一判据（G-12-3）：</b>降级、是否风险、严重级三段全部来自
     * {@link InferenceVerdict}，本方法不再自行推导。口径表：降级 → {@code unknown}
     * （不产出）；{@code non_compliant} → CRITICAL；{@code at_risk} → HIGH；
     * {@code anomalous}（分类合规或不可用但异常检测报警）→ MEDIUM；{@code compliant} → 不产出。
     * 优先级 {@code unknown > non_compliant > at_risk > anomalous > compliant}，
     * 降级压过一切，否则熔断时会把所有企业判成风险。</p>
     *
     * <p><b>两个调用方（G-12-2）：</b>本方法被 {@code RegulatoryFindingController}
     * （POST {@code /regulatory/findings/from-inference}，显式生成）与
     * {@code EnterpriseInferenceController}（ADMIN 调用推断端点时的自动落库）共用。
     * <b>调用方不得把 empty 变成 4xx</b>：empty 的语义是「本次推断未命中风险或已降级」，
     * 对推断端点而言这是正常结果，仍需 200 返回推断内容；只有 POST 显式生成路径
     * 才把 empty 视为「请求的生成动作不成立」（1001）。</p>
     *
     * @param enterpriseId {@code Enterprise} 表主键
     * @param inference    服务端刚取得的真实推断结果（绝不来自客户端）
     * @param periodYear   观察周期（当前合规年度）
     * @return 命中的线索；降级或未命中风险时为空
     */
    @Transactional
    public java.util.Optional<RegulatoryFinding> recordFromInference(
            Long enterpriseId,
            com.oaiss.chain.dto.EnterpriseInferenceResponse inference,
            int periodYear) {

        // 1) 存在性校验 + 并发守卫：悲观写锁持有到事务提交（见方法注释）
        enterpriseRepository.findByIdForUpdate(enterpriseId)
                .filter(e -> !Boolean.TRUE.equals(e.getDeleted()))
                .orElseThrow(() -> new com.oaiss.chain.exception.BusinessException(
                        4001, "企业不存在: " + enterpriseId));

        // 2) 唯一结论：降级、风险、严重级同源（G-12-3 / T-12-37）
        if (inference == null) {
            return java.util.Optional.empty();
        }
        String verdict = InferenceVerdict.of(inference);
        if (InferenceVerdict.UNKNOWN.equals(verdict)) {
            log.info("境况推断无有效结论（降级或无信号），不生成监管线索: enterprise={}, modelVersion={}",
                    enterpriseId, inference.getModelVersion());
            return java.util.Optional.empty();
        }

        // 3) 风险判定
        if (!InferenceVerdict.isRisk(verdict)) {
            return java.util.Optional.empty();
        }

        // 4) 严重级：后端裁决，前端不参与；isRisk 为真时必然非 null
        String severity = InferenceVerdict.severity(verdict);

        // 5) 周期去重：此读在持有企业行写锁之内，与 save 同属一个原子块
        String marker = AI_INFERENCE_EVIDENCE_PREFIX + periodYear + "]";
        for (RegulatoryFinding existing : findingRepository
                .findByEnterpriseIdAndRuleCodeAndDeletedFalseOrderByCreatedAtDesc(
                        enterpriseId, RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)) {
            String evidence = existing.getEvidence();
            if (evidence != null && evidence.startsWith(marker)) {
                log.info("同周期线索已存在，返回既有记录: enterprise={}, period={}, findingId={}",
                        enterpriseId, periodYear, existing.getId());
                return java.util.Optional.of(existing);
            }
        }

        // 6) evidence：可解释优先，带实际数值，且前缀可被程序解析。
        //    刻意保留**原始字段**（而非 verdict）：evidence 是去重键的一部分，
        //    且前端与既有断言依赖 complianceStatus= / isAnomaly= 两段文本。
        String modelVersion = inference.getModelVersion() == null
                ? "" : inference.getModelVersion().trim();
        String status = inference.getComplianceStatus() == null
                ? "" : inference.getComplianceStatus().trim().toLowerCase(java.util.Locale.ROOT);
        boolean anomaly = Boolean.TRUE.equals(inference.getIsAnomaly());
        List<String> riskFactors = inference.getRiskFactors() == null
                ? List.of() : inference.getRiskFactors();
        String evidence = marker
                + " complianceStatus=" + status
                + ", isAnomaly=" + anomaly
                + ", modelVersion=" + modelVersion
                + ", riskFactors=" + String.join(" / ", riskFactors)
                + "; 生成人=ADMIN 手动触发";

        RegulatoryFinding saved = findingRepository.save(RegulatoryFinding.builder()
                .enterpriseId(enterpriseId)
                .ruleCode(RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)
                .severity(severity)
                .evidence(evidence)
                .resolved(false)
                .build());
        log.info("由境况推断生成监管线索: enterprise={}, period={}, severity={}",
                enterpriseId, periodYear, severity);
        return java.util.Optional.of(saved);
    }

    // ==================== 内部方法 ====================

    private void addIfAbsent(List<RegulatoryFinding> produced, Long enterpriseId,
                             String ruleCode, String severity, String evidence) {
        // 幂等：已有未处置同类线索则不再产出，否则定时扫描会让清单被重复项淹没
        if (findingRepository.existsByEnterpriseIdAndRuleCodeAndResolvedFalse(enterpriseId, ruleCode)) {
            return;
        }
        RegulatoryFinding finding = RegulatoryFinding.builder()
                .enterpriseId(enterpriseId)
                .ruleCode(ruleCode)
                .severity(severity)
                .evidence(evidence)
                .resolved(false)
                .build();
        produced.add(findingRepository.save(finding));
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 未履约清单：实排超出配额、且碳信用抵扣后仍有缺口的报告。
     *
     * <p>与线索列表的分工：线索回答「有没有问题」，清单回答「差多少」。
     * 监管催缴与处罚依据的是后者。
     *
     * <p>缺口 = {@code scope1Emission − quotaAllocatedAmount − shortfallOffset}。
     * 未结算（配额为空）的报告不参与——它们还没有可比基准。
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listShortfalls() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (com.oaiss.chain.entity.CarbonReport r : carbonReportRepository.findByDeletedFalse()) {
            BigDecimal allocated = r.getQuotaAllocatedAmount();
            if (allocated == null) {
                continue;
            }
            BigDecimal gap = nz(r.getScope1Emission())
                    .subtract(allocated)
                    .subtract(nz(r.getShortfallOffset()));
            if (gap.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("reportId", r.getId());
            row.put("reportNo", r.getReportNo());
            row.put("enterpriseId", r.getEnterpriseId());
            row.put("periodYear", r.getPeriodYear());
            row.put("periodQuarter", r.getPeriodQuarter());
            row.put("quotaAllocatedAmount", allocated);
            row.put("scope1Emission", nz(r.getScope1Emission()));
            row.put("shortfallOffset", nz(r.getShortfallOffset()));
            row.put("remainingShortfall", gap.setScale(2, java.math.RoundingMode.HALF_UP));
            result.add(row);
        }
        if (log.isInfoEnabled()) {
            log.info("未履约清单查询完成: {} 份报告仍有缺口", result.size());
        }
        return result;
    }
}