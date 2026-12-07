# SuperAgent Standalone User Guide

中文版：[使用说明.md](使用说明.md)

SuperAgent is a work system where AI does the work with you: chat with AI colleagues, have them write documents, and run coding tasks. A coding task goes through spec → development → platform checks → review by a different model → acceptance → delivery, so code is merged only after the platform has checked it.

This guide covers Windows and Linux, installed on your own computer for your own use. The interface follows your browser's language; you can switch between English and Chinese in the app.

---

## 1. Before you install

| You need | Version | What for | Check with |
| --- | --- | --- | --- |
| Java | 21 or later | Runs SuperAgent | `java -version` |
| MySQL | 8.0 or later | Stores the data | Any client can connect |
| Git | Any recent version | Coding tasks | `git --version` |
| Node.js | 20 or later | Runs Claude Code / Codex | `node --version` |
| Claude Code, Codex or Qoder CN | Latest | The AI that does the work; install at least one | `claude --version` / `codex --version` / `qoderclicn --version` |

**On Windows, install the official Git for Windows** (https://git-scm.com): coding tasks run their check commands in the bash that comes with it.

### Install the AI tools and sign in (with your own subscription)

```bash
npm install -g @anthropic-ai/claude-code @openai/codex

claude auth login        # sign in to your Claude subscription in the browser
codex login              # sign in to your ChatGPT account
```

`claude auth status` / `codex login status` should then show you as signed in. SuperAgent uses the accounts already signed in on this computer; you don't need to enter an API key.

### Using Qoder CN (Alibaba)

Qoder CN works differently: **SuperAgent doesn't use the Qoder sign-in on this computer; it uses your personal access token.** You need a token even if you have already signed in with `qoderclicn` on this computer: SuperAgent calls Qoder in the background, where no browser can open for a sign-in, so every call proves who you are with the token.

1. Install the command line:

   ```bash
   npm install -g @qodercn-ai/qoderclicn
   ```

   `qoderclicn --version` should then print a version.

2. Sign in to Qoder CN in the browser and create a personal access token:

   - **Personal edition**: sign in at <https://qoder.com.cn>, open <https://qoder.com.cn/account/integrations> and create a personal access token.
   - **Enterprise edition (Standard / Dedicated)**: sign in to your organization's Qoder CN console with your company account, click your avatar (top right) → "个人设置" (Personal settings) → "个人访问令牌" (Personal access tokens), or open `https://<your organization's instance domain>/users/settings/personalAccessToken` directly, and create one:
     - any name and description, "SuperAgent" for example;
     - an expiry your company allows; when it expires, create a new token and enter it into SuperAgent again;
     - the permission **"Qoder CN-开发者-只读"** (Qoder CN developer, read-only) is enough. The token carries your own account's rights, so don't tick more.

     If "个人访问令牌" isn't in your personal settings, your organization hasn't turned it on: ask your enterprise administrator.

     A console at an address like `xxx.vpc.qoder.com.cn` is the **enterprise Dedicated edition**: note that address, you enter it when you configure (see section 3).

3. The token is **shown only once**, when you create it: copy it right away and keep it somewhere safe. You enter it into SuperAgent on first use (see section 3). Treat the token like a password.

Usage counts against the account that created the token; on the enterprise edition that is your own seat and quota.

### Prepare MySQL

All you need is an account that can create databases (root, for example). You don't need to create the `superagent` database: the first start creates it.

---

## 2. Install

### Windows

1. Unzip `superagent-<version>-windows.zip`, for example to `D:\superagent`. Avoid non-English characters in the path.
2. Open `config\superagent.env` in Notepad and fill in your MySQL account and password:

   ```
   SUPERAGENT_STORAGE_MYSQL_USERNAME=root
   SUPERAGENT_STORAGE_MYSQL_PASSWORD=your-password
   ```

   If MySQL is on another machine or another port than 3306, also change the host and port in `SUPERAGENT_STORAGE_MYSQL_URL`.
3. Double-click `bin\superagent-start.cmd`. Once it has started, your browser opens http://127.0.0.1:18080

To stop it, double-click `bin\superagent-stop.cmd`.

### Linux

```bash
tar -xzf superagent-<version>.tar.gz
cd superagent-<version>
vi config/superagent.env          # fill in the MySQL account and password, as above
bin/superagent-start.sh           # start; prints the address once it is up
bin/superagent-stop.sh            # stop
```

Then open http://127.0.0.1:18080 in your browser.

At start SuperAgent brings up its own **Worker** (the machine runs happen on; its program is `libs/superagent-worker.jar`), so the AI tools run on this computer, with the Claude Code / Codex you installed and signed in to. It starts and stops with SuperAgent, nothing to manage; "Admin → Workers" shows it online, with the AI tools and versions it found.

---

## 3. Your account and first-time setup

### Account and password

**There is no built-in default account or password.** The first account is the administrator created when you register an organization:

1. Open http://127.0.0.1:18080 and click "Register an organization" on the sign-in page.
2. Fill in "Organization name" (for example My Team) and "English name" (for example `myteam`: lowercase letters, digits and hyphens, 3 to 32 characters), then click "Register".
3. The page shows the administrator's **username (the English name) and a random password. The password is shown only this once: click "Copy all" and keep it.**
4. Click "Go to sign in": **Organization** is the English name, **Username** is the English name too, **Password** is the one you just saved. You're asked to choose your own password on first sign-in.

Forgot your password: if your organization has another administrator, they can edit your account in "Admin → Users" and set a "New password". If you're on your own, register a new organization.

### First-time setup (once, by the administrator)

1. **Check that the AI tools are ready**: in "Admin → Models", Claude Code or Codex should show "Ready" and list its models. Right after a start the check takes a minute or two.

   **For Qoder CN**: in "Models", click "+ Add" and choose Qoder CN (if it isn't listed yet), open its "API Key" tab, click "+ Add key", give it any name and paste your personal access token as the key; on the **enterprise Dedicated edition**, also enter your console's address, the `https://<instance>.vpc.qoder.com.cn` part of the browser's address bar, as the address (leave it blank on the Personal and Enterprise Standard editions), then save. After a minute or two it lists the models your account can use: those are the ones that run, and checking them only reads that list, so it uses no quota.
2. **Choose the default model**: in "Admin → System Settings → Basic", pick a "Default model" and save. Without one, the system uses the most expensive model that can run.
   With "Run tasks only on fixed models" on, tasks use only the ticked models: to let tasks use Qoder CN, tick its models.
3. **Get a code repository ready**: coding tasks work on a remote git repository (GitHub, Gitee, GitLab): the Worker clones it, works on a new branch, then pushes it and opens a PR. For a private repository it has to be able to push: set up the GitHub or Gitee app in "Admin → Integrations" (the page says how), then authorize it once with your own account in "Connectors".
   A repository in a folder on this computer can't be used directly yet (that comes with "My computer"): push it to a remote repository first.

---

## 4. From zero to your first coding task

After these three steps, the AI can write code for you. The example adds a feature to a `my-app` repository on GitHub.

### Step 1: Create a project with its repository and brief

A project puts together what one piece of work needs: its agents, repositories, brief and people.

1. Click "Projects" → "+ New project", enter a "Name" (for example my-app) and save. "What it's for" is shown only to people; you can leave it empty.
2. Open the project, go to "Repositories" and click "+ Add repository":

   | Field | What to enter |
   | --- | --- |
   | Name | For example my-app |
   | Location | The repository's git address, for example `https://github.com/me/my-app.git` |
   | Default branch | For example `main`; empty means the repository's default branch |
   | Delivery | "Open a PR": finished work is pushed to a new branch with a PR for you to review and merge ("Merge into the local branch" comes with "My computer") |
   | What it's for | Optional, for example "back end". Agents can see it |

   Coding tasks in the project use these repositories first, so you don't have to give the address every time you talk to an agent.
3. Go to "Brief & memory" and write the **Brief**. Every agent in the project reads it before each reply and each task, so keep it short. Include:
   - What the project is and its stack (for example Java 21 + Spring Boot, built with Maven)
   - How to build and test it (for example `mvn -q test`)
   - Team conventions (for example commit messages in English; ask before changing a public API)

   You don't need to write the "Project memory": agents record important decisions and pitfalls there as they work, and you can review and edit them here.

### Step 2: Create a developer agent in the project

1. Click "Chat", then "+ New Agent".
2. Fill it in:

   | Field | What to enter |
   | --- | --- |
   | Name | For example my-app developer |
   | Character | Pick a preset (for example a rigorous engineer), or "Custom" to describe one yourself |
   | What it does and how | For example: You develop my-app. Read the relevant code and the project brief before changing anything; every change comes with unit tests; ask me when a requirement is unclear |
   | Skills | Optional: your company's working standards can be made into Skills and attached here |
   | Project | The project from step 1 |

3. Save. The agent can now read the project's brief, memory and repositories.

The agent's "Default model" only sets the model you chat with; which model a coding task runs on is decided by the system (see the default model and fixed models in section 3).

### Step 3: Start developing

1. Open the new agent in "Chat" and say what you want, ideally with how to check it is done. For example:

   > Limit failed logins: lock an account for 10 minutes after 5 failures in a row. Add unit tests; check with `mvn -q test`.

   For a quick question it just answers; when code has to change, it opens a **coding task** and tells you in the chat.
2. **Confirm the spec**: the task first writes a spec (goal, what's out of scope, acceptance criteria, check commands) and waits for you. Open the task in "Work" to read it, then **reply "approve" (or "OK") to start the coding**; if something is off, just write what to change and it revises the spec.
3. From here it runs by itself:
   - **Development**: clones the repository on the Worker and changes the code on a new branch;
   - **Platform checks**: the platform runs the check commands itself and passes them only on exit code 0; failures go back to the developer to fix, up to 3 rounds;
   - **Review and acceptance by another model**: a different model reviews the code and checks every acceptance criterion; anything that fails goes back for rework;
   - **Delivery**: the branch is pushed and a PR opened.
4. When the task is done, open the PR link in the task to see the changes; merge it on GitHub / Gitee once you've reviewed it.

Progress and every step's results are in "Work". When it needs you (a spec to confirm, checks still failing after 3 rounds), the task waits and tells you what to reply. These prompts are in Chinese for now; the usual ones:

| The task asks for | Reply | Means |
| --- | --- | --- |
| 回复「同意」/「确认」 | approve, OK, 同意 | Start coding with this spec |
| 回复「继续」 | 继续 | Try again / fix another round |
| 回复「确认交付」 | 确认交付 | Deliver as it is now, with the remaining issues |

Anything else you write is taken as feedback and handed to the developer. Note that "OK" or "approve" at a stopped review means "deliver as it is", not "continue": to keep fixing, reply 继续.

---

## 5. Other things you'll use

- **Your SuperAgent**: the first entry in "Chat" is your own lead agent. Give it something big: it breaks it down, brings in suitable agents and hands out the work.
- **Usage**: "My usage" shows the tokens used per day and per model, and the estimated cost; switch to "Projects" to see it per project. Administrators see the whole company in "Analytics → Usage", and the "By project (task spend)" table in "Analytics → Overview" sums each project's task spend (tasks only, so it differs from the token totals under "Usage → Projects").
- **Adding colleagues**: an administrator clicks "+ Add user" in "Admin → Users"; then, on the project's "Members" tab, "+ Add people" lets them use the project's agents and see its tasks and files.

---

## 6. Maintenance

| Task | How |
| --- | --- |
| Logs | `logs/superagent.log` (the app's log), `logs/console.out` (startup output) |
| Restart | Windows: `bin\superagent-start.cmd force`; Linux: `bin/superagent-start.sh force` |
| Upgrade | Stop it; replace `libs/superagent.jar` with the new version's; keep `config/` and `data/`; start it |
| Back up | The `superagent` database in MySQL, plus the whole `data/` folder (its `secret.key` decrypts the stored keys; without it they can't be read) |
| Uninstall | Stop it and delete the install folder; drop the `superagent` database when you no longer need the data |

**On Windows, stopping ends the process.** Tasks running at that moment carry on after the next start. Stop it while no task is running when you can.

---

## 7. Troubleshooting

**Start fails: Java not found, or the wrong version**
Install Java 21, or set `JAVA_HOME` in `config/superagent.env` to your Java 21 folder.

**Start fails with a MySQL error in the log (Access denied / Communications link failure)**
Check the account, password, host and port in `config/superagent.env`, and that MySQL is running.

**Port 18080 is already in use**
Change `SERVER_PORT` in `config/superagent.env` and start again.

**"Models" shows Claude Code as "Not signed in"**
Run `claude auth status` to check you're signed in, and check that `config/superagent.env` has `SUPERAGENT_CLAUDE_USE_CLI_LOGIN=true` and `SUPERAGENT_CLI_LOGIN_ALL_COMPANIES=true` (without the second, the organization you registered can't use the machine's logins); restart SuperAgent after changing it.
For Codex, check with `codex login status`.

**Qoder CN shows "请先在 API Key 页配置 Key" (add a key on the API Key tab first), or no models**
Add your personal access token on Qoder CN's "API Key" tab; create and add a new one if it expired or was deleted. Check that `qoderclicn --version` runs.

**Qoder CN shows "Qoder 拒绝了这个令牌" (Qoder refused this token)**
Check each point: the token is a Qoder CN token (not one from the international Qoder); an enterprise token was created in your organization's console with the permission "Qoder CN-开发者-只读"; it hasn't expired or been revoked by you or an administrator; on the **enterprise Dedicated edition** the key has the address `https://<instance>.vpc.qoder.com.cn`: without it the token goes to the public service, which always refuses it. If any of these fails, create a new token, delete the old key and add the new one. Signing in to `qoderclicn` on this computer doesn't replace the token.

**Claude Code / Codex / Qoder CN is missing from "Models"**
The Worker finds these commands on the PATH. Check that `claude --version` (or `codex --version`, `qoderclicn --version`) runs; if you installed them after opening the command window, open a new one and start SuperAgent again. "Admin → Workers" shows what it found.

**A chat or task says "没有在线的执行机器" (no Worker online)**
The built-in Worker didn't come up. See the "embedded Worker" lines in `logs/superagent.log`; check that `libs/superagent-worker.jar` is there and that `config/superagent.env` doesn't set `SUPERAGENT_WORKER_EMBEDDED=false`. If it exits unexpectedly, SuperAgent starts it again within seconds.

**A coding task says "编码任务要给代码位置" (give a code location) or "本机仓库要等「我的电脑」" (local repositories need "My computer")**
Give the repository's git address (`https://…`) in the chat, or set it in the project's "Repositories"; push a repository that's only in a folder on this computer to a remote one first.

**On Windows, a coding task's check commands fail with odd output**
Make sure Git for Windows is installed: check commands are written for a Linux shell and run in the bash that comes with Git on Windows.
