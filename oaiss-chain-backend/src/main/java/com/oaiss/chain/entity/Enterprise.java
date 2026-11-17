package com.oaiss.chain.entity;

import jakarta.persistence.*;
import lombok.*;

/**
 * 企业表
 * 存储企业用户的详细信息
 *
 * <p><b>本实体不承载任何余额。</b>Phase 17 的 V1 基线已删除
 * {@code carbon_quota / carbon_used / carbon_tradable / carbon_frozen} 四列，
 * 余额的唯一继承者是 {@code quota_account}（{@link QuotaAccount} 实体）。
 * 四个旧字段与 {@code quota_account} 的映射一一对应：
 * {@code carbonQuota→total}、{@code carbonUsed→used}、
 * {@code carbonTradable→tradable}、{@code carbonFrozen→frozen}。
 *
 * <p>API 层对外仍保留 {@code carbonQuota / carbonUsed / carbonTradable} 三个字段名
 * （D-18-05 前端契约，{@code TradingMarket.vue} 读 {@code ent.carbonTradable}），
 * 但它们是 {@code EnterpriseInfoResponse} 从 {@code quota_account} 填充的结果，
 * <b>不是</b>本实体的字段。
 *
 * @author OAISS Team
 */
@Entity
@Table(name = "enterprise")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Enterprise extends BaseEntity {

    /**
     * 关联用户ID
     */
    @Column(name = "user_id", nullable = false, unique = true)
    private Long userId;

    /**
     * 企业名称
     */
    @Column(name = "enterprise_name", nullable = false, length = 200)
    private String enterpriseName;

    /**
     * 统一社会信用代码
     */
    @Column(name = "credit_code", nullable = false, unique = true, length = 18)
    private String creditCode;

    /**
     * 企业地址
     */
    @Column(name = "address", length = 500)
    private String address;

    /**
     * 联系人
     */
    @Column(name = "contact_person", length = 50)
    private String contactPerson;

    /**
     * 联系电话
     */
    @Column(name = "contact_phone", length = 20)
    private String contactPhone;

    /**
     * 所属行业
     */
    @Column(name = "industry", length = 100)
    private String industry;

    /**
     * 企业规模
     */
    @Column(name = "scale", length = 50)
    private String scale;

    /**
     * 企业营业执照URL
     */
    @Column(name = "license_url", length = 500)
    private String licenseUrl;

    /**
     * 认证状态（0-未认证, 1-认证中, 2-已认证, 3-认证失败）
     */
    @Column(name = "cert_status", nullable = false)
    @Builder.Default
    private Integer certStatus = 0;

    /**
     * 电网排放因子区域代码（GB/T 2260 省级区划）。
     *
     * <p>可空——存量企业无此值，回填在 Phase 19。
     */
    @Column(name = "region_code", length = 16)
    private String regionCode;

    /**
     * 企业类别：{@code POWER_GEN}-发电 / {@code POWER_GRID}-电网。可空
     */
    @Column(name = "enterprise_category", length = 32)
    private String enterpriseCategory;

    /**
     * 乐观锁版本号
     */
    @Version
    @Builder.Default
    private Long version = 0L;
}
