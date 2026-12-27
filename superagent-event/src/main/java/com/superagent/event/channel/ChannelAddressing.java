package com.superagent.event.channel;

import com.superagent.core.channel.ChannelChatBinding;
import com.superagent.core.inbox.EventSource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Who a normalized inbound channel message is for: the linked people whose inboxes it lands in, or the project a
 * bound chat feeds. Connectors translate their channel's event and identity mapping into an {@link Inbound} and turn
 * the {@link Delivery} back into inbox items; the rules live here, one place for every channel.
 */
@Service
public class ChannelAddressing {

    private final ChannelChatBindingService bindings;

    public ChannelAddressing(ChannelChatBindingService bindings) {
        this.bindings = bindings;
    }

    /** A normalized inbound message: where it came from and who was @-mentioned, by their channel-side ids. */
    public record Inbound(String channel, String chatId, boolean direct, String senderId,
                          Set<String> mentionedIds, Set<String> memberIds) {
    }

    /** One inbox copy: the person, whether it @-mentions them, and whether they wrote it themselves. */
    public record Target(String owner, boolean mentionsMe, boolean fromOwner) {
    }

    /** Where the message goes: one project's inbox (owned by the person who bound the chat), or people's inboxes. */
    public record Delivery(String projectId, String projectOwner, List<Target> targets) {

        public static Delivery project(String projectId, String owner) {
            return new Delivery(projectId, owner, List.of());
        }

        public static Delivery people(List<Target> targets) {
            return new Delivery(null, null, targets);
        }

        public static Delivery none() {
            return new Delivery(null, null, List.of());
        }

        public boolean toProject() {
            return projectId != null;
        }
    }

    /**
     * @param ownerOf the channel-side id → platform user id, from the identity mapping (empty when not linked)
     */
    public Delivery address(Inbound in, Function<String, Optional<String>> ownerOf) {
        if (in.direct()) {
            return ownerOf.apply(in.senderId())
                    .map(owner -> Delivery.people(List.of(new Target(owner, true, true))))
                    .orElse(Delivery.none());
        }
        return switch (in.channel() == null ? "" : in.channel()) {
            case EventSource.DINGTALK -> dingtalkGroup(in, ownerOf);
            case EventSource.WECOM -> wecomGroup(in, ownerOf);
            default -> feishuGroup(in, ownerOf);
        };
    }

    /** @-mentioned linked people first, then the linked members of the chat; never the sender; the project only when nobody was @-mentioned. */
    private Delivery feishuGroup(Inbound in, Function<String, Optional<String>> ownerOf) {
        boolean personMentioned = in.mentionedIds().stream().anyMatch(id -> ownerOf.apply(id).isPresent());
        Optional<ChannelChatBinding> binding = bindings.find(in.channel(), in.chatId());
        if (binding.isPresent() && !personMentioned) {
            return Delivery.project(binding.get().projectId(), binding.get().boundBy());
        }
        LinkedHashSet<String> recipients = new LinkedHashSet<>();
        in.mentionedIds().stream().filter(id -> ownerOf.apply(id).isPresent()).forEach(recipients::add);
        in.memberIds().stream().filter(id -> ownerOf.apply(id).isPresent()).forEach(recipients::add);
        recipients.remove(in.senderId());
        List<Target> targets = new ArrayList<>();
        for (String id : recipients) {
            targets.add(new Target(ownerOf.apply(id).orElseThrow(), in.mentionedIds().contains(id), false));
        }
        return Delivery.people(targets);
    }

    /** The sender's own copy (when linked) and the linked people they @-mentioned; the project only when nobody else was @-mentioned. */
    private Delivery dingtalkGroup(Inbound in, Function<String, Optional<String>> ownerOf) {
        String senderOwner = ownerOf.apply(in.senderId()).orElse(null);
        boolean personMentioned = false;
        for (String id : in.mentionedIds()) {
            if (id.equals(in.senderId())) {
                continue;
            }
            Optional<String> owner = ownerOf.apply(id);
            if (owner.isPresent() && !owner.get().equals(senderOwner)) {
                personMentioned = true;
            }
        }
        Optional<ChannelChatBinding> binding = bindings.find(in.channel(), in.chatId());
        if (binding.isPresent() && !personMentioned) {
            return Delivery.project(binding.get().projectId(), binding.get().boundBy());
        }
        LinkedHashSet<String> owners = new LinkedHashSet<>();
        if (senderOwner != null) {
            owners.add(senderOwner);
        }
        for (String id : in.mentionedIds()) {
            if (!id.equals(in.senderId())) {
                ownerOf.apply(id).ifPresent(owners::add);
            }
        }
        List<Target> targets = new ArrayList<>();
        for (String owner : owners) {
            targets.add(new Target(owner, true, owner.equals(senderOwner)));
        }
        return Delivery.people(targets);
    }

    /** Group messages only reach the app when the bot is @-mentioned: a bound chat goes to its project, else to the sender. */
    private Delivery wecomGroup(Inbound in, Function<String, Optional<String>> ownerOf) {
        Optional<ChannelChatBinding> binding = bindings.find(in.channel(), in.chatId());
        if (binding.isPresent()) {
            return Delivery.project(binding.get().projectId(), binding.get().boundBy());
        }
        return ownerOf.apply(in.senderId())
                .map(owner -> Delivery.people(List.of(new Target(owner, true, false))))
                .orElse(Delivery.none());
    }
}
