package com.oaiss.chain.repository;

import com.oaiss.chain.entity.TradeAudit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * TradeAudit 唯一键 {@code uk_trade_audit_trade_status} 的库层断言（A4）。
 *
 * <p>为什么这条必须在库上验、而不是只靠 Service 单测：Service 单测里的
 * {@code tradeAuditRepository} 是 mock，永远不可能证明「数据库会拒绝第二次插入」。
 * 而 A4 的根因正是「状态机漏判一处就重现」——唯一索引是最后一道闸，
 * 它的存在性与列组合必须由真实 schema 证明。
 *
 * <p>本类同时证明两件事，缺一不可：
 * <ol>
 *   <li><b>唯一键存在</b>：同一 {@code (trade_id, audit_status)} 重复写入被拒；</li>
 *   <li><b>唯一键是三元组而非 trade_id 单列</b>：同一笔交易可以同时有
 *       「1 条待审 + 1 条裁决」——这是正常生命周期，单列唯一键会把它误判成冲突。
 *       只断言「重复抛异常」会被单列唯一键蒙混过关，所以必须先断言共存。</li>
 * </ol>
 *
 * <p>{@code trade_id} 不加外键：本测试不建 {@code transaction} 行，
 * 正是依赖这一点（外键若存在，夹具就得先造一笔交易，测试会退化成造数竞赛）。
 *
 * @author OAISS Team
 */
@DataJpaTest
@ActiveProfiles("test")
@DisplayName("成交审核工单唯一键测试（A4）")
class TradeAuditRepositoryTest {

    private static final Long TRADE_ID = 100L;

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private TradeAuditRepository tradeAuditRepository;

    @BeforeEach
    void setUp() {
        entityManager.getEntityManager().createQuery("DELETE FROM TradeAudit").executeUpdate();
        entityManager.flush();
    }

    private TradeAudit newAudit(Long tradeId, int auditStatus) {
        TradeAudit audit = TradeAudit.builder()
                .tradeId(tradeId)
                .auditStatus(auditStatus)
                .riskReasons("[]")
                .build();
        // @DataJpaTest 切片不启用 JPA Auditing（@EnableJpaAuditing 不在切片内），
        // created_at / updated_at 必须显式设置，否则 H2 报 NULL not allowed。
        // 刻意不 @Import(JpaAuditingConfiguration)：那会让审计监听器跨上下文残留，
        // 覆盖其它切片显式写入的 created_at（pom.xml 的 auditing-slice-test 注释记录了这次踩坑）。
        LocalDateTime now = LocalDateTime.now();
        audit.setCreatedAt(now);
        audit.setUpdatedAt(now);
        return audit;
    }

    @Test
    @DisplayName("同一交易可同时存在待审与裁决两条工单（证明唯一键不是 trade_id 单列）")
    void sameTradeCanHoldPendingAndDecidedRows() {
        // 先做共存断言：一旦下面的重复写入触发唯一键冲突，Hibernate Session
        // 即被标记为不一致，之后再 flush 任何实体都会抛 AssertionFailure 而非约束异常。
        entityManager.persistAndFlush(newAudit(TRADE_ID, TradeAudit.AUDIT_PENDING));
        entityManager.persistAndFlush(newAudit(TRADE_ID, TradeAudit.AUDIT_APPROVED));
        entityManager.persistAndFlush(newAudit(TRADE_ID, TradeAudit.AUDIT_REJECTED));

        assertThat(tradeAuditRepository.findByTradeIdAndDeletedFalseOrderByCreatedAtDesc(TRADE_ID))
                .as("一笔交易的生命周期本就有「1 条待审 + 通过/驳回裁决行」，单列唯一键会误伤正常流程")
                .hasSize(3);
    }

    @Test
    @DisplayName("同一交易同一审核态重复写入被数据库拒绝（uk_trade_audit_trade_status）")
    void duplicatePendingRowIsRejectedByUniqueKey() {
        entityManager.persistAndFlush(newAudit(TRADE_ID, TradeAudit.AUDIT_PENDING));

        // 两张待审工单各自被「通过」= 两次结算，钱凭空多出来。
        // 这条断言是 A4 的库层闸门：它不依赖任何应用代码路径。
        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> entityManager.persistAndFlush(newAudit(TRADE_ID, TradeAudit.AUDIT_PENDING)));
        assertThat(thrown.getMessage()).isNotNull();
    }
}
