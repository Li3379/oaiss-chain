package com.oaiss.chain.repository;

import com.oaiss.chain.entity.ReportReviewHistory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 审核轮次 Repository。
 *
 * <p>「真值源」语义：本表每一行是某一轮审核的完整记录。{@code carbon_report} 上的
 * reviewer 三列只是最近一次的快照，查询历史必须走本 Repository。
 *
 * @author OAISS Team
 */
@Repository
public interface ReportReviewHistoryRepository extends JpaRepository<ReportReviewHistory, Long> {

    /**
     * 某报告的全部审核轮次，按轮次正序——审核轨迹页与合规追溯的主查询
     */
    List<ReportReviewHistory> findByReportIdAndDeletedFalseOrderByRoundAsc(Long reportId);

    /**
     * 某报告指定轮次的记录（{@code uk_report_round} 保证唯一）
     */
    Optional<ReportReviewHistory> findByReportIdAndRoundAndDeletedFalse(Long reportId, Integer round);

    /**
     * 某报告已发生的审核轮次数——下一轮次号的确定依据
     */
    long countByReportIdAndDeletedFalse(Long reportId);
}