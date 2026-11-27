package com.oaiss.chain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.RsaKeyPair;
import com.oaiss.chain.security.crypto.RsaSignatureStrategy;
import com.oaiss.chain.security.crypto.SignatureStrategyFactory;
import com.oaiss.chain.security.crypto.Sm2SignatureStrategy;
import com.oaiss.chain.service.DigitalSignatureService;
import com.oaiss.chain.util.SignaturePayloads;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 存量碳报告的 {@code signature_key_id} 回填工具（AC-1）。
 *
 * <p><b>它做什么：</b>对每一份有签名的报告，用<b>生产代码同一份载荷</b>
 * （{@link SignaturePayloads}）与<b>生产代码同一段验签</b>
 * （{@link DigitalSignatureService#findMatchingKeys}），遍历提交者全部历史公钥
 * （含 {@code key_status=0} 的 revoked），恰好命中一把才把 {@code rsa_key_pair.id}
 * 写进 {@code carbon_report.signature_key_id}。</p>
 *
 * <p><b>它刻意不做什么（口径 4「不重签存量」由代码形状保证，不靠自觉）：</b></p>
 * <ul>
 *   <li>{@code rsa_key_pair.private_key} <b>全程不出现</b>在任何 SELECT 里——
 *       物理上无法签名；</li>
 *   <li>全工具只有<b>一条</b>写语句（见 {@link #UPDATE_SQL}），没有 INSERT/REPLACE，
 *       也不调用 {@code signReport}；</li>
 *   <li>不改 {@code signature_data}——签名原文只作为乐观比较条件出现。</li>
 * </ul>
 *
 * <p><b>幂等：</b>写语句带 {@code AND signature_key_id IS NULL}，已回填的行 affected=0；
 * 判定是只读数据上的确定性函数，同一份库跑多少次结果一致。但「判定幂等」只对
 * 静态库成立：共享库上「读 → 验 → 写」之间报告可能被编辑重签，所以写条件里
 * <b>还要带上读到的签名原文</b>（{@code BINARY signature_data = BINARY ?}）。
 * 少了它，写进去的 keyId 会与库里新签名无关，而后续验证因 fallback 仍然通过，
 * 谁都不会发现。</p>
 *
 * <p><b>默认 dry-run：</b>{@code --mode} 缺省或非法值一律按 dry-run 处理；
 * 只有字面量 {@code --mode=apply} 才会写。dry-run 也真的把判定算出来
 * （验签是只读操作），所以预演结果与 apply 完全一致。</p>
 *
 * <p><b>退出码：</b>dry-run 一律 0（只报告）；{@code --mode=apply} 且带
 * {@code --strict}、仍有未命中/歧义/冲突时返回 3。这样「需要人拍板」不会被
 * exit 0 淹没，也不会被伪装成脚本崩溃。</p>
 *
 * @author OAISS Team
 */
public final class SignatureKeyBackfill {

    /**
     * 全工具唯一的写语句。
     *
     * <p>三个条件各自承担一件事：</p>
     * <ol>
     *   <li>{@code signature_key_id IS NULL} —— 已有值一律不动（幂等 + 不覆盖）；</li>
     *   <li>{@code BINARY signature_data = BINARY ?} —— 读到的签名没变。
     *       必须用 {@code BINARY}：{@code signature_data} 是 TEXT，库/列的排序规则是
     *       utf8mb4_unicode_ci，普通 {@code =} 大小写不敏感，两条只差大小写的 Base64
     *       会被判成相等；</li>
     *   <li>{@code id=?} —— 目标行。</li>
     * </ol>
     */
    private static final String UPDATE_SQL =
            "UPDATE carbon_report SET signature_key_id = ? "
                    + "WHERE id = ? AND signature_key_id IS NULL AND BINARY signature_data = BINARY ?";

    private static final String SELECT_REPORTS =
            "SELECT id, report_no, submitter_id, emission_data, output_quantity, unit_type, "
                    + "signature_data, signature_key_id FROM carbon_report "
                    + "WHERE signature_data IS NOT NULL AND signature_data <> '' ORDER BY id";

    /**
     * 只取公钥。<b>不得</b>在本查询里加 {@code private_key}——那会让「物理上无法签名」
     * 这条保证失效。
     */
    private static final String SELECT_KEYS =
            "SELECT id, user_id, public_key, key_version, key_status, is_deleted "
                    + "FROM rsa_key_pair ORDER BY user_id, key_version";

    public static void main(String[] args) {
        Options opts;
        try {
            opts = Options.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("参数错误: " + e.getMessage());
            printUsage();
            System.exit(2);
            return;
        }
        if (opts.help) {
            printUsage();
            return;
        }

        int exit;
        try {
            exit = run(opts);
        } catch (SQLException e) {
            System.err.println("数据库错误: " + e.getMessage());
            System.err.println("（若提示 Unknown column 'signature_key_id'，说明 Flyway V4 尚未在本库执行）");
            exit = 4;
        } catch (Exception e) {
            System.err.println("回填失败: " + e);
            exit = 4;
        }
        if (exit != 0) {
            System.exit(exit);
        }
    }

    private static int run(Options opts) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        SignatureStrategyFactory strategyFactory = new SignatureStrategyFactory(
                List.of(new RsaSignatureStrategy(), new Sm2SignatureStrategy()));
        // 只用到遍历/验签，不碰仓库与加解密——传 null 是刻意的：
        // 这个工具没有能力签任何东西。
        DigitalSignatureService signatureService = new DigitalSignatureService(null, null, strategyFactory);

        List<KeyRow> keys = new ArrayList<>();
        List<ReportRow> reports = new ArrayList<>();
        try (Connection conn = openConnection(opts)) {
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(SELECT_KEYS)) {
                while (rs.next()) {
                    keys.add(new KeyRow(rs.getLong("id"), rs.getLong("user_id"), rs.getString("public_key"),
                            rs.getInt("key_version"), rs.getInt("key_status"), rs.getBoolean("is_deleted")));
                }
            }
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(SELECT_REPORTS)) {
                while (rs.next()) {
                    reports.add(new ReportRow(rs.getLong("id"), rs.getString("report_no"),
                            rs.getLong("submitter_id"), rs.getString("emission_data"),
                            rs.getBigDecimal("output_quantity"), rs.getString("unit_type"),
                            rs.getString("signature_data"), (Long) rs.getObject("signature_key_id")));
                }
            }

            Map<Long, List<RsaKeyPair>> liveByUser = new LinkedHashMap<>();
            Map<Long, List<RsaKeyPair>> deletedByUser = new LinkedHashMap<>();
            for (KeyRow k : keys) {
                RsaKeyPair entity = k.toEntity();
                (k.deleted() ? deletedByUser : liveByUser).computeIfAbsent(k.userId(), u -> new ArrayList<>()).add(entity);
            }

            List<BackfillVerdict.Decision> decisions = new ArrayList<>();
            List<String[]> csvRows = new ArrayList<>();
            int signed = 0;
            int traversePass = 0;
            int keyIdPass = 0;
            int keyIdChecked = 0;
            int pathMismatch = 0;

            System.out.println("=== signature_key_id 回填判定（mode=" + opts.mode
                    + ", verify-mode=" + opts.verifyMode + "）===");
            System.out.printf("%-8s %-22s %-10s %-18s %-10s %-8s %-8s %s%n",
                    "reportId", "reportNo", "submitter", "verdict", "matchedKey", "keyVer", "keySt", "reason");

            for (ReportRow r : reports) {
                signed++;
                CarbonReport payloadSource = CarbonReport.builder()
                        .reportNo(r.reportNo())
                        .submitterId(r.submitterId())
                        .emissionData(r.emissionData())
                        .outputQuantity(r.outputQuantity())
                        .unitType(r.unitType())
                        .build();
                payloadSource.setId(r.id());
                String payload = SignaturePayloads.build(payloadSource, mapper);

                List<RsaKeyPair> live = liveByUser.getOrDefault(r.submitterId(), List.of());
                List<RsaKeyPair> deleted = deletedByUser.getOrDefault(r.submitterId(), List.of());

                List<RsaKeyPair> matchedLive = signatureService.findMatchingKeys(
                        r.submitterId(), payload, r.signatureData(), live);
                List<RsaKeyPair> matchedDeleted = signatureService.findMatchingKeys(
                        r.submitterId(), payload, r.signatureData(), deleted);

                BackfillVerdict.Decision decision = BackfillVerdict.decide(
                        r.id(), r.reportNo(), r.submitterId(), r.signatureData(), r.existingKeyId(),
                        matchedLive, matchedDeleted, !live.isEmpty());
                decisions.add(decision);

                if (!matchedLive.isEmpty()) {
                    traversePass++;
                }

                // ---- verify-mode：独立出数，防止「回填证明自己」 ----
                String keyIdResult = "-";
                if (r.existingKeyId() != null) {
                    keyIdChecked++;
                    List<RsaKeyPair> declared = live.stream()
                            .filter(k -> k.getId().equals(r.existingKeyId())).toList();
                    boolean ok = !signatureService.findMatchingKeys(
                            r.submitterId(), payload, r.signatureData(), declared).isEmpty();
                    keyIdResult = ok ? "PASS" : "FAIL";
                    if (ok) {
                        keyIdPass++;
                    }
                }
                boolean traverseOk = !matchedLive.isEmpty();

                if ("keyid".equals(opts.verifyMode) && r.existingKeyId() == null) {
                    System.out.println("  ! report " + r.id() + " 无 signature_key_id，keyid 模式无法出数");
                }
                if ("both".equals(opts.verifyMode) && r.existingKeyId() != null) {
                    Long keyIdMatched = matchedLive.isEmpty() ? null : matchedLive.get(0).getId();
                    if (!r.existingKeyId().equals(keyIdMatched)) {
                        pathMismatch++;
                        System.out.printf("  ! 两条路径不一致: report=%d keyId=%d traverse=%s%n",
                                r.id(), r.existingKeyId(), keyIdMatched);
                    }
                }

                System.out.printf("%-8d %-22s %-10d %-18s %-10s %-8s %-8s %s%n",
                        r.id(), nz(r.reportNo()), r.submitterId(), decision.verdict(),
                        decision.matchedKeyId() == null ? "-" : decision.matchedKeyId(),
                        decision.keyVersion() == null ? "-" : ("v" + decision.keyVersion()),
                        decision.keyStatus() == null ? "-" : decision.keyStatus(),
                        decision.reason());

                csvRows.add(new String[]{
                        String.valueOf(r.id()), nz(r.reportNo()), String.valueOf(r.submitterId()),
                        decision.verdict().name(),
                        decision.matchedKeyId() == null ? "" : String.valueOf(decision.matchedKeyId()),
                        decision.keyVersion() == null ? "" : String.valueOf(decision.keyVersion()),
                        decision.keyStatus() == null ? "" : String.valueOf(decision.keyStatus()),
                        decision.reason(),
                        String.valueOf(r.existingKeyId()),
                        keyIdResult,
                        traverseOk ? "PASS" : "FAIL"
                });
            }

            int written = 0;
            if (opts.apply) {
                written = BackfillVerdict.writeDecisions(decisions, (reportId, keyId, expectedSig) -> {
                    try (PreparedStatement ps = conn.prepareStatement(UPDATE_SQL)) {
                        ps.setLong(1, keyId);
                        ps.setLong(2, reportId);
                        ps.setString(3, expectedSig);
                        return ps.executeUpdate();
                    } catch (SQLException e) {
                        throw new IllegalStateException("UPDATE failed for report " + reportId, e);
                    }
                });
            }

            long hit = decisions.stream().filter(d -> d.verdict() == BackfillVerdict.Verdict.HIT).count();
            long already = decisions.stream().filter(d -> d.verdict() == BackfillVerdict.Verdict.ALREADY_SET).count();
            long noKeyMatch = decisions.stream().filter(d -> d.verdict() == BackfillVerdict.Verdict.PAYLOAD_MISMATCH
                    || d.verdict() == BackfillVerdict.Verdict.NO_KEY_FOR_USER).count();
            long ambiguous = decisions.stream().filter(d -> d.verdict() == BackfillVerdict.Verdict.AMBIGUOUS_MULTI_MATCH).count();
            long conflict = decisions.stream().filter(d -> d.verdict() == BackfillVerdict.Verdict.CONFLICT).count();
            long deletedHit = decisions.stream().filter(d -> d.verdict() == BackfillVerdict.Verdict.HIT_DELETED_KEY).count();

            System.out.println();
            System.out.println("SIGNED=" + signed
                    + " HIT=" + hit
                    + " ALREADY_SET=" + already
                    + " NO_KEY_MATCH=" + noKeyMatch
                    + " AMBIGUOUS=" + ambiguous
                    + " CONFLICT=" + conflict
                    + " HIT_DELETED_KEY=" + deletedHit
                    + " WRITTEN=" + written);
            System.out.println("VERIFY traverse: PASS=" + traversePass + " FAIL=" + (signed - traversePass)
                    + " | keyid: checked=" + keyIdChecked + " PASS=" + keyIdPass
                    + " | pathMismatch=" + pathMismatch);

            Path csv = writeCsv(opts.reportPath, csvRows);
            System.out.println("CSV: " + csv.toAbsolutePath());

            if (!opts.apply) {
                System.out.println("dry-run：未写库。确认判定无误后加 --mode=apply。");
                return 0;
            }

            long residual = noKeyMatch + ambiguous + conflict + deletedHit;
            if (opts.strict && residual > 0) {
                System.err.println("--strict：仍有 " + residual + " 条需要人工处理（见上方 verdict / CSV）。");
                return 3;
            }
            return 0;
        }
    }

    private static Connection openConnection(Options opts) throws SQLException {
        String host = opts.host;
        String port = opts.port;
        String db = opts.db;
        String url = opts.jdbcUrl != null ? opts.jdbcUrl
                : "jdbc:mysql://" + host + ":" + port + "/" + db
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai"
                + "&characterEncoding=UTF-8";
        String user = opts.user;
        String password = opts.password;
        if (password == null) {
            throw new IllegalArgumentException(
                    "缺少数据库口令：请设置 DB_PASSWORD 环境变量（或 --password=…）；本工具不内置默认口令");
        }
        return DriverManager.getConnection(url, user, password);
    }

    private static Path writeCsv(String configuredPath, List<String[]> rows) throws IOException {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
                .withZone(ZoneOffset.UTC).format(Instant.now());
        Path path = configuredPath != null
                ? Paths.get(configuredPath)
                : Paths.get(".reports", "backfill-signature-key-id-" + stamp + ".csv");
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("reportId,reportNo,submitterId,verdict,matchedKeyId,keyVersion,keyStatus,reason,"
                + "existingKeyId,keyIdPath,traversePath\n");
        for (String[] row : rows) {
            for (int i = 0; i < row.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(csvEscape(row[i]));
            }
            sb.append('\n');
        }
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
        return path;
    }

    private static String csvEscape(String v) {
        if (v == null) {
            return "";
        }
        if (v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0) {
            return '"' + v.replace("\"", "\"\"") + '"';
        }
        return v;
    }

    private static String nz(String v) {
        return v == null ? "-" : v;
    }

    private static void printUsage() {
        System.out.println("""
                Usage: java com.oaiss.chain.tools.SignatureKeyBackfill [options]

                  --mode=dry-run|apply       默认 dry-run；只有 apply 才写库
                  --verify-mode=keyid|traverse|both
                                             默认 both：分别按「列里的 keyId」和「遍历历史钥」出数，
                                             并断言两条路径命中的是同一把钥
                  --report=<path>            判定明细 CSV 输出路径（默认 .reports/backfill-signature-key-id-<UTC>.csv）
                  --strict                   apply 后仍有未命中/歧义/冲突时以退出码 3 结束
                  --jdbc-url=<url>           直接指定 JDBC URL（否则由 DB_HOST/DB_PORT/DB_NAME 拼）
                  --host/--port/--db/--user/--password
                                             覆盖数据库连接参数（默认读 DB_* 环境变量）
                  --help                     本说明

                环境变量：DB_HOST DB_PORT DB_NAME DB_USERNAME DB_PASSWORD
                口令必须在环境变量或 --password 中提供，工具不内置默认口令。
                """);
    }

    // ==================== 内部数据形状 ====================

    private record KeyRow(long id, long userId, String publicKey, int keyVersion, int keyStatus, boolean deleted) {
        RsaKeyPair toEntity() {
            RsaKeyPair k = RsaKeyPair.builder()
                    .userId(userId)
                    .publicKey(publicKey)
                    .keyVersion(keyVersion)
                    .keyStatus(keyStatus)
                    .keyUsage(3)
                    .build();
            k.setId(id);
            k.setDeleted(deleted);
            return k;
        }
    }

    private record ReportRow(long id, String reportNo, Long submitterId, String emissionData,
                             BigDecimal outputQuantity, String unitType, String signatureData,
                             Long existingKeyId) {
    }

    /** 参数解析：非法 {@code --mode} 一律退化为 dry-run，不 fallthrough 到 apply。 */
    private static final class Options {
        String mode = "dry-run";
        String verifyMode = "both";
        String reportPath;
        boolean apply;
        boolean strict;
        boolean help;
        String jdbcUrl;
        String host = env("DB_HOST", "127.0.0.1");
        String port = env("DB_PORT", "3306");
        String db = env("DB_NAME", "oaiss_chain");
        String user = env("DB_USERNAME", "root");
        String password = System.getenv("DB_PASSWORD");

        static Options parse(String[] args) {
            Options o = new Options();
            for (String a : args) {
                if (a == null) {
                    continue;
                }
                if (a.equals("--apply") || a.equals("--mode=apply")) {
                    o.apply = true;
                    o.mode = "apply";
                } else if (a.equals("--dry-run") || a.equals("--mode=dry-run")) {
                    o.apply = false;
                    o.mode = "dry-run";
                } else if (a.startsWith("--mode=")) {
                    String v = a.substring("--mode=".length());
                    if ("apply".equals(v)) {
                        o.apply = true;
                        o.mode = "apply";
                    } else if (!"dry-run".equals(v)) {
                        // 非法值不 fallthrough 到 apply
                        throw new IllegalArgumentException("--mode 只接受 dry-run / apply，收到: " + v);
                    }
                } else if (a.startsWith("--verify-mode=")) {
                    String v = a.substring("--verify-mode=".length());
                    if (!List.of("keyid", "traverse", "both").contains(v)) {
                        throw new IllegalArgumentException("--verify-mode 只接受 keyid / traverse / both，收到: " + v);
                    }
                    o.verifyMode = v;
                } else if (a.startsWith("--report=")) {
                    o.reportPath = a.substring("--report=".length());
                } else if (a.equals("--strict")) {
                    o.strict = true;
                } else if (a.equals("--help") || a.equals("-h")) {
                    o.help = true;
                } else if (a.startsWith("--jdbc-url=")) {
                    o.jdbcUrl = a.substring("--jdbc-url=".length());
                } else if (a.startsWith("--host=")) {
                    o.host = a.substring("--host=".length());
                } else if (a.startsWith("--port=")) {
                    o.port = a.substring("--port=".length());
                } else if (a.startsWith("--db=")) {
                    o.db = a.substring("--db=".length());
                } else if (a.startsWith("--user=")) {
                    o.user = a.substring("--user=".length());
                } else if (a.startsWith("--password=")) {
                    o.password = a.substring("--password=".length());
                } else {
                    throw new IllegalArgumentException("未知参数: " + a);
                }
            }
            return o;
        }

        private static String env(String key, String fallback) {
            String v = System.getenv(key);
            return v == null || v.isBlank() ? fallback : v;
        }
    }
}
