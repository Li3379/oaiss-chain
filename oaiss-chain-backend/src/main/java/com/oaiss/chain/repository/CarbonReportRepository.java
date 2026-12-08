package com.oaiss.chain.repository;

import com.oaiss.chain.entity.CarbonReport;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 碳报告数据访问层
 *
 * @author OAISS Team
 */
@Repository
public interface CarbonReportRepository extends JpaRepository<CarbonReport, Long> {

    /**
     * 根据报告编号查询
     */
    Optional<CarbonReport> findByReportNo(String reportNo);

    /**
     * 根据报告编号查询未删除报告
     */
    Optional<CarbonReport> findByReportNoAndDeletedFalse(String reportNo);

    /**
     * 按主键查询未删除报告。
     *
     * <p>BaseEntity 未声明 {@code @SQLRestriction}，继承的 {@code findById} 不会过滤软删除行，
     * 因此所有按 ID 取报告的业务入口都必须走本方法，避免已删除报告被读取、提交、审核或认证。</p>
     */
    Optional<CarbonReport> findByIdAndDeletedFalse(Long id);

    /**
     * 按「企业 + 核算年度 + 季度」查已存在的报告。
     *
     * <p>对应唯一键 {@code uk_report_period(enterprise_id, period_year, period_quarter, is_deleted)}。
     * 用途是**在插入之前给出可读提示**——不查的话，重复填报会撞唯一键并抛
     * {@code DataIntegrityViolationException}，前端只看到「系统异常」，不知道是周期重复。
     */
    Optional<CarbonReport> findByEnterpriseIdAndPeriodYearAndPeriodQuarterAndDeletedFalse(
            Long enterpriseId, Integer periodYear, Integer periodQuarter);

    /**
     * 根据企业 ID 查询
     */
    List<CarbonReport> findByEnterpriseIdAndDeletedFalse(Long enterpriseId);

    Page<CarbonReport> findByEnterpriseIdAndDeletedFalse(Long enterpriseId, Pageable pageable);

    /**
     * 根据状态分页查询
     */
    Page<CarbonReport> findByStatusAndDeletedFalse(Integer status, Pageable pageable);

    /**
     * 查询「本地记录已标记上链」的报告（对账入口）。
     *
     * <p>对账只关心本地认为已上链的那些记录：本地没标上链的报告不参与比对，
     * 否则每一份草稿都会被报成「链上缺失」。</p>
     */
    Page<CarbonReport> findByBlockchainTxHashIsNotNullAndDeletedFalse(Pageable pageable);

    /**
     * 无分页版本：对账的全量遍历用（单次遍历是 7 类计数与明细的唯一数据源）。
     *
     * <p>同名重载由 Spring Data 解析（同 PartTree + 可选 Pageable）。</p>
     */
    List<CarbonReport> findByBlockchainTxHashIsNotNullAndDeletedFalse(Sort sort);

    /**
     * 按哈希前缀查找（标记历史 Mock 脏数据用）
     */
    List<CarbonReport> findByBlockchainTxHashLikeAndDeletedFalse(String prefix);

    /**
     * 根据审核员 ID 分页查询
     */
    Page<CarbonReport> findByReviewerIdAndDeletedFalse(Long reviewerId, Pageable pageable);

    /**
     * 根据审核员 ID 与多个状态分页查询
     */
    Page<CarbonReport> findByReviewerIdAndStatusInAndDeletedFalse(Long reviewerId, List<Integer> statuses, Pageable pageable);

    /**
     * 按审核员与状态集合统计其审结报告数（与审核历史同口径，供个人工作台统计使用）。
     */
    long countByReviewerIdAndStatusInAndDeletedFalse(Long reviewerId, List<Integer> statuses);

    /**
     * 根据企业 ID 和状态分页查询
     */
    Page<CarbonReport> findByEnterpriseIdAndStatusAndDeletedFalse(Long enterpriseId, Integer status, Pageable pageable);

    /**
     * 查询全部未删除报告
     */
    Page<CarbonReport> findByDeletedFalse(Pageable pageable);

    /**
     * 查询全部未删除报告（不分页）。
     *
     * <p>用途：监管未履约清单需要跨企业扫描全部已结算报告算缺口。
     * 数据量级为百份量级，一次全取比逐企业分页再合并更简单。
     */
    List<CarbonReport> findByDeletedFalse();

    /**
     * 综合搜索
     */
    @Query("SELECT r FROM CarbonReport r WHERE r.deleted = false " +
            "AND (:enterpriseId IS NULL OR r.enterpriseId = :enterpriseId) " +
            "AND (:status IS NULL OR r.status = :status) " +
            "AND (:keyword IS NULL OR r.title LIKE %:keyword% OR r.reportNo LIKE %:keyword%)")
    Page<CarbonReport> search(
            @Param("enterpriseId") Long enterpriseId,
            @Param("status") Integer status,
            @Param("keyword") String keyword,
            Pageable pageable);

