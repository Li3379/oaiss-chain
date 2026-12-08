package com.oaiss.chain.util;

import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.entity.RegulatoryFinding;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 单一判据工具 {@link InferenceVerdict} 的口径表断言（G-12-3）。
 *
 * <p>存在理由：UAT 实测同一份推断响应里 {@code complianceStatus="compliant"} 而
 * {@code isAnomaly=true}，两个字段来自不同模型、互不一致，用户无法判断企业到底合不合规。
 * 本测试锁死「两个字段 → 唯一结论」的全部映射与优先级，并逐条锁死与既有实现
 * {@code risky = anomaly || at_risk || non_compliant} 的等价性——
 * 新判据一旦在某个输入组合上偏离，风险判定就会静默改变。</p>
 */
class InferenceVerdictTest {

    private static EnterpriseInferenceResponse response(
            String modelVersion, String complianceStatus, Boolean isAnomaly) {
        return EnterpriseInferenceResponse.builder()
                .enterpriseId(1L)
                .complianceStatus(complianceStatus)
                .isAnomaly(isAnomaly)
                .riskFactors(List.of())
                .modelVersion(modelVersion)
                .build();
    }

    // ==================== 1. 降级优先 ====================

    @Test
    @DisplayName("降级模型版本（fallback / unknown / N/A / 空，含空白与大小写）→ unknown，且不判风险")
    void degradedModelVersion_isUnknown() {
        for (String degraded : List.of("fallback", "unknown", "N/A", "", "  ", "FallBack", " UNKNOWN ")) {
            String verdict = InferenceVerdict.of(degraded, "non_compliant", true);
            assertEquals(InferenceVerdict.UNKNOWN, verdict,
                    "降级模型版本 '" + degraded + "' 必须判 unknown");
            assertFalse(InferenceVerdict.isRisk(verdict),
                    "降级不得产生风险结论（否则熔断会把所有企业判成风险）");
            assertNull(InferenceVerdict.severity(verdict), "unknown 没有严重级");
        }
    }

    @Test
    @DisplayName("优先级：non_compliant + modelVersion=fallback → unknown（降级压过一切，不得判 CRITICAL）")
    void degradedOverridesNonCompliant() {
        String verdict = InferenceVerdict.of("fallback", "non_compliant", true);
        assertEquals(InferenceVerdict.UNKNOWN, verdict);
        assertNull(InferenceVerdict.severity(verdict));
    }

    @Test
    @DisplayName("modelVersion 为 null → unknown（与既有集合比较语义一致）")
    void nullModelVersion_isUnknown() {
        assertEquals(InferenceVerdict.UNKNOWN, InferenceVerdict.of(null, "at_risk", true));
    }

    // ==================== 2/3. 明确风险分类 ====================

    @Test
    @DisplayName("non_compliant（isAnomaly 任意）→ non_compliant / 风险 / CRITICAL")
    void nonCompliant_isCritical() {
        for (Boolean anomaly : new Boolean[] {true, false, null}) {
            String verdict = InferenceVerdict.of("1.0.0", "non_compliant", anomaly);
            assertEquals(InferenceVerdict.NON_COMPLIANT, verdict);
            assertTrue(InferenceVerdict.isRisk(verdict));
            assertEquals(RegulatoryFinding.SEVERITY_CRITICAL, InferenceVerdict.severity(verdict));
        }
    }

    @Test
    @DisplayName("at_risk（isAnomaly 任意）→ at_risk / 风险 / HIGH")
    void atRisk_isHigh() {
        for (Boolean anomaly : new Boolean[] {true, false, null}) {
            String verdict = InferenceVerdict.of("1.0.0", "at_risk", anomaly);
            assertEquals(InferenceVerdict.AT_RISK, verdict);
            assertTrue(InferenceVerdict.isRisk(verdict));
            assertEquals(RegulatoryFinding.SEVERITY_HIGH, InferenceVerdict.severity(verdict));
        }
    }

    // ==================== 4. G-12-3 核心场景 ====================

    @Test
    @DisplayName("compliant 且 isAnomaly=true → anomalous / 风险 / MEDIUM（G-12-3 核心场景）")
    void compliantButAnomalous_isAnomalous() {
        String verdict = InferenceVerdict.of("1.0.0", "compliant", true);
        assertEquals(InferenceVerdict.ANOMALOUS, verdict,
                "分类合规但排放模式异常必须是一个显式状态，而不是两个互相矛盾的字段");
        assertTrue(InferenceVerdict.isRisk(verdict));
        assertEquals(RegulatoryFinding.SEVERITY_MEDIUM, InferenceVerdict.severity(verdict));
    }

    // ==================== 5. 真正合规 ====================

    @Test
    @DisplayName("compliant 且 isAnomaly 为 false 或 null → compliant / 非风险 / 无严重级")
    void compliantWithoutAnomaly_isCompliant() {
        for (Boolean anomaly : new Boolean[] {false, null}) {
            String verdict = InferenceVerdict.of("1.0.0", "compliant", anomaly);
            assertEquals(InferenceVerdict.COMPLIANT, verdict);
            assertFalse(InferenceVerdict.isRisk(verdict));
            assertNull(InferenceVerdict.severity(verdict));
        }
    }

    // ==================== 6. 无结论 ====================

    @Test
    @DisplayName("status 为 null 或空 且 isAnomaly 为 false/null → unknown（无有效分类也无异常信号）")
    void emptyStatusWithoutAnomaly_isUnknown() {
        for (String status : new String[] {null, "", "   "}) {
            for (Boolean anomaly : new Boolean[] {false, null}) {
                String verdict = InferenceVerdict.of("1.0.0", status, anomaly);
                assertEquals(InferenceVerdict.UNKNOWN, verdict,
                        "既无有效分类、也无异常信号时不给结论");
                assertFalse(InferenceVerdict.isRisk(verdict));
            }
        }
    }

    // ==================== 7/8. 等价性硬约束 ====================

    @Test
    @DisplayName("status 为空/null 但 isAnomaly=true → anomalous（不得因 status 缺失吞掉异常证据）")
    void emptyStatusWithAnomaly_isAnomalous() {
        for (String status : new String[] {null, "", "   "}) {
            String verdict = InferenceVerdict.of("1.0.0", status, true);
            assertEquals(InferenceVerdict.ANOMALOUS, verdict,
                    "既有实现 risky = anomaly || ... 本就命中此组合，新判据必须等价");
            assertTrue(InferenceVerdict.isRisk(verdict));
            assertEquals(RegulatoryFinding.SEVERITY_MEDIUM, InferenceVerdict.severity(verdict));
        }
    }

    @Test
    @DisplayName("非法 status（unknown）+ isAnomaly=true → anomalous（非法分类不得提前短路成 unknown）")
    void unknownStatusWithAnomaly_isAnomalous() {
        String verdict = InferenceVerdict.of("1.0.0", "unknown", true);
        assertEquals(InferenceVerdict.ANOMALOUS, verdict,
                "若把非法 status 提前短路成 unknown，会丢掉一条独立的异常证据");
        assertTrue(InferenceVerdict.isRisk(verdict));
    }

    @Test
    @DisplayName("非法 status（unknown / 任意值）+ isAnomaly 非 true → unknown")
    void unknownStatusWithoutAnomaly_isUnknown() {
        for (String status : new String[] {"unknown", "whatever"}) {
            assertEquals(InferenceVerdict.UNKNOWN,
                    InferenceVerdict.of("1.0.0", status, null));
        }
    }

    // ==================== 9. 归一化 ====================

    @Test
    @DisplayName("status 大小写与首尾空白归一后按口径表判定")
    void statusIsNormalized() {
        assertEquals(InferenceVerdict.AT_RISK, InferenceVerdict.of("1.0.0", " At_Risk ", false));
        assertEquals(InferenceVerdict.NON_COMPLIANT, InferenceVerdict.of("1.0.0", "NON_COMPLIANT", false));
        assertEquals(InferenceVerdict.COMPLIANT, InferenceVerdict.of("1.0.0", " Compliant ", false));
    }

    // ==================== 10. 数据不全（结果真实性） ====================

    /**
     * 回归：关键特征多数取默认值（dataCompleteness=partial）时，模型仍会输出
     * at_risk / non_compliant，但那是常量推出来的结论。verdict 必须收口为 unknown，
     * 否则「几乎没有数据的企业」会拿到 CRITICAL 级线索，与真实数据算出的结论同形。
     */
    @Test
    @DisplayName("数据不全优先于一切：partial 时即使 non_compliant 也判 unknown，且不判风险")
    void partialData_overridesEveryModelSignal() {
        for (String completeness : new String[] {"partial", "PARTIAL", " Partial "}) {
            String verdict = InferenceVerdict.of("1.0.0", "non_compliant", true, completeness);
            assertEquals(InferenceVerdict.UNKNOWN, verdict,
                    "dataCompleteness=" + completeness + " 时不得给出任何等级");
            assertFalse(InferenceVerdict.isRisk(verdict), "数据不全不得落线索");
            assertNull(InferenceVerdict.severity(verdict));
        }
    }

    @Test
    @DisplayName("complete / null（旧后端）不改变既有口径")
    void completeData_keepsOriginalVerdict() {
        assertEquals(InferenceVerdict.NON_COMPLIANT,
                InferenceVerdict.of("1.0.0", "non_compliant", false, "complete"));
        assertEquals(InferenceVerdict.NON_COMPLIANT,
                InferenceVerdict.of("1.0.0", "non_compliant", false, null));
        assertEquals(InferenceVerdict.AT_RISK,
                InferenceVerdict.of("1.0.0", "at_risk", false, "COMPLETE"));
    }

    // ==================== 便捷重载 ====================

    @Test
    @DisplayName("of(EnterpriseInferenceResponse)：null 响应 → unknown，否则与三参重载一致")
    void ofResponseOverload() {
        assertEquals(InferenceVerdict.UNKNOWN, InferenceVerdict.of((EnterpriseInferenceResponse) null));
        assertEquals(InferenceVerdict.ANOMALOUS,
                InferenceVerdict.of(response("1.0.0", "compliant", true)));
        assertEquals(InferenceVerdict.UNKNOWN,
                InferenceVerdict.of(response("fallback", "unknown", null)));
    }
}
