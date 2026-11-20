package com.oaiss.chain.dto;

import java.util.List;

/**
 * 模板导入的单条逐单元格校验错误。
 *
 * <p>后端只返回机器可读的 {@code errorCode}、期望值 {@code expected} 与可选参数，
 * 中文文案由前端 {@code carbonTemplate.*} / {@code importTemplate.*} 的 i18n 映射生成。
 * 后端不拼接中文句子，避免文案绕过 zh-CN / en-US 的镜像门禁。</p>
 *
 * @param row       错误的 Excel 行号（1-based，与界面一致）
 * @param column    中文列名（来自 {@code TemplateFieldRegistry}，定位辅助）
 * @param cell      Excel 原生单元格地址，如 {@code "C5"}
 * @param errorCode 八个错误码之一：{@code import.required} / {@code import.notNumber} /
 *                  {@code import.belowMin} / {@code import.aboveMax} / {@code import.notInteger} /
 *                  {@code import.noDataRows} / {@code import.magnitudeOutOfRange} /
 *                  {@code import.allParametersBlank}（元数据齐全但核算参数全空）
 * @param expected  期望值或取值范围（人读文本，如 {@code ">= 0"} / {@code "0 ~ 1"}）
 * @param args      前端文案插值参数（可为 {@code null}，紧凑构造器统一转空列表）
 * @author OAISS Team
 */
public record ImportErrorItem(
        int row,
        String column,
        String cell,
        String errorCode,
        String expected,
        List<String> args) {

    public ImportErrorItem {
        args = args == null ? List.of() : List.copyOf(args);
    }
}