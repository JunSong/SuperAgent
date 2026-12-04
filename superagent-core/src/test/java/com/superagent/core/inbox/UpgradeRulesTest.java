package com.superagent.core.inbox;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class UpgradeRulesTest {

    private static InboxEvent msg(EventPriority p, String chatType, boolean mentionsMe, String text) {
        Instant now = Instant.now();
        return new InboxEvent("id-12345678", "ada", "feishu", "e1", "c1", "群", chatType, null, "ou_x", "老板", text,
                mentionsMe, null, p, null, false, null, now, now, now);
    }

    @Test
    void aPrivateOrAddressedRequestIsNeverFiledAwaySilently() {
        assertThat(UpgradeRules.floor(msg(EventPriority.P1, "p2p", true, "帮忙看下"), true, true))
                .isEqualTo(new UpgradeRules.Result(UpgradeRules.Floor.NOTIFY, "私聊"));
        assertThat(UpgradeRules.floor(msg(EventPriority.P1, "group", false, "周五团建"), true, true).floor())
                .isEqualTo(UpgradeRules.Floor.RECORD);
        assertThat(UpgradeRules.floor(msg(EventPriority.IGNORE, "p2p", true, "收到"), true, true).floor())
                .isEqualTo(UpgradeRules.Floor.RECORD);
    }

    @Test
    void anAddressedRequestWithADeadlineIsAtLeastATodo() {
        assertThat(UpgradeRules.floor(msg(EventPriority.P1, "group", true, "方案明天前给我"), true, true))
                .isEqualTo(new UpgradeRules.Result(UpgradeRules.Floor.TODO, "明确要求 + 截止时间"));
        // Same message with the rule off: no floor is imposed, the model decides.
        assertThat(UpgradeRules.floor(msg(EventPriority.P1, "group", true, "方案明天前给我"), true, false).floor())
                .isEqualTo(UpgradeRules.Floor.RECORD);
        // The toggles work in both directions: a private message with notices off stays a record.
        assertThat(UpgradeRules.floor(msg(EventPriority.P1, "p2p", true, "帮忙看下"), false, true).floor())
                .isEqualTo(UpgradeRules.Floor.RECORD);
    }

    @Test
    void somethingAlreadyDealtWithIsNotRaisedAgain() {
        InboxEvent handled = msg(EventPriority.P1, "p2p", true, "方案明天前给我").handledAs("todo");
        assertThat(UpgradeRules.floor(handled, true, true).floor()).isEqualTo(UpgradeRules.Floor.RECORD);
    }
}
