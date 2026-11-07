package com.oaiss.chain.repository;

import com.oaiss.chain.entity.AuctionOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AuctionOrderRepository 数据访问层测试
 * 
 * @author OAISS Team
 */
@DataJpaTest
@ActiveProfiles("test")
@DisplayName("拍卖挂单仓储测试")
class AuctionOrderRepositoryTest {

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private AuctionOrderRepository auctionOrderRepository;

    private AuctionOrder buyOrder;
    private AuctionOrder sellOrder;

    @BeforeEach
    void setUp() {
        LocalDateTime now = LocalDateTime.now();
        
        // 创建买入挂单
        buyOrder = AuctionOrder.builder()
                .orderNo("AO20240101001")
                .userId(1L)
                .direction(1) // 买入
                .price(new BigDecimal("100.00"))
                .quantity(new BigDecimal("10.00"))
                .matchedQuantity(BigDecimal.ZERO)
                .status(0) // 待匹配
                .build();
        buyOrder.setDeleted(false);
        buyOrder.setCreatedAt(now);
        buyOrder.setUpdatedAt(now);

        // 创建卖出挂单
        sellOrder = AuctionOrder.builder()
                .orderNo("AO20240101002")
                .userId(2L)
                .direction(2) // 卖出
                .price(new BigDecimal("95.00"))
                .quantity(new BigDecimal("15.00"))
                .matchedQuantity(BigDecimal.ZERO)
                .status(0) // 待匹配
                .build();
        sellOrder.setDeleted(false);
        sellOrder.setCreatedAt(now);
        sellOrder.setUpdatedAt(now);
    }

    @Nested
    @DisplayName("findByUserIdAndDeletedFalse 测试")
    class FindByUserIdTests {

        @Test
        @DisplayName("根据用户ID查询挂单 - 应返回该用户的挂单")
        void findByUserIdAndDeletedFalse_ShouldReturnUserOrders() {
            // Given
            entityManager.persistAndFlush(buyOrder);
            entityManager.persistAndFlush(sellOrder);
            Pageable pageable = PageRequest.of(0, 10);

            // When
            Page<AuctionOrder> result = auctionOrderRepository.findByUserIdAndDeletedFalse(1L, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).getUserId()).isEqualTo(1L);
        }

