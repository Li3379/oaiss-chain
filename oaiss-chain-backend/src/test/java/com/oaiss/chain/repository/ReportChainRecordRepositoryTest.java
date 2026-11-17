package com.oaiss.chain.repository;

import com.oaiss.chain.entity.ReportChainRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * ReportChainRecordRepository 持久化往返测试。
 *
 * <p>{@code ukEntity_isEnforcedPerEntityType} 是本类的核心：它同时证明
 * 「唯一键存在」与「唯一键是 {@code (entity_type, entity_id)} 二元组而非单列」。
 * 只断言「重复抛异常」会被单列唯一键蒙混过关，所以必须再断言
 * {@code (TRADE, 100)} 与 {@code (REPORT, 100)} 能共存。
 *
 * @author OAISS Team
 */
@DataJpaTest
@ActiveProfiles("test")
@DisplayName("链上存证仓储测试")
class ReportChainRecordRepositoryTest {

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private ReportChainRecordRepository reportChainRecordRepository;

    @BeforeEach
    void setUp() {
        entityManager.getEntityManager().createQuery("DELETE FROM ReportChainRecord").executeUpdate();
        entityManager.flush();
    }

    private ReportChainRecord newRecord(String entityType, Long entityId, String txHash,
                                        Long blockNumber, String chainMark, Long markedBy) {
        LocalDateTime now = LocalDateTime.now();
        ReportChainRecord record = ReportChainRecord.builder()
                .entityType(entityType)
                .entityId(entityId)
                .txHash(txHash)
                .blockNumber(blockNumber)
                .chainMark(chainMark)
                .chainMarkReason("test fixture")
                .markedAt(now)
                .markedBy(markedBy)
                .build();
        record.setDeleted(false);
        record.setCreatedAt(now);
        record.setUpdatedAt(now);
        return record;
    }

    @Test
    @DisplayName("保存后按 (entityType, entityId) 读回 - 哈希与区块高度一致")
    void save_thenFindByEntityKey() {
        // Given
        entityManager.persistAndFlush(newRecord(ReportChainRecord.ENTITY_TYPE_REPORT, 100L,
                "0xabc123", 880001L, "CONFIRMED", 42L));

        // When
        Optional<ReportChainRecord> found = reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, 100L);

        // Then
        assertThat(found).isPresent();
        ReportChainRecord read = found.get();
        assertThat(read.getTxHash()).isEqualTo("0xabc123");
        assertThat(read.getBlockNumber()).isEqualTo(880001L);
        assertThat(read.getChainMark()).isEqualTo("CONFIRMED");
        assertThat(read.getMarkedBy()).isEqualTo(42L);
    }

    @Test
    @DisplayName("uk_entity 唯一约束 - 同类型同实体重复抛异常，不同类型可共存")
    void ukEntity_isEnforcedPerEntityType() {
        // Given
        entityManager.persistAndFlush(newRecord(ReportChainRecord.ENTITY_TYPE_REPORT, 100L,
                "0xfirst", 1L, "CONFIRMED", null));

        // When / Then 1 - (TRADE, 100) 与 (REPORT, 100) 必须共存（证明唯一键是二元组）。
        // 先做共存断言，因为一旦下面的重复写入触发唯一键冲突，Hibernate Session
        // 即被标记为不一致（"don't flush the Session after an exception occurs"），
        // 之后再 flush 任何实体都会抛 AssertionFailure 而非约束异常。
        entityManager.persistAndFlush(newRecord(ReportChainRecord.ENTITY_TYPE_TRADE, 100L,
                "0xtrade", 3L, "CONFIRMED", null));

        assertThat(reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_TRADE, 100L))
                .isPresent();
        assertThat(reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_REPORT, 100L))
                .isPresent();

        // When / Then 2 - 同一 (REPORT, 100) 重复必须抛异常（本测试的最后一次写入）
        ReportChainRecord duplicate = newRecord(ReportChainRecord.ENTITY_TYPE_REPORT, 100L,
                "0xsecond", 2L, "CONFIRMED", null);
        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> entityManager.persistAndFlush(duplicate));
        assertThat(thrown.getMessage()).isNotNull();
    }

    @Test
    @DisplayName("markedBy 可空 - 允许写入并读回 null（SET NULL 语义前提）")
    void markedByNullable_isAllowed() {
        // Given
        entityManager.persistAndFlush(newRecord(ReportChainRecord.ENTITY_TYPE_PROJECT, 200L,
                "0xproj", 77L, "HISTORICAL_MOCK", null));

        // When
        Optional<ReportChainRecord> found = reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(ReportChainRecord.ENTITY_TYPE_PROJECT, 200L);

        // Then
        assertThat(found).isPresent();
        assertThat(found.get().getMarkedBy()).isNull();
        assertThat(found.get().getChainMark()).isEqualTo("HISTORICAL_MOCK");
    }

    @Test
    @DisplayName("按 txHash 反查存证记录")
    void findByTxHashAndDeletedFalse_returnsRecord() {
        // Given
        entityManager.persistAndFlush(newRecord(ReportChainRecord.ENTITY_TYPE_REPORT, 300L,
                "0xlookup", 900L, "CONFIRMED", 7L));

        // When
        Optional<ReportChainRecord> found = reportChainRecordRepository
                .findByTxHashAndDeletedFalse("0xlookup");

        // Then
        assertThat(found).isPresent();
        assertThat(found.get().getEntityType()).isEqualTo(ReportChainRecord.ENTITY_TYPE_REPORT);
        assertThat(found.get().getEntityId()).isEqualTo(300L);
    }

    @Test
    @DisplayName("按类型 + 存证标记查询 - 只返回该标记且未删除的记录")
    void findByEntityTypeAndChainMarkAndDeletedFalse_returnsOnlyMatching() {
        // Given
        LocalDateTime now = LocalDateTime.now();
        entityManager.persistAndFlush(newRecord(ReportChainRecord.ENTITY_TYPE_REPORT, 401L,
                "0xc1", 10L, "CONFIRMED", null));
        entityManager.persistAndFlush(newRecord(ReportChainRecord.ENTITY_TYPE_REPORT, 402L,
                "0xm1", 11L, "HISTORICAL_MOCK", null));

        ReportChainRecord softDeleted = newRecord(ReportChainRecord.ENTITY_TYPE_REPORT, 403L,
                "0xc2", 12L, "CONFIRMED", null);
        softDeleted.setDeleted(true);
        softDeleted.setCreatedAt(now);
        softDeleted.setUpdatedAt(now);
        entityManager.persistAndFlush(softDeleted);

        // When
        List<ReportChainRecord> confirmed = reportChainRecordRepository
                .findByEntityTypeAndChainMarkAndDeletedFalseOrderByMarkedAtDesc(
                        ReportChainRecord.ENTITY_TYPE_REPORT, "CONFIRMED");

        // Then
        assertThat(confirmed).hasSize(1);
        assertThat(confirmed.get(0).getEntityId()).isEqualTo(401L);
    }
}