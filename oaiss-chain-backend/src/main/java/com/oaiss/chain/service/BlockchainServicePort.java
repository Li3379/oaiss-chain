package com.oaiss.chain.service;

import com.oaiss.chain.dto.CarbonReportSnapshot;
import com.oaiss.chain.dto.ChainReportVersionDto;

import org.springframework.data.domain.Page;

import java.util.List;
import java.util.Map;

public interface BlockchainServicePort {

    /**
     * <b>禁调黑名单</b>：链码里这三个函数是恒返回 VALID/空数组的桩，不碰账本——
     * {@code GetTransactionByID} / {@code QueryBlock} / {@code ListTransactions}。
     * 严禁经由通用 {@link #invokeChaincode} / {@link #queryChaincode} 调用它们：
     * 对不存在的交易号也会得到「已验证」的假结论。
     * 真实区块/交易数据由实现类自行解析区块事件流产出。
     */
    String invokeChaincode(String channelName, String chaincodeName, String functionName, String... args);

    String queryChaincode(String channelName, String chaincodeName, String functionName, String... args);

    /**
     * 兼容旧签名：只存 emissionData 原文，链上无主体归属（v1）。
     *
     * @deprecated 用 {@link #commitReportSnapshot} 存完整快照，
     *             v1 记录无法回答「这份报告属于哪家企业」。
     */
    @Deprecated
    String commitReportToChain(Long reportId, String reportData);

    /**
     * 存证碳报告**完整快照**（v2）：含企业归属、核算周期、总量、三范围、签名与原文明细。
     *
     * <p>v1 只存 emissionData 原文且 EnterpriseID 从未赋值，链上无法独立验证主体。
     * v2 使链上记录能回答「谁、什么时候、报了多少」。</p>
     */
    String commitReportSnapshot(CarbonReportSnapshot snapshot);

    String commitTradeToChain(Long tradeId, String tradeData);

    String queryBlock(Long blockNumber);

    /**
     * 按报告身份读回链上 v2 快照（链码 {@code QueryReportHistory} 最新一版）。
     *
     * <p>「最新」指的是 {@link #queryReportHistory} 那套跨键归并结果的尾部——
     * 两个方法从同一份归并结果取值，因此不可能对「哪一版是最新」给出不同答案。</p>
     *
     * @param ref 报告身份（数据库 ID + reportNo 链上键）
     * @return 快照 JSON 原文；链上没有任何属于该报告的版本时返回 {@code null}
     */
    String queryReportSnapshot(ReportLedgerRef ref);

    /**
     * 按报告身份读回链上**全部**版本（链码 {@code QueryReportHistory} 整个历史数组）。
     *
     * <p><b>契约四条，必须一起读：</b></p>
     * <ol>
     *   <li><b>属于该报告的全部版本不裁剪。</b>{@link #queryReportSnapshot} 是「最新一版」，
     *       本方法是「全版本」；两者调同一个链码函数，只是取法不同。
     *       链上同一个 reportNo 的版本可能分处两个键（reportNo 键与遗留的数字键），
     *       实现必须把两处都读到——只读一处会静默少版本。</li>
     *   <li><b>顺序 = 账本顺序（旧 → 新），实现不负责倒序。</b>「最新在前」是展示语义，
     *       留在服务层反转——这样本方法可以被别的调用方复用而不必猜每个实现的排序约定。
     *       注意 Fabric 的 {@code GetHistoryForKey} 实测按 blockNum+txNum **逆序**迭代
     *       （新 → 旧），所以 Fabric 实现必须刻意反转回账本顺序，而不是把链码数组原样返回。</li>
     *   <li><b>链上无该键（或空 payload）返回空列表，不是 null。</b>null 在这一层只应表示
     *       「调用失败」，而调用失败以异常表达。空列表的语义是「链上确实一个版本都没有」，
     *       与「读不到」是两件不同的事（T-22-16）。链码对不存在的 key 返回的是**空输出**
     *       （实测 stdout 只有一个换行），不是 {@code []}——实现必须显式把空/空白 payload
     *       归一为空列表，不能依赖 JSON 解析器的副作用。</li>
     *   <li><b>只返回链上 {@code reportNo} 与 {@code ref.reportNo} 精确相等的版本；
     *       无法归属的记录不得呈现。</b>检验身份的是链上 {@code reportNo} 字段，不是链上
     *       {@code reportId} 字段——后者存的就是写入时的 state key（{@code chaincode.go}
     *       把入参原样写进快照），与被查键恒等，用它做身份校验等于没校验。
     *       任一候选键读取失败 → 整体抛，绝不返回部分结果：少一版的「成功」
     *       正是本缺陷的形态。</li>
     * </ol>
     *
     * @param ref 报告身份（数据库 ID + reportNo 链上键）
     * @return 按账本顺序排列的全部版本；无版本时为空列表（非 null）
     * @throws com.oaiss.chain.exception.BlockchainException 链码不可用或返回无法解析时
     */
    List<ChainReportVersionDto> queryReportHistory(ReportLedgerRef ref);

    boolean verifySignature(String data, String signature, String publicKey);

    Map<String, Object> checkConnection();

    Page<Map<String, Object>> listTransactions(Integer page, Integer size);

    /**
     * 当前实现是否为 Mock 模式（无真实 Fabric 账本）。
     * 真实实现与 Mockito 默认桩均为 false，仅 {@link MockBlockchainService} 覆写为 true。
     */
    default boolean isMockMode() {
        return false;
    }

    /**
     * 带多维过滤条件的链上交易分页查询。
     */
    default Page<Map<String, Object>> listTransactions(
            Integer page,
            Integer size,
            String txHash,
            Long blockNumber,
            String functionName,
            String status,
            String keyword) {
        return listTransactions(page, size);
    }

    /**
     * 按交易哈希查询链上单笔交易详情（查无返回 {@code null}；Mock 模式返回 {@code null}；
     * 通道断连或不可解析时抛 {@link com.oaiss.chain.exception.BlockchainException}）。
     */
    Map<String, Object> queryTransactionByHash(String txHash);

    /**
     * 统计链上账本各维度计数（区块总数、交易总数、有效/无效交易数、按函数分类计数等）。
     */
    Map<String, Object> getChainLedgerCounts();

    Page<Map<String, Object>> listLatestBlocks(Integer page, Integer size);
}