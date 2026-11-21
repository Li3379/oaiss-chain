package com.oaiss.chain.repository;

import com.oaiss.chain.entity.ReportReviewHistory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 审核事件 Repository（{@code report_review_history}，Phase 22 / REQ-S6-03）。
 *
 * <p>本次一次性给出全部方法，后续计划（22-02 的轮次列、22-03 的通过率与履历）
 * 只调用、不再改本接口——避免「每加一个读取点就动一次仓储」把事件语义摊薄。</p>
 *
 * <p><b>{@code MAX(round_no)} 的返回类型是 JPA 的已知坑：</b>Hibernate 对
 * {@code Integer} 字段的 {@code MAX()} 可能推导成 {@code Long}。这里按
 * {@code Optional<Integer>} 声明；若运行期出现
 * {@code ClassCastException} / {@code IllegalArgumentException: Cannot convert}，
 * 就把它改成 {@code Optional<Long>} 并在调用侧 {@code intValue()}——
 * 以实际编译/运行结果为准，别在这一步反复猜。</p>
 *
 * @author OAISS Team
 */
@Repository
public interface ReportReviewHistoryRepository extends JpaRepository<ReportReviewHistory, Long> {

    /**
     * 该报告当前的最高轮次；空表示尚无审核历史。
     *
     * <p>写入点用它算 {@code roundNo = MAX + 1}。必须只统计未删除的行，
     * 否则软删后会直接跳到下一个轮次号，详情页出现「第 3 次审核」却没有第 2 次。</p>
     */
    @Query("SELECT MAX(h.roundNo) FROM ReportReviewHistory h "
            + "WHERE h.reportId = :reportId AND h.deleted = false")
    Optional<Integer> findMaxRoundNoByReportId(@Param("reportId") Long reportId);

    /**
     * 某报告的完整审核事件流，按轮次升序（详情页「审核履历」区块）
     */
    List<ReportReviewHistory> findByReportIdAndDeletedFalseOrderByRoundNoAsc(Long reportId);

    /**
     * 某审核员的审核事件总数——通过率的分母
     */
    long countByReviewerIdAndDeletedFalse(Long reviewerId);

    /**
     * 某审核员按决定细分的事件数——通过率的分子（{@code decision=3}）
     * 与「驳回过多少」的独立指标（{@code decision=4}）
     */
    long countByReviewerIdAndDecisionAndDeletedFalse(Long reviewerId, Integer decision);
}
