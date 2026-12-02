package com.superagent.plugin.api;

/**
 * One entry of an investigation's evidence log ({@code notes/证据.md}): {@code type} 代码 | 命令 | 数字 | 文档; {@code key}
 * what it is (a {@code path:line}, the command, the figure, the document's title, version and link); {@code body} the rest.
 */
public record Evidence(String id, String type, String key, String body) {
}
