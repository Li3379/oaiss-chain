package com.oaiss.chain.repository;

import com.oaiss.chain.entity.AuctionOrder;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 拍卖挂单 Repository
 *
 * @author OAISS Team
 */
public interface AuctionOrderRepository extends JpaRepository<AuctionOrder, Long> {

    /**
     * 查询用户的挂单
     */
    Page<AuctionOrder> findByUserIdAndDeletedFalse(Long userId, Pageable pageable);

    /**
     * 按主键查询未删除挂单（BUG-06：审核裁决时反查买方挂单的 {@code frozen_amount}）。
     *
     * <p>不用 {@code findById} 是为了与项目「软删除一律显式过滤」的约定保持一致——
     * {@code BaseEntity} 没有 {@code @SQLRestriction}，{@code findById} 会带出已删行。
     */
    java.util.Optional<AuctionOrder> findByIdAndDeletedFalse(Long id);

    /**
     * 查询买入挂单（按价格降序——最高优先）
     *
     * <p>完整键序：{@code price DESC, created_at ASC, id ASC}。
     *
     * <p><b>为什么必须带 id：</b>{@code created_at} 是秒级 {@code DATETIME}
     * （{@code V1__init_schema.sql}），同一秒挂出的两张单仅靠时间无法定序，
     * {@code id} 是 {@code IDENTITY} 自增单调，作为最终兜底键。
     *
     * <p>信誉分键由内存排序承担（见 {@code DoubleAuctionService#sortByPriceCreditThenTime}）——
     * 信誉分不在 {@code auction_order} 表上，无法进入派生查询；这是 D-05 的键序
     * 「price → credit → createdAt → id」在仓储层的对应部分。
     */
    List<AuctionOrder> findByDirectionAndStatusInAndDeletedFalseOrderByPriceDescCreatedAtAscIdAsc(Integer direction, List<Integer> statuses);

    /**
     * 查询卖出挂单（按价格升序——最低优先）
     *
     * <p>完整键序：{@code price ASC, created_at ASC, id ASC}。
     * 带 id 的理由与信誉键的归属同 {@link #findByDirectionAndStatusInAndDeletedFalseOrderByPriceDescCreatedAtAscIdAsc}。
     */
    List<AuctionOrder> findByDirectionAndStatusInAndDeletedFalseOrderByPriceAscCreatedAtAscIdAsc(Integer direction, List<Integer> statuses);

    /**
     * 分页查询挂单
     */
    Page<AuctionOrder> findByDirectionAndStatusAndDeletedFalse(Integer direction, Integer status, Pageable pageable);

    /**
     * 分页查询所有挂单
     */
    Page<AuctionOrder> findByDeletedFalse(Pageable pageable);

    /**
     * 查询用户指定方向和状态的挂单
     */
    Page<AuctionOrder> findByUserIdAndDirectionAndStatusAndDeletedFalse(Long userId, Integer direction, Integer status, Pageable pageable);

    /**
     * 查询用户指定方向的挂单
     */
    Page<AuctionOrder> findByUserIdAndDirectionAndDeletedFalse(Long userId, Integer direction, Pageable pageable);

    /**
     * 查询最近的60条挂单（按创建时间降序）
     */
    List<AuctionOrder> findTop60ByDeletedFalseOrderByCreatedAtDesc();

    /**
     * 检查用户在指定方向和状态下是否存在有效挂单（防范自成交/洗售交易）
     */
    boolean existsByUserIdAndDirectionAndStatusInAndDeletedFalse(Long userId, Integer direction, List<Integer> statuses);

    /**
     * 查询指定时间之后创建的有效挂单（按价格升序），供风控取当日挂单中位数参考
     */
    List<AuctionOrder> findByCreatedAtAfterAndDeletedFalseOrderByPriceAsc(java.time.LocalDateTime after);

    /**
     * 统计指定方向处于给定状态的挂单数（撮合控制台盘口规模展示）
     */
    long countByDirectionAndStatusInAndDeletedFalse(Integer direction, List<Integer> statuses);
}