    /**
     * 综合搜索（包含区块链交易哈希，仅 ADMIN / 有效 THIRD_PARTY 调用）
     */
    @Query("SELECT r FROM CarbonReport r WHERE r.deleted = false " +
            "AND (:enterpriseId IS NULL OR r.enterpriseId = :enterpriseId) " +
            "AND (:status IS NULL OR r.status = :status) " +
            "AND (:keyword IS NULL OR r.title LIKE %:keyword% OR r.reportNo LIKE %:keyword% OR r.blockchainTxHash LIKE %:keyword%)")
    Page<CarbonReport> searchIncludingTxHash(
            @Param("enterpriseId") Long enterpriseId,
            @Param("status") Integer status,
            @Param("keyword") String keyword,
            Pageable pageable);

    @Query("SELECT r FROM CarbonReport r WHERE r.deleted = false " +
            "AND r.enterpriseId = :enterpriseId " +
            "AND (:status IS NULL OR r.status = :status) " +
            "AND (:title IS NULL OR r.title LIKE %:title%) " +
            "AND (:accountingPeriod IS NULL OR r.accountingPeriod LIKE %:accountingPeriod%)")
    Page<CarbonReport> searchMyReports(
            @Param("enterpriseId") Long enterpriseId,
            @Param("status") Integer status,
            @Param("title") String title,
            @Param("accountingPeriod") String accountingPeriod,
            Pageable pageable);

    /**
     * 统计指定状态的报告数量
     */
    long countByStatusAndDeletedFalse(Integer status);

    /**
     * 统计未删除报告总数
     */
    long countByDeletedFalse();

    /**
     * 统计已写入链上哈希的未删除报告数
     */
    long countByBlockchainTxHashIsNotNullAndDeletedFalse();

    /**
     * 根据多个状态分页查询
     */
    Page<CarbonReport> findByStatusInAndDeletedFalse(List<Integer> statuses, Pageable pageable);

    /**
     * 统计指定状态集合的报告数量
     */
    long countByStatusInAndDeletedFalse(List<Integer> statuses);

    /**
     * 按**企业 + 状态集合**统计未删除报告数量（企业工作台待办计数）。
     *
     * <p><b>(1) 租户边界</b>：{@code enterpriseId} 必须由服务层从登录用户派生
     * （{@code enterpriseRepository.findByUserId(currentUser.getUserId())}），
     * 不得来自任何请求参数——接受客户端传入的企业 ID 即为水平越权，
     * 可用来探测对手方的待办规模（T-16-01）。</p>
     *
     * <p><b>(2) 状态口径</b>：状态集合由调用方从
     * {@code ReportStatusEnum.isSubmittable()} 取（DRAFT / REJECTED），禁写裸数字
     * {@code List.of(0, 4)}——状态语义调整时这里要跟着枚举走（D-16-02）。</p>
     *
     * <p><b>(3) 为什么用派生查询而不是 {@code @Query}</b>：{@code deleted = false} 与
     * 「按企业过滤」都在方法名里可见，签名本身就是审计对象；换成 JPQL 字符串
     * 会把这两个条件藏进注解正文，review 时不再一眼可读。</p>
     */
    long countByEnterpriseIdAndStatusInAndDeletedFalse(Long enterpriseId, List<Integer> statuses);

    /**
     * 统计全市场核证减排配额总量。
     *
     * <p><b>只能统计审核完成且已存证的报告</b>（APPROVED / ON_CHAIN）。
     * 历史实现只过滤 `deleted=false`，把草稿与已驳回也算进「核证减排配额」——
     * 库内曾有 62% 的未审核数据被当成既成事实（D11）。</p>
     */
    @Query("SELECT COALESCE(SUM(r.totalEmission), 0) FROM CarbonReport r "
            + "WHERE r.deleted = false AND r.status IN :statuses")
    java.math.BigDecimal sumTotalEmissionByStatusIn(@Param("statuses") List<Integer> statuses);

    /**
     * 取某企业**权威状态**的报告（用于 AI 推理与评级）。
     *
     * <p>历史实现直接用 `findByEnterpriseIdAndDeletedFalse`，把草稿与已驳回一并喂给
     * AI 推理，导致「未审核数据被当既成事实」（D11）。</p>
     */
    List<CarbonReport> findByEnterpriseIdAndStatusInAndDeletedFalse(
            Long enterpriseId, List<Integer> statuses);

