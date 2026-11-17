package com.oaiss.chain.repository;

import com.oaiss.chain.entity.ReportReviewHistory;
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
 * ReportReviewHistoryRepository 持久化往返测试。
 *
 * <p>H2 schema 由实体的 {@code @Table} 元数据经 {@code create-drop} 生成，
 * 因此 {@code ukReportRound_isEnforced} 直接检验实体侧的
 * {@code @UniqueConstraint(name = "uk_report_round", columnNames = {"report_id","round"})}：
 * 实体不声明该约束，H2 就不会建出唯一键，第二次 flush 不会抛异常，测试必红。
 *
 * @author OAISS Team
 */
@DataJpaTest
@ActiveProfiles("test")
@DisplayName("审核轮次仓储测试")
class ReportReviewHistoryRepositoryTest {

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private ReportReviewHistoryRepository reportReviewHistoryRepository;

    @BeforeEach
    void setUp() {
        entityManager.getEntityManager().createQuery("DELETE FROM ReportReviewHistory").executeUpdate();
        entityManager.flush();
    }

    private ReportReviewHistory newHistory(Long reportId, Integer round, Integer decision) {
        LocalDateTime now = LocalDateTime.now();
        ReportReviewHistory history = ReportReviewHistory.builder()
                .reportId(reportId)
                .round(round)
                .reviewerId(7001L)
                .decision(decision)
                .comment("第 " + round + " 轮审核意见")
                .reviewedAt(now)
                .build();
        history.setDeleted(false);
        history.setCreatedAt(now);
        history.setUpdatedAt(now);
        return history;
    }

    @Test
    @DisplayName("保存后按报告ID查询 - 结果按轮次正序")
    void save_thenFindByReportId_orderedByRound() {
        // Given - 刻意先写 round=2 再写 round=1，验证排序来自查询而非插入顺序
        entityManager.persistAndFlush(newHistory(5001L, 2, 2));
        entityManager.persistAndFlush(newHistory(5001L, 1, 1));

        // When
        List<ReportReviewHistory> found = reportReviewHistoryRepository
                .findByReportIdAndDeletedFalseOrderByRoundAsc(5001L);

        // Then
        assertThat(found).hasSize(2);
        assertThat(found).extracting(ReportReviewHistory::getRound)
                .containsExactly(1, 2);
        assertThat(found).extracting(ReportReviewHistory::getDecision)
                .containsExactly(1, 2);
    }

    @Test
    @DisplayName("uk_report_round 唯一约束 - 同一报告同一轮次第二次 flush 必须抛异常")
    void ukReportRound_isEnforced() {
        // Given
        entityManager.persistAndFlush(newHistory(5002L, 1, 1));

        // When / Then
        ReportReviewHistory duplicate = newHistory(5002L, 1, 2);
        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> entityManager.persistAndFlush(duplicate));
        assertThat(thrown.getMessage()).isNotNull();
    }

    @Test
    @DisplayName("decision 映射 - 写入 2 读回仍是 2，未错位")
    void decision_isStoredAsTinyint() {
        // Given
        entityManager.persistAndFlush(newHistory(5003L, 1, 2));

        // When
        Optional<ReportReviewHistory> found = reportReviewHistoryRepository
                .findByReportIdAndRoundAndDeletedFalse(5003L, 1);

        // Then
        assertThat(found).isPresent();
        assertThat(found.get().getDecision()).isEqualTo(2);
    }

    @Test
    @DisplayName("countByReportIdAndDeletedFalse - 只数未删除的轮次")
    void countByReportIdAndDeletedFalse_excludesSoftDeleted() {
        // Given
        entityManager.persistAndFlush(newHistory(5004L, 1, 1));
        entityManager.persistAndFlush(newHistory(5004L, 2, 3));
        ReportReviewHistory softDeleted = newHistory(5004L, 3, 2);
        softDeleted.setDeleted(true);
        entityManager.persistAndFlush(softDeleted);

        // Then
        assertThat(reportReviewHistoryRepository.countByReportIdAndDeletedFalse(5004L)).isEqualTo(2);
    }

    @Test
    @DisplayName("不同报告可以使用相同轮次号 - 唯一键是二元组")
    void ukReportRound_allowsSameRoundAcrossReports() {
        // Given
        entityManager.persistAndFlush(newHistory(5005L, 1, 1));

        // When
        entityManager.persistAndFlush(newHistory(5006L, 1, 2));

        // Then
        assertThat(reportReviewHistoryRepository
                .findByReportIdAndRoundAndDeletedFalse(5006L, 1)).isPresent();
    }
}