package com.oaiss.chain.repository;

import com.oaiss.chain.entity.Enterprise;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 企业数据访问层集成测试
 *
 * @author OAISS Team
 */
@DataJpaTest
@ActiveProfiles("test")
class EnterpriseRepositoryTest {

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private EnterpriseRepository enterpriseRepository;

    private Enterprise enterprise1;
    private Enterprise enterprise2;
    private Enterprise deletedEnterprise;

    @BeforeEach
    void setUp() {
        LocalDateTime now = LocalDateTime.now();
        
        entityManager.getEntityManager().createQuery("DELETE FROM Enterprise").executeUpdate();
        entityManager.flush();

        // 创建测试企业1 - 未认证状态
        enterprise1 = Enterprise.builder()
                .userId(1001L)
                .enterpriseName("绿色科技有限公司")
                .creditCode("91110108MA01ABCD12")
                .address("北京市海淀区中关村大街1号")
                .contactPerson("张三")
                .contactPhone("13800138001")
                .industry("制造业")
                .scale("大型")
                .licenseUrl("https://example.com/license1.pdf")
                .certStatus(0)
                .build();
        enterprise1.setDeleted(false);
        enterprise1.setCreatedAt(now);
        enterprise1.setUpdatedAt(now);

        // 创建测试企业2 - 已认证状态
        enterprise2 = Enterprise.builder()
                .userId(1002L)
                .enterpriseName("环保科技股份有限公司")
                .creditCode("91110108MA01EFGH34")
                .address("上海市浦东新区张江高科技园区")
                .contactPerson("李四")
                .contactPhone("13800138002")
                .industry("环保")
                .scale("中型")
                .licenseUrl("https://example.com/license2.pdf")
                .certStatus(2)
                .build();
        enterprise2.setDeleted(false);
        enterprise2.setCreatedAt(now);
        enterprise2.setUpdatedAt(now);

        // 创建已删除的企业 - 认证中状态
        deletedEnterprise = Enterprise.builder()
                .userId(1003L)
                .enterpriseName("已删除企业")
                .creditCode("91110108MA01IJKL56")
                .address("广州市天河区天河路123号")
                .contactPerson("王五")
                .contactPhone("13800138003")
                .industry("服务业")
                .scale("小型")
                .certStatus(1)
                .build();
        deletedEnterprise.setDeleted(true);
        deletedEnterprise.setCreatedAt(now);
        deletedEnterprise.setUpdatedAt(now);

        // 持久化测试数据
        entityManager.persistAndFlush(enterprise1);
        entityManager.persistAndFlush(enterprise2);
        entityManager.persistAndFlush(deletedEnterprise);
    }

    // ==================== findByUserId 测试 ====================

    @Test
    @DisplayName("根据用户ID查找企业 - 存在时返回企业")
    void findByUserId_WhenExists_ShouldReturnEnterprise() {
        // When
        Optional<Enterprise> result = enterpriseRepository.findByUserId(1001L);

        // Then
        assertThat(result).isPresent();
        assertThat(result.get().getUserId()).isEqualTo(1001L);
        assertThat(result.get().getEnterpriseName()).isEqualTo("绿色科技有限公司");
        assertThat(result.get().getCreditCode()).isEqualTo("91110108MA01ABCD12");
    }

    @Test
    @DisplayName("根据用户ID查找企业 - 不存在时返回空")
    void findByUserId_WhenNotExists_ShouldReturnEmpty() {
        // When
        Optional<Enterprise> result = enterpriseRepository.findByUserId(9999L);

        // Then
        assertThat(result).isEmpty();
    }

    // ==================== findByCreditCode 测试 ====================

    @Test
    @DisplayName("根据信用代码查找企业 - 存在时返回企业")
    void findByCreditCode_WhenExists_ShouldReturnEnterprise() {
        // When
        Optional<Enterprise> result = enterpriseRepository.findByCreditCode("91110108MA01EFGH34");

        // Then
        assertThat(result).isPresent();
        assertThat(result.get().getCreditCode()).isEqualTo("91110108MA01EFGH34");
        assertThat(result.get().getEnterpriseName()).isEqualTo("环保科技股份有限公司");
        assertThat(result.get().getCertStatus()).isEqualTo(2);
    }

