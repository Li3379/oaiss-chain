package com.oaiss.chain.service;

import com.oaiss.chain.constant.AiCapabilityMatrix;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.CopilotContextResponse;
import com.oaiss.chain.entity.AuctionOrder;
import com.oaiss.chain.entity.CarbonNeutralProject;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.TradeAudit;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.enums.AuctionOrderStatusEnum;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.exception.TradeException;
import com.oaiss.chain.repository.AuctionOrderRepository;
import com.oaiss.chain.repository.CarbonNeutralProjectRepository;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.TradeAuditRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.util.EmissionDataValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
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
 * <p><b>ENTERPRISE 类型不放宽到企业侧</b>：{@code GET /copilot/context?entityType=ENTERPRISE}
 * 是「上下文卡片读企业主体」，与「跑合规推断」是两件事，两张表不合并
 * （推断端点的角色收窄见 {@code EnterpriseInferenceController}）。</p>
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CopilotContextService {

    /** 审核员可读的报告状态：已提交(1) / 审核中(2)，与 AuditList.vue 的 REVIEWABLE_STATUSES 一致 */
    private static final List<Integer> REVIEWABLE_REPORT_STATUSES = List.of(1, 2);

    /** 审核员可读的碳中和项目核证态：核证中(1) */
    private static final int VERIFY_STATUS_PENDING = 1;

    /** 审核员可读的成交审核态：待审核(1) */
    private static final int AUDIT_PENDING = TradeAudit.AUDIT_PENDING;

    private final CarbonReportRepository carbonReportRepository;
    private final EnterpriseRepository enterpriseRepository;
    private final TransactionRepository transactionRepository;
    private final AuctionOrderRepository auctionOrderRepository;
    private final CarbonNeutralProjectRepository carbonNeutralProjectRepository;
    private final TradeAuditRepository tradeAuditRepository;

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
            case "TRADE" -> resolveTrade(entityId, currentUser);
            case "AUCTION_ORDER" -> resolveAuctionOrder(entityId, currentUser);
            case "CARBON_NEUTRAL_PROJECT" -> resolveCarbonNeutralProject(entityId, currentUser);
            case "TRADE_AUDIT" -> resolveTradeAudit(entityId, currentUser);
            case "ENTERPRISE" -> resolveEnterprise(entityId, currentUser);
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
            if (!currentEnterprise(currentUser).getId().equals(report.getEnterpriseId())) {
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
        // 脱硫排放不在实体列上，藏在 emissionData JSON 的 "desulf" 键里。
        // ML 诊断会把它当作企业自报口径写进叙述，因此必须由服务端取值覆盖浏览器上报。
        //
        // 语义选择（REQ-S5-03 / T-21-07）：未申报保持 null，不归一成 0。
        // parseProcessEmissions 对「没有 desulf 键」返回 null（= 未申报），对显式 0 返回 ZERO。
        // 这里刻意不写 nz(...)：把未申报硬转成 0，等于用一个从未申报的数字去喂 AI 叙述，
        // 而这正是本阶段要消灭的「未申报被当成 0」。保留 null 后，
        // CopilotController.overrideOrRemove 会删除浏览器上报的同名键（服务端无法证实就不放行），
        // 既不伪造 0，也不给客户端留下注入点。
        BigDecimal desulfEmission = EmissionDataValidator
                .parseProcessEmissions(report.getEmissionData(), null)[0];
        summary.put("desulfEmission", desulfEmission);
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

    /**
     * 交易上下文：企业只能读自己参与的交易；审核员/监管/管理员可读任意交易。
     * 可见性口径与 {@code TradeService#getTrade} 一致。
     */
    public CopilotContextResponse resolveTrade(Long tradeId, JwtUserDetails currentUser) {
        Transaction trade = transactionRepository.findById(tradeId)
                .orElseThrow(() -> TradeException.tradeNotFound(tradeId));

        if (isEnterpriseOnly(currentUser) && !isTradeParticipant(trade, currentUser)) {
            throw AuthorizationException.permissionDenied("无权读取未参与的交易");
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("tradeNo", trade.getTradeNo());
        summary.put("quantity", trade.getQuantity());
        summary.put("unitPrice", trade.getUnitPrice());
        summary.put("totalAmount", trade.getTotalAmount());
        summary.put("tradeType", trade.getTradeType());
        summary.put("status", trade.getStatus());

        return CopilotContextResponse.builder()
                .entityType("TRADE")
                .entityId(trade.getId())
                .label(trade.getTradeNo())
                .statusCode(trade.getStatus())
                .statusText(safeTradeStatusText(trade.getStatus()))
                .capabilities(capabilitiesFor(currentUser))
                .summary(summary)
                .build();
    }

    /**
     * 拍卖挂单上下文：只有下单用户本人可读；审核员与监管拒绝；管理员放行。
     *
     * <p>挂单主键与交易主键不通用——把挂单 id 当交易 id 查会读到另一笔交易或直接 404，
     * 所以 AUCTION_ORDER 必须走独立分支。</p>
     */
    public CopilotContextResponse resolveAuctionOrder(Long orderId, JwtUserDetails currentUser) {
        AuctionOrder order = auctionOrderRepository.findById(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        "拍卖挂单不存在: " + orderId));

        if (!isAdmin(currentUser)) {
            if (isReviewerOnly(currentUser) || isThirdPartyOnly(currentUser)) {
                throw AuthorizationException.permissionDenied("无权读取拍卖挂单");
            }
            if (!currentUser.getUserId().equals(order.getUserId())) {
                throw AuthorizationException.permissionDenied("无权读取其他企业的挂单");
            }
        }

        BigDecimal matched = order.getMatchedQuantity() == null
                ? BigDecimal.ZERO : order.getMatchedQuantity();
        BigDecimal remaining = order.getQuantity() == null
                ? BigDecimal.ZERO : order.getQuantity().subtract(matched);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("orderNo", order.getOrderNo());
        summary.put("direction", order.getDirection());
        summary.put("quantity", order.getQuantity());
        summary.put("price", order.getPrice());
        summary.put("matchedQuantity", matched);
        summary.put("remainingQuantity", remaining);
        summary.put("status", order.getStatus());

        return CopilotContextResponse.builder()
                .entityType("AUCTION_ORDER")
                .entityId(order.getId())
                .label(order.getOrderNo())
                .statusCode(order.getStatus())
                .statusText(safeAuctionStatusText(order.getStatus()))
                .capabilities(capabilitiesFor(currentUser))
                .summary(summary)
                .build();
    }

    /**
     * 碳中和项目上下文：企业按 ownerId 归属；审核员只看 verificationStatus=1（核证中）；
     * 监管/管理员放行。
     */
    public CopilotContextResponse resolveCarbonNeutralProject(Long projectId,
                                                             JwtUserDetails currentUser) {
        CarbonNeutralProject project = carbonNeutralProjectRepository.findById(projectId)
                .orElseThrow(() -> new BusinessException(3002, "项目不存在"));

        if (isEnterpriseOnly(currentUser)) {
            if (!currentEnterprise(currentUser).getId().equals(project.getOwnerId())) {
                throw AuthorizationException.permissionDenied("无权读取其他企业的碳中和项目");
            }
        } else if (isReviewerOnly(currentUser)
                && !Integer.valueOf(VERIFY_STATUS_PENDING).equals(project.getVerificationStatus())) {
            throw AuthorizationException.permissionDenied("该项目不在核证队列内");
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("projectNo", project.getProjectNo());
        summary.put("projectName", project.getProjectName());
        summary.put("expectedReduction", project.getExpectedReduction());
        summary.put("actualReduction", project.getActualReduction());
        summary.put("status", project.getStatus());
        summary.put("verificationStatus", project.getVerificationStatus());

        String label = project.getProjectName() == null || project.getProjectName().isBlank()
                ? project.getProjectNo()
                : project.getProjectName();

        return CopilotContextResponse.builder()
                .entityType("CARBON_NEUTRAL_PROJECT")
                .entityId(project.getId())
                .label(label)
                .statusCode(project.getStatus())
                .statusText(safeProjectStatusText(project.getStatus()))
                .capabilities(capabilitiesFor(currentUser))
                .summary(summary)
                .build();
    }

    /**
     * 成交审核记录上下文：审核员只看 auditStatus=1（待审核）；企业只看底层交易的参与方；
     * 监管拒绝；管理员放行。
     */
    public CopilotContextResponse resolveTradeAudit(Long auditId, JwtUserDetails currentUser) {
        TradeAudit audit = tradeAuditRepository.findById(auditId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        "成交审核记录不存在: " + auditId));

        if (isAdmin(currentUser)) {
            return auditResponse(audit, currentUser);
        }
        if (isThirdPartyOnly(currentUser)) {
            throw AuthorizationException.permissionDenied("无权读取成交审核记录");
        }
        if (isReviewerOnly(currentUser)) {
            if (!Integer.valueOf(AUDIT_PENDING).equals(audit.getAuditStatus())) {
                throw AuthorizationException.permissionDenied("该审核记录不在待审队列内");
            }
            return auditResponse(audit, currentUser);
        }

        // 企业：仅底层交易的参与方
        Transaction trade = transactionRepository.findById(audit.getTradeId())
                .orElseThrow(() -> TradeException.tradeNotFound(audit.getTradeId()));
        if (!isTradeParticipant(trade, currentUser)) {
            throw AuthorizationException.permissionDenied("无权读取未参与交易的审核记录");
        }
        return auditResponse(audit, currentUser);
    }

    /**
     * 企业主体上下文：企业只能读本人企业；审核员拒绝；监管/管理员放行。
     * summary 不含 userId 与联系方式。
     */
    public CopilotContextResponse resolveEnterprise(Long enterpriseId, JwtUserDetails currentUser) {
        Enterprise enterprise = enterpriseRepository.findById(enterpriseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        "企业不存在: " + enterpriseId));

        if (isAdmin(currentUser)) {
            return enterpriseResponse(enterprise, currentUser);
        }
        if (isReviewerOnly(currentUser)) {
            throw AuthorizationException.permissionDenied("无权读取企业主体信息");
        }
        if (isThirdPartyOnly(currentUser)) {
            return enterpriseResponse(enterprise, currentUser);
        }
        // 企业：只比对 userId，避免额外一次 findByUserId 查询失败的可能
        if (!currentUser.getUserId().equals(enterprise.getUserId())) {
            throw AuthorizationException.permissionDenied("无权读取其他企业的主体信息");
        }
        return enterpriseResponse(enterprise, currentUser);
    }

    // ==================== 私有构造 ====================

    private CopilotContextResponse auditResponse(TradeAudit audit, JwtUserDetails currentUser) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("tradeId", audit.getTradeId());
        summary.put("auditStatus", audit.getAuditStatus());
        summary.put("riskReasons", audit.getRiskReasons());

        return CopilotContextResponse.builder()
                .entityType("TRADE_AUDIT")
                .entityId(audit.getId())
                .label("成交审核#" + audit.getId() + "（交易 " + audit.getTradeId() + "）")
                .statusCode(audit.getAuditStatus())
                .statusText(safeAuditStatusText(audit.getAuditStatus()))
                .capabilities(capabilitiesFor(currentUser))
                .summary(summary)
                .build();
    }

    private CopilotContextResponse enterpriseResponse(Enterprise enterprise, JwtUserDetails currentUser) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("enterpriseName", enterprise.getEnterpriseName());
        summary.put("industry", enterprise.getIndustry());
        summary.put("scale", enterprise.getScale());
        summary.put("certStatus", enterprise.getCertStatus());

        return CopilotContextResponse.builder()
                .entityType("ENTERPRISE")
                .entityId(enterprise.getId())
                .label(enterprise.getEnterpriseName())
                .statusCode(enterprise.getCertStatus())
                .statusText(safeCertStatusText(enterprise.getCertStatus()))
                .capabilities(capabilitiesFor(currentUser))
                .summary(summary)
                .build();
    }

    // ==================== 私有辅助 ====================

    private boolean isAdmin(JwtUserDetails currentUser) {
        return currentUser != null && currentUser.hasRole("ADMIN");
    }

    /** 当前用户是否「仅企业侧」——含 ENTERPRISE 且不含 ADMIN（与 CarbonService 口径一致） */
    private boolean isEnterpriseOnly(JwtUserDetails currentUser) {
        return currentUser != null && currentUser.hasRole("ENTERPRISE") && !currentUser.hasRole("ADMIN");
    }

    /** 当前用户是否「仅审核员」——含 REVIEWER 且不含 ADMIN */
    private boolean isReviewerOnly(JwtUserDetails currentUser) {
        return currentUser != null && currentUser.hasRole("REVIEWER") && !currentUser.hasRole("ADMIN");
    }

    /** 当前用户是否「仅监管」——含 THIRD_PARTY 且不含 ADMIN */
    private boolean isThirdPartyOnly(JwtUserDetails currentUser) {
        return currentUser != null && currentUser.hasRole("THIRD_PARTY") && !currentUser.hasRole("ADMIN");
    }

    private boolean isTradeParticipant(Transaction trade, JwtUserDetails currentUser) {
        return trade.getSellerId().equals(currentUser.getUserId())
                || trade.getBuyerId().equals(currentUser.getUserId());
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

    private String safeTradeStatusText(Integer code) {
        try {
            return TradeStatusEnum.fromCode(code).getDescription();
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    private String safeAuctionStatusText(Integer code) {
        AuctionOrderStatusEnum e = AuctionOrderStatusEnum.fromCode(code);
        return e != null ? e.getDescription() : "";
    }

    /** 项目状态文案与 CarbonNeutralProjectService 的同源映射保持一致 */
    private String safeProjectStatusText(Integer status) {
        if (status == null) {
            return "";
        }
        return switch (status) {
            case 0 -> "筹备中";
            case 1 -> "待审核";
            case 2 -> "审核通过";
            case 3 -> "实施中";
            case 4 -> "已完成";
            case 5 -> "已终止";
            case 6 -> "审核拒绝";
            default -> "未知状态";
        };
    }

    /** 成交审核态文案（0 无需审核 / 1 待审核 / 2 通过 / 3 驳回） */
    private String safeAuditStatusText(Integer status) {
        if (status == null) {
            return "";
        }
        return switch (status) {
            case TradeAudit.AUDIT_NOT_REQUIRED -> "无需审核";
            case TradeAudit.AUDIT_PENDING -> "待审核";
            case TradeAudit.AUDIT_APPROVED -> "已通过";
            case TradeAudit.AUDIT_REJECTED -> "已驳回";
            default -> "未知状态";
        };
    }

    /** 企业认证状态文案（0 未认证 / 1 认证中 / 2 已认证 / 3 认证失败） */
    private String safeCertStatusText(Integer status) {
        if (status == null) {
            return "";
        }
        return switch (status) {
            case 0 -> "未认证";
            case 1 -> "认证中";
            case 2 -> "已认证";
            case 3 -> "认证失败";
            default -> "未知状态";
        };
    }
}
