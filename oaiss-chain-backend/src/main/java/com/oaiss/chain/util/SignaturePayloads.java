package com.oaiss.chain.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.entity.CarbonReport;

import java.math.BigDecimal;

/**
 * 碳报告签名/验签载荷的唯一实现（D-19-01 / D-19-02）。
 *
 * <p><b>为什么必须只有一份实现：</b>签名与验签必须对同一份字节串做哈希。只要两条路径
 * 各自拼一次载荷，「签的时候带产量、验的时候不带」这类不对称就会出现，而且症状是
 * 「每一份新报告都验签失败」——看起来像数据问题，不像代码问题。历史回填工具
 * （{@code tools.SignatureKeyBackfill}）也调这里，否则回填会以「算出来的载荷和
 * 签的不一样」全军覆没。</p>
 *
 * <p><b>为什么不能只签 {@code emissionData}：</b>配额发放依赖发电量与机组类型
 * （配额 = 发电量 × 基准值，机组类型决定查哪一行基准值）。它们不在签名范围内，
 * 意味着「签名有效」只证明排放明细没被改，不证明配额依据没被改——篡改产量的人
 * 只要不碰 emissionData，验签照样通过。</p>
 *
 * <p><b>为什么要有旧格式回退：</b>改成新载荷会让全部存量签名失效。存量报告在
 * V25 之前没有 {@code output_quantity} 与 {@code unit_type}，因此按「有没有配额依据」分流：
 * <ul>
 *   <li>有产量或机组类型 → 新载荷（JSON，字段有序，确定性强）</li>
 *   <li>两者都没有 → 旧载荷（就是 emissionData 原文），存量签名继续有效</li>
 * </ul>
 *
 * <p><b>为什么 {@code dataSource} 也要进载荷（D-19-01 / REQ-S1-04）：</b>
 * 数据来源声明（实测 / 官方缺省值 / 第三方核查）决定「这份数据凭什么可信」，
 * 而 {@code emissionData} 本身虽然被整体签进去，但它的<b>形状</b>不属于本次签名契约的一部分：
 * 只要有人把 {@code dataSource} 从对象里删掉、或改掉凭证编号，验签就会在「无法证明来源」的报告上
 * 依然通过。把它作为独立段追加，等于把「来源声明存在且是这份」也纳入签名覆盖范围。
 *
 * <p><b>为什么必须是「三字段全空才回退」而不是「有任一字段就包裹」：</b>
 * 这是本类唯一不可逆的约束（D-19-02）。存量报告的 {@code output_quantity} /
 * {@code unit_type} 为 NULL、也从未有过 {@code dataSource}，它们必须继续命中「原样返回」，
 * 否则全库签名当场失效且不可恢复。反过来，只要 report 带了任一配额依据或来源声明，
 * 就必须包裹——「有产量但没来源」同样不能退回旧格式，否则产量重新落到签名之外。
 *
 * <p><b>改动禁区（评审判据）：</b>前三段的相对顺序、字段名、数字格式都不能动；
 * 第四段（dataSource）只能追加在末尾。任何「顺手整理」都会让全部存量签名失效。
 *
 * @author OAISS Team
 */
public final class SignaturePayloads {

    private SignaturePayloads() {
    }

    /**
     * 构造签名/验签载荷。签名、验签、历史回填三条路径都必须调这一个方法。
     *
     * @param report       报告（只读 {@code emissionData} / {@code outputQuantity} / {@code unitType}）
     * @param objectMapper 用于解析 emissionData 里的 dataSource 节点
     * @return 载荷字符串；{@code emissionData} 为 null 时可能返回 null
     */
    public static String build(CarbonReport report, ObjectMapper objectMapper) {
        String emissionData = report.getEmissionData();
        BigDecimal outputQuantity = report.getOutputQuantity();
        String unitType = report.getUnitType();
        JsonNode dataSource = dataSourceNode(emissionData, objectMapper);

        if (outputQuantity == null && (unitType == null || unitType.isBlank()) && dataSource == null) {
            return emissionData;
        }

        // 手写 JSON 而不是用 ObjectMapper 序列化一个 Map：
        // Map 的键顺序不保证稳定，序列化结果一变签名就失效，且这种失效难以复现。
        StringBuilder sb = new StringBuilder(emissionData == null ? 0 : emissionData.length() + 80);
        sb.append("{\"emissionData\":");
        // emissionData 本身已是 JSON 对象，作为值嵌入时直接原样拼接，不二次转义。
        sb.append(emissionData == null ? "null" : emissionData);
        sb.append(",\"outputQuantity\":");
        sb.append(outputQuantity == null ? "null" : outputQuantity.stripTrailingZeros().toPlainString());
        sb.append(",\"unitType\":");
        sb.append(unitType == null || unitType.isBlank() ? "null" : "\"" + unitType + "\"");
        // 第四段只能追加在末尾：前三段的相对顺序一旦变动，全部存量签名失效（D-19-02）。
        if (dataSource != null) {
            sb.append(",\"dataSource\":");
            // JsonNode.toString() 保留字段与顺序，且对同一输入是确定性的。
            sb.append(dataSource.toString());
        }
        sb.append('}');
        return sb.toString();
    }

    /**
     * 从 {@code emissionData} 中解出有效的 {@code dataSource} 节点。
     *
     * <p><b>为什么解析失败要返回 null 而不是抛异常：</b>本方法同时服务于签名与<b>验签</b>
     * 两条路径。若脏载荷在验签路径上抛异常，一份历史报告就会从「签名无效」变成
     * 「查询详情报错」，审核员连看都看不到（T-19-03）。返回 null 等价于「未声明来源」，
     * 退化为旧格式。</p>
     *
     * <p><b>为什么 {@code type} 空白就视为未声明：</b>{@code dataSource} 的可信判据全在
     * {@code type} 这个固定枚举上（D-19-01）。只有凭证号而没有来源类型的对象不是一个可判定的声明，
     * 放进签名载荷只会让载荷无谓变化而不增加任何可验证信息（T-19-02）。</p>
     *
     * @param emissionData 载荷原文，可为 null/空白/非法 JSON
     * @param objectMapper JSON 解析器
     * @return 形如 {@code {"type":"METERED",...}} 的对象节点；不满足条件时返回 null
     */
    public static JsonNode dataSourceNode(String emissionData, ObjectMapper objectMapper) {
        if (emissionData == null || emissionData.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(emissionData);
        } catch (Exception e) {
            // 验签路径绝不能因为脏载荷抛异常——降级为「未声明来源」。
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode dataSource = root.get("dataSource");
        if (dataSource == null || !dataSource.isObject()) {
            return null;
        }
        String type = dataSource.path("type").asText(null);
        if (type == null || type.isBlank()) {
            return null;
        }
        return dataSource;
    }
}
