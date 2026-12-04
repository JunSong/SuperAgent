package com.superagent.api.settings;

/**
 * The company's inbox settings: how long a conversation must stay quiet before its messages are handled, when
 * the daily digest goes out, and which deterministic signals raise a message's floor. Null on a save keeps the
 * saved value; blank digest time restores the default.
 */
public record InboxSettingsDto(Integer quietMinutes, String digestTime, Boolean upgradeNotify, Boolean upgradeTodo) {
}
