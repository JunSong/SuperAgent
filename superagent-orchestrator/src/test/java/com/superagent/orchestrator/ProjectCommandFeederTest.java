package com.superagent.orchestrator;

import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.project.ProjectCommand;
import com.superagent.project.ProjectCommandService;
import com.superagent.project.ProjectService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Requirement changes and finished project tasks are fed into the project's command queue, once each. */
class ProjectCommandFeederTest {

    private final ProjectCommandService commands = mock(ProjectCommandService.class);
    private final ProjectService projects = mock(ProjectService.class);
    private final ProjectCommandFeeder feeder = new ProjectCommandFeeder(commands, projects);

    @Test
    void aPersonsRequirementChangeIsQueuedWithItsEventKey() {
        feeder.onRequirement(new NoticeEvents.RequirementChanged("p1", "R1", "#1", "登录改版", "CREATED",
                "新建了需求", "按设计稿", "ada", "e1"));

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(commands).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_REQUIREMENT), eq("ada"), content.capture(),
                eq("requirement:e1"));
        assertThat(content.getValue()).contains("#1", "登录改版", "新建了需求", "按设计稿");
    }

    @Test
    void aFinishedProjectTaskIsQueuedButOtherTasksAndRetriesAreNot() {
        when(projects.projectOfTask("t1")).thenReturn(Optional.of("p1"));
        when(projects.projectOfTask("t2")).thenReturn(Optional.empty());

        feeder.onTask(new NoticeEvents.TaskStatusChanged("t1", "ada", "写文档", "web_chat", "done", null, "a1",
                "写完了", false, false));
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(commands).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_TASK), eq("ada"), content.capture(),
                eq("task:t1:done"));
        assertThat(content.getValue()).contains("写文档", "写完了");

        feeder.onTask(new NoticeEvents.TaskStatusChanged("t1", "ada", "写文档", "web_chat", "running", null, "a1",
                null, false, false));
        feeder.onTask(new NoticeEvents.TaskStatusChanged("t1", "ada", "写文档", "web_chat", "error", "boom", "a1",
                null, false, true)); // retrying: not a final failure
        feeder.onTask(new NoticeEvents.TaskStatusChanged("t2", "ada", "个人任务", "web_chat", "done", null, "a1",
                "ok", false, false)); // not in a project
        verify(commands, never()).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_TASK), anyString(), anyString(),
                eq("task:t1:running"));
        verify(commands, never()).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_TASK), anyString(), anyString(),
                eq("task:t1:error"));
        verify(commands).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_TASK), eq("ada"), anyString(), eq("task:t1:done"));
        verify(commands, never()).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_TASK), anyString(), anyString(),
                eq("task:t2:done"));
    }

    @Test
    void aQueueFailureNeverBreaksTheChangeThatTriggeredIt() {
        org.mockito.Mockito.doThrow(new IllegalStateException("archived"))
                .when(commands).enqueue(anyString(), anyString(), any(), anyString(), anyString());

        feeder.onRequirement(new NoticeEvents.RequirementChanged("p1", "R1", "#1", "x", "EDITED", null, null,
                "ada", "e2"));
        // no exception: the change itself already happened
    }

    @Test
    void aRejectedHumanTaskIsSentBackToTheProjectSuperAgent() {
        when(projects.projectOfTask("t1")).thenReturn(Optional.of("p1"));
        feeder.onHumanTask(new NoticeEvents.HumanTaskChanged("t1", "ada", "对账", "bob", "assigned", null));
        org.mockito.Mockito.verify(commands, never()).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_HUMAN),
                any(), anyString(), anyString());

        feeder.onHumanTask(new NoticeEvents.HumanTaskChanged("t1", "ada", "对账", "bob", "rejected", "这周不在我范围"));
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(commands).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_HUMAN), eq("bob"), content.capture(),
                eq("human-rejected:t1"));
        assertThat(content.getValue()).contains("对账", "bob", "这周不在我范围", "重新安排", "升级给所有者");
    }

    @Test
    void aHumanTaskLeftUnacceptedTooLongIsSentBackAsWell() {
        when(projects.projectOfTask("t2")).thenReturn(Optional.of("p1"));
        feeder.onHumanTaskOverdue(new NoticeEvents.HumanTaskOverdue("t2", "ada", "对账", "bob", 26));
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(commands).enqueue(eq("p1"), eq(ProjectCommand.SOURCE_HUMAN), org.mockito.ArgumentMatchers.isNull(),
                content.capture(), eq("human-overdue:t2"));
        assertThat(content.getValue()).contains("对账", "bob", "26 小时", "重新安排", "升级给所有者");
    }
}
