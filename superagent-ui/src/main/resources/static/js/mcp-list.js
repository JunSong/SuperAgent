// SuperAgent UI — MCP list: SuperAgent's own MCP and the MCP servers the company added itself, each person
// authorizing the servers they use with their own account. Classic script sharing one global scope with the others;
// index.html loads them in order.
"use strict";

const mcpListEl = {
  grid: document.getElementById("mcpGrid"),
  empty: document.getElementById("mcpEmpty"),
  add: document.getElementById("mcpAdd"),
};
let mcpListItems = [];

async function loadMcpList() {
  if (!mcpListEl.grid) return;
  let list = [];
  try { list = (await api.listConnectors()) || []; } catch (e) { showToast(e.message, true); }
  mcpListItems = list.filter(mcpListServer);
  if (mcpListEl.add) mcpListEl.add.hidden = !isAdmin; // everyone sees the list; adding is the administrator's
  mcpListEl.grid.replaceChildren(...mcpListItems.map(mcpCard));
  mcpListEl.empty.hidden = mcpListItems.length > 0;
}

/** A server in the list by id, for a deep link to its tools (#mcp-list/<id>). */
function mcpListFind(id) {
  return mcpListItems.find(c => c.id === id) || null;
}

/** One MCP server: what it is, whether the viewer authorized it, and what they can do about it. */
function mcpCard(c) {
  const card = document.createElement("article");
  card.className = "int-card";
  card.dataset.id = c.id;
  const note = c.kind === "builtin" ? L("conn.builtinDesc") : c.description;
  const state = connState(c);
  const status = intStatus(L("conn.status." + state), state, c.lastError);
  if (c.needsAuthorization) {
    const n = document.createElement("small");
    n.className = "conn-count";
    n.textContent = L("conn.authorizedCount", { n: c.authorizedCount });
    status.appendChild(n);
  }
  const head = intCardHead(connectorIcon(c), c.name, note, status);
  if (c.kind === "builtin") {
    const tag = document.createElement("span");
    tag.className = "ct-badge mcp-builtin-tag";
    tag.textContent = L("mcpList.builtinTag");
    head.querySelector(".int-card__text b").appendChild(tag);
  }
  card.append(head);
  const config = document.createElement("div");
  config.className = "int-config";
  if (c.endpoint) {
    const code = document.createElement("code");
    code.textContent = c.endpoint;
    config.appendChild(code);
  }
  if (c.needsAuthorization) {
    const mine = document.createElement("div");
    mine.textContent = L(c.authorized ? "mcpList.authorized" : "mcpList.needsAuth");
    config.appendChild(mine);
  }
  card.appendChild(config);
  const acts = intCardActions();
  if (canSeeTools(c)) acts.appendChild(intBtn(L("conn.tools"), () => openConnTools(c), false));
  if (c.needsAuthorization && c.enabled) {
    const authorize = () => {
      if (c.setUp === false) { showToast(L("conn.notReady"), true); return; }
      if (c.authMethod === "oauth") oauthConnect(c); else openTokenModal(c);
    };
    if (c.authorized) {
      acts.appendChild(intBtn(L(c.authMethod === "oauth" ? "conn.reconnect" : "conn.changeToken"), authorize, true));
      acts.appendChild(intBtn(L("conn.revoke"), () => revoke(c), false));
    } else {
      acts.appendChild(intBtn(L("conn.authorize"), authorize, true));
    }
  }
  if (isAdmin && c.kind !== "builtin") {
    acts.appendChild(intBtn(L("common.edit"), () => openConnectorModal(c), true));
    const del = document.createElement("button");
    del.type = "button";
    del.className = "btn btn--danger";
    del.textContent = L("common.delete");
    del.addEventListener("click", () => deleteConnector(c));
    acts.appendChild(del);
  }
  card.appendChild(acts);
  return card;
}

mcpListEl.add?.addEventListener("click", () => openConnectorModal(null));
