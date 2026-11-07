package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 企业工作台「待办事项」计数响应。
 *
 * <p>口径为 {@code ReportStatusEnum.isSubmittable()}（草稿 + 被驳回），
 * 即「需要企业自己做点什么的报告」（D-16-02）。</p>
 *
 * <p><b>为什么把草稿与驳回拆开</b>：只有一个总数时，用户点进筛选视图会困惑——
 * 「3 件待办」里哪几件是要写新的、哪几件是被打回要改的，动作完全不同。
 * 拆分后卡片上直接写「草稿 2 · 驳回 1」，用户知道接下来是起草还是修订。</p>
 *
 * <p>{@code count} 恒等于 {@code draftCount + rejectedCount}——服务层用加法得出，
 * 不做第三次查询（D-16-02：「待办 = 草稿 + 驳回」在代码里字面可见）。</p>
 *
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MyTodoCountResponse {

    /** 待办总数 = 草稿数 + 被驳回数 */
    private long count;

    /** 草稿数量（status = DRAFT） */
    private long draftCount;

    /** 被驳回数量（status = REJECTED，需修改后重提） */
    private long rejectedCount;
}
