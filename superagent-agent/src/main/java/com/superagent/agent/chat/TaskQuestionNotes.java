package com.superagent.agent.chat;

/** What an agent's chat is told each turn about the tasks waiting for its user; implemented where tasks are known. */
public interface TaskQuestionNotes {

    /** What a chat does when the user answers one. */
    String RULE = "用户在对话里对正在等他回复的任务说了确认、意见或怎么处理时，用 task_reply 转给那个任务（转的是他的原话），然后用一句话告诉他已转达；"
            + "用户是在问你、和你讨论，就正常回答，不要转；有几个任务在等、分不清说的是哪个，先问；"
            + "你刚列了任务参数表时，他的「确认」是在确认那张表，不是回复任务。";

    /** Those {@code agentId} set off for {@code user}, as a section of the prompt; "" when none waits. */
    String ofAgent(String agentId, String user);
}
