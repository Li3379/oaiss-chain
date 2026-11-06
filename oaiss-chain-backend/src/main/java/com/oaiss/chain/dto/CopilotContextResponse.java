package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * AI 智囊上下文卡片响应。
 *
 * <p>服务端按 {@code {page, entityType, entityId}} 解析实体、校验归属后返回
 * <b>裁剪过的</b>摘要。浏览器只拿到展示上下文所需的标量，
 * 不返回实体对象或原始 JSON 大字段——越权者连「存在且不属于你」以外的信息都拿不到。</p>
 *
 * <p>{@code capabilities} 由 {@link com.oaiss.chain.constant.AiCapabilityMatrix}
 * 按当前用户角色派生，前端据此决定显示哪些能力入口。</p>
 *
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CopilotContextResponse {

    /** 唤起上下文的前端页面标识（仅回填，不参与授权判定） */
    private String page;

    /** 实体类型：REPORT / TRADE / AUCTION_ORDER / CARBON_NEUTRAL_PROJECT / TRADE_AUDIT / ENTERPRISE */
    private String entityType;

    /** 实体主键 */
    private Long entityId;

    /** 卡片标题（取实体可读名称，空则回退到编号） */
    private String label;

    /** 状态码 */
    private Integer statusCode;

    /** 状态文案 */
    private String statusText;

    /** 当前用户在该实体上可用的 AI 能力（枚举名列表） */
    private List<String> capabilities;

    /** 服务端摘要：值仅限标量（String / Integer / Long / BigDecimal / Boolean） */
    private Map<String, Object> summary;
}
