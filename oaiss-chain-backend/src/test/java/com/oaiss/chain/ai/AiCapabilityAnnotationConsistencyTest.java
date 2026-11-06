package com.oaiss.chain.ai;

import com.oaiss.chain.constant.AiCapabilityMatrix;
import com.oaiss.chain.constant.AiCapabilityMatrix.Capability;
import com.oaiss.chain.controller.CopilotController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 「能力矩阵 ↔ 端点 {@code @PreAuthorize}」反射一致性。
 *
 * <p>11-01 建立了矩阵作为角色→能力的单一真相源；本测试把端点上的注解也钉在同一个源上。
 * 只改一侧（例如把矩阵里的 REPORT_ANALYSIS 改成四角色、却忘了改控制器注解，
 * 或反过来）在这里就会红——{@code ai-capability-verify.mjs} 只比对两侧矩阵声明，
 * 不读 Java 注解，两层互补。</p>
 *
 * <p>不启动 Spring 上下文，{@code Class.forName} 即可，运行开销极小。</p>
 */
class AiCapabilityAnnotationConsistencyTest {

    private static final Pattern ROLE_LITERAL = Pattern.compile("'([A-Z_]+)'");

    @Test
    @DisplayName("每个能力端点的 @PreAuthorize 角色集合与矩阵逐项相等")
    void endpointsAnnotations_matchMatrix() {
        for (Map.Entry<Capability, List<String>> entry : AiCapabilityMatrix.ENDPOINTS.entrySet()) {
            Capability capability = entry.getKey();
            for (String spec : entry.getValue()) {
                Method method = resolveMethod(spec, capability);
                PreAuthorize annotation = method.getAnnotation(PreAuthorize.class);
                if (annotation == null) {
                    fail("端点 %s（能力 %s）缺少 @PreAuthorize —— 注解与矩阵必须同时改",
                            spec, capability);
                }
                Set<String> annotated = extractRoles(annotation.value());
                Set<String> expected = new LinkedHashSet<>(AiCapabilityMatrix.rolesOf(capability));
                assertThat(annotated)
                        .as("能力 %s 的端点 %s 注解角色必须与 rolesOf 相等（value=%s）",
                                capability, spec, annotation.value())
                        .isEqualTo(expected);
            }
        }
    }

    @Test
    @DisplayName("CopilotController 不再有类级 @PreAuthorize（类级+方法级并存会让读者误判来源）")
    void copilotController_hasNoClassLevelAnnotation() {
        assertThat(CopilotController.class.getAnnotation(PreAuthorize.class))
                .as("类级注解必须删除，授权来源只保留方法级")
                .isNull();
    }

    @Test
    @DisplayName("每个能力端点上的 @PreAuthorize 只出现一次（方法级唯一）")
    void endpoints_haveExactlyOnePreAuthorize() {
        for (Map.Entry<Capability, List<String>> entry : AiCapabilityMatrix.ENDPOINTS.entrySet()) {
            for (String spec : entry.getValue()) {
                Method method = resolveMethod(spec, entry.getKey());
                long count = Arrays.stream(method.getAnnotations())
                        .filter(a -> a.annotationType().equals(PreAuthorize.class))
                        .count();
                assertThat(count)
                        .as("端点 %s 的 @PreAuthorize 必须唯一", spec)
                        .isEqualTo(1);
            }
        }
    }

    @Test
    @DisplayName("矩阵共登记 7 个端点串（3 个 copilot + 3 个市场预测 + 1 个企业推断）")
    void matrix_coversSevenEndpoints() {
        int total = AiCapabilityMatrix.ENDPOINTS.values().stream().mapToInt(List::size).sum();
        assertThat(total).isEqualTo(7);
    }

    // ==================== 私有辅助 ====================

    private Method resolveMethod(String spec, Capability capability) {
        int hash = spec.indexOf('#');
        if (hash < 0) {
            fail("端点串格式应为 简单类名#方法名，实际：%s（能力 %s）", spec, capability);
        }
        String className = "com.oaiss.chain.controller." + spec.substring(0, hash);
        String methodName = spec.substring(hash + 1);
        Class<?> clazz;
        try {
            clazz = Class.forName(className);
        } catch (ClassNotFoundException e) {
            fail("能力 %s 的端点 %s 指向不存在的类 %s", capability, spec, className);
            return null;
        }
        // 按名字匹配（不按参数个数硬编码）：方法重载时取第一个同名方法
        return Arrays.stream(clazz.getDeclaredMethods())
                .filter(m -> m.getName().equals(methodName))
                .findFirst()
                .orElseGet(() -> {
                    fail("能力 %s 的端点 %s 在 %s 上找不到方法 %s",
                            capability, spec, className, methodName);
                    return null;
                });
    }

    private Set<String> extractRoles(String expression) {
        Set<String> roles = new LinkedHashSet<>();
        Matcher matcher = ROLE_LITERAL.matcher(expression);
        while (matcher.find()) {
            roles.add(matcher.group(1));
        }
        return roles;
    }
}
