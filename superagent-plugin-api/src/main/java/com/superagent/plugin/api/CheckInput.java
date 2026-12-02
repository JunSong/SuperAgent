package com.superagent.plugin.api;

import com.superagent.core.writing.StyleLexicon;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/**
 * What a document check reads: the work type and the step's own requirements, the document, the author's notes and
 * evidence log, whether a file it names exists, the repository it may point into, the company's word list.
 * {@code investigates}: the work type keeps an evidence log; {@code repoRequired}: it must read a repository.
 */
public record CheckInput(String workType, String document, String notes, Predicate<String> fileExists,
                         List<Evidence> evidence, Path repoRoot, List<List<String>> sections, List<String> standards,
                         boolean investigates, boolean repoRequired, StyleLexicon lexicon) {
}
