package com.oaiss.chain.excel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 单元格地址契约：POI 的 0-based (row, col) 必须转成 Excel 界面坐标。
 *
 * <p>这些断言锁定「错误地址在地理上指向出错的那一格」——列字母进位由 POI 的
 * {@code CellReference} 保证，不允许手写算法。</p>
 */
class CellAddressTest {

    @Test
    @DisplayName("(0,0) → A1")
    void address_firstCell_isA1() {
        assertEquals("A1", CellAddress.address(0, 0));
    }

    @Test
    @DisplayName("(2,2) → C3（0-based 索引 +1 才等于界面坐标）")
    void address_thirdRowThirdColumn_isC3() {
        assertEquals("C3", CellAddress.address(2, 2));
    }

    @Test
    @DisplayName("(3,0) → A4（数据区首行）")
    void address_dataStartRow_isA4() {
        assertEquals("A4", CellAddress.address(3, 0));
    }

    @Test
    @DisplayName("(0,25) → Z1（最后一个单字母列）")
    void address_lastSingleLetterColumn_isZ1() {
        assertEquals("Z1", CellAddress.address(0, 25));
    }

    @Test
    @DisplayName("(0,26) → AA1（列字母进位）")
    void address_firstTwoLetterColumn_isAA1() {
        assertEquals("AA1", CellAddress.address(0, 26));
    }

    @Test
    @DisplayName("(3,27) → AB4（进位 + 行号）")
    void address_twoLetterColumnWithRow_isAB4() {
        assertEquals("AB4", CellAddress.address(3, 27));
    }
}