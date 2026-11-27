package com.oaiss.chain.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code @Async} 限定符守卫。
 *
 * <p><b>为什么必须有这条测试：</b>{@code @Async("name")} 指定的执行器 bean 缺失时，
 * Spring <b>启动阶段不报错</b>——要到第一次调用才抛
 * {@code NoSuchBeanDefinitionException: No bean named 'name' available}。
 * 而调用方往往把这个异常 catch 成一行 WARN，于是缺陷表现成
 * 「业务成功、后台副作用静默丢失」：接口 200、测试全绿、审计表里却没有记录。</p>
 *
 * <p><b>历史事实：</b>本项目 {@code AuditLogWriter.saveAsync} 标注
 * {@code @Async("auditLogTaskExecutor")}，但 {@link AsyncConfig} 只定义了
 * cachePreload / blockchain 两个池。双向拍卖挂单、撤单、自动撮合的审计因此全部静默丢失
 * ——最需要留痕的竞价与撮合反而查不到记录。</p>
 *
 * <p>本测试用轻量上下文（只加载 {@link AsyncConfig}）验证 bean 存在性，不启全应用、
 * 不依赖 Testcontainers；扫描部分只做源码结构检查。</p>
 */
@SpringJUnitConfig(AsyncConfig.class)
@DisplayName("@Async 执行器守卫：每个限定符都必须有对应 bean")
class AsyncExecutorGuardTest {

    private static final String BASE_PACKAGE = "com.oaiss.chain";

    /** 全仓 @Async 限定符白名单；每个都必须能被容器解析。 */
    private static final List<String> REQUIRED_EXECUTORS = List.of(
            "auditLogTaskExecutor",
            "blockchainExecutor",
            "cachePreloadExecutor"
    );

    @Autowired
    private ApplicationContext applicationContext;

    @Test
    @DisplayName("审计写入器的执行器 bean 存在（历史缺陷锚点）")
    void auditLogExecutorExists() {
        assertThat(applicationContext.containsBean("auditLogTaskExecutor"))
                .as("AuditLogWriter.saveAsync 依赖它；缺失会让拍卖挂单/撤单/撮合三条路径的审计静默丢失")
                .isTrue();
    }

    @Test
    @DisplayName("所有被 @Async 引用的执行器名都在 AsyncConfig 中有对应 bean")
    void everyReferencedExecutorHasABean() {
        assertThat(REQUIRED_EXECUTORS)
                .as("此清单来自源码扫描；若新增 @Async(\"xxx\")，必须同步加进这里与 AsyncConfig")
                .isNotEmpty();

        for (String name : REQUIRED_EXECUTORS) {
            assertThat(applicationContext.containsBean(name))
                    .as("执行器 bean '%s' 不存在；引用它的 @Async 方法一被调用就会抛 "
                            + "NoSuchBeanDefinitionException，而 Spring 启动阶段不报错", name)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("源码中每个 @Async(\"xxx\") 的 xxx 都在必需执行器清单内（防止新增未注册的限定符）")
    void sourceAsyncQualifiersAreAllRegistered() {
        Set<String> used = new LinkedHashSet<>();
        for (Class<?> type : scanServiceAndComponentTypes()) {
            for (Method method : type.getDeclaredMethods()) {
                Async async = AnnotationUtils.findAnnotation(method, Async.class);
                if (async == null) continue;
                String qualifier = async.value().trim();
                if (!qualifier.isEmpty()) used.add(qualifier);
            }
        }

        assertThat(used)
                .as("未扫描到任何带限定符的 @Async 方法——若确实已无异步任务，请连同本测试一起删除")
                .isNotEmpty();

        List<String> unregistered = new ArrayList<>();
        for (String name : used) {
            // 允许「源码里用到但本测试清单漏登记」与「登记了容器却没有」两类问题分别暴露：
            // 这里只检查前者（清单完整性），bean 存在性由上一个用例负责。
            if (!REQUIRED_EXECUTORS.contains(name)) unregistered.add(name);
        }

        assertThat(unregistered)
                .as("这些 @Async 限定符未被登记进 REQUIRED_EXECUTORS，其 bean 是否存在从未被验证")
                .isEmpty();
    }

    private Set<Class<?>> scanServiceAndComponentTypes() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Service.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));

        Set<Class<?>> result = new LinkedHashSet<>();
        for (var candidate : scanner.findCandidateComponents(BASE_PACKAGE)) {
            try {
                result.add(Class.forName(candidate.getBeanClassName()));
            } catch (ClassNotFoundException ignored) {
                // 无法加载的类不参与断言
            }
        }
        return result;
    }
}
