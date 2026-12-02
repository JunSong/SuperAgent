package com.superagent.plugin.api;

/**
 * What a task was set up with besides its title and brief: a code location and how to deliver ({@code repo},
 * {@code branch}, {@code delivery}: the flows that work in a repository read them), and the work type it runs.
 */
public record TaskParams(String repo, String branch, String delivery, String workType, String size) {

    public TaskParams(String repo, String branch, String delivery, String workType) {
        this(repo, branch, delivery, workType, null);
    }
}
