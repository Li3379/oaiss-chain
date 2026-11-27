package com.oaiss.chain.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
@EnableAsync
public class AsyncConfig {
    @Bean(name = "cachePreloadExecutor")
    public Executor cachePreloadExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(0);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setThreadNamePrefix("cache-preload-");
        executor.initialize();
        return executor;
    }

    /**
     * 区块链/通知异步任务线程池。
     * 被 NotificationService (@Async("blockchainExecutor")) 与
     * BlockchainEventListener 引用——缺失会导致撮合成交、P2P 通知等
     * 异步路径抛 NoSuchBeanDefinitionException。
     */
    @Bean(name = "blockchainExecutor")
    public Executor blockchainExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(200);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setThreadNamePrefix("blockchain-async-");
        executor.initialize();
        return executor;
    }

    /**
     * 审计日志异步写入线程池。
     *
     * <p><b>这个 bean 曾经缺失，导致审计整条异步链路静默失效。</b>
     * {@code AuditLogWriter.saveAsync} 标注 {@code @Async("auditLogTaskExecutor")}，
     * 但本类只定义了 cachePreload / blockchain 两个池。Spring 解析
     * {@code @Async} 时不校验限定符对应的 bean 是否存在——直到第一次调用才抛
     * {@code NoSuchBeanDefinitionException: No bean named 'auditLogTaskExecutor' available}。</p>
     *
     * <p>调用方（{@code DoubleAuctionService} 挂单/撤单、{@code AuctionMatchingScheduler}
     * 撮合落盘）都把这个异常 catch 成一行 WARN，于是表现是「业务成功、审计静默丢失」——
     * 竞拍卖卖与撮合这类最需要留痕的动作反而没有审计记录。</p>
     *
     * <p>容量取舍：审计写库是纯 DB 操作、单条耗时可忽略，因此小池 + 有界队列即可；
     * 队列满时用 {@code CallerRunsPolicy} 退化为调用线程同步写——宁可让这次请求慢一点，
     * 也不能丢弃审计。</p>
     */
    @Bean(name = "auditLogTaskExecutor")
    public Executor auditLogTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(500);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setThreadNamePrefix("audit-log-");
        executor.initialize();
        return executor;
    }
}
