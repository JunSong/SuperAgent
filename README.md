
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

A trusted **control plane** (interface, business logic, scheduling, data, secrets) and agents that run apart from it. Today everything runs on one server, each run confined with bubblewrap on Linux. Next: **Workers** that register with the control plane and take runs, on cloud machines or on employees' own computers; then per-employee sandboxes and a model gateway.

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

**Tarball** (Java 21+ and MySQL 8; ffmpeg and the agent CLIs can be installed later from the **Models** page):

```bash
tar -xzf superagent-<version>.tar.gz && cd superagent-<version>
# set SUPERAGENT_STORAGE_MYSQL_URL / _USERNAME / _PASSWORD in config/superagent.env
bin/superagent-start.sh          # "force" restarts; bin/superagent-stop.sh stops
```

Open `http://<host>:18080` and choose **Register an organization**. Each organization has its own data and model keys (added on the **Models** page). `config/application.yml` overrides the built-in defaults on restart.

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
