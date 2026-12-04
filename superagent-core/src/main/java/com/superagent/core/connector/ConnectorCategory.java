package com.superagent.core.connector;

/**
 * What kind of outside system a connector stands for: what people look for when they need one. Fixed by the
 * platform, not the administrator's to coin, so the page can group them into a few tabs.
 */
public enum ConnectorCategory {
    /** Git hosting: GitHub, Gitee, GitLab. */
    CODE("code"),
    /** Documents and wikis: Notion, Confluence, Feishu / Lark docs. */
    DOCS("docs"),
    /** Messaging and collaboration: Feishu, DingTalk and their tools. */
    COLLAB("collab"),
    /** Infrastructure the company runs itself: databases, internal MCP servers. */
    INFRA("infra"),
    /** SuperAgent's own tools. */
    SYSTEM("system"),
    /** Anything that fits none of the above. */
    OTHER("other");

    private final String key;

    ConnectorCategory(String key) {
        this.key = key;
    }

    /** The lowercase name the UI and the API use. */
    public String key() {
        return key;
    }

    /** Parses the API's lowercase name; null or unknown gives {@link #OTHER}. */
    public static ConnectorCategory of(String key) {
        if (key == null || key.isBlank()) {
            return OTHER;
        }
        for (ConnectorCategory c : values()) {
            if (c.key.equalsIgnoreCase(key.strip())) {
                return c;
            }
        }
        throw new IllegalArgumentException("Unknown connector category: " + key);
    }
}
