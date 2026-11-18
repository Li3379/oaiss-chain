package com.oaiss.chain.repository;

import com.oaiss.chain.entity.MatchingResult;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/**
 * 撮合结果 Repository
 *
 * @author OAISS Team
 */
public interface MatchingResultRepository extends JpaRepository<MatchingResult, Long> {

    /**
     * 查询与指定用户相关的撮合结果（作为买方或卖方）
     */
    @Query("SELECT m FROM MatchingResult m WHERE m.deleted = false AND (m.buyerId = :userId OR m.sellerId = :userId)")
    Page<MatchingResult> findByUserIdRelated(@Param("userId") Long userId, Pageable pageable);

    /**
     * 分页查询所有撮合结果
     */
    Page<MatchingResult> findByDeletedFalse(Pageable pageable);

    /**
     * 查询最近一条撮合结果（撮合控制台展示「上次出清时间」）
     */
    Optional<MatchingResult> findFirstByDeletedFalseOrderByCreatedAtDesc();

    /**
     * 按成交交易反查撮合记录（BUG-06：审核通过/驳回时定位买方挂单锁定额）。
     *
     * <p>一笔成交交易对应一条撮合记录，故返回 {@code Optional} 而非 {@code List}。
     */
    Optional<MatchingResult> findFirstByTransactionIdAndDeletedFalse(Long transactionId);
}
