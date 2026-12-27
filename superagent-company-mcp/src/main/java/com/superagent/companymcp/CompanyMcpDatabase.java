package com.superagent.companymcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.companymcp.CompanyMcpOperation;
import com.superagent.core.companymcp.CompanyMcpSystem;
import com.superagent.core.net.EgressDeniedException;
import com.superagent.core.net.EgressGuard;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only database systems (docs/superagent-company-mcp.html §16.3): an operation is a parameterized SQL template
 * ({@code method=SQL}, SQL in {@code path}), only at {@code read} risk. Parameters are bound as values only never
 * spliced into identifiers; the connection is read-only, in a transaction that is rolled back, with a row cap and a
 * query timeout. The system's address is the JDBC URL ({@code jdbc:postgresql:} / {@code jdbc:mysql:} /
 * {@code jdbc:h2:}), and the company credential (Basic) is {@code user:password} of a read-only account.
 */
final class CompanyMcpDatabase {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PARAM = Pattern.compile(":([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern READ_ONLY_START = Pattern.compile("(?is)^\\s*(select|with|show|explain|describe)\\b");
    private static final Pattern WRITE_KEYWORD = Pattern.compile("(?i)\\b(insert|update|delete|merge|drop|alter|create|"
            + "truncate|grant|revoke|call|copy|vacuum|reindex|lock|do|execute|prepare|deallocate|comment|refresh|"
            + "attach|detach|pragma|replace|rename|set)\\b");
    private static final int DEFAULT_MAX_ROWS = 100;
    private static final int MAX_ROWS_CAP = 1000;
    private static final int DEFAULT_TIMEOUT_SECONDS = 10;

    record Result(String text) {
    }

    record HostPort(String host, int port) {
    }

    /** A checked JDBC address: only host, port and database name (empty host: a local H2 test database). */
    record ParsedUrl(String kind, String host, int port, String url) {
    }

    static final class Failure extends RuntimeException {
        Failure(String message) {
            super(message);
        }
    }

    private CompanyMcpDatabase() {
    }

    /** Whether the JDBC URL is one this adapter accepts; malformed or unsupported URLs are refused. */
    static boolean supportedUrl(String url) {
        try {
            parseUrl(url);
            return true;
        } catch (Failure e) {
            return false;
        }
    }

    /** The checked address, or {@link Failure} saying why it is refused. */
    static String checkUrl(String url) {
        return parseUrl(url).url();
    }

    /**
     * Parses and checks the JDBC address. Only the host, an optional port and the database name are allowed: query
     * parameters and driver properties ({@code ?…}, {@code ;…}, {@code #…}), credentials and whitespace are refused,
     * because they could turn a saved system into arbitrary driver behaviour (SSRF, file reads, code loading).
     * H2 is limited to in-memory test databases by name.
     */
    static ParsedUrl parseUrl(String raw) {
        String url = raw == null ? "" : raw.strip();
        if (url.isEmpty()) {
            throw new Failure("数据库地址不能为空");
        }
        if (url.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))
                || url.indexOf('?') >= 0 || url.indexOf(';') >= 0 || url.indexOf('&') >= 0
                || url.indexOf('@') >= 0 || url.indexOf('#') >= 0 || url.indexOf('=') >= 0) {
            throw new Failure("JDBC 地址只能包含主机、端口和库名，不能带查询参数、属性或凭据");
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:h2:")) {
            String name = url.substring("jdbc:h2:mem:".length());
            if (!lower.startsWith("jdbc:h2:mem:") || !name.matches("[A-Za-z0-9_]+")) {
                throw new Failure("H2 地址只支持 jdbc:h2:mem:<字母数字名>（仅用于测试）");
            }
            return new ParsedUrl("h2", null, -1, url);
        }
        String kind;
        String rest;
        int defaultPort;
        if (lower.startsWith("jdbc:postgresql://")) {
            kind = "postgresql";
            rest = url.substring("jdbc:postgresql://".length());
            defaultPort = 5432;
        } else if (lower.startsWith("jdbc:mysql://")) {
            kind = "mysql";
            rest = url.substring("jdbc:mysql://".length());
            defaultPort = 3306;
        } else {
            throw new Failure("数据库地址需是以 jdbc:postgresql:// 或 jdbc:mysql:// 开头的 JDBC URL");
        }
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash == rest.length() - 1) {
            throw new Failure("JDBC 地址应包含主机和数据库名（如 jdbc:postgresql://host:5432/db）");
        }
        String authority = rest.substring(0, slash);
        String database = rest.substring(slash + 1);
        if (!database.matches("[A-Za-z0-9_.$-]+")) {
            throw new Failure("JDBC 地址里的数据库名不合法");
        }
        String host;
        int port = defaultPort;
        if (authority.startsWith("[")) { // IPv6 literal
            int close = authority.indexOf(']');
            if (close <= 0) {
                throw new Failure("JDBC 地址里的主机不合法");
            }
            host = authority.substring(1, close);
            if (!host.matches("[0-9A-Fa-f:.]+")) {
                throw new Failure("JDBC 地址里的主机不合法");
            }
            if (close + 1 < authority.length()) {
                if (authority.charAt(close + 1) != ':') {
                    throw new Failure("JDBC 地址里的端口不合法");
                }
                port = parsePort(authority.substring(close + 2), -1);
            }
        } else {
            int colon = authority.indexOf(':');
            if (colon != authority.lastIndexOf(':')) {
                throw new Failure("JDBC 地址里的主机或端口不合法");
            }
            host = colon >= 0 ? authority.substring(0, colon) : authority;
            if (colon >= 0) {
                port = parsePort(authority.substring(colon + 1), -1);
            }
            if (!host.matches("[A-Za-z0-9._-]+")) {
                throw new Failure("JDBC 地址里的主机不合法");
            }
        }
        if (port <= 0 || port > 65535) {
            throw new Failure("JDBC 地址里的端口不合法");
        }
        return new ParsedUrl(kind, host, port, url);
    }

    private static int parsePort(String value, int fallback) {
        if (!value.matches("[0-9]{1,5}")) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * The host and port of the database from the JDBC URL, or null for a local database (H2 in-memory) that has no
     * network address.
     */
    static HostPort hostPort(String url) {
        ParsedUrl parsed = parseUrl(url);
        return parsed.host() == null ? null : new HostPort(parsed.host(), parsed.port());
    }

    /** Egress and host-whitelist policy, the same as HTTP systems; a local database needs allowPrivate. */
    static void checkNetwork(CompanyMcpSystem system) {
        ParsedUrl parsed = parseUrl(system.baseUrl());
        JsonNode cfg = parse(system.configJson());
        boolean allowPrivate = cfg != null && cfg.path("allowPrivate").asBoolean(false);
        if (parsed.host() == null) {
            if (!allowPrivate) {
                throw new Failure("本地数据库地址需要在配置里设置 allowPrivate");
            }
            return;
        }
        try {
            (allowPrivate ? EgressGuard.ANY : EgressGuard.PUBLIC_ONLY).check("https://" + parsed.host() + "/");
        } catch (EgressDeniedException e) {
            throw new Failure("不允许访问这个地址：" + e.getMessage());
        }
        CompanyMcpGrpc.checkHostWhitelist(cfg, parsed.host());
    }

    /** Parameter names in the SQL template, in the order they appear (each becomes a {@code ?} placeholder). */
    static List<String> paramNames(String sql) {
        List<String> names = new ArrayList<>();
        Matcher m = PARAM.matcher(sql == null ? "" : sql);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    /** The SQL template after the read-only rules; throws {@link Failure} when it isn't one single read query. */
    static String checkReadOnlyTemplate(String sql) {
        String s = sql == null ? "" : sql.strip();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).strip();
        }
        if (s.isEmpty()) {
            throw new Failure("SQL 模板为空");
        }
        if (s.contains(";")) {
            throw new Failure("只允许单条只读查询");
        }
        if (!READ_ONLY_START.matcher(s).find()) {
            throw new Failure("只允许 SELECT / WITH / SHOW / EXPLAIN / DESCRIBE 只读查询");
        }
        if (WRITE_KEYWORD.matcher(s).find()) {
            throw new Failure("只允许只读查询");
        }
        if (paramNames(s).contains("")) {
            throw new Failure("SQL 参数名不合法");
        }
        return s;
    }

    static Result query(CompanyMcpSystem system, CompanyMcpOperation op, JsonNode args, String user, String password,
                        long maxBytes) {
        if (!CompanyMcpOperation.RISK_READ.equals(op.risk())) {
            throw new Failure("数据库操作只允许只读查询（risk=read）");
        }
        String sql = checkReadOnlyTemplate(op.path());
        List<String> names = paramNames(sql);
        StringBuilder jdbc = new StringBuilder();
        Matcher m = PARAM.matcher(sql);
        int last = 0;
        while (m.find()) {
            jdbc.append(sql, last, m.start()).append('?');
            last = m.end();
        }
        jdbc.append(sql.substring(last));
        List<Object> values = new ArrayList<>();
        for (String n : names) {
            JsonNode v = args == null ? null : args.get(n);
            if (v == null || v.isNull() || v.isMissingNode()) {
                throw new Failure("缺少参数：" + n);
            }
            values.add(bindable(n, v));
        }
        JsonNode db = databaseConfig(system);
        int maxRows = clamp(db == null ? DEFAULT_MAX_ROWS : db.path("maxRows").asInt(DEFAULT_MAX_ROWS), 1, MAX_ROWS_CAP);
        return runQuery(system, jdbc.toString(), values, maxRows, user, password, maxBytes);
    }

    /** Default tool: one read-only statement the agent wrote, checked and capped like any other query. */
    static Result queryAny(CompanyMcpSystem system, String sql, Integer limit, String user, String password,
                           long maxBytes) {
        String checked = checkReadOnlyTemplate(sql);
        JsonNode db = databaseConfig(system);
        int cap = clamp(db == null ? DEFAULT_MAX_ROWS : db.path("maxRows").asInt(DEFAULT_MAX_ROWS), 1, MAX_ROWS_CAP);
        int maxRows = limit == null || limit <= 0 ? cap : clamp(limit, 1, MAX_ROWS_CAP);
        return runQuery(system, checked, List.of(), maxRows, user, password, maxBytes);
    }

    /** Default tool: the tables and views of the database. */
    static Result tables(CompanyMcpSystem system, String user, String password, long maxBytes) {
        String kind = parseUrl(system.baseUrl()).kind();
        String sql = "SELECT table_name, table_type FROM information_schema.tables WHERE table_schema = "
                + currentSchema(kind) + " ORDER BY table_name";
        return runQuery(system, sql, List.of(), 500, user, password, maxBytes);
    }

    /** Default tool: the columns of one table (or {@code schema.table}); the table name is a bound value. */
    static Result describe(CompanyMcpSystem system, String table, String user, String password, long maxBytes) {
        String name = table == null ? "" : table.strip();
        if (name.isEmpty()) {
            throw new Failure("缺少参数：table");
        }
        String schema = null;
        int dot = name.indexOf('.');
        if (dot > 0 && dot == name.lastIndexOf('.')) {
            schema = name.substring(0, dot);
            name = name.substring(dot + 1);
        }
        if (!name.matches("[A-Za-z_][A-Za-z0-9_$]{0,127}")
                || (schema != null && !schema.matches("[A-Za-z_][A-Za-z0-9_$]{0,63}"))) {
            throw new Failure("表名不合法：" + table);
        }
        List<Object> values = new ArrayList<>();
        String schemaCond;
        if (schema != null) {
            schemaCond = "table_schema = ?";
            values.add(schema);
        } else {
            schemaCond = "table_schema = " + currentSchema(parseUrl(system.baseUrl()).kind());
        }
        values.add(name);
        String sql = "SELECT column_name, data_type, is_nullable FROM information_schema.columns WHERE " + schemaCond
                + " AND LOWER(table_name) = LOWER(?) ORDER BY ordinal_position";
        return runQuery(system, sql, values, 500, user, password, maxBytes);
    }

    private static String currentSchema(String kind) {
        return switch (kind) {
            case "mysql" -> "DATABASE()";
            case "h2" -> "'PUBLIC'";
            default -> "current_schema()";
        };
    }

    private static JsonNode databaseConfig(CompanyMcpSystem system) {
        JsonNode cfg = parse(system.configJson());
        return cfg == null ? null : cfg.path("database");
    }

    /** Runs one checked read-only statement on a read-only, rolled-back connection and shapes the result. */
    private static Result runQuery(CompanyMcpSystem system, String jdbc, List<Object> values, int maxRows,
                                   String user, String password, long maxBytes) {
        String url = parseUrl(system.baseUrl()).url();
        checkNetwork(system);
        JsonNode db = databaseConfig(system);
        int timeoutSeconds = clamp(db == null ? DEFAULT_TIMEOUT_SECONDS
                : db.path("queryTimeoutSeconds").asInt(DEFAULT_TIMEOUT_SECONDS), 1, 60);
        Connection conn;
        try {
            conn = DriverManager.getConnection(url, user, password);
        } catch (SQLException e) {
            throw new Failure("连接数据库失败：" + CompanyMcpGrpc.firstLine(e.getMessage()));
        }
        try {
            conn.setReadOnly(true);
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(jdbc)) {
                ps.setMaxRows(maxRows + 1);
                ps.setQueryTimeout(timeoutSeconds);
                for (int i = 0; i < values.size(); i++) {
                    ps.setObject(i + 1, values.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int cols = md.getColumnCount();
                    List<String> columns = new ArrayList<>();
                    for (int c = 1; c <= cols; c++) {
                        columns.add(md.getColumnLabel(c));
                    }
                    List<Map<String, Object>> rows = new ArrayList<>();
                    boolean truncated = false;
                    while (rs.next()) {
                        if (rows.size() >= maxRows) {
                            truncated = true;
                            break;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int c = 1; c <= cols; c++) {
                            row.put(columns.get(c - 1), jsonValue(rs.getObject(c)));
                        }
                        rows.add(row);
                    }
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("columns", columns);
                    out.put("rows", rows);
                    if (truncated) {
                        out.put("truncated", true);
                    }
                    String text;
                    try {
                        text = JSON.writeValueAsString(out);
                    } catch (Exception e) {
                        throw new Failure("无法生成查询结果");
                    }
                    return new Result(clip(text, maxBytes));
                }
            } finally {
                try {
                    conn.rollback(); // nothing a read-only query does is kept
                } catch (SQLException ignored) {
                    // closing anyway
                }
            }
        } catch (SQLException e) {
            throw new Failure("查询失败：" + CompanyMcpGrpc.firstLine(e.getMessage()));
        } finally {
            try {
                conn.close();
            } catch (SQLException ignored) {
                // nothing left to do
            }
        }
    }

    /** "Test connection": connect with the configured account and run a bare read query. */
    static void ping(CompanyMcpSystem system, String user, String password, long timeoutMs) {
        checkNetwork(system);
        String url = parseUrl(system.baseUrl()).url();
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            conn.setReadOnly(true);
            try (var st = conn.createStatement()) {
                st.setQueryTimeout((int) Math.max(1, Math.min(60, timeoutMs / 1000)));
                try (ResultSet rs = st.executeQuery("SELECT 1")) {
                    rs.next();
                }
            }
        } catch (SQLException e) {
            throw new Failure("连接数据库失败：" + CompanyMcpGrpc.firstLine(e.getMessage()));
        }
    }

    private static Object bindable(String name, JsonNode v) {
        if (v.isTextual()) {
            return v.asText();
        }
        if (v.isBoolean()) {
            return v.asBoolean();
        }
        if (v.isIntegralNumber()) {
            return v.canConvertToLong() ? (Object) v.asLong() : v.bigIntegerValue();
        }
        if (v.isFloatingPointNumber()) {
            return v.decimalValue();
        }
        throw new Failure("参数 " + name + " 必须是标量值");
    }

    private static Object jsonValue(Object v) {
        if (v == null || v instanceof Number || v instanceof Boolean || v instanceof String) {
            return v;
        }
        if (v instanceof byte[] b) {
            return Base64.getEncoder().encodeToString(b);
        }
        return String.valueOf(v);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String clip(String text, long maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int len = (int) Math.max(0, maxBytes);
        while (len > 0 && (bytes[len] & 0xC0) == 0x80) {
            len--;
        }
        return new String(bytes, 0, len, StandardCharsets.UTF_8) + "\n…（结果过长，已截断）";
    }

    private static JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }
}
