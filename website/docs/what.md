---
title: What is OryxWork
description: OryxWork is an open-source enterprise AI work platform - open-source alternative to commercial AI work platforms. Cheaper and freer.
---

<p class="doc-logo"><img src="/logo.svg" alt="OryxWork" width="72" height="91" /></p>

# What is OryxWork

**OryxWork is an open-source enterprise AI work platform: open-source alternative to commercial AI work platforms. Cheaper and freer.**

Everyone uses AI in one place, the work stays with the company, and you can see where the money goes. It runs on your own servers, on your own model keys.

It's not a personal assistant. A personal assistant helps one person go faster. OryxWork helps a whole company put AI to work.

## What's happening today

AI can do real work now: write code, draft documents, run analyses. Agents like Claude Code and Codex can take a job from start to finish on their own. Plenty of employees already use them, and they're genuinely faster.

But everyone does it **on their own**: their own account, their own laptop, their own files. That causes a few problems:

- **When people leave, the work leaves too.** Six months of plans, code and analysis made with AI walk out the door with them.
- **Nobody can pick it up.** You can't see what a colleague did or how, so you start over.
- **Good methods don't spread.** Someone works out a great prompt and workflow, and it stays with them.
- **Nobody knows what it costs.** Everyone pays separately and uses the most expensive model for everything. The company can't tell what it spends or on what.
- **The company has no control.** What commands did AI run on an employee's laptop? What data did it touch? Nobody knows.

Everyone gets faster, and the company keeps nothing.

## What OryxWork does about it

It brings everyone's AI work into one system the company owns.

### 1. One place to work

Chats, tasks, files and agents all live in OryxWork. People can use it from their first day. No accounts to buy, nothing to install.

### 2. The work stays with the company

Documents, code and reports the AI produces, and material people give it, are filed automatically in Files. Each agent also remembers what it has done and learned. When someone leaves, the agent, its memory and the files are still there for the next person.

### 3. People can work together

Several people can use the same agent, and it remembers what each of them told it. Everyone also has a **SuperAgent**: hand it a job, and it splits it into steps, gives each to the right agent, and reports back.

### 4. Good methods become everyone's

When someone figures out a good way to do something, they save it as a **Skill**. Use it yourself first, then share it with the whole company. New hires get the veterans' know-how on day one.

### 5. Spend less, and know where it goes

It runs on the company's own model keys, from any vendor. Easy work goes to cheap models and only hard work to expensive ones; the system picks automatically. Each person has a monthly quota, and you can see who spent what, on which task.

### 6. The company stays in control

Important plans and decisions wait for a person to approve. Every run is logged. Keys are kept by the company, not scattered across laptops.

## How it's built

OryxWork **doesn't build its own agent**. Official agents like Claude Code and Codex get better every week, so we use them to do the work and build only the company layer around them: who does the work, where it runs, which model it uses, what it costs, and where the results go.

So when models and agents get better, OryxWork gets better too.

Supported agents today: Claude Code, Codex, Qwen Code, Kimi, DeepSeek, GLM.

## Can I use it now?

Yes. OryxWork is open source and runs on your own servers (self-hosted). These docs only describe what works today; what's not built yet is on the [roadmap](./roadmap).

To try it: the [live demo](http://superagent.robustmq.com), or deploy it yourself with the [Quick Start](./getting-started).

## License

[Apache License 2.0 with the Commons Clause](https://github.com/oryx-labs/SuperAgent/blob/main/LICENSE):

- **Free to use** for individuals and inside your company, and you can modify it for your own use.
- **Not for sale**: no reselling, no paid hosted service built on it, and no selling modified versions.

## Read next

- [Why OryxWork](./why): the thinking behind it, and who it's for.
- [Capability map](./features): everything it can do today.
- [Quick Start](./getting-started): deploy it for your company.
