package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.oaiss.chain.dto.CarbonReportSnapshot;
import com.oaiss.chain.dto.ChainReportVersionDto;
import com.oaiss.chain.config.FabricProperties;
import com.oaiss.chain.exception.BlockchainException;
import io.grpc.Status;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hyperledger.fabric.client.CloseableIterator;
import org.hyperledger.fabric.client.CommitException;
import org.hyperledger.fabric.client.Contract;
import org.hyperledger.fabric.client.EndorseException;
import org.hyperledger.fabric.client.Network;
import org.hyperledger.fabric.protos.common.Block;
import org.hyperledger.fabric.protos.common.BlockMetadataIndex;
import org.hyperledger.fabric.protos.common.ChannelHeader;
import org.hyperledger.fabric.protos.common.Envelope;
import org.hyperledger.fabric.protos.common.Payload;
import org.hyperledger.fabric.protos.common.SignatureHeader;
import org.hyperledger.fabric.protos.msp.SerializedIdentity;
import org.hyperledger.fabric.protos.peer.ChaincodeActionPayload;
import org.hyperledger.fabric.protos.peer.ChaincodeEndorsedAction;
import org.hyperledger.fabric.protos.peer.ChaincodeInvocationSpec;
import org.hyperledger.fabric.protos.peer.ChaincodeProposalPayload;
import org.hyperledger.fabric.protos.peer.ChaincodeSpec;
import org.hyperledger.fabric.protos.peer.Endorsement;
import org.hyperledger.fabric.protos.peer.TransactionAction;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@Profile("fabric")
@RequiredArgsConstructor
public class FabricBlockchainService implements BlockchainServicePort {

    private static final long EVENT_STREAM_START_BLOCK = 0L;
    // Historical block replay from block 0 over a single event stream needs
    // headroom: 2s caused the Fabric peer to RST_STREAM (CANCEL) mid-replay,
    // making /blockchain/blocks and /blockchain/transactions always return
    // empty. 60s covers full replay for realistic local networks; see BUG-05
    // (transactions list may still need a filtered-event redesign for scale).
    private static final long EVENT_STREAM_TIMEOUT_SECONDS = 60L;

    private final Contract carbonContract;
    private final Network fabricNetwork;
    private final FabricProperties props;
    private final ObjectMapper objectMapper;

    @Override
    public String invokeChaincode(String channelName, String chaincodeName, String functionName, String... args) {
        try {
            log.info("[FABRIC] Invoking chaincode: channel={}, chaincode={}, function={}",
                    channelName, chaincodeName, functionName);
            byte[] result = carbonContract.submitTransaction(functionName, args);
            return new String(result, StandardCharsets.UTF_8);
        } catch (EndorseException e) {
            throw BlockchainException.chaincodeInvokeFailed(chaincodeName, e.getMessage());
        } catch (CommitException e) {
            throw BlockchainException.txCommitFailed("invoke", e.getMessage());
        } catch (Exception e) {
            throw BlockchainException.chaincodeInvokeFailed(chaincodeName, e.getMessage());
        }
    }

