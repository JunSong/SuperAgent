package com.superagent.core.process;

/**
 * A file a run needs before it starts and only for that run: a CLI's config for this turn (its MCP servers, its
 * settings), written by the machine that runs it and removed when the run ends. {@code path} starts with a
 * {@link Placeholders placeholder} naming where on that machine: {@code ${run}/mcp.json}, or a CLI's state directory.
 * Or an image attached to this turn, for a CLI that takes images as files. Never a company's file: an agent fetches
 * those itself, through its Worker's file MCP.
 */
public record StagedFile(String path, byte[] content) {

    public StagedFile {
        if (path == null || !path.startsWith("${")) {
            throw new IllegalArgumentException("a staged file's path starts with a placeholder: " + path);
        }
        if (path.contains("/../") || path.endsWith("/..")) {
            throw new IllegalArgumentException("a staged file stays where its placeholder says: " + path);
        }
        content = content == null ? new byte[0] : content.clone();
    }

    public static StagedFile text(String path, String content) {
        return new StagedFile(path, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public byte[] content() {
        return content.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof StagedFile f && f.path.equals(path) && java.util.Arrays.equals(f.content, content);
    }

    @Override
    public int hashCode() {
        return path.hashCode() * 31 + java.util.Arrays.hashCode(content);
    }

    @Override
    public String toString() {
        return "StagedFile[" + path + ", " + content.length + " bytes]"; // never the content: it may hold a key
    }
}
