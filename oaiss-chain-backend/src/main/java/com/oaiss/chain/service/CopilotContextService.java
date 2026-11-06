package com.oaiss.chain.service;

import com.oaiss.chain.constant.AiCapabilityMatrix;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.CopilotContextResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.security.JwtUserDetails;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 智囊上下文解析服务（REQ-R3-03：上下文传递且不得越权读取）。
 *
 * <p>浏览器唤起智囊时上报 {@code {page, entityType, entityId}}，这些值完全由客户端控制，
 * 是水平越权的主入口（T-11-03）。本服务对每一类实体执行
 * 「先判存在 → 再判归属/队列范围」的固定顺序：
 * 顺序反了会把存在性信息泄露给越权者。越权一律
 * {@link AuthorizationException#permissionDenied(String)}（HTTP 403 / code 2004），
 * 且响应体不含任何实体内容（D-04）。</p>
 *
 * <p>归属口径严格照抄各模块既有语义，不另造标准：
 * 报告沿用 {@code CarbonService#assertEnterpriseOwnsReport}，
 * 交易沿用 {@code TradeService#getTrade} 的可见性，
 * 碳中和项目沿用 {@code CarbonNeutralProjectService#validateOwner} 的企业归属。</p>
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CopilotContextService {

    /** 审核员可读的报告状态：已提交(1) / 审核中(2)，与 AuditList.vue 的 REVIEWABLE_STATUSES 一致 */
    private static final List<Integer> REVIEWABLE_REPORT_STATUSES = List.of(1, 2);

    private final CarbonReportRepository carbonReportRepository;
    private final EnterpriseRepository enterpriseRepository;

    /**
     * 统一入口：按实体类型分发到对应的解析分支。
     *
     * @param page        唤起页面标识（仅回填，不参与授权）
     * @param entityType  实体类型（六个值，大小写不敏感）
     * @param entityId    实体主键
     * @param currentUser 当前登录主体
     * @return 裁剪后的上下文卡片
     */
    public CopilotContextResponse resolve(String page, String entityType, Long entityId,
                                          JwtUserDetails currentUser) {
        if (entityType == null || entityType.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "entityType 不能为空");
        }
        if (entityId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "entityId 不能为空");
        }
        String type = entityType.trim().toUpperCase();
        CopilotContextResponse response = switch (type) {
            case "REPORT" -> resolveReport(entityId, currentUser);
            default -> throw new BusinessException(ErrorCode.PARAM_ERROR, "不支持的实体类型: " + entityType);
        };
        response.setPage(page);
        return response;
    }

    /**
     * 碳报告上下文：企业只能读本企业报告；审核员只能读待审队列；监管/管理员放行。
     *
     * <p>存在性判定沿用 {@link CarbonException#reportNotFound(Long)}（400 / 3000），
     * 不改 404 口径——与既有报告端点保持一致。</p>
     */
    public CopilotContextResponse resolveReport(Long reportId, JwtUserDetails currentUser) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> CarbonException.reportNotFound(reportId));

        // 归属判定（严格照抄 CarbonService#assertEnterpriseOwnsReport 的语义）
        if (isEnterpriseOnly(currentUser)) {
            Enterprise enterprise = currentEnterprise(currentUser);
            if (!enterprise.getId().equals(report.getEnterpriseId())) {
                throw AuthorizationException.permissionDenied("无权读取其他企业的碳报告");
            }
        } else if (isReviewerOnly(currentUser)
                && !REVIEWABLE_REPORT_STATUSES.contains(report.getStatus())) {
            throw AuthorizationException.permissionDenied("该报告不在待审队列内");
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("reportNo", report.getReportNo());
        summary.put("title", report.getTitle());
        summary.put("accountingPeriod", report.getAccountingPeriod());
        summary.put("totalEmission", report.getTotalEmission());
        summary.put("scope1Emission", report.getScope1Emission());
        summary.put("scope2Emission", report.getScope2Emission());
        // 企业名取不到时省略该键，而不是填占位串
        enterpriseRepository.findById(report.getEnterpriseId())
                .map(Enterprise::getEnterpriseName)
                .ifPresent(name -> summary.put("enterpriseName", name));
        summary.put("status", report.getStatus());

        String label = report.getTitle() == null || report.getTitle().isBlank()
                ? report.getReportNo()
                : report.getTitle();

        return CopilotContextResponse.builder()
                .entityType("REPORT")
                .entityId(report.getId())
                .label(label)
                .statusCode(report.getStatus())
                .statusText(safeReportStatusText(report.getStatus()))
                .capabilities(capabilitiesFor(currentUser))
                .summary(summary)
                .build();
    }

    // ==================== 私有辅助 ====================

    /** 当前用户是否「仅企业侧」——含 ENTERPRISE 且不含 ADMIN（与 CarbonService 口径一致） */
    private boolean isEnterpriseOnly(JwtUserDetails currentUser) {
        return currentUser != null && currentUser.hasRole("ENTERPRISE") && !currentUser.hasRole("ADMIN");
    }

    /** 当前用户是否「仅审核员」——含 REVIEWER 且不含 ADMIN */
    private boolean isReviewerOnly(JwtUserDetails currentUser) {
        return currentUser != null && currentUser.hasRole("REVIEWER") && !currentUser.hasRole("ADMIN");
    }

    /** 解析当前用户关联的企业；取不到即拒绝 */
    private Enterprise currentEnterprise(JwtUserDetails currentUser) {
        return enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> AuthorizationException.permissionDenied("当前用户未关联企业"));
    }

    /**
     * 按 {@link AiCapabilityMatrix#ALL_ROLES} 的声明顺序取当前用户的第一个角色，
     * 再转成能力名列表。一个都不匹配时返回空列表（不抛异常，避免页面白屏）。
     */
    private List<String> capabilitiesFor(JwtUserDetails currentUser) {
        if (currentUser == null || currentUser.getRoles() == null) {
            return List.of();
        }
        for (String role : AiCapabilityMatrix.ALL_ROLES) {
            if (currentUser.hasRole(role)) {
                return AiCapabilityMatrix.capabilitiesOf(role).stream()
                        .map(Enum::name)
                        .toList();
            }
        }
        return List.of();
    }

    private String safeReportStatusText(Integer status) {
        try {
            return ReportStatusEnum.fromCode(status).getDescription();
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }
}
