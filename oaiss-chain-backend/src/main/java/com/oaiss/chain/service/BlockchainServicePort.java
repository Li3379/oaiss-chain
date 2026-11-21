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
     * 按报告 ID 读回链上 v2 快照（链码 {@code QueryReportHistory} 最新一版）。
     *
     * @return 快照 JSON 原文；链上无该报告时返回 {@code null}
     */
    String queryReportSnapshot(Long reportId);

    /**
     * 按报告 ID 读回链上**全部**版本（链码 {@code QueryReportHistory} 整个历史数组）。
     *
     * <p><b>契约三条，必须一起读：</b></p>
     * <ol>
     *   <li><b>返回全部版本，不裁剪。</b>{@link #queryReportSnapshot} 是「最新一版」，
     *       本方法是「全版本」；两者调同一个链码函数，只是取法不同。</li>
     *   <li><b>顺序 = 账本顺序（旧 → 新），实现不负责倒序。</b>「最新在前」是展示语义，
     *       留在服务层反转——这样本方法可以被别的调用方复用而不必猜每个实现的排序约定。
     *       注意 Fabric 的 {@code GetHistoryForKey} 实测按 blockNum+txNum **逆序**迭代
     *       （新 → 旧），所以 Fabric 实现必须刻意反转回账本顺序，而不是把链码数组原样返回。</li>
     *   <li><b>链上无该键返回空列表，不是 null。</b>null 在这一层只应表示「调用失败」，
     *       而调用失败以异常表达。空列表的语义是「链上确实一个版本都没有」，与
     *       「读不到」是两件不同的事（T-22-16）。</li>
     * </ol>
     *
     * @param reportId 报告 ID（链上主键）
     * @return 按账本顺序排列的全部版本；无版本时为空列表（非 null）
     * @throws com.oaiss.chain.exception.BlockchainException 链码不可用或返回无法解析时
     */
    List<ChainReportVersionDto> queryReportHistory(Long reportId);

    boolean verifySignature(String data, String signature, String publicKey);

    Map<String, Object> checkConnection();

    Page<Map<String, Object>> listTransactions(Integer page, Integer size);

    Page<Map<String, Object>> listLatestBlocks(Integer page, Integer size);
}