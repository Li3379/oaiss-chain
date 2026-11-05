package com.oaiss.chain.excel;

import com.oaiss.chain.dto.ImportErrorItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 错误容器契约：50 条明细上限只截断列表，不截断真实总数（D-05）。
 */
class ImportErrorCollectorTest {

    @Test
    @DisplayName("追加 51 条 → 明细 50 条、总数 51、truncated 为 true")
    void add_moreThanLimit_truncatesItemsButKeepsTotal() {
        ImportErrorCollector collector = new ImportErrorCollector();
        for (int i = 1; i <= 51; i++) {
            collector.add(i + 3, "原煤消耗量", "A" + (i + 3), "import.notNumber", ">= 0");
        }

        assertEquals(50, collector.items().size(), "明细必须封顶 50 条");
        assertEquals(51, collector.totalErrors(), "真实总数不能被上限截断");
        assertTrue(collector.truncated(), "totalErrors > items.size() 时必须标记截断");
        assertTrue(collector.hasErrors());
    }

    @Test
    @DisplayName("追加 3 条 → 明细 3 条、总数 3、truncated 为 false")
    void add_belowLimit_notTruncated() {
        ImportErrorCollector collector = new ImportErrorCollector();
        collector.add(4, "原煤消耗量", "A4", "import.required", ">= 0");
        collector.add(5, "原煤含碳量", "C5", "import.notNumber", "实测值（无国标推荐值）");
        collector.add(6, "核算年份", "Z6", "import.notInteger", "整数（如 2024）");

        assertEquals(3, collector.items().size());
        assertEquals(3, collector.totalErrors());
        assertFalse(collector.truncated());
        assertTrue(collector.hasErrors());
    }

    @Test
    @DisplayName("items() 返回不可变列表 → add 抛 UnsupportedOperationException")
    void items_isImmutable() {
        ImportErrorCollector collector = new ImportErrorCollector();
        collector.add(4, "原煤消耗量", "A4", "import.required", ">= 0");

        List<ImportErrorItem> snapshot = collector.items();
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.add(new ImportErrorItem(5, "原煤含碳量", "C5",
                        "import.notNumber", "实测值（无国标推荐值）", List.of())));
    }
}