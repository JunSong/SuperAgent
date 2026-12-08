package com.superagent.worker.hub;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * v0.4 §7, §9: a run on an employee's own computer uses the account its CLI is signed in to there, never the
 * company's: no company Key or endpoint goes with it, nor a model picked for the company's; the CLI's own default runs.
 * What it uses is the company's spend unless the company says those accounts are the employees' own
 * ({@link PersonalWorkerSettings#companyPays}), and the run log says whose computer it was.
 */
@Service
public class PersonalRuns {

    private final WorkerStore workers;
    private com.superagent.core.user.UserStore users; // absent in tests: ids shown as they are

    public PersonalRuns(WorkerStore workers) {
        this.workers = workers;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsers(com.superagent.core.user.UserStore users) {
        this.users = users;
    }

    private PersonalWorkerSettings settings; // absent in tests: the default, the company's

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSettings(PersonalWorkerSettings settings) {
        this.settings = settings;
    }

    /** Whose computer {@code workspace} is on (the employee's id), if it's anyone's own. */
    public Optional<String> ownerOf(String workspace) {
        WorkspaceRef ws = workspace == null ? null : WorkspaceRef.of(workspace);
        if (ws == null || ws.isLocal()) {
            return Optional.empty();
        }
        return workers.find(ws.worker()).filter(Worker::personal).map(Worker::ownerId);
    }

    /** {@code request} as it runs where its workspace is: on someone's own computer, on their own sign-in. */
    public AgentRunRequest onTheirAccount(AgentRunRequest request) {
        if (ownerOf(request.workspaceDir()).isEmpty()) {
            return request;
        }
        // A model their account there lists (a review switched to one) is kept; any other is the company's: dropped.
        String model = request.model();
        boolean theirs = model != null && workers.find(WorkspaceRef.of(request.workspaceDir()).worker())
                .map(WorkspacePlacement::modelsOn).map(m -> m.contains(model)).orElse(false);
        return request.onLocalAccount(theirs ? model : null);
    }

    /**
     * Why {@code runner} can't run on someone's own computer, or null when it can: a CLI that takes the platform's
     * tools only from its own config would need the company's key there, which never goes to an employee's computer.
     */
    public static String refusal(com.superagent.core.chat.AgentRunner runner) {
        return runner.runsOnOwnSignIn() ? null : runner.type().cliName()
                + " 还不能在员工自己的电脑上用本机登录的账号跑（它只从自己的配置目录读平台工具，那里要放公司的 Key）："
                + "换成 Claude Code、Codex 或 Qoder，或改到云端执行";
    }

    /** What the run log says of a run on {@code ownerId}'s computer. */
    public String note(String ownerId) {
        String who = users == null ? ownerId : users.findById(ownerId)
                .map(u -> u.displayName() == null || u.displayName().isBlank() ? u.username() : u.displayName()).orElse(ownerId);
        boolean companys = settings == null || settings.companyPays();
        return "这一轮在 " + who + " 的电脑上执行：用这台电脑上 CLI 登录的账号和默认模型，不用公司的 Key；"
                + (companys ? "用量按 token 计价，算公司的" : "公司设置为员工自己的账号，不计花费，不计入公司额度");
    }
}
