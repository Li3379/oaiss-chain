package com.oaiss.chain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * 链上存证记录表（`report_chain_record`，REQ-D3-02，多态）。
 *
 * <p><b>本表承载「历史存证 + 多态实体」。</b>凡是需要留证的对象（报告 / 交易 / 项目）
 * 都写一张记录，用 {@code entity_type} 区分归属。相比给每张业务表各加一组
 * {@code tx_hash / block_number} 列，本表把「有没有上链、上链证据是什么」收敛成一处，
 * 新增可存证实体只需加一个 {@code ENTITY_TYPE_*} 常量。
 *
 * <p><b>{@code entity_id} 是普通 {@code Long}，绝对不加任何外键/关联注解。</b>
 * 多态列一旦加外键，本表立刻只能服务一张表（外键只能指向一个目标表），
 * {@code uk_entity(entity_type, entity_id)} 也随之失去意义——它本来的用途正是
 * 「同一类型下同一实体只有一条记录」，类型与实体两列共同构成键。误加外键还会让
 * Phase 17 的「外键 = 25」基线被破坏。
 *
 * <p>{@code carbon_report} / {@code transaction} 上的 {@code chain_mark*} 六列保留作
 * <b>当前值快照</b>（D-17-05）：快照答「现在是什么状态」，本表答「历史上每一次上链
 * 的证据是什么」。两者的一致性策略（同事务双写）由 18-05 落地，本计划只建实体。
 *
 * @author OAISS Team
 */
@Entity
@Table(name = "report_chain_record", uniqueConstraints =
        @UniqueConstraint(name = "uk_entity", columnNames = {"entity_type", "entity_id"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReportChainRecord extends BaseEntity {

    /**
     * 可存证实体类型：碳报告
     */
    public static final String ENTITY_TYPE_REPORT = "REPORT";

    /**
     * 可存证实体类型：交易
     */
    public static final String ENTITY_TYPE_TRADE = "TRADE";

    /**
     * 可存证实体类型：碳减排项目
     */
    public static final String ENTITY_TYPE_PROJECT = "PROJECT";

    /**
     * 可存证实体类型（取值见 {@code ENTITY_TYPE_*} 常量）
     */
    @Column(name = "entity_type", nullable = false, length = 32)
    private String entityType;

    /**
     * 可存证实体ID
     *
     * <p><b>多态列，刻意不加外键</b>：一旦加外键，本表立刻只能服务一张表，
     * {@code uk_entity(entity_type, entity_id)} 也失去意义。
     */
    @Column(name = "entity_id", nullable = false)
    private Long entityId;

    /**
     * 链上交易哈希
     */
    @Column(name = "tx_hash", length = 128)
    private String txHash;

    /**
     * 区块高度
     */
    @Column(name = "block_number")
    private Long blockNumber;

    /**
     * 存证标记：{@code CONFIRMED}（真实链） / {@code HISTORICAL_MOCK}（历史模拟）
     */
    @Column(name = "chain_mark", length = 32)
    private String chainMark;

    /**
     * 标记原因（如 {@code MOCK} 模式、链不可用降级），供事后审计
     */
    @Column(name = "chain_mark_reason", length = 255)
    private String chainMarkReason;

    /**
     * 标记时间
     */
    @Column(name = "marked_at")
    private LocalDateTime markedAt;

    /**
     * 标记人用户ID
     *
     * <p><b>可空是 {@code ON DELETE SET NULL} 语义的前提</b>：删用户时存证记录必须留下
     * （证据不能随操作人一起消失），只把操作人置空。
     */
    @Column(name = "marked_by")
    private Long markedBy;
}