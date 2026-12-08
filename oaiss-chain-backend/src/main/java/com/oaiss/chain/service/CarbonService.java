package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportSnapshot;
import com.oaiss.chain.dto.BatchCertifyRequest;
import com.oaiss.chain.dto.BatchCertifyResponse;
import com.oaiss.chain.dto.CarbonReportRequest;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.dto.ChainReportVersionDto;
import com.oaiss.chain.dto.DataSourceDeclarationDto;
import com.oaiss.chain.dto.MyTodoCountResponse;
import com.oaiss.chain.dto.PriorEmissionDto;
import com.oaiss.chain.dto.ReviewRequest;
import com.oaiss.chain.dto.PriorPeriodParamsResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.ReportChainRecord;
import com.oaiss.chain.entity.ReportReviewHistory;
import com.oaiss.chain.excel.MagnitudeValidator;
import com.oaiss.chain.excel.TemplateType;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.enums.AllocationStateEnum;
import com.oaiss.chain.enums.CreditEventTypeEnum;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BlockchainException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.ReportReviewHistoryRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.util.CommonUtils;
import com.oaiss.chain.util.EmissionDataValidator;
import com.oaiss.chain.util.EmissionIntensitySanity;
import com.oaiss.chain.util.MessageUtils;
import com.oaiss.chain.util.SignaturePayloads;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Slf4j
@Service
@RequiredArgsConstructor
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例协作者与 ObjectMapper，Lombok 持有引用是框架约定。")
public class CarbonService {

    private static final String ENTERPRISE_NOT_FOUND = "Enterprise info not found";
    private static final String NO_PERMISSION = "No permission to operate this report";
    private static final String REVIEW_STATUS_INVALID = "Report status does not allow review";
    private static final String REVIEW_DECISION_INVALID = "Invalid reviewer decision";

    /**
     * 空白审核意见的拒绝文案（D-22-09 / T-22-06）。
     *
     * <p>直接给用户看（前端优先透出 {@code response.data.message}），所以必须说清
     * 「改什么」，不能停留在「参数错误」。通过/驳回共用这一句，措辞覆盖两种决定。</p>
     */
    private static final String REVIEW_COMMENT_REQUIRED = "审核意见不能为空：通过或驳回都必须写明依据";
    private static final String CERTIFY_STATUS_INVALID = "Only approved reports can be certified";
    private static final String CERTIFY_DECISION_INVALID = "Invalid certification decision";
    private static final String CERTIFICATION_COMMENT_PREFIX = "Certification Comment: ";

    /** 从核算周期里提取四位年份；范围限定 2000–2100，越界视为录入错误 */
    private static final java.util.regex.Pattern YEAR_PATTERN =
            java.util.regex.Pattern.compile("(?<!\\d)(20\\d{2}|19\\d{2})(?!\\d)");

    /**
     * 从核算周期里提取季度（{@code YYYY-Qn} 的 n）。
     *
     * <p>只认规范写法：{@code 2026-Q3}。年度报告（{@code 2026}）不命中，
     * 调用方据此按「不限定季度」处理——与 {@code getPriorPeriodParams} 的
     * {@code effectiveQuarter = null} 口径一致。</p>
     */
    private static final java.util.regex.Pattern QUARTER_PATTERN =
            java.util.regex.Pattern.compile("^\\d{4}\\s*-\\s*Q([1-4])$", java.util.regex.Pattern.CASE_INSENSITIVE);

    private final CarbonReportRepository carbonReportRepository;
    private final EnterpriseRepository enterpriseRepository;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;
    private final CreditScoreService creditScoreService;
    private final EmissionRatingService emissionRatingService;
    private final BlockchainServicePort blockchainService;
    private final DigitalSignatureService digitalSignatureService;
    /** 证书门禁：企业无有效准入证书不得提交/认证，审核员无有效资格证不得审核 */
    private final CertificateGateService certificateGateService;
    private final QuotaAllocationService quotaAllocationService;
    private final com.oaiss.chain.repository.IndustryBenchmarkRepository industryBenchmarkRepository;
    /** 量级校验的换算入口（与模板导入路径共用 {@code MagnitudeValidator}）。 */
    private final UnitConversionService unitConversionService;
    /** 2026-11-03 起，审核通过的资产产出改为碳币（不再是配额） */
    private final CarbonCoinService carbonCoinService;
    /**
     * 链上存证记录（{@code report_chain_record}）的唯一生产写入口。
     *
     * <p>放在构造参数**末尾**是刻意的：既有测试的 {@code new CarbonService(...)} 都会
     * 编译失败一次，逼着每一处构造同步——比运行时 NPE 更早暴露。
     */
    private final ReportChainRecordRepository reportChainRecordRepository;

    /**
     * 审核事件表（{@code report_review_history}）的唯一生产写入口。
     *
     * <p>与 {@link #reportChainRecordRepository} 同理，放在构造参数**末尾**：
     * 既有测试的 {@code new CarbonService(...)} 会全部编译失败一次，逼着逐处同步。
     * 这是 Phase 22 的第二个"末尾参数"，不是漏改的信号。</p>
     */
    private final ReportReviewHistoryRepository reportReviewHistoryRepository;

    /**
     * 配额发放总开关。
     *
     * <p><b>默认关闭</b>：存量报告没有产量/机组类型/核算年度字段（本轮才加），
     * 若强开会让所有历史报告审核一律失败。上线时先回填数据，再把开关打开。
     *
     * <p>关闭时不校验也不发放，审核流程与改造前完全一致——保证改造可灰度、
     * 可回退，不会因为新功能让整个审核停摆。
     */
    @org.springframework.beans.factory.annotation.Value(
            "${app.quota.allocation.enabled:false}")
    private boolean quotaAllocationEnabled;

    @Transactional
    public CarbonReportResponse createReport(JwtUserDetails currentUser, CarbonReportRequest request) {
        Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> CarbonException.submitFailed(ENTERPRISE_NOT_FOUND));

        // 量级校验放在解析总量之前：越量级的值不该先参与一次求和再被拒。
        assertMagnitudeInRange(request.getEmissionData());

        BigDecimal[] totals = parseEmissionTotals(request.getEmissionData());
        BigDecimal scope1 = totals[0];
        BigDecimal scope2 = totals[1];
        BigDecimal scope3 = totals[2];
        BigDecimal totalEmission = totals[3];

        // 位置约束（D-19-03）三条一起看才成立：
        //   1. 必须在 parseEmissionTotals 之后——判据是解析出来的数值，不是原始字符串；
        //   2. 必须在 carbonReportRepository.save 之前——不允许 0 排放报告先落库；
        //   3. 不得挪到 assertMagnitudeInRange 之前——那里只有原始 JSON 文本，没有 scope1。
        //
        // 为什么这里是必经拦截点而不是只拦 submit：REQ-S1-02 的判据就是
        // 「绕过界面直连 POST /carbon/reports」，而本方法正是那个接口。
        // 只拦提交会让「建草稿 → 审核通过（reviewReport 不经过 submit）」
        // 的路径把 0 排放喂给 QuotaAllocationService.judge()，按全额盈余铸币。
        assertScope1Positive(scope1);

        CarbonReport report = CarbonReport.builder()
                .reportNo(CommonUtils.generateReportId())
                .enterpriseId(enterprise.getId())
                .submitterId(currentUser.getUserId())
                .accountingPeriod(request.getAccountingPeriod())
                .title(CommonUtils.sanitizeHtml(CommonUtils.sanitizeInput(request.getTitle())))
                .reportType(request.getReportType())
                .emissionData(request.getEmissionData())
                .totalEmission(totalEmission)
                .scope1Emission(scope1)
                .scope2Emission(scope2)
                .scope3Emission(scope3)
                .calculationMethod(request.getCalculationMethod())
                .status(ReportStatusEnum.DRAFT.getCode())
                .signatureData(request.getSignatureData())
                .attachments(request.getAttachments())
                .build();

        // 配额发放依据：不落这五项，审核通过时配额算不出来（validatePrerequisites 必抛）。
        // 这些值不参与 DRAFT 阶段的任何计算，只是随报告一起进审核。
        applyQuotaBasis(report, request);

        assertPeriodNotDuplicated(enterprise.getId(), report);

