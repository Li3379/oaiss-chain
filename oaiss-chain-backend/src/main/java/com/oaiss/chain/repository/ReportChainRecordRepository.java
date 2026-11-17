package com.oaiss.chain.repository;

import com.oaiss.chain.entity.ReportChainRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 链上存证记录 Repository。
 *
 * <p>查询入口全部以 {@code (entityType, entityId)} 二元组为键，因为
 * {@code uk_entity(entity_type, entity_id)} 就是这个粒度。{@code entityId} 单独
 * 不足以定位记录——同一数字在不同 {@code entityType} 下指向不同实体。
 *
 * @author OAISS Team
 */
@Repository
public interface ReportChainRecordRepository extends JpaRepository<ReportChainRecord, Long> {

    /**
     * 查某实体的链上存证记录（{@code uk_entity} 保证最多一条）
     */
    Optional<ReportChainRecord> findByEntityTypeAndEntityIdAndDeletedFalse(String entityType, Long entityId);

    /**
     * 按实体类型 + 存证标记查记录，最近的在前——运维核对「哪些还没上链」用
     */
    List<ReportChainRecord> findByEntityTypeAndChainMarkAndDeletedFalseOrderByMarkedAtDesc(
            String entityType, String chainMark);

    /**
     * 按交易哈希反查存证记录——链上回调与对账的唯一入口
     */
    Optional<ReportChainRecord> findByTxHashAndDeletedFalse(String txHash);
}