package com.oaiss.chain.constant;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI 能力矩阵 —— 「角色 → 能力」的单一真相源（D-02）。
 *
 * <p>后端方法级 {@code @PreAuthorize} 与前端能力列表都从本矩阵派生，
 * 前端镜像见 {@code oaiss-chain-frontend/src/config/aiCapabilities.ts}，
 * 两者由 {@code scripts/gates/ai-capability-verify.mjs} 在 CI 中逐项比对，
 * 只改一侧必然变红。</p>
 *
 * <p>角色字面量与 JWT 中的角色名一致（{@code JwtUserDetails.roles}），
 * 即全大写下划线形式，不带 {@code ROLE_} 前缀。</p>
 *
 * <p><b>为什么不放进 {@code enums/} 包：</b>{@code Capability} 是本类的内嵌枚举，
 * 顶层枚举会让 {@code doc-verify.mjs} 的枚举计数（硬编码 10）变红。
 * 本类放在 {@code constant/} 且不是 Spring 组件，不改变服务计数。</p>
 *
 * <p><b>映射可变性约定：</b>{@link #ROLES} 与 {@link #ENDPOINTS} 只在类初始化时写入一次，
 * 对外按只读使用；公开查询方法 {@link #rolesOf(Capability)} 与
 * {@link #capabilitiesOf(String)} 均返回不可变副本，调用方无法污染矩阵。</p>
 *
 * @author OAISS Team
 */
public final class AiCapabilityMatrix {

    private AiCapabilityMatrix() {
        // 防止实例化
    }

    /**
     * AI 能力枚举。声明顺序即 {@link #capabilitiesOf(String)} 的返回顺序，
     * 也是前端 {@code AI_CAPABILITY} 的键顺序，两侧必须一致。
     */
    public enum Capability {
        /** 政策法规与国标核算依据问答（只读知识，四角色可用） */
        POLICY_QA,
        /** 碳报告排放明细诊断（企业自查 + 审核辅助） */
        REPORT_ANALYSIS,
        /** 履约缺口诊断与采购策略建议（企业） */
        PROCUREMENT_ADVICE,
        /** 碳市场价格 / 供需 / 趋势预测（企业） */
        MARKET_FORECAST,
        /** 企业境况推断（仅监管侧：THIRD_PARTY / ADMIN，REQ-R3-08） */
        ENTERPRISE_INFERENCE
    }

    /** 全部角色，顺序固定：与前端角色枚举顺序一致。 */
    public static final List<String> ALL_ROLES = List.of("ENTERPRISE", "REVIEWER", "THIRD_PARTY", "ADMIN");

    /** 「能力 → 角色集合」。仅在 {@code static} 块中写入五条，之后只读。 */
    private static final Map<Capability, Set<String>> ROLES = new LinkedHashMap<>();

    /**
     * 「能力 → 承载端点」映射，格式固定为 {@code 简单类名#方法名}（不含包名）。
     *
     * <p>端点角色<b>不在此处重复声明</b>——{@code AiCapabilityAnnotationConsistencyTest}
     * 拿 {@link #rolesOf(Capability)} 去比对端点上的 {@code @PreAuthorize}。
     * 此处再写一份角色就会变成第三个真相源。</p>
     */
    public static final Map<Capability, List<String>> ENDPOINTS = new LinkedHashMap<>();

    static {
        ROLES.put(Capability.POLICY_QA, Set.of("ENTERPRISE", "REVIEWER", "THIRD_PARTY", "ADMIN"));
        ROLES.put(Capability.REPORT_ANALYSIS, Set.of("ENTERPRISE", "REVIEWER", "ADMIN"));
        ROLES.put(Capability.PROCUREMENT_ADVICE, Set.of("ENTERPRISE", "ADMIN"));
        ROLES.put(Capability.MARKET_FORECAST, Set.of("ENTERPRISE", "ADMIN"));
        ROLES.put(Capability.ENTERPRISE_INFERENCE, Set.of("THIRD_PARTY", "ADMIN"));

        ENDPOINTS.put(Capability.POLICY_QA, List.of("CopilotController#policyQa"));
        ENDPOINTS.put(Capability.REPORT_ANALYSIS, List.of("CopilotController#reportAnalysis"));
        ENDPOINTS.put(Capability.PROCUREMENT_ADVICE, List.of("CopilotController#procurementAdvice"));
        ENDPOINTS.put(Capability.MARKET_FORECAST, List.of(
                "MarketPredictionController#predictTrend",
                "MarketPredictionController#predictPrice",
                "MarketPredictionController#predictSupplyDemand"));
        ENDPOINTS.put(Capability.ENTERPRISE_INFERENCE, List.of("EnterpriseInferenceController#inferEnterprise"));
    }

    /**
     * 反查某个能力可被哪些角色使用。返回值不可变。
     *
     * @throws IllegalArgumentException 能力为 {@code null}
     */
    public static Set<String> rolesOf(Capability capability) {
        if (capability == null) {
            throw new IllegalArgumentException("capability must not be null");
        }
        return Set.copyOf(ROLES.getOrDefault(capability, Set.of()));
    }

    /**
     * 按枚举声明顺序反查某个角色拥有的能力。未知角色返回空列表（页面据此渲染空态），
     * 而不是抛出异常——角色来自 JWT，异常会让整个页面白屏。
     */
    public static List<Capability> capabilitiesOf(String role) {
        if (role == null) {
            return List.of();
        }
        List<Capability> granted = new ArrayList<>();
        for (Capability capability : Capability.values()) {
            if (ROLES.getOrDefault(capability, Set.of()).contains(role)) {
                granted.add(capability);
            }
        }
        return List.copyOf(granted);
    }

    /** 是否超管。ADMIN 在全部五项能力上（D-05）。 */
    public static boolean isSuperUser(String role) {
        return "ADMIN".equals(role);
    }
}
