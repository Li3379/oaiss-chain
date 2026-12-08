package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.ByteString;
import com.oaiss.chain.config.FabricProperties;
import com.oaiss.chain.dto.CarbonReportSnapshot;
import com.oaiss.chain.dto.ChainReportVersionDto;
import com.oaiss.chain.exception.BlockchainException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Status;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hyperledger.fabric.client.CloseableIterator;
import org.hyperledger.fabric.client.CommitException;
import org.hyperledger.fabric.client.Contract;
import org.hyperledger.fabric.client.EndorseException;
import org.hyperledger.fabric.client.GatewayException;
import org.hyperledger.fabric.client.Network;
import org.hyperledger.fabric.protos.common.Block;
import org.hyperledger.fabric.protos.common.BlockMetadataIndex;
import org.hyperledger.fabric.protos.common.BlockchainInfo;
import org.hyperledger.fabric.protos.common.ChannelHeader;
import org.hyperledger.fabric.protos.common.Envelope;
import org.hyperledger.fabric.protos.common.HeaderType;
import org.hyperledger.fabric.protos.common.Payload;
import org.hyperledger.fabric.protos.common.SignatureHeader;
import org.hyperledger.fabric.protos.gateway.ErrorDetail;
import org.hyperledger.fabric.protos.ledger.rwset.NsReadWriteSet;
import org.hyperledger.fabric.protos.ledger.rwset.TxReadWriteSet;
import org.hyperledger.fabric.protos.ledger.rwset.kvrwset.KVRead;
import org.hyperledger.fabric.protos.ledger.rwset.kvrwset.KVRWSet;
import org.hyperledger.fabric.protos.ledger.rwset.kvrwset.KVWrite;
import org.hyperledger.fabric.protos.msp.SerializedIdentity;
import org.hyperledger.fabric.protos.peer.ChaincodeAction;
import org.hyperledger.fabric.protos.peer.ChaincodeActionPayload;
import org.hyperledger.fabric.protos.peer.ChaincodeEndorsedAction;
import org.hyperledger.fabric.protos.peer.ChaincodeInvocationSpec;
import org.hyperledger.fabric.protos.peer.ChaincodeProposalPayload;
import org.hyperledger.fabric.protos.peer.ChaincodeSpec;
import org.hyperledger.fabric.protos.peer.Endorsement;
import org.hyperledger.fabric.protos.peer.ProposalResponsePayload;
import org.hyperledger.fabric.protos.peer.Response;
import org.hyperledger.fabric.protos.peer.Transaction;
import org.hyperledger.fabric.protos.peer.TransactionAction;
import org.hyperledger.fabric.protos.peer.TxValidationCode;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import javax.security.auth.x500.X500Principal;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Slf4j
@Service
@Profile("fabric")
@RequiredArgsConstructor
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 管理的 Fabric Network/Contract 与 ObjectMapper 单例，Lombok 持有引用是框架约定。")
public class FabricBlockchainService implements BlockchainServicePort {

    // Historical block replay from block 0 over a single event stream needs
    // headroom: 2s caused the Fabric peer to RST_STREAM (CANCEL) mid-replay,
    // making /blockchain/blocks and /blockchain/transactions always return
    // empty. 60s covers full replay for realistic local networks; qscc is now
    // preferred when available, with event stream kept as fallback.
    private static final long EVENT_STREAM_TIMEOUT_SECONDS = 60L;
    private static final String QSCC_CHAINCODE = "qscc";
    private static final Pattern HEX64_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final int REPORT_V2_ARG_MAX_LEN = 512;
    private static final int RWSET_DATA_PREVIEW_MAX_LEN = 256;
    private static final int RWSET_JSON_PREVIEW_MAX_LEN = 1024;
    private static final String REDACTED_PREFIX = "[REDACTED:";
    private static final String BINARY_PREFIX = "<binary:";

    private final Contract carbonContract;
    private final Network fabricNetwork;
    private final FabricProperties props;
    private final ObjectMapper objectMapper;

    /** 已定型区块解析缓存（blockNumber &lt; height - 1），仅对 qscc 路径生效。 */
    private final Object blockCacheLock = new Object();
    private long cachedHeight = -1L;
    private long cacheEpoch = 0L;
    private ByteString cachedCurrentBlockHash = ByteString.EMPTY;
    private ByteString cachedGenesisFingerprint = null;
    private final Map<Long, CachedBlock> finalizedBlockCache = new HashMap<>();

    @Override
    public String invokeChaincode(String channelName, String chaincodeName, String functionName, String... args) {
        try {
            log.info("[FABRIC] Invoking chaincode: channel={}, chaincode={}, function={}",
                    channelName, chaincodeName, functionName);
            byte[] result = carbonContract.submitTransaction(functionName, args);
            return new String(result, StandardCharsets.UTF_8);
        } catch (EndorseException e) {
            throw withCause(BlockchainException.chaincodeInvokeFailed(chaincodeName, e.getMessage()), e);
        } catch (CommitException e) {
            throw withCause(BlockchainException.txCommitFailed("invoke", e.getMessage()), e);
        } catch (Exception e) {
            throw withCause(BlockchainException.chaincodeInvokeFailed(chaincodeName, e.getMessage()), e);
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
            throw withCause(BlockchainException.chaincodeInvokeFailed(chaincodeName, e.getMessage()), e);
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
            throw withCause(BlockchainException.smartContractError("CreateCarbonReport", e.getMessage()), e);
        } catch (Exception e) {
            throw withCause(BlockchainException.txCommitFailed(String.valueOf(reportId), e.getMessage()), e);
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
            String reportNo = nullSafe(snapshot.getReportNo()).trim();
            String ledgerKey = reportNo.isEmpty()
                    ? String.valueOf(snapshot.getReportId())
                    : reportNo;
            if (reportNo.isEmpty() && log.isWarnEnabled()) {
                log.warn("[FABRIC] report snapshot 缺少 reportNo，退回自增主键做链上键：reportId={}",
                        snapshot.getReportId());
            }

            if (log.isInfoEnabled()) {
                log.info("[FABRIC] Committing report snapshot v2: reportId={}, ledgerKey={}, enterpriseId={}",
                        snapshot.getReportId(), ledgerKey, snapshot.getEnterpriseId());
            }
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
            if (log.isInfoEnabled()) {
                log.info("[FABRIC] Snapshot committed: reportId={}, response={}", snapshot.getReportId(), response);
            }
            return extractTxHashFromResponse(response);
        } catch (EndorseException e) {
            throw withCause(BlockchainException.smartContractError("CreateCarbonReportV2", e.getMessage()), e);
        } catch (Exception e) {
            throw withCause(BlockchainException.connectionFailed("提交快照到链上失败: " + e.getMessage()), e);
        }
    }

    /** 链码参数不允许 null；空串会被链码原样存下，语义上等同「未提供」。 */
    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    private static BlockchainException withCause(BlockchainException ex, Throwable cause) {
        ex.initCause(cause);
        return ex;
    }

    @Override
    public String commitTradeToChain(Long tradeId, String tradeData) {
        try {
            String ledgerKey = extractTradeNo(tradeData);
            if (ledgerKey == null) {
                ledgerKey = String.valueOf(tradeId);
                if (log.isWarnEnabled()) {
                    log.warn("[FABRIC] trade payload 缺少 tradeNo，退回自增主键做链上键：tradeId={}", tradeId);
                }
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
            throw withCause(BlockchainException.smartContractError("CreateTradeRecord", e.getMessage()), e);
        } catch (Exception e) {
            throw withCause(BlockchainException.txCommitFailed(String.valueOf(tradeId), e.getMessage()), e);
        }
    }

    /**
     * 从交易 payload 里取业务唯一号 {@code tradeNo}。
     *
     * <p>返回 null 表示取不到（payload 非 JSON、缺该键、或值为空）——
     * 调用方退回自增主键，不因解析失败阻断上链。</p>
     */
    private String extractTradeNo(String tradeData) {
        if (tradeData == null || tradeData.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(tradeData).path("tradeNo");
            if (!node.isTextual()) {
                return null;
            }
            String value = node.asText().trim();
            return value.isEmpty() ? null : value;
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("[FABRIC] trade payload 解析失败，退回自增主键做链上键: {}", e.getMessage());
            }
            return null;
        }
    }

    @Override
    public String queryBlock(Long blockNumber) {
        if (blockNumber == null || blockNumber < 0) {
            throw new IllegalArgumentException("区块号不能为负数: " + blockNumber);
        }
        try {
            log.info("[FABRIC] Querying block: {}", blockNumber);
            Contract qscc = qsccContract();
            Block block;
            if (qscc != null) {
                block = fetchBlockByNumberViaQscc(qscc, blockNumber);
            } else {
                block = readSingleBlock(blockNumber)
                        .orElseThrow(() -> BlockchainException.blockQueryFailed(
                                blockNumber, "Block not found in event stream"));
            }
            return objectMapper.writeValueAsString(toBlockDetailRecord(block));
        } catch (BlockchainException e) {
            throw e;
        } catch (Exception e) {
            throw withCause(BlockchainException.blockQueryFailed(blockNumber, e.getMessage()), e);
        }
    }

    @Override
    public String queryReportSnapshot(ReportLedgerRef ref) {
        List<JsonNode> merged = reportVersions(ref);
        return merged.isEmpty() ? null : merged.get(merged.size() - 1).toString();
    }

    @Override
    public List<ChainReportVersionDto> queryReportHistory(ReportLedgerRef ref) {
        List<JsonNode> merged = reportVersions(ref);
        List<ChainReportVersionDto> ledgerOrder = new ArrayList<>(merged.size());
        for (JsonNode node : merged) {
            ledgerOrder.add(toChainReportVersion(node));
        }
        return ledgerOrder;
    }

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

    private List<JsonNode> reportVersions(ReportLedgerRef ref) {
        List<List<JsonNode>> groups = new ArrayList<>(2);
        List<String> keys = candidateKeys(ref);
        for (String key : keys) {
            List<JsonNode> newestFirst = readReportHistory(key);
            List<JsonNode> attributable = new ArrayList<>(newestFirst.size());
            for (int i = newestFirst.size() - 1; i >= 0; i--) {
                JsonNode node = newestFirst.get(i);
                String foundReportNo = textOrNull(node, "reportNo");
                if (ref.reportNo() != null && ref.reportNo().equals(foundReportNo)) {
                    attributable.add(node);
                } else if (log.isWarnEnabled()) {
                    log.warn("[FABRIC] 跳过无法归属的链上报告版本：key={}, expectedReportNo={}, foundReportNo={}",
                            key, ref.reportNo(), foundReportNo);
                }
            }
            groups.add(attributable);
        }
        return mergeLedgerOrder(groups);
    }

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

    private Instant createdAtInstant(JsonNode node) {
        String createdAt = textOrNull(node, "createdAt");
        if (createdAt == null) {
            return Instant.MIN;
        }
        try {
            return Instant.parse(createdAt);
        } catch (Exception e) {
            try {
                return java.time.OffsetDateTime.parse(createdAt).toInstant();
            } catch (Exception ignored) {
                log.warn("[FABRIC] 链上 createdAt 无法解析，按最旧排序：createdAt={}", createdAt);
                return Instant.MIN;
            }
        }
    }

    private List<JsonNode> readReportHistory(String key) {
        String historyJson;
        try {
            log.info("[FABRIC] Querying report history: ledgerKey={}", key);
            byte[] result = carbonContract.evaluateTransaction("QueryReportHistory", key);
            historyJson = new String(result, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw withCause(BlockchainException.chaincodeInvokeFailed("QueryReportHistory", e.getMessage()), e);
        }

        List<JsonNode> versions = new ArrayList<>();
        if (historyJson == null || historyJson.isBlank()) {
            return versions;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(historyJson);
        } catch (Exception e) {
            throw withCause(BlockchainException.chaincodeInvokeFailed("QueryReportHistory",
                    "链上历史无法解析: " + e.getMessage()), e);
        }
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
            if (log.isInfoEnabled()) {
                log.info("[FABRIC] Verifying signature for data length: {}", data.length());
            }
            byte[] result = carbonContract.evaluateTransaction("VerifySignature", data, signature, publicKey);
            String response = new String(result, StandardCharsets.UTF_8);
            return Boolean.parseBoolean(response);
        } catch (Exception e) {
            if (log.isErrorEnabled()) {
                log.error("[FABRIC] Signature verification failed: {}", e.getMessage());
            }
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
        return listTransactions(page, size, null, null, null, null, null);
    }

    @Override
    public Page<Map<String, Object>> listTransactions(
            Integer page,
            Integer size,
            String txHash,
            Long blockNumber,
            String functionName,
            String status,
            String keyword) {
        int safePage = Math.max(page == null ? 1 : page, 1);
        int safeSize = Math.max(size == null ? 10 : size, 1);
        String normTxHash = trimToNull(txHash);
        String normFunction = trimToNull(functionName);
        String normStatus = trimToNull(status);
        String normKeyword = trimToNull(keyword);

        if (blockNumber != null && blockNumber < 0) {
            return new PageImpl<>(List.of(), PageRequest.of(safePage - 1, safeSize), 0);
        }

        try {
            log.info("[FABRIC] Listing transactions: page={}, size={}, txHash={}, blockNumber={}, function={}, status={}",
                    safePage, safeSize, normTxHash, blockNumber, normFunction, normStatus);
            Contract qscc = qsccContract();
            List<Map<String, Object>> candidateTxs = new ArrayList<>();
            if (qscc != null) {
                if (normTxHash != null && HEX64_PATTERN.matcher(normTxHash).matches()) {
                    Block block = fetchBlockByTxIdViaQscc(qscc, normTxHash);
                    if (block == null) {
                        return new PageImpl<>(List.of(), PageRequest.of(safePage - 1, safeSize), 0);
                    }
                    candidateTxs.addAll(extractTransactions(block));
                } else if (blockNumber != null) {
                    BlockchainInfo chainInfo = fetchChainInfo(qscc);
                    long height = chainInfo.getHeight();
                    if (blockNumber >= height) {
                        return new PageImpl<>(List.of(), PageRequest.of(safePage - 1, safeSize), 0);
                    }
                    long epoch = ensureCacheValidForChainInfo(qscc, chainInfo);
                    CachedBlock cachedBlock = loadCachedBlock(qscc, blockNumber, height, epoch);
                    for (Map<String, Object> tx : cachedBlock.transactions()) {
                        candidateTxs.add(new LinkedHashMap<>(tx));
                    }
                } else {
                    BlockchainInfo chainInfo = fetchChainInfo(qscc);
                    long height = chainInfo.getHeight();
                    if (height <= 0) {
                        clearCache();
                        return new PageImpl<>(List.of(), PageRequest.of(safePage - 1, safeSize), 0);
                    }
                    long epoch = ensureCacheValidForChainInfo(qscc, chainInfo);
                    for (long b = height - 1; b >= 0; b--) {
                        CachedBlock cachedBlock = loadCachedBlock(qscc, b, height, epoch);
                        for (Map<String, Object> tx : cachedBlock.transactions()) {
                            candidateTxs.add(new LinkedHashMap<>(tx));
                        }
                    }
                }
            } else {
                for (Block block : collectBlocksByProbe()) {
                    if (blockNumber != null
                            && (!block.hasHeader() || block.getHeader().getNumber() != blockNumber)) {
                        continue;
                    }
                    candidateTxs.addAll(extractTransactions(block));
                }
            }

            List<Map<String, Object>> filtered = candidateTxs.stream()
                    .filter(tx -> matchesFilters(tx, normTxHash, blockNumber, normFunction, normStatus, normKeyword))
                    .sorted(Comparator
                            .comparing((Map<String, Object> tx) -> asLong(tx.get("blockNumber"))).reversed()
                            .thenComparing(tx -> String.valueOf(tx.getOrDefault("timestamp", "")),
                                    Comparator.reverseOrder()))
                    .toList();
            return toPage(filtered, safePage, safeSize);
        } catch (BlockchainException e) {
            throw e;
        } catch (Exception e) {
            throw withCause(BlockchainException.connectionFailed("查询链上交易列表失败: " + e.getMessage()), e);
        }
    }

    @Override
    public Map<String, Object> queryTransactionByHash(String txHash) {
        String normalizedHash = trimToNull(txHash);
        if (normalizedHash == null) {
            return null;
        }
        try {
            Contract qscc = qsccContract();
            if (qscc != null) {
                Block block = fetchBlockByTxIdViaQscc(qscc, normalizedHash);
                if (block == null) {
                    return null;
                }
                for (Map<String, Object> tx : extractTransactions(block)) {
                    if (normalizedHash.equalsIgnoreCase(stringOrNull(tx.get("txHash")))) {
                        return tx;
                    }
                }
                return null;
            }
            for (Block block : collectBlocksByProbe()) {
                for (Map<String, Object> tx : extractTransactions(block)) {
                    if (normalizedHash.equalsIgnoreCase(stringOrNull(tx.get("txHash")))) {
                        return tx;
                    }
                }
            }
            return null;
        } catch (BlockchainException e) {
            throw e;
        } catch (Exception e) {
            throw withCause(BlockchainException.connectionFailed("查询链上交易失败: " + e.getMessage()), e);
        }
    }

    @Override
    public Map<String, Object> getChainLedgerCounts() {
        try {
            Contract qscc = qsccContract();
            long blocksTotal;
            List<Map<String, Object>> allTxs = new ArrayList<>();
            if (qscc != null) {
                BlockchainInfo chainInfo = fetchChainInfo(qscc);
                blocksTotal = chainInfo.getHeight();
                if (blocksTotal > 0) {
                    long epoch = ensureCacheValidForChainInfo(qscc, chainInfo);
                    for (long b = 0L; b < blocksTotal; b++) {
                        CachedBlock cachedBlock = loadCachedBlock(qscc, b, blocksTotal, epoch);
                        allTxs.addAll(cachedBlock.transactions());
                    }
                } else {
                    clearCache();
                }
            } else {
                List<Block> blocks = collectBlocksByProbe();
                blocksTotal = blocks.size();
                for (Block block : blocks) {
                    allTxs.addAll(extractTransactions(block));
                }
            }

            long txsTotal = 0L;
            long txsValid = 0L;
            long txsInvalid = 0L;
            long reportTxsValid = 0L;
            long tradeTxsValid = 0L;
            Map<String, Long> functionCounts = new LinkedHashMap<>();

            for (Map<String, Object> tx : allTxs) {
                txsTotal++;
                boolean isValid = "VALID".equals(tx.get("status"));
                if (isValid) {
                    txsValid++;
                } else {
                    txsInvalid++;
                }

                String fn = stringOrNull(tx.get("function"));
                String chaincodeName = stringOrNull(tx.get("chaincodeName"));
                String typeName = stringOrNull(tx.get("typeName"));
                String bucketKey;
                if ("_lifecycle".equals(chaincodeName)) {
                    bucketKey = "_lifecycle";
                } else if (fn != null && !fn.isBlank()) {
                    bucketKey = fn;
                } else if (typeName != null && !typeName.isBlank()) {
                    bucketKey = typeName;
                } else {
                    bucketKey = "OTHER";
                }
                functionCounts.merge(bucketKey, 1L, Long::sum);

                if (isValid) {
                    if ("CreateCarbonReportV2".equals(fn) || "CreateCarbonReport".equals(fn)) {
                        reportTxsValid++;
                    } else if ("CreateTradeRecord".equals(fn)) {
                        tradeTxsValid++;
                    }
                }
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("isMockMode", false);
            result.put("channel", props.getChannelName());
            result.put("chainBlocksTotal", blocksTotal);
            result.put("chainTxsTotal", txsTotal);
            result.put("chainTxsValid", txsValid);
            result.put("chainTxsInvalid", txsInvalid);
            result.put("chainReportTxsValid", reportTxsValid);
            result.put("chainTradeTxsValid", tradeTxsValid);
            result.put("chainFunctionCounts", functionCounts);
            return result;
        } catch (BlockchainException e) {
            throw e;
        } catch (Exception e) {
            throw withCause(BlockchainException.connectionFailed("统计链上账本计数失败: " + e.getMessage()), e);
        }
    }

    @Override
    public Page<Map<String, Object>> listLatestBlocks(Integer page, Integer size) {
        int safePage = Math.max(page == null ? 1 : page, 1);
        int safeSize = Math.max(size == null ? 10 : size, 1);
        try {
            log.info("[FABRIC] Listing latest blocks: page={}, size={}", safePage, safeSize);
            Contract qscc = qsccContract();
            if (qscc != null) {
                BlockchainInfo chainInfo = fetchChainInfo(qscc);
                long height = chainInfo.getHeight();
                if (height <= 0) {
                    clearCache();
                    return new PageImpl<>(List.of(), PageRequest.of(safePage - 1, safeSize), 0);
                }
                long epoch = ensureCacheValidForChainInfo(qscc, chainInfo);
                long startOffset = (long) (safePage - 1) * safeSize;
                if (startOffset >= height) {
                    return new PageImpl<>(List.of(), PageRequest.of(safePage - 1, safeSize), height);
                }
                long topBlock = height - 1 - startOffset;
                long bottomBlock = Math.max(0L, topBlock - safeSize + 1);
                List<Map<String, Object>> blocks = new ArrayList<>();
                for (long b = topBlock; b >= bottomBlock; b--) {
                    CachedBlock cachedBlock = loadCachedBlock(qscc, b, height, epoch);
                    blocks.add(new LinkedHashMap<>(cachedBlock.blockRecord()));
                }
                return new PageImpl<>(blocks, PageRequest.of(safePage - 1, safeSize), height);
            }

            List<Map<String, Object>> blocks = collectBlocksByProbe().stream()
                    .map(this::toBlockRecord)
                    .sorted(Comparator.comparing((Map<String, Object> block) -> asLong(block.get("blockNumber"))).reversed())
                    .toList();
            return toPage(blocks, safePage, safeSize);
        } catch (BlockchainException e) {
            throw e;
        } catch (Exception e) {
            throw withCause(BlockchainException.connectionFailed("获取最新区块列表失败: " + e.getMessage()), e);
        }
    }

    private Contract qsccContract() {
        return fabricNetwork != null ? fabricNetwork.getContract(QSCC_CHAINCODE) : null;
    }

    private BlockchainInfo fetchChainInfo(Contract qscc) {
        try {
            byte[] infoBytes = qscc.evaluateTransaction("GetChainInfo", props.getChannelName());
            if (infoBytes == null) {
                throw BlockchainException.connectionFailed("GetChainInfo 返回空载荷");
            }
            return BlockchainInfo.parseFrom(infoBytes);
        } catch (BlockchainException e) {
            throw e;
        } catch (Exception e) {
            throw withCause(BlockchainException.connectionFailed("获取通道信息失败: " + e.getMessage()), e);
        }
    }

    private Block fetchBlockByNumberViaQscc(Contract qscc, long blockNumber) {
        try {
            byte[] blockBytes = qscc.evaluateTransaction(
                    "GetBlockByNumber", props.getChannelName(), String.valueOf(blockNumber));
            if (blockBytes == null || blockBytes.length == 0) {
                throw BlockchainException.blockQueryFailed(blockNumber, "区块数据为空");
            }
            return Block.parseFrom(blockBytes);
        } catch (GatewayException e) {
            if (isBlockNotFound(e)) {
                throw withCause(BlockchainException.blockQueryFailed(blockNumber, "区块不存在: " + e.getMessage()), e);
            }
            throw withCause(BlockchainException.connectionFailed("读取区块 #" + blockNumber + " 失败: " + e.getMessage()), e);
        } catch (BlockchainException e) {
            throw e;
        } catch (Exception e) {
            throw withCause(BlockchainException.blockQueryFailed(blockNumber, "解析区块 #" + blockNumber + " 失败: " + e.getMessage()), e);
        }
    }

    private Block fetchBlockByTxIdViaQscc(Contract qscc, String txHash) {
        byte[] blockBytes;
        try {
            blockBytes = qscc.evaluateTransaction("GetBlockByTxID", props.getChannelName(), txHash);
        } catch (GatewayException e) {
            if (isTxNotFound(e)) {
                return null;
            }
            throw withCause(BlockchainException.connectionFailed("查询链上交易失败: " + e.getMessage()), e);
        } catch (Exception e) {
            throw withCause(BlockchainException.connectionFailed("查询链上交易失败: " + e.getMessage()), e);
        }
        if (blockBytes == null || blockBytes.length == 0) {
            return null;
        }
        try {
            return Block.parseFrom(blockBytes);
        } catch (Exception e) {
            throw withCause(BlockchainException.chaincodeInvokeFailed(QSCC_CHAINCODE,
                    "无法解析 GetBlockByTxID 返回区块: " + e.getMessage()), e);
        }
    }

    private boolean isTxNotFound(GatewayException e) {
        Status status = e.getStatus();
        if (status != null && status.getCode() == Status.Code.NOT_FOUND) {
            return true;
        }
        String combined = extractGatewayErrorText(e);
        return combined.contains("entry not found in index")
                || combined.contains("no such transaction")
                || combined.contains("not found");
    }

    private boolean isBlockNotFound(GatewayException e) {
        Status status = e.getStatus();
        if (status != null && status.getCode() == Status.Code.NOT_FOUND) {
            return true;
        }
        String combined = extractGatewayErrorText(e);
        return combined.contains("not found")
                || combined.contains("out of range")
                || combined.contains("does not exist");
    }

    private String extractGatewayErrorText(GatewayException e) {
        StringBuilder sb = new StringBuilder();
        if (e.getMessage() != null) {
            sb.append(e.getMessage()).append(' ');
        }
        if (e.getCause() != null && e.getCause().getMessage() != null) {
            sb.append(e.getCause().getMessage()).append(' ');
        }
        if (e.getDetails() != null) {
            for (ErrorDetail detail : e.getDetails()) {
                if (detail != null && detail.getMessage() != null) {
                    sb.append(detail.getMessage()).append(' ');
                }
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private void clearCache() {
        synchronized (blockCacheLock) {
            clearCacheLocked();
        }
    }

    private void clearCacheLocked() {
        finalizedBlockCache.clear();
        cachedHeight = -1L;
        cachedCurrentBlockHash = ByteString.EMPTY;
        cachedGenesisFingerprint = null;
        cacheEpoch++;
    }

    private long ensureCacheValidForChainInfo(Contract qscc, BlockchainInfo chainInfo) {
        long height = chainInfo.getHeight();
        ByteString currentHash = chainInfo.getCurrentBlockHash();
        ByteString prevHash = chainInfo.getPreviousBlockHash();

        boolean needGenesisCheck = false;
        ByteString expectedGenesis;
        synchronized (blockCacheLock) {
            if (finalizedBlockCache.isEmpty() && cachedHeight < 0) {
                cachedHeight = height;
                cachedCurrentBlockHash = currentHash;
                return cacheEpoch;
            }
            if (height < cachedHeight) {
                clearCacheLocked();
                cachedHeight = height;
                cachedCurrentBlockHash = currentHash;
                return cacheEpoch;
            }
            if (height == cachedHeight) {
                if (!currentHash.isEmpty() && currentHash.equals(cachedCurrentBlockHash)) {
                    return cacheEpoch;
                }
                clearCacheLocked();
                cachedHeight = height;
                cachedCurrentBlockHash = currentHash;
                return cacheEpoch;
            }
            if (height == cachedHeight + 1
                    && !prevHash.isEmpty()
                    && !cachedCurrentBlockHash.isEmpty()
                    && prevHash.equals(cachedCurrentBlockHash)) {
                cachedHeight = height;
                cachedCurrentBlockHash = currentHash;
                return cacheEpoch;
            }
            expectedGenesis = cachedGenesisFingerprint;
            if (expectedGenesis == null) {
                clearCacheLocked();
                cachedHeight = height;
                cachedCurrentBlockHash = currentHash;
                return cacheEpoch;
            }
            needGenesisCheck = true;
        }

        if (needGenesisCheck) {
            Block genesisBlock = fetchBlockByNumberViaQscc(qscc, 0L);
            ByteString actualGenesis = genesisFingerprint(genesisBlock);
            synchronized (blockCacheLock) {
                if (actualGenesis == null || !actualGenesis.equals(expectedGenesis)) {
                    clearCacheLocked();
                } else if (height > 1) {
                    finalizedBlockCache.putIfAbsent(0L, toCachedBlock(genesisBlock));
                }
                cachedHeight = height;
                cachedCurrentBlockHash = currentHash;
                cachedGenesisFingerprint = actualGenesis;
                return cacheEpoch;
            }
        }

        synchronized (blockCacheLock) {
            return cacheEpoch;
        }
    }

    private CachedBlock loadCachedBlock(Contract qscc, long blockNumber, long height, long epoch) {
        synchronized (blockCacheLock) {
            if (cacheEpoch == epoch && blockNumber < height - 1) {
                CachedBlock hit = finalizedBlockCache.get(blockNumber);
                if (hit != null) {
                    return hit;
                }
            }
        }

        Block block = fetchBlockByNumberViaQscc(qscc, blockNumber);
        CachedBlock built = toCachedBlock(block);

        synchronized (blockCacheLock) {
            if (cacheEpoch == epoch && blockNumber < height - 1) {
                if (blockNumber == 0L && cachedGenesisFingerprint == null) {
                    cachedGenesisFingerprint = genesisFingerprint(block);
                }
                finalizedBlockCache.putIfAbsent(blockNumber, built);
            }
        }
        return built;
    }

    private CachedBlock toCachedBlock(Block block) {
        return new CachedBlock(toBlockRecord(block), extractTransactions(block));
    }

    private static ByteString genesisFingerprint(Block block) {
        if (block == null || !block.hasHeader()) {
            return null;
        }
        return block.getHeader().toByteString();
    }

    /**
     * Read all blocks one-by-one from block 0 with a fresh short-lived event
     * stream per block. Kept as fallback when {@code qscc} is unavailable (e.g., unit tests).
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
     * Probe one block with a short deadline. Only {@code DEADLINE_EXCEEDED} indicates
     * reaching the end of the chain; non-timeout errors propagate.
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
            if (isDeadlineExceeded(e)) {
                return Optional.empty();
            }
            throw e;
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
        long blockNumber = block.hasHeader() ? block.getHeader().getNumber() : -1L;
        String blockHash = block.hasHeader() ? toHex(block.getHeader().getDataHash()) : "";
        String previousHash = block.hasHeader() ? toHex(block.getHeader().getPreviousHash()) : "";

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

                int validationCode = validationCodeAt(block, envelopeIndex);
                TxValidationCode vcEnum = TxValidationCode.forNumber(validationCode);
                tx.put("validationCode", validationCode);
                tx.put("validationCodeName", vcEnum != null ? vcEnum.name() : "UNKNOWN_" + validationCode);
                tx.put("status", validationCode == 0 ? "VALID" : "INVALID");

                tx.put("blockNumber", blockNumber);
                tx.put("blockHash", blockHash);
                tx.put("previousHash", previousHash);
                tx.put("timestamp", channelHeader.hasTimestamp()
                        ? toIsoTimestamp(channelHeader.getTimestamp())
                        : blockTimestamp);
                if (channelHeader.hasTimestamp()) {
                    tx.put("timestampNanos", channelHeader.getTimestamp().getNanos());
                }
                tx.put("channelId", channelHeader.getChannelId());

                int headerType = channelHeader.getType();
                HeaderType htEnum = HeaderType.forNumber(headerType);
                tx.put("type", headerType);
                tx.put("typeName", htEnum != null ? htEnum.name() : "UNKNOWN_" + headerType);

                extractSignatureIdentity(payload).ifPresent(sender -> {
                    if (sender.mspId() != null && !sender.mspId().isBlank()) {
                        tx.put("senderMsp", sender.mspId());
                    }
                    if (sender.certSubjectCn() != null && !sender.certSubjectCn().isBlank()) {
                        tx.put("senderCertSubjectCn", sender.certSubjectCn());
                    }
                    if (sender.certSha256() != null && !sender.certSha256().isBlank()) {
                        tx.put("senderCertSha256", sender.certSha256());
                    }
                });

                List<DecodedAction> actions = extractTransactionActions(payload, headerType);
                if (!actions.isEmpty()) {
                    applyDecodedActions(tx, actions);
                }

                transactions.add(tx);
            } catch (Exception e) {
                if (log.isDebugEnabled()) {
                    log.debug("[FABRIC] Skipping unparsable transaction envelope in block {}: {}",
                            block.hasHeader() ? block.getHeader().getNumber() : -1, e.getMessage());
                }
            }
            envelopeIndex++;
        }

        return transactions;
    }

    /**
     * 读取指定信封的校验码（无符号 0..255）。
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
        return filter.byteAt(index) & 0xFF;
    }

    private Optional<SenderIdentity> extractSignatureIdentity(Payload payload) {
        try {
            if (payload.getHeader().getSignatureHeader().isEmpty()) {
                return Optional.empty();
            }
            SignatureHeader signatureHeader = SignatureHeader.parseFrom(
                    payload.getHeader().getSignatureHeader());
            if (signatureHeader.getCreator().isEmpty()) {
                return Optional.empty();
            }
            SerializedIdentity sid = SerializedIdentity.parseFrom(signatureHeader.getCreator());
            String certCn = extractCertSubjectCn(sid.getIdBytes());
            String certSha256 = !sid.getIdBytes().isEmpty()
                    ? sha256Hex(sid.getIdBytes().toByteArray())
                    : null;
            return Optional.of(new SenderIdentity(sid.getMspid(), certCn, certSha256));
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("[FABRIC] Could not parse signature identity: {}", e.getMessage());
            }
            return Optional.empty();
        }
    }

    /**
     * 仅在 {@code HeaderType.ENDORSER_TRANSACTION_VALUE} (3) 且 {@code payload.data} 非空时，
     * 按 {@code Transaction -> actionsList -> ChaincodeActionPayload} 分层解码全部动作。
     * {@code CONFIG} (1) / {@code CONFIG_UPDATE} (2) 等配置信封跳过返回空列表。
     */
    private List<DecodedAction> extractTransactionActions(Payload payload, int headerType) {
        if (headerType != HeaderType.ENDORSER_TRANSACTION_VALUE || payload.getData().isEmpty()) {
            return List.of();
        }
        List<DecodedAction> decoded = new ArrayList<>();
        try {
            Transaction txProto = Transaction.parseFrom(payload.getData());
            for (TransactionAction ta : txProto.getActionsList()) {
                if (ta.getPayload().isEmpty()) {
                    continue;
                }
                try {
                    ChaincodeActionPayload actionPayload = ChaincodeActionPayload.parseFrom(ta.getPayload());
                    decoded.add(decodeChaincodeActionPayload(actionPayload));
                } catch (Exception e) {
                    log.debug("[FABRIC] Could not parse TransactionAction payload: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("[FABRIC] Could not parse peer Transaction payload: {}", e.getMessage());
        }
        return decoded;
    }

    private DecodedAction decodeChaincodeActionPayload(ChaincodeActionPayload actionPayload) {
        String function = null;
        List<String> sanitizedArgs = List.of();
        String chaincodeName = null;
        String chaincodeVersion = null;
        String businessType = null;
        String businessNo = null;
        String ledgerKey = null;

        if (!actionPayload.getChaincodeProposalPayload().isEmpty()) {
            try {
                ChaincodeProposalPayload proposalPayload = ChaincodeProposalPayload.parseFrom(
                        actionPayload.getChaincodeProposalPayload());
                if (!proposalPayload.getInput().isEmpty()) {
                    ChaincodeInvocationSpec spec = ChaincodeInvocationSpec.parseFrom(proposalPayload.getInput());
                    if (spec.hasChaincodeSpec()) {
                        ChaincodeSpec cs = spec.getChaincodeSpec();
                        if (cs.hasChaincodeId()) {
                            chaincodeName = emptyToNull(cs.getChaincodeId().getName());
                            chaincodeVersion = emptyToNull(cs.getChaincodeId().getVersion());
                        }
                        if (cs.hasInput() && !cs.getInput().getArgsList().isEmpty()) {
                            List<String> decodedArgs = new ArrayList<>(cs.getInput().getArgsCount());
                            for (ByteString bs : cs.getInput().getArgsList()) {
                                decodedArgs.add(decodeArgSafe(bs));
                            }
                            function = argAt(decodedArgs, 0);
                            sanitizedArgs = sanitizeArgs(function, decodedArgs);
                            BusinessKeyInfo bk = extractBusinessKey(function, decodedArgs);
                            businessType = bk.businessType();
                            businessNo = bk.businessNo();
                            ledgerKey = bk.ledgerKey();
                        }
                    }
                }
            } catch (Exception e) {
                if (log.isDebugEnabled()) {
                    log.debug("[FABRIC] Could not parse chaincode proposal payload: {}", e.getMessage());
                }
            }
        }

        List<String> endorsers = new ArrayList<>();
        List<Map<String, Object>> endorsementDetails = new ArrayList<>();
        Map<String, Object> chaincodeResponse = null;
        List<String> writeKeys = new ArrayList<>();
        List<Map<String, Object>> rwSetReads = new ArrayList<>();
        List<Map<String, Object>> rwSetWrites = new ArrayList<>();

        if (actionPayload.hasAction()) {
            ChaincodeEndorsedAction endorsedAction = actionPayload.getAction();
            for (Endorsement endorsement : endorsedAction.getEndorsementsList()) {
                try {
                    if (endorsement.getEndorser().isEmpty()) {
                        continue;
                    }
                    SerializedIdentity identity = SerializedIdentity.parseFrom(endorsement.getEndorser());
                    String mspId = identity.getMspid();
                    if (mspId != null && !mspId.isBlank() && !endorsers.contains(mspId)) {
                        endorsers.add(mspId);
                    }
                    Map<String, Object> detail = new LinkedHashMap<>();
                    detail.put("mspId", mspId != null ? mspId : "");
                    String certCn = extractCertSubjectCn(identity.getIdBytes());
                    if (certCn != null && !certCn.isBlank()) {
                        detail.put("certSubjectCn", certCn);
                    }
                    ByteString sig = endorsement.getSignature();
                    detail.put("signatureLength", sig.size());
                    if (!sig.isEmpty()) {
                        detail.put("signatureSha256", sha256Hex(sig.toByteArray()));
                    }
                    endorsementDetails.add(detail);
                } catch (Exception e) {
                    if (log.isDebugEnabled()) {
                        log.debug("[FABRIC] Could not parse endorsement: {}", e.getMessage());
                    }
                }
            }

            if (!endorsedAction.getProposalResponsePayload().isEmpty()) {
                try {
                    ProposalResponsePayload propResp = ProposalResponsePayload.parseFrom(
                            endorsedAction.getProposalResponsePayload());
                    if (!propResp.getExtension().isEmpty()) {
                        ChaincodeAction ccAction = ChaincodeAction.parseFrom(propResp.getExtension());
                        if (ccAction.hasChaincodeId()) {
                            if (chaincodeName == null) {
                                chaincodeName = emptyToNull(ccAction.getChaincodeId().getName());
                            }
                            if (chaincodeVersion == null) {
                                chaincodeVersion = emptyToNull(ccAction.getChaincodeId().getVersion());
                            }
                        }
                        if (ccAction.hasResponse()) {
                            Response resp = ccAction.getResponse();
                            chaincodeResponse = new LinkedHashMap<>();
                            chaincodeResponse.put("status", resp.getStatus());
                            if (resp.getMessage() != null && !resp.getMessage().isEmpty()) {
                                chaincodeResponse.put("message", resp.getMessage());
                            }
                        }
                        if (!ccAction.getResults().isEmpty()) {
                            extractRwSet(ccAction.getResults(), writeKeys, rwSetReads, rwSetWrites);
                        }
                    }
                } catch (Exception e) {
                    if (log.isDebugEnabled()) {
                        log.debug("[FABRIC] Could not parse proposal response payload: {}", e.getMessage());
                    }
                }
            }
        }

        return new DecodedAction(
                function,
                sanitizedArgs,
                chaincodeName,
                chaincodeVersion,
                chaincodeResponse,
                businessType,
                businessNo,
                ledgerKey,
                endorsers,
                endorsementDetails,
                writeKeys,
                rwSetReads,
                rwSetWrites
        );
    }

    private void extractRwSet(
            ByteString resultsBytes,
            List<String> writeKeys,
            List<Map<String, Object>> rwSetReads,
            List<Map<String, Object>> rwSetWrites) {
        try {
            TxReadWriteSet txRwSet = TxReadWriteSet.parseFrom(resultsBytes);
            for (NsReadWriteSet nsRwSet : txRwSet.getNsRwsetList()) {
                if (nsRwSet.getRwset().isEmpty()) {
                    continue;
                }
                String namespace = nsRwSet.getNamespace();
                try {
                    KVRWSet kvRwSet = KVRWSet.parseFrom(nsRwSet.getRwset());
                    for (KVRead read : kvRwSet.getReadsList()) {
                        Map<String, Object> readMap = new LinkedHashMap<>();
                        readMap.put("namespace", namespace);
                        readMap.put("key", sanitizeCompositeKey(read.getKeyBytes()));
                        if (read.hasVersion()) {
                            readMap.put("blockNum", read.getVersion().getBlockNum());
                            readMap.put("txNum", read.getVersion().getTxNum());
                        }
                        rwSetReads.add(readMap);
                    }
                    for (KVWrite write : kvRwSet.getWritesList()) {
                        String key = sanitizeCompositeKey(write.getKeyBytes());
                        if (!key.isEmpty() && !writeKeys.contains(key)) {
                            writeKeys.add(key);
                        }
                        ByteString valBytes = write.getValue();
                        Map<String, Object> writeMap = new LinkedHashMap<>();
                        writeMap.put("namespace", namespace);
                        writeMap.put("key", key);
                        writeMap.put("isDelete", write.getIsDelete());
                        writeMap.put("valueBytes", valBytes.size());
                        String preview = buildWriteValuePreview(valBytes, write.getIsDelete());
                        if (preview != null) {
                            writeMap.put("valuePreview", preview);
                        }
                        rwSetWrites.add(writeMap);
                    }
                } catch (Exception e) {
                    if (log.isDebugEnabled()) {
                        log.debug("[FABRIC] Could not parse KVRWSet for namespace {}: {}", namespace, e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("[FABRIC] Could not parse TxReadWriteSet: {}", e.getMessage());
            }
        }
    }

    private void applyDecodedActions(Map<String, Object> tx, List<DecodedAction> actions) {
        DecodedAction primary = actions.stream()
                .filter(a -> a.function() != null && !a.function().isBlank())
                .findFirst()
                .orElse(actions.get(0));

        if (primary.function() != null && !primary.function().isBlank()) {
            tx.put("function", primary.function());
        }
        if (!primary.args().isEmpty()) {
            tx.put("args", primary.args());
        }
        if (primary.chaincodeName() != null) {
            tx.put("chaincodeName", primary.chaincodeName());
        }
        if (primary.chaincodeVersion() != null) {
            tx.put("chaincodeVersion", primary.chaincodeVersion());
        }
        if (primary.chaincodeResponse() != null) {
            tx.put("chaincodeResponse", primary.chaincodeResponse());
        }
        if (primary.businessType() != null) {
            tx.put("businessType", primary.businessType());
        }
        if (primary.businessNo() != null) {
            tx.put("businessNo", primary.businessNo());
        }
        if (primary.ledgerKey() != null) {
            tx.put("ledgerKey", primary.ledgerKey());
        }

        List<String> mergedEndorsers = new ArrayList<>();
        List<Map<String, Object>> mergedEndorsementDetails = new ArrayList<>();
        List<String> mergedWriteKeys = new ArrayList<>();
        List<Map<String, Object>> mergedReads = new ArrayList<>();
        List<Map<String, Object>> mergedWrites = new ArrayList<>();
        List<Map<String, Object>> actionSummaries = new ArrayList<>();

        for (DecodedAction action : actions) {
            for (String msp : action.endorsers()) {
                if (!mergedEndorsers.contains(msp)) {
                    mergedEndorsers.add(msp);
                }
            }
            mergedEndorsementDetails.addAll(action.endorsementDetails());
            for (String wk : action.writeKeys()) {
                if (!mergedWriteKeys.contains(wk)) {
                    mergedWriteKeys.add(wk);
                }
            }
            mergedReads.addAll(action.rwSetReads());
            mergedWrites.addAll(action.rwSetWrites());

            if (actions.size() > 1) {
                Map<String, Object> summary = new LinkedHashMap<>();
                if (action.function() != null) {
                    summary.put("function", action.function());
                }
                if (!action.args().isEmpty()) {
                    summary.put("args", action.args());
                }
                if (action.chaincodeName() != null) {
                    summary.put("chaincodeName", action.chaincodeName());
                }
                if (action.chaincodeVersion() != null) {
                    summary.put("chaincodeVersion", action.chaincodeVersion());
                }
                if (action.chaincodeResponse() != null) {
                    summary.put("chaincodeResponse", action.chaincodeResponse());
                }
                if (!action.endorsers().isEmpty()) {
                    summary.put("endorsers", action.endorsers());
                }
                if (!action.writeKeys().isEmpty()) {
                    summary.put("writeKeys", action.writeKeys());
                }
                actionSummaries.add(summary);
            }
        }

        if (!mergedEndorsers.isEmpty()) {
            tx.put("endorsers", mergedEndorsers);
        }
        if (!mergedEndorsementDetails.isEmpty()) {
            tx.put("endorsementDetails", mergedEndorsementDetails);
        }
        if (!mergedWriteKeys.isEmpty()) {
            tx.put("writeKeys", mergedWriteKeys);
        }
        if (!mergedReads.isEmpty()) {
            tx.put("rwSetReads", mergedReads);
        }
        if (!mergedWrites.isEmpty()) {
            tx.put("rwSetWrites", mergedWrites);
        }
        if (actions.size() > 1) {
            tx.put("actionCount", actions.size());
            tx.put("actions", actionSummaries);
        }
    }

    /**
     * 在 ByteString 层先做字节安全检测：非合法 UTF-8 或含控制字节（排除 \t/\n/\r）
     * 直接返回 {@code <binary: N bytes>}，防止 _lifecycle 等 protobuf tag 变乱码。
     */
    private static String decodeArgSafe(ByteString bs) {
        if (bs == null || bs.isEmpty()) {
            return "";
        }
        if (isBinaryByteString(bs)) {
            return BINARY_PREFIX + " " + bs.size() + " bytes>";
        }
        return bs.toStringUtf8();
    }

    private static boolean isBinaryByteString(ByteString bs) {
        if (bs == null || bs.isEmpty()) {
            return false;
        }
        if (!bs.isValidUtf8()) {
            return true;
        }
        for (int i = 0; i < bs.size(); i++) {
            byte b = bs.byteAt(i);
            if (b >= 0 && b < 0x20 && b != '\t' && b != '\n' && b != '\r') {
                return true;
            }
        }
        return false;
    }

    private static List<String> sanitizeArgs(String function, List<String> rawArgs) {
        List<String> sanitized = new ArrayList<>(rawArgs);
        if ("CreateCarbonReportV2".equals(function)) {
            String sig = argAt(sanitized, 12);
            if (sig != null && !sig.isEmpty() && !sig.startsWith(BINARY_PREFIX)) {
                sanitized.set(12, REDACTED_PREFIX + " " + sig.length() + " chars]");
            }
            String data = argAt(sanitized, 13);
            if (data != null && data.length() > REPORT_V2_ARG_MAX_LEN && !data.startsWith(BINARY_PREFIX)) {
                sanitized.set(13, data.substring(0, REPORT_V2_ARG_MAX_LEN) + "...");
            }
        }
        return sanitized;
    }

    private static BusinessKeyInfo extractBusinessKey(String function, List<String> args) {
        if ("CreateCarbonReportV2".equals(function)) {
            String ledgerKey = nonPlaceholderOrNull(argAt(args, 1));
            String reportNo = nonPlaceholderOrNull(argAt(args, 2));
            String businessNo = reportNo != null ? reportNo : ledgerKey;
            return new BusinessKeyInfo("REPORT", businessNo, ledgerKey);
        }
        if ("CreateCarbonReport".equals(function)) {
            String ledgerKey = nonPlaceholderOrNull(argAt(args, 1));
            return new BusinessKeyInfo("REPORT", ledgerKey, ledgerKey);
        }
        if ("CreateTradeRecord".equals(function)) {
            String ledgerKey = nonPlaceholderOrNull(argAt(args, 1));
            return new BusinessKeyInfo("TRADE", ledgerKey, ledgerKey);
        }
        return new BusinessKeyInfo(null, null, null);
    }

    private static String nonPlaceholderOrNull(String value) {
        if (value == null || value.isBlank()
                || value.startsWith(REDACTED_PREFIX)
                || value.startsWith(BINARY_PREFIX)) {
            return null;
        }
        return value;
    }

    private static String argAt(List<String> args, int index) {
        if (args == null || index < 0 || index >= args.size()) {
            return null;
        }
        return args.get(index);
    }

    private static String sanitizeCompositeKey(ByteString keyBytes) {
        if (keyBytes == null || keyBytes.isEmpty()) {
            return "";
        }
        if (!keyBytes.isValidUtf8()) {
            return BINARY_PREFIX + " " + keyBytes.size() + " bytes>";
        }
        for (int i = 0; i < keyBytes.size(); i++) {
            byte b = keyBytes.byteAt(i);
            if (b > 0 && b < 0x20 && b != '\t' && b != '\n' && b != '\r') {
                return BINARY_PREFIX + " " + keyBytes.size() + " bytes>";
            }
        }
        String raw = keyBytes.toStringUtf8().replace('\u0000', '/');
        int start = 0;
        int end = raw.length();
        while (start < end && raw.charAt(start) == '/') {
            start++;
        }
        while (end > start && raw.charAt(end - 1) == '/') {
            end--;
        }
        return raw.substring(start, end);
    }

    private String buildWriteValuePreview(ByteString valBytes, boolean isDelete) {
        if (isDelete || valBytes == null || valBytes.isEmpty()) {
            return null;
        }
        if (valBytes.size() == 1 && valBytes.byteAt(0) == 0x00) {
            return "<index-marker: 0x00>";
        }
        if (isBinaryByteString(valBytes)) {
            return BINARY_PREFIX + " " + valBytes.size() + " bytes>";
        }
        String raw = valBytes.toStringUtf8().trim();
        if (raw.startsWith("{")) {
            try {
                JsonNode node = objectMapper.readTree(raw);
                if (node.isObject()) {
                    ObjectNode obj = (ObjectNode) node;
                    JsonNode sigNode = obj.get("signature");
                    if (sigNode != null && sigNode.isTextual()) {
                        String sig = sigNode.asText();
                        if (!sig.isEmpty()) {
                            obj.put("signature", REDACTED_PREFIX + " " + sig.length() + " chars]");
                        }
                    }
                    JsonNode dataNode = obj.get("data");
                    if (dataNode != null && dataNode.isTextual()) {
                        String data = dataNode.asText();
                        if (data.length() > RWSET_DATA_PREVIEW_MAX_LEN) {
                            obj.put("data", data.substring(0, RWSET_DATA_PREVIEW_MAX_LEN) + "...");
                        }
                    }
                    String serialized = objectMapper.writeValueAsString(obj);
                    if (serialized.length() > RWSET_JSON_PREVIEW_MAX_LEN) {
                        return serialized.substring(0, RWSET_JSON_PREVIEW_MAX_LEN) + "...";
                    }
                    return serialized;
                }
            } catch (Exception e) {
                if (log.isDebugEnabled()) {
                    log.debug("[FABRIC] Could not parse write JSON preview: {}", e.getMessage());
                }
            }
        }
        return raw.length() > RWSET_DATA_PREVIEW_MAX_LEN
                ? raw.substring(0, RWSET_DATA_PREVIEW_MAX_LEN) + "..."
                : raw;
    }

    private boolean matchesFilters(
            Map<String, Object> tx,
            String normTxHash,
            Long blockNumber,
            String normFunction,
            String normStatus,
            String normKeyword) {
        if (normTxHash != null) {
            String txId = stringOrNull(tx.get("txHash"));
            if (txId == null || !txId.toLowerCase(Locale.ROOT).contains(normTxHash.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        if (blockNumber != null) {
            Long txBlock = tx.get("blockNumber") instanceof Number n ? n.longValue() : null;
            if (!Objects.equals(blockNumber, txBlock)) {
                return false;
            }
        }
        if (normFunction != null) {
            String fn = stringOrNull(tx.get("function"));
            String cc = stringOrNull(tx.get("chaincodeName"));
            String typeName = stringOrNull(tx.get("typeName"));
            boolean fnMatch = fn != null && fn.equalsIgnoreCase(normFunction);
            boolean lifecycleMatch = "_lifecycle".equalsIgnoreCase(normFunction)
                    && "_lifecycle".equalsIgnoreCase(cc);
            boolean typeMatch = fn == null && typeName != null && typeName.equalsIgnoreCase(normFunction);
            if (!fnMatch && !lifecycleMatch && !typeMatch) {
                return false;
            }
        }
        if (normStatus != null) {
            String txStatus = stringOrNull(tx.get("status"));
            if (txStatus == null || !normStatus.equalsIgnoreCase(txStatus)) {
                return false;
            }
        }
        if (normKeyword != null) {
            String lowerKeyword = normKeyword.toLowerCase(Locale.ROOT);
            if (!matchesKeyword(tx, lowerKeyword)) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesKeyword(Map<String, Object> tx, String lowerKeyword) {
        if (containsSearchable(tx.get("txHash"), lowerKeyword)
                || containsSearchable(tx.get("function"), lowerKeyword)
                || containsSearchable(tx.get("chaincodeName"), lowerKeyword)
                || containsSearchable(tx.get("senderMsp"), lowerKeyword)
                || containsSearchable(tx.get("businessNo"), lowerKeyword)
                || containsSearchable(tx.get("ledgerKey"), lowerKeyword)
                || containsSearchable(tx.get("businessType"), lowerKeyword)
                || containsSearchable(tx.get("typeName"), lowerKeyword)) {
            return true;
        }
        return containsInStringList(tx.get("endorsers"), lowerKeyword)
                || containsInStringList(tx.get("writeKeys"), lowerKeyword)
                || containsInStringList(tx.get("args"), lowerKeyword);
    }

    private static boolean containsInStringList(Object value, String lowerKeyword) {
        if (!(value instanceof List<?> list)) {
            return false;
        }
        for (Object item : list) {
            if (containsSearchable(item, lowerKeyword)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsSearchable(Object value, String lowerKeyword) {
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value);
        if (text.isEmpty() || text.startsWith(REDACTED_PREFIX) || text.startsWith(BINARY_PREFIX)) {
            return false;
        }
        return text.toLowerCase(Locale.ROOT).contains(lowerKeyword);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String stringOrNull(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String extractCertSubjectCn(ByteString idBytes) {
        if (idBytes == null || idBytes.isEmpty()) {
            return null;
        }
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            try (ByteArrayInputStream in = new ByteArrayInputStream(idBytes.toByteArray())) {
                Certificate cert = cf.generateCertificate(in);
                if (cert instanceof X509Certificate x509) {
                    String dn = x509.getSubjectX500Principal().getName(X500Principal.RFC2253);
                    return parseCnFromDn(dn);
                }
            }
        } catch (Exception e) {
            if (log.isTraceEnabled()) {
                log.trace("[FABRIC] Identity bytes are not X.509 certificate: {}", e.getMessage());
            }
        }
        return null;
    }

    private static String parseCnFromDn(String dn) {
        if (dn == null || dn.isEmpty()) {
            return null;
        }
        int start = 0;
        boolean inQuotes = false;
        for (int i = 0; i <= dn.length(); i++) {
            boolean atEnd = i == dn.length();
            char ch = atEnd ? ',' : dn.charAt(i);
            if (!atEnd && ch == '\\') {
                i++;
                continue;
            }
            if (!atEnd && ch == '"') {
                inQuotes = !inQuotes;
                continue;
            }
            if (atEnd || ch == ',' && !inQuotes) {
                String rdn = dn.substring(start, i).trim();
                if (rdn.regionMatches(true, 0, "CN=", 0, 3)) {
                    String val = rdn.substring(3).trim();
                    if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
                        val = val.substring(1, val.length() - 1);
                    }
                    return val.isEmpty() ? null : val;
                }
                start = i + 1;
            }
        }
        return null;
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    private record CachedBlock(Map<String, Object> blockRecord, List<Map<String, Object>> transactions) {
    }

    private record SenderIdentity(String mspId, String certSubjectCn, String certSha256) {
    }

    private record BusinessKeyInfo(String businessType, String businessNo, String ledgerKey) {
    }

    private record DecodedAction(
            String function,
            List<String> args,
            String chaincodeName,
            String chaincodeVersion,
            Map<String, Object> chaincodeResponse,
            String businessType,
            String businessNo,
            String ledgerKey,
            List<String> endorsers,
            List<Map<String, Object>> endorsementDetails,
            List<String> writeKeys,
            List<Map<String, Object>> rwSetReads,
            List<Map<String, Object>> rwSetWrites) {
    }

    /**
     * 区块列表记录：只放区块头与出块信息，**不解析块内信封**。
     *
     * <p>列表一屏 10~20 个块，逐块解析全部信封只为拿「交易数」会拖慢首屏；
     * 块内交易由单块详情 {@link #toBlockDetailRecord} 解析一次。</p>
     */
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

    private Map<String, Object> toBlockDetailRecord(Block block) {
        Map<String, Object> record = toBlockRecord(block);
        record.put("transactions", extractTransactions(block));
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
                if (log.isDebugEnabled()) {
                    log.debug("[FABRIC] Failed to extract block timestamp: {}", e.getMessage());
                }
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
        int safePage = Math.max(page == null ? 1 : page, 1);
        int safeSize = Math.max(size == null ? 10 : size, 1);
        int fromIndex = Math.min((safePage - 1) * safeSize, items.size());
        int toIndex = Math.min(fromIndex + safeSize, items.size());
        return new PageImpl<>(
                items.subList(fromIndex, toIndex),
                PageRequest.of(safePage - 1, safeSize),
                items.size()
        );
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
