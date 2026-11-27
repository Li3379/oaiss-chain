package com.oaiss.chain.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 构造器歧义守卫：防止「Lombok 生成构造器 + 手写构造器并存且两者都无 @Autowired」
 * 导致 Spring 无法判定注入入口、回退寻找无参构造并抛
 * {@code No default constructor found} 的启动失败。
 *
 * <p><b>为什么需要这条守卫</b>：2026-11-25 在本仓库真实发生过——{@code DoubleAuctionService}
 * 上同时有 {@code @RequiredArgsConstructor}（Lombok 生成的 16 参构造器）与一个手写的
 * 「向后兼容构造器」，两者都没有 {@code @Autowired}。Spring 无法选择，启动直接崩溃，
 * 表现为 {@code start-all --with-fabric} 报告「Backend did not become healthy within
 * 120 seconds」。这个缺陷的特点是：<b>编译通过、单元测试通过、只有真正启动才暴露</b>，
 * 且报错信息（{@code No default constructor found}）指向一个根本不存在的构造器，
 * 极易被误判为「旧进程占用端口」。</p>
 *
 * <p>守卫规则：被 Spring 扫描的组件，若存在多个 public 构造器，则必须有且仅有一个
 * 标了 {@code @Autowired}（或存在无参构造，Spring 可安全回退）。</p>
 */
@DisplayName("构造器歧义守卫（Spring 注入入口唯一性）")
class BeanConstructorAmbiguityGuardTest {

    private static final String BASE_PACKAGE = "com.oaiss.chain";

    @Test
    @DisplayName("每个 Spring Bean 的注入构造器必须是唯一可判定的")
    void everySpringBeanHasUnambiguousConstructor() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Service.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Repository.class));

        List<String> violations = new ArrayList<>();
        int scanned = 0;

        for (var candidate : scanner.findCandidateComponents(BASE_PACKAGE)) {
            Class<?> type;
            try {
                type = Class.forName(candidate.getBeanClassName());
            } catch (ClassNotFoundException | NoClassDefFoundError e) {
                // 扫描到但不在当前 classpath 可加载范围内的类跳过（不影响守卫结论）
                continue;
            }
            if (type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
                continue;
            }
            scanned++;

            Constructor<?>[] publicCtors = type.getConstructors();
            if (publicCtors.length <= 1) {
                continue;
            }

            boolean hasAutowired = false;
            boolean hasNoArg = false;
            for (Constructor<?> ctor : publicCtors) {
                if (ctor.getParameterCount() == 0) {
                    hasNoArg = true;
                }
                if (ctor.isAnnotationPresent(Autowired.class)) {
                    hasAutowired = true;
                }
            }

            if (!hasAutowired && !hasNoArg) {
                violations.add(type.getName() + " 有 " + publicCtors.length
                        + " 个 public 构造器，但无一个标 @Autowired，也无无参构造"
                        + " → Spring 将抛 'No default constructor found'（启动失败）");
            }
        }

        assertTrue(scanned > 0, "守卫未扫描到任何组件，说明扫描配置失效（假绿）");
        assertTrue(violations.isEmpty(),
                "发现构造器歧义的 Spring Bean（会导致后端启动失败）：\n  - "
                        + String.join("\n  - ", violations));
    }
}
