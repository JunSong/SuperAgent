package com.superagent.plugin.api;

import java.util.List;

/** Review perspectives a plugin brings for any work type's review step. */
public interface ReviewerProvider {

    List<Reviewer> reviewers();
}
