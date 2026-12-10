
<p align="center">
  <img src="docs/images/oryxwork-mark.svg" alt="OryxWork" width="88" />
  <br />
  <b>OryxWork</b>
</p>

**Open-source enterprise AI work platform** — open-source alternative to commercial AI work platforms. Cheaper and freer: self-hosted, on your own model keys, and the work stays with the company.

[Website](https://oryx-labs.github.io/SuperAgent/) · [Live demo](http://superagent.robustmq.com) · [中文](https://oryx-labs.github.io/SuperAgent/zh/)

## Why

Employees already work with AI, but on their own accounts and laptops: the results, the spending and the know-how leave with them. OryxWork brings that work into one company system. It drives the official agent CLIs (Claude Code, Codex, Qwen Code, Kimi, DeepSeek, GLM) rather than rebuilding them, so every gain in models and agents carries straight through, on any vendor's models.

## What it does

1. **Work becomes company assets.** What agents produce and what people give them is filed automatically; each agent keeps its memory. When people change, agents, memory and files stay.
2. **Collaboration and handover.** Several people share an agent; each person's SuperAgent breaks work down and hands it out; projects give a team shared repositories, materials, brief and memory.
3. **Reusable methods.** Skills and work types turn one person's good practice into everyone's default.
4. **Cost under control.** The company chooses its models and tiers; each task runs on the cheapest model that can do it. Every reply and task step shows its cost, usage pages show where the money went and how to spend less, and each person has a monthly quota.
5. **Governance.** People approve plans and key decisions; run logs, analytics, per-person permissions, encrypted secrets.

Also: tasks as plugins (coding with verification, review and PR; complex tasks split into subtasks; writing), automations, a Feishu / DingTalk inbox, and connectors (GitHub, Gitee, Feishu and DingTalk docs, Notion, Confluence, Jira, any MCP server).

## Architecture

A trusted **control plane** (interface, business logic, scheduling, data, secrets) and agents that run apart from it. The control plane runs nothing itself: every run goes to a **Worker**, on the same machine by default, on other machines the platform registers, or on an employee's own computer. Each run is confined (bubblewrap on Linux, or a Docker container per run). For the CLIs a company puts behind the model gateway, its model keys stay in the Worker's memory for one call at a time and never reach the CLI.

<p align="center">
  <img src="docs/images/architecture-layers-en.jpg" alt="OryxWork layered architecture" width="100%" />
</p>

Design documents (HTML, open in a browser): [core thesis](docs/prd/superagent-core-thesis.html) · [product thinking](docs/prd/superagent-product-thinking.html) · [architecture](docs/prd/superagent-architecture.html) · [task plugins](docs/superagent-plugins.html) · [Workers and routing](docs/superagent-worker-router.html) · [runtime sandbox](docs/prd/superagent-runtime-sandbox.html) · [cost reduction](docs/superagent-cost-reduction.html)

## Install

Each [release](https://github.com/oryx-labs/SuperAgent/releases) has a Docker image and a tarball.

**Docker** — one container, with its own MySQL, Java, Node.js, ffmpeg and the agent CLIs inside:

```bash
docker run -d --name superagent -p 18080:18080 \
  -v superagent-data:/app/data -v superagent-logs:/app/logs -v superagent-home:/home/superagent \
  ghcr.io/oryx-labs/superagent:latest
```

Or with compose (the same, plus an optional external database): `cp docker/.env.example docker/.env`, then
`docker compose -f docker/docker-compose.yml --env-file docker/.env up -d`. The database, its account and its
password are created on the first start under `/app/data/mysql`; set `SUPERAGENT_STORAGE_MYSQL_URL` to use a MySQL
of your own instead.

**Tarball** (Java 21+ and MySQL 8; install ffmpeg and the agent CLIs on each machine that runs a Worker, this one included: the **Workers** page shows what each has):

```bash
tar -xzf superagent-<version>.tar.gz && cd superagent-<version>
# set SUPERAGENT_STORAGE_MYSQL_URL / _USERNAME / _PASSWORD in config/superagent.env
bin/superagent-start.sh          # "force" restarts; bin/superagent-stop.sh stops
```

Open `http://<host>:18080` and choose **Register an organization**. Each organization has its own data and model keys (added on the **Models** page). `config/application.yml` overrides the built-in defaults on restart.

### Workers: where the agents run

Every chat turn and task step runs on a **Worker**, a separate program that connects to the control plane (outbound only: a Worker opens no port) and runs the agent CLIs.

- **One machine:** nothing to set up. The server starts its own Worker (`libs/superagent-worker.jar`) as a child process, on 127.0.0.1 with a credential made at each start, restarts it if it exits, and stops it with the server. Install the agent CLIs (and ffmpeg) on this machine. `SUPERAGENT_WORKER_EMBEDDED=false` turns it off when only other machines should run agents.
- **Who manages Workers:** the platform operator, organization `superagent` (nobody can register that name). Its admin is made on the first start: sign in with organization `superagent`, username `superagent`, and the password in `data/operator-admin-password` (`SUPERAGENT_OPERATOR_PASSWORD_FILE`); change it, then delete the file.
- **More machines:** on the **Workers** page create a registration token, then on each machine (Java 21+, the agent CLIs, git, ideally bubblewrap):

  ```bash
  tar -xzf superagent-worker-<version>.tar.gz && cd superagent-worker-<version>
  vi config/worker.env        # SUPERAGENT_CONTROL_URL=https://<control plane>, SUPERAGENT_WORKER_TOKEN=<the token>
  bin/superagent-worker.sh start   # or "run" in the foreground; superagent-worker.service runs it under systemd
  ```

  The token is used once: the Worker then keeps its own credential in `data/credential` (readable by its user only). Revoke a Worker on the Workers page. With Docker: `docker run -d -e SUPERAGENT_CONTROL_URL=… -e SUPERAGENT_WORKER_TOKEN=… -v sw-data:/app/data --no-healthcheck <image> worker`. Workers on other machines reach the control plane's MCP tools through its public address (Settings → Basic). `SUPERAGENT_WORKER_MIN_VERSION` on the control plane refuses older Workers; the Workers page says to upgrade them. If the control plane restarts, a Worker keeps its runs going and the control plane picks them up again when it is back.
- **Employees' own computers:** when an organization allows it (Settings), an employee connects their computer from the **My computer** page with a one-time binding code and a one-line command (on Windows, `--autostart on` connects it at every sign-in). For each agent they choose whether it runs in the cloud or on their computer. Runs there use that computer's own CLI sign-ins, stay within the directories the employee allows (`SUPERAGENT_ALLOWED_DIRS`), and count tokens but no company spend.
- **Updates:** a Worker keeps itself on the Worker program the control plane carries. When it connects running another one, the control plane offers it; the Worker fetches it with its own credential, checks its sha256, and once none of its runs is going replaces its jar and starts again (under systemd it exits and the service starts the new jar). So upgrading the control plane upgrades every Worker, employees' own computers included. `SUPERAGENT_AUTO_UPDATE=false` in `config/worker.env` (or `--auto-update false` for a Worker started by hand) keeps a Worker on the program it has. A Worker from before this version updates by hand once.
- **CLI logins:** a Worker gives each company its own CLI configuration, and runs use the model keys that company added on its Models page. The logins on the Worker's machine (`claude auth login`, `codex login`, as the user the Worker runs as) are used by every company only with `SUPERAGENT_CLI_LOGIN_ALL_COMPANIES=true`, for a machine one person uses alone; the built-in Worker follows the server's setting of the same name.

### Upgrading from a version without Workers

From this version on, files reach the agents only through **Files**: a Worker's workspace is scratch that may be cleared at any time, and the server no longer reads or writes any workspace. What happens to what the old version left:

| What | After the upgrade |
|---|---|
| Files (everything delivered into Files) | Kept, unchanged |
| Conversations | Go on in a new workspace on a Worker, in a new CLI session given the agent's memory and the recent conversation; the first reply may lose details that were only in the old CLI session |
| Finished tasks | Kept, with their results and files |
| Tasks that had started (running, or paused for a reply) | Stop and ask to be started again. Tasks still queued run as usual |
| Old workspaces (`superagent.agent.workspace-dir`, default `data/workspaces/<organization>/…`) | No longer used, but not deleted. A file an agent made there and never delivered is not in Files: copy it out by hand if it's needed |
| CLI session files in the old workspaces | No longer used: CLI session ids are kept in the database (`cli_session`) |
| Coding tasks on a repository on the server's own disk | Use a git repository URL, or run the task on the employee's own computer, where local repositories work |
| Installing CLIs, Node.js and ffmpeg from the Models page | Gone: install them on each Worker's machine |

Before going live, tell everyone once that agents only see what is in **Files** after the upgrade, so anything they still need from an agent's old workspace should be delivered into Files (or downloaded) first, and that tasks already started will need to be started again. Keep the old workspace directory until people have had time to ask for something from it.

## Develop

```bash
mvn -T 1C clean install          # build and test every module
scripts/run-local.sh             # build and run on :18080 from a copy of the jar
mvn clean package -PreleaseTgz   # the release tarball
```

Core modules run from `superagent-core` up to `superagent-server`; kinds of task are plugins under `superagent-plugins/`, depending only on `superagent-plugin-api`. Every module is named `superagent-…`; [CLAUDE.md](CLAUDE.md) has the layering rules. Front-end edits show on a browser refresh; Java changes need `scripts/run-local.sh` again.

A version is released by pushing its tag (`git tag v1.2.3 && git push origin v1.2.3`, with the pom already at that version): it publishes the GitHub Release and the images on `ghcr.io`. A pull request to `main` titled `release: …` only checks the release without publishing ([workflow](.github/workflows/release.yml)).

## License

Apache License 2.0 with the Commons Clause. See [LICENSE](LICENSE).
