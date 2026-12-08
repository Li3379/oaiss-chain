package com.oaiss.chain.repository;

import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.RegulatoryFinding;
import com.oaiss.chain.service.RegulatoryFindingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 推断线索的**并发去重**守卫（T-12-24）。
 *
 * <p>存在理由：顺序去重（「读 → 没有 → 写」两次串行调用）早已被
 * {@code RegulatoryFindingServiceTest} 覆盖，但它证明不了并发安全。
 * 真实风险是 ADMIN 双击或双标签同时触发：两个事务都查不到既有行 → 各写一行
 * → 同一观察周期出现两条重复线索，监管清单被自身重复项淹没。
 *
 * <p><b>为什么用 {@code NOT_SUPPORTED}：</b>{@code @DataJpaTest} 的测试方法默认在
 * 一个回滚事务里。setup 写入只存在于该事务，另一个连接上的 worker 看不到企业行，
 * {@code findByIdForUpdate} 会返回空并走 4001 分支——并发去重根本没被执行。
 * 因此测试方法自身不开事务，setup 用显式事务提交（也正因如此这里不能用
 * {@code TestEntityManager}：它要求调用方持有事务）。
 *
 * <p><b>为什么用 {@code TransactionTemplate(REQUIRES_NEW)}：</b>worker 必须各自持有
 * 独立事务，悲观锁才会真正互斥。若被外层事务合并，两个线程共享同一连接，
 * 锁退化为同一事务内的重入，测试会假绿。
 *
 * <p><b>为什么 mock {@code EnterpriseInferenceService}：</b>本守卫测的是线索落库的
 * 并发去重，与「AI 推断结果从哪来」无关。{@code @DataJpaTest} 只装配 JPA 切片，
 * 不会创建这个依赖 ML 的 bean；不 mock 它，上下文起不来，测的就不再是去重而是容器装配。
 * 真实推断链路由 {@code RegulatoryFindingServiceTest} 与 {@code EnterpriseInferenceService}
 * 自身的测试覆盖，此处不需要。
 */
@DataJpaTest
@ActiveProfiles("test")
@Import({RegulatoryFindingService.class, com.oaiss.chain.config.JpaAuditingConfiguration.class})
class RegulatoryFindingDedupeConcurrencyTest {

    /** 仅为让容器装配得起来；本测试不断言推断结果 */
    @org.springframework.boot.test.mock.mockito.MockBean
    private com.oaiss.chain.service.ml.EnterpriseInferenceService enterpriseInferenceService;

    @Autowired
    private EnterpriseRepository enterpriseRepository;

    @Autowired
    private RegulatoryFindingRepository findingRepository;

    @Autowired
    private RegulatoryFindingService findingService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate newTransaction() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx;
    }

    private Long enterpriseId;

    @BeforeEach
    void setUp() {
        Enterprise enterprise = Enterprise.builder()
                .userId(9001L)
                .enterpriseName("并发测试企业")
                .creditCode("91000000000000000X")
                .build();
        // @DataJpaTest 切片不启用 JPA Auditing（@EnableJpaAuditing 不在切片内），
        // 审计字段必须显式赋值，与 CarbonReportRepositoryTest 的做法一致。
        enterprise.setCreatedAt(java.time.LocalDateTime.now());
        enterprise.setUpdatedAt(java.time.LocalDateTime.now());
        // 必须提交：worker 的独立连接才看得见这行，否则 findByIdForUpdate 直接走 4001
        Enterprise saved = newTransaction().execute(status ->
                enterpriseRepository.saveAndFlush(enterprise));
        assertThat(saved).isNotNull();
        enterpriseId = saved.getId();
    }

    private EnterpriseInferenceResponse atRisk() {
        return EnterpriseInferenceResponse.builder()
                .enterpriseId(enterpriseId)
                .complianceStatus("at_risk")
                .isAnomaly(false)
                .riskFactors(List.of("credit_score_low"))
                .modelVersion("1.0.0")
                .build();
    }

    /**
     * 测试方法自身不开事务：否则 setup 的行对 worker 不可见（见类注释）。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("同一 (enterprise, rule, period) 双线程并行调用：最终恰好 1 行")
    void concurrentRecordFromInference_producesExactlyOneRow() throws Exception {
        TransactionTemplate tx = newTransaction();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<RegulatoryFinding> first = pool.submit(() -> {
                start.await();
                return tx.execute(status ->
                        findingService.recordFromInference(enterpriseId, atRisk(), 2026)
                                .orElseThrow());
            });
            Future<RegulatoryFinding> second = pool.submit(() -> {
                start.await();
                return tx.execute(status ->
                        findingService.recordFromInference(enterpriseId, atRisk(), 2026)
                                .orElseThrow());
            });

            start.countDown();

            RegulatoryFinding a = first.get(30, TimeUnit.SECONDS);
            RegulatoryFinding b = second.get(30, TimeUnit.SECONDS);

            assertThat(a).isNotNull();
            assertThat(b).isNotNull();
            assertThat(a.getId())
                    .as("悲观锁下两次调用必须命中同一行（后到者读到先到者已提交的记录）")
                    .isEqualTo(b.getId());

            List<RegulatoryFinding> rows = findingRepository
                    .findByEnterpriseIdAndRuleCodeAndDeletedFalseOrderByCreatedAtDesc(
                            enterpriseId, RegulatoryFinding.RULE_AI_COMPLIANCE_RISK);
            assertThat(rows)
                    .as("若去掉 findByIdForUpdate 的悲观写锁，这里会出现 2 行——读-判-写仍是竞态")
                    .hasSize(1);
            assertThat(rows.get(0).getEvidence()).startsWith("[AI_INFERENCE period=2026]");
        } finally {
            pool.shutdownNow();
        }
    }
}