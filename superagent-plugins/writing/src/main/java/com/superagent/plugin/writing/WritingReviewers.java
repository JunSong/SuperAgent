package com.superagent.plugin.writing;

import com.superagent.plugin.api.Reviewer;
import com.superagent.plugin.api.ReviewerProvider;
import org.springframework.stereotype.Component;

import java.util.List;

/** The perspectives a written deliverable's review can take, each in a conversation of its own. */
@Component
public class WritingReviewers implements ReviewerProvider {

    @Override
    public List<Reviewer> reviewers() {
        return List.of(
                new Reviewer(GenrePack.EDITOR, "编辑", "编辑：结构顺不顺、读者能不能读下去、有没有凑篇幅的话和套话、有没有评价文档自己的话", false, false),
                new Reviewer(GenrePack.ARCHITECT, "架构评审", "架构评审：方案和现状是否一致、备选方案是不是稻草人、风险有没有漏、技术上的说法站不站得住",
                        false, true),
                new Reviewer(GenrePack.FACT_CHECKER, "事实核查", "事实核查：文中的数字、名字、引语、因果判断有没有出处，和下面的笔记对不对得上；对不上的算不满足",
                        true, false),
                new Reviewer(GenrePack.VERIFIER, "复核", "复核：技术说法有没有证据撑着，证据编号对不对得上证据日志，对代码的说法和代码一致吗", true, true),
                new Reviewer(GenrePack.READER, "读者", "目标读者：读完能不能明白要点，哪里看不懂、哪里读不下去", false, false),
                new Reviewer(GenrePack.IMPLEMENTER, "实施者", "要照它动手或拍板的人：能不能直接开始，有哪些问题必须先问作者；挡路的问题超过 5 个算不满足",
                        false, false));
    }
}