    @Override
    public String queryChaincode(String channelName, String chaincodeName, String functionName, String... args) {
        try {
            log.info("[FABRIC] Querying chaincode: channel={}, chaincode={}, function={}",
                    channelName, chaincodeName, functionName);
            byte[] result = carbonContract.evaluateTransaction(functionName, args);
            return new String(result, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw BlockchainException.chaincodeInvokeFailed(chaincodeName, e.getMessage());
        }
    }

    @Override
    public String commitReportToChain(Long reportId, String reportData) {
        try {
            log.info("[FABRIC] Committing carbon report to chain: reportId={}", reportId);
            byte[] result = carbonContract.submitTransaction(
                    "CreateCarbonReport",
                    String.valueOf(reportId),
                    reportData
            );
            String response = new String(result, StandardCharsets.UTF_8);
            log.info("[FABRIC] Report committed: reportId={}, response={}", reportId, response);
            return extractTxHashFromResponse(response);
        } catch (EndorseException e) {
            throw BlockchainException.smartContractError("CreateCarbonReport", e.getMessage());
        } catch (CommitException e) {
            throw BlockchainException.txCommitFailed(String.valueOf(reportId), e.getMessage());
        } catch (Exception e) {
            throw BlockchainException.txCommitFailed(String.valueOf(reportId), e.getMessage());
        }
    }

    /**
     * 存证碳报告完整快照（v2）。
     *
     * <p>调用链码 {@code CreateCarbonReportV2}，把企业归属、周期、总量、三范围与签名
     * 一并写入链上，使链上记录能独立回答「谁、什么时候、报了多少」。
     * 旧函数 {@code CreateCarbonReport} 保留在链码里，历史记录不受影响。</p>
     */
    @Override
    public String commitReportSnapshot(CarbonReportSnapshot snapshot) {
        try {
            // ===== 链上键：用 business 唯一号 reportNo，不用自增主键 =====
            //
            // 与 commitTradeToChain 同一根因（BUG-QA-09）：链上 state key 若取自增主键，
            // 主键复用后新报告会把存证写到旧报告的位置。报告侧因为是覆盖写，
            // 这个错误**不会报错**，只会静默把 A 报告的存证换成 B 报告的——
            // 比交易侧更隐蔽（交易侧至少会 already exists 报错）。
            //
            // 实测证据（2026-11-27 全账本 keys 0–40 扫描）：
            //   · 裸 key "5" 里是**同一 reportNo** 的旧版（total 5030 / txHash ef682b4e，
            //     reportNo 键下才是最新一版 5430 / f25fa30b）——它是版本，不是别人的数据；
            //   · 真正「同号键装着别的报告」的是 key "1" 与 key "3"（链上 reportNo
            //     与 DB 同 id 报告的 reportNo 不同）；
            //   · ids 6/7/8/12/13 的链上版本**只**在数字键下（reportNo 键为空）。
            // 读侧因此必须同时查 reportNo 键与数字键，并按 reportNo 过滤身份——
            // 见 queryReportHistory(ReportLedgerRef) 的四条契约。
            //
            // 选 reportNo 而不是 reportID 的理由同交易侧：report_no 是时间戳+随机后缀，
            // 天然唯一且永不复用。为空时退回自增主键（存量报告均有 reportNo）。
            String reportNo = nullSafe(snapshot.getReportNo()).trim();
            String ledgerKey = reportNo.isEmpty()
                    ? String.valueOf(snapshot.getReportId())
                    : reportNo;
            if (reportNo.isEmpty()) {
                log.warn("[FABRIC] report snapshot 缺少 reportNo，退回自增主键做链上键：reportId={}",
                        snapshot.getReportId());
            }

            log.info("[FABRIC] Committing report snapshot v2: reportId={}, ledgerKey={}, enterpriseId={}",
                    snapshot.getReportId(), ledgerKey, snapshot.getEnterpriseId());
            byte[] result = carbonContract.submitTransaction(
                    "CreateCarbonReportV2",
                    ledgerKey,
                    nullSafe(snapshot.getReportNo()),
                    String.valueOf(snapshot.getEnterpriseId()),
                    nullSafe(snapshot.getAccountingPeriod()),
                    nullSafe(snapshot.getTotalEmission()),
                    nullSafe(snapshot.getScope1Emission()),
                    nullSafe(snapshot.getScope2Emission()),
                    nullSafe(snapshot.getScope3Emission()),
                    nullSafe(snapshot.getDesulfEmission()),
                    nullSafe(snapshot.getTransmissionLossEmission()),
                    nullSafe(snapshot.getSf6Emission()),
                    nullSafe(snapshot.getSignature()),
                    nullSafe(snapshot.getData())
            );
            String response = new String(result, StandardCharsets.UTF_8);
            log.info("[FABRIC] Snapshot committed: reportId={}, response={}", snapshot.getReportId(), response);
            return extractTxHashFromResponse(response);
        } catch (EndorseException e) {
            throw BlockchainException.smartContractError("CreateCarbonReportV2", e.getMessage());
        } catch (Exception e) {
            throw BlockchainException.connectionFailed("提交快照到链上失败: " + e.getMessage());
        }
    }

    /** 链码参数不允许 null；空串会被链码原样存下，语义上等同「未提供」。 */
    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    @Override
    public String commitTradeToChain(Long tradeId, String tradeData) {
        try {
            // ===== 链上键：优先用业务唯一号 tradeNo，而不是数据库自增主键 =====
            //
            // 为什么必须这样：链码的 CreateTradeRecord 是**只增不改**（state 已存在就返回
            // `trade %s already exists`）。若 key 取自增主键，主键一旦复用（旧交易被删、
            // 清库重建、数据迁移），新交易就会撞上旧交易的 state，永远无法上链。
            //
            // 实测事故：数据库 trade#5 是 2026-11-22 的 4 吨交易，而链上 trade~5 里存的
            // 是 2026-11-18 的 100 吨交易——两条不同的业务记录抢用了同一个 key，
            // 新交易被 `already exists` 拒绝、重试 5 次进死信，blockchain_tx_hash 恒为 NULL。
            // 更危险的是：按 tradeId 去链上核验，读回的是**另一笔交易**的内容。
            //
            // tradeNo（如 trade_1795321043430_f6401bcd）由时间戳+随机后缀生成，天然唯一
            // 且永不复用，是账本里合适的业务主键。取不到时退回自增主键（保持旧行为，
            // 不因解析失败阻断上链）。
            String ledgerKey = extractTradeNo(tradeData);
            if (ledgerKey == null) {
                ledgerKey = String.valueOf(tradeId);
                log.warn("[FABRIC] trade payload 缺少 tradeNo，退回自增主键做链上键：tradeId={}", tradeId);
            }

            log.info("[FABRIC] Committing trade to chain: tradeId={}, ledgerKey={}", tradeId, ledgerKey);
            byte[] result = carbonContract.submitTransaction(
                    "CreateTradeRecord",
                    ledgerKey,
                    tradeData
            );
            String response = new String(result, StandardCharsets.UTF_8);
            log.info("[FABRIC] Trade committed: tradeId={}, ledgerKey={}, response={}", tradeId, ledgerKey, response);
            return extractTxHashFromResponse(response);
        } catch (EndorseException e) {
            throw BlockchainException.smartContractError("CreateTradeRecord", e.getMessage());
        } catch (CommitException e) {
            throw BlockchainException.txCommitFailed(String.valueOf(tradeId), e.getMessage());
        } catch (Exception e) {
            throw BlockchainException.txCommitFailed(String.valueOf(tradeId), e.getMessage());
        }
    }

    /**
     * 从交易 payload 里取业务唯一号 {@code tradeNo}。
     *
     * <p>返回 null 表示取不到（payload 非 JSON、缺该键、或值为空）——
     * 调用方退回自增主键，不因解析失败阻断上链。</p>
     */
    private String extractTradeNo(String tradeData) {
        if (tradeData == null || tradeData.isBlank()) return null;
        try {
            JsonNode node = objectMapper.readTree(tradeData).path("tradeNo");
            if (!node.isTextual()) return null;
            String value = node.asText().trim();
            return value.isEmpty() ? null : value;
        } catch (Exception e) {
            log.debug("[FABRIC] trade payload 解析失败，退回自增主键做链上键: {}", e.getMessage());
            return null;
        }
    }

    @Override
    public String queryBlock(Long blockNumber) {
        try {
            log.info("[FABRIC] Querying block: {}", blockNumber);
            Block block = readSingleBlock(blockNumber)
                    .orElseThrow(() -> BlockchainException.blockQueryFailed(blockNumber, "Block not found in event stream"));
            return objectMapper.writeValueAsString(toBlockRecord(block));
        } catch (BlockchainException e) {
            throw e;
        } catch (Exception e) {
            throw BlockchainException.blockQueryFailed(blockNumber, e.getMessage());
        }
    }

    /**
     * 链上最新一版 v2 快照 = 归并结果的尾部（{@link BlockchainServicePort#queryReportSnapshot}）。
     *
     * <p><b>为什么不再「取链码数组首元素」：</b>Phase 22 起写侧把链上键从自增 ID 换成
     * {@code reportNo}，而存量版本留在数字键下。只按一个键读，会读到「另一处」的历史：
     * 例如 id=5 的数字键下只有 2026-11-21 的旧版，reportNo 键下才有 2026-11-22 的最新版；
     * ids 6/7/8/12/13 则相反，只在数字键下有版本。所以「最新一版」必须来自
     * {@link #reportVersions(ReportLedgerRef)} 的跨键归并结果，而不是任何单个键的数组位置。</p>
     *
     * <p>取值语义（区分「读不到」与「确实没有」）：链上没有任何<b>可归属</b>版本时返回
     * {@code null}；候选键读取失败抛 {@code BlockchainException}，不吞成 null。</p>
     */
    @Override
    public String queryReportSnapshot(ReportLedgerRef ref) {
        List<JsonNode> merged = reportVersions(ref);
        return merged.isEmpty() ? null : merged.get(merged.size() - 1).toString();
    }

    /**
     * 链上全部版本，按**账本顺序（旧 → 新）**返回（{@link BlockchainServicePort#queryReportHistory}）。
     *
     * <p>端口契约要求「实现不负责倒序」——本方法返回账本顺序，「最新在前」由服务层反转。
     * 归并（含每个键内的「新 → 旧」反转）在 {@link #reportVersions(ReportLedgerRef)} 完成，
     * 与 {@link #queryReportSnapshot} 共用同一份结果，两者不可能对「最新版」给出相反答案。</p>
     *
     * <p>字段缺失一律留 {@code null}，不用 {@code asText(null)}：Jackson 的
     * {@code asText(null)} 对缺失节点返回的是字符串 {@code "null"}，前端会把它
     * 渲染成一行看得见的「null」。</p>
     */
    @Override
    public List<ChainReportVersionDto> queryReportHistory(ReportLedgerRef ref) {
        List<JsonNode> merged = reportVersions(ref);
        List<ChainReportVersionDto> ledgerOrder = new ArrayList<>(merged.size());
        for (JsonNode node : merged) {
            ledgerOrder.add(toChainReportVersion(node));
        }
        return ledgerOrder;
    }

    /**
     * 候选链上键：reportNo 键（primary）在前，数字键（legacy）在后；去重。
     *
     * <p>数字键<b>永远</b>是候选：ids 6/7/8/12/13 的链上版本只在数字键下，去掉它
     * 这些报告会直接从「2 版」变成「链上查无」，对账也会从 MATCHED 变 MISSING。</p>
     */
    private List<String> candidateKeys(ReportLedgerRef ref) {
        List<String> keys = new ArrayList<>(2);
        if (ref.reportNo() != null) {
            keys.add(ref.reportNo());
        }
        String idKey = String.valueOf(ref.reportId());
        if (!keys.contains(idKey)) {
            keys.add(idKey);
        }
        return keys;
    }

    /**
     * 按候选键读出所有<b>可归属于该报告</b>的版本，合并成账本顺序（旧 → 新）。
     *
     * <p>三步，缺一不可：</p>
     * <ol>
     *   <li><b>解析候选键</b>（{@link #candidateKeys}）：reportNo 键 + 数字键。</li>
     *   <li><b>身份过滤</b>：只保留链上 {@code reportNo} 与 {@code ref.reportNo} 精确相等的
     *       记录。链上 {@code reportId} 字段是写入时的 state key（{@code chaincode.go}
     *       原样写入入参），与被查键恒等，<b>不能</b>用来做身份校验。
     *       被过滤的记录只记 WARN，不改链、不删链。</li>
     *   <li><b>稳定归并</b>：每个键内先反转成旧 → 新且不再重排；跨键按 {@code createdAt}
     *       两路归并；同一时刻 legacy（数字键）在前、primary（reportNo 键）在后。
     *       {@code createdAt} 缺失/不可解析视为最旧。</li>
     * </ol>
     *
     * <p>任一候选键读取失败即抛（{@link #readReportHistory(String)}），不返回部分结果。</p>
     */
    private List<JsonNode> reportVersions(ReportLedgerRef ref) {
        List<List<JsonNode>> groups = new ArrayList<>(2);
        List<String> keys = candidateKeys(ref);
        for (String key : keys) {
            List<JsonNode> newestFirst = readReportHistory(key);
            List<JsonNode> attributable = new ArrayList<>(newestFirst.size());
            // 链码按 Fabric 实测顺序返回（新 → 旧）。逐项倒序走一遍，
            // 既完成「key 内反转成账本顺序」，又顺手做身份过滤——绝不对数组整体重排，
            // 同一键内的相对次序必须原样保留。
            for (int i = newestFirst.size() - 1; i >= 0; i--) {
                JsonNode node = newestFirst.get(i);
                String foundReportNo = textOrNull(node, "reportNo");
                if (ref.reportNo() != null && ref.reportNo().equals(foundReportNo)) {
                    attributable.add(node);
                } else {
                    log.warn("[FABRIC] 跳过无法归属的链上报告版本：key={}, expectedReportNo={}, foundReportNo={}",
                            key, ref.reportNo(), foundReportNo);
                }
            }
            groups.add(attributable);
        }
        return mergeLedgerOrder(groups);
    }

    /**
     * 跨键稳定归并：返回账本顺序（旧 → 新）。
     *
     * <p>最多两路（{@code candidateKeys} 至多两个）：groups[0] 是 primary（reportNo 键），
     * groups[1] 是 legacy（数字键）。同一 {@code createdAt} 时 legacy 在前、primary 在后——
     * 确定性优先：链码 {@code createdAt} 只到秒（{@code chaincode.go} 用 RFC3339 秒级），
     * 同秒并列时无法分辨物理先后，只能钉死一个规则，否则顺序取决于 sort 实现而偶发漂移。</p>
     */
    private List<JsonNode> mergeLedgerOrder(List<List<JsonNode>> groups) {
        if (groups.isEmpty()) {
            return new ArrayList<>();
        }
        if (groups.size() == 1) {
            return new ArrayList<>(groups.get(0));
        }
        List<JsonNode> legacy = groups.get(1);
        List<JsonNode> primary = groups.get(0);
        List<JsonNode> merged = new ArrayList<>(legacy.size() + primary.size());
        int i = 0;
        int j = 0;
        while (i < legacy.size() && j < primary.size()) {
            // <=：同一时刻 legacy 先出，于是 primary 被排在后面（tie-break 规则）
            if (createdAtInstant(legacy.get(i)).compareTo(createdAtInstant(primary.get(j))) <= 0) {
                merged.add(legacy.get(i++));
            } else {
                merged.add(primary.get(j++));
            }
        }
        while (i < legacy.size()) {
            merged.add(legacy.get(i++));
        }
        while (j < primary.size()) {
            merged.add(primary.get(j++));
        }
        return merged;
    }

    /** {@code createdAt} → Instant；缺失或不可解析视为最旧（{@code Instant.MIN}）。 */
    private Instant createdAtInstant(JsonNode node) {
        String createdAt = textOrNull(node, "createdAt");
        if (createdAt == null) {
            return Instant.MIN;
        }
        try {
            return Instant.parse(createdAt);
        } catch (Exception e) {
            // 秒级/带偏移等变体都试一遍；仍失败则按「最旧」处理，不抛——
            // 排序失败不该把一份可读的账本记录变成 500。
            try {
                return java.time.OffsetDateTime.parse(createdAt).toInstant();
            } catch (Exception ignored) {
                log.warn("[FABRIC] 链上 createdAt 无法解析，按最旧排序：createdAt={}", createdAt);
                return Instant.MIN;
            }
        }
    }

    /**
     * 调链码 {@code QueryReportHistory} 并解析成节点数组，**顺序与链码返回一致**（实测新 → 旧）。
     *
     * <p><b>空/空白 payload = 空列表，这是契约而不是巧合。</b>链码对不存在的 key 走
     * {@code GetHistoryForKey} 的空迭代，返回的是空输出（实测 {@code od -An -c} 只有一个
     * {@code \n}），不是 {@code []}。此前能工作靠的是 {@code readTree("")} 返回
     * {@code MissingNode}、{@code isArray()} 为假——一旦有人把解析换成
     * {@code readValue}（对空串抛异常）或删掉 {@code isBlank} 分支，
     * 「链上无此报告」就会变成 500。这里显式归一。</p>
     *
     * <p>解析失败 → {@code BlockchainException}；候选键中任何一个失败都整体抛，
     * 由上层决定是错误态（服务层/详情页）还是 UNVERIFIABLE（对账）。</p>
     */
    private List<JsonNode> readReportHistory(String key) {
        String historyJson;
        try {
            log.info("[FABRIC] Querying report history: ledgerKey={}", key);
            byte[] result = carbonContract.evaluateTransaction("QueryReportHistory", key);
            historyJson = new String(result, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw BlockchainException.chaincodeInvokeFailed("QueryReportHistory", e.getMessage());
        }

        List<JsonNode> versions = new ArrayList<>();
        if (historyJson == null || historyJson.isBlank()) {
            return versions;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(historyJson);
        } catch (Exception e) {
            throw BlockchainException.chaincodeInvokeFailed("QueryReportHistory",
                    "链上历史无法解析: " + e.getMessage());
        }
        // 「合法 JSON 但不是数组」不算「链上没有版本」：链码只回数组，
        // 一旦出现对象/标量（如代理或链码返回 {"error":...}），那是读路径坏了，
        // 必须抛错。之前这里 `if (root.isArray())` 之外静默返回空列表，
        // 等于把一次故障渲染成「链上零版本」——与端口契约（无法解析要抛）相反。
        if (root == null || root.isNull() || root.isMissingNode()) {
            return versions;
        }
        if (!root.isArray()) {
            String preview = historyJson.length() > 200 ? historyJson.substring(0, 200) + "..." : historyJson;
            throw BlockchainException.chaincodeInvokeFailed("QueryReportHistory",
                    "链上历史不是数组（读路径异常，不可当作「链上无版本」）: " + preview);
        }
        root.forEach(versions::add);
        return versions;
    }

    /**
     * 链上节点 → 最低披露 DTO。
     *
     * <p><b>只取五个展示字段，且刻意不取 txHash / enterpriseId / signature / data</b>：
     * {@link ChainReportVersionDto} 里没有这些字段，泄露在类型层面不可能（T-22-12）。</p>
     *
     * <p>v1 老记录没有 period/total/三范围（链码显式标注 {@code schemaVersion="v1"}），
     * 这些取不到就是 {@code null}——不是 0，也不是空串。</p>
     */
    private ChainReportVersionDto toChainReportVersion(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return ChainReportVersionDto.builder()
                .createdAt(textOrNull(node, "createdAt"))
                .accountingPeriod(textOrNull(node, "accountingPeriod"))
                .totalEmission(textOrNull(node, "totalEmission"))
                .scope1Emission(textOrNull(node, "scope1Emission"))
                .scope2Emission(textOrNull(node, "scope2Emission"))
                .scope3Emission(textOrNull(node, "scope3Emission"))
                .schemaVersion(textOrNull(node, "schemaVersion"))
                .build();
    }

    /**
     * 取文本字段；缺失 / JSON null / 空串归一为 {@code null}。
     *
     * <p>不用 {@code asText(null)}：Jackson 对缺失节点会返回字面量 {@code "null"}，
     * 前端会把它当真实内容渲染出来。</p>
     */
    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isEmpty() ? null : text;
    }

    @Override
    public boolean verifySignature(String data, String signature, String publicKey) {
        try {
            log.info("[FABRIC] Verifying signature for data length: {}", data.length());
            byte[] result = carbonContract.evaluateTransaction("VerifySignature", data, signature, publicKey);
            String response = new String(result, StandardCharsets.UTF_8);
            return Boolean.parseBoolean(response);
        } catch (Exception e) {
            log.error("[FABRIC] Signature verification failed: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public Map<String, Object> checkConnection() {
        Map<String, Object> status = new HashMap<>();
        status.put("connected", true);
        status.put("channel", props.getChannelName());
        status.put("peers", 1);
        status.put("orderers", 1);
        status.put("mode", "FABRIC");
        status.put("mspId", props.getMspId());
        status.put("chaincode", props.getChaincodeName());
        status.put("caEnabled", props.getCa().isEnabled());
        status.put("timestamp", LocalDateTime.now().toString());
        return status;
    }

    @Override
    public Page<Map<String, Object>> listTransactions(Integer page, Integer size) {
        try {
            log.info("[FABRIC] Listing transactions: page={}, size={}", page, size);
            List<Map<String, Object>> transactions = collectBlocksByProbe().stream()
                    .flatMap(block -> extractTransactions(block).stream())
                    .sorted(Comparator
                            .comparing((Map<String, Object> tx) -> asLong(tx.get("blockNumber"))).reversed()
                            .thenComparing(tx -> String.valueOf(tx.getOrDefault("timestamp", "")), Comparator.reverseOrder()))
                    .toList();
            return toPage(transactions, page, size);
        } catch (Exception e) {
            log.error("[FABRIC] Failed to list transactions: {}", e.getMessage());
            return new PageImpl<>(new ArrayList<>(), PageRequest.of(page - 1, size), 0);
        }
    }

    @Override
    public Page<Map<String, Object>> listLatestBlocks(Integer page, Integer size) {
        try {
            log.info("[FABRIC] Listing latest blocks: page={}, size={}", page, size);
            List<Map<String, Object>> blocks = collectBlocksByProbe().stream()
                    .map(this::toBlockRecord)
                    .sorted(Comparator.comparing((Map<String, Object> block) -> asLong(block.get("blockNumber"))).reversed())
                    .toList();
            return toPage(blocks, page, size);
        } catch (Exception e) {
            log.error("[FABRIC] Failed to list blocks: {}", e.getMessage());
            return new PageImpl<>(new ArrayList<>(), PageRequest.of(page - 1, size), 0);
        }
    }

    /**
     * Read all blocks one-by-one from block 0 with a fresh short-lived event
     * stream per block. A single long-lived replay stream (startBlock=0) is
     * cancelled by the Fabric peer mid-replay (RST_STREAM / CANCEL), which made
     * block/transaction listings return empty (BUG-05). Per-block streams are
     * reliable because each one closes after its first block.
     */
    private List<Block> collectBlocksByProbe() {
        List<Block> blocks = new ArrayList<>();
        long blockNumber = 0L;
        while (true) {
            Optional<Block> maybe = probeSingleBlock(blockNumber);
            if (maybe.isEmpty()) {
                break;
            }
            blocks.add(maybe.get());
            blockNumber++;
            if (blockNumber > 10_000L) {
                log.warn("[FABRIC] Block probe exceeded sanity limit at {}", blockNumber);
                break;
            }
        }
        return blocks;
    }

    /**
     * Probe one block with a short deadline. Unlike readSingleBlock (60s), a
     * missing block must fail fast so block listing does not stall on the first
     * absent height. Existing blocks return immediately regardless.
     */
    private Optional<Block> probeSingleBlock(Long blockNumber) {
        var request = fabricNetwork.newBlockEventsRequest()
                .startBlock(blockNumber)
                .build();
        try (CloseableIterator<Block> iterator = request.getEvents(
                callOptions -> callOptions.withDeadlineAfter(3L, TimeUnit.SECONDS))) {
            if (iterator.hasNext()) {
                Block block = iterator.next();
                if (block.hasHeader() && block.getHeader().getNumber() == blockNumber) {
                    return Optional.of(block);
                }
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private Optional<Block> readSingleBlock(Long blockNumber) {
        var request = fabricNetwork.newBlockEventsRequest()
                .startBlock(blockNumber)
                .build();

        try (CloseableIterator<Block> iterator = request.getEvents(
                callOptions -> callOptions.withDeadlineAfter(EVENT_STREAM_TIMEOUT_SECONDS, TimeUnit.SECONDS))) {
            if (iterator.hasNext()) {
                Block block = iterator.next();
                if (block.hasHeader() && block.getHeader().getNumber() == blockNumber) {
                    return Optional.of(block);
                }
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            if (isDeadlineExceeded(e)) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private List<Map<String, Object>> extractTransactions(Block block) {
        List<Map<String, Object>> transactions = new ArrayList<>();
        if (!block.hasData()) {
            return transactions;
        }

        String blockTimestamp = extractBlockTimestamp(block);
        int envelopeIndex = 0;
        for (ByteString envelopeBytes : block.getData().getDataList()) {
            try {
                Envelope envelope = Envelope.parseFrom(envelopeBytes);
                Payload payload = Payload.parseFrom(envelope.getPayload());
                if (!payload.hasHeader()) {
                    envelopeIndex++;
                    continue;
                }

                ChannelHeader channelHeader = ChannelHeader.parseFrom(payload.getHeader().getChannelHeader());
                if (channelHeader.getTxId().isBlank()) {
                    envelopeIndex++;
                    continue;
                }

                Map<String, Object> tx = new LinkedHashMap<>();
                tx.put("txHash", channelHeader.getTxId());
                tx.put("txId", channelHeader.getTxId());

                // 交易校验码：取自区块元数据 TRANSACTIONS_FILTER，与 envelopes 下标一一对应。
                // 改造前这里写死 "VALID"——链上明明记录了 INVALID，界面却一律显示验证通过。
                int validationCode = validationCodeAt(block, envelopeIndex);
                tx.put("validationCode", validationCode);
                tx.put("status", validationCode == 0 ? "VALID" : "INVALID");

                tx.put("blockNumber", block.getHeader().getNumber());
                tx.put("timestamp", channelHeader.hasTimestamp() ? toIsoTimestamp(channelHeader.getTimestamp()) : blockTimestamp);
                if (channelHeader.hasTimestamp()) {
                    tx.put("timestampNanos", channelHeader.getTimestamp().getNanos());
                }
                tx.put("channelId", channelHeader.getChannelId());
                tx.put("type", channelHeader.getType());

                // 以下三项此前完全没有读取：发起组织、背书组织、被调用的链码函数。
                // 它们是「这笔交易是谁发起的、谁背书的、干了什么」的答案，就在区块里。
                extractSignatureIdentity(payload).ifPresent(msp -> tx.put("senderMsp", msp));
                List<String> endorsers = extractEndorserMspList(payload);
                if (!endorsers.isEmpty()) {
                    tx.put("endorsers", endorsers);
                }
                extractChaincodeInvocation(payload).ifPresent(invocation -> {
                    tx.put("function", invocation.function);
                    tx.put("args", invocation.args);
                    if (invocation.chaincodeName != null) {
                        tx.put("chaincodeName", invocation.chaincodeName);
                    }
                });

                transactions.add(tx);
            } catch (Exception e) {
                log.debug("[FABRIC] Skipping unparsable transaction envelope in block {}: {}",
                        block.hasHeader() ? block.getHeader().getNumber() : -1, e.getMessage());
            }
            envelopeIndex++;
        }

        return transactions;
    }

    /**
     * 读取指定信封的校验码。
     *
     * <p>Fabric 把每个交易的校验结果按 order 记录在区块元数据 {@code TRANSACTIONS_FILTER}
     * 里（0 = VALID，非 0 为各类无效码）。元数据缺失时按 0 处理——历史区块与测试构造
     * 的区块可能没有该字段，此时「未知」与「有效」在业务上等价。</p>
     */
    private int validationCodeAt(Block block, int index) {
        if (!block.hasMetadata()) {
            return 0;
        }
        var metadataList = block.getMetadata().getMetadataList();
        int filterIndex = BlockMetadataIndex.TRANSACTIONS_FILTER_VALUE;
        if (filterIndex >= metadataList.size()) {
            return 0;
        }
        ByteString filter = metadataList.get(filterIndex);
        if (index < 0 || index >= filter.size()) {
            return 0;
        }
        return filter.byteAt(index);
    }

    /** 从签名头解析交易发起者所属组织 MSP。 */
    private Optional<String> extractSignatureIdentity(Payload payload) {
        try {
            if (payload.getHeader().getSignatureHeader().isEmpty()) {
                return Optional.empty();
            }
            SignatureHeader signatureHeader = SignatureHeader.parseFrom(
                    payload.getHeader().getSignatureHeader());
            if (signatureHeader.getCreator().isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(SerializedIdentity.parseFrom(signatureHeader.getCreator()).getMspid());
        } catch (Exception e) {
            log.debug("[FABRIC] Could not parse signature identity: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** 从链码动作载荷解析背书节点所属组织 MSP 列表（去重保序）。 */
    private List<String> extractEndorserMspList(Payload payload) {
        List<String> mspIds = new ArrayList<>();
        try {
            ChaincodeEndorsedAction action = extractEndorsedAction(payload);
            if (action == null) {
                return mspIds;
            }
            for (Endorsement endorsement : action.getEndorsementsList()) {
                String mspId = SerializedIdentity.parseFrom(endorsement.getEndorser()).getMspid();
                if (mspId != null && !mspId.isBlank() && !mspIds.contains(mspId)) {
                    mspIds.add(mspId);
                }
            }
        } catch (Exception e) {
            log.debug("[FABRIC] Could not parse endorsers: {}", e.getMessage());
        }
        return mspIds;
    }

    /** 从链码调用规格解析被调用的函数名、入参与链码名。 */
    private Optional<ChaincodeInvocation> extractChaincodeInvocation(Payload payload) {
        try {
            ChaincodeActionPayload actionPayload = extractChaincodeActionPayload(payload);
            if (actionPayload == null) {
                return Optional.empty();
            }
            // ChaincodeProposalPayload.input 才是 ChaincodeInvocationSpec 的序列化；
            // 直接对整个 proposal payload 反序列化会把 input 与 transientMap 一起误读，
            // 解析出「有 chaincodeSpec 但没有入参」的空壳。
            ChaincodeProposalPayload proposalPayload = ChaincodeProposalPayload.parseFrom(
                    actionPayload.getChaincodeProposalPayload());
            ChaincodeInvocationSpec spec = ChaincodeInvocationSpec.parseFrom(proposalPayload.getInput());
            ChaincodeSpec chaincodeSpec = spec.getChaincodeSpec();
            List<String> argList = chaincodeSpec.getInput().getArgsList().stream()
                    .map(ByteString::toStringUtf8)
                    .toList();
            if (argList.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new ChaincodeInvocation(
                    argList.get(0),
                    argList,
                    chaincodeSpec.getChaincodeId().getName()));
        } catch (Exception e) {
            log.debug("[FABRIC] Could not parse chaincode invocation: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private ChaincodeEndorsedAction extractEndorsedAction(Payload payload) {
        ChaincodeActionPayload actionPayload = extractChaincodeActionPayload(payload);
        return actionPayload != null ? actionPayload.getAction() : null;
    }

    /**
     * 解析交易动作载荷。
     *
     * <p>区块信封的 payload.data 是可选的：配置交易、空交易没有这一段。
     * 解析失败一律视为「无可读的链码动作」，不影响交易本身进入列表——
     * 只是少显示函数名，而不是丢一笔交易。</p>
     */
    private ChaincodeActionPayload extractChaincodeActionPayload(Payload payload) {
        if (payload.getData().isEmpty()) {
            return null;
        }
        try {
            TransactionAction transactionAction = TransactionAction.parseFrom(payload.getData());
            if (transactionAction.getPayload().isEmpty()) {
                return null;
            }
            return ChaincodeActionPayload.parseFrom(transactionAction.getPayload());
        } catch (Exception e) {
            log.debug("[FABRIC] Could not parse chaincode action payload: {}", e.getMessage());
            return null;
        }
    }

    /** 链码调用要素的轻量载体（避免为三个字段引入 DTO 类）。 */
    private record ChaincodeInvocation(String function, List<String> args, String chaincodeName) {
    }

    private Map<String, Object> toBlockRecord(Block block) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("blockNumber", block.hasHeader() ? block.getHeader().getNumber() : -1L);
        record.put("blockHash", block.hasHeader() ? toHex(block.getHeader().getDataHash()) : "");
        record.put("previousHash", block.hasHeader() ? toHex(block.getHeader().getPreviousHash()) : "");
        record.put("txCount", block.hasData() ? block.getData().getDataCount() : 0);
        record.put("timestamp", extractBlockTimestamp(block));
        record.put("blockType", block.hasHeader() && block.getHeader().getNumber() == 0 ? "GENESIS" : "REGULAR");
        record.put("channel", props.getChannelName());
        return record;
    }

    private String extractBlockTimestamp(Block block) {
        if (!block.hasData() || block.getData().getDataCount() == 0) {
            return null;
        }

        for (ByteString envelopeBytes : block.getData().getDataList()) {
            try {
                Envelope envelope = Envelope.parseFrom(envelopeBytes);
                Payload payload = Payload.parseFrom(envelope.getPayload());
                if (!payload.hasHeader()) {
                    continue;
                }
                ChannelHeader channelHeader = ChannelHeader.parseFrom(payload.getHeader().getChannelHeader());
                if (channelHeader.hasTimestamp()) {
                    return toIsoTimestamp(channelHeader.getTimestamp());
                }
            } catch (Exception e) {
                log.debug("[FABRIC] Failed to extract block timestamp: {}", e.getMessage());
            }
        }

        return null;
    }

    private String toIsoTimestamp(com.google.protobuf.Timestamp timestamp) {
        return Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos())
                .atZone(ZoneId.systemDefault())
                .toOffsetDateTime()
                .toString();
    }

    private String toHex(ByteString bytes) {
        if (bytes == null || bytes.isEmpty()) {
            return "";
        }

        StringBuilder builder = new StringBuilder("0x");
        for (byte value : bytes.toByteArray()) {
            builder.append(String.format("%02x", value));
        }
        return builder.toString();
    }

    private long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }

    private <T> Page<T> toPage(List<T> items, Integer page, Integer size) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.max(size, 1);
        int fromIndex = Math.min((safePage - 1) * safeSize, items.size());
        int toIndex = Math.min(fromIndex + safeSize, items.size());
        return new PageImpl<>(
                items.subList(fromIndex, toIndex),
                PageRequest.of(safePage - 1, safeSize),
                items.size()
        );
    }

    private String toJson(Map<String, Object> data) {
        try {
            return objectMapper.writeValueAsString(data);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize Fabric query result", e);
        }
    }

    private boolean isDeadlineExceeded(Throwable error) {
        return Status.fromThrowable(error).getCode() == Status.Code.DEADLINE_EXCEEDED;
    }

    private String extractTxHashFromResponse(String response) {
        try {
            JsonNode node = objectMapper.readTree(response);
            if (node.has("txHash")) {
                return node.get("txHash").asText();
            }
        } catch (Exception e) {
            log.debug("Could not parse txHash from response, returning raw response");
        }
        return response;
    }
}
