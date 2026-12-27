package com.superagent.event.channel;

import com.superagent.core.channel.ChannelChatBinding;
import com.superagent.core.channel.ChannelChatBindingStore;
import com.superagent.core.inbox.EventSource;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Who a group message goes to: the people it @-mentions, the project a bound chat feeds, or the linked members. */
class ChannelAddressingTest {

    private final Map<String, ChannelChatBinding> rows = new HashMap<>();

    private final ChannelChatBindingStore store = new ChannelChatBindingStore() {
        @Override public Optional<ChannelChatBinding> find(String channel, String chatId) {
            return Optional.ofNullable(rows.get(channel + "/" + chatId));
        }
        @Override public void save(ChannelChatBinding binding) {
            rows.put(binding.channel() + "/" + binding.externalChatId(), binding);
        }
        @Override public void delete(String channel, String chatId) { rows.remove(channel + "/" + chatId); }
        @Override public List<ChannelChatBinding> byProject(String projectId) {
            return rows.values().stream().filter(b -> b.projectId().equals(projectId)).toList();
        }
        @Override public List<ChannelChatBinding> list() { return List.copyOf(rows.values()); }
    };

    private final ChannelChatBindingService bindings = new ChannelChatBindingService(store);
    private final ChannelAddressing addressing = new ChannelAddressing(bindings);

    /** Linked people: open_id / staffId / userid → platform user id. */
    private static final Map<String, String> OWNERS = Map.of("u-sender", "u1", "u-ada", "ada", "u-bob", "bob");
    private static final java.util.function.Function<String, Optional<String>> ownerOf =
            id -> Optional.ofNullable(OWNERS.get(id));

    private ChannelAddressing.Inbound group(String channel, String chatId, String sender, Set<String> mentioned,
                                            Set<String> members) {
        return new ChannelAddressing.Inbound(channel, chatId, false, sender, mentioned, members);
    }

    @Test
    void aDirectMessageGoesToItsSender() {
        var delivery = addressing.address(
                new ChannelAddressing.Inbound(EventSource.FEISHU, null, true, "u-ada", Set.of(), Set.of()), ownerOf);

        assertThat(delivery.toProject()).isFalse();
        assertThat(delivery.targets()).containsExactly(new ChannelAddressing.Target("ada", true, true));
    }

    @Test
    void anUnknownDirectSenderHasNoTarget() {
        var delivery = addressing.address(
                new ChannelAddressing.Inbound(EventSource.FEISHU, null, true, "u-stranger", Set.of(), Set.of()), ownerOf);

        assertThat(delivery.targets()).isEmpty();
        assertThat(delivery.toProject()).isFalse();
    }

    @Test
    void aGroupMentionOfALinkedPersonGoesToThemAndTheOtherMembers() {
        var delivery = addressing.address(group(EventSource.FEISHU, "chat-1", "u-sender", Set.of("u-ada"),
                Set.of("u-sender", "u-ada", "u-bob")), ownerOf);

        assertThat(delivery.toProject()).isFalse();
        assertThat(delivery.targets()).containsExactly(
                new ChannelAddressing.Target("ada", true, false),
                new ChannelAddressing.Target("bob", false, false));
    }

    @Test
    void aMentionOfALinkedPersonWinsOverTheBoundProject() {
        bindings.bind(EventSource.FEISHU, "chat-1", "p1", "u1");

        var delivery = addressing.address(group(EventSource.FEISHU, "chat-1", "u-sender", Set.of("u-ada"),
                Set.of("u-sender", "u-ada", "u-bob")), ownerOf);

        assertThat(delivery.toProject()).isFalse();
        assertThat(delivery.targets()).extracting(ChannelAddressing.Target::owner).containsExactly("ada", "bob");
    }

    @Test
    void aBoundGroupWithoutAMentionGoesToItsProject() {
        bindings.bind(EventSource.FEISHU, "chat-1", "p1", "ada");

        var delivery = addressing.address(group(EventSource.FEISHU, "chat-1", "u-sender", Set.of(),
                Set.of("u-sender", "u-bob")), ownerOf);

        assertThat(delivery.toProject()).isTrue();
        assertThat(delivery.projectId()).isEqualTo("p1");
        assertThat(delivery.projectOwner()).isEqualTo("ada");
        assertThat(delivery.targets()).isEmpty();
    }

    @Test
    void aGroupMessageWithNoLinkedMemberGoesNowhere() {
        var delivery = addressing.address(group(EventSource.FEISHU, "chat-1", "u-stranger", Set.of(),
                Set.of("u-stranger")), ownerOf);

        assertThat(delivery.toProject()).isFalse();
        assertThat(delivery.targets()).isEmpty();
    }

    @Test
    void aDingtalkGroupKeepsTheSendersOwnCopyAndTheMentionedPeople() {
        var delivery = addressing.address(group(EventSource.DINGTALK, "chat-1", "u-sender", Set.of("u-bob"),
                Set.of()), ownerOf);

        assertThat(delivery.targets()).containsExactly(
                new ChannelAddressing.Target("u1", true, true),
                new ChannelAddressing.Target("bob", true, false));
    }

    @Test
    void aDingtalkGroupBoundToAProjectGoesToTheProjectUnlessSomeoneIsMentioned() {
        bindings.bind(EventSource.DINGTALK, "chat-1", "p1", "ada");

        var quiet = addressing.address(group(EventSource.DINGTALK, "chat-1", "u-sender", Set.of(), Set.of()), ownerOf);
        assertThat(quiet.toProject()).isTrue();
        assertThat(quiet.projectOwner()).isEqualTo("ada");

        var mentioned = addressing.address(group(EventSource.DINGTALK, "chat-1", "u-sender", Set.of("u-bob"),
                Set.of()), ownerOf);
        assertThat(mentioned.toProject()).isFalse();
        assertThat(mentioned.targets()).extracting(ChannelAddressing.Target::owner).containsExactly("u1", "bob");
    }

    @Test
    void aWecomGroupGoesToItsProjectWhenBoundAndOtherwiseToTheSender() {
        var personal = addressing.address(group(EventSource.WECOM, "chat-1", "u-ada", Set.of(), Set.of()), ownerOf);
        assertThat(personal.targets()).containsExactly(new ChannelAddressing.Target("ada", true, false));

        bindings.bind(EventSource.WECOM, "chat-1", "p1", "ada");
        var project = addressing.address(group(EventSource.WECOM, "chat-1", "u-bob", Set.of(), Set.of()), ownerOf);
        assertThat(project.toProject()).isTrue();
        assertThat(project.projectId()).isEqualTo("p1");
    }
}