    @Test
    @DisplayName("根据信用代码查找企业 - 不存在时返回空")
    void findByCreditCode_WhenNotExists_ShouldReturnEmpty() {
        // When
        Optional<Enterprise> result = enterpriseRepository.findByCreditCode("91110108MA01NOTFOUND");

        // Then
        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("根据信用代码查找企业 - 精确匹配验证")
    void findByCreditCode_ShouldMatchExactly() {
        // When - 使用部分信用代码查询
        Optional<Enterprise> result = enterpriseRepository.findByCreditCode("91110108MA01ABCD");

        // Then - 不应该匹配（需要完整18位）
        assertThat(result).isEmpty();
    }

    // ==================== existsByCreditCode 测试 ====================

    @Test
    @DisplayName("检查信用代码是否存在 - 存在时返回true")
    void existsByCreditCode_WhenExists_ShouldReturnTrue() {
        // When
        boolean exists = enterpriseRepository.existsByCreditCode("91110108MA01ABCD12");

        // Then
        assertThat(exists).isTrue();
    }

    @Test
    @DisplayName("检查信用代码是否存在 - 不存在时返回false")
    void existsByCreditCode_WhenNotExists_ShouldReturnFalse() {
        // When
        boolean exists = enterpriseRepository.existsByCreditCode("91110108MA01NEWCODE");

        // Then
        assertThat(exists).isFalse();
    }

    @Test
    @DisplayName("检查信用代码是否存在 - 已删除企业的信用代码仍然存在")
    void existsByCreditCode_DeletedEnterprise_ShouldStillExist() {
        // When
        boolean exists = enterpriseRepository.existsByCreditCode("91110108MA01IJKL56");

        // Then - 即使企业已删除，信用代码仍然存在数据库中
        assertThat(exists).isTrue();
    }

    // ==================== findByCertStatusAndDeletedFalse 测试 ====================

    @Test
    @DisplayName("根据认证状态查询未删除企业 - 查询未认证企业")
    void findByCertStatusAndDeletedFalse_Unauthenticated_ShouldReturnUndeleted() {
        // Given
        Pageable pageable = PageRequest.of(0, 10);

        // When
        Page<Enterprise> result = enterpriseRepository.findByCertStatusAndDeletedFalse(0, pageable);

        // Then
        assertThat(result.getContent()).hasSize(1);
        assertThat(result.getContent().get(0).getCertStatus()).isEqualTo(0);
        assertThat(result.getContent().get(0).getEnterpriseName()).isEqualTo("绿色科技有限公司");
        assertThat(result.getContent().get(0).getDeleted()).isFalse();
    }

    @Test
    @DisplayName("根据认证状态查询未删除企业 - 查询已认证企业")
    void findByCertStatusAndDeletedFalse_Certified_ShouldReturnUndeleted() {
        // Given
        Pageable pageable = PageRequest.of(0, 10);

        // When
        Page<Enterprise> result = enterpriseRepository.findByCertStatusAndDeletedFalse(2, pageable);

        // Then
        assertThat(result.getContent()).hasSize(1);
        assertThat(result.getContent().get(0).getCertStatus()).isEqualTo(2);
        assertThat(result.getContent().get(0).getEnterpriseName()).isEqualTo("环保科技股份有限公司");
    }

    @Test
    @DisplayName("根据认证状态查询未删除企业 - 排除已删除企业")
    void findByCertStatusAndDeletedFalse_ShouldExcludeDeleted() {
        // Given - deletedEnterprise的certStatus为1（认证中）
        Pageable pageable = PageRequest.of(0, 10);

        // When
        Page<Enterprise> result = enterpriseRepository.findByCertStatusAndDeletedFalse(1, pageable);

        // Then - 应该返回空，因为认证中状态的企业已被删除
        assertThat(result.getContent()).isEmpty();
    }

    @Test
    @DisplayName("根据认证状态查询未删除企业 - 不存在的认证状态")
    void findByCertStatusAndDeletedFalse_NonExistentStatus_ShouldReturnEmpty() {
        // Given
        Pageable pageable = PageRequest.of(0, 10);

        // When - 认证状态3（认证失败）
        Page<Enterprise> result = enterpriseRepository.findByCertStatusAndDeletedFalse(3, pageable);

        // Then
        assertThat(result.getContent()).isEmpty();
    }

    // ==================== findByDeletedFalse 测试 ====================

    @Test
    @DisplayName("查询所有未删除企业 - 返回所有未删除的记录")
    void findByDeletedFalse_ShouldReturnAllUndeleted() {
        // Given
        Pageable pageable = PageRequest.of(0, 10);

        // When
        Page<Enterprise> result = enterpriseRepository.findByDeletedFalse(pageable);

        // Then
        assertThat(result.getContent()).hasSize(2);
        assertThat(result.getContent())
                .extracting(Enterprise::getDeleted)
                .allMatch(deleted -> !deleted);
    }

    @Test
    @DisplayName("查询所有未删除企业 - 排除已删除企业")
    void findByDeletedFalse_ShouldExcludeDeleted() {
        // Given
        Pageable pageable = PageRequest.of(0, 10);

        // When
        Page<Enterprise> result = enterpriseRepository.findByDeletedFalse(pageable);

        // Then
        List<String> names = result.getContent().stream()
                .map(Enterprise::getEnterpriseName)
                .toList();
        assertThat(names).containsExactlyInAnyOrder("绿色科技有限公司", "环保科技股份有限公司");
        assertThat(names).doesNotContain("已删除企业");
    }

    @Test
    @DisplayName("查询所有未删除企业 - 分页测试")
    void findByDeletedFalse_Pagination_ShouldWorkCorrectly() {
        // Given - 创建更多未删除的企业
        LocalDateTime now = LocalDateTime.now();
        Enterprise enterprise3 = Enterprise.builder()
                .userId(1004L)
                .enterpriseName("第三家企业")
                .creditCode("91110108MA01MNOP78")
                .certStatus(0)
                .build();
        enterprise3.setDeleted(false);
        enterprise3.setCreatedAt(now);
        enterprise3.setUpdatedAt(now);
        entityManager.persistAndFlush(enterprise3);

        // When - 第一页，每页2条
        Pageable firstPage = PageRequest.of(0, 2);
        Page<Enterprise> firstResult = enterpriseRepository.findByDeletedFalse(firstPage);

        // Then
        assertThat(firstResult.getContent()).hasSize(2);
        assertThat(firstResult.getTotalElements()).isEqualTo(3);
        assertThat(firstResult.getTotalPages()).isEqualTo(2);
        assertThat(firstResult.hasNext()).isTrue();

        // When - 第二页
        Pageable secondPage = PageRequest.of(1, 2);
        Page<Enterprise> secondResult = enterpriseRepository.findByDeletedFalse(secondPage);

        // Then
        assertThat(secondResult.getContent()).hasSize(1);
        assertThat(secondResult.hasNext()).isFalse();
    }

    @Test
    @DisplayName("查询所有未删除企业 - 空结果场景")
    void findByDeletedFalse_WhenAllDeleted_ShouldReturnEmpty() {
        // Given - 删除所有企业
        entityManager.clear();
        enterpriseRepository.deleteAll();

        LocalDateTime now = LocalDateTime.now();
        Enterprise newDeleted = Enterprise.builder()
                .userId(2001L)
                .enterpriseName("新的已删除企业")
                .creditCode("91110108MA01QRST90")
                .certStatus(0)
                .build();
        newDeleted.setDeleted(true);
        newDeleted.setCreatedAt(now);
        newDeleted.setUpdatedAt(now);
        entityManager.persistAndFlush(newDeleted);

        Pageable pageable = PageRequest.of(0, 10);

        // When
        Page<Enterprise> result = enterpriseRepository.findByDeletedFalse(pageable);

        // Then
        assertThat(result.getContent()).isEmpty();
        assertThat(result.getTotalElements()).isZero();
    }

    // ==================== 数据完整性测试 ====================

    // 说明：原 dataIntegrity_CarbonQuotaPrecision_ShouldBePreserved 已删除。
    // 所测的 four carbon_* 列已在 Phase 17 从 V1 的 enterprise 表移除（D-18-01），
    // 余额精度由 QuotaAccountRepositoryTest.save_thenFindByEnterpriseId_roundTripsAllFourBalances 承担。

    @Test
    @DisplayName("数据完整性 - 默认值验证")
    void dataIntegrity_DefaultValues_ShouldBeSet() {
        // Given
        LocalDateTime now = LocalDateTime.now();
        Enterprise enterprise = Enterprise.builder()
                .userId(4001L)
                .enterpriseName("默认值测试企业")
                .creditCode("91110108MA01YZAB34")
                .build();
        enterprise.setDeleted(false);
        enterprise.setCreatedAt(now);
        enterprise.setUpdatedAt(now);

        // When
        Enterprise saved = entityManager.persistAndFlush(enterprise);

        // Then
        assertThat(saved.getCertStatus()).isEqualTo(0);
    }

    @Test
    @DisplayName("唯一性约束 - userId必须唯一")
    void uniqueness_UserId_ShouldBeUnique() {
        // Given
        LocalDateTime now = LocalDateTime.now();
        Enterprise first = Enterprise.builder()
                .userId(5001L)
                .enterpriseName("第一个企业")
                .creditCode("91110108MA01CDEF56")
                .build();
        first.setDeleted(false);
        first.setCreatedAt(now);
        first.setUpdatedAt(now);
        entityManager.persistAndFlush(first);

        Enterprise duplicate = Enterprise.builder()
                .userId(5001L) // 相同的userId
                .enterpriseName("重复用户ID企业")
                .creditCode("91110108MA01GHIJ78")
                .build();
        duplicate.setDeleted(false);
        duplicate.setCreatedAt(now);
        duplicate.setUpdatedAt(now);

        // When & Then - Hibernate throws ConstraintViolationException for unique constraint violations
        org.junit.jupiter.api.Assertions.assertThrows(
                org.hibernate.exception.ConstraintViolationException.class,
                () -> {
                    entityManager.persistAndFlush(duplicate);
                }
        );
    }

    @Test
    @DisplayName("唯一性约束 - creditCode必须唯一")
    void uniqueness_CreditCode_ShouldBeUnique() {
        // Given
        LocalDateTime now = LocalDateTime.now();
        Enterprise first = Enterprise.builder()
                .userId(6001L)
                .enterpriseName("第一个企业")
                .creditCode("91110108MA01KLMN90")
                .build();
        first.setDeleted(false);
        first.setCreatedAt(now);
        first.setUpdatedAt(now);
        entityManager.persistAndFlush(first);

        Enterprise duplicate = Enterprise.builder()
                .userId(6002L)
                .enterpriseName("重复信用代码企业")
                .creditCode("91110108MA01KLMN90") // 相同的creditCode
                .build();
        duplicate.setDeleted(false);
        duplicate.setCreatedAt(now);
        duplicate.setUpdatedAt(now);

        // When & Then - Hibernate throws ConstraintViolationException for unique constraint violations
        org.junit.jupiter.api.Assertions.assertThrows(
                org.hibernate.exception.ConstraintViolationException.class,
                () -> {
                    entityManager.persistAndFlush(duplicate);
                }
        );
    }

    // ==================== enterprise_category round-trip（Phase 20 D-20-00） ====================

    @Test
    @DisplayName("企业类别 - 保存带类别的实体，clear 后能读回同一个值")
    void savesAndReadsEnterpriseCategory() {
        // Given - userId / creditCode 取未被既有夹具占用的大数值，避开唯一键
        LocalDateTime now = LocalDateTime.now();
        Enterprise withCategory = Enterprise.builder()
                .userId(6101L)
                .enterpriseName("发电口径企业")
                .creditCode("91110108MA01CATG01")
                .certStatus(2)
                .enterpriseCategory("POWER_GEN")
                .build();
        withCategory.setDeleted(false);
        withCategory.setCreatedAt(now);
        withCategory.setUpdatedAt(now);

        // When - 真正落库再 detach，避免读到持久化上下文里同一个实例
        Enterprise saved = entityManager.persistAndFlush(withCategory);
        Long id = saved.getId();
        entityManager.clear();

        // Then
        Enterprise reloaded = enterpriseRepository.findById(id).orElseThrow();
        assertThat(reloaded.getEnterpriseCategory())
                .as("enterprise_category 必须能往返存取：写入 POWER_GEN 后读回 POWER_GEN"
                        + "（Phase 20 D-20-00 要求该列是一等业务列）")
                .isEqualTo("POWER_GEN");
    }

    @Test
    @DisplayName("企业类别 - 未设置类别时读回 null 而不是空串")
    void nullEnterpriseCategoryReadsBackAsNull() {
        // Given - 不设 enterpriseCategory
        LocalDateTime now = LocalDateTime.now();
        Enterprise withoutCategory = Enterprise.builder()
                .userId(6102L)
                .enterpriseName("未标注类别企业")
                .creditCode("91110108MA01CATG02")
                .certStatus(2)
                .build();
        withoutCategory.setDeleted(false);
        withoutCategory.setCreatedAt(now);
        withoutCategory.setUpdatedAt(now);

        // When
        Enterprise saved = entityManager.persistAndFlush(withoutCategory);
        Long id = saved.getId();
        entityManager.clear();

        // Then - 必须是 null：NULL 承载「制造业不适用 / 未标注待补全」两种真实语义，
        // 空串会把它们抹成第三态，D-20-00 的缺值降级分支就无从判断
        assertThat(enterpriseRepository.findById(id).orElseThrow().getEnterpriseCategory())
                .as("未设置 enterprise_category 时必须读回 null 而不是空串（D-20-00 的双 NULL 语义）")
                .isNull();
    }

    // ==================== Batch 1: 交易对手搜索 ====================

    @Test
    @DisplayName("searchForCounterparty 按企业名称模糊匹配（忽略大小写）")
    void searchForCounterparty_byName() {
        Page<Enterprise> page = enterpriseRepository.searchForCounterparty(
                "绿色", null, PageRequest.of(0, 10));

        assertThat(page.getContent())
                .extracting(Enterprise::getUserId)
                .contains(1001L)
                .doesNotContain(1002L);
    }

    @Test
    @DisplayName("searchForCounterparty 按统一社会信用代码模糊匹配")
    void searchForCounterparty_byCreditCode() {
        // 取实体真实信用码的前 6 位作为关键词，避免硬编码（夹具值可能被脱敏占位符替换）
        String prefix = enterprise1.getCreditCode().substring(0, 6);
        Page<Enterprise> page = enterpriseRepository.searchForCounterparty(
                prefix, null, PageRequest.of(0, 10));

        assertThat(page.getContent())
                .extracting(Enterprise::getUserId)
                .contains(1001L);
    }

    @Test
    @DisplayName("searchForCounterparty 排除指定企业自身")
    void searchForCounterparty_excludesSelf() {
        Page<Enterprise> page = enterpriseRepository.searchForCounterparty(
                "科技", enterprise1.getId(), PageRequest.of(0, 10));

        assertThat(page.getContent())
                .extracting(Enterprise::getId)
                .doesNotContain(enterprise1.getId());
    }

    @Test
    @DisplayName("searchForCounterparty selfId 为 null 时不过滤（ADMIN 无关联企业场景）")
    void searchForCounterparty_nullSelfId() {
        Page<Enterprise> page = enterpriseRepository.searchForCounterparty(
                "科技", null, PageRequest.of(0, 10));

        // NULL 场景必须能返回结果；若 JPQL 写成 e.id <> :selfId 则会因 id <> NULL 恒 UNKNOWN 而返回 0 行
        assertThat(page.getContent()).isNotEmpty();
    }

    @Test
    @DisplayName("searchForCounterparty 不返回已软删除企业")
    void searchForCounterparty_excludesDeleted() {
        Page<Enterprise> page = enterpriseRepository.searchForCounterparty(
                "已删除", null, PageRequest.of(0, 10));

        assertThat(page.getContent()).isEmpty();
    }
}
