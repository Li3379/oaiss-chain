package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 企业档案响应（{@code GET /enterprise/info} 与 {@code GET /enterprise/{id}}）。
 *
 * <p><b>一、三个 {@code carbon*} 字段名是跨端契约，不得改名（D-18-05）。</b>
 * 前端 {@code types/user.ts} 的 {@code EnterpriseResponse} 声明了
 * {@code carbonQuota / carbonUsed / carbonTradable}，{@code TradingMarket.vue:105}
 * 直接读 {@code ent.carbonTradable} 计算「可用配额」。Phase 17 已从 {@code enterprise}
 * 表删除这四列，本 DTO 从 {@code quota_account} 的
 * {@code total / used / tradable} 填充它们——删实体字段但保 API 契约。
 *
 * <p><b>二、本 DTO 不含 {@code carbonFrozen}。</b>前端类型未声明该字段，
 * 多暴露一个余额维度只是扩大泄露面。
 *
 * <p><b>三、余额行缺失时三个字段返回 {@code BigDecimal.ZERO} 而非 {@code null}。</b>
 * {@code null} 会让调用方的 {@code Number(null) === 0} 与「真的为零」不可区分，
 * 而前端 {@code procurementInput.ts} 明确按 {@code null}/{@code ''} 判定缺失。
 * 该字段的语义是「有值即真值」，缺失以零呈现。
 *
 * <p><b>四、本 DTO 的存在理由是「删实体字段但保 API 契约」，不是新增业务能力。</b>
 * 字段集合是实体的白名单投影（不含 {@code deleted}、{@code version}），
 * 因此它同时收窄了 {@code GET /enterprise/{id}} 原先直出实体的字段泄露面。
 *
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EnterpriseInfoResponse {

    /** 企业ID */
    private Long id;

    /** 关联用户ID */
    private Long userId;

    /** 企业名称 */
    private String enterpriseName;

    /** 统一社会信用代码 */
    private String creditCode;

    /** 企业地址 */
    private String address;

    /** 联系人 */
    private String contactPerson;

    /** 联系电话 */
    private String contactPhone;

    /** 所属行业 */
    private String industry;

    /** 企业规模 */
    private String scale;

    /** 累计发放额度，来自 {@code quota_account.total} */
    private BigDecimal carbonQuota;

    /** 已履约使用额度，来自 {@code quota_account.used} */
    private BigDecimal carbonUsed;

    /** 可交易额度，来自 {@code quota_account.tradable} */
    private BigDecimal carbonTradable;

    /** 企业营业执照URL */
    private String licenseUrl;

    /** 认证状态（0-未认证, 1-认证中, 2-已认证, 3-认证失败） */
    private Integer certStatus;

    /**
     * 企业核算类别：POWER_GEN（发电）/ POWER_GRID（电网）/ null。
     *
     * <p>{@code null} 表示未标注，前端按发电口径降级并出横幅提示（D-20-00 / D-20-01）。
     * 服务端**原样透出 null，不归一成空串**——空串会被前端误判成「已标注的空值」，
     * 与「未标注」在双语义里不是一回事。</p>
     */
    private String enterpriseCategory;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /** 更新时间 */
    private LocalDateTime updatedAt;
}