        report = carbonReportRepository.save(report);
        log.info("Carbon report created: {} by user {}", report.getReportNo(), currentUser.getUsername());
        return toResponse(report);
    }

    /**
     * 同企业同核算周期只允许一份报告。
     *
     * <p>唯一键 {@code uk_report_period} 是最终防线，但它抛的是
     * {@code DataIntegrityViolationException}，前端只会看到「系统异常」——
     * 用户不知道是自己填重复了，还是会去找运维。所以在这里先查一次，给出
     * 「2026-Q1 已有报告」这种能直接照着改的提示。
     *
     * <p>为什么不担心并发：两个请求同时通过这里的检查时，仍然由唯一键兜底，
     * 结果是一方成功、另一方 500。这个窗口极窄（毫秒级），且最坏结果只是
     * 提示退化成系统异常，不会产生重复数据——比不加约束安全得多。
     *
     * <p>周期字段为空（历史报告、年度汇总未选季度）时跳过检查：唯一键对 NULL
     * 不做约束，这里也不该拦。
     */
    private void assertPeriodNotDuplicated(Long enterpriseId, CarbonReport report) {
        Integer year = report.getPeriodYear();
        if (year == null) {
            return;
        }
        Integer quarter = report.getPeriodQuarter();
        carbonReportRepository
                .findByEnterpriseIdAndPeriodYearAndPeriodQuarterAndDeletedFalse(enterpriseId, year, quarter)
                .ifPresent(existing -> {
                    throw CarbonException.submitFailed(String.format(
                            "该企业 %s 已存在一份碳报告（编号 %s，状态 %s），同一核算周期不能重复填报。"
                                    + "如需修改请编辑原报告，或改用其他核算周期。",
                            describePeriod(year, quarter), existing.getReportNo(),
                            ReportStatusEnum.fromCode(existing.getStatus()).getDescription()));
                });
    }

    /** 周期的人类可读形式：2026-Q1 / 2026 */
    private static String describePeriod(Integer year, Integer quarter) {
        return quarter == null ? String.valueOf(year) : year + "-Q" + quarter;
    }

    /**
     * 修改报告时的周期查重：命中他人记录才拒绝，命中自己则放行。
     *
     * <p>不能复用 {@link #assertPeriodNotDuplicated}——那份实现的语义是「本周期已有任何记录就拒绝」，
     * 用在修改路径会把「只改标题」误判成重复填报。
     */
    private void assertPeriodNotDuplicatedExcluding(CarbonReport report, Long selfId) {
        Integer year = report.getPeriodYear();
        if (year == null) {
            return;
        }
        carbonReportRepository
                .findByEnterpriseIdAndPeriodYearAndPeriodQuarterAndDeletedFalse(
                        report.getEnterpriseId(), year, report.getPeriodQuarter())
                .filter(existing -> !existing.getId().equals(selfId))
                .ifPresent(existing -> {
                    throw CarbonException.submitFailed(String.format(
                            "该企业 %s 已存在另一份碳报告（编号 %s，状态 %s），同一核算周期不能重复。",
                            describePeriod(year, report.getPeriodQuarter()), existing.getReportNo(),
                            ReportStatusEnum.fromCode(existing.getStatus()).getDescription()));
                });
    }

    @Transactional
    public CarbonReportResponse submitReport(JwtUserDetails currentUser, Long reportId) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> CarbonException.reportNotFound(reportId));

        Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> CarbonException.submitFailed(ENTERPRISE_NOT_FOUND));
        if (!report.getEnterpriseId().equals(enterprise.getId())) {
            throw CarbonException.submitFailed(NO_PERMISSION);
        }

        ReportStatusEnum status = ReportStatusEnum.fromCode(report.getStatus());
        if (!status.isSubmittable()) {
            throw CarbonException.reportAlreadySubmitted(reportId);
        }

        // 提交即「企业为这份数据背书」：无有效准入证书的企业不具备背书资格，
        // 否则吊销后仍可源源不断产出待审报告，审核员无从分辨谁在合规主体之列。
        certificateGateService.assertEnterpriseAdmitted(enterprise.getId());

        // 配额参数前置校验（TASK-02）：正式送审时若启用配额分配，必须具备有效发电量与机组类型，
        // 阻断状态跃迁至 SUBMITTED 并保持报告处于草稿状态，绝不进入审核池触发扣分。
        if (quotaAllocationEnabled) {
            quotaAllocationService.validatePrerequisites(report);
        }

        calculateEmissions(report);
        // 位置约束（D-19-03）两条：
        //   1. 必须在 calculateEmissions 之后——四列刚由载荷重算，此前读到的是上一次的值或 null，
        //      拿旧值判断等于放一条会变形的通道：改小明细但不改实体列就能绕过；
        //   2. 必须在签名与 save 之前——不允许把 0 排放报告推进到签名/已提交状态。
        //
        // 与 createReport 共用同一个私有方法，因此两条入口的码与文案不会漂移。
        assertScope1Positive(report.getScope1Emission());
        // 可信签名链：提交时用企业私钥对排放数据签名（文档契约"企业确认签名后发审核员"）。
        //
        // 两种情形，处置不同：
        //   1. 报告没有签名（从未签过）：跳过签名放行（存量兼容，审核端显示「未签名」）；
        //   2. 报告**带着一份与当前内容不符的签名**（曾被编辑，旧签名已失效）：
        //      必须重新签名成功才允许提交。否则「编辑一次」就能把一份带签名的报告
        //      悄悄变成无签名报告，而审核侧对「无签名」是放行的——这就是绕过通道。
        //
        // 注意判据不能用「状态是驳回」：被驳回后原样重提的无密钥存量企业也会被误拦，
        // 而他们并没有引入任何新内容，不构成签名绕过（BusinessScenarioTest 覆盖该路径）。
        boolean signed;
        if (isSignatureStale(report)) {
            signed = signReportStrict(report, currentUser.getUserId());
            if (!signed) {
                throw CarbonException.submitFailed(
                        "报告已被修改，需重新数字签名后才能提交；请在【个人中心-数字签名】确认密钥有效");
            }
        } else {
            signed = signReportIfPossible(report, currentUser.getUserId());
            if (!signed) {
                log.info("Report {} submitted without signature (no usable key pair)", report.getReportNo());
            }
        }
        report.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        report = carbonReportRepository.save(report);

        log.info("Carbon report submitted: {}", report.getReportNo());
        return toResponse(report);
    }

    /**
     * 构造签名/验签载荷——<b>唯一实现</b>在 {@link SignaturePayloads#build}。
     *
     * <p>本方法保留为一行委托，原因有两个：</p>
     * <ol>
     *   <li>{@code CarbonSignaturePayloadTest} 直接测这个 package-private 方法，
     *       它同时是「签名/验签/回填共用同一份载荷」的回归网；</li>
     *   <li>任何调用方都不该知道载荷规则的细节，D-19-01/D-19-02 的约束只写在
     *       {@link SignaturePayloads} 一处，改坏一处即全库签名失效。</li>
     * </ol>
     *
     * @see SignaturePayloads#build
     */
    String signaturePayload(CarbonReport report) {
        return SignaturePayloads.build(report, objectMapper);
    }

    /**
     * 尝试签名；失败不抛异常、仅返回 false（存量兼容：无密钥企业仍可提交）。
     *
     * @return true 表示已成功写入签名
     */
    private boolean signReportIfPossible(CarbonReport report, Long userId) {
        try {
            com.oaiss.chain.dto.SignatureResult result =
                    digitalSignatureService.signReport(userId, signaturePayload(report));
            report.setSignatureData(result.getSignature());
            // 签名归属必须与签名同生共死：编辑重签后若还留着旧 keyId，这一列就是
            // 「永久错误的审计字段」，而回填侧的 CONFLICT 只在回填时看，抓不到。
            report.setSignatureKeyId(result.getKeyId());
            log.info("Report {} auto-signed by user {} with key {}", report.getReportNo(), userId, result.getKeyId());
            return true;
        } catch (Exception e) {
            log.warn("Auto-sign skipped for report {} by user {}: {}", report.getReportNo(), userId, e.getMessage());
            return false;
        }
    }

    /**
     * 强制签名：必须成功，否则返回 false 由调用方拒绝提交。
     *
     * <p>用于「报告被编辑过」的情形——编辑必然让旧签名失效，
     * 若此时还允许无签名提交，就等于开了一条绕过数字签名的通道。</p>
     */
    private boolean signReportStrict(CarbonReport report, Long userId) {
        try {
            com.oaiss.chain.dto.SignatureResult result =
                    digitalSignatureService.signReport(userId, signaturePayload(report));
            report.setSignatureData(result.getSignature());
            report.setSignatureKeyId(result.getKeyId());
            log.info("Report {} re-signed after edit by user {} with key {}",
                    report.getReportNo(), userId, result.getKeyId());
            return true;
        } catch (Exception e) {
            log.warn("Strict re-sign failed for edited report {}: {}", report.getReportNo(), e.getMessage());
            return false;
        }
    }

    /**
     * 判断报告是否带着**一份与当前内容不符的旧签名**。
     *
     * <p>这才是「被编辑过」的可靠判据，而不是状态：</p>
     * <ul>
     *   <li>没有任何签名 → false。企业从未生成密钥（存量兼容），或全新草稿，都属正常路径；</li>
     *   <li>有签名但验签失败/异常 → true。说明内容在签名之后被改过，必须重签；</li>
     *   <li>有签名且验签通过 → false。内容未变，无需重签。</li>
     * </ul>
     *
     * <p>反例（曾踩过的坑）：用「状态 == REJECTED」做判据，会把「被驳回后原样重提」的
     * 无密钥存量企业一并拦下——他们并没有引入新内容，不构成签名绕过。</p>
     */
    private boolean isSignatureStale(CarbonReport report) {
        if (report.getSignatureData() == null || report.getSignatureData().isBlank()) {
            return false;
        }
        Boolean valid = verifyReportSignature(report);
        return !Boolean.TRUE.equals(valid);
    }

    /**
     * 审核裁决（通过 → 自动上链 → 发放配额；驳回 → 冲正配额 → 扣信誉分）。
     *
     * <p><b>为什么需要按报告粒度的分布式锁</b>：本方法是一条「读状态 → 判状态 →
     * 写状态 + 写外部链」的长事务。两位审核员同时点同一份报告时，两者都会读到
     * SUBMITTED 并通过 {@code isReviewable()} 检查，随后各自上链、各自发放配额。
     * {@code allocation_key} 唯一索引只能挡住第二次配额发放，挡不住
     * 「链上写了两条记录」——而链上写入不可回滚。
     *
     * <p>锁键用 {@code #request.reportId} 而不是 {@code #reportId}：
     * 本方法**没有** {@code reportId} 形参，写成 {@code #reportId} 时 SpEL 求值为 null，
     * 锁键退化成常量 {@code report:review:null}，所有审核串成一把全局锁，
     * 并发度掉到 1，而且不会有任何测试报错。
     */
    @com.oaiss.chain.annotation.DistributedLock(
            key = "'report:review:' + #request.reportId", expireTime = 30)
    @Transactional
    public CarbonReportResponse reviewReport(JwtUserDetails currentUser, ReviewRequest request) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(request.getReportId())
                .orElseThrow(() -> CarbonException.reportNotFound(request.getReportId()));

        ReportStatusEnum status = ReportStatusEnum.fromCode(report.getStatus());
        if (!status.isReviewable()) {
            throw CarbonException.submitFailed(REVIEW_STATUS_INVALID);
        }
        if (!isReviewerDecision(request.getReviewResult())) {
            throw CarbonException.submitFailed(REVIEW_DECISION_INVALID);
        }

        // ===== 空白审核意见拦截（D-22-09 / REQ-S3-04 / T-22-06）=====
        //
        // 位置约束（三条一起看才成立）：
        //   1. 必须在 isReviewerDecision 之后——非法决定报的应当是「决定非法」，
        //      不能让它被「意见为空」抢先掩盖；
        //   2. 必须在任何副作用之前（验签、改状态、写事件、上链）——一条无依据的
        //      驳回一旦写进历史表，留档审计的依据当场失效；且驳回会冲正配额、
        //      扣企业信誉分，这些都不是能靠事务回滚当作没发生的外部影响；
        //   3. **不得**改成 ReviewRequest 上的 @NotBlank：Spring 的 @Valid 早于
        //      @PreAuthorize 执行，加了会让「无权限的请求」拿到 400 而不是 403，
        //      也会让「状态不可审」这类真实原因被参数校验掩盖。
        //
        // 通过/驳回一视同仁：不按 reviewResult 分支。前端早已两者都必填
        // （AuditList.vue 的 commentRequired），后端只拦驳回就会留下
        // 「直调 API 可通过无理由」的不对称。
        //
        // 用 isBlank() 而不是 trim().isEmpty()：String.trim() 只剥掉 <= ' ' 的字符，
        // **不包含全角空格 U+3000**，而中文输入法很容易打出它；JS 的 trim() 则会剥。
        // 用 trim() 就会出现「界面拦住了、直调 API 却能塞进一串全角空格」——
        // 正是这段代码声称要消除的那种不对称，而 review_comment 是留痕审计的依据。
        if (request.getReviewComment() == null || request.getReviewComment().isBlank()) {
            throw CarbonException.submitFailed(REVIEW_COMMENT_REQUIRED);
        }

        // 利益冲突回避原则：审核员不得审核所属企业或本人的报告
        if (currentUser != null && !currentUser.isAdmin()) {
            // 审核资格门禁：资格证被吊销/过期的审核员不得再对报告作出裁决。
            // 管理员是兜底角色，不受资格证约束（与既有的「管理员豁免回避」口径一致）。
            certificateGateService.assertReviewerQualifiedByUserId(currentUser.getUserId());
            Enterprise reviewerEnterprise = enterpriseRepository.findByUserId(currentUser.getUserId()).orElse(null);
            if (reviewerEnterprise != null && reviewerEnterprise.getId().equals(report.getEnterpriseId())) {
                throw new BusinessException(ErrorCode.PERMISSION_DENIED, "审核回避原则：禁止审核本企业提交的碳报告");
            }
        }

        // 可信签名链：审核时用企业公钥验签，验证数据来源与完整性
        DigitalSignatureService.SignatureVerification signatureVerification = verifyReportSignatureDetail(report);
        Boolean signatureValid = signatureVerification.reason() == DigitalSignatureService.VerificationReason.NO_SIGNATURE
                ? null
                : signatureVerification.valid();

        // 如果存在签名数据，但验签结果为 false (签名与内容不符，存在篡改伪造风险)，严禁通过审核！
        if (Boolean.FALSE.equals(signatureValid) && Objects.equals(request.getReviewResult(), ReportStatusEnum.APPROVED.getCode())) {
            throw CarbonException.submitFailed("碳报告数字签名校验失败，数据存在篡改或伪造风险，禁止审核通过！");
        }

        report.setReviewerId(currentUser.getUserId());
        report.setReviewComment(CommonUtils.sanitizeHtml(CommonUtils.sanitizeInput(request.getReviewComment())));
        report.setReviewedAt(LocalDateTime.now());

        // 决定只可能是 3（通过）或 4（驳回）——isReviewerDecision 已保证。
        //
        // 注意 decision 取自**审核员的决定**，而不是下面写入后的 report.getStatus()：
        // 通过分支里 status 可能是 3（上链失败停在 APPROVED）或 5（上链成功），
        // 两者都是「通过」。若直取 status，同一次通过事件会因链端抖动落成 5，
        // 与「事件只有 3/4」的语义脱钩，按 decision 聚合就会漏掉这些行。
        boolean approved = Objects.equals(request.getReviewResult(), ReportStatusEnum.APPROVED.getCode());

        // 上链结果与失败原因（ROADMAP scope note「不再吞成 chained=false」）。
        // 用长度 1 的局部数组做出参，不用实例字段——CarbonService 是单例。
        boolean chained = false;
        String[] chainFailure = new String[1];

        if (Objects.equals(request.getReviewResult(), ReportStatusEnum.REJECTED.getCode())) {
            report.setStatus(ReportStatusEnum.REJECTED.getCode());
            // 原生需求 03-项目详细方案 D3.2 规定：审核不通过退回，系统自动扣除该企业一定信誉分
            applyRejectedReportSideEffects(report, currentUser.getUserId(), signatureValid);
        } else {
            // ===== 配额发放前置校验（必须在任何写入之前，尤其在上链之前）=====
            //
            // 为什么必须在最前面：上链是不可逆的外部写入。若校验放在上链之后失败，
            // 事务回滚会把 DB 的 txHash 清掉，但链上记录仍在；之后重试会被链码
            // "report already exists" 硬拒，报告永久卡在 APPROVED，配额永远发不出去。
            // Mock 模式下上链恒成功，这个缺陷在测试里看不见，只会在真实 Fabric 暴露。
            if (quotaAllocationEnabled) {
                quotaAllocationService.validatePrerequisites(report);
                assertBenchmarkAvailable(report);
            }

            // 方案 A（依据 docs/raw 原始需求）：「当数据审核员点击提交碳排放报告后，
            // 系统后台自动将该报告进行上链」——审核通过即自动上链，无第二道人工核准。
            report.setStatus(ReportStatusEnum.APPROVED.getCode());
            chained = autoCommitToChain(report, currentUser.getUserId(), chainFailure);
            if (chained) {
                report.setStatus(ReportStatusEnum.ON_CHAIN.getCode());
                // ===== 配额发放（上链成功后）=====
                // 放在这里：链上有存证才认可这批减排；且此时所有会失败的校验都已提前做过，
                // 留下的只有「不该失败」的 DB 写。失败不阻断审核（报告已是 ON_CHAIN）。
                if (quotaAllocationEnabled) {
                    issueCoinQuietly(report, currentUser.getUserId());
                }
            }
        }

        // ===== 审核事件落库（REQ-S6-03 / D-22-01）=====
        //
        // 位置约束：必须在两个决策分支**全部执行完**、且在本方法唯一的
        // carbonReportRepository.save(report) **之前**。理由：
        //   · 历史行与报告行在同一 @Transactional 与同一把 report:review:* 分布式锁内，
        //     (report_id, round_no) 唯一键兜住任何并发漏网；
        //   · 若放在 save 之后，一旦 save 成功而历史写入失败（或被截断），
        //     「报告已改状态但没有事件」会变成一个无人可查的窗口——
        //     通过率与轮次都少一次，而报告状态看起来完全正常。
        recordReviewEvent(report, approved);

        report = carbonReportRepository.save(report);
        log.info("Carbon report reviewed: {} -> status={}, signatureValid={}, autoChained={}",
                report.getReportNo(), report.getStatus(), signatureValid, chained);

        CarbonReportResponse response = toResponseWithSignature(report, signatureVerification);
        // 上链结果显式下发：审核员必须能看见「停在审核通过、尚未上链」，
        // 而不是只看到一句「审核完成」。成功时 reason 为 null（不污染正常响应）。
        //
        // 驳回分支**必须留 null，不能下发 false**：驳回本来就不走 autoCommitToChain，
        // 那里的 `chained` 只是初始值 false，不代表「尝试上链但失败了」。
        // 若一并下发 false，前端 AuditList 的 `chainCommitted === false` 分支会命中，
        // 把一次正常的驳回渲染成「未能上链、报告停留在『审核通过』，请去上链补救」——
        // 状态与指引双错（报告其实是 REJECTED，也没有待补救的链上缺口）。
        if (approved) {
            response.setChainCommitted(chained);
            response.setChainFailureReason(chained ? null : chainFailure[0]);
        }
        // 审核一屏的只读事实同样下发（来源、因子、上期、轮次）。此时历史行已在本事务内
        // 写入，JPA 的 AUTO flush 会保证下面的 MAX(round_no) 查询读得到它，
        // 因此 lastReviewRound 等于刚写入的轮次。
        enrichReviewScreenFields(response, report);
        return response;
    }

    /**
     * 写一条审核事件（一事件一行，轮次写入时落列）。
     *
     * <p><b>轮次来自 {@code MAX(round_no) + 1}，不是「一次审核必为 1」。</b>
     * 被驳回后重提再通过会产生 round_no=2；详情页的「第 N 次审核」与
     * 通过率的按事件聚合都读这个数。</p>
     *
     * <p><b>为什么只在 reviewReport 调用：</b>{@code certifyReport} 的追偿驳回路径
     * 不写历史。追偿是「审核之后的资产纠偏」，不是送审轮次事件；写进去会让
     * {@code round_no} 与「送审序」脱钩（D-22-11 的「第 N 次审核」显示公式依赖
     * 「轮次 = 送审序」）。驳回后重提的轮次应由企业重新送审、审核员再次审核产生。</p>
     */
    private void recordReviewEvent(CarbonReport report, boolean approved) {
        int nextRound = reportReviewHistoryRepository
                .findMaxRoundNoByReportId(report.getId())
                .orElse(0) + 1;
        ReportReviewHistory event = ReportReviewHistory.builder()
                .reportId(report.getId())
                .roundNo(nextRound)
                .reviewerId(report.getReviewerId())
                .decision(approved ? ReportStatusEnum.APPROVED.getCode()
                        : ReportStatusEnum.REJECTED.getCode())
                .reviewComment(report.getReviewComment())
                .reviewedAt(report.getReviewedAt())
                .build();
        reportReviewHistoryRepository.save(event);
    }

    /**
     * 把请求里的配额发放依据写入报告实体。
     *
     * <p><b>为什么单独抽一个方法</b>：创建与修改两条路径必须写同一批字段，
     * 否则「先建后改」会让改过的产量丢失。而这类「两条路径映射不一致」的缺陷
     * 不会被「保存被调用了一次」这种断言发现——必须断言字段级的值。
     *
     * <p>缺省不填 0：{@code null} 表示「企业没填」，{@code 0} 表示「填了一个非法的 0」。
     * 两者在 {@code validatePrerequisites} 里都失败，但在给用户看错误信息时不同，
     * 且 0 会在库里留下一个看起来像真实数据的脏值。
     */
    private void applyQuotaBasis(CarbonReport report, CarbonReportRequest request) {
        report.setPeriodYear(request.getPeriodYear());
        report.setPeriodQuarter(request.getPeriodQuarter());
        report.setOutputQuantity(request.getOutputQuantity());
        report.setUnitType(request.getUnitType());

        String unit = request.getOutputUnit();
        // 单位缺省补 MWh：公式的量纲就是 MWh，前端也固定这个值，
        // 留 null 会让「有产量但无单位」成为一种可能的库内状态。
        if (unit == null || unit.isBlank()) {
            unit = request.getOutputQuantity() == null ? null : "MWh";
        }
        report.setOutputUnit(unit);
    }

    /**
     * 基准值就绪校验——在**上链之前**确认该报告所属行业/机组类型/年度有基准值。
     *
     * <p>不在这里查的话，缺失会等到上链之后才发现，而那时链上已写入、DB 要回滚，
     * 报告就会永久卡死（链码拒绝重复 reportId）。
     */
    private void assertBenchmarkAvailable(CarbonReport report) {
        String unitType = report.getUnitType();
        Integer year = report.getPeriodYear();
        boolean present = industryBenchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        com.oaiss.chain.entity.IndustryBenchmark.INDUSTRY_POWER,
                        unitType, year,
                        com.oaiss.chain.entity.IndustryBenchmark.KIND_GENERATION)
                .isPresent();
        if (!present) {
            throw new BusinessException(
                    ErrorCode.RESOURCE_NOT_FOUND,
                    String.format("缺少 %d 年度 %s 类机组的行业基准值，无法发放配额。"
                            + "请管理员先在系统配置中录入该年度基准值。", year, unitType));
        }
    }

    /**
     * 按减排盈余发放碳币，失败不阻断审核。
     *
     * <p><b>2026-11-03 语义变更</b>：此处原来的实现是
     * {@code quotaAllocationService.allocateForReport}——把「应得配额」直接加进企业的
     * {@code carbonTradable}。现行模型改为：
     * <pre>
     * 配额 = 产量 × 基准值   ← 只计算，不发给企业
     * 盈余 = 配额 − 实排
     * 盈余 &gt; 0 → 发 N 枚碳币（1:1）
     * </pre>
     * 理由：配额若同时作为「可交易资产」和「碳币的发放依据」，同一吨盈余会被
     * 铸成两份可花费资产。改为配额只算不发、碳币承接全部资产属性，从根上消除重复。
     *
     * <p>仍然保留「失败不阻断审核」的语义：此时报告已是 ON_CHAIN（链上存证成功），
     * 让发币失败回滚整个事务会造成「链上有、DB 无」，且无法自愈。
     */
    private void issueCoinQuietly(CarbonReport report, Long operatorUserId) {
        try {
            // 第一步：算出并记录配额（配额 = 产量 × 基准值）。
            //
            // 这一步不能省。配额虽然不发给企业，但它是盈余计算的被减数：
            //   盈余 = 配额 − 实排
            // 若不先算，quotaAllocatedAmount 为 null，发币环节拿不到被减数，
            // 只能在日志里写一句「无配额计算值」然后静默跳过——
            // 实机验证时正是这个表现：报告已上链、allocation_state 却是 NULL。
            //
            // allocateForReport 内部已完成「产量/机组/年度/基准值」四项校验，
            // 校验不过会抛异常，由下面的 catch 转成 PENDING_RETRY。
            com.oaiss.chain.service.QuotaAllocationService.AllocationResult allocation =
                    quotaAllocationService.allocateForReport(report.getId(), operatorUserId);

            BigDecimal quota = allocation.getQuotaAmount();
            BigDecimal actual = report.getScope1Emission();
            BigDecimal surplus = quota.subtract(actual == null ? BigDecimal.ZERO : actual);

            // 第二步：按盈余发币
            // 驳回后重发要跳过幂等检查并使用新序号，否则会撞 uk_coin_issue
            boolean isReissue = com.oaiss.chain.enums.AllocationStateEnum.REVOKED.getCode()
                    .equals(report.getAllocationState());
            if (isReissue) {
                carbonCoinService.reissueForReport(report.getId(), surplus, operatorUserId);
            } else {
                carbonCoinService.issueForReport(report.getId(), surplus, operatorUserId);
            }
            report.setAllocationState(
                    com.oaiss.chain.enums.AllocationStateEnum.ALLOCATED.getCode());
            report.setQuotaAllocatedAmount(quota);
        } catch (Exception ex) {
            log.error("[COIN] 报告 {} 碳币发放失败，已置为待重试: {}",
                    report.getReportNo(), ex.getMessage(), ex);
            report.setAllocationState(
                    com.oaiss.chain.enums.AllocationStateEnum.PENDING_RETRY.getCode());
            try {
                carbonReportRepository.save(report);
            } catch (Exception saveEx) {
                log.error("[COIN] 标记待重试状态失败: {}", saveEx.getMessage());
            }
        }
    }

    /**
     * 审核通过后的自动上链（方案 A 主路径）。
     * <p>
     * 依据 docs/raw 原始需求：「当数据审核员点击提交碳排放报告后，系统后台自动将该报告进行上链」。
     * <p>
     * 原子性约束：上链属外部系统调用，失败时**不得回滚审核结论**，
     * 否则审核员工作会因链端抖动而丢失。失败时保持 APPROVED，
     * 由 {@code /carbon/certify} 幂等补救入口重试。
     *
     * <p><b>失败原因必须回传（ROADMAP scope note「不再把上链异常吞成 chained=false」）：</b>
     * 旧实现只写一行 {@code log.error} 然后 {@code return false}，审核员在界面上
     * 只会看到「审核完成」，根本不知道这份报告停在 APPROVED 而未上链。
     * 现在通过 {@code chainFailure[0]} 把原因带回响应——用数组/局部变量回传而不是
     * 实例字段：{@code CarbonService} 是单例，任何实例级可变状态在并发审核下都会串号。</p>
     *
     * @param chainFailure 长度 1 的出参；失败时写入可读原因，成功时保持为 {@code null}
     * @return true 表示已成功上链并写入 TxHash
     */
    private boolean autoCommitToChain(CarbonReport report, Long operatorUserId, String[] chainFailure) {
        try {
            applyApprovedReportSideEffects(report, operatorUserId);
            return report.getBlockchainTxHash() != null;
        } catch (Exception e) {
            log.error("Auto on-chain failed for report {}, queued for manual remediation: {}",
                    report.getReportNo(), e.getMessage(), e);
            // 本 catch 负责**两侧同时归零**（T-18-21）。
            //
            // 只清 blockchainTxHash / onChainAt 而不动 report_chain_record 会留下
            // 单边状态：「链上存证表有行、主表哈希为 null」。触发路径不止一种——
            // upsertChainRecord 之后的信用分加分或年度评级重算抛异常时，
            // chain_record 已经进入持久化上下文，异常冒泡到这里只是清空了主表快照字段。
            //
            // 清理本身也必须包在独立的 try/catch 里：清理失败不得掩盖原始的上链失败原因。
            clearChainRecordQuietly(report.getId());
            report.setBlockchainTxHash(null);
            report.setOnChainAt(null);
            if (chainFailure != null && chainFailure.length > 0) {
                chainFailure[0] = describeChainFailure(e);
            }
            return false;
        }
    }

    /**
     * 把上链异常整理成审核员能照做的提示。
     *
     * <p>只取 {@code getMessage()} 的**首行**并截断：Fabric 的异常消息常带整段
     * endorsement 详情与栈帧引用，原样塞进响应既超长又会泄露内部拓扑。
     * 首行足以区分「链被拒（already exists）」与「副作用抛异常」这两类根因。</p>
     */
    private static String describeChainFailure(Exception e) {
        String raw = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        int nl = raw.indexOf('\n');
        String firstLine = (nl > 0 ? raw.substring(0, nl) : raw).trim();
        String sanitized = CommonUtils.sanitizeHtml(CommonUtils.sanitizeInput(firstLine));
        if (sanitized.isEmpty()) {
            sanitized = e.getClass().getSimpleName();
        }
        String prefix = "报告已审核通过，但上链未成功，尚未形成链上存证；可稍后在「上链补救」重试。原因：";
        return sanitized.length() > 200 ? prefix + sanitized.substring(0, 200) + "…" : prefix + sanitized;
    }

    /**
     * 删除本报告的 {@code report_chain_record}，失败只记日志。
     *
     * <p>供 {@link #autoCommitToChain} 的失败分支调用，保证「主表快照为空」时
     * 「存证表也为空」。清理失败时保留原始异常语义——调用方正在处理上链失败的
     * 主因，不能因为清理没做成而把它吞掉。
     *
     * <p>这里用**物理删除**而不是软删：这条记录是本次失败事务里刚写入的中间产物，
     * 从未成功过，不属于「历史存证」。软删会让 {@code uk_entity} 与
     * {@code findByEntityTypeAndEntityIdAndDeletedFalse} 的语义出现「一行已删的
     * 占位记录」，下一次成功上链要么更新它（等于复活一条已删记录）要么撞唯一键。
     */
    private void clearChainRecordQuietly(Long reportId) {
        if (reportId == null) {
            return;
        }
        try {
            reportChainRecordRepository
                    .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, reportId)
                    .ifPresent(record -> reportChainRecordRepository.delete(record));
        } catch (Exception cleanupError) {
            log.warn("Failed to delete report_chain_record for report {} during rollback: {}",
                    reportId, cleanupError.getMessage());
        }
    }

    /**
     * 按 {@code uk_entity(entity_type, entity_id)} upsert 一条链上存证记录。
     *
     * <p><b>本方法是 {@code report_chain_record} 在正常上链路径上的唯一写入口。</b>
     * 用 upsert 而不是 insert 是硬约束：同一份报告可能经历「自动上链失败 →
     * {@code /carbon/certify} 补救重试」多次，裸 insert 会撞 {@code uk_entity}，
     * 让补救路径永久失败——而补救路径存在的全部意义就是应对这种重复提交。
     *
     * <p><b>刻意不写 {@code chainMark} / {@code chainMarkReason} / {@code blockNumber}</b>：
     * 这三个字段归 {@code ChainReconciliationService} 的对账任务（{@code HISTORICAL_MOCK}
     * 标记与链上块高）。正常上链只知道 {@code txHash}——
     * {@code blockchainService.commitReportSnapshot} 只回传哈希，不回传块高。
     * 留 null 是正确语义，不是遗漏；给 {@code blockNumber} 填 0 更糟，
     * 0 表示「第 0 块」，与「未知」完全不同。
     *
     * @param reportId   碳报告主键（{@code entity_id}）
     * @param txHash     链上交易哈希
     * @param operatorId 操作人用户ID；{@code marked_by} 可空，外键为 {@code ON DELETE SET NULL}
     */
    private void upsertChainRecord(Long reportId, String txHash, Long operatorId) {
        ReportChainRecord record = reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, reportId)
                .orElseGet(() -> ReportChainRecord.builder()
                        .entityType(ReportChainRecord.ENTITY_TYPE_REPORT)
                        .entityId(reportId)
                        .build());
        record.setTxHash(txHash);
        record.setChainMark(null);
        record.setChainMarkReason(null);
        record.setMarkedAt(LocalDateTime.now());
        record.setMarkedBy(operatorId);
        reportChainRecordRepository.save(record);
    }

    /**
     * 认证复核驳回清空主表哈希时，将既有存证行标记为 {@code CERTIFY_REJECTED}，
     * 保留历史 {@code txHash} 审计线索，后续重提或补救重新上链时由 {@link #upsertChainRecord} 清零。
     */
    private void markChainRecordRejected(Long reportId, Long operatorId) {
        if (reportId == null) {
            return;
        }
        reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, reportId)
                .ifPresent(record -> {
                    record.setChainMark("CERTIFY_REJECTED");
                    record.setChainMarkReason("认证复核驳回，主表哈希已清理");
                    record.setMarkedAt(LocalDateTime.now());
                    record.setMarkedBy(operatorId);
                    reportChainRecordRepository.save(record);
                });
    }

    private void applyRejectedReportSideEffects(CarbonReport report, Long operatorUserId, Boolean signatureValid) {
        Long enterpriseId = report.getEnterpriseId();
        if (enterpriseId == null) {
            return;
        }
        // 先收回配额，再扣信誉分。
        //
        // 为什么驳回必须冲正：报告一旦被否决，它当初换来的那批配额就没有了合法依据。
        // 不收回的话，企业可以把一份「已被否决的报告」对应的配额拿去挂牌出售——
        // 这是资产错账，不是少做一步流程。冲正失败不阻断驳回（见 revokeQuotaQuietly）。
        revokeQuotaQuietly(report, operatorUserId);

        Integer eventType = Boolean.FALSE.equals(signatureValid)
                ? CreditEventTypeEnum.DATA_FALSIFICATION.getCode()
                : CreditEventTypeEnum.MINOR_VIOLATION.getCode();
        // i18n：扣分原因写入数据库时即本地化，避免前端「原因」列直出英文原文
        String description = Boolean.FALSE.equals(signatureValid)
                ? MessageUtils.getMessage("credit.event.report.signature.invalid")
                : MessageUtils.getMessage("credit.event.report.rejected", report.getReportNo());
        try {
            creditScoreService.deductPoints(enterpriseId, eventType, description, operatorUserId, report.getId());
        } catch (Exception e) {
            log.warn("Credit deduction on report rejection failed for enterprise {}: {}", enterpriseId, e.getMessage());
        }
    }

    /**
     * 驳回时回收已发的碳币，失败不阻断驳回。
     *
     * <p><b>2026-11-03 语义变更</b>：原实现调配额冲正方法把企业余额减回去
     * （{@code carbonTradable -= amount}）。现在配额只算不发，企业账上根本没有配额，
     * 冲正对象变成了碳币——{@link CarbonCoinService#clawbackForReport}。
     * 那个配额冲正方法及其 HTTP 端点已随 REQ-D4-04 在 Phase 18 删除。
     *
     * <p><b>为什么是「尽力而为」而非强校验</b>：回收可能失败——企业已把币花掉
     * （买了配额或转给别人）、或余额不足。若让这个失败回滚整个驳回事务，
     * 审核员就会陷入死局：他必须驳回这份有问题的报告，但只要企业花光了币，
     * 他就永远驳不掉。业务上显然应该「驳回优先，回收另行处理」。
     *
     * <p>失败时置 {@code REVOKE_FAILED} 并记错误日志，让这笔该回收的币
     * 有据可查、可由管理员重试，而不是静默消失。
     */
    private void revokeQuotaQuietly(CarbonReport report, Long operatorUserId) {
        if (!quotaAllocationEnabled) {
            return;
        }
        // 未发放过就没什么可回收的；这里提前判掉，避免每次都触发一次注定失败的调用
        if (report.getQuotaAllocatedAmount() == null
                || !AllocationStateEnum.ALLOCATED.getCode().equals(report.getAllocationState())) {
            return;
        }
        try {
            carbonCoinService.clawbackForReport(report.getId(), operatorUserId);
            // 回收在独立事务（REQUIRES_NEW）里提交，这里手里这份实体还是回收前的值。
            // 必须显式标记 REVOKED，否则随后 save(report) 会把 ALLOCATED 写回去，
            // 回收等于白做——而且账面看起来完全正常，最难查的那种。
            report.setAllocationState(AllocationStateEnum.REVOKED.getCode());
            report.setQuotaAllocatedAmount(null);
            report.setQuotaUsedSnapshot(null);
        } catch (Exception ex) {
            log.error("[COIN] 报告 {} 驳回时回收碳币失败，已置为待人工处理: {}",
                    report.getReportNo(), ex.getMessage(), ex);
            report.setAllocationState(AllocationStateEnum.REVOKE_FAILED.getCode());
        }
    }

    /**
     * 验签（布尔兼容入口）。
     *
     * <p><b>语义：</b>{@code true}=验过；{@code false}=有钥但都验不过（或过程异常）；
     * {@code null}=无签名。审核闸门依赖「false 阻止通过」，因此这里<b>保持</b>
     * fail-closed：密钥缺失/校验异常一律落到 false，绝不让「没法判」变成放行。</p>
     *
     * <p><b>「没法判」与「被篡改」的区别不在这里，而在 {@link #verifyReportSignatureDetail}
     * 的 reason 上：</b>前者不该在 UI 上写「防篡改异常」，后者必须。</p>
     */
    @SuppressFBWarnings(
            value = "NP_BOOLEAN_RETURN_NULL",
            justification = "三态语义约定：true=验签通过，false=验签失败，null=无签名（历史存量放行）。")
    public Boolean verifyReportSignature(CarbonReport report) {
        DigitalSignatureService.SignatureVerification detail = verifyReportSignatureDetail(report);
        if (detail.reason() == DigitalSignatureService.VerificationReason.NO_SIGNATURE) {
            return null; // 无签名（存量/无钥放行）
        }
        return detail.valid();
    }

    /**
     * 验签明细：结论 + 命中的钥 + 理由。详情/审核响应用它填 {@code signatureKeyId}
     * 等只读字段；{@link #verifyReportSignature} 是它的布尔投影。
     *
     * <p><b>载荷必须与签名时同源：</b>这里调 {@code signaturePayload(report)}，
     * 与 {@code signReportIfPossible}/{@code signReportStrict} 是同一个方法
     * （最终都在 {@link SignaturePayloads}）。一旦验签路径自己拼载荷，
     * D-19-01/D-19-02 的约束就会两处漂移，回填也会以「算出来的载荷和签的不一样」失败。</p>
     *
     * <p><b>声明的 keyId 只是提示，不是判据：</b>把 {@code report.getSignatureKeyId()}
     * 传给服务后，未命中会<b>退回遍历</b>。写错的 keyId 不能把真签名判成篡改。</p>
     */
    public DigitalSignatureService.SignatureVerification verifyReportSignatureDetail(CarbonReport report) {
        if (report.getSignatureData() == null || report.getSignatureData().isBlank()) {
            return new DigitalSignatureService.SignatureVerification(false, null, null, null, false,
                    DigitalSignatureService.VerificationReason.NO_SIGNATURE);
        }
        try {
            return digitalSignatureService.verifyAgainstKeyHistory(
                    report.getSubmitterId(),
                    signaturePayload(report),
                    report.getSignatureData(),
                    report.getSignatureKeyId());
        } catch (Exception e) {
            // 校验过程本身出错（DB/解码等）：归到「无法验证」，不是篡改证据。
            log.warn("Signature verification failed for report {}: {}", report.getReportNo(), e.getMessage());
            return new DigitalSignatureService.SignatureVerification(false, null, null, null, false,
                    DigitalSignatureService.VerificationReason.VERIFICATION_ERROR);
        }
    }

    /**
     * 把验签明细同时写进「布尔结论」与「签名归属」两组只读字段。
     *
     * <p>布尔仍按「无签名 → null」的老语义，前端已有的三态分支（success / danger / info）
     * 因此不需要重写；新增的 {@code signatureVerificationReason} 让前端能把
     * 「密钥缺失/无法验证」从红色「防篡改异常」里分出来。</p>
     */
    private CarbonReportResponse toResponseWithSignature(
            CarbonReport report, DigitalSignatureService.SignatureVerification detail) {
        CarbonReportResponse response = toResponse(report);
        boolean noSignature = detail.reason() == DigitalSignatureService.VerificationReason.NO_SIGNATURE;
        response.setSignatureValid(noSignature ? null : detail.valid());
        response.setSignatureKeyId(detail.keyId());
        response.setSignatureKeyVersion(detail.keyVersion());
        response.setSignatureKeyStatus(detail.keyStatus());
        response.setSignatureVerificationReason(detail.reason().name());
        return response;
    }

    // ==================== 沿用上期参数（REQ-P-04 / REQ-P-05） ====================

    /** 沿用查询的候选上限：单企业报告量级为数十份，5 条足够回溯到最近一份含国家参数的 */
    private static final int PRIOR_PERIOD_CANDIDATE_LIMIT = 5;

    /** 五个煤种在 {@code nationalStandardInputs} 里的键前缀（与 EmissionDataMapper 逐字一致） */
    private static final List<String> PRIOR_PERIOD_FUEL_PREFIXES = List.of(
            "rawCoal", "cleanedCoal", "otherWashedCoal", "briquette", "otherCoal");

    /** 无量纲碰撞的三个原名键：脱硫排放因子 / 脱硫转化率 / 电网排放因子 */
    private static final List<String> PRIOR_PERIOD_PLAIN_KEYS = List.of(
            "desulfEmissionFactor", "desulfConversionRate", "gridEmissionFactor");

    private static final String PRIOR_REASON_NO_REPORT = "无上期报告";
    private static final String PRIOR_REASON_NO_PARAMS = "无可用上期参数";
    private static final String PRIOR_REASON_UNPARSABLE = "上期参数格式不可解析";
    private static final String PRIOR_REASON_REJECTED = "上期报告被驳回，无可用参数";

    /**
     * 上期报告是「两数报告」（只有 scope1 + scope2，{@code nationalStandardInputs} 里没有
     * {@code templateType}）时的专用原因码（REQ-S5-03 / T-21-08）。
     *
     * <p><b>为什么必须单独一个码：</b>两数报告的 {@code nationalStandardInputs} 带着
     * {@code gridEmissionFactor}（因子出处三要素之一），旧实现会把它当成「有可用参数」
     * 返回 {@code found=true}，前端于是展示一个只有电网因子的参数集——用户以为国标参数
     * 已沿用，实际 25 项里绝大多数是空的。这是「空参数集冒充成功」，
     * 比明确说「没有」危险得多。</p>
     *
     * <p>也不复用 {@link #PRIOR_REASON_NO_PARAMS}：两数报告不是「填了但没填国标参数」，
     * 而是<b>本就不适用</b>国标参数模板。用户要做的事不同（按两数口径继续填 vs 找回原文件），
     * 混成一个码等于把两种不同的下一步指引合并。</p>
     */
    public static final String PRIOR_REASON_TWO_NUMBER = "上期报告采用两数填报，无国标参数可沿用";

    /**
     * 取上一期可沿用的稳定参数与来源（REQ-P-04 / REQ-P-05）。
     *
     * <h2>租户边界（T-15-01 / T-15-02）</h2>
     *
     * <p>企业角色（含 {@code roles == null} 的无角色主体）的企业 ID **只**来自
     * {@code enterpriseRepository.findByUserId(当前登录用户)}：即使请求里带了
     * {@code enterpriseId}，该分支也完全不读它——跨租户读取在服务层结构性地不可能。</p>
     *
     * <p>只有 ADMIN / REVIEWER（审核复算与管理核对需要）才允许用 {@code enterpriseId}
     * 显式指定企业，且必须非空，否则抛 {@code error.prior.enterpriseRequired}。
     * 防线形式从「签名里没有 ID 入参」升级为「有入参但企业角色不读它」——
     * 结构性约束保持不变，能力按 D-20-02 放开。</p>
     *
     * <h2>被驳回报告的边界（REQ-P-04）</h2>
     *
     * <p>候选查询在 JPQL 层就排除 {@code ReportStatusEnum.REJECTED}。排除后若仍有更早期次，
     * 正常取那一期，并把被跳过的期次写进 {@code skippedRejectedPeriods} 让「跳过」可见
     * 而不是无声发生；排除后若无候选但确实存在被驳回期次，返回 {@code found=false} +
     * 明确原因，绝不静默沿用一个已被审核员否决的数字。</p>
     *
     * <h2>只返回稳定参数（D-15-04）</h2>
     *
     * <p>返回体里不存在任何消耗量键（{@code *Fc}）、净购入电量、发电量——
     * 前端没有字段可预填，物理上不可能「忘改旧值就提交」（T-15-03）。</p>
     *
     * <h2>含碳量为什么是反算值（T-15-04）</h2>
     *
     * <p>原始化验单口径（元素碳含量百分数）尚未持久化（REQ-P-06 延后），
     * 持久化的只有国标口径 {@code *Cc}（tC/TJ）。因此 {@code *CarbonPercent} 由
     * {@code cc × ncv ÷ 10000} 反算得出，并登记进 {@code derivedKeys}，浮层如实标注「反算」。
     * 该式与前端 {@code gbTable1.deriveCarbonContent} 的
     * {@code C × 1e6 / NCV / 100} 互为逆运算，单测断言互逆。</p>
     *
     * @param currentUser  已认证用户（企业角色下企业 ID 的唯一来源）
     * @param enterpriseId 目标企业 ID；仅 ADMIN/REVIEWER 使用且必须非空，其余角色忽略
     * @param year         目标核算年度（必填）
     * @param quarter      目标核算季度 1-4；年度报告传 null 或 0
     */
    @Transactional(readOnly = true)
    public PriorPeriodParamsResponse getPriorPeriodParams(JwtUserDetails currentUser,
                                                           Long enterpriseId,
                                                           Integer year, Integer quarter) {
        Enterprise enterprise = resolveEnterpriseForPriorParams(currentUser, enterpriseId);

        // 0 是前端「年度报告」选项的取值，语义等同「不限定季度」——不归一的话
        // `periodQuarter < 0` 恒假，年度报告会一条上期都取不到。
        Integer effectiveQuarter = quarter == null || quarter <= 0 ? null : quarter;
        Integer rejectedCode = ReportStatusEnum.REJECTED.getCode();

        List<CarbonReport> rejected = carbonReportRepository.findPriorPeriodByStatus(
                enterprise.getId(), year, effectiveQuarter, rejectedCode,
                PageRequest.of(0, PRIOR_PERIOD_CANDIDATE_LIMIT));
        List<String> skippedRejectedPeriods = rejected.stream()
                .map(r -> describePeriod(r.getPeriodYear(), r.getPeriodQuarter()))
                .toList();

        List<CarbonReport> candidates = carbonReportRepository.findPriorPeriodCandidates(
                enterprise.getId(), year, effectiveQuarter, rejectedCode,
                PageRequest.of(0, PRIOR_PERIOD_CANDIDATE_LIMIT));

        if (candidates.isEmpty()) {
            // 区分「本来就没有上期」与「有上期但被驳回」：后者要给出可操作的原因，
            // 而不是让企业以为系统没找到任何历史数据。
            boolean onlyRejected = !skippedRejectedPeriods.isEmpty();
            return PriorPeriodParamsResponse.builder()
                    .found(false)
                    .reason(onlyRejected ? PRIOR_REASON_REJECTED : PRIOR_REASON_NO_REPORT)
                    .params(Map.of())
                    .derivedKeys(List.of())
                    .skippedRejectedPeriods(skippedRejectedPeriods)
                    .build();
        }

        // 逐份回溯：最近一期缺国家参数时继续向前，而不是直接判「无可用上期参数」
        boolean anyUnparsable = false;
        // 至少碰到过一份「两数报告」候选（有 nationalStandardInputs 但无 templateType）
        boolean anyTwoNumber = false;
        PriorPeriodParamsResponse matchedResponse = null;
        for (CarbonReport candidate : candidates) {
            InputsProbe probe = readNationalStandardInputs(candidate.getEmissionData());
            if (probe.inputs == null) {
                // 三种「不可用」要区分：坏 JSON 记 anyUnparsable；没有该节点只是「这一期没填国标参数」。
                // 全部候选都没有参数时报「无可用上期参数」，全部是坏 JSON 时才报「格式不可解析」，
                // 否则「缺参数」会被误报成「数据损坏」，企业会去做不该做的事（删掉重填）。
                anyUnparsable = anyUnparsable || probe.unparsable;
                continue;
            }
            ParsedPriorParams p = extractPriorPeriodParams(probe.inputs);
            if (p == null) {
                // 两数报告（无 templateType）不是「这一期没填」，而是「这一期本就不适用国标模板」。
                // 标记后继续向前回溯：更早期可能是一份真实的国标 25 参报告，那份仍然可以沿用。
                String candidateTemplateType = probe.inputs.path("templateType").asText(null);
                if (candidateTemplateType == null || candidateTemplateType.isBlank()) {
                    anyTwoNumber = true;
                }
                continue;
            }
            String submitterName = userRepository.findById(candidate.getSubmitterId())
                    .map(User::getRealName)
                    .orElse(null);
            ReportStatusEnum status = candidate.getStatus() == null
                    ? null : ReportStatusEnum.fromCode(candidate.getStatus());
            matchedResponse = PriorPeriodParamsResponse.builder()
                    .found(true)
                    .reason(null)
                    .priorReportId(candidate.getId())
                    .priorReportNo(candidate.getReportNo())
                    .periodYear(candidate.getPeriodYear())
                    .periodQuarter(candidate.getPeriodQuarter())
                    .status(candidate.getStatus())
                    .statusText(status == null ? null : status.getDescription())
                    .updatedAt(candidate.getUpdatedAt())
                    // 「提交人」而非「修改人」：实体无 updatedBy 列（D-15-06 登记偏差）
                    .submitterName(submitterName)
                    .templateType(p.templateType)
                    .params(p.params)
                    .derivedKeys(p.derivedKeys)
                    .skippedRejectedPeriods(skippedRejectedPeriods)
                    .build();
            break;
        }
        if (matchedResponse != null) {
            return matchedResponse;
        }

        // 有候选但没有一份能给出稳定参数。原因码按「用户下一步该做什么」分流：
        //   1. 出现过两数报告 → PRIOR_REASON_TWO_NUMBER：本期走两数口径继续填，不必找国标参数；
        //   2. 全部解析失败 → PRIOR_REASON_UNPARSABLE：原文件损坏，需要找回或重填；
        //   3. 其余 → PRIOR_REASON_NO_PARAMS：填了但不含国标参数，需补化验单数据。
        // 两数优先于「格式不可解析」：一份坏 JSON + 一份两数报告时，告诉用户「上期是两数填报」
        // 才是指向正确的方向——坏 JSON 那份本来也不该被沿用。
        String fallbackReason;
        if (anyTwoNumber) {
            fallbackReason = PRIOR_REASON_TWO_NUMBER;
        } else if (anyUnparsable) {
            fallbackReason = PRIOR_REASON_UNPARSABLE;
        } else {
            fallbackReason = PRIOR_REASON_NO_PARAMS;
        }
        return PriorPeriodParamsResponse.builder()
                .found(false)
                .reason(fallbackReason)
                .params(Map.of())
                .derivedKeys(List.of())
                .skippedRejectedPeriods(skippedRejectedPeriods)
                .build();
    }

    /**
     * 解析「要读哪家企业」的上期参数（T-20-01）。
     *
     * <p>ADMIN / REVIEWER 允许用 {@code enterpriseId} 显式指定企业（审核复算、管理核对
     * 需要跨企业读取），为空直接报「必须指定企业 ID」而不是静默回落到自己的企业——
     * 审核员通常没有企业档案，静默回落只会得到一句含糊的「企业不存在」。</p>
     *
     * <p>其余角色（含 ENTERPRISE 与 {@code roles == null} 的无角色主体）**完全忽略**
     * {@code enterpriseId}，继续走凭据派生。这就是 T-15-01 / T-15-02 的延续：
     * 企业侧编造 {@code enterpriseId} 不产生任何效果。</p>
     *
     * <p>角色判定必须是 null 安全的：{@code CarbonServiceTest.setUp} 构造的
     * {@code currentUser} 只设 {@code userId}/{@code username}，{@code roles} 恒为 null。
     * 形状照抄 {@code assertEnterpriseOwnsReport}（同文件内已因同样原因做过防护）。</p>
     *
     * @param currentUser  已认证用户
     * @param enterpriseId 调用方想读的企业 ID（仅 ADMIN/REVIEWER 有效）
     * @return 解析出的企业档案
     */
    private Enterprise resolveEnterpriseForPriorParams(JwtUserDetails currentUser, Long enterpriseId) {
        List<String> roles = currentUser == null ? null : currentUser.getRoles();
        boolean canPickEnterprise = roles != null
                && (roles.contains("ADMIN") || roles.contains("REVIEWER"));
        if (canPickEnterprise) {
            if (enterpriseId == null) {
                throw BusinessException.of(ErrorCode.PARAM_ERROR, "error.prior.enterpriseRequired");
            }
            return enterpriseRepository.findById(enterpriseId)
                    .filter(e -> !e.getDeleted())
                    .orElseThrow(() -> CarbonException.submitFailed(ENTERPRISE_NOT_FOUND));
        }
        return enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> CarbonException.submitFailed(ENTERPRISE_NOT_FOUND));
    }

    /** 从一份报告的 {@code emissionData} 抽出的稳定参数（内部载体，不外泄） */
    private record ParsedPriorParams(String templateType,
                                     Map<String, BigDecimal> params,
                                     List<String> derivedKeys) { }

    /**
     * {@code nationalStandardInputs} 探测结果。
     *
     * <p>{@code unparsable} 与「节点缺失」必须分开：前者是数据损坏（值得报「格式不可解析」），
     * 后者只是这一期没用模板填报（应报「无可用上期参数」）。</p>
     */
    private record InputsProbe(JsonNode inputs, boolean unparsable) {
        static InputsProbe missing() { return new InputsProbe(null, false); }
        static InputsProbe broken() { return new InputsProbe(null, true); }
    }

    /**
     * 取 {@code emissionData.nationalStandardInputs}。
     *
     * <p>只认这个节点——不在 {@code summary}、{@code fuelDetails} 等展示层字段里猜参数
     * （那些字段的量纲注释与真实值不一致，见 {@code EmissionDataMapper.fillPowerGenerationInputs}）。</p>
     */
    private InputsProbe readNationalStandardInputs(String emissionData) {
        if (emissionData == null || emissionData.isBlank()) {
            return InputsProbe.missing();
        }
        try {
            JsonNode inputs = objectMapper.readTree(emissionData).path("nationalStandardInputs");
            return inputs.isObject() ? new InputsProbe(inputs, false) : InputsProbe.missing();
        } catch (Exception e) {
            log.warn("沿用上期：emissionData 不可解析，跳过该期次: {}", e.getMessage());
            return InputsProbe.broken();
        }
    }

    /**
     * 从 {@code nationalStandardInputs} 组装稳定参数；一个稳定值都没有时返回 null。
     *
     * <p>返回 null 意味着「这一期不可沿用」，调用方应继续向前回溯。</p>
     *
     * <p><b>没有 {@code templateType} 一律返回 null（REQ-S5-03 / T-21-08）：</b>
     * 两数报告的 {@code nationalStandardInputs} 只放因子出处三要素，没有
     * {@code templateType}。那三个键里 {@code gridEmissionFactor} 恰好是
     * {@link #PRIOR_PERIOD_PLAIN_KEYS} 的一项，因此不加这道闸门就会「提取成功」并返回
     * 一个只剩电网因子的参数集——前端据此展示「已沿用上期参数」，而 25 项里绝大多数为空。
     * 闸门放在最前而不是「提取后再判空」：先提取再丢弃会白白算一遍反算值，
     * 也让「两数报告不可沿用」这个事实在代码里不可见。</p>
     *
     * <p>键的写入顺序固定为「每个煤种先 CarbonPercent 再 NcvKjPerKg」，与 {@code must_haves}
     * 里列出的键序一致——测试逐字断言过这个顺序，避免后续新增键时顺序随机漂移。</p>
     */
    private ParsedPriorParams extractPriorPeriodParams(JsonNode inputs) {
        String templateType = inputs.path("templateType").asText(null);
        // 两数报告（无 templateType）不适用国标参数模板：绝不允许把单独的 gridEmissionFactor
        // 包装成「成功沿用的参数集」返回（T-21-08）。
        if (templateType == null || templateType.isBlank()) {
            return null;
        }
        Map<String, BigDecimal> params = new LinkedHashMap<>();
        List<String> derivedKeys = new ArrayList<>();

        for (String prefix : PRIOR_PERIOD_FUEL_PREFIXES) {
            BigDecimal cc = decimalOrNull(inputs, prefix + "Cc");
            BigDecimal ncv = decimalOrNull(inputs, prefix + "Ncv");
            // 含碳量只能反算：持久化的 *Cc 是 tC/TJ，界面要的是百分数（与
            // gbTable1.deriveCarbonContent 的 C×1e6/NCV/100 互逆）。
            // 只有 cc 与 ncv 同时可用才反算，否则跳过该键——绝不写 0 或猜一个值。
            if (cc != null && ncv != null && ncv.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal percent = cc.multiply(ncv)
                        .divide(BigDecimal.valueOf(10000), 2, java.math.RoundingMode.HALF_UP);
                params.put(prefix + "CarbonPercent", percent);
                derivedKeys.add(prefix + "CarbonPercent");
            }
            // 发热量是化验单原值，可原样沿用（kJ/kg，量纲无歧义）
            if (ncv != null) {
                params.put(prefix + "NcvKjPerKg", ncv);
            }
        }

        for (String key : PRIOR_PERIOD_PLAIN_KEYS) {
            BigDecimal value = decimalOrNull(inputs, key);
            if (value != null) {
                params.put(key, value);
            }
        }

        if (params.isEmpty()) {
            return null;
        }
        return new ParsedPriorParams(templateType, params, List.copyOf(derivedKeys));
    }

    /** 读一个数值键；缺失 / null / 非数值一律返回 null（不把 0 当成「有值」） */
    private static BigDecimal decimalOrNull(JsonNode parent, String key) {
        JsonNode node = parent.path(key);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        String text = node.asText("").trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Transactional
    public CarbonReportResponse certifyReport(JwtUserDetails currentUser, ReviewRequest request) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(request.getReportId())
                .orElseThrow(() -> CarbonException.reportNotFound(request.getReportId()));

        ReportStatusEnum status = ReportStatusEnum.fromCode(report.getStatus());
        // 方案 A 后本端点的定位：审核通过已自动上链，此处仅承担
        // ① 幂等补救（自动上链失败时重试）② 审核后驳回的合规追偿。
        if (status != ReportStatusEnum.APPROVED && status != ReportStatusEnum.ON_CHAIN) {
            throw CarbonException.submitFailed(CERTIFY_STATUS_INVALID);
        }
        if (!isCertificationDecision(request.getReviewResult())) {
            throw CarbonException.submitFailed(CERTIFY_DECISION_INVALID);
        }

        if (Objects.equals(request.getReviewResult(), ReportStatusEnum.ON_CHAIN.getCode())) {
            if (status == ReportStatusEnum.ON_CHAIN) {
                // 幂等：已上链的报告重复调用不应重复加分/重复提交链上交易
                log.info("Report {} already on-chain, idempotent skip", report.getReportNo());
                // 但配额可能因上次发放失败而缺席——此时补发，而不是空退。
                // 这正是「上链失败→certify 补救」这条链的最后一环：不补这一步，
                // 计划里承诺的"补救后配额会发"就是空头支票。
                if (quotaAllocationEnabled) {
                    issueCoinQuietly(report, currentUser.getUserId());
                }
                return toResponse(report);
            }
            // 与 reviewReport 一致：配额前置校验必须在副作用（含上链）之前
            if (quotaAllocationEnabled) {
                quotaAllocationService.validatePrerequisites(report);
                assertBenchmarkAvailable(report);
            }
            applyApprovedReportSideEffects(report, currentUser.getUserId());
            report.setStatus(ReportStatusEnum.ON_CHAIN.getCode());
            // 补救上链成功后才发放配额（与 reviewReport 的主路径同源）
            if (quotaAllocationEnabled) {
                issueCoinQuietly(report, currentUser.getUserId());
            }
        } else {
            // 注意：本分支**刻意不写 report_review_history**（D-22-01 / D-22-11）。
            //
            // 追偿驳回是「审核之后的资产纠偏」（报告已经过审、已上链，此处只是撤回
            // 其合规效力），不是一次送审轮次事件。写进去会让 round_no 与「送审序」
            // 脱钩：详情页的「第 N 次审核」按 round_no 显示，而这份报告实际只被
            // 送审过 N-1 次，审核员会以为有一轮记录缺失。
            // 驳回后重新送审的轮次，应由企业重新 submit、审核员再次 review 产生。
            if (request.getReviewComment() != null && !request.getReviewComment().isBlank()) {
                String sanitizedComment = CommonUtils.sanitizeHtml(CommonUtils.sanitizeInput(request.getReviewComment()));
                report.setReviewComment(mergeCertificationComment(report.getReviewComment(), sanitizedComment));
            }
            report.setStatus(ReportStatusEnum.REJECTED.getCode());
            report.setBlockchainTxHash(null);
            report.setOnChainAt(null);
            Long operatorId = currentUser == null ? null : currentUser.getUserId();
            markChainRecordRejected(report.getId(), operatorId);
            // 原生需求 03-项目详细方案 D3.2 规定：认证不通过退回，系统自动扣除该企业一定信誉分
            applyRejectedReportSideEffects(report, operatorId, Boolean.TRUE);
        }

        report = carbonReportRepository.save(report);
        log.info("Carbon report certified: {} -> status={}", report.getReportNo(), report.getStatus());
        return toResponse(report);
    }

    /**
     * 批量认证通过并上链或批量驳回
     */
    @Transactional
    public BatchCertifyResponse batchCertifyReports(JwtUserDetails currentUser, BatchCertifyRequest request) {
        if (request.getReportIds() == null || request.getReportIds().isEmpty()) {
            return BatchCertifyResponse.builder()
                    .totalCount(0)
                    .successCount(0)
                    .failureCount(0)
                    .successReportIds(java.util.Collections.emptyList())
                    .errorMessages(java.util.Collections.emptyList())
                    .build();
        }

        int successCount = 0;
        int failureCount = 0;
        List<Long> successIds = new ArrayList<>();
        List<String> errorMessages = new ArrayList<>();

        for (Long reportId : request.getReportIds()) {
            try {
                ReviewRequest singleReq = ReviewRequest.builder()
                        .reportId(reportId)
                        .reviewResult(request.getReviewResult())
                        .reviewComment(request.getReviewComment())
                        .build();
                certifyReport(currentUser, singleReq);
                successCount++;
                successIds.add(reportId);
            } catch (Exception e) {
                failureCount++;
                String err = "报告ID " + reportId + " 认证失败: " + e.getMessage();
                log.warn(err, e);
                errorMessages.add(err);
            }
        }

        log.info("Batch certify finished by user {}: total={}, success={}, failed={}",
                currentUser.getUserId(), request.getReportIds().size(), successCount, failureCount);

        return BatchCertifyResponse.builder()
                .totalCount(request.getReportIds().size())
                .successCount(successCount)
                .failureCount(failureCount)
                .successReportIds(successIds)
                .errorMessages(errorMessages)
                .build();
    }

    /**
     * 报告详情（2 参）——不带链上履历，行为与 Phase 22 之前完全一致。
     *
     * <p>保留这个重载是为了让所有既有调用方（前端 {@code getReport(id)}、
     * {@code AuditList.loadReportDetail}、其它服务）继续编译且不产生任何 Fabric 调用。
     * 签名不能删：删掉会让几十处调用点同时变红，而它们本来就不需要履历。</p>
     */
    @Transactional(readOnly = true)
    public CarbonReportResponse getReport(JwtUserDetails currentUser, Long reportId) {
        return getReport(currentUser, reportId, false);
    }

    /**
     * 报告详情（3 参）：{@code includeChainHistory=true} 时额外读回链上全部版本。
     *
     * <p><b>方法体在这里，不在 2 参版本里：</b>22-02 的 {@code enrichReviewScreenFields}
     * 必须在这条路径上执行——审核弹窗与详情页都靠它拿 {@code lastReviewRound} /
     * {@code dataSource} / {@code priorEmission}。若把它留在 2 参版本里，控制器走 3 参
     * 路径时这些字段全部丢失，{@code CarbonReviewScreenDtoTest} 会红。</p>
     *
     * <p><b>履历失败不阻断详情（T-22-14 的取舍）：</b>链码抖动时捕获 {@code BlockchainException}、
     * 记 warn、把 {@code chainVersions} 留 null。履历是辅助信息，不能让一次 Fabric 不可用
     * 导致企业看不到自己的报告。前端把 null 渲染成 error 态 + 刷新按钮，
     * 与「空列表 = 链上确实没有版本」区分开（T-22-16）。</p>
     *
     * <p><b>只有 true 才访问链码：</b>未展开折叠区时不得打 Fabric——这是
     * {@code verify(port, never()).queryReportHistory(...)} 那条用例要守的东西。</p>
     */
    @Transactional(readOnly = true)
    public CarbonReportResponse getReport(JwtUserDetails currentUser, Long reportId, boolean includeChainHistory) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> CarbonException.reportNotFound(reportId));
        assertEnterpriseOwnsReport(currentUser, report, "无权查看其他企业的碳报告");
        // 与接口文档契约一致：详情响应携带验签结果（无签名 → null）与命中钥（AC-1）
        CarbonReportResponse response = toResponseWithSignature(report, verifyReportSignatureDetail(report));
        // 强度评估只在这里做（单条，一次查库）。列表路径 toResponse 刻意不查（N+1）。
        enrichIntensity(response, report);
        // 审核一屏的只读事实：来源声明 / 因子年度与出处 / 净购电量与因子 / 上期 / 轮次。
        // 同样只走单条路径——列表页不需要来源声明，每行解析一次载荷只会拖慢翻页。
        enrichReviewScreenFields(response, report);
        if (includeChainHistory) {
            try {
                // 复用上面已加载并已做过归属校验的实体，不再二次查库、二次校验。
                // 键（reportNo + id）在这里解析后交给适配器；服务层不猜链上键。
                response.setChainVersions(chainHistoryOf(report));
            } catch (BlockchainException e) {
                // 履历是辅助信息：一次 Fabric 抖动不该让企业看不到自己的报告。
                // chainVersions 留 null（≠ 空列表），前端据此渲染 error 态 + 刷新按钮。
                log.warn("Chain history unavailable for report {}: {}", reportId, e.getMessage());
            }
        }
        return response;
    }

    /**
     * 读回某报告的链上全部版本，**按「最新在前」返回**（REQ-S4-05 / D-22-05）。
     *
     * <p><b>为什么挂在详情端点而不放宽 {@code /blockchain/report/{id}}：</b>那个端点的
     * {@code @PreAuthorize} 明确排除 ENTERPRISE（{@code BlockchainControllerTest} 逐字断言），
     * 而详情页是 ENTERPRISE-only 路由。放宽它会打开一条企业可读全平台链上记录的缝，
     * 属于 CR-01 划出的安全边界。所以走详情端点的可选参数，鉴权与归属校验一次到位。</p>
     *
     * <p><b>归属校验在这里再做一次</b>，而不是只靠调用方：本方法是 public 的，
     * 将来别的入口调用它时不能默认「上游已经查过」。重复一次
     * {@code findByIdAndDeletedFalse} 的代价是一次主键查询，
     * 换的是这条读取路径不可能被跨企业消费（T-22-13）。</p>
     *
     * <p><b>端口异常不吞成空列表：</b>空列表的语义是「链上确实没有版本」。
     * 把「读不到」也归一成空列表，前端就会把 Fabric 掉线渲染成中性的「暂无版本记录」——
     * 那正是 T-22-16 声称要消除的混同。</p>
     *
     * <p><b>Phase 22 读回键修正：</b>改前这里直接调 {@code queryReportHistory(reportId)}，
     * 只读数字键；而写侧已改按 reportNo 写，于是详情页与对账在真实环境里
     * 「链上明明有版本，却显示链上查无 / 只有 1 版」。改后传
     * {@link ReportLedgerRef}（id + reportNo），由适配器同时查 reportNo 键与数字键、
     * 按链上 reportNo 过滤身份并归并——见 {@link #chainHistoryOf(CarbonReport)}。</p>
     *
     * @param currentUser 当前用户（企业用户仅限本企业）
     * @param reportId 报告 ID
     * @return 全部版本，最新在前；链上无版本时为空列表（非 null）
     * @throws com.oaiss.chain.exception.BlockchainException 链码不可用时冒泡
     */
    @Transactional(readOnly = true)
    public List<ChainReportVersionDto> getReportChainHistory(JwtUserDetails currentUser, Long reportId) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> CarbonException.reportNotFound(reportId));
        assertEnterpriseOwnsReport(currentUser, report, "无权查看其他企业碳报告的链上履历");

        return chainHistoryOf(report);
    }

    /**
     * 已加载报告 → 链上履历（最新在前）。详情路径与 {@link #getReportChainHistory} 共用。
     *
     * <p>抽出来的理由不只是去重：详情路径已经查过库、也已经做过归属校验，
     * 再调 {@code getReportChainHistory} 会二次查库 + 二次校验（同一请求两次主键查询）。
     * 更重要的是键必须在这里一次解析——{@code reportId} 只是数据库地址，
     * 链上身份是 {@code (id, reportNo)} 这一对。</p>
     *
     * <p>顺序：适配器返回账本顺序（旧 → 新），本方法反转成「最新在前」的展示契约；
     * 空列表＝「链上确实没有」，异常＝「读不到」，两者<b>不</b>互相归一。
     * 端口返回 {@code null} 按契约违约处理（抛错），不降级成空列表。</p>
     */
    private List<ChainReportVersionDto> chainHistoryOf(CarbonReport report) {
        List<ChainReportVersionDto> ledgerOrder = blockchainService.queryReportHistory(
                ReportLedgerRef.of(report.getId(), report.getReportNo()));
        // 端口契约第 3 条（BlockchainServicePort#queryReportHistory）：null 在这一层只表示
        // 「调用失败」，而调用失败以异常表达；空列表才是「链上确实一个版本都没有」。
        // 所以 null 绝不能与空列表归一：归一之后，任何一个未来实现返回 null，
        // 前端都会把它渲染成中性的「链上暂无版本记录」——正是 T-22-16 要消除的混同。
        // 这是一条 fail-closed 的防御分支：宁可给一个可定位的 500，也不要一句假的「没有」。
        if (ledgerOrder == null) {
            throw BlockchainException.chaincodeInvokeFailed("QueryReportHistory",
                    "端口返回 null，违反「读不到必须以异常表达」的契约，不得归一为空列表");
        }
        if (ledgerOrder.isEmpty()) {
            return List.of();
        }
        List<ChainReportVersionDto> newestFirst = new ArrayList<>(ledgerOrder);
        java.util.Collections.reverse(newestFirst);
        return newestFirst;
    }

    /**
     * 按数据库报告 ID 读回链上最新一版原始快照（{@code GET /blockchain/report/{id}} 的服务端半边）。
     *
     * <p><b>改前用户看到什么：</b>该端点在 Phase 22 写侧切键之后只查数字键，于是新建/重提过的
     * 报告快照读成 {@code data:null}（表现为「链上无此记录」），而链上其实有该报告的版本；
     * ids 6/7/8/12/13 这类只在数字键下有版本的存量报告反而能读到。
     * <b>改后：</b>链路是「请求 ID → 库内实体 → (id, reportNo) → 适配器跨键读取」，
     * 与详情页履历、对账用同一套身份与归并规则，因此三处对「最新一版」的答案一致。</p>
     *
     * <p><b>鉴权面不变：</b>调用者仍只能按数字 ID 寻址，reportNo 由服务端解析，
     * 不接受客户端传链上键。归属校验复用 {@link #assertEnterpriseOwnsReport}
     * （审阅角色可跨企业；企业角色仅限本企业——端点本身的 {@code @PreAuthorize}
     * 仍是 ADMIN/REVIEWER/THIRD_PARTY，未放宽）。</p>
     *
     * <p><b>两种「没有」必须可分辨（判据 4(b)）：</b></p>
     * <ol>
     *   <li><b>库内无此报告</b> → 抛 {@code REPORT_NOT_FOUND}（与 {@code GET /carbon/reports/{id}}
     *       同一语义）。理由：链上身份是 {@code (id, reportNo)} 这一对，库里没有这个 ID
     *       就不存在任何「可归属」的期望值，链条根本无从判定——这不是「链上查无」，
     *       而是被寻址的对象不存在。此前两种「没有」都返回 {@code data:null}，
     *       监管无法区分「这份报告从没上链」与「这个 ID 根本不存在」。</li>
     *   <li><b>库内有报告、链上无可归属版本</b> → 返回 {@code null}，由控制器给出
     *       明确的「链上无该报告的存证版本」文案（200 + data:null，不是 404）。</li>
     * </ol>
     *
     * @param currentUser 当前用户
     * @param reportId 数据库报告 ID
     * @return 链上快照 JSON 原文；库内有报告但链上无可归属版本时为 {@code null}
     * @throws CarbonException 库内无此报告（REPORT_NOT_FOUND）
     */
    @Transactional(readOnly = true)
    public String getReportChainSnapshot(JwtUserDetails currentUser, Long reportId) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> CarbonException.reportNotFound(reportId));
        assertEnterpriseOwnsReport(currentUser, report, "无权查看其他企业碳报告的链上快照");
        return blockchainService.queryReportSnapshot(
                ReportLedgerRef.of(report.getId(), report.getReportNo()));
    }

    /**
     * 企业用户只能操作本企业报告；核查员/管理员/监管等审阅角色可跨企业访问（业务需要）。
     *
     * <p>此前详情与删除端点缺少归属校验，任何企业都能按 ID 读取甚至删除他人报告（水平越权）。</p>
     */
    private void assertEnterpriseOwnsReport(JwtUserDetails currentUser, CarbonReport report, String denyMessage) {
        List<String> roles = currentUser == null ? null : currentUser.getRoles();
        boolean enterpriseOnly = roles != null
                && roles.contains("ENTERPRISE")
                && !roles.contains("ADMIN");
        if (!enterpriseOnly) {
            return;
        }
        Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> AuthorizationException.permissionDenied("当前用户未关联企业"));
        if (!enterprise.getId().equals(report.getEnterpriseId())) {
            throw AuthorizationException.permissionDenied(denyMessage);
        }
    }

    public Page<CarbonReportResponse> listReports(JwtUserDetails currentUser, Long enterpriseId, Integer status, String keyword, Integer page, Integer size) {
        // 多租户隔离防护：全平台报告列表接口仅供管理端、审核员与监管机构访问，企业用户不可越权检索全网报告
        if (currentUser != null && currentUser.isEnterprise() && !currentUser.isAdmin()) {
            throw new BusinessException(ErrorCode.PERMISSION_DENIED, "无权限查询所有报告");
        }

        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<CarbonReport> reports = carbonReportRepository.search(enterpriseId, status, keyword, pageable);
        return reports.map(this::toResponse);
    }

    public Page<CarbonReportResponse> listReports(Long enterpriseId, Integer status, String keyword, Integer page, Integer size) {
        return listReports(null, enterpriseId, status, keyword, page, size);
    }

    public Page<CarbonReportResponse> listMyReports(
            JwtUserDetails currentUser,
            Integer status,
            String title,
            String accountingPeriod,
            Integer page,
            Integer size) {
        Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> CarbonException.submitFailed(ENTERPRISE_NOT_FOUND));

        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        String normalizedTitle = normalizeFilter(title);
        String normalizedAccountingPeriod = normalizeFilter(accountingPeriod);
        Page<CarbonReport> reports = carbonReportRepository.searchMyReports(
                enterprise.getId(),
                status,
                normalizedTitle,
                normalizedAccountingPeriod,
                pageable);
        return reports.map(this::toResponse);
    }

    /**
     * 统计登录企业自身的「待办」报告数（工作台卡片 ②，D-16-02）。
     *
     * <p><b>待办口径</b> = {@link ReportStatusEnum#isSubmittable()}（DRAFT + REJECTED）。
     * 业务含义是「需要企业自己做点什么的报告」：草稿要写完提交，被驳回要改完重提。
     * 状态码由枚举逐项取出，不写字面量 {@code 0/4}。</p>
     *
     * <p><b>租户安全（T-16-01，high）</b>：方法签名只有 {@code JwtUserDetails}——
     * 没有 {@code enterpriseId} 参数，也没有报告 ID。企业 ID 完全由
     * {@code findByUserId(currentUser.getUserId())} 派生，因此「读到别家企业的待办数」
     * 在签名层面就不可能，不依赖任何入参校验。控制器侧同样刻意不声明
     * {@code @RequestParam}（见 {@code CarbonController#countMyTodoReports}）。</p>
     *
     * <p><b>为什么两次查询而不是一次 + 一次</b>：草稿与驳回要分别展示（用户要知道
     * 是起草还是修订），所以两次单状态计数是必需的最小查询数；总数由两者相加得出，
     * 而不是再发第三次 {@code statuses} 合并查询——「待办 = 草稿 + 驳回」在代码里
     * 就是字面可见的加法，与 D-16-02 的定义一一对应。</p>
     *
     * <p><b>无关联企业时抛异常而不是返回 0</b>：返回 0 等于告诉用户「你没有待办」，
     * 而真相是「查不到你是谁」。工作台会把异常表现为 {@code —}（无数据），
     * 不会伪装成「0 件待办」让用户放弃当期填报（诚信风险，见威胁表）。</p>
     *
     * @param currentUser 当前登录用户（唯一入参；企业身份由服务端派生）
     * @return 待办总数与草稿/驳回拆分
     */
    public MyTodoCountResponse countMyTodoReports(JwtUserDetails currentUser) {
        Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> CarbonException.submitFailed(ENTERPRISE_NOT_FOUND));

        Long enterpriseId = enterprise.getId();
        long draftCount = carbonReportRepository.countByEnterpriseIdAndStatusInAndDeletedFalse(
                enterpriseId, List.of(ReportStatusEnum.DRAFT.getCode()));
        long rejectedCount = carbonReportRepository.countByEnterpriseIdAndStatusInAndDeletedFalse(
                enterpriseId, List.of(ReportStatusEnum.REJECTED.getCode()));

        return MyTodoCountResponse.builder()
                .count(draftCount + rejectedCount)
                .draftCount(draftCount)
                .rejectedCount(rejectedCount)
                .build();
    }

    @Transactional
    public void deleteReport(JwtUserDetails currentUser, Long reportId) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> CarbonException.reportNotFound(reportId));

        assertEnterpriseOwnsReport(currentUser, report, "无权删除其他企业的碳报告");

        if (ReportStatusEnum.fromCode(report.getStatus()) != ReportStatusEnum.DRAFT) {
            throw CarbonException.reportAlreadySubmitted(reportId);
        }

        report.setDeleted(true);
        carbonReportRepository.save(report);
        log.info("Carbon report deleted: {}", report.getReportNo());
    }

    /**
     * 修改报告（D13）：被驳回或草稿状态的报告可由所属企业编辑后重新提交。
     *
     * <p>历史缺陷：后端 `isSubmittable()` 允许 REJECTED 重提，但没有任何编辑端点，
     * 界面也没有入口——被驳回的报告在客户端是死胡同（库内曾有 10 份卡住）。
     * 用户唯一出路是删除重建，附件、编号、审计链全部丢失。</p>
     *
     * <p>安全边界：仅 ENTERPRISE 本人、仅 DRAFT/REJECTED、必须归属校验。
     * 修改后重算四个结果列，签名会因内容变化而失效——提交时会重新签名。</p>
     */
    @Transactional
    public CarbonReportResponse updateReport(JwtUserDetails currentUser, Long reportId,
                                             CarbonReportRequest request) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> CarbonException.reportNotFound(reportId));

        assertEnterpriseOwnsReport(currentUser, report, "无权修改其他企业的碳报告");

        ReportStatusEnum status = ReportStatusEnum.fromCode(report.getStatus());
        if (!status.isEditable()) {
            throw CarbonException.reportAlreadySubmitted(reportId);
        }

        report.setTitle(CommonUtils.sanitizeHtml(CommonUtils.sanitizeInput(request.getTitle())));
        report.setAccountingPeriod(request.getAccountingPeriod());
        report.setReportType(request.getReportType());
        report.setEmissionData(request.getEmissionData());
        report.setCalculationMethod(request.getCalculationMethod());
        if (request.getAttachments() != null) {
            report.setAttachments(request.getAttachments());
        }
        // 与 createReport 走同一份映射：漏掉这里会让「改过的发电量/机组类型」不生效，
        // 审核时仍按旧值算配额——而签名已经覆盖了新内容，看不出任何异常。
        applyQuotaBasis(report, request);

        // 改周期同样要查重：把 2026-Q1 改成 2026-Q2 而后者已有一份报告时，
        // 唯一键会在 save 时抛出 500。这里提前给可读提示。
        // 注意要排除自己——否则「只改标题、不动周期」会被自己的记录判为重复。
        assertPeriodNotDuplicatedExcluding(report, report.getId());

        // 内容变了，四列必须重算，旧签名必然失效（它覆盖的是旧 emissionData）。
        //
        // 安全要点（D13 引入的风险）：
        // 不能简单置 null 了事——审核侧的 verifyReportSignature 对「无签名」返回 null
        // 并放行（为兼容存量无密钥企业），于是「编辑 → 签名丢失 → 无签名过审 → 上链」
        // 会成为一条绕过数字签名的通道。
        //
        // 这里改为：清空旧签名，同时在提交时必须重新签名（见 submitReport 的
        // requireFreshSignature 判断）。企业若已无可用密钥，提交会被明确拒绝，
        // 而不是静默产出一份无签名报告。
        //
        // 量级校验与 createReport 同一位置：在重算四列之前，越量级的值不参与求和。
        assertMagnitudeInRange(request.getEmissionData());
        calculateEmissions(report);

        // 旧签名覆盖的是旧 emissionData，内容一变必然失效，先清空。
        // keyId 必须一起清：它回答的是「这份签名是谁产生的」，签名没了它就无意义，
        // 留着会让下一轮验签拿一把本次签名无关的钥当快路径提示。
        report.setSignatureData(null);
        report.setSignatureKeyId(null);

        // 立刻用企业私钥重签——**而不是**把「签名」这件事留到 submit。
        // 理由：留到 submit 的话，一份从未签名的新草稿与一份「编辑后签名丢失」的草稿
        // 在库里看起来完全一样，无法区分，只能靠状态猜（REJECTED 才严格）。
        // 在编辑点就重签，能让「被编辑过的报告一定带新签名」成为库内可见事实。
        boolean resigned = signReportStrict(report, currentUser.getUserId());
        if (!resigned) {
            throw CarbonException.submitFailed(
                    "保存修改需重新数字签名，但当前账号没有可用密钥。"
                            + "请先在【个人中心-数字签名】生成或恢复密钥后再修改报告");
        }

        report = carbonReportRepository.save(report);
        log.info("Carbon report updated and re-signed: {} by user {}",
                report.getReportNo(), currentUser.getUsername());
        return toResponse(report);
    }

    /** BigDecimal 转字符串，null 保持 null（链码侧会再转空串）。 */
    private static String stringify(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }

    private void calculateEmissions(CarbonReport report) {
        BigDecimal[] totals = parseEmissionTotals(report.getEmissionData());
        report.setScope1Emission(totals[0]);
        report.setScope2Emission(totals[1]);
        report.setScope3Emission(totals[2]);
        report.setTotalEmission(totals[3]);
    }

    /**
     * 审核通过后的副作用：上链 → 加信用分 → 评级。
     *
     * <p><b>顺序至关重要（D17）</b>：历史实现先加分与评级、最后才上链。
     * 上链抛异常时分数已经发出，而 {@code /carbon/certify} 补救成功后会再执行一遍，
     * 导致同一份报告被加两次分（+10 而非 +5）。</p>
     *
     * <p>现在的约束是：<b>只有真正上链成功（txHash 非空）才发放奖励</b>。
     * 未存证的报告不该获得信用分与评级——这是「数据受限」与「可信存证」的底线。</p>
     *
     * @throws RuntimeException 上链失败时抛出，调用方据此保持 APPROVED 状态等待补救
     */
    private void applyApprovedReportSideEffects(CarbonReport report, Long operatorUserId) {
        Long enterpriseId = report.getEnterpriseId();

        // 第一步：先上链。失败则直接抛出，后续奖励一概不发。
        // D15：存证**完整快照**（企业归属 / 周期 / 总量 / 三范围 / 签名 / 原文明细）。
        // v1 只传 emissionData 原文且链码 EnterpriseID 从未赋值，
        // 链上无法回答「这份报告属于哪家企业」——存证不能独立验证主体。
        // 过程排放从原文明细里取出并单独上链：总量含这三项，只存三范围会让链上对不上账。
        BigDecimal[] process = EmissionDataValidator.parseProcessEmissions(
                report.getEmissionData(), objectMapper);
        CarbonReportSnapshot snapshot = CarbonReportSnapshot.builder()
                .reportId(report.getId())
                .enterpriseId(report.getEnterpriseId())
                .reportNo(report.getReportNo())
                .accountingPeriod(report.getAccountingPeriod())
                .totalEmission(stringify(report.getTotalEmission()))
                .scope1Emission(stringify(report.getScope1Emission()))
                .scope2Emission(stringify(report.getScope2Emission()))
                .scope3Emission(stringify(report.getScope3Emission()))
                .desulfEmission(stringify(process[0]))
                .transmissionLossEmission(stringify(process[1]))
                .sf6Emission(stringify(process[2]))
                .signature(report.getSignatureData())
                .data(report.getEmissionData())
                // 配额依据一并留痕：事后要能回答「这份报告为什么发了这么多吨」。
                // 注意这几个字段**不进入链上参数**（链码签名固定），
                // 只是让 DB 侧快照可解释。见 CarbonReportSnapshot 的说明。
                //
                // 不放 quotaAllocatedAmount：快照在上链**之前**构建，那一刻配额还没发，
                // 该字段必然恒为 null——放一个永远取不到值的字段比不放更误导。
                .outputQuantity(stringify(report.getOutputQuantity()))
                .outputUnit(report.getOutputUnit())
                .unitType(report.getUnitType())
                .build();
        String txHash = blockchainService.commitReportSnapshot(snapshot);
        if (txHash == null || txHash.isBlank()) {
            throw new IllegalStateException("上链未返回有效交易哈希，报告 " + report.getReportNo() + " 暂不发放奖励");
        }
        report.setBlockchainTxHash(txHash);
        report.setOnChainAt(LocalDateTime.now());

        // 第一步半：写链上存证记录（REQ-D4-04 / T-18-21）。
        //
        // ⚠ **顺序约束，不得移动**：本调用必须紧跟在哈希赋值之后、且在任何可能抛异常的
        // 副作用（信用分、年度评级）之前。
        //   · 放在最靠前 → 「有 chain_record」⟺「主表哈希已赋值」，两者同生；
        //     若本方法写失败，异常冒泡到 autoCommitToChain 的 catch，
        //     哈希被清空、本行随事务回滚，两边同时为空。
        //   · 挪到末尾（例如"整理代码"时合并到评级之后）→ 评级抛异常时
        //     chain_record 已落库而主表哈希被 catch 清空，产生单边状态。
        // autoCommitToChain 的 catch 另有对称清理（clearChainRecordQuietly）兜住
        // 「本行已写、后续副作用失败」这一半。
        upsertChainRecord(report.getId(), txHash, operatorUserId);

        // 第二步：上链确认后才加信用分
        creditScoreService.addBonusPoints(
                enterpriseId,
                5,
                MessageUtils.getMessage("credit.event.report.certified"),
                operatorUserId);

        // 第三步：评级
        String ratingYear = extractYear(report.getAccountingPeriod());
        // D10：按**年度汇总**重算，而不是用「这一份报告的排放量」覆盖写。
        // 历史实现在同年多份报告时只有最后一份生效，「年度评级」名不副实。
        emissionRatingService.recalculateYearlyRating(enterpriseId, ratingYear, operatorUserId);
    }

    /**
     * 从核算周期取四位年份（AC-22）。
     *
     * <p><b>为什么不直接 {@code substring(0, 4)}</b>：那样对 {@code Q4-2026}
     * 会得到 {@code Q4-2}，随后被写进年度评级表——不报错、不告警，
     * 只是那一年的评级从此再也算不进去。静默算错比明确报错危险得多。
     *
     * <p>从字符串中找**第一个**形如 19xx/20xx 的四位数字：这样
     * {@code 2026-Q1}、{@code 2026}、{@code 2024-01-15} 都能取到正确年度；
     * {@code Q4-2026} 也能靠搜索而非截断取到 2026。
     * 解析不出来时退回当前年度并留日志，不让审核因为周期格式而失败。
     */
    static String extractYear(String accountingPeriod) {
        if (accountingPeriod == null || accountingPeriod.isBlank()) {
            return String.valueOf(LocalDateTime.now().getYear());
        }
        java.util.regex.Matcher m = YEAR_PATTERN.matcher(accountingPeriod);
        if (m.find()) {
            int year = Integer.parseInt(m.group());
            // 越界值多半是数据录入错误，采纳会让评级表里出现 9999 年这种行
            if (year >= 2000 && year <= 2100) {
                return String.valueOf(year);
            }
        }
        log.warn("核算周期无法解析出年度，退回当前年度: '{}'", accountingPeriod);
        return String.valueOf(LocalDateTime.now().getYear());
    }

    private boolean isReviewerDecision(Integer decision) {
        return decision != null
                && (decision.equals(ReportStatusEnum.APPROVED.getCode())
                || decision.equals(ReportStatusEnum.REJECTED.getCode()));
    }

    private boolean isCertificationDecision(Integer decision) {
        return decision != null
                && (decision.equals(ReportStatusEnum.ON_CHAIN.getCode())
                || decision.equals(ReportStatusEnum.REJECTED.getCode()));
    }

    private String mergeCertificationComment(String existingComment, String certificationComment) {
        if (existingComment == null || existingComment.isBlank()) {
            return CERTIFICATION_COMMENT_PREFIX + certificationComment;
        }
        return existingComment + System.lineSeparator() + CERTIFICATION_COMMENT_PREFIX + certificationComment;
    }

    private String normalizeFilter(String value) {
        if (value == null) {
            return null;
        }

        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private BigDecimal[] parseEmissionTotals(String emissionData) {
        return EmissionDataValidator.validateAndParse(emissionData, objectMapper);
    }

    /**
     * 主路径不变量：范围一（化石燃料燃烧排放）必须大于 0（REQ-S1-02 / D-19-03）。
     *
     * <p><b>为什么这条不变量必须存在：</b>{@code EmissionDataValidator.calculateScopeTotal}
     * 对缺失键恒返回 {@link BigDecimal#ZERO}、<b>永不返回 null</b>。于是
     * {@code QuotaAllocationService.judge()} 里的 {@code scope1 == null → UNDETERMINED}
     * 是死代码，{@code 0} 会直接落进「全额盈余」分支——一份没有直接排放的报告
     * 会被判为「把配额全省下来了」，按全额发放碳币。这不是显示错误，是凭空铸币。
     *
     * <p><b>为什么只在这里拦、不改 {@code EmissionDataValidator}：</b>该工具类被
     * 计算器 / 导入 / 预览多条路径共用。在那一层一律拒绝 {@code scope1=0}
     * 会把「电网企业只有范围二」这类真实场景一起打死。不变量属于两个写入口。
     *
     * <p><b>为什么「缺失」与「0」同等拒绝：</b>两者语义相同（都没有直接排放），
     * 差别只在用户是怎么漏掉的。文案分开写是为了告诉他们改哪里，但错误码必须一致——
     * 前端按码分流，两套码会让同一件事出现两种界面反应。
     *
     * <p>错误码刻意用 {@code 3001}（提交失败）而不是 {@code 3003}（格式错误）或
     * {@code 3005}（越界）：载荷格式没问题、数值也没越界，是业务上不允许提交。
     *
     * @param scope1 由 {@code parseEmissionTotals} 解析出的范围一排放量
     * @throws CarbonException code=3001，文案含「范围一」与「大于 0」
     */
    private void assertScope1Positive(BigDecimal scope1) {
        if (scope1 != null && scope1.signum() > 0) {
            return;
        }
        if (scope1 == null) {
            throw CarbonException.submitFailed(
                    "未填写化石燃料燃烧排放量（范围一）；本系统要求范围一必须大于 0，"
                            + "否则审核通过后会按全额盈余发放配额");
        }
        throw CarbonException.submitFailed(
                "化石燃料燃烧排放量（范围一）填写为 0，不能创建或提交报告；"
                        + "本系统要求范围一必须大于 0");
    }

    /**
     * 对携带 {@code nationalStandardInputs} 的 {@code emissionData} 逐字段判量级（REQ-B-03）。
     *
     * <p><b>为什么不做在 {@code EmissionDataValidator}：</b>该工具类被上链快照等多处复用，
     * 把量级判定塞进去会波及全链路。量级校验作为落库前的独立步骤，顺序在
     * {@code validateAndParse} 之后、解析总量之前。</p>
     *
     * <p><b>覆盖边界（D-06）：</b>本方法只覆盖 {@code nationalStandardInputs}（模板产物与单据驱动产物）。
     * 结构化三列（{@code activity_data × emission_factor}）与计算器扁平标量路径没有该节点，
     * 直接跳过；它们由 <b>Phase 15 / REQ-P-08</b> 承接（详见
     * {@link com.oaiss.chain.excel.MagnitudeValidator} 的「覆盖边界（D-06）」一节）。</p>
     *
     * <p><b>为什么解析失败直接 return：</b>结构合法性由 {@code validateAndParse} 负责并给出
     * 更明确的错误；这里再报一次只会掩盖它的提示。</p>
     *
     * <p><b>为什么未知 templateType 要报错而不是跳过：</b>跳过等于让任意客户端用一个不认识
     * 的类型名绕过全部量级校验（T-13-34）。</p>
     *
     * @param emissionData 客户端提交的排放数据原文
     * @throws CarbonException 任一煤质键越出量级窗口（DATA_OUT_OF_RANGE，消息带字段名与区间），
     *                         或 {@code templateType} 缺失/非法（DATA_FORMAT_ERROR）
     */
    private void assertMagnitudeInRange(String emissionData) {
        if (emissionData == null || emissionData.isBlank()) {
            return;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(emissionData);
        } catch (Exception e) {
            // 结构错误由 validateAndParse 统一报，不在两处制造两种文案。
            return;
        }
        if (root == null || !root.isObject()) {
            return;
        }
        JsonNode inputs = root.get("nationalStandardInputs");
        if (inputs == null || !inputs.isObject()) {
            // 三列 / 计算器路径：本阶段不覆盖（D-06），承接方 Phase 15 / REQ-P-08。
            return;
        }

        // 缺 templateType 或取值非法都应由 fromCode 抛出可操作的 3003，不静默跳过。
        //
        // 但「没有 templateType」不等于「想绕过校验」（19-01 / T-19-03b）：
        // 两数载荷（scope1 + scope2 两个标量）按 D-19-01 / D-19-04 必须把因子三要素
        // （gridEmissionFactor / gridFactorYear / gridFactorSource）写进 nationalStandardInputs，
        // 而它不是任何国标模板的产物，**不该**伪造一个 templateType。
        // 若在这里无条件调 fromCode(null)，REQ-S1-01 的两数报告根本建不出来（3003 死锁）。
        //
        // 分流判据是「这个对象里有没有可判的量级字段」，不是「调用方像不像好人」：
        //   a) 显式给了非空白 templateType → 原路径，未知值照旧抛 3003（棘轮不变）；
        //   b) 没给 templateType，且对象里没有任何量级窗口键 → 无键可判，放行不构成绕过
        //      ——MagnitudeValidator 只遍历窗口表内的键，没有键时它本来就一条都判不出来；
        //   c) 没给 templateType，但带了煤质参数（rawCoalNcv 等）→ 仍走 fromCode(null) 抛 3003：
        //      「有可判的参数就必须说明模板类型」的原意保持不变，T-13-34 的绕过面没有被打开。
        String templateTypeCode = inputs.path("templateType").asText(null);
        if (templateTypeCode == null || templateTypeCode.isBlank()) {
            if (!hasAnyMagnitudeWindowKey(inputs)) {
                // 情形 b：无键可判。放行不是「跳过校验」，而是「本来就没有校验对象」。
                return;
            }
            // 情形 c：有可判的煤质参数，落到下面的 fromCode(null) 抛 3003。
        }
        TemplateType type = TemplateType.fromCode(templateTypeCode);
        List<String> violations = MagnitudeValidator.collectOutOfRangeFields(
                inputs, type, unitConversionService);
        if (!violations.isEmpty()) {
            // 3005 而非 3003：这不是格式问题，是数值量级问题。
            throw new CarbonException(ErrorCode.DATA_OUT_OF_RANGE,
                    "排放数据量级校验未通过：" + String.join("；", violations));
        }
    }

    /**
     * 判断 {@code nationalStandardInputs} 里是否出现了任何一张量级窗口表覆盖的键。
     *
     * <p><b>为什么按「窗口表键的并集」判：</b>键集合的唯一维护点是
     * {@link com.oaiss.chain.excel.TemplateFieldRegistry#magnitudeWindows(TemplateType)}。
     * 在这里另写一份字段清单，等于制造第二份真相源——将来窗口表增删一个键，
     * 这里的放行判据会静默失准（要么误拒合法载荷，要么放过需要校验的载荷）。
     *
     * <p><b>为什么键存在就判 true、不看值：</b>值为 0 或非数值时
     * {@code MagnitudeValidator} 也不判量级，但「填了 0」与「完全没提这个参数」
     * 是两种不同的申报意图。只要客户端提到了任何一个可判字段，就要求它说明模板类型；
     * 这只是要求一份说明，不会误杀合法数据。
     *
     * @param inputs 已确认为对象的 {@code nationalStandardInputs}
     * @return 存在任一量级窗口键时返回 true
     */
    private static boolean hasAnyMagnitudeWindowKey(JsonNode inputs) {
        for (TemplateType candidate : TemplateType.values()) {
            for (String windowKey : com.oaiss.chain.excel.TemplateFieldRegistry
                    .magnitudeWindows(candidate).keySet()) {
                if (inputs.has(windowKey)) {
                    return true;
                }
            }
        }
        return false;
    }

    private CarbonReportResponse toResponse(CarbonReport report) {
        String enterpriseName = null;
        String reviewerName = null;

        if (report.getEnterpriseId() != null) {
            enterpriseName = enterpriseRepository.findById(report.getEnterpriseId())
                    .map(Enterprise::getEnterpriseName)
                    .orElse(null);
        }
        if (report.getReviewerId() != null) {
            reviewerName = userRepository.findById(report.getReviewerId())
                    .map(User::getRealName)
                    .orElse(null);
        }

        String statusText = null;
        if (report.getStatus() != null) {
            statusText = ReportStatusEnum.fromCode(report.getStatus()).getDescription();
        }

        // 配额发放结果（只读透出）。判定是纯计算，不走查库——
        // toResponse 在列表页会被调用 N 次，任何额外查询都是 N+1。
        BigDecimal quotaAmount = report.getQuotaAllocatedAmount();
        BigDecimal quotaSurplusOrGap = null;
        String quotaJudgement = null;
        if (quotaAmount != null) {
            QuotaAllocationService.AllocationResult judged =
                    QuotaAllocationService.judge(quotaAmount, report.getScope1Emission(),
                            report.getId(), true);
            quotaSurplusOrGap = judged.getSurplusOrGap();
            quotaJudgement = judged.getJudgement().name();
        }

        return CarbonReportResponse.builder()
                .id(report.getId())
                .reportNo(report.getReportNo())
                .enterpriseId(report.getEnterpriseId())
                .enterpriseName(enterpriseName)
                .accountingPeriod(report.getAccountingPeriod())
                .title(report.getTitle())
                .reportType(report.getReportType())
                .emissionData(report.getEmissionData())
                .totalEmission(report.getTotalEmission())
                .scope1Emission(report.getScope1Emission())
                .scope2Emission(report.getScope2Emission())
                .scope3Emission(report.getScope3Emission())
                .calculationMethod(report.getCalculationMethod())
                .status(report.getStatus())
                .statusText(statusText)
                .reviewerId(report.getReviewerId())
                .reviewerName(reviewerName)
                .reviewComment(report.getReviewComment())
                .reviewedAt(report.getReviewedAt())
                .signatureData(report.getSignatureData())
                .blockchainTxHash(report.getBlockchainTxHash())
                .onChainAt(report.getOnChainAt())
                .chainMark(report.getChainMark())
                .chainMarkReason(report.getChainMarkReason())
                .chainMarkedAt(report.getChainMarkedAt())
                .attachments(report.getAttachments())
                .createdAt(report.getCreatedAt())
                .updatedAt(report.getUpdatedAt())
                .quotaAllocatedAmount(quotaAmount)
                .allocationState(report.getAllocationState())
                .quotaSurplusOrGap(quotaSurplusOrGap)
                .quotaJudgement(quotaJudgement)
                // 配额依据（实体字段，零额外查库）
                .outputQuantity(report.getOutputQuantity())
                .outputUnit(report.getOutputUnit())
                .unitType(report.getUnitType())
                .periodYear(report.getPeriodYear())
                .periodQuarter(report.getPeriodQuarter())
                // 强度评估**故意**不在列表路径做：toResponse 会被列表页调用 N 次，
                // 每条查一次 IndustryBenchmark 就是 N+1（T-15-41）。真正的评估入口
                // 只有 getReport（单条详情），由 enrichIntensity 后置填充。
                .intensityAssessable(false)
                .intensityTco2PerMwh(null)
                .intensityCode(EmissionIntensitySanity.CODE_NO_BENCHMARK)
                .intensityDetail(null)
                .build();
    }

    /**
     * 单条详情路径的强度后置填充（判据 6 第二半 / REQ-P-09）。
     *
     * <p><b>只允许 getReport 调用</b>：这里会查一次 {@code industry_benchmark}，
     * 放到列表路径就变成 N+1（T-15-41）。
     *
     * <p>基准值查询复用本类已有的 {@code industryBenchmarkRepository}，与
     * {@link #assertBenchmarkAvailable(CarbonReport)} 同一查法。<b>不得</b>改用
     * {@code IndustryBenchmarkService}：本类没有该字段，给构造器新增参数会让既有
     * {@code @InjectMocks} 测试注入 null（{@code @RequiredArgsConstructor} 生成的
     * 构造参数一旦多一个，Mockito 就会给未 mock 的那个塞 null）。
     *
     * <p>查不到基准值时不抛异常：审核员仍然可以审核，只是没有强度提示。
     */
    private void enrichIntensity(CarbonReportResponse response, CarbonReport report) {
        String unitType = report.getUnitType();
        Integer periodYear = report.getPeriodYear();

        // 先判「能不能算强度」，不能算就不查基准值——配额开关关闭时 outputQuantity
        // 常为空，此时查库纯属浪费（每打开一次详情就多一次无意义 SQL）。
        boolean intensityComputable = report.getTotalEmission() != null
                && report.getOutputQuantity() != null
                && report.getOutputQuantity().signum() > 0;

        BigDecimal benchmarkValue = null;
        if (intensityComputable && unitType != null && periodYear != null) {
            benchmarkValue = industryBenchmarkRepository
                    .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                            com.oaiss.chain.entity.IndustryBenchmark.INDUSTRY_POWER,
                            unitType, periodYear,
                            com.oaiss.chain.entity.IndustryBenchmark.KIND_GENERATION)
                    .map(com.oaiss.chain.entity.IndustryBenchmark::getBenchmarkValue)
                    .orElse(null);
        }

        EmissionIntensitySanity.Assessment assessment = EmissionIntensitySanity.assess(
                report.getTotalEmission(), report.getOutputQuantity(), benchmarkValue);

        response.setIntensityAssessable(assessment.assessable());
        response.setIntensityTco2PerMwh(assessment.intensity());
        response.setIntensityCode(assessment.code());
        response.setIntensityDetail(assessment.detail());
    }

    /**
     * 审核一屏的只读事实后置填充（REQ-S3-01..04 / D-22-07 / D-22-10 / D-22-11）。
     *
     * <p><b>只允许 getReport（单条详情）与 reviewReport（审核返回）调用。</b>
     * 列表路径 {@code toResponse} 刻意不填：列表页不展示来源声明与因子，
     * 每行解析一次载荷 + 查一次上期就是 N+1。</p>
     *
     * <p><b>这一组字段为什么必须由服务端下发：</b>前端若自己解析 {@code emissionData}
     * 取来源与因子，审核员看到的是企业原文而不是服务端确认过的口径，
     * 也违反本项目的「服务端无法证实就不放行」原则（D-22-07 / D-22-10）。
     * 因此本方法<b>不回退到前端常量</b>（{@code GRID_FACTOR_YEAR} 之类），
     * 载荷缺哪个键，对应字段就是 null。</p>
     *
     * <p><b>轮次写的是 DTO 字段，不是实体上的 @Transient：</b>{@code getReport} 返回
     * {@code toResponse} 构造的 DTO，实体上的 {@code @Transient lastReviewRound}
     * 永远不会自动传过来。列表页那两条路径走实体（{@code ReviewerService}），
     * 是另一个落点，两者语义相同、通道不同。</p>
     *
     * <p>本方法里的上期查询是<b>详情/审核侧唯一的单条查询</b>（一条报告一次）；
     * 列表批量方法 {@code findMaxRoundNoByReportIds} 只服务分页。</p>
     */
    private void enrichReviewScreenFields(CarbonReportResponse response, CarbonReport report) {
        // (i) 来源声明：判据是 type 非空（与 SignaturePayloads 的验签口径逐字一致——
        //     同一个方法，不是两份实现）。未声明 → 整体 null，前端渲染中性 chip；
        //     绝不因 voucherNo 为空判「未声明」。
        JsonNode dataSourceNode = SignaturePayloads.dataSourceNode(report.getEmissionData(), objectMapper);
        if (dataSourceNode != null) {
            response.setDataSource(DataSourceDeclarationDto.builder()
                    .type(textOrNull(dataSourceNode, "type"))
                    .voucherNo(textOrNull(dataSourceNode, "voucherNo"))
                    .issuer(textOrNull(dataSourceNode, "issuer"))
                    .issuedOn(textOrNull(dataSourceNode, "issuedOn"))
                    .build());
        }

        // (ii) 因子与净购电量：只读 nationalStandardInputs 的四个键，缺失即 null。
        //
        //     两数载荷与历史 25 参载荷的区别仅在于有没有 templateType，两者都可能带
        //     这几个键——所以这里不做 templateType 判断（形态分流是前端的事，
        //     判据也在前端；本方法只负责把载荷里真实存在的值透出）。
        InputsProbe inputsProbe = readNationalStandardInputs(report.getEmissionData());
        if (inputsProbe.inputs() != null) {
            JsonNode inputs = inputsProbe.inputs();
            response.setGridFactorYear(intOrNull(inputs, "gridFactorYear"));
            response.setGridFactorSource(textOrNull(inputs, "gridFactorSource"));
            response.setPurchasedElectricity(decimalOrNull(inputs, "purchasedElectricity"));
            response.setElectricityEmissionFactor(decimalOrNull(inputs, "electricityEmissionFactor"));
        }

        // (iii) 上期同一组排放项。口径复用 getPriorPeriodParams 的候选查询：
        //       严格早于目标周期、排除被驳回的报告。
        response.setPriorEmission(findPriorEmission(report));

        // (v) 「未申报」而非 0：把缺失的 scope2 还原成 null 再下发。
        //
        //     为什么需要这一步（CR-03）：入库时 calculateScopeTotal 对**缺键**返回
        //     BigDecimal.ZERO——那是求和承重逻辑（scope1.add(scope2)... 不能加 null），
        //     所以两数报告（载荷里根本没有 scope2 键）在 carbon_report 里存的是 0。
        //     DTO 若原样照抄，前端 R5 判据（num() === null 才算未申报）永不触发，
        //     审核表就会渲染「0」+「本期依据：…」，而 UI-SPEC §S1.1 明令未申报必须
        //     渲染「未申报」且「绝不渲染成 0」。
        //
        //     只改 DTO、不动实体与计算：实体的 0 仍参与 totalEmission 求和与对账，
        //     对账侧比的是同一份载荷推出来的两侧值，不受影响。
        //     scope1 不做同样处理——两数载荷必须显式带 scope1（assertScope1Positive），
        //     缺键在创建期就被拒，不会走到这里。
        if (!payloadDeclaresScope(report.getEmissionData(), "scope2")) {
            response.setScope2Emission(null);
        }

        // (iv) 轮次：无历史必须是 null，不是 0。「第 0 轮」不是一个存在的概念，
        //      前端自己按 0 兜底算显示值，那是显示层的取法。
        response.setLastReviewRound(reportReviewHistoryRepository
                .findMaxRoundNoByReportId(report.getId())
                .orElse(null));
    }

    /**
     * 载荷里是否显式声明了某个 scope 键。
     *
     * <p>只用于 DTO 呈现（区分「申报了 0」与「未申报」），不参与任何求和。
     * 载荷不可解析时返回 {@code true}（保守：不凭空断言「未申报」，保持实体原值）。</p>
     */
    private boolean payloadDeclaresScope(String emissionData, String scopeKey) {
        if (emissionData == null || emissionData.isBlank()) {
            return false;
        }
        try {
            return objectMapper.readTree(emissionData).has(scopeKey);
        } catch (Exception e) {
            log.warn("审核一屏：emissionData 不可解析，按「已声明」保守处理 {}: {}", scopeKey, e.getMessage());
            return true;
        }
    }

    /**
     * 组装上期排放对比（无上期返回 null）。
     *
     * <p><b>年度取法刻意不用 {@link #extractYear(String)}：</b>那个方法的语义是
     * 「解析不出就退回当前年度」，服务于年度评级——评级必须给一个年份才跑得下去。
     * 上期查询不能这样：拿当前年度去查会选出真正未来于目标周期的报告，
     * 等于「拿别的期次冒充上一期」。因此这里解析不出年度就返回 null，
     * 前端按「无上期」诚实呈现。</p>
     *
     * <p>季度：优先取实体列；为 null 时从 {@code accountingPeriod} 的 {@code YYYY-Qn}
     * 反解；年度报告（quarter 为 null 或 0）按「不限定季度」处理，
     * 与 {@code getPriorPeriodParams} 的 {@code effectiveQuarter} 口径一致。</p>
     */
    private PriorEmissionDto findPriorEmission(CarbonReport report) {
        Integer year = report.getPeriodYear();
        Integer quarter = report.getPeriodQuarter();
        if (year == null) {
            year = parseYearOrNull(report.getAccountingPeriod());
        }
        if (year == null) {
            // 年度都推不出来：宁可说「无上期」，也不拿最新一份报告冒充上一期。
            return null;
        }
        if (quarter == null) {
            quarter = parseQuarterOrNull(report.getAccountingPeriod());
        }
        Integer effectiveQuarter = quarter == null || quarter <= 0 ? null : quarter;

        List<CarbonReport> candidates = carbonReportRepository.findPriorPeriodCandidates(
                report.getEnterpriseId(), year, effectiveQuarter,
                ReportStatusEnum.REJECTED.getCode(), PageRequest.of(0, 1));
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        CarbonReport prior = candidates.get(0);
        return PriorEmissionDto.builder()
                .reportNo(prior.getReportNo())
                .accountingPeriod(prior.getAccountingPeriod())
                .scope1Emission(prior.getScope1Emission())
                .scope2Emission(prior.getScope2Emission())
                .scope3Emission(prior.getScope3Emission())
                .totalEmission(prior.getTotalEmission())
                .build();
    }

    /** 从核算周期里取年度；解析不出返回 null（与 {@link #extractYear} 的兜底语义相反） */
    private static Integer parseYearOrNull(String accountingPeriod) {
        if (accountingPeriod == null || accountingPeriod.isBlank()) {
            return null;
        }
        java.util.regex.Matcher m = YEAR_PATTERN.matcher(accountingPeriod);
        if (!m.find()) {
            return null;
        }
        int year = Integer.parseInt(m.group());
        return year >= 2000 && year <= 2100 ? year : null;
    }

    /** 从 {@code YYYY-Qn} 取季度；年度报告或格式不符返回 null */
    private static Integer parseQuarterOrNull(String accountingPeriod) {
        if (accountingPeriod == null) {
            return null;
        }
        java.util.regex.Matcher m = QUARTER_PATTERN.matcher(accountingPeriod.trim());
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    /** 读一个文本键；缺失 / null / 空白一律返回 null（不把空串当成「有值」） */
    private static String textOrNull(JsonNode parent, String key) {
        JsonNode node = parent.path(key);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        String text = node.asText("");
        return text == null || text.isBlank() ? null : text;
    }

    /** 读一个整数键；缺失 / null / 非整数一律返回 null */
    private static Integer intOrNull(JsonNode parent, String key) {
        JsonNode node = parent.path(key);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.intValue();
        }
        String text = node.asText("").trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
