package com.oaiss.chain.service;

import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.Reviewer;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.ReviewerRepository;
import com.oaiss.chain.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 审核员服务
 * 提供审核员信息查询、待审核报告管理等功能
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewerService {

    private static final List<Integer> HISTORY_STATUSES = List.of(
            ReportStatusEnum.APPROVED.getCode(),
            ReportStatusEnum.REJECTED.getCode(),
            ReportStatusEnum.ON_CHAIN.getCode()
    );

    private final ReviewerRepository reviewerRepository;
    private final CarbonReportRepository carbonReportRepository;
    private final EnterpriseRepository enterpriseRepository;
    private final UserRepository userRepository;
    private final CarbonService carbonService;

    /**
     * 审核事件仓储（Phase 22 / D-22-11 的列表页轮次）。
     *
     * <p><b>放在构造参数末尾</b>与 {@code CarbonService} 同一约定：既有测试的
     * {@code new ReviewerService(...)} 会编译失败一次，逼着逐处同步。</p>
     */
    private final com.oaiss.chain.repository.ReportReviewHistoryRepository reportReviewHistoryRepository;

    /**
     * 获取当前审核员信息
     */
    @Transactional(readOnly = true)
    public Reviewer getReviewerInfo(Long userId) {
        Reviewer reviewer = reviewerRepository.findByUserIdAndDeletedFalse(userId)
                .filter(r -> !r.getDeleted())
                .orElseThrow(() -> new RuntimeException("审核员信息不存在"));

        userRepository.findByIdAndDeletedFalse(userId)
                .map(User::getRealName)
                .filter(name -> name != null && !name.isBlank())
                .ifPresent(reviewer::setName);
        return reviewer;
    }

    /**
     * 获取待审核报告列表
     */
    @Transactional(readOnly = true)
    public Page<CarbonReport> getPendingReports(Long userId, Integer page, Integer size) {
        getReviewerInfo(userId);

        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<CarbonReport> reports = carbonReportRepository.findByStatusAndDeletedFalse(
                ReportStatusEnum.SUBMITTED.getCode(), pageable);
        // 可信签名链：待审列表即完成验签（有签名才验），审核员可在决策前分流问题报告
        reports.forEach(report -> {
            enrichReportDisplayFields(report);
            report.setSignatureValid(verifySignatureOf(report));
        });
        fillLastReviewRound(reports.getContent());
        return reports;
    }

    /**
     * 获取审核历史
     */
    @Transactional(readOnly = true)
    public Page<CarbonReport> getReviewHistory(Long userId, Integer page, Integer size) {
        Reviewer reviewer = getReviewerInfo(userId);

        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "updatedAt"));
        Page<CarbonReport> history = carbonReportRepository.findByReviewerIdAndStatusInAndDeletedFalse(
                reviewer.getUserId(), HISTORY_STATUSES, pageable);
        history.forEach(this::enrichReportDisplayFields);
        fillLastReviewRound(history.getContent());
        return history;
    }

    /**
     * 获取审核统计数据
     *
     * <p><b>三张卡量纲不同，这是 D-22-03 之后的正确形态（REQ-S6-03）：</b></p>
     * <ul>
     *   <li>{@code completedReviews} = {@code report_review_history} 里该审核员的<b>审核事件数</b>
     *       （一次通过或一次驳回各记一条）。驳回后重提再通过记 2 次，因此它**不再**等于
     *       {@code passedCount + rejectedCount}。</li>
     *   <li>{@code passedCount} / {@code rejectedCount} = <b>当前处于该终态的报告数</b>，
     *       与「审核历史」列表同源。保持报告口径：一份报告被驳回后通过时，
     *       它只算一份通过的报告，不会因为两次事件而被数两遍。</li>
     * </ul>
     *
     * <p><b>为什么必须改成事件计数：</b>按当前状态反推时，一份「驳回 → 重提 → 通过」的报告
     * 在统计里只算「通过」，「驳回」凭空消失，于是通过率恒虚高、勤勉审核员与橡皮图章
     * 无法区分。事件口径下通过率 = 通过事件 / 全部审核事件，与当前状态解耦。</p>
     *
     * <p><b>为什么不复用 {@code Reviewer.completedReviews}：</b>该生涯累加计数器含历史已删除报告的审核，
     * 会随测试数据清理而漂移，曾出现 156(生涯) vs 17(实存) 的口径错位。本方法读的是现存的
     * {@code report_review_history} 行（软删的不计），不是那个计数器。</p>
     *
     * <p>{@code totalReviews} 与 {@code completedReviews} 同值下发：前端通过率提示里的
     * {@code {count}} 必须与旁边的百分比同分母，显式字段比让前端靠
     * {@code completedReviews ?? totalReviews} 猜要可靠。</p>
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getStatistics(Long userId) {
        Reviewer reviewer = getReviewerInfo(userId);

        Map<String, Object> stats = new HashMap<>();
        stats.put("level", reviewer.getLevel());
        stats.put("organization", reviewer.getOrganization());

        long pendingCount = carbonReportRepository.countByStatusAndDeletedFalse(ReportStatusEnum.SUBMITTED.getCode());
        stats.put("pendingCount", pendingCount);

        // 报告口径：当前处于通过终态（APPROVED / ON_CHAIN）的报告数。不得改成事件计数。
        long passedCount = carbonReportRepository.countByReviewerIdAndStatusInAndDeletedFalse(
                reviewer.getUserId(),
                List.of(ReportStatusEnum.APPROVED.getCode(), ReportStatusEnum.ON_CHAIN.getCode()));
        stats.put("passedCount", passedCount);

        // 报告口径：当前处于驳回终态的报告数。不得改成事件计数。
        long rejectedCount = carbonReportRepository.countByReviewerIdAndStatusInAndDeletedFalse(
                reviewer.getUserId(),
                List.of(ReportStatusEnum.REJECTED.getCode()));
        stats.put("rejectedCount", rejectedCount);

        // 事件口径：审核事件的条数（通过 + 驳回各一条，一份报告可贡献多条）。
        long completedReviews = reportReviewHistoryRepository.countByReviewerIdAndDeletedFalse(reviewer.getUserId());
        stats.put("completedReviews", completedReviews);
        stats.put("totalReviews", completedReviews);

        return stats;
    }

    /**
     * 更新审核员状态
     */
    @Transactional
    public void incrementCompletedReviews(Long userId) {
        Reviewer reviewer = getReviewerInfo(userId);
        reviewer.setCompletedReviews(reviewer.getCompletedReviews() + 1);
        reviewerRepository.save(reviewer);
        log.info("审核员完成审核数更新: userId={}, completedReviews={}", userId, reviewer.getCompletedReviews());
    }

    private void enrichReportDisplayFields(CarbonReport report) {
        enterpriseRepository.findById(report.getEnterpriseId())
                .map(Enterprise::getEnterpriseName)
                .ifPresent(report::setEnterpriseName);

        if (report.getStatus() != null) {
            report.setStatusText(ReportStatusEnum.fromCode(report.getStatus()).getDescription());
        }
    }

    /**
     * 批量回填本页的 {@code lastReviewRound}（D-22-11 的「第 N 次审核」列）。
     *
     * <p><b>为什么是批量而不是逐行：</b>每页 10 行 × 两个标签页 × 每次翻页。
     * 逐行查询就是 20 次往返；本方法只发一条 {@code GROUP BY} 聚合。</p>
     *
     * <p><b>写的是实体上的 @Transient：</b>{@code ReviewerController} 的两个列表端点
     * 直接序列化 {@code Page<CarbonReport>} 实体，不是 DTO。详情/审核返回那条路径
     * 写的是 {@code CarbonReportResponse.lastReviewRound}，由 {@code CarbonService}
     * 填充——两条通道落点不同、语义相同（见两处的类注释）。</p>
     *
     * <p>无历史的报告保持 null（不写 0）：轮次语义是「尚无审核事件」，
     * 前端按 0 兜底算显示值，那是显示层的事。</p>
     */
    private void fillLastReviewRound(List<CarbonReport> reports) {
        if (reports == null || reports.isEmpty()) {
            return;
        }
        List<Long> ids = reports.stream()
                .map(CarbonReport::getId)
                .filter(id -> id != null)
                .toList();
        if (ids.isEmpty()) {
            return;
        }

        Map<Long, Integer> maxRounds = new HashMap<>();
        for (Object[] row : reportReviewHistoryRepository.findMaxRoundNoByReportIds(ids)) {
            if (row == null || row.length < 2 || row[0] == null || row[1] == null) {
                continue;
            }
            // MAX 在 Hibernate 下可能推导成 Long 而非 Integer，统一走 Number。
            maxRounds.put(((Number) row[0]).longValue(), ((Number) row[1]).intValue());
        }
        for (CarbonReport report : reports) {
            report.setLastReviewRound(maxRounds.get(report.getId()));
        }
    }

    /**
     * 委派 CarbonService.verifyReportSignature：
     * 保证待审列表验签载荷（signaturePayload）与详情弹窗、审核上链判定逻辑完全一致，
     * 杜绝「列表传 emissionData 误报验签失败、弹窗却显示验签通过」的割裂（Image 0 缺陷）。
     * 无签名 → null；验签异常/失败 → false；成功 → true
     */
    private Boolean verifySignatureOf(CarbonReport report) {
        return carbonService.verifyReportSignature(report);
    }
}
