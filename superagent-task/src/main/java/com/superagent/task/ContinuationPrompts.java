package com.superagent.task;

import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;

import java.util.List;

/** What a follow-up task starts from: the task it carries on and, briefly, the ones before that. */
final class ContinuationPrompts {

    /** A task it carries on from: {@code output} its final reply, {@code error} why it failed. */
    record Result(Task task, String output, String error) {
    }

    static String carryOn(List<Result> chain) {
        if (chain.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("## 前情：这个任务接着之前的工作做\n不要从头再来：在下面已有结论的基础上继续，用到时直接引用。\n");
        for (int i = chain.size() - 1; i >= 0; i--) {
            Result r = chain.get(i);
            boolean latest = i == 0;
            sb.append("\n### ").append(latest ? "上一次" : "更早").append("：").append(r.task().title()).append("（")
                    .append(state(r.task().status())).append("）\n");
            if (latest && r.task().workspaceDir() != null) {
                sb.append("它的工作目录：").append(r.task().workspaceDir()).append("（需要时可以读里面的文件）\n");
            }
            String out = r.output() == null || r.output().isBlank() ? "（没有结论）" : r.output();
            sb.append(clip(out, latest ? 10_000 : 1_200)).append('\n');
        }
        return sb.append("\n---\n\n").toString();
    }

    private static String state(TaskStatus s) {
        return switch (s) {
            case DONE -> "完成";
            case ERROR -> "失败";
            case STOPPED -> "已停止";
            case DELETED -> "已删除";
            default -> "未结束";
        };
    }

    private static String clip(String s, int max) {
        String t = s.strip();
        return t.length() <= max ? t : t.substring(0, max) + "\n…（后面还有 " + (t.length() - max) + " 字，已截断）";
    }

    private ContinuationPrompts() {
    }
}