    /**
     * 取某企业某年度**权威状态**的报告，用于年度评级汇总（D10）。
     *
     * <p>历史实现用「最后一份通过报告的排放量」当年度评级，
     * 同一年份有多份报告时前面的会被覆盖——「年度评级」名不副实。</p>
     *
     * @param periodPrefix 年度前缀，如 "2026"（accountingPeriod 形如 2026-Q1）
     */
    @Query("SELECT r FROM CarbonReport r WHERE r.enterpriseId = :enterpriseId "
            + "AND r.deleted = false AND r.status IN :statuses "
            + "AND r.accountingPeriod LIKE CONCAT(:periodPrefix, '%')")
    List<CarbonReport> findYearlyAuthoritativeReports(
            @Param("enterpriseId") Long enterpriseId,
            @Param("periodPrefix") String periodPrefix,
            @Param("statuses") List<Integer> statuses);

    /**
     * 取「严格早于目标周期」的报告候选，用于沿用上期参数（REQ-P-04）。
     *
     * <p><b>为什么要排除 {@code REJECTED}</b>：被驳回报告的数据是被审核员否定过的，
     * 静默沿用它等于把已否决的数字带进新一期。排除条件由调用方传入
     * {@code ReportStatusEnum.REJECTED.getCode()}，不写字面量 4——状态语义调整时
     * 这里会跟着枚举走。</p>
     *
     * <p><b>周期比较口径</b>（对 {@code period_year} / {@code period_quarter} 做比较，
     * 不解析自由文本 {@code accountingPeriod}）：</p>
     * <ul>
     *   <li>{@code periodYear} 非空是硬性前提——历史上未回填年度的存量报告无法参与比较；</li>
     *   <li>年度早于目标年度，或年度相同且目标季度非空且季度早于目标季度；</li>
     *   <li>目标季度为空表示目标是年度报告，此时只比较年度；</li>
     *   <li>同年度内季度为 null（年度报告）的候选排在所有季度报告之后。</li>
     * </ul>
     *
     * <p><b>排序</b>：年度降序、季度降序（null 排后）。调用方带 {@code Pageable} 上限，
     * 避免历史报告多时全量加载（T-15-05）。</p>
     */
    @Query("SELECT r FROM CarbonReport r WHERE r.deleted = false "
            + "AND r.enterpriseId = :enterpriseId "
            + "AND r.periodYear IS NOT NULL "
            + "AND r.status <> :excludedStatus "
            + "AND (r.periodYear < :year "
            + "     OR (r.periodYear = :year AND :quarter IS NOT NULL "
            + "         AND r.periodQuarter IS NOT NULL AND r.periodQuarter < :quarter)) "
            + "ORDER BY r.periodYear DESC, r.periodQuarter DESC")
    List<CarbonReport> findPriorPeriodCandidates(
            @Param("enterpriseId") Long enterpriseId,
            @Param("year") Integer year,
            @Param("quarter") Integer quarter,
            @Param("excludedStatus") Integer excludedStatus,
            Pageable pageable);

    /**
     * 取「严格早于目标周期」且处于指定状态的报告（沿用上期的「被驳回期次」探测）。
     *
     * <p>周期口径与 {@link #findPriorPeriodCandidates} **逐字相同**——只把状态谓词反过来
     * （候选是 {@code <> :excludedStatus}，这里是 {@code = :status}）。
     * 两者口径若不一致会出现「候选里没有、驳回探测里也没有」的盲区：例如目标 2026-Q3、
     * 上期 2026-Q2 被驳回时，若探测只比年度（{@code periodYear < 2026}）就会漏掉它，
     * 从而把「上期报告被驳回」误报成「无上期报告」，企业得不到「去修改重提」的提示。</p>
     *
     * <p>返回实体（而不是 count）是因为前端要显示**被跳过的具体期次**
     * （{@code skippedRejectedPeriods = ["2025-Q4"]}）——只给个数没法让跳过这件事可见。</p>
     */
    @Query("SELECT r FROM CarbonReport r WHERE r.deleted = false "
            + "AND r.enterpriseId = :enterpriseId "
            + "AND r.periodYear IS NOT NULL "
            + "AND r.status = :status "
            + "AND (r.periodYear < :year "
            + "     OR (r.periodYear = :year AND :quarter IS NOT NULL "
            + "         AND r.periodQuarter IS NOT NULL AND r.periodQuarter < :quarter)) "
            + "ORDER BY r.periodYear DESC, r.periodQuarter DESC")
    List<CarbonReport> findPriorPeriodByStatus(
            @Param("enterpriseId") Long enterpriseId,
            @Param("year") Integer year,
            @Param("quarter") Integer quarter,
            @Param("status") Integer status,
            Pageable pageable);
}
