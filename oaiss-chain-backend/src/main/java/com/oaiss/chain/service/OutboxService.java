package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.annotation.DistributedLock;
import com.oaiss.chain.dto.CarbonReportSnapshot;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.OutboxMessage;
import com.oaiss.chain.entity.ReportChainRecord;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.exception.BlockchainException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.OutboxMessageRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.util.EmissionDataValidator;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 区块链事务发件箱服务 (Transactional Outbox Service)
 * 保证业务数据库提交与区块链联盟链存证之间的 100% 最终一致性
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例 Bean 与 ObjectMapper，Lombok 持有引用是框架约定。")
public class OutboxService {

    public static final String AGGREGATE_REPORT = "REPORT";
    public static final String AGGREGATE_TRADE = "TRADE";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_SENT = "SENT";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_DEAD = "DEAD";

    private static final int MAX_RETRIES = 5;

    private final OutboxMessageRepository outboxMessageRepository;
    private final BlockchainServicePort blockchainService;
    private final CarbonReportRepository carbonReportRepository;
    private final TransactionRepository transactionRepository;
    /** v2 快照需要从 emissionData 原文明细里取出过程排放三项 */
    private final ObjectMapper objectMapper;
    /** 链上存证记录：补救上链路径同样必须双写（REQ-D4-04） */
    private final ReportChainRecordRepository reportChainRecordRepository;
    /** 延迟注入自身代理，解决定时扫描自调用绕过 @Transactional AOP 代理问题 */
    private final ObjectProvider<OutboxService> selfProvider;

    /**
     * 在业务本地事务中保存待上链发件箱消息
     */
    @Transactional
    public OutboxMessage saveOutboxMessage(String aggregateType, Long aggregateId, String topic, String payload) {
        String messageId = UUID.randomUUID().toString().replace("-", "");
        OutboxMessage message = OutboxMessage.builder()
                .messageId(messageId)
                .aggregateType(aggregateType)
                .aggregateId(aggregateId)
                .topic(topic)
                .payload(payload)
                .status(STATUS_PENDING)
                .retryCount(0)
                .build();

        message = outboxMessageRepository.save(message);
        if (log.isInfoEnabled()) {
            log.info("[OUTBOX] Stored pending outbox message: id={}, aggregate={}:{}",
                    message.getId(), aggregateType, aggregateId);
        }
        return message;
    }

    /**
     * 处理单条发件箱消息并向区块链提交存证
     */
    @Transactional
    public boolean processMessage(Long outboxMessageId) {
        OutboxMessage message = outboxMessageRepository.findById(outboxMessageId).orElse(null);
        if (message == null || STATUS_SENT.equals(message.getStatus()) || STATUS_DEAD.equals(message.getStatus())) {
            return false;
        }

        if (log.isInfoEnabled()) {
            log.info("[OUTBOX] Processing outbox message id={}, type={}, aggId={}, retry={}",
                    message.getId(), message.getAggregateType(), message.getAggregateId(), message.getRetryCount());
        }

        try {
            String txHash;
            if (AGGREGATE_REPORT.equalsIgnoreCase(message.getAggregateType())) {
                // 报告分支必须与主链路走同一个 v2 快照入口。
                // 原先这里调 v1 `commitReportToChain(payload)`：它只把 payload 原文上链，
                // 链上拿不到企业归属、周期、总量与签名——补救写进来的存证和正常上链的存证
                // 是两种不同结构，事后无法统一核验。同时它不校验报告状态，
                // 任何人触发就能把草稿「存证」上链。
                txHash = commitReportViaSnapshot(message.getAggregateId());
            } else if (AGGREGATE_TRADE.equalsIgnoreCase(message.getAggregateType())) {
                Transaction trade = transactionRepository.findByIdAndDeletedFalse(message.getAggregateId())
                        .orElseThrow(() -> new IllegalArgumentException(
                                "交易不存在或已删除: " + message.getAggregateId()));
                if (trade.getBlockchainTxHash() != null && !trade.getBlockchainTxHash().isBlank()) {
                    if (log.isInfoEnabled()) {
                        log.info("[OUTBOX] Trade {} already on chain, skip duplicate commit", trade.getId());
                    }
                    txHash = trade.getBlockchainTxHash();
                    upsertChainRecord(ReportChainRecord.ENTITY_TYPE_TRADE, trade.getId(), txHash);
                } else {
                    txHash = blockchainService.commitTradeToChain(message.getAggregateId(), message.getPayload());
                    if (txHash == null || txHash.isBlank()) {
                        throw BlockchainException.txCommitFailed(
                                String.valueOf(message.getAggregateId()),
                                "上链未返回有效交易哈希");
                    }
                    trade.setBlockchainTxHash(txHash);
                    upsertChainRecord(ReportChainRecord.ENTITY_TYPE_TRADE, trade.getId(), txHash);
                    transactionRepository.save(trade);
                }
            } else {
                throw new IllegalArgumentException("Unknown aggregate type: " + message.getAggregateType());
            }

            message.setStatus(STATUS_SENT);
            message.setErrorMessage(null);
            outboxMessageRepository.save(message);
            if (log.isInfoEnabled()) {
                log.info("[OUTBOX] Outbox message committed successfully: id={}, txHash={}", message.getId(), txHash);
            }
            return true;

        } catch (Exception e) {
            // ===== 幂等识别：目标已上链就不要把它改回失败 =====
            //
            // 场景（实测 trade 6）：@Async 首次投递与 @Scheduled 补偿扫描**同时**处理
            // 同一条 message。先到者提交成功并把哈希写进 transaction，但还没来得及把
            // message 置 SENT；后到者撞链码 `trade %s already exists`，进入本 catch 分支，
            // 把「另一个线程已经成功」的结果覆盖成 FAILED，重试 5 次后进 DEAD。
            //
            // 后果：链上存证是对的、transaction.blockchain_tx_hash 也是对的，
            // 但 outbox 台账显示失败，运维会去「补救」一笔已经成功的交易，
            // 而补救只会再次撞 already exists —— 永不解开的死结。
            //
            // **为什么不能靠异常文本判断**：Fabric Gateway 抛出的 EndorseException 只带
            // `ABORTED: failed to endorse transaction, see attached details for more info`，
            // 真正的 `already exists` 只出现在 peer 侧日志里，后端拿不到。
            // 所以改为查**业务侧事实**：目标记录的哈希是否已落库。
            // 已落库 = 这笔上链确实成功过，本消息的目的已达成。
            if (isTargetAlreadyOnChain(message)) {
                if (log.isWarnEnabled()) {
                    log.warn("[OUTBOX] Message {} target already has a chain hash (concurrent replay); "
                            + "marking SENT instead of retry: {}", message.getId(), e.getMessage());
                }
                message.setStatus(STATUS_SENT);
                message.setErrorMessage(null);
                outboxMessageRepository.save(message);
                return true;
            }

            int retries = message.getRetryCount() + 1;
            message.setRetryCount(retries);
            message.setErrorMessage(e.getMessage());

            if (retries >= MAX_RETRIES) {
                message.setStatus(STATUS_DEAD);
                message.setNextRetryAt(null);
                if (log.isErrorEnabled()) {
                    log.error("[OUTBOX-DEAD] Outbox message exceeded max retries and moved to DEAD-LETTER: id={}, aggId={}",
                            message.getId(), message.getAggregateId(), e);
                }
            } else {
                message.setStatus(STATUS_FAILED);
                // 指数退避: 2^retries 秒
                long backoffSeconds = (long) Math.pow(2, retries);
                message.setNextRetryAt(LocalDateTime.now().plusSeconds(backoffSeconds));
                if (log.isWarnEnabled()) {
                    log.warn("[OUTBOX-RETRY] Outbox commit failed, scheduled retry #{} in {}s: id={}",
                            retries, backoffSeconds, message.getId());
                }
            }

            outboxMessageRepository.save(message);
            return false;
        }
    }

    /**
     * 周期性后台补偿调度器：扫描未上链或达到重试时隙的发件箱记录
     */
    @Scheduled(fixedDelay = 10000)
    @DistributedLock(key = "'outbox:retry:scanner'", expireTime = 60, waitTime = 0)
    public void scheduleRetryPendingMessages() {
        List<OutboxMessage> retryableMessages = outboxMessageRepository.findPendingOrRetryableMessages(
                LocalDateTime.now(), PageRequest.of(0, 50));

        if (retryableMessages.isEmpty()) {
            return;
        }

        OutboxService self = selfProvider != null ? selfProvider.getIfAvailable(() -> this) : this;
        if (log.isInfoEnabled()) {
            log.info("[OUTBOX-SCHEDULER] Found {} pending/retryable outbox messages to process", retryableMessages.size());
        }
        for (OutboxMessage msg : retryableMessages) {
            try {
                self.processMessage(msg.getId());
            } catch (Exception e) {
                if (log.isErrorEnabled()) {
                    log.error("[OUTBOX-SCHEDULER] Error processing message id={}: {}", msg.getId(), e.getMessage());
                }
            }
        }
    }

    /**
     * 判断本消息的目标记录是否**已经拿到链上哈希**（即此前确实上链成功过）。
     *
     * <p>为什么用业务事实而不是异常文本：Fabric Gateway 的 {@code EndorseException}
     * 只透出 {@code ABORTED: failed to endorse transaction, see attached details for more info}，
     * 链码真正说的 `trade %s already exists` 只留在 peer 容器日志里，后端进程拿不到。
     * 依赖异常措辞做幂等判断，等于依赖一个永远不会出现的字符串。</p>
     *
     * <p>「哈希已落库」是可信判据：只有成功提交并解析出 txHash 的分支才会写它
     * （见 {@code processMessage} 的成功路径）。</p>
     *
     * @return true 表示目标已上链，本消息应视为达成目的
     */
    private boolean isTargetAlreadyOnChain(OutboxMessage message) {
        try {
            if (AGGREGATE_TRADE.equalsIgnoreCase(message.getAggregateType())) {
                return transactionRepository.findByIdAndDeletedFalse(message.getAggregateId())
                        .map(t -> t.getBlockchainTxHash() != null && !t.getBlockchainTxHash().isBlank())
                        .orElse(false);
            }
            if (AGGREGATE_REPORT.equalsIgnoreCase(message.getAggregateType())) {
                return carbonReportRepository.findById(message.getAggregateId())
                        .map(r -> r.getBlockchainTxHash() != null && !r.getBlockchainTxHash().isBlank())
                        .orElse(false);
            }
        } catch (Exception ignored) {
            // 查询本身失败时不做幂等判定：交给正常重试逻辑，不让一次读抖动改变结论
        }
        return false;
    }

