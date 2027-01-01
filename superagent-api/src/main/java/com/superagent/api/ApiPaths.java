package com.superagent.api;

/**
 * HTTP path constants shared by controllers and clients.
 *
 * <p>All endpoints are versioned by path. A breaking change introduces a new
 * version constant rather than altering an existing one, so older clients keep
 * working against the old prefix.
 */
public final class ApiPaths {

    /** Version prefix for every public endpoint. */
    public static final String V1 = "/api/v1";

    public static final String META = V1 + "/meta";

    public static final String SESSIONS = V1 + "/sessions";

    public static final String AGENTS = V1 + "/agents";
    /** The company's shared memory: read by every member, written by administrators. */
    public static final String COMPANY_MEMORY = V1 + "/company/memory";

    /** The signed-in user's SuperAgent: its inbox and its plans. */
    public static final String SUPER_AGENT = V1 + "/superagent";

    public static final String CONNECTORS = V1 + "/connectors";

    /** Inbound callbacks of messaging channels: open to the internet, verified per channel. */
    public static final String CHANNELS = V1 + "/channels";

    /** How each messaging channel is doing (admins). */
    public static final String ADMIN_CHANNEL_HEALTH = V1 + "/admin/channels/health";
    /** Recent outbound channel messages and their delivery status (admins). */
    public static final String ADMIN_CHANNEL_OUTBOX = V1 + "/admin/channels/outbox";
    /** Per-channel outbound pacing and alert thresholds (admins). */
    public static final String ADMIN_CHANNEL_SETTINGS = V1 + "/admin/channels/settings";

    /** Received messages for the audit module: a paged list and its CSV export (admins). */
    public static final String ADMIN_INBOX_MESSAGES = V1 + "/admin/inbox/messages";
    /** One message through a bound chat's group robot (admins). */
    public static final String ADMIN_CHANNEL_ROBOT = V1 + "/admin/channels/robot-message";
    /** Employees who authorized sending as themselves on a channel (admins). */
    public static final String ADMIN_CHANNEL_EMPLOYEE_IDENTITY = V1 + "/admin/channels/employee-identity";

    public static final String TASKS = V1 + "/tasks";

    /** Work files: what agents produced (documents, images, videos). */
    public static final String FILES = V1 + "/files";
    public static final String PROJECTS = V1 + "/projects";
    public static final String REQUIREMENTS = V1 + "/requirements";
    /** Where the company's requirements live and how the external tool is mapped (admins). */
    /** How the company's and each project's names and terms are written (subtitles spell by it). */
    public static final String GLOSSARY = V1 + "/glossary";
    /** The company's Workers, managed by admins. */
    public static final String WORKERS = V1 + "/workers";
    public static final String SANDBOXES = V1 + "/sandboxes";
    /** The tokens new Workers register with (the platform operator's; several may exist). */
    public static final String WORKER_TOKENS = WORKERS + "/registration-tokens";
    /** The signed-in employee's own computers (personal Workers). */
    public static final String MY_COMPUTERS = V1 + "/my-computers";
    /** The WebSocket endpoint for Worker registration and heartbeats; kept outside the Worker resource namespace. */
    public static final String WORKER_CONNECT = V1 + "/worker/connect";
    /** The cluster's routers, for a Worker to connect to each (docs/prd/superagent-cluster.html). */
    public static final String WORKER_ROUTERS = V1 + "/worker/routers";
    /**
     * Where Workers installed before the endpoint moved still connect, and must keep connecting: it is also the way
     * their self-update reaches them, so without it each one would have to be reinstalled by hand.
     */
    public static final String WORKER_CONNECT_LEGACY = WORKERS + "/connect";
    /** A large file between the control plane and a Worker: a one-time slot, with the Worker's token. */
    public static final String WORKER_TRANSFER = WORKERS + "/transfer";
    /** A run's files, for its Worker's file MCP: with the run's own token (v0.4 §3). */
    public static final String RUN_FILES = "/worker-api/runs/{run}/files";
    /** A run's upload in parts: started, each part, finished. */
    public static final String RUN_UPLOADS = RUN_FILES + "/uploads";
    public static final String FILE_FOLDERS = FILES + "/folders";
    public static final String PROJECT_FOLDERS = FILES + "/project-folders";

    /** Saved prompts that run as tasks by schedule or API call. */
    public static final String AUTOMATIONS = V1 + "/automations";

    public static final String AUTH = V1 + "/auth";
    public static final String AUTH_PHONE_CODE = AUTH + "/phone/code";
    public static final String AUTH_PHONE_LOGIN = AUTH + "/phone/login";
    public static final String AUTH_PASSWORD_RESET = AUTH + "/password/reset";
    /** Accepting an invitation: no account exists yet, so the token is the credential. */
    public static final String AUTH_INVITATIONS = AUTH + "/invitations";
    /** SSO sign-in: providers, start and callback (public; the state and the provider prove the caller). */
    public static final String AUTH_SSO = AUTH + "/sso";
    public static final String AUTH_LOGIN_OPTIONS = AUTH + "/login-options";
    /** The signed-in user's own account (avatar, password). */
    public static final String ACCOUNT = V1 + "/account";
    /** The signed-in user's personal memory: facts only they (or their SuperAgent) write; every agent may read. */
    public static final String ACCOUNT_MEMORY = ACCOUNT + "/memory";

    /** Registering an organization (open to anyone, before signing in). */
    public static final String ORGS = V1 + "/orgs";
    /** Anyone's avatar, for any signed-in user. */
    public static final String AVATARS = V1 + "/avatars";

    public static final String USERS = V1 + "/users";

    /** Platform-wide figures for administrators. */
    public static final String ANALYTICS = V1 + "/admin/analytics";
    /** The caller's own token usage. */
    public static final String USAGE = V1 + "/usage";
    /** "Confirm for me": the caller's rules and records. */
    public static final String PROXY_CONFIRM = V1 + "/proxy-confirm";
    /** What automated advancement did for the caller, and the switch that stops it. */
    public static final String ADVANCEMENT = V1 + "/advancement";
    /** Knowledge bases: configured sources, their health, per-person authorisation, and the one search. */
    public static final String KNOWLEDGE = V1 + "/knowledge";

    /** Speech-to-text settings (auto-transcription of channel voice messages, length cap). */
    public static final String MEDIA = V1 + "/media";
    /** Every proxy confirmation in the company (admins, read-only). */

    /** Everyone's token usage (admins). */
    public static final String ADMIN_USAGE = V1 + "/admin/usage";

    /** The organisation: managers and teams (admin). */
    public static final String ORG = V1 + "/org";

    /** The company's directory change callback: open to the internet, verified per provider and company. */
    public static final String ORG_SYNC_CALLBACK = V1 + "/org-sync/callback";

    /** The company's departments as every employee sees them (pickers: project visibility), without the member list. */
    public static final String DIRECTORY = V1 + "/directory";
    /** Where Files keeps content: the store new files go to, and each store's settings (admin). */
    public static final String FILE_STORAGE = V1 + "/admin/file-storage";
    /** The cluster: nodes, leases, and draining this router (admin). */
    public static final String CLUSTER = V1 + "/admin/cluster";
    /** What each model that can run costs (admins). */
    public static final String ADMIN_MODEL_PRICES = V1 + "/admin/model-prices";
    public static final String ADMIN_API_KEYS = V1 + "/admin/api-keys";
    /** Open API tokens for external callers (admin): list, issue, revoke. */
    public static final String ADMIN_API_TOKENS = V1 + "/admin/api-tokens";
    /** The models a chat may be switched to, for every signed-in user. */
    public static final String CHAT_MODELS = V1 + "/chat-models";

    /** Next-reply prediction for the composer (ghost text); never stored. */
    public static final String CHAT_SUGGEST = V1 + "/chat/suggest";

    /** Model-vendor CLIs (claude, codex, ...) the runtime can call. */
    public static final String PROVIDERS = V1 + "/providers";

    /** Platform-wide default configuration (e.g. the Agent chat model). */
    public static final String SETTINGS = V1 + "/settings";

    /** Company model-gateway policy (managed CLI list); admin write, same auth as other settings writes. */
    public static final String SETTINGS_GATEWAY = SETTINGS + "/gateway";
    /** Internal gateway keys of the company's people: list, rotate, revoke (admins). */
    public static final String SETTINGS_GATEWAY_KEYS = SETTINGS_GATEWAY + "/keys";
    public static final String LOGIN_SETTINGS = SETTINGS + "/login";
    /** Sends a test SMS through the saved SMS provider and records that it worked (admin). */
    public static final String LOGIN_SMS_VERIFY = LOGIN_SETTINGS + "/sms/verify";
    /** SSO settings on the login configuration page: the OIDC provider and which methods are ready. */
    public static final String LOGIN_SSO = LOGIN_SETTINGS + "/sso";
    /** Company-wide settings for outside systems (GitHub, Feishu); administrators only. */
    public static final String INTEGRATIONS = V1 + "/admin/integrations";
    /** The company logo; public, since the sign-in page shows it. */
    public static final String BRANDING_LOGO = V1 + "/branding/logo";
    /** Whether a company logo replaces the bundled one (public: the sign-in page asks before anyone is signed in). */
    public static final String BRANDING_CUSTOM = V1 + "/branding/custom";

    /** OAuth authorize/callback endpoints for connectors that use a provider handshake. */
    public static final String OAUTH = V1 + "/oauth";


    /** Shared skills (working standards) that agents and tasks follow. */
    public static final String SKILLS = V1 + "/skills";
    public static final String WORK_TYPES = V1 + "/worktypes";

    /** Messages received on the user's behalf (their Feishu bot, ...), triage, and extracted to-dos. */
    public static final String INBOX = V1 + "/inbox";

    /** The signed-in user's to-do home page: decisions, actions, finished work, heads-ups. */
    public static final String NOTICES = V1 + "/notices";

    /** Unified notifications and alerts: records, channels, routes, silences and detectors (admins). */
    public static final String NOTIFICATIONS = V1 + "/notifications";

    /** Where a company's monitoring system pushes alerts; the token in the path names the company, no session. */
    public static final String ALERT_INBOUND = V1 + "/alerts/inbound";

    /** Traces, spans, cost and quality for tasks and conversations. */
    public static final String OBSERVABILITY = V1 + "/observability";

    /** The company's audit trail: admins see all of it, a member only their own sign-ins. */
    public static final String AUDIT = V1 + "/audit";

    /** The company's permission source, built-in rules and the decision simulator (admins). */
    public static final String ADMIN_PERMISSION = V1 + "/admin/permission";

    /** Company built-in MCP: systems, operations (tools), call log (admins). */
    public static final String ADMIN_COMPANY_MCP = V1 + "/admin/company-mcp";

    /** Company built-in MCP: write / destructive calls waiting for their initiator to confirm (any signed-in user). */
    public static final String COMPANY_MCP_CONFIRMATIONS = V1 + "/company-mcp/confirmations";

    /** Company built-in MCP: an employee's own connection (personal token) to a system, on the Connectors page. */
    public static final String COMPANY_MCP_CONNECTIONS = V1 + "/company-mcp/connections";

    /** Admin employee handover: preview and execute ownership transfer. */
    public static final String HANDOVER = V1 + "/admin/handover";

    /** The company asset ledger: catalog, counts, and reconcile. */
    public static final String ASSETS = V1 + "/assets";

    private ApiPaths() {
    }
}
