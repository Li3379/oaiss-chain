package com.oaiss.chain.excel;

import com.oaiss.chain.dto.ImportErrorItem;

import java.util.ArrayList;
import java.util.List;

/**
 * 模板导入错误收集器：明细封顶 50 条，总数独立累计（D-05）。
 *
 * <p><b>上限只影响列表长度，不影响 {@link #totalErrors()}。</b>
 * 页面文案「共 N 条，已显示前 50 条」依赖这个不对称：{@code truncated()} 为
 * {@code totalErrors > items().size()}，而不是「是否触达上限」。</p>
 *
 * <p>解析器绝不「遇到第一个错误就抛异常」——企业需要一次看到所有要改的单元格，
 * 否则就是「改一条、传一次、再改一条」的循环。</p>
 *
 * @author OAISS Team
 */
public final class ImportErrorCollector {

    /** 单次导入最多返回的错误明细条数（D-05）。 */
    public static final int MAX_ERRORS = 50;

    private final List<ImportErrorItem> items = new ArrayList<>();
    private int total;

    /**
     * 追加一条错误。
     *
     * <p>无论是否超出明细上限，{@code total} 都先自增；只有未达上限时才追加到列表。</p>
     *
     * @param row       错误的 Excel 行号（1-based）
     * @param column    中文列名
     * @param cell      Excel 原生单元格地址
     * @param errorCode 错误码
     * @param expected  期望值或取值范围
     * @param args      前端文案插值参数（可为 {@code null}）
     */
    public void add(int row, String column, String cell, String errorCode, String expected, String... args) {
        total++;
        if (items.size() < MAX_ERRORS) {
            items.add(new ImportErrorItem(row, column, cell, errorCode, expected,
                    args == null ? List.of() : List.of(args)));
        }
    }

    /**
     * 返回已收集的错误明细（不可变副本，最多 {@link #MAX_ERRORS} 条）。
     */
    public List<ImportErrorItem> items() {
        return List.copyOf(items);
    }

    /**
     * 返回真实错误总数（不受 50 条明细上限截断）。
     */
    public int totalErrors() {
        return total;
    }

    /**
     * 是否因 50 条明细上限而截断。
     */
    public boolean truncated() {
        return total > items.size();
    }

    /**
     * 是否收集到任何错误。
     */
    public boolean hasErrors() {
        return total > 0;
    }
}