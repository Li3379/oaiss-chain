package com.oaiss.chain.repository;

import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@ActiveProfiles("test")
class TransactionRepositoryMyTradesFilterTest {

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private EnterpriseRepository enterpriseRepository;

    @BeforeEach
    void setUp() {
        transactionRepository.deleteAll();
        enterpriseRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    @DisplayName("findByUserIdRelated filters by identity before pagination")
    void findByUserIdRelated_WithIdentityFilter_ShouldReturnMatchingSideTrades() {
        User currentUser = saveUser("dual-role", "Dual Role");
        User buyerCounterparty = saveUser("buyer-user", "Buyer User");
        User sellerCounterparty = saveUser("seller-user", "Seller User");

        saveTrade("TRX202401010101", 2, currentUser.getId(), buyerCounterparty.getId(), LocalDateTime.now().minusHours(2));
        saveTrade("TRX202401010102", 2, sellerCounterparty.getId(), currentUser.getId(), LocalDateTime.now().minusHours(1));

        Pageable pageable = PageRequest.of(0, 10);

        Page<Transaction> sellerResults = transactionRepository.findByUserIdRelated(
                currentUser.getId(), 2, null, null, null, "seller", null, null, pageable);
        Page<Transaction> buyerResults = transactionRepository.findByUserIdRelated(
                currentUser.getId(), 2, null, null, null, "buyer", null, null, pageable);

        assertThat(sellerResults.getContent())
                .extracting(Transaction::getTradeNo)
                .containsExactly("TRX202401010101");
        assertThat(buyerResults.getContent())
                .extracting(Transaction::getTradeNo)
                .containsExactly("TRX202401010102");
    }

    @Test
    @DisplayName("findByUserIdRelated matches keyword against counterparty name")
    void findByUserIdRelated_WithKeywordFilter_ShouldMatchCounterpartyName() {
        // 口径变更（E2）：原先这里用 realName="Green Buyer" 作数据、按 "green" 检索，
        // 钉住的正是「按联系人姓名匹配」这条有缺陷的行为。现在对手方名称取企业名，
        // 故数据改为企业名——断言本身（只返回命中对手方的那笔）没有放松。
        User currentUser = saveUser("current-user", "Current User");
        User matchingBuyer = saveUser("green-buyer", "Green Buyer");
        User otherSeller = saveUser("blue-seller", "Blue Seller");
        saveEnterprise(matchingBuyer.getId(), "绿能科技有限公司", "91110108MA01GREEN1");
        saveEnterprise(otherSeller.getId(), "蓝海能源有限公司", "91110108MA01BLUE22");

        saveTrade("TRX202401010201", 2, currentUser.getId(), matchingBuyer.getId(), LocalDateTime.now().minusMinutes(30));
        saveTrade("TRX202401010202", 2, otherSeller.getId(), currentUser.getId(), LocalDateTime.now().minusMinutes(15));

        Pageable pageable = PageRequest.of(0, 10);

        Page<Transaction> result = transactionRepository.findByUserIdRelated(
                currentUser.getId(), 2, null, null, "绿能", null, null, null, pageable);

        assertThat(result.getContent())
                .extracting(Transaction::getTradeNo)
                .containsExactly("TRX202401010201");
    }

    /**
     * keyword 不再匹配对手方的联系人姓名。
     *
     * <p>这是 E2 修复的伴随边界：列表对普通企业用户只展示匿名别名，若后端仍允许按
     * 「真实姓名」检索，知道某人姓名的企业用户就能反查其交易，等于把脱敏绕开。
     * 因此匹配口径收敛为「企业名 / 信用代码」这两项界面可见、且属于机构的标识。</p>
     */
    @Test
    @DisplayName("E2: keyword no longer matches the counterparty contact realName")
    void findByUserIdRelated_WithKeywordFilter_ShouldNotMatchCounterpartyRealName() {
        User currentUser = saveUser("current-user-4", "Current User");
        User counterparty = saveUser("realname-cp", "张伟");
        saveEnterprise(counterparty.getId(), "西南低碳材料有限公司", "91510100MA6REALNM");

        saveTrade("TRX202401010501", 2, currentUser.getId(), counterparty.getId(), LocalDateTime.now().minusMinutes(3));

        Pageable pageable = PageRequest.of(0, 10);

        Page<Transaction> result = transactionRepository.findByUserIdRelated(
                currentUser.getId(), 2, null, null, "张伟", null, null, null, pageable);

        assertThat(result.getContent()).isEmpty();
    }

    /**
     * E2 回归：keyword 必须按「企业名称 / 统一社会信用代码」匹配对手方。
     *
     * <p>缺陷现场：P2P 页的对手方筛选框标签是「交易对手」，用户能拿到的稳定标识
     * 只有企业名或 18 位信用代码；而旧实现只 LIKE {@code User.realName}（企业注册时
     * 填的联系人姓名），企业名与信用代码都搜不到，表现为「照看到的名称搜不出任何记录」。
     * 信用代码尤其重要：名称会变、代码不变。</p>
     */
    @Test
    @DisplayName("E2: findByUserIdRelated matches keyword against counterparty credit code")
    void findByUserIdRelated_WithKeywordFilter_ShouldMatchCounterpartyCreditCode() {
        User currentUser = saveUser("current-user-2", "Current User");
        User counterparty = saveUser("code-buyer", "联系人甲");
        saveEnterprise(counterparty.getId(), "远景碳资产管理有限公司", "91330100MA2ABCDE7X");

        saveTrade("TRX202401010301", 2, currentUser.getId(), counterparty.getId(), LocalDateTime.now().minusMinutes(10));

        Pageable pageable = PageRequest.of(0, 10);

        // 用信用代码后 10 位模糊检索，与界面上用户手里能拿到的信息一致
        Page<Transaction> result = transactionRepository.findByUserIdRelated(
                currentUser.getId(), 2, null, null, "MA2ABCDE7X", null, null, null, pageable);

        assertThat(result.getContent())
                .extracting(Transaction::getTradeNo)
                .containsExactly("TRX202401010301");
    }

    @Test
    @DisplayName("findByUserIdRelated keyword filter also covers the seller side")
    void findByUserIdRelated_WithKeywordFilter_ShouldMatchSellerEnterpriseName() {
        User currentUser = saveUser("current-user-3", "Current User");
        User sellerCounterparty = saveUser("seller-cp", "卖家联系人");
        saveEnterprise(sellerCounterparty.getId(), "华东绿电集团", "91310000MA1SELLER");

        saveTrade("TRX202401010401", 2, sellerCounterparty.getId(), currentUser.getId(), LocalDateTime.now().minusMinutes(5));

        Pageable pageable = PageRequest.of(0, 10);

        Page<Transaction> result = transactionRepository.findByUserIdRelated(
                currentUser.getId(), 2, null, null, "华东绿电", null, null, null, pageable);

        assertThat(result.getContent())
                .extracting(Transaction::getTradeNo)
                .containsExactly("TRX202401010401");
    }

    private Enterprise saveEnterprise(Long userId, String enterpriseName, String creditCode) {
        LocalDateTime now = LocalDateTime.now();
        Enterprise enterprise = Enterprise.builder()
                .userId(userId)
                .enterpriseName(enterpriseName)
                .creditCode(creditCode)
                .certStatus(2)
                .build();
        enterprise.setDeleted(false);
        enterprise.setCreatedAt(now);
        enterprise.setUpdatedAt(now);
        return enterpriseRepository.save(enterprise);
    }

    private User saveUser(String username, String realName) {
        User user = User.builder()
                .username(username)
                .password("pwd")
                .realName(realName)
                .userType(1)
                .status(1)
                .build();
        LocalDateTime now = LocalDateTime.now();
        user.setDeleted(false);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        return userRepository.save(user);
    }

    private void saveTrade(String tradeNo, Integer tradeType, Long sellerId, Long buyerId, LocalDateTime createdAt) {
        Transaction trade = Transaction.builder()
                .tradeNo(tradeNo)
                .tradeType(tradeType)
                .sellerId(sellerId)
                .buyerId(buyerId)
                .quantity(new BigDecimal("10.0000"))
                .unitPrice(new BigDecimal("40.00"))
                .totalAmount(new BigDecimal("400.00"))
                .status(0)
                .remark("test")
                .build();
        trade.setDeleted(false);
        trade.setCreatedAt(createdAt);
        trade.setUpdatedAt(createdAt);
        transactionRepository.save(trade);
    }
}
