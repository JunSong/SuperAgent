package com.superagent.companymcp;

import com.superagent.core.companymcp.CompanyMcpCall;
import com.superagent.core.companymcp.CompanyMcpCallStore;
import com.superagent.core.companymcp.CompanyMcpOperation;
import com.superagent.core.companymcp.CompanyMcpOperationStore;
import com.superagent.api.companymcp.CompanyMcpDtos;
import com.superagent.core.companymcp.CompanyMcpSystem;
import com.superagent.core.companymcp.CompanyMcpSystemStore;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exporting a configuration document, previewing an import (diff by system name and tool key) and applying it. */
class CompanyMcpAdminServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    private static final class Systems implements CompanyMcpSystemStore {
        final Map<String, CompanyMcpSystem> rows = new LinkedHashMap<>();
        @Override public List<CompanyMcpSystem> list() { return List.copyOf(rows.values()); }
        @Override public Optional<CompanyMcpSystem> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public CompanyMcpSystem save(CompanyMcpSystem s) { rows.put(s.id(), s); return s; }
        @Override public void delete(String id) { rows.remove(id); }
    }

    private static final class Operations implements CompanyMcpOperationStore {
        final Map<String, CompanyMcpOperation> rows = new LinkedHashMap<>();
        @Override public List<CompanyMcpOperation> list() { return List.copyOf(rows.values()); }
        @Override public List<CompanyMcpOperation> ofSystem(String systemId) {
            return rows.values().stream().filter(o -> o.systemId().equals(systemId)).toList();
        }
        @Override public Optional<CompanyMcpOperation> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Optional<CompanyMcpOperation> findByKey(String key) {
            return rows.values().stream().filter(o -> o.key().equals(key)).findFirst();
        }
        @Override public CompanyMcpOperation save(CompanyMcpOperation o) { rows.put(o.id(), o); return o; }
        @Override public void delete(String id) { rows.remove(id); }
    }

    private static final class Calls implements CompanyMcpCallStore {
        @Override public void append(CompanyMcpCall c) { }
        @Override public List<CompanyMcpCall> list(String systemId, String tool, String userId, String status, int limit) {
            return List.of();
        }
    }

    private final Systems systems = new Systems();
    private final Operations operations = new Operations();
    private CompanyMcpAdminService admin;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        admin = new CompanyMcpAdminService(systems, operations, new Calls());
        systems.save(new CompanyMcpSystem("s1", "工单", "说明", "tickets", "https://tickets.example/api",
                CompanyMcpSystem.AUTH_BEARER, "c:secret-token-cipher", "{\"allowPrivate\":true}", true,
                "root", "root", NOW, NOW));
        operations.save(new CompanyMcpOperation("o1", "s1", "ticket_get", "查工单", "按编号查", "GET", "/tickets/{id}",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]}",
                null, "read", true, "root", "root", NOW, NOW));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void exportHasSystemsAndToolsButNeverACredentialAndRoundTripsWithoutChanges() {
        for (String format : List.of("yaml", "json")) {
            var doc = admin.exportConfig(format);
            assertThat(doc.format()).isEqualTo(format);
            assertThat(doc.content()).contains("工单", "ticket_get", "credentialSet: true".equals("x") ? "x" : "credentialSet");
            assertThat(doc.content()).doesNotContain("c:secret-token-cipher");
            var preview = admin.previewConfig(doc.content());
            assertThat(preview.warnings()).isEmpty();
            assertThat(preview.systems()).singleElement().satisfies(s -> {
                assertThat(s.action()).isEqualTo("same");
                assertThat(s.operations()).singleElement().satisfies(o -> assertThat(o.action()).isEqualTo("same"));
            });
        }
    }

    @Test
    void importingCreatesWhatIsNewAndUpdatesWhatDiffersWhileKeepingSwitchesAndCredentials() {
        String doc = """
                version: 1
                systems:
                  - name: 工单
                    description: 新说明
                    baseUrl: https://tickets.example/api
                    authMethod: BEARER
                    config: {"allowPrivate": true}
                    enabled: true
                    tools:
                      - key: ticket_get
                        name: 查工单
                        description: 按编号查（新）
                        method: GET
                        path: /tickets/{id}
                        paramsSchema: {"type":"object","properties":{"id":{"type":"string"}},"required":["id"]}
                        risk: read
                        enabled: false
                      - key: ticket_close
                        name: 关工单
                        method: POST
                        path: /tickets/{id}/close
                        paramsSchema: {"type":"object","properties":{"id":{"type":"string"}},"required":["id"]}
                        risk: write
                        enabled: true
                  - name: 新系统
                    baseUrl: https://new.example/api
                    authMethod: BEARER
                    enabled: false
                    tools: []
                """;
        var preview = admin.previewConfig(doc);
        assertThat(preview.systems()).hasSize(2);
        var s1 = preview.systems().get(0);
        assertThat(s1.action()).isEqualTo("update");
        assertThat(s1.operations()).extracting(o -> o.key() + ":" + o.action())
                .containsExactly("ticket_get:update", "ticket_close:create");
        assertThat(preview.systems().get(1).action()).isEqualTo("create");

        var result = admin.importConfig(doc, "root");
        assertThat(result.systemsCreated()).isEqualTo(1);
        assertThat(result.systemsUpdated()).isEqualTo(1);
        assertThat(result.operationsCreated()).isEqualTo(1);
        assertThat(result.operationsUpdated()).isEqualTo(1);
        assertThat(result.warnings()).anyMatch(w -> w.contains("新系统") && w.contains("凭据"));

        // The system keeps its stored credential; the existing tool keeps its enabled switch.
        CompanyMcpSystem saved = systems.rows.get("s1");
        assertThat(saved.description()).isEqualTo("新说明");
        assertThat(saved.credentialCipher()).isEqualTo("c:secret-token-cipher");
        assertThat(operations.findByKey("ticket_get").orElseThrow().description()).isEqualTo("按编号查（新）");
        assertThat(operations.findByKey("ticket_get").orElseThrow().enabled()).isTrue();
        assertThat(operations.findByKey("ticket_close").orElseThrow().enabled()).isTrue();
        // The new system has no credential yet.
        assertThat(systems.rows.values().stream().filter(s -> s.name().equals("新系统")).findFirst().orElseThrow()
                .credentialCipher()).isNull();

        // Re-importing the same document changes nothing more.
        var again = admin.importConfig(doc, "root");
        assertThat(again.systemsCreated() + again.systemsUpdated()).isZero();
        assertThat(again.operationsCreated() + again.operationsUpdated()).isZero();
    }

    @Test
    void oauthSystemsKeepTheirAppEncryptedNeverExportTheSecretAndKeepItOnReimport() {
        SecretCipher cipher = mock(SecretCipher.class);
        when(cipher.encrypt(anyString())).thenAnswer(i -> "enc:" + i.getArgument(0));
        admin.setCipher(cipher);
        String config = "{\"oauth\":{\"authorizeUrl\":\"https://idp.example/authorize\","
                + "\"tokenUrl\":\"https://idp.example/token\",\"clientId\":\"app\",\"scopes\":\"read\"}}";
        var saved = admin.saveSystem(null, new CompanyMcpDtos.SystemInput("OAuth 系统", null, null,
                "https://oauth.example/api", "OAUTH", "client-secret", config, true), "root");
        assertThat(saved.credentialCipher()).isNull(); // no company credential for OAuth
        assertThat(CompanyMcpOAuthApp.of(saved.configJson()).clientSecretCipher()).isEqualTo("enc:client-secret");

        // Left blank while editing the same app: the stored secret stays; a different app drops it.
        String scoped = config.replace("\"read\"", "\"read write\"");
        var edited = admin.saveSystem(saved.id(), new CompanyMcpDtos.SystemInput("OAuth 系统", null, null,
                "https://oauth.example/api", "OAUTH", "", scoped, true), "root");
        assertThat(CompanyMcpOAuthApp.of(edited.configJson()).clientSecretCipher()).isEqualTo("enc:client-secret");
        assertThat(CompanyMcpOAuthApp.of(edited.configJson()).scopes()).isEqualTo("read write");

        // The app's URLs must be https, and the oauth block is required.
        assertThatThrownBy(() -> admin.saveSystem(null, new CompanyMcpDtos.SystemInput("坏的", null, null,
                "https://oauth.example/api", "OAUTH", null,
                "{\"oauth\":{\"authorizeUrl\":\"https://idp.example/a\",\"tokenUrl\":\"http://idp.example/t\","
                        + "\"clientId\":\"app\"}}", true), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("https");
        assertThatThrownBy(() -> admin.saveSystem(null, new CompanyMcpDtos.SystemInput("缺配置", null, null,
                "https://oauth.example/api", "OAUTH", null, null, true), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("oauth");

        // Export carries the app but not the secret; preview sees the same system and import keeps the secret.
        var doc = admin.exportConfig("json");
        assertThat(doc.content()).doesNotContain("clientSecretCipher").doesNotContain("enc:client-secret");
        assertThat(admin.previewConfig(doc.content()).systems()).filteredOn(d -> d.name().equals("OAuth 系统"))
                .singleElement().satisfies(d -> assertThat(d.action()).isEqualTo("same"));
        admin.importConfig(doc.content(), "root");
        assertThat(CompanyMcpOAuthApp.of(systems.rows.get(saved.id()).configJson()).clientSecretCipher())
                .isEqualTo("enc:client-secret");
    }

    @Test
    void protocolSystemsAndOperationsAreValidatedByTheirProtocol() {
        // gRPC: needs the grpc settings block, grpcs unless allowPrivate, RPC method with /Service/Method.
        assertThatThrownBy(() -> admin.saveSystem(null, new CompanyMcpDtos.SystemInput("g", null, null,
                "grpc://h:50051", "NONE", null, null, true), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("grpc");
        var grpc = admin.saveSystem(null, new CompanyMcpDtos.SystemInput("g", null, null, "grpc://h:50051", "NONE",
                null, "{\"allowPrivate\":true,\"grpc\":{}}", true), "root");
        assertThatThrownBy(() -> admin.saveOperation(null, grpc.id(), new CompanyMcpDtos.OperationInput("g_get", null,
                null, "GET", "/x", null, null, "read", true), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("RPC");
        var gop = admin.saveOperation(null, grpc.id(), new CompanyMcpDtos.OperationInput("g_get", null, null, "RPC",
                "/test.EchoService/Echo", null, null, "read", true), "root");
        assertThat(gop.method()).isEqualTo("RPC");

        // SQL: a jdbc address, SQL method, read risk only, every :parameter declared in the schema.
        assertThatThrownBy(() -> admin.saveSystem(null, new CompanyMcpDtos.SystemInput("d", null, null,
                "https://db.example", "NONE", null, "{\"protocol\":\"sql\"}", true), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("jdbc");
        var db = admin.saveSystem(null, new CompanyMcpDtos.SystemInput("d", null, null,
                "jdbc:postgresql://db.example:5432/app", "NONE", null, "{\"protocol\":\"sql\"}", true), "root");
        assertThatThrownBy(() -> admin.saveOperation(null, db.id(), new CompanyMcpDtos.OperationInput("d_q", null,
                null, "SQL", "SELECT 1", null, null, "write", true), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("read");
        assertThatThrownBy(() -> admin.saveOperation(null, db.id(), new CompanyMcpDtos.OperationInput("d_q", null,
                null, "SQL", "SELECT * FROM t WHERE id = :id", "{\"type\":\"object\",\"properties\":{}}", null,
                "read", true), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未在参数定义中声明：id");
        var dq = admin.saveOperation(null, db.id(), new CompanyMcpDtos.OperationInput("d_q", null, null, "SQL",
                "SELECT * FROM t WHERE id = :id",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"}}}", null, "read", true),
                "root");
        assertThat(dq.path()).contains(":id");

        // Both protocols round-trip through export and preview.
        var doc = admin.exportConfig("json");
        assertThat(admin.previewConfig(doc.content()).systems()).extracting(d -> d.name()).contains("g", "d");
    }

    @Test
    void databaseAndKafkaResourcesComeWithTheirDefaultTools() {
        var db = admin.saveSystem(null, new CompanyMcpDtos.SystemInput("订单库", "订单数据", null,
                "jdbc:mysql://db.example:3306/orders", "NONE", null,
                "{\"protocol\":\"sql\",\"slug\":\"orders\"}", true, "mysql"), "root");
        assertThat(admin.operations(db.id())).extracting(CompanyMcpOperation::key)
                .containsExactlyInAnyOrder("orders_query", "orders_tables", "orders_describe");
        assertThat(admin.operations(db.id())).filteredOn(o -> o.key().equals("orders_query")).singleElement()
                .satisfies(o -> {
                    assertThat(o.method()).isEqualTo("SQL_QUERY");
                    assertThat(o.risk()).isEqualTo("read");
                    assertThat(o.enabled()).isTrue();
                });
        // Tool names are company-wide: the same resource id cannot be used twice.
        assertThatThrownBy(() -> admin.saveSystem(null, new CompanyMcpDtos.SystemInput("另一个库", null, null,
                "jdbc:mysql://db.example:3306/other", "NONE", null,
                "{\"protocol\":\"sql\",\"slug\":\"orders\"}", true, "mysql"), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("工具名已被使用");
        // A database or Kafka resource needs its id — the tool name prefix.
        assertThatThrownBy(() -> admin.saveSystem(null, new CompanyMcpDtos.SystemInput("无标识", null, null,
                "jdbc:mysql://db.example:3306/x", "NONE", null, "{\"protocol\":\"sql\"}", true, "mysql"), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("资源标识");

        var kafka = admin.saveSystem(null, new CompanyMcpDtos.SystemInput("事件流", null, null,
                "kafka://broker.example:9092", "NONE", null,
                "{\"protocol\":\"kafka\",\"slug\":\"events\"}", true, "kafka"), "root");
        assertThat(admin.operations(kafka.id())).extracting(CompanyMcpOperation::key)
                .containsExactlyInAnyOrder("events_topics", "events_read", "events_produce");
        assertThat(admin.operations(kafka.id())).filteredOn(o -> o.key().equals("events_produce")).singleElement()
                .satisfies(o -> {
                    assertThat(o.risk()).isEqualTo("write");
                    assertThat(o.enabled()).isFalse(); // a write tool: off until an administrator turns it on
                });
        assertThatThrownBy(() -> admin.saveSystem(null, new CompanyMcpDtos.SystemInput("k", null, null,
                "https://broker.example:9092", "NONE", null, "{\"protocol\":\"kafka\",\"slug\":\"k2\"}", true,
                "kafka"), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("kafka://");
        // The type round-trips in the exported configuration document.
        assertThat(admin.exportConfig("json").content()).contains("events_produce").contains("orders_query");
    }

    @Test
    void badDocumentsAreRefusedWithAReason() {
        assertThatThrownBy(() -> admin.previewConfig("not: [valid"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admin.previewConfig("version: 2\nsystems: []"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("版本");
        assertThatThrownBy(() -> admin.previewConfig("version: 1\nsystems:\n  - name: x\n    baseUrl: ftp://x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admin.exportConfig("xml"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("yaml");
    }

    @Test
    void anHttpSystemSavesWithoutSettingAllowPrivate() {
        var saved = admin.saveSystem(null, new CompanyMcpDtos.SystemInput("本地系统", null, null,
                "http://localhost:18081", "NONE", null, null, true), "root");
        assertThat(saved.baseUrl()).isEqualTo("http://localhost:18081");
    }
}
