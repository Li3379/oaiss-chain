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
            throw new BusinessException(
                    3004, "该企业暂无已审核通过的碳排放报告，无法生成 AI 合规推理，请先完成填报与审核");
        }

        // Compute features from reports
        int reportCount = reports.size();
        double totalEmissions = reports.stream()
                .map(CarbonReport::getTotalEmission)
                .filter(e -> e != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .doubleValue();
        double avgEmissionPerReport = totalEmissions / reportCount;
        long daysSinceLastReport = reports.stream()
                .map(CarbonReport::getCreatedAt)
                .filter(java.util.Objects::nonNull)
                .max(LocalDateTime::compareTo)
                .map(last -> ChronoUnit.DAYS.between(last, LocalDateTime.now()))
                .orElse(365L);

        // Credit score from CreditScore entity (default 50 if not found)
        double creditScore = creditScoreRepository.findByEnterpriseIdAndDeletedFalse(enterprise.getId())
                .map(CreditScore::getScore)
                .map(Integer::doubleValue)
                .orElse(50.0);

        // Emission rating: use latest EmissionRating ratingScore / 20 as proxy
        double emissionRating = emissionRatingRepository
                .findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(enterprise.getId())
                .stream()
                .findFirst()
                .map(EmissionRating::getRatingScore)
                .map(Integer::doubleValue)
                .map(score -> score / 20.0)
                .orElse(3.0);

        // Transaction volume: count transactions where the enterprise's USER is buyer or seller
        long transactionVolume = transactionRepository.countByUserIdRelated(enterprise.getUserId());

        // Compliance flags: count reports with REJECTED status
        int complianceFlags = (int) reports.stream()
                .filter(r -> r.getStatus() != null && r.getStatus() == REPORT_STATUS_REJECTED)
                .count();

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

        log.info("Enterprise inference request built for enterpriseId={} (userId={}), reportCount={}, totalEmissions={}",
                enterprise.getId(), enterprise.getUserId(), reportCount, totalEmissions);

        EnterpriseInferenceResponse response = mlServiceClient.inferEnterprise(mlRequest);

        // 唯一权威结论（G-12-3）：complianceStatus 与 isAnomaly 来自不同模型，可能互不一致。
        // verdict 是二者的收口，也是「是否风险 / 线索严重级」的唯一来源。
        // 原始字段保持不动——它们是可追溯的模型事实。
        response.setVerdict(InferenceVerdict.of(response));

        log.info("Enterprise inference result: enterpriseId={}, status={}, confidence={}, anomaly={}, verdict={}",
                response.getEnterpriseId(), response.getComplianceStatus(),
                response.getConfidence(), response.getIsAnomaly(), response.getVerdict());

        return response;
    }
}