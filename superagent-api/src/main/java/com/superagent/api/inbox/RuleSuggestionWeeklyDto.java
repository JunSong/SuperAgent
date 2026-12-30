package com.superagent.api.inbox;

import java.time.Instant;
import java.util.List;

/** One week's corrections and the rules worth considering, ready to read or push. */
public record RuleSuggestionWeeklyDto(Instant since, Instant until, int corrections,
                                      List<RuleSuggestionDto> suggestions, String text) {
}