        @Test
        @DisplayName("根据用户ID查询挂单 - 无挂单时返回空页")
        void findByUserIdAndDeletedFalse_WhenNoOrders_ShouldReturnEmpty() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);

            // When
            Page<AuctionOrder> result = auctionOrderRepository.findByUserIdAndDeletedFalse(999L, pageable);

            // Then
            assertThat(result.getContent()).isEmpty();
        }
    }

    @Nested
    @DisplayName("买入挂单查询测试")
    class BuyOrderQueryTests {

        @Test
        @DisplayName("查询买入挂单 - 按价格降序排列")
        void findByDirectionAndStatusIn_OrderByPriceDesc_ShouldReturnBuyOrdersSorted() {
            // Given
            LocalDateTime now = LocalDateTime.now();
            
            AuctionOrder buy1 = AuctionOrder.builder()
                    .orderNo("AO20240101003")
                    .userId(1L)
                    .direction(1)
                    .price(new BigDecimal("100.00"))
                    .quantity(new BigDecimal("10.00"))
                    .matchedQuantity(BigDecimal.ZERO)
                    .status(1) // 匹配中
                    .build();
            buy1.setDeleted(false);
            buy1.setCreatedAt(now);
            buy1.setUpdatedAt(now);

            AuctionOrder buy2 = AuctionOrder.builder()
                    .orderNo("AO20240101004")
                    .userId(3L)
                    .direction(1)
                    .price(new BigDecimal("120.00"))
                    .quantity(new BigDecimal("5.00"))
                    .matchedQuantity(BigDecimal.ZERO)
                    .status(1) // 匹配中
                    .build();
            buy2.setDeleted(false);
            buy2.setCreatedAt(now);
            buy2.setUpdatedAt(now);

            entityManager.persistAndFlush(buy1);
            entityManager.persistAndFlush(buy2);

            List<Integer> statuses = Arrays.asList(1);

            // When
            List<AuctionOrder> result = auctionOrderRepository
                    .findByDirectionAndStatusInAndDeletedFalseOrderByPriceDescCreatedAtAscIdAsc(1, statuses);

            // Then
            assertThat(result).hasSize(2);
            assertThat(result.get(0).getPrice()).isEqualByComparingTo("120.00"); // 最高价优先
            assertThat(result.get(1).getPrice()).isEqualByComparingTo("100.00");
        }
    }

    @Nested
    @DisplayName("卖出挂单查询测试")
    class SellOrderQueryTests {

        @Test
        @DisplayName("查询卖出挂单 - 按价格升序排列")
        void findByDirectionAndStatusIn_OrderByPriceAsc_ShouldReturnSellOrdersSorted() {
            // Given
            LocalDateTime now = LocalDateTime.now();
            
            AuctionOrder sell1 = AuctionOrder.builder()
                    .orderNo("AO20240101005")
                    .userId(2L)
                    .direction(2)
                    .price(new BigDecimal("95.00"))
                    .quantity(new BigDecimal("10.00"))
                    .matchedQuantity(BigDecimal.ZERO)
                    .status(1) // 匹配中
                    .build();
            sell1.setDeleted(false);
            sell1.setCreatedAt(now);
            sell1.setUpdatedAt(now);

            AuctionOrder sell2 = AuctionOrder.builder()
                    .orderNo("AO20240101006")
                    .userId(4L)
                    .direction(2)
                    .price(new BigDecimal("80.00"))
                    .quantity(new BigDecimal("8.00"))
                    .matchedQuantity(BigDecimal.ZERO)
                    .status(1) // 匹配中
                    .build();
            sell2.setDeleted(false);
            sell2.setCreatedAt(now);
            sell2.setUpdatedAt(now);

            entityManager.persistAndFlush(sell1);
            entityManager.persistAndFlush(sell2);

            List<Integer> statuses = Arrays.asList(1);

            // When
            List<AuctionOrder> result = auctionOrderRepository
                    .findByDirectionAndStatusInAndDeletedFalseOrderByPriceAscCreatedAtAscIdAsc(2, statuses);

            // Then
            assertThat(result).hasSize(2);
            assertThat(result.get(0).getPrice()).isEqualByComparingTo("80.00"); // 最低价优先
            assertThat(result.get(1).getPrice()).isEqualByComparingTo("95.00");
        }
    }

    @Nested
    @DisplayName("同价排序（REQ-D-05）测试")
    class SamePriceOrderingTests {

        /**
         * 反向 persist 是本用例的关键：先落「晚挂」的单，自增 id 与时间顺序相反，
         * 从而证明次序来自 {@code created_at} 而非 {@code id}。
         */
        @Test
        @DisplayName("同价买单 - 按 createdAt 升序，与 persist 顺序无关")
        void samePriceBuyOrders_areOrderedByCreatedAtAsc() {
            // Given
            LocalDateTime base = LocalDateTime.of(2024, 1, 1, 10, 0, 0);

            AuctionOrder later = AuctionOrder.builder()
                    .orderNo("AO20240101007")
                    .userId(5L)
                    .direction(1)
                    .price(new BigDecimal("100.00"))
                    .quantity(new BigDecimal("10.00"))
                    .matchedQuantity(BigDecimal.ZERO)
                    .status(1)
                    .build();
            later.setDeleted(false);
            later.setCreatedAt(base.plusSeconds(1));
            later.setUpdatedAt(base.plusSeconds(1));

            AuctionOrder earlier = AuctionOrder.builder()
                    .orderNo("AO20240101008")
                    .userId(6L)
                    .direction(1)
                    .price(new BigDecimal("100.00"))
                    .quantity(new BigDecimal("10.00"))
                    .matchedQuantity(BigDecimal.ZERO)
                    .status(1)
                    .build();
            earlier.setDeleted(false);
            earlier.setCreatedAt(base);
            earlier.setUpdatedAt(base);

            // 先落晚挂的单：id 顺序与时间顺序刻意相反
            entityManager.persistAndFlush(later);
            entityManager.persistAndFlush(earlier);

            // When
            List<AuctionOrder> result = auctionOrderRepository
                    .findByDirectionAndStatusInAndDeletedFalseOrderByPriceDescCreatedAtAscIdAsc(
                            1, List.of(1));

            // Then
            assertThat(result).hasSize(2);
            assertThat(result.get(0).getOrderNo()).isEqualTo("AO20240101008"); // 先挂在前
            assertThat(result.get(1).getOrderNo()).isEqualTo("AO20240101007");
            assertThat(result.get(0).getCreatedAt()).isBefore(result.get(1).getCreatedAt());
            // 反向 persist 的证据：先落的「晚挂」单 id 更小，而结果里排第一的却是 id 更大的早挂单。
            // 若 SQL 缺了 created_at 键、只剩价格 + id，顺序会恰好反过来。
            assertThat(later.getId()).isLessThan(earlier.getId());
            assertThat(result.get(0).getId()).isGreaterThan(result.get(1).getId());
        }

        /**
         * 两行 {@code created_at} 完全相同（秒级 DATETIME 写同一个值），
         * 此时「先挂先成交」只能由自增 id 决定。断言 createdAt 相等是为了证明
         * 本条用例确实在测 id 兜底，而不是碰巧被时间键分开了。
         */
        @Test
        @DisplayName("同价同秒卖单 - 按 id 升序")
        void samePriceSameSecondSellOrders_areOrderedByIdAsc() {
            // Given
            LocalDateTime sameSecond = LocalDateTime.of(2024, 1, 1, 11, 0, 0);

            AuctionOrder first = AuctionOrder.builder()
                    .orderNo("AO20240101009")
                    .userId(7L)
                    .direction(2)
                    .price(new BigDecimal("88.00"))
                    .quantity(new BigDecimal("10.00"))
                    .matchedQuantity(BigDecimal.ZERO)
                    .status(1)
                    .build();
            first.setDeleted(false);
            first.setCreatedAt(sameSecond);
            first.setUpdatedAt(sameSecond);

            AuctionOrder second = AuctionOrder.builder()
                    .orderNo("AO20240101010")
                    .userId(8L)
                    .direction(2)
                    .price(new BigDecimal("88.00"))
                    .quantity(new BigDecimal("10.00"))
                    .matchedQuantity(BigDecimal.ZERO)
                    .status(1)
                    .build();
            second.setDeleted(false);
            second.setCreatedAt(sameSecond);
            second.setUpdatedAt(sameSecond);

            entityManager.persistAndFlush(first);
            entityManager.persistAndFlush(second);

            // When
            List<AuctionOrder> result = auctionOrderRepository
                    .findByDirectionAndStatusInAndDeletedFalseOrderByPriceAscCreatedAtAscIdAsc(
                            2, List.of(1));

            // Then
            assertThat(result).hasSize(2);
            assertThat(result.get(0).getOrderNo()).isEqualTo("AO20240101009"); // id 小者在前
            assertThat(result.get(1).getOrderNo()).isEqualTo("AO20240101010");
            assertThat(result.get(0).getCreatedAt()).isEqualTo(result.get(1).getCreatedAt());
            assertThat(result.get(0).getId()).isLessThan(result.get(1).getId());
        }
    }

    @Nested
    @DisplayName("findByDirectionAndStatusAndDeletedFalse 测试")
    class FindByDirectionAndStatusTests {

        @Test
        @DisplayName("根据方向和状态分页查询 - 应返回匹配挂单")
        void findByDirectionAndStatusAndDeletedFalse_ShouldReturnMatchingOrders() {
            // Given
            buyOrder.setStatus(1); // 设置为匹配状态
            entityManager.persistAndFlush(buyOrder);
            entityManager.persistAndFlush(sellOrder);
            Pageable pageable = PageRequest.of(0, 10);

            // When
            Page<AuctionOrder> result = auctionOrderRepository.findByDirectionAndStatusAndDeletedFalse(1, 1, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).getDirection()).isEqualTo(1);
            assertThat(result.getContent().get(0).getStatus()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("findByDeletedFalse 测试")
    class FindByDeletedFalseTests {

        @Test
        @DisplayName("查询所有未删除挂单 - 应返回所有挂单")
        void findByDeletedFalse_ShouldReturnAllNotDeleted() {
            // Given
            entityManager.persistAndFlush(buyOrder);
            entityManager.persistAndFlush(sellOrder);
            Pageable pageable = PageRequest.of(0, 10);

            // When
            Page<AuctionOrder> result = auctionOrderRepository.findByDeletedFalse(pageable);

            // Then
            assertThat(result.getContent()).hasSize(2);
            assertThat(result.getContent()).allMatch(o -> !o.getDeleted());
        }
    }

    @Nested
    @DisplayName("findByUserIdAndDirectionAndStatusAndDeletedFalse 测试")
    class FindByUserIdDirectionStatusTests {

        @Test
        @DisplayName("多条件查询 - 应返回匹配挂单")
        void findByUserIdAndDirectionAndStatusAndDeletedFalse_ShouldReturnMatchingOrders() {
            // Given
            buyOrder.setStatus(1); // 设置为匹配状态
            entityManager.persistAndFlush(buyOrder);
            Pageable pageable = PageRequest.of(0, 10);

            // When
            Page<AuctionOrder> result = auctionOrderRepository.findByUserIdAndDirectionAndStatusAndDeletedFalse(
                    1L, 1, 1, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }
    }

    @Nested
    @DisplayName("findByUserIdAndDirectionAndDeletedFalse 测试")
    class FindByUserIdAndDirectionTests {

        @Test
        @DisplayName("根据用户ID和方向查询 - 应返回匹配挂单")
        void findByUserIdAndDirectionAndDeletedFalse_ShouldReturnMatchingOrders() {
            // Given
            entityManager.persistAndFlush(buyOrder);
            entityManager.persistAndFlush(sellOrder);
            Pageable pageable = PageRequest.of(0, 10);

            // When
            Page<AuctionOrder> result = auctionOrderRepository.findByUserIdAndDirectionAndDeletedFalse(1L, 1, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).getUserId()).isEqualTo(1L);
            assertThat(result.getContent().get(0).getDirection()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("JPA基础操作测试")
    class JpaBasicTests {

        @Test
        @DisplayName("保存挂单 - 应成功保存并生成ID")
        void save_ShouldPersistOrderWithId() {
            // When
            AuctionOrder saved = auctionOrderRepository.save(buyOrder);

            // Then
            assertThat(saved.getId()).isNotNull();
            assertThat(saved.getDirection()).isEqualTo(1);
        }

        @Test
        @DisplayName("更新挂单状态 - 应成功更新")
        void update_ShouldUpdateOrderStatus() {
            // Given
            AuctionOrder saved = entityManager.persistAndFlush(buyOrder);
            saved.setStatus(2); // 已撮合

            // When
            AuctionOrder updated = auctionOrderRepository.save(saved);

            // Then
            assertThat(updated.getStatus()).isEqualTo(2);
        }

        @Test
        @DisplayName("删除挂单 - 应标记为已删除")
        void delete_ShouldMarkAsDeleted() {
            // Given
            AuctionOrder saved = entityManager.persistAndFlush(buyOrder);

            // When
            saved.setDeleted(true);
            auctionOrderRepository.save(saved);

            // Then
            var found = auctionOrderRepository.findById(saved.getId());
            assertThat(found).isPresent();
            assertThat(found.get().getDeleted()).isTrue();
        }
    }
}