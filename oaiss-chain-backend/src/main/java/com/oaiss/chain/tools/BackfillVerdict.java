package com.oaiss.chain.tools;

import com.oaiss.chain.entity.RsaKeyPair;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 历史回填的<b>裁决器</b>：纯函数，不碰数据库、不碰密码学。
 *
 * <p>拆出来的理由：判定是「给定密码学命中结果，允许写什么」。如果它和 JDBC、
 * 验签、日志混在一个 main 方法里，唯一能验证它的方式就是跑真库——而真库只有
 * 16 份报告，「no key match 时绝不写」这条最关键的约束永远不会被触发。
 * 拆成纯函数后，{@code BackfillVerdictTest} 可以穷举所有分支。</p>
 *
 * <p><b>红线（口径 1 / 口径 4）：</b>只有恰好一把钥验过、且该行还没有值时，
 * 才允许写。任何「没命中就挑一把最近的」启发式都在这里被结构性拒绝——
 * 没有 matchedKeyId 就没有 UPDATE 参数。</p>
 *
 * @author OAISS Team
 */
public final class BackfillVerdict {

    private BackfillVerdict() {
    }

    /** 单行裁决结果。 */
    public enum Verdict {
        /** 恰好一把钥验过，且该行还没有值 → 可写。 */
        HIT,
        /** 已有值且与密码学命中一致 → 已是终态，不写（幂等的正常形态）。 */
        ALREADY_SET,
        /** 已有值且与命中不一致 → 不改写，交人工。 */
        CONFLICT,
        /** 未软删的钥里 0 命中，但软删钥命中 → 不写（软删钥不被生产验签采信）。 */
        HIT_DELETED_KEY,
        /** 有钥，但所有钥都验不过：报告字段在签名后被改过，或载荷规则漂移。 */
        PAYLOAD_MISMATCH,
        /** 该用户一把未软删的钥都没有 → 不可能证明任何归属。 */
        NO_KEY_FOR_USER,
        /** 同一签名被 ≥2 把钥同时验过 → 钥数据可疑，必须人工看。 */
        AMBIGUOUS_MULTI_MATCH,
        /** 报告本身没有签名（不应进入本工具，防护用）。 */
        NO_SIGNATURE_DATA
    }

    /**
     * 一条判定。
     *
     * @param signatureData 读到的签名原文——写库时作为乐观条件（防「读后重签」竞态）
     */
    public record Decision(long reportId,
                           String reportNo,
                           Long submitterId,
                           String signatureData,
                           Long existingKeyId,
                           Verdict verdict,
                           Long matchedKeyId,
                           Integer keyVersion,
                           Integer keyStatus,
                           String reason,
                           List<Long> candidates) {

        /** 唯一允许写的形态：恰好一把钥验过，且该行还没有值。 */
        public boolean writable() {
            return verdict == Verdict.HIT;
        }
    }

    /** 写库口子。实现方只应执行带 {@code IS NULL} 与签名原文条件的 UPDATE。 */
    public interface KeyIdWriter {
        /**
         * @return affected rows（0 表示行已被别人写过/签名已变，属于正常的幂等结果）
         */
        int update(long reportId, long keyId, String expectedSignatureData);
    }

    /**
     * 裁决一行。
     *
     * @param reportId        报告 id
     * @param reportNo        报告编号（人读用）
     * @param submitterId     提交者（签名用户）
     * @param signatureData   签名原文；空 = 无签名
     * @param existingKeyId   库里已有的 signature_key_id，可为 null
     * @param matchedLive     未软删钥中的命中（顺序无关）
     * @param matchedDeleted  软删钥中的命中（仅用于报告，不写）
     * @param hasAnyLiveKey   该用户是否存在未软删的钥
     */
    public static Decision decide(long reportId, String reportNo, Long submitterId,
                                  String signatureData, Long existingKeyId,
                                  List<RsaKeyPair> matchedLive, List<RsaKeyPair> matchedDeleted,
                                  boolean hasAnyLiveKey) {
        List<RsaKeyPair> live = matchedLive == null ? List.of() : matchedLive;
        List<RsaKeyPair> deleted = matchedDeleted == null ? List.of() : matchedDeleted;

        if (signatureData == null || signatureData.isBlank()) {
            return new Decision(reportId, reportNo, submitterId, signatureData, existingKeyId,
                    Verdict.NO_SIGNATURE_DATA, null, null, null,
                    "report has no signature_data", List.of());
        }

        if (live.size() > 1) {
            return new Decision(reportId, reportNo, submitterId, signatureData, existingKeyId,
                    Verdict.AMBIGUOUS_MULTI_MATCH, null, null, null,
                    "signature verifies under " + live.size() + " keys — key data looks duplicated, needs human review",
                    ids(live));
        }

        if (live.size() == 1) {
            RsaKeyPair hit = live.get(0);
            if (existingKeyId != null) {
                if (existingKeyId.equals(hit.getId())) {
                    return new Decision(reportId, reportNo, submitterId, signatureData, existingKeyId,
                            Verdict.ALREADY_SET, hit.getId(), hit.getKeyVersion(), hit.getKeyStatus(),
                            "already set and consistent with crypto match", List.of());
                }
                return new Decision(reportId, reportNo, submitterId, signatureData, existingKeyId,
                        Verdict.CONFLICT, hit.getId(), hit.getKeyVersion(), hit.getKeyStatus(),
                        "existing=" + existingKeyId + " but crypto match=" + hit.getId()
                                + " — existing value is never overwritten",
                        List.of(hit.getId()));
            }
            return new Decision(reportId, reportNo, submitterId, signatureData, null,
                    Verdict.HIT, hit.getId(), hit.getKeyVersion(), hit.getKeyStatus(),
                    "exactly one key matches", List.of(hit.getId()));
        }

        if (!hasAnyLiveKey) {
            return new Decision(reportId, reportNo, submitterId, signatureData, existingKeyId,
                    Verdict.NO_KEY_FOR_USER, null, null, null,
                    "user has no non-deleted key at all — attribution cannot be proven", List.of());
        }

        if (!deleted.isEmpty()) {
            return new Decision(reportId, reportNo, submitterId, signatureData, existingKeyId,
                    Verdict.HIT_DELETED_KEY, deleted.get(0).getId(), deleted.get(0).getKeyVersion(),
                    deleted.get(0).getKeyStatus(),
                    "matches only soft-deleted key(s) " + ids(deleted)
                            + " — production verification excludes deleted keys, so nothing is written",
                    ids(deleted));
        }

        return new Decision(reportId, reportNo, submitterId, signatureData, existingKeyId,
                Verdict.PAYLOAD_MISMATCH, null, null, null,
                "keys exist but none verifies: report was edited after signing, or the payload rule drifted",
                List.of());
    }

    /**
     * 只对可写的判定执行写库，返回实际 affected rows 之和。
     *
     * <p>把「哪些能写」放在这里而不是散在调用点：调用方拿到的就是一个
     * {@link Decision} 列表，没有第二条路径能绕过 {@link Decision#writable()}。</p>
     */
    public static int writeDecisions(List<Decision> decisions, KeyIdWriter writer) {
        int affected = 0;
        if (decisions == null) {
            return 0;
        }
        for (Decision d : decisions) {
            if (!d.writable() || d.matchedKeyId() == null) {
                continue;
            }
            affected += writer.update(d.reportId(), d.matchedKeyId(), d.signatureData());
        }
        return affected;
    }

    private static List<Long> ids(List<RsaKeyPair> keys) {
        List<Long> out = new ArrayList<>();
        for (RsaKeyPair k : keys) {
            out.add(k.getId());
        }
        return out;
    }

    /** 供日志：把命中钥渲染成 {@code id/v版本}。 */
    public static String describe(List<RsaKeyPair> keys) {
        return keys.stream()
                .map(k -> k.getId() + "/v" + k.getKeyVersion())
                .collect(Collectors.joining(","));
    }
}
