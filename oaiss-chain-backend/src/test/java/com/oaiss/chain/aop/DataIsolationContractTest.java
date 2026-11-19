package com.oaiss.chain.aop;

import com.oaiss.chain.annotation.DataIsolation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code @DataIsolation} 的有效性契约。
 *
 * <p><b>背景</b>：该切面通过 {@code session.enableFilter("tenantFilter")} 生效，
 * 而 {@code @FilterDef/@Filter} 只挂在 {@code CarbonReport} 一个实体上
 * （见 {@code CarbonReport.java:17-18}）。因此在操作其它实体
 * （碳币流水、信誉分、交易、RSA 密钥对）的端点上标注该注解，
 * 除了强制要求 enterpriseId 非空之外**不起任何隔离作用**——
 * 它制造的是「已隔离」的错觉。
 *
 * <p>2026-11-19 已移除 8 处这样的无效标注。本测试锁死这一判断：
 * 任何人在非 CarbonReport 域的端点上重新加回注解，都会在这里变红。
 */
class DataIsolationContractTest {

    private static final Path CONTROLLER_DIR =
            Paths.get("src/main/java/com/oaiss/chain/controller");

    /**
     * 唯一挂了 Hibernate 租户过滤器的实体。若将来给别的实体补上
     * {@code @FilterDef}，把它加到这个集合里，并在对应控制器重新标注。
     */
    private static final Set<String> FILTERED_ENTITIES = Set.of("CarbonReport");

    /**
     * 允许标注 {@code @DataIsolation} 的控制器。
     *
     * <p>CarbonController 的报表端点确实查询 {@code CarbonReport}，过滤器真实生效，
     * 因此这些标注是有效的，必须保留。
     */
    private static final Set<String> ALLOWED_CONTROLLERS = Set.of("CarbonController.java");

    @Test
    @DisplayName("只有查询 CarbonReport 的 CarbonController 允许标注 @DataIsolation")
    void dataIsolationOnlyOnFilteredEntities() throws IOException {
        List<String> offenders = new ArrayList<>();

        try (Stream<Path> files = Files.list(CONTROLLER_DIR)) {
            List<Path> controllers = files
                    .filter(p -> p.getFileName().toString().endsWith("Controller.java"))
                    .collect(Collectors.toList());

            for (Path file : controllers) {
                String name = file.getFileName().toString();
                String source = Files.readString(file, StandardCharsets.UTF_8);
                // 只看独立成行的真实注解：javadoc 里提到 {@code @DataIsolation}
                // 属于解释性文字（如 EmissionController:149 解释为何「不用」它），
                // 按 contains 判断会把这类说明误报成违规标注。
                boolean hasRealAnnotation = source.lines()
                        .map(String::trim)
                        .anyMatch(l -> l.equals("@DataIsolation"));
                if (!hasRealAnnotation) {
                    continue;
                }
                if (!ALLOWED_CONTROLLERS.contains(name)) {
                    offenders.add(name);
                }
            }
        }

        assertThat(offenders)
                .as("这些控制器标注了 @DataIsolation，但操作的实体未挂 tenantFilter，"
                        + "注解仅强制 enterpriseId 非空、不起隔离作用。"
                        + "要么移除标注，要么先给对应实体补 @FilterDef 并更新本测试。"
                        + "当前唯一挂过滤器的实体：%s", FILTERED_ENTITIES)
                .isEmpty();
    }

    @Test
    @DisplayName("CarbonController 的报表端点仍保留 @DataIsolation（防止误删真隔离）")
    void carbonControllerKeepsDataIsolation() throws IOException {
        Path file = CONTROLLER_DIR.resolve("CarbonController.java");
        String source = Files.readString(file, StandardCharsets.UTF_8);

        long annotations = source.lines()
                .filter(l -> l.trim().equals("@DataIsolation"))
                .count();

        assertThat(annotations)
                .as("CarbonController 的报表端点依赖该注解激活租户过滤器，不能被顺手清掉")
                .isGreaterThanOrEqualTo(6);
    }

    @Test
    @DisplayName("过滤器实际挂载点仍是 CarbonReport（若迁移，必须同步本契约）")
    void tenantFilterIsDeclaredOnCarbonReportOnly() throws IOException {
        Path entityDir = Paths.get("src/main/java/com/oaiss/chain/entity");
        List<String> withFilter = new ArrayList<>();

        try (Stream<Path> files = Files.list(entityDir)) {
            for (Path file : files
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .collect(Collectors.toList())) {
                String src = Files.readString(file, StandardCharsets.UTF_8);
                if (src.contains("@FilterDef")) {
                    withFilter.add(file.getFileName().toString().replace(".java", ""));
                }
            }
        }

        assertThat(new TreeSet<>(withFilter))
                .as("租户过滤器的挂载实体集合变化时，@DataIsolation 的适用范围也要重新裁定")
                .isEqualTo(new TreeSet<>(FILTERED_ENTITIES));
    }

    @Test
    @DisplayName("@DataIsolation 注解本身仍被切面拦截（防止注解与切面脱钩）")
    void annotationIsStillInterceptedByAspect() {
        assertThat(DataIsolation.class.isAnnotation()).isTrue();

        boolean aspectPresent;
        try {
            Class<?> aspect = Class.forName("com.oaiss.chain.aop.DataIsolationAspect");
            boolean hasAround = false;
            for (Method m : aspect.getDeclaredMethods()) {
                for (var a : m.getAnnotations()) {
                    if (a.annotationType().getName().endsWith("Around")
                            && a.toString().contains("DataIsolation")) {
                        hasAround = true;
                    }
                }
            }
            aspectPresent = hasAround;
        } catch (ClassNotFoundException e) {
            aspectPresent = false;
        }

        assertThat(aspectPresent)
                .as("DataIsolationAspect 必须仍有 @Around(\"@annotation(...DataIsolation)\") 切点")
                .isTrue();
    }
}
