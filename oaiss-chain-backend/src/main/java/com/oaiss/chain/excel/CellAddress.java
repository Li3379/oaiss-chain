package com.oaiss.chain.excel;

import org.apache.poi.ss.util.CellReference;

/**
 * Excel 原生单元格地址生成器。
 *
 * <p>唯一职责：把 POI 的 <b>0-based</b> 行/列索引转换成企业能直接照着定位的
 * Excel 界面坐标（列字母 + 1-based 行号），例如 {@code (2, 2) -> "C3"}。</p>
 *
 * <p><b>绝不手写列字母算法。</b>列字母（A..Z, AA..AZ, BA..）的进位是经典的
 * off-by-one 来源；{@link CellReference} 消费与 POI 行/列索引完全相同的
 * 0-based 空间，由 {@code formatAsString()} 负责 +1 到用户可见坐标。
 * 因此本类方法体内不做任何 ±1 算术，调用方也不要在循环里另行加减。</p>
 *
 * @author OAISS Team
 */
public final class CellAddress {

    private CellAddress() {
        // 无状态工具类，禁止实例化
    }

    /**
     * 生成 Excel 原生单元格地址。
     *
     * @param zeroBasedRow POI 行索引（0-based；0 表示 Excel 第 1 行）
     * @param zeroBasedCol POI 列索引（0-based；0 表示 Excel 第 A 列）
     * @return Excel 界面坐标，如 {@code "C3"}
     */
    public static String address(int zeroBasedRow, int zeroBasedCol) {
        return new CellReference(zeroBasedRow, zeroBasedCol).formatAsString();
    }
}