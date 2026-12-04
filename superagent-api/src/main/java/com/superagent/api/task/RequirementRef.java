package com.superagent.api.task;

/** One requirement a task serves: its label (#12 or an external key), title, and where to open it ("projectId|key"). */
public record RequirementRef(String label, String title, String link) {
}
