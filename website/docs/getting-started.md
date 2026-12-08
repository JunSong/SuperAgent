---
title: Quick Start
description: Deploy OryxWork for your company with Docker or the release tarball, then set it up and take the first work through it.
---

# Quick Start

OryxWork is self-hosted: you run it on your own server, with MySQL. Each [release](https://github.com/oryx-labs/SuperAgent/releases) comes as a Docker image and a tarball.

## Option 1: Docker (recommended)

The image has Java 21, Node.js 24, MySQL 8 and the coding-agent CLIs preinstalled (Claude Code, Codex, Gemini CLI,
Qwen Code, Kimi Code, DeepSeek Harness), so one container is a working install:

```bash
docker run -d --name superagent -p 18080:18080 \
  -v superagent-data:/app/data -v superagent-logs:/app/logs -v superagent-home:/home/superagent \
  ghcr.io/oryx-labs/superagent:latest
```

On the first start it creates the database, its account and a password under `/app/data/mysql`; later starts reuse
them. Open `http://<host>:18080` and register your organization. If the server can't reach the model APIs directly,
pass `-e HTTPS_PROXY=http://…`. For a MySQL of your own, set `SUPERAGENT_STORAGE_MYSQL_URL` (and `_USERNAME`,
`_PASSWORD`). Compose users: `cp docker/.env.example docker/.env`, then
`docker compose -f docker/docker-compose.yml --env-file docker/.env up -d`.

## Option 2: Release tarball

Requirements: **Java 21+** and **MySQL 8** (tables are created on first start). The coding CLIs can be installed later from the **Models** page.

```text
superagent-<version>/
├── bin/      superagent-start.sh, superagent-stop.sh
├── config/   application.yml, superagent.env
├── libs/     superagent.jar
├── logs/
└── data/     agent and task workspaces
```

Set these in `config/superagent.env` before the first start (keep it at mode `600`):

```bash
SUPERAGENT_STORAGE_MYSQL_URL=jdbc:mysql://127.0.0.1:3306/superagent
SUPERAGENT_STORAGE_MYSQL_USERNAME=superagent
SUPERAGENT_STORAGE_MYSQL_PASSWORD=<password>
```

```bash
bin/superagent-start.sh          # start in the background
bin/superagent-start.sh force    # restart
bin/superagent-stop.sh           # stop
```

The start script checks for Java 21+ and reports success once the server answers its health check.

## Set it up (administrator)

Open `http://<host>:18080` and choose **Register an organization**: you get its admin account, with a password shown once that you change at first sign-in. Every organization is independent, with its own data and model keys. Everything else is set up in the console, not in files:

1. **Models** — install the CLIs you want and add the company's API keys. Each key is checked with a real request; a failing one tells you why.
2. **System Settings → Basic** — company name, logo, the default model, and the public address if people reach the server through a proxy or a domain.
3. **System Settings → Integrations** — the company's GitHub / Gitee OAuth apps and the Feishu app, if you use them. See [Connectors & messages](./connectors).
4. **System Settings → File storage** — keep files on the server, or use S3-compatible storage.
5. **Users** — add the people who may sign in (username and password, or phone number).

## First work (everyone)

1. Open **Agents** and create an agent: give it a persona, a model and skills, then chat.
2. Or drop something into your **SuperAgent**: it plans, asks you to approve, and gets a team on it.
3. Long-running work goes to **Tasks**; recurring work to **Automations**.
4. On the **Connectors** page, authorize the systems you want agents to use as you (e.g. GitHub).
5. Check your **To-do** page: what needs you, and what your agents finished.

## For developers

```bash
mvn clean install                           # build and test all modules
mvn -pl superagent-server spring-boot:run   # run everything on :18080
```

A version is released by pushing its tag, with the pom already at that version: `git tag v1.2.3 && git push origin v1.2.3` publishes the GitHub Release (tarball + `.sha256`) and the Docker images. A pull request titled `release: …` only checks the release without publishing.
