package com.exam.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.exam.entity.Paper;
import com.exam.entity.PaperQuestion;
import com.exam.mapper.PaperMapper;
import com.exam.mapper.PaperQuestionMapper;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * 试卷数据维护工具
 *
 * 修复背景：删除试卷时只删了 paper 表一行，paper_question 里的关联记录全部残留，
 * 数据库里越积越多"幽灵题目引用"，后续统计、组卷都会受影响。
 */
@Slf4j
public final class PaperMaintenance {

    private PaperMaintenance() {
    }

    /**
     * 删除试卷及其所有题目关联记录（应在调用方的事务中执行）
     */
    public static boolean deletePaperWithRelations(PaperMapper paperMapper,
                                                   PaperQuestionMapper paperQuestionMapper,
                                                   Integer paperId) {
        int removedRefs = paperQuestionMapper.delete(
                new QueryWrapper<PaperQuestion>().eq("paper_id", paperId));
        log.info("删除试卷{}，同时清理题目关联记录{}条", paperId, removedRefs);
        return paperMapper.deleteById(paperId) > 0;
    }

    /**
     * 按 paper_question 实际数据回写试卷的题目数量与总分
     * 用于修复"试卷声明12题60分、实际只有11题55分"这类数据不一致
     */
    public static void refreshPaperStats(PaperMapper paperMapper,
                                         PaperQuestionMapper paperQuestionMapper,
                                         Integer paperId) {
        List<PaperQuestion> rows = paperQuestionMapper.selectList(
                new QueryWrapper<PaperQuestion>().eq("paper_id", paperId));

        BigDecimal total = rows.stream()
                .map(PaperQuestion::getScore)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        Paper update = new Paper();
        update.setId(paperId);
        update.setQuestionCount(rows.size());
        update.setTotalScore(total);
        paperMapper.updateById(update);
    }
}
