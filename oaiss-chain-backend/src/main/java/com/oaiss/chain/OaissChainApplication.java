package com.oaiss.chain;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 双碳链动系统——基于区块链的可信碳核算与交易平台
 * OAISS Chain Backend Application
 *
 * <p><b>@EnableScheduling 是承重注解，不得删除。</b>没有它 Spring 不注册
 * 定时任务处理器，全仓 4 个 {@code @Scheduled} 方法会静默失效（写过、配置也对、日志无痕）：</p>
 * <ul>
 *   <li>{@code AuctionMatchingScheduler} — 双向拍卖每 30 秒自动出清。
 *       界面明写「无需人工操作，系统按周期集中撮合」；缺了它企业挂单后只能等管理员手动撮合。</li>
 *   <li>{@code OutboxService.scheduleRetryPendingMessages} — 每 10 秒扫描未上链/待重试的发件箱。
 *       缺了它，上链失败的补偿链路整条断掉。</li>
 *   <li>{@code BusinessMetricsCollector} — 业务指标采集。</li>
 *   <li>{@code RegulatoryInspectionScheduler} — 监管巡检。</li>
 * </ul>
 *
 * @author OAISS Team
 * @version 1.0.0
 */
@SpringBootApplication(exclude = RedisRepositoriesAutoConfiguration.class)
@EnableCaching
@EnableScheduling
public class OaissChainApplication {

    public static void main(String[] args) {
        SpringApplication.run(OaissChainApplication.class, args);
    }
}
