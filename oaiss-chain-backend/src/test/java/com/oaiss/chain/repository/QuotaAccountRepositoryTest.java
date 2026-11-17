package com.oaiss.chain.repository;

import com.oaiss.chain.entity.QuotaAccount;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * QuotaAccountRepository 持久化往返测试。
 *
 * <p>本测试是 <b>真实持久化往返</b>：数据经 Hibernate 落进 H2，再经 Repository 派生查询读回，
 * 断言的是实体映射与查询派生是否正确。H2 schema 由 {@code ddl-auto: create-drop} 从
 * <b>实体元数据</b>生成，因此本测试同时证明了「实体自洽」；实体与 V1 的逐列一致性由
 * 18-06 的真实 MySQL {@code validate} 启动证明（两者互补，缺一不可）。
 *
 * @author OAISS Team
 */
@DataJpaTest
@ActiveProfiles("test")
@DisplayName("配额账户仓储测试")
class QuotaAccountRepositoryTest {

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private QuotaAccountRepository quotaAccountRepository;

    @BeforeEach
    void setUp() {
        entityManager.getEntityManager().createQuery("DELETE FROM QuotaAccount").executeUpdate();
        entityManager.flush();
    }

    /**
     * 构造一条未删除的账户记录，补齐 BaseEntity 的审计列。
     */
    private QuotaAccount newAccount(Long enterpriseId, String total, String used,
                                    String tradable, String frozen, boolean deleted) {
        LocalDateTime now = LocalDateTime.now();
        QuotaAccount account = QuotaAccount.builder()
                .enterpriseId(enterpriseId)
                .total(new BigDecimal(total))
                .used(new BigDecimal(used))
                .tradable(new BigDecimal(tradable))
                .frozen(new BigDecimal(frozen))
                .build();
        account.setDeleted(deleted);
        account.setCreatedAt(now);
        account.setUpdatedAt(now);
        return account;
    }

    @Test
    @DisplayName("保存后按企业ID读回 - 四个余额逐字段往返一致")
    void save_thenFindByEnterpriseId_roundTripsAllFourBalances() {
        // Given
        QuotaAccount account = newAccount(9001L,
                "50000.0000", "12000.0000", "38000.0000", "0.0000", false);
        entityManager.persistAndFlush(account);

        // When
        Optional<QuotaAccount> found = quotaAccountRepository
                .findByEnterpriseIdAndDeletedFalse(9001L);

        // Then
        assertThat(found).isPresent();
        QuotaAccount read = found.get();
        assertThat(read.getEnterpriseId()).isEqualTo(9001L);
        // BigDecimal 的 scale 差异会让 isEqualTo 假失败，必须用 isEqualByComparingTo
        assertThat(read.getTotal()).isEqualByComparingTo("50000.0000");
        assertThat(read.getUsed()).isEqualByComparingTo("12000.0000");
        assertThat(read.getTradable()).isEqualByComparingTo("38000.0000");
        assertThat(read.getFrozen()).isEqualByComparingTo("0.0000");
        // 恒等式 total = used + tradable + frozen
        assertThat(read.getUsed().add(read.getTradable()).add(read.getFrozen()))
                .isEqualByComparingTo(read.getTotal());
    }

    @Test
    @DisplayName("按企业ID查询 - 已逻辑删除的账户不返回")
    void findByEnterpriseIdAndDeletedFalse_excludesSoftDeleted() {
        // Given
        entityManager.persistAndFlush(newAccount(9002L,
                "1000.0000", "0.0000", "1000.0000", "0.0000", true));

        // When
        Optional<QuotaAccount> found = quotaAccountRepository
                .findByEnterpriseIdAndDeletedFalse(9002L);

        // Then
        assertThat(found).isEmpty();
    }

    @Test
    @DisplayName("uk_enterprise 唯一约束 - 同一企业连写两行第二次 flush 必须抛异常")
    void ukEnterprise_isEnforced() {
        // Given
        entityManager.persistAndFlush(newAccount(9003L,
                "100.0000", "0.0000", "100.0000", "0.0000", false));

        // When / Then
        QuotaAccount duplicate = newAccount(9003L,
                "200.0000", "0.0000", "200.0000", "0.0000", false);

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> {
            entityManager.persistAndFlush(duplicate);
        });
        assertThat(thrown.getMessage()).isNotNull();
    }

    @Test
    @DisplayName("批量按企业ID查询 - 只返回被请求的企业")
    void findByEnterpriseIdInAndDeletedFalse_returnsOnlyRequested() {
        // Given
        entityManager.persistAndFlush(newAccount(9004L,
                "100.0000", "0.0000", "100.0000", "0.0000", false));
        entityManager.persistAndFlush(newAccount(9005L,
                "200.0000", "0.0000", "200.0000", "0.0000", false));
        entityManager.persistAndFlush(newAccount(9006L,
                "300.0000", "0.0000", "300.0000", "0.0000", false));

        // When
        List<QuotaAccount> found = quotaAccountRepository
                .findByEnterpriseIdInAndDeletedFalse(List.of(9004L, 9005L));

        // Then
        assertThat(found).hasSize(2);
        assertThat(found).extracting(QuotaAccount::getEnterpriseId)
                .containsExactlyInAnyOrder(9004L, 9005L);
    }

    @Test
    @DisplayName("existsByEnterpriseIdAndDeletedFalse - 存在返回 true，已删除/不存在返回 false")
    void existsByEnterpriseIdAndDeletedFalse_reflectsUnitState() {
        // Given
        entityManager.persistAndFlush(newAccount(9007L,
                "10.0000", "0.0000", "10.0000", "0.0000", false));
        entityManager.persistAndFlush(newAccount(9008L,
                "10.0000", "0.0000", "10.0000", "0.0000", true));

        // Then
        assertThat(quotaAccountRepository.existsByEnterpriseIdAndDeletedFalse(9007L)).isTrue();
        assertThat(quotaAccountRepository.existsByEnterpriseIdAndDeletedFalse(9008L)).isFalse();
        assertThat(quotaAccountRepository.existsByEnterpriseIdAndDeletedFalse(9999L)).isFalse();
    }
}