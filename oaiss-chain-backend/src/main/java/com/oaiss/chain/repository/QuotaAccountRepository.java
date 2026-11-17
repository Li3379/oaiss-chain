package com.oaiss.chain.repository;

import com.oaiss.chain.entity.QuotaAccount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 配额账户 Repository。
 *
 * <p>{@code quota_account} 上有 {@code uk_enterprise(enterprise_id)}，一企业恒只有一条
 * 账户记录，故单企业查询返回 {@code Optional}。
 *
 * <p><b>签名已被下游锁定</b>：18-02 改写 {@code QuotaLedgerService}、18-03 改写
 * {@code EnterpriseService} / {@code QuotaAllocationService} 时直接调用下列方法，
 * 不得改名或改返回类型。
 *
 * @author OAISS Team
 */
@Repository
public interface QuotaAccountRepository extends JpaRepository<QuotaAccount, Long> {

    /**
     * 按企业ID查唯一账户（18-02 的账本唯一读入口）
     */
    Optional<QuotaAccount> findByEnterpriseIdAndDeletedFalse(Long enterpriseId);

    /**
     * 批量按企业ID查账户——用于列表页避免 N+1
     */
    List<QuotaAccount> findByEnterpriseIdInAndDeletedFalse(Collection<Long> enterpriseIds);

    /**
     * 判断企业是否已有账户——开户路径的幂等前置检查
     */
    boolean existsByEnterpriseIdAndDeletedFalse(Long enterpriseId);
}