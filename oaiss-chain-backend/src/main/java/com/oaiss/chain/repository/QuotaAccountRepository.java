package com.oaiss.chain.repository;

import com.oaiss.chain.entity.QuotaAccount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/**
 * 配额账户 Repository。
 *
 * <p>{@code quota_account} 上有 {@code uk_enterprise(enterprise_id)}，一企业恒只有一条
 * 账户记录，故单企业查询返回 {@code Optional}。
 *
 * <p><b>签名已被下游锁定</b>：{@code findByEnterpriseIdAndDeletedFalse} 是账本与交易侧
 * 唯一的按企业读入口（QuotaAllocationService / TradeService / TradeAuditService /
 * DoubleAuctionService / EnterpriseService 均直接调用），不得改名或改返回类型。
 *
 * <p><b>已删除两个零生产调用的方法（2026-11-29，RV-03）</b>：
 * {@code findByEnterpriseIdInAndDeletedFalse}（批量查询，无任何调用方——列表页实际走
 * CreditScoreService 的同类方法）与 {@code existsByEnterpriseIdAndDeletedFalse}
 * （只有它自己的测试在调）。Javadoc 曾声称「18-02/18-03 直接调用下列方法」，
 * 对这两个方法不成立——注释比代码更容易过期。
 *
 * @author OAISS Team
 */
@Repository
public interface QuotaAccountRepository extends JpaRepository<QuotaAccount, Long> {

    /**
     * 按企业ID查唯一账户（18-02 的账本唯一读入口）
     */
    Optional<QuotaAccount> findByEnterpriseIdAndDeletedFalse(Long enterpriseId);

}