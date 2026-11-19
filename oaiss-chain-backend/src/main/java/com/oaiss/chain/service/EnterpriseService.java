package com.oaiss.chain.service;

import com.oaiss.chain.dto.EnterpriseInfoResponse;
import com.oaiss.chain.dto.EnterpriseSearchResponse;
import com.oaiss.chain.entity.CreditScore;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.repository.CreditScoreRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/**
 * 企业服务
 * 提供企业信息查询、配额管理等功能
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EnterpriseService {

    private final EnterpriseRepository enterpriseRepository;
    private final CreditScoreRepository creditScoreRepository;
    private final QuotaAccountRepository quotaAccountRepository;

    /** 搜索每页上限，防止 size 被用来拖库 */
    private static final int MAX_SEARCH_PAGE_SIZE = 100;

    /** 未建立信誉记录时的默认分，与 CreditScoreService.getScore 的 orElseGet 语义一致 */
    private static final int DEFAULT_CREDIT_SCORE = 100;

    /**
     * 获取当前登录企业的信息。
     *
     * <p>返回 {@link EnterpriseInfoResponse} 而非实体：实体已不承载余额（Phase 17 从
     * V1 删除了四列），三个 {@code carbon*} 字段由本方法从 {@code quota_account} 填充，
     * 保住前端 {@code types/user.ts} 的契约（D-18-05）。
     */
    @Transactional(readOnly = true)
    public EnterpriseInfoResponse getEnterpriseInfo(Long userId) {
        Enterprise enterprise = enterpriseRepository.findByUserIdAndDeletedFalse(userId)
                .orElseThrow(() -> new RuntimeException("企业信息不存在"));
        return toInfoResponse(enterprise);
    }

    /**
     * 获取企业碳配额信息。
     *
     * <p>六个响应 key 与语义保持不变（前端 {@code EnterpriseQuotaResponse} 依赖），
     * 唯一变化是数据来源从已删除的实体余额字段改为 {@code quota_account}。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getQuotaInfo(Long userId) {
        Enterprise enterprise = enterpriseRepository.findByUserIdAndDeletedFalse(userId)
                .orElseThrow(() -> new RuntimeException("企业信息不存在"));

        // 账户缺失等价于「从未开户」，三个余额均为 0——这是合法初始状态，不是错误
        QuotaAccount account = quotaAccountRepository
                .findByEnterpriseIdAndDeletedFalse(enterprise.getId())
                .orElse(null);
        BigDecimal totalQuota = nz(account == null ? null : account.getTotal());
        BigDecimal usedQuota = nz(account == null ? null : account.getUsed());
        BigDecimal tradableQuota = nz(account == null ? null : account.getTradable());

        Map<String, Object> quotaInfo = new HashMap<>();
        quotaInfo.put("totalQuota", totalQuota);
        quotaInfo.put("usedQuota", usedQuota);
        quotaInfo.put("tradableQuota", tradableQuota);
        quotaInfo.put("enterpriseName", enterprise.getEnterpriseName());

        BigDecimal remaining = totalQuota.subtract(usedQuota);
        quotaInfo.put("remainingQuota", remaining);

        BigDecimal usageRate = BigDecimal.ZERO;
        if (totalQuota.compareTo(BigDecimal.ZERO) > 0) {
            usageRate = usedQuota
                    .multiply(new BigDecimal("100"))
                    .divide(totalQuota, 2, BigDecimal.ROUND_HALF_UP);
        }
        quotaInfo.put("usageRate", usageRate);

        return quotaInfo;
    }

    /**
     * 更新企业联系方式
     */
    @Transactional
    public void updateContact(Long userId, String contactPerson, String contactPhone) {
        Enterprise enterprise = enterpriseRepository.findByUserIdAndDeletedFalse(userId)
                .orElseThrow(() -> new RuntimeException("企业信息不存在"));

        if (contactPerson != null && !contactPerson.trim().isEmpty()) {
            enterprise.setContactPerson(contactPerson);
        }
        if (contactPhone != null && !contactPhone.trim().isEmpty()) {
            enterprise.setContactPhone(contactPhone);
        }

        enterpriseRepository.save(enterprise);
        log.info("企业联系方式更新成功: userId={}", userId);
    }

    /**
     * 根据ID获取企业信息。
     *
     * <p>与 {@link #getEnterpriseInfo} 共用 {@link #toInfoResponse}：两个端点的响应
     * 字段集合必须一致，否则前端按 {@code EnterpriseResponse} 类型读取时会出现
     * 「有的端点有 carbonTradable、有的没有」的漂移。
     */
    @Transactional(readOnly = true)
    public EnterpriseInfoResponse getEnterpriseById(Long enterpriseId) {
        Enterprise enterprise = enterpriseRepository.findById(enterpriseId)
                .filter(e -> !e.getDeleted())
                .orElseThrow(() -> new RuntimeException("企业不存在"));
        return toInfoResponse(enterprise);
    }

    /**
     * 实体 + 余额账户 → 对外响应 DTO。
     *
     * <p>账户缺失（企业从未有过配额账户）时三个余额字段取 {@link BigDecimal#ZERO}，
     * 不返回 {@code null}——理由见 {@link EnterpriseInfoResponse} 类注释第三点。
     */
    private EnterpriseInfoResponse toInfoResponse(Enterprise e) {
        QuotaAccount account = quotaAccountRepository
                .findByEnterpriseIdAndDeletedFalse(e.getId())
                .orElse(null);
        return EnterpriseInfoResponse.builder()
                .id(e.getId())
                .userId(e.getUserId())
                .enterpriseName(e.getEnterpriseName())
                .creditCode(e.getCreditCode())
                .address(e.getAddress())
                .contactPerson(e.getContactPerson())
                .contactPhone(e.getContactPhone())
                .industry(e.getIndustry())
                .scale(e.getScale())
                .carbonQuota(account == null ? BigDecimal.ZERO : nz(account.getTotal()))
                .carbonUsed(account == null ? BigDecimal.ZERO : nz(account.getUsed()))
                .carbonTradable(account == null ? BigDecimal.ZERO : nz(account.getTradable()))
                .licenseUrl(e.getLicenseUrl())
                .certStatus(e.getCertStatus())
                // 与实体字段顺序一致（certStatus 之后）；刻意不做 null → "" 归一，
                // 「未标注」与「标注为空」在企业类别上是两种语义（D-20-00）。
                .enterpriseCategory(e.getEnterpriseCategory())
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .build();
    }

    /** null 安全的 BigDecimal 取值：{@code null} 视作零 */
    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /**
     * 交易对手搜索。
     *
     * <p>供 P2P 建单时选择对手方使用，替代前端原先「取信誉榜前 50 名再逐个查详情」的
     * N+1 实现（该实现在企业超过 50 家时静默截断，且把内部 userId 拼进下拉文案）。
     *
     * <p>三条约束：
     * <ul>
     *   <li>关键词空白直接返回空页——不做全量兜底，避免把企业名录一次性暴露</li>
     *   <li>排除当前登录企业自身（后端 createP2PTrade 也会拒绝自成交，此处提前过滤）</li>
     *   <li>返回 {@link EnterpriseSearchResponse} 而非实体，字段白名单见该 DTO 注释</li>
     * </ul>
     *
     * @param keyword         关键词（企业名或信用代码片段）
     * @param currentUserId   当前登录用户ID
     * @param currentEnterpriseId 当前用户关联的企业ID；管理员为 null
     */
    @Transactional(readOnly = true)
    public Page<EnterpriseSearchResponse> searchForCounterparty(
            String keyword, Long currentEnterpriseId, Integer page, Integer size) {

        String kw = keyword == null ? null : keyword.trim();
        if (kw == null || kw.isEmpty()) {
            // 空关键词不返回全量：企业名录不应被一次拉走
            return Page.empty();
        }

        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = size == null || size < 1 ? 20 : Math.min(size, MAX_SEARCH_PAGE_SIZE);
        Pageable pageable = PageRequest.of(safePage - 1, safeSize, Sort.by("enterpriseName").ascending());

        Page<Enterprise> enterprises = enterpriseRepository.searchForCounterparty(
                kw, currentEnterpriseId, pageable);
        if (enterprises.isEmpty()) {
            return Page.empty(pageable);
        }

        // 批量取信誉分，避免逐个查询；缺失的按默认分补齐
        java.util.Map<Long, Integer> scoreByEnterpriseId = new java.util.HashMap<>();
        creditScoreRepository
                .findByEnterpriseIdInAndDeletedFalse(
                        enterprises.getContent().stream().map(Enterprise::getId).toList())
                .forEach(cs -> scoreByEnterpriseId.put(cs.getEnterpriseId(), cs.getScore()));

        return enterprises.map(e -> EnterpriseSearchResponse.builder()
                .enterpriseId(e.getId())
                .userId(e.getUserId())
                .enterpriseName(e.getEnterpriseName())
                .creditCode(e.getCreditCode())
                .creditScore(scoreByEnterpriseId.getOrDefault(e.getId(), DEFAULT_CREDIT_SCORE))
                .build());
    }
}
