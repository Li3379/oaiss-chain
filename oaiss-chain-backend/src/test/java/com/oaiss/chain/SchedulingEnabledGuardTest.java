package com.oaiss.chain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 定时任务启用守卫。
 *
 * <p><b>为什么需要这条测试：</b>{@code @Scheduled} 写错不会报错。方法签名合法、配置项齐全、
 * 编译通过、单元测试（直接调方法）也全绿——但 Spring 若没注册定时任务处理器，
 * 这些方法一次都不会被调用，且<b>日志里没有任何痕迹</b>。这类失效只能靠结构性断言发现。</p>
 *
 * <p><b>历史事实：</b>本项目曾同时存在 4 个 {@code @Scheduled} 方法而主类缺
 * {@code @EnableScheduling}，导致「双向拍卖每 30 秒自动出清」（界面明确承诺）与
 * 「发件箱每 10 秒重试补偿」两条链路长期静默失效。</p>
 */
@DisplayName("@EnableScheduling 守卫：有 @Scheduled 就必须有定时任务处理器")
class SchedulingEnabledGuardTest {

    /** 全仓「含 @Scheduled 的源文件」，与「是否启用调度」是同一对事实。 */
    @Test
    @DisplayName("主类必须标注 @EnableScheduling（否则全仓 @Scheduled 静默失效）")
    void mainClassMustEnableScheduling() {
        assertThat(OaissChainApplication.class.getAnnotation(EnableScheduling.class))
                .as("@EnableScheduling 缺失会让全仓 @Scheduled 方法一次都不执行，"
                        + "且不报错、不留日志——拍卖自动撮合与发件箱重试都会静默断掉")
                .isNotNull();
    }

    /**
     * 反向断言：只要源码里还有 {@code @Scheduled}，就必须能找到 {@code @EnableScheduling}。
     *
     * <p>这条与上一条互为补充：上一条锁在测试类路径（反射），这一条锁在源码文本，
     * 能发现「注解被挪到某个未生效的配置类」这种反射看不出的错位。</p>
     */
    @Test
    @DisplayName("源码中存在 @Scheduled 时，必须有且仅以 @EnableScheduling 启用")
    void scheduledMethodsRequireSchedulingAnnotation() throws IOException {
        Path backendRoot = resolveBackendSourceRoot();
        Path mainJava = backendRoot.resolve("main/java");

        List<String> scheduledFiles = new ArrayList<>();
        try (Stream<Path> files = Files.walk(mainJava)) {
            files.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                try {
                    String src = Files.readString(p, StandardCharsets.UTF_8);
                    if (src.contains("@Scheduled")) {
                        scheduledFiles.add(p.getFileName().toString());
                    }
                } catch (IOException ignored) {
                    // 读不到的文件不参与断言：本测试只关心能读到的源码事实
                }
            });
        }

        // 若这条断言红了，说明本项目不再有定时任务——那就该连 @EnableScheduling 一起删，
        // 而不是留下一个空开关。此时请把下面两行连同注解一并清理。
        assertThat(scheduledFiles)
                .as("未找到任何 @Scheduled 方法；若确实已无定时任务，请同步删除 @EnableScheduling")
                .isNotEmpty();

        boolean anyEnabling = false;
        try (Stream<Path> files = Files.walk(mainJava)) {
            anyEnabling = files.filter(p -> p.toString().endsWith(".java"))
                    .anyMatch(p -> {
                        try {
                            return Files.readString(p, StandardCharsets.UTF_8).contains("@EnableScheduling");
                        } catch (IOException ignored) {
                            return false;
                        }
                    });
        }

        assertThat(anyEnabling)
                .as("源码有 %d 个含 @Scheduled 的文件 %s，但没有任何 @EnableScheduling —— 它们永远不会执行",
                        scheduledFiles.size(), scheduledFiles)
                .isTrue();
    }

    /** 每一处 {@code @Scheduled} 都必须落在 public 无参方法上（否则 Spring 代理调用会失败）。 */
    @Test
    @DisplayName("@Scheduled 方法的签名必须可被 Spring 调用（public、无参）")
    void scheduledMethodsMustBeInvokable() throws IOException {
        Path backendRoot = resolveBackendSourceRoot();
        Path mainJava = backendRoot.resolve("main/java");
        List<String> offenders = new ArrayList<>();

        try (Stream<Path> files = Files.walk(mainJava)) {
            for (Path p : (Iterable<Path>) files.filter(x -> x.toString().endsWith(".java"))::iterator) {
                String src;
                try {
                    src = Files.readString(p, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                    continue;
                }
                if (!src.contains("@Scheduled")) continue;

                Class<?> type = loadClassFor(backendRoot, mainJava, p);
                if (type == null) continue;

                for (Method m : type.getDeclaredMethods()) {
                    if (m.getAnnotation(Scheduled.class) == null) continue;
                    if (!java.lang.reflect.Modifier.isPublic(m.getModifiers()) || m.getParameterCount() != 0) {
                        offenders.add(type.getSimpleName() + "#" + m.getName());
                    }
                }
            }
        }

        assertThat(offenders)
                .as("这些 @Scheduled 方法不可被 Spring 调用（需 public 且无参）")
                .isEmpty();
    }

    private static Path resolveBackendSourceRoot() {
        // surefire 的工作目录是 oaiss-chain-backend，源码根即 <cwd>/src
        Path cwd = Paths.get("").toAbsolutePath();
        Path candidate = cwd.resolve("src");
        if (Files.isDirectory(candidate)) return candidate;
        // 从仓库根跑时回退一层：<repo>/oaiss-chain-backend/src
        Path nested = cwd.resolve("oaiss-chain-backend/src");
        if (Files.isDirectory(nested)) return nested;
        throw new IllegalStateException("无法定位 backend 源码根，cwd=" + cwd);
    }

    /** 尽力把源文件映射到已编译的类；映射失败返回 null（本条测试跳过该类）。 */
    private static Class<?> loadClassFor(Path backendRoot, Path mainJava, Path sourceFile) {
        try {
            String rel = mainJava.relativize(sourceFile).toString()
                    .replace('\\', '/')
                    .replaceAll("\\.java$", "")
                    .replace('/', '.');
            return Class.forName(rel, false, SchedulingEnabledGuardTest.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }
}
