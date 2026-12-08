package com.oaiss.chain.repository;

import com.oaiss.chain.entity.RegulatoryFinding;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 监管线索 Repository。
 *
 * @author OAISS Team
 */
@Repository
public interface RegulatoryFindingRepository extends JpaRepository<RegulatoryFinding, Long> {

    /**
     * 企业是否有该规则的未处置线索（幂等判据：避免重复产出同一问题）
     */
    boolean existsByEnterpriseIdAndRuleCodeAndResolvedFalse(Long enterpriseId, String ruleCode);

    /**
     * 某企业的全部未处置线索
     */
    List<RegulatoryFinding> findByEnterpriseIdAndResolvedFalseAndDeletedFalseOrderByCreatedAtDesc(
            Long enterpriseId);

    /**
     * 未处置线索分页（监管工作台主视图，按严重等级排序由调用方决定）
     */
    Page<RegulatoryFinding> findByResolvedFalseAndDeletedFalseOrderByCreatedAtDesc(Pageable pageable);

    /**
     * 已处置线索分页（处置台账回看，T2）。
     *
     * <p>存在理由：只查未处置时，监管处置完一条线索它就彻底消失——
     * 「这条是谁在什么时候处理的」没有入口，处置闭环只有前半段。</p>
     */
    Page<RegulatoryFinding> findByResolvedTrueAndDeletedFalseOrderByCreatedAtDesc(Pageable pageable);

    /**
     * 全部线索分页（含已处置），用于完整的处置台账。
     */
    Page<RegulatoryFinding> findByDeletedFalseOrderByCreatedAtDesc(Pageable pageable);

    Page<RegulatoryFinding> findByResolvedFalseAndDeletedFalseOrderBySeverityAscCreatedAtDesc(
            Pageable pageable);

    /**
     * 某严重等级的未处置数量（工作台概览）
     */
    long countByResolvedFalseAndDeletedFalse();

    long countBySeverityAndResolvedFalseAndDeletedFalse(String severity);

    /**
     * 某企业的线索总数（含已处置，用于企业画像）
     */
    long countByEnterpriseIdAndDeletedFalse(Long enterpriseId);

    /**
     * 按「企业 + 规则」取全部线索（含已处置，按创建时间倒序）。
     *
     * <p>用途：AI 推断线索的**周期去重**。既有的
     * {@link #existsByEnterpriseIdAndRuleCodeAndResolvedFalse} 只拦未处置项且不含周期，
     * 无法回答「这个观察周期是否已经生成过」——已处置的同周期线索会被漏判并重复落库。
     * 去重键由 evidence 的 {@code [AI_INFERENCE period=YYYY]} 前缀提供，
     * 因此这里必须取回全部历史行由调用方逐条比对前缀。</p>
     */
    List<RegulatoryFinding> findByEnterpriseIdAndRuleCodeAndDeletedFalseOrderByCreatedAtDesc(
            Long enterpriseId, String ruleCode);
}