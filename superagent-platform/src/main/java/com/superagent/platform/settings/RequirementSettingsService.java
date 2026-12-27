package com.superagent.platform.settings;

import com.superagent.api.settings.RequirementSettingsDto;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.connector.ConnectorService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Map;

/**
 * The company's requirement setting: requirements are managed in SuperAgent's own requirement space, or in an
 * external platform (Jira / Confluence) reached through a connector. One of the two, never both.
 */
@Service
public class RequirementSettingsService {

    public static final String BUILTIN = "builtin";
    public static final String EXTERNAL = "external";
    static final String MODE = "requirement.mode";
    static final String CONNECTOR = "requirement.connector";

    private final SystemSettingStore store;
    private final ConnectorService connectors;
    private AuditService audit; // null in tests: nothing is logged

    public RequirementSettingsService(SystemSettingStore store, ConnectorService connectors) {
        this.store = store;
        this.connectors = connectors;
    }

    @Autowired(required = false)
    void setAudit(AuditService audit) {
        this.audit = audit;
    }

    public RequirementSettingsDto get() {
        Map<String, String> all = store.all();
        boolean external = EXTERNAL.equals(all.get(MODE));
        String connectorId = external ? trimToNull(all.get(CONNECTOR)) : null;
        return new RequirementSettingsDto(external ? EXTERNAL : BUILTIN, connectorId,
                connectorId == null ? null : connectors.connectorName(connectorId).orElse(null));
    }

    /** Whether the company keeps its requirements in an external platform instead of the built-in space. */
    public boolean external() {
        return EXTERNAL.equals(store.all().get(MODE));
    }

    public RequirementSettingsDto update(String actor, RequirementSettingsDto request) {
        Map<String, String> before = store.all();
        String mode = request == null || request.mode() == null ? BUILTIN
                : request.mode().strip().toLowerCase(Locale.ROOT);
        if (!BUILTIN.equals(mode) && !EXTERNAL.equals(mode)) {
            throw new IllegalArgumentException("需求管理只能选内置需求或外部软件");
        }
        if (EXTERNAL.equals(mode)) {
            String id = trimToNull(request.connectorId());
            if (id == null) {
                throw new IllegalArgumentException("请选择外部需求软件对应的连接器");
            }
            if (!ConnectorService.requirementPlatform(id)) {
                throw new IllegalArgumentException("外部需求软件只支持 Jira 和 Confluence 连接器");
            }
            if (connectors.connectorName(id).isEmpty()) {
                throw new IllegalArgumentException("这个连接器不在了，请重新选择");
            }
            store.put(MODE, EXTERNAL);
            store.put(CONNECTOR, id);
        } else {
            store.put(MODE, BUILTIN);
            store.put(CONNECTOR, null);
        }
        if (audit != null) {
            Map<String, String> after = store.all();
            audit.recordChange(actor, "requirement", MODE, before.get(MODE), after.get(MODE));
            audit.recordChange(actor, "requirement", CONNECTOR, before.get(CONNECTOR), after.get(CONNECTOR));
        }
        return get();
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