    /**
     * 按 v2 快照口径上链报告，并回写哈希。
     *
     * <p>与 {@code CarbonService#applyApprovedReportSideEffects} 保持同一存证结构；
     * 报告不存在或不是权威状态（已通过 / 已上链）时拒绝，避免把草稿或已驳回内容写到链上。</p>
     */
    private String commitReportViaSnapshot(Long reportId) {
        CarbonReport report = carbonReportRepository.findById(reportId)
                .orElseThrow(() -> new IllegalArgumentException("报告不存在: " + reportId));

        Integer status = report.getStatus();
        if (!ReportStatusEnum.authoritativeCodes().contains(status)) {
            throw new IllegalStateException(
                    "报告状态不允许上链: " + status + "（仅接受审核通过/已上链）");
        }
        if (report.getBlockchainTxHash() != null && !report.getBlockchainTxHash().isBlank()) {
            // 已有 txHash：说明此前已成功上链，不能重复提交（链码本身也会因 state 已存在而报错）。
            log.info("[OUTBOX] Report {} already on chain, skip duplicate commit", reportId);
            return report.getBlockchainTxHash();
        }

        BigDecimal[] process = EmissionDataValidator.parseProcessEmissions(
                report.getEmissionData(), objectMapper);
        CarbonReportSnapshot snapshot = CarbonReportSnapshot.builder()
                .reportId(report.getId())
                .reportNo(report.getReportNo())
                .enterpriseId(report.getEnterpriseId())
                .accountingPeriod(report.getAccountingPeriod())
                .totalEmission(stringify(report.getTotalEmission()))
                .scope1Emission(stringify(report.getScope1Emission()))
                .scope2Emission(stringify(report.getScope2Emission()))
                .scope3Emission(stringify(report.getScope3Emission()))
                .desulfEmission(stringify(process[0]))
                .transmissionLossEmission(stringify(process[1]))
                .sf6Emission(stringify(process[2]))
                .signature(report.getSignatureData())
                .data(report.getEmissionData())
                .build();

        String txHash = blockchainService.commitReportSnapshot(snapshot);
        report.setBlockchainTxHash(txHash);
        report.setOnChainAt(LocalDateTime.now());
        // 与 CarbonService#applyApprovedReportSideEffects 的主路径同一步骤、同一语义：
        // 哈希赋值后立刻 upsert 存证记录，两者同生。本方法在 processMessage 的
        // @Transactional 内执行，故与 carbonReportRepository.save 天然同事务。
        upsertChainRecord(ReportChainRecord.ENTITY_TYPE_REPORT, report.getId(), txHash);
        if (Objects.equals(report.getStatus(), ReportStatusEnum.APPROVED.getCode())) {
            report.setStatus(ReportStatusEnum.ON_CHAIN.getCode());
        }
        carbonReportRepository.save(report);
        return txHash;
    }

    /**
     * 按 {@code uk_entity(entity_type, entity_id)} upsert 一条链上存证记录（补救路径）。
     *
     * <p><b>必须与 {@code CarbonService#upsertChainRecord} 保持同一语义</b>：
     * 两者都按 {@code uk_entity} 「先查后改」，任何一处改成裸
     * {@code save(ReportChainRecord.builder()...)} 都会在重复上链时撞唯一键。
     *
     * <p>重新上链成功时显式清零 {@code chainMark} 与 {@code chainMarkReason}，
     * 防止历史 {@code CERTIFY_REJECTED} 或 {@code HISTORICAL_MOCK} 脏标残留。</p>
     *
     * @param entityType 存证实体类型（REPORT / TRADE）
     * @param entityId   实体主键
     * @param txHash     链上交易哈希
     */
    private void upsertChainRecord(String entityType, Long entityId, String txHash) {
        ReportChainRecord record = reportChainRecordRepository
                .findByEntityTypeAndEntityIdAndDeletedFalse(entityType, entityId)
                .orElseGet(() -> ReportChainRecord.builder()
                        .entityType(entityType)
                        .entityId(entityId)
                        .build());
        record.setTxHash(txHash);
        record.setChainMark(null);
        record.setChainMarkReason(null);
        record.setMarkedAt(LocalDateTime.now());
        // markedBy 留 null：发件箱重试由定时任务驱动，没有操作人上下文。
        // marked_by 在 V1 中可空且外键为 ON DELETE SET NULL，null 合法。
        record.setMarkedBy(null);
        reportChainRecordRepository.save(record);
    }

    private static String stringify(BigDecimal value) {
        return value == null ? "" : value.toPlainString();
    }
}
