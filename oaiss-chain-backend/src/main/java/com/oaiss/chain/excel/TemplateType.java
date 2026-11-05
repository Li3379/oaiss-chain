package com.oaiss.chain.excel;

import com.oaiss.chain.exception.CarbonException;
import lombok.Getter;

/**
 * 国标填报模板类型（GB/T 32150-2015）。
 *
 * <p>两种模板的列 key 集合天然不相交（发电有 {@code rawCoalFc}，电网没有；
 * 电网有 {@code gridEmissionFactor}，发电没有），因此上传时不存在「两边都能匹配」的歧义。</p>
 *
 * @author OAISS Team
 */
@Getter
public enum TemplateType {

    /** 发电企业：25 个国标公式参数 + 2 个元数据 + 1 个配额参数 = 28 列。 */
    POWGEN_25("发电企业碳排放核算模板（25 参数）"),

    /** 电网企业：9 个国标公式参数 + 2 个元数据 + 1 个配额参数 = 12 列。 */
    POWERGRID_9("电网企业碳排放核算模板（9 参数）");

    /** 中文描述，用于下载文件名与错误提示。 */
    private final String description;

    TemplateType(String description) {
        this.description = description;
    }

    /**
     * 按枚举名解析模板类型。
     *
     * <p>区分大小写：只接受 {@code POWGEN_25} / {@code POWERGRID_9} 逐字匹配。
     * 不做模糊匹配、不做别名映射 —— D-02 明确要求「识别不出就明确报错，绝不猜测」。</p>
     *
     * @param code 模板类型代码
     * @return 对应的模板类型
     * @throws CarbonException 未命中时抛出 DATA_FORMAT_ERROR（3003）
     */
    public static TemplateType fromCode(String code) {
        if (code != null) {
            for (TemplateType type : values()) {
                if (type.name().equals(code)) {
                    return type;
                }
            }
        }
        throw CarbonException.dataFormatError(
                "不支持模板类型: " + code + "（可选 POWGEN_25 / POWERGRID_9）");
    }
}