package com.oaiss.chain.service.ml;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.stereotype.Service;

import com.oaiss.chain.dto.EnterpriseInferenceRequest;
import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.CreditScore;
import com.oaiss.chain.entity.EmissionRating;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.CreditScoreRepository;
import com.oaiss.chain.repository.EmissionRatingRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.util.InferenceDataQuality;
import com.oaiss.chain.util.InferenceVerdict;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Enterprise inference service that aggregates enterprise data from the
 * database and delegates compliance risk assessment to the ML service.
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EnterpriseInferenceService {

    /**
     * 权威报告状态：已通过与已上链。
     *
     * <p>AI 推理与评级只应基于审核完成的数据——草稿与已驳回代表「尚未确认真实性」，
     * 把它们计入会高估或污染企业画像（D11）。</p>
     *
     * <p>定义点在 {@link com.oaiss.chain.enums.ReportStatusEnum#authoritativeCodes()}。</p>
     */
    private static final java.util.List<Integer> AUTHORITATIVE_STATUSES =
            com.oaiss.chain.enums.ReportStatusEnum.authoritativeCodes();


    private final MlServiceClient mlServiceClient;
    private final EnterpriseRepository enterpriseRepository;
    private final CarbonReportRepository carbonReportRepository;
    private final CreditScoreRepository creditScoreRepository;
    private final EmissionRatingRepository emissionRatingRepository;
    private final TransactionRepository transactionRepository;

    /** CarbonReport status: 4 = rejected (审核拒绝) */
    private static final int REPORT_STATUS_REJECTED = 4;

    /**
     * Run enterprise compliance inference by aggregating enterprise data
     * from the database and calling the ML service.
     *
     * <p><b>ID 口径（D-06 / RESEARCH Pitfall 4）：</b>路径变量是
     * {@code Enterprise} 表的主键，<b>不是</b>用户主键。历史实现把两者混为一谈：
     * 用 {@code UserRepository.findByIdAndDeletedFalse(enterpriseId)} 校验存在性，
     * 又把同一个值当 {@code enterprise_id} 查报告/信誉/评级，于是
     * 「企业 id=1、userId=2」时返回的是别人（userId=1）的画像。
     * 现在统一以 {@code enterprise.getId()} 取企业维度数据、
     * 以 {@code enterprise.getUserId()} 取用户维度数据。</p>
     *
     * <p><b>角色纵深防御：</b>端点已由 {@code @PreAuthorize} 收窄为
     * THIRD_PARTY / ADMIN，这里再断言一次——「注解被误删」时不会静默变成
     * 任意登录角色可读全平台企业画像（T-11-04）。</p>
     *
     * @param enterpriseId {@code Enterprise} 表主键
     * @param currentUser  当前登录主体
     * @return inference response from the ML service
     */
    public EnterpriseInferenceResponse inferEnterprise(Long enterpriseId, JwtUserDetails currentUser) {
        // 不存在（含逻辑删除）→ 4001
        Enterprise enterprise = enterpriseRepository.findById(enterpriseId)
                .filter(e -> !Boolean.TRUE.equals(e.getDeleted()))
                .orElseThrow(() -> new BusinessException(
                        4001, "Enterprise not found: " + enterpriseId));

        // 服务层纵深防御：与 @PreAuthorize 有意重复
        boolean regulator = currentUser != null
                && (currentUser.hasRole("THIRD_PARTY") || currentUser.hasRole("ADMIN"));
        if (!regulator) {
            throw AuthorizationException.permissionDenied("企业境况推断仅向监管机构与管理员开放");
        }

        // D11：只取**审核完成且已存证**的报告。
        // 历史实现取全部未删除报告，把草稿与已驳回一并喂给推理，
        // 导致「未审核数据被当成既成事实」（库内曾有 62% 是草稿+已驳回）。
        List<CarbonReport> reports = carbonReportRepository
                .findByEnterpriseIdAndStatusInAndDeletedFalse(enterprise.getId(), AUTHORITATIVE_STATUSES);

        if (reports.isEmpty()) {
            // 空数据不是故障：前端据此渲染「先填报再推理」的空态引导，而不是报错弹窗。
            //
            // 但**错误码属于 AI 域**（REQ-AI-03：历史样本周期不足无法提供可信预测 →
            // 6003 INSUFFICIENT_DATA）。历史实现借用碳核算模块的 3004 DATA_MISSING，
            // 同一个「样本不足」在 AI 能力里被拆成两个码：市场预测抛 6003、
            // 企业推断抛 3004，前端按码分流时必然分裂（PRO §8.3 把 6003 定义为
            // 「历史数据样本不足无法提供可信预测」，3004 属 3xxx 碳核算模块）。
            throw new BusinessException(
                    com.oaiss.chain.constant.ErrorCode.INSUFFICIENT_DATA,
                    "该企业暂无已审核通过的碳排放报告，无法生成 AI 合规推理，请先完成填报与审核");
        }

        // Compute features from reports
        int reportCount = reports.size();
        double totalEmissions = reports.stream()
                .map(CarbonReport::getTotalEmission)
                .filter(e -> e != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .doubleValue();
        double avgEmissionPerReport = totalEmissions / reportCount;

        // 取默认值的**关键**特征名（结果真实性）。
        // 默认值本身是必要的（模型不接受空值），但它们与真实值在请求体里长得一样，
        // 因此必须逐项记下来，并随响应回传——否则「几乎没有数据的企业」会得到一个
        // 与真实数据算出的结论完全同形的专业结论。
        java.util.List<String> defaultedFeatures = new java.util.ArrayList<>(3);

        java.util.Optional<LocalDateTime> lastReportAt = reports.stream()
                .map(CarbonReport::getCreatedAt)
                .filter(java.util.Objects::nonNull)
                .max(LocalDateTime::compareTo);
        if (lastReportAt.isEmpty()) {
            defaultedFeatures.add(InferenceDataQuality.FEATURE_DAYS_SINCE_LAST_REPORT);
        }
        long daysSinceLastReport = lastReportAt
                .map(last -> ChronoUnit.DAYS.between(last, LocalDateTime.now()))
                .orElse(365L);

        // Credit score from CreditScore entity (default 50 if not found)
        java.util.Optional<Double> realCreditScore = creditScoreRepository
                .findByEnterpriseIdAndDeletedFalse(enterprise.getId())
                .map(CreditScore::getScore)
                .map(Integer::doubleValue);
        if (realCreditScore.isEmpty()) {
            defaultedFeatures.add(InferenceDataQuality.FEATURE_CREDIT_SCORE);
        }
        double creditScore = realCreditScore.orElse(50.0);

        // Emission rating: use latest EmissionRating ratingScore / 20 as proxy
        java.util.Optional<Double> realEmissionRating = emissionRatingRepository
                .findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(enterprise.getId())
                .stream()
                .findFirst()
                .map(EmissionRating::getRatingScore)
                .map(Integer::doubleValue)
                .map(score -> score / 20.0);
        if (realEmissionRating.isEmpty()) {
            defaultedFeatures.add(InferenceDataQuality.FEATURE_EMISSION_RATING);
        }
        double emissionRating = realEmissionRating.orElse(3.0);

        // Transaction volume: count transactions where the enterprise's USER is buyer or seller
        long transactionVolume = transactionRepository.countByUserIdRelated(enterprise.getUserId());

        // Compliance flags：被驳回的报告数。
        //
        // 历史实现在**权威报告列表**里数 status=4，而该列表的条件是 status ∈ {3,5}——
        // 两个集合不相交，于是这里恒为 0：企业被驳回得越多，喂给模型的「违规标记」
        // 反而越干净，模型规则 compliance_flags >= 3 成了死规则（结果比现实好看）。
        // 驳回报告必须单独查，且**不计入**报告数/排放量（它们不是既成事实）。
        int complianceFlags = (int) carbonReportRepository
                .countByEnterpriseIdAndStatusInAndDeletedFalse(
                        enterprise.getId(), java.util.List.of(REPORT_STATUS_REJECTED));

        // Build ML request
        EnterpriseInferenceRequest mlRequest = EnterpriseInferenceRequest.builder()
                .enterpriseId(enterprise.getId())
                .reportCount(reportCount)
                .totalEmissions(totalEmissions)
                .creditScore(creditScore)
                .emissionRating(emissionRating)
                .transactionVolume((double) transactionVolume)
                .complianceFlags(complianceFlags)
                .avgEmissionPerReport(avgEmissionPerReport)
                .daysSinceLastReport((int) daysSinceLastReport)
                .build();

        log.info("Enterprise inference request built for enterpriseId={} (userId={}), reportCount={}, totalEmissions={}, defaultedFeatures={}",
                enterprise.getId(), enterprise.getUserId(), reportCount, totalEmissions, defaultedFeatures);

        EnterpriseInferenceResponse response = mlServiceClient.inferEnterprise(mlRequest);

        // 数据完整度必须**在**推导 verdict 之前落到响应上：
        // InferenceVerdict.of(response) 会读它，把「多数关键特征是默认值」收口为 unknown。
        response.setDefaultedFeatures(java.util.List.copyOf(defaultedFeatures));
        response.setDataCompleteness(InferenceDataQuality.evaluate(defaultedFeatures));

        // 唯一权威结论（G-12-3）：complianceStatus 与 isAnomaly 来自不同模型，可能互不一致。
        // verdict 是二者的收口，也是「是否风险 / 线索严重级」的唯一来源。
        // 原始字段保持不动——它们是可追溯的模型事实（数据不全时也一样：
        // verdict=unknown 表达「无法判定」，complianceStatus 仍保留模型原话）。
        response.setVerdict(InferenceVerdict.of(response));

        // 推断时刻（监管闭环凭证）：THIRD_PARTY 不能生成线索（写权限仅 ADMIN，D-02），
        // 它的闭环出口是把这一屏作为「向管理员提请处置」的凭证。凭证必须能回答
        // 「这是几时的推断」——审计追问的第一项。放在编排层而不是 Controller：
        // Controller 只透传，不承载业务事实。
        response.setInferredAt(LocalDateTime.now());

        log.info("Enterprise inference result: enterpriseId={}, status={}, confidence={}, anomaly={}, verdict={}, dataCompleteness={}, defaultedFeatures={}",
                response.getEnterpriseId(), response.getComplianceStatus(),
                response.getConfidence(), response.getIsAnomaly(), response.getVerdict(),
                response.getDataCompleteness(), response.getDefaultedFeatures());

        return response;
    }
}