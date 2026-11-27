package com.oaiss.chain.tools;

import com.oaiss.chain.entity.RsaKeyPair;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回填裁决器的行为守卫。
 *
 * <p>它守的不是「实现细节」，而是三条会静默毁掉审计数据的红线：</p>
 * <ol>
 *   <li><b>没命中就不许写</b>——包括「按 created_at 就近挑一把」这种看起来很合理的启发式。
 *       回填把错误的 keyId 写进库，比留 NULL 更糟：NULL 会退回遍历（结论正确），
 *       错的 keyId 会让审计回答「这份签名是另一把钥产生的」。</li>
 *   <li><b>已有值绝不覆盖</b>——CONFLICT 只报告。</li>
 *   <li><b>写库必须带上读到的签名原文</b>——共享库上「读 → 验 → 写」之间报告可能被编辑重签。</li>
 * </ol>
 */
class BackfillVerdictTest {

    private static final String SIG = "MEUCIQD-signature-from-before-edit==";

    private RsaKeyPair key(long id, int version, int status) {
        RsaKeyPair k = RsaKeyPair.builder()
                .userId(2L)
                .publicKey("pk-" + id)
                .keyVersion(version)
                .keyStatus(status)
                .keyUsage(3)
                .build();
        k.setId(id);
        return k;
    }

    /** 记录所有被执行的写库调用。 */
    private static final class RecordingWriter implements BackfillVerdict.KeyIdWriter {
        final List<long[]> calls = new ArrayList<>();
        final List<String> sigs = new ArrayList<>();

        @Override
        public int update(long reportId, long keyId, String expectedSignatureData) {
            calls.add(new long[]{reportId, keyId});
            sigs.add(expectedSignatureData);
            return 1;
        }
    }

    @Test
    @DisplayName("有签名但所有钥都验不过 → PAYLOAD_MISMATCH，写库 0 次")
    void noKeyMatchNeverWrites() {
        BackfillVerdict.Decision d = BackfillVerdict.decide(
                10L, "CR10", 2L, SIG, null,
                List.of(), List.of(), true);

        assertEquals(BackfillVerdict.Verdict.PAYLOAD_MISMATCH, d.verdict());
        assertNull(d.matchedKeyId(), "没有命中就不能有 keyId 参数");
        assertFalse(d.writable());

        RecordingWriter writer = new RecordingWriter();
        assertEquals(0, BackfillVerdict.writeDecisions(List.of(d), writer));
        assertTrue(writer.calls.isEmpty(), "未命中绝不能写库——包括「挑一把最近的」");
    }

    @Test
    @DisplayName("两把钥都命中 → AMBIGUOUS，写库 0 次，并列出全部候选")
    void ambiguousNeverWrites() {
        BackfillVerdict.Decision d = BackfillVerdict.decide(
                10L, "CR10", 2L, SIG, null,
                List.of(key(1L, 1, 0), key(2L, 2, 0)), List.of(), true);

        assertEquals(BackfillVerdict.Verdict.AMBIGUOUS_MULTI_MATCH, d.verdict());
        assertEquals(List.of(1L, 2L), d.candidates());

        RecordingWriter writer = new RecordingWriter();
        assertEquals(0, BackfillVerdict.writeDecisions(List.of(d), writer));
        assertTrue(writer.calls.isEmpty());
    }

    @Test
    @DisplayName("已有 keyId 与密码学命中不一致 → CONFLICT，绝不覆盖")
    void existingKeyIdIsNeverOverwritten() {
        BackfillVerdict.Decision d = BackfillVerdict.decide(
                10L, "CR10", 2L, SIG, 99L,
                List.of(key(7L, 3, 0)), List.of(), true);

        assertEquals(BackfillVerdict.Verdict.CONFLICT, d.verdict());
        assertEquals(7L, d.matchedKeyId(), "冲突时必须同时报出「实际命中」供人判断");
        assertFalse(d.writable());

        RecordingWriter writer = new RecordingWriter();
        assertEquals(0, BackfillVerdict.writeDecisions(List.of(d), writer));
        assertTrue(writer.calls.isEmpty(),
                "把 UPDATE 的 AND signature_key_id IS NULL 去掉，这里就会变成 1 次写");
    }

    @Test
    @DisplayName("已有 keyId 且与命中一致 → ALREADY_SET，不重复写（幂等的正常形态）")
    void alreadySetIsNotRewritten() {
        BackfillVerdict.Decision d = BackfillVerdict.decide(
                10L, "CR10", 2L, SIG, 7L,
                List.of(key(7L, 3, 0)), List.of(), true);

        assertEquals(BackfillVerdict.Verdict.ALREADY_SET, d.verdict());
        RecordingWriter writer = new RecordingWriter();
        assertEquals(0, BackfillVerdict.writeDecisions(List.of(d), writer));
        assertTrue(writer.calls.isEmpty());
    }

    @Test
    @DisplayName("恰好一把命中 → 写一次，且把读到的签名原文作为乐观条件传下去")
    void hitWritesOnceWithSignatureCondition() {
        BackfillVerdict.Decision d = BackfillVerdict.decide(
                10L, "CR10", 2L, SIG, null,
                List.of(key(7L, 3, 0)), List.of(), true);

        assertEquals(BackfillVerdict.Verdict.HIT, d.verdict());
        RecordingWriter writer = new RecordingWriter();
        assertEquals(1, BackfillVerdict.writeDecisions(List.of(d), writer));

        assertEquals(1, writer.calls.size());
        assertArrayEquals(new long[]{10L, 7L}, writer.calls.get(0));
        assertEquals(SIG, writer.sigs.get(0),
                "写库必须带 signature_data 期望值，否则「读后重签」会写进错误的归属");
    }

    @Test
    @DisplayName("只被软删钥命中 → HIT_DELETED_KEY（报告，不写）")
    void deletedKeyHitIsReportedNotWritten() {
        BackfillVerdict.Decision d = BackfillVerdict.decide(
                10L, "CR10", 2L, SIG, null,
                List.of(), List.of(key(12L, 1, 0)), true);

        assertEquals(BackfillVerdict.Verdict.HIT_DELETED_KEY, d.verdict());
        assertEquals(12L, d.matchedKeyId(), "要报出是哪把软删钥命中的，交人判断");
        assertFalse(d.writable(), "生产验签排除软删钥，写进去只会让两条路径口径不一致");

        RecordingWriter writer = new RecordingWriter();
        assertEquals(0, BackfillVerdict.writeDecisions(List.of(d), writer));
    }

    @Test
    @DisplayName("用户根本没有钥 → NO_KEY_FOR_USER（与篡改区分）")
    void noKeyForUser() {
        BackfillVerdict.Decision d = BackfillVerdict.decide(
                10L, "CR10", 2L, SIG, null,
                List.of(), List.of(), false);

        assertEquals(BackfillVerdict.Verdict.NO_KEY_FOR_USER, d.verdict());
        assertFalse(d.writable());
    }

    @Test
    @DisplayName("无签名 → NO_SIGNATURE_DATA，不写")
    void noSignatureData() {
        BackfillVerdict.Decision d = BackfillVerdict.decide(
                10L, "CR10", 2L, "  ", null, List.of(), List.of(), true);

        assertEquals(BackfillVerdict.Verdict.NO_SIGNATURE_DATA, d.verdict());
        assertFalse(d.writable());
    }
}
