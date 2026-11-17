package com.oaiss.chain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;

/**
 * 配额账户表（`quota_account`，REQ-D3-03）。
 *
 * <p><b>一、本表是 {@code enterprise} 四个余额列的唯一继承者（D-18-01）。</b>
 * Phase 17 的 V1 基线已从 {@code enterprise} 删除 {@code carbon_quota / carbon_used /
 * carbon_tradable / carbon_frozen} 四列，余额的唯一真相源迁移到本表。
 * 列名刻意<b>不带</b> {@code carbon_} 前缀：{@code total / used / tradable / frozen}
 * 与 V1 第 415-431 行逐字一致，也与旧字段一一对应
 * （{@code carbonQuota→total}、{@code carbonUsed→used}、
 * {@code carbonTradable→tradable}、{@code carbonFrozen→frozen}）。
 *
 * <p><b>二、{@code uk_enterprise(enterprise_id)} 保证一企业一账户。</b>
 * 因此 {@code QuotaAccountRepository} 的按企业查询返回 {@code Optional} 而非
 * {@code List}——唯一键在数据库层排除了「同一企业两条账户」的可能。
 *
 * <p><b>三、恒等式 {@code total = used + tradable + frozen} 是业务不变量。</b>
 * 它由账本层（{@code QuotaLedgerService}）维护，本实体不校验：实体层校验无法原子地
 * 覆盖一整个账本事务，失败时只会把已经写入的余额留在半成品状态。
 *
 * @author OAISS Team
 */
@Entity
@Table(name = "quota_account", uniqueConstraints =
        @UniqueConstraint(name = "uk_enterprise", columnNames = "enterprise_id"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class QuotaAccount extends BaseEntity {

    /**
     * 企业ID（{@code uk_enterprise} 即建在此列上；裸 Long，不用对象关联）
     */
    @Column(name = "enterprise_id", nullable = false)
    private Long enterpriseId;

    /**
     * 累计发放额度
     */
    @Column(name = "total", nullable = false, precision = 15, scale = 4)
    @Builder.Default
    private BigDecimal total = BigDecimal.ZERO;

    /**
     * 已履约使用额度
     */
    @Column(name = "used", nullable = false, precision = 15, scale = 4)
    @Builder.Default
    private BigDecimal used = BigDecimal.ZERO;

    /**
     * 可交易额度
     */
    @Column(name = "tradable", nullable = false, precision = 15, scale = 4)
    @Builder.Default
    private BigDecimal tradable = BigDecimal.ZERO;

    /**
     * 冻结中额度（挂单 / 两段式审核在途）
     */
    @Column(name = "frozen", nullable = false, precision = 15, scale = 4)
    @Builder.Default
    private BigDecimal frozen = BigDecimal.ZERO;

    /**
     * 乐观锁版本号
     *
     * <p>不写 {@code @Column}：Hibernate 隐式列名即 {@code version}，与 V1 一致。
     * {@code Enterprise} / {@code AuctionOrder} / {@code CarbonCoinAccount} 三处既有实体
     * 均为该写法，保持一致。
     */
    @Version
    @Builder.Default
    private Long version = 0L;
}