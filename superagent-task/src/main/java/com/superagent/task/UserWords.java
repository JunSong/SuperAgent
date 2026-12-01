package com.superagent.task;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The part of a user's message meant for one task: the whole message, or whole sentences of it. Never less than a
 * sentence (a "confirm" could otherwise be cut out of "I don't confirm"), except a clause that says which task it is
 * for ("第一个确认，第二个改成……"). {@code rest}: the other sentences, which may take a yes back.
 */
record UserWords(String text, List<String> rest) {

    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[。！？!?；;\\n])");
    private static final Pattern CLAUSE_END = Pattern.compile("[，,、]");
    /** Says which task it is for: the first, the second… */
    static final Pattern FOR_ONE = Pattern.compile("^第[一二三四五六七八九十0-9]+个.*", Pattern.DOTALL);
    private static final Pattern CONDITION = Pattern.compile("如果|要是|假如|除非|只要|等.*(再|后)|\\bif\\b|\\bunless\\b");

    static UserWords of(String message, String quote) {
        String said = message == null ? "" : message.strip();
        if (said.isEmpty()) {
            throw new IllegalArgumentException("用户这条消息没有文字，不能转给任务。");
        }
        if (quote == null || bare(quote).isEmpty() || bare(quote).equals(bare(said))) {
            return new UserWords(said, List.of());
        }
        List<String> sentences = SENTENCE_END.splitAsStream(said).map(String::strip).filter(s -> !bare(s).isEmpty()).toList();
        for (int from = 0; from < sentences.size(); from++) {
            for (int to = from + 1; to <= sentences.size(); to++) {
                if (bare(String.join("", sentences.subList(from, to))).equals(bare(quote))) {
                    List<String> rest = new ArrayList<>(sentences.subList(0, from));
                    rest.addAll(sentences.subList(to, sentences.size()));
                    return new UserWords(String.join("", sentences.subList(from, to)), rest.stream().filter(s -> !FOR_ONE.matcher(s).matches()).toList());
                }
            }
        }
        String clause = sentences.stream().filter(s -> !CONDITION.matcher(s).find()).flatMap(CLAUSE_END::splitAsStream)
                .map(String::strip).filter(c -> FOR_ONE.matcher(c).matches() && bare(c).equals(bare(quote))).findFirst().orElse(null);
        if (clause == null) {
            throw new IllegalArgumentException("quote 不是用户这条消息里的整句话。照原话引用整句，一字不差；整条消息都是说这个任务的就不要填。");
        }
        return new UserWords(clause, List.of());
    }

    private static String bare(String s) {
        return s.replaceAll("[\\s。，、！？；：,.!?;:]", "");
    }
}
