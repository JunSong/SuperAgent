package com.superagent.companymcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.companymcp.CompanyMcpOperation;
import com.superagent.core.companymcp.CompanyMcpSystem;
import com.superagent.core.net.EgressDeniedException;
import com.superagent.core.net.EgressGuard;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Kafka resources (docs/superagent-company-mcp.html §17): a cluster's address is {@code kafka://host:port[,host:port]},
 * SASL (PLAIN / SCRAM) uses the resource's Basic credential ({@code user:password}), TLS and the SASL mechanism are
 * in {@code configJson.kafka}. Three default tools: list topics, read recent messages (a temporary group that never
 * commits offsets, so business consumer groups are untouched), and produce one message (write risk).
 */
final class CompanyMcpKafka {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_MESSAGES_CAP = 200;
    private static final int READ_VALUE_CHARS = 4000;

    record Result(String text) {
    }

    static final class Failure extends RuntimeException {
        Failure(String message) {
            super(message);
        }
    }

    private CompanyMcpKafka() {
    }

    /** The brokers of a checked {@code kafka://} address, each as host:port; refuses anything else. */
    static List<String> parseBrokers(String baseUrl) {
        String url = baseUrl == null ? "" : baseUrl.strip();
        if (!url.toLowerCase(Locale.ROOT).startsWith("kafka://")) {
            throw new Failure("Kafka 地址需以 kafka:// 开头，例如 kafka://10.0.0.5:9092");
        }
        String rest = url.substring("kafka://".length());
        if (rest.isBlank()) {
            throw new Failure("请填写 Kafka Broker 地址");
        }
        List<String> out = new ArrayList<>();
        for (String part : rest.split(",")) {
            String hp = part.strip();
            int colon = hp.lastIndexOf(':');
            if (colon <= 0 || colon == hp.length() - 1) {
                throw new Failure("Kafka Broker 需写成 host:port：" + hp);
            }
            String host = hp.substring(0, colon);
            String port = hp.substring(colon + 1);
            if (!host.matches("[A-Za-z0-9._-]+") || !port.matches("[0-9]{1,5}")) {
                throw new Failure("Kafka Broker 地址不合法：" + hp);
            }
            int p = Integer.parseInt(port);
            if (p <= 0 || p > 65535) {
                throw new Failure("Kafka Broker 端口不合法：" + hp);
            }
            out.add(hp);
        }
        return out;
    }

    static String bootstrap(String baseUrl) {
        parseBrokers(baseUrl);
        return baseUrl.strip().substring("kafka://".length());
    }

    /** Egress and host-whitelist policy, the same as HTTP and database resources. */
    static void checkNetwork(CompanyMcpSystem system) {
        JsonNode cfg = parse(system.configJson());
        boolean allowPrivate = cfg != null && cfg.path("allowPrivate").asBoolean(false);
        for (String hp : parseBrokers(system.baseUrl())) {
            String host = hp.substring(0, hp.lastIndexOf(':'));
            try {
                (allowPrivate ? EgressGuard.ANY : EgressGuard.PUBLIC_ONLY).check("https://" + host + "/");
            } catch (EgressDeniedException e) {
                throw new Failure("不允许访问这个地址：" + e.getMessage());
            }
            CompanyMcpGrpc.checkHostWhitelist(cfg, host);
        }
    }

    /** "Test connection": ask the cluster for its nodes with the configured credentials. */
    static void ping(CompanyMcpSystem system, String user, String password, long timeoutMs) {
        checkNetwork(system);
        long timeout = Math.max(1000, Math.min(timeoutMs, 30_000));
        Properties p = baseProps(system, user, password);
        p.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) timeout);
        p.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) timeout);
        try (AdminClient admin = AdminClient.create(p)) {
            admin.describeCluster().nodes().get(timeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure("连接被中断");
        } catch (ExecutionException | TimeoutException e) {
            throw new Failure("连接 Kafka 失败：" + firstLine(e));
        } catch (KafkaException e) {
            throw new Failure("连接 Kafka 失败：" + firstLine(e));
        }
    }

    static Result execute(CompanyMcpSystem system, CompanyMcpOperation op, JsonNode args, String user, String password,
                          long maxBytes, long timeoutMs) {
        checkNetwork(system);
        String method = op.method() == null ? "" : op.method().strip().toUpperCase(Locale.ROOT);
        try {
            return switch (method) {
                case CompanyMcpMethods.KAFKA_TOPICS -> topics(system, user, password, maxBytes, timeoutMs);
                case CompanyMcpMethods.KAFKA_READ -> read(system, args, user, password, maxBytes, timeoutMs);
                case CompanyMcpMethods.KAFKA_PRODUCE -> produce(system, args, user, password, timeoutMs);
                default -> throw new Failure("不支持的 Kafka 工具：" + op.method());
            };
        } catch (KafkaException e) {
            throw new Failure("Kafka 请求失败：" + firstLine(e));
        }
    }

    private static Result topics(CompanyMcpSystem system, String user, String password, long maxBytes, long timeoutMs) {
        long timeout = Math.max(1000, Math.min(timeoutMs, 30_000));
        Properties p = baseProps(system, user, password);
        p.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) timeout);
        p.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) timeout);
        Set<String> names;
        try (AdminClient admin = AdminClient.create(p)) {
            names = admin.listTopics(new ListTopicsOptions().timeoutMs((int) timeout))
                    .names().get(timeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure("请求被中断");
        } catch (ExecutionException | TimeoutException e) {
            throw new Failure("列出 Topic 失败：" + firstLine(e));
        }
        List<String> sorted = new ArrayList<>(names);
        sorted.sort(String::compareTo);
        ObjectNode out = JSON.createObjectNode();
        ArrayNode arr = out.putArray("topics");
        sorted.forEach(arr::add);
        return new Result(clip(json(out), maxBytes));
    }

    private static Result read(CompanyMcpSystem system, JsonNode args, String user, String password, long maxBytes,
                               long timeoutMs) {
        String topic = args.path("topic").asText("").strip();
        if (topic.isEmpty()) {
            throw new Failure("缺少参数：topic");
        }
        int maxMessages = args.path("maxMessages").isNumber()
                ? clamp(args.path("maxMessages").asInt(20), 1, MAX_MESSAGES_CAP) : 20;
        Instant since = null;
        String sinceText = args.path("since").asText("").strip();
        if (!sinceText.isEmpty()) {
            try {
                since = Instant.parse(sinceText);
            } catch (DateTimeParseException e) {
                throw new Failure("since 需是 ISO 时间，如 2026-01-01T00:00:00Z");
            }
        }
        long timeout = Math.max(1000, Math.min(timeoutMs, 15_000));
        Properties p = baseProps(system, user, password);
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "superagent-read-" + UUID.randomUUID());
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) timeout);
        p.put(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) timeout);
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, Math.min(maxMessages, 200));
        List<Map<String, Object>> rows = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(p)) {
            List<PartitionInfo> infos = consumer.partitionsFor(topic, Duration.ofMillis(timeout));
            if (infos == null || infos.isEmpty()) {
                throw new Failure("Topic 不存在或没有分区：" + topic);
            }
            List<TopicPartition> parts = new ArrayList<>();
            for (PartitionInfo info : infos) {
                parts.add(new TopicPartition(topic, info.partition()));
            }
            consumer.assign(parts);
            if (since != null) {
                Map<TopicPartition, Long> times = new LinkedHashMap<>();
                for (TopicPartition tp : parts) {
                    times.put(tp, since.toEpochMilli());
                }
                Map<TopicPartition, OffsetAndTimestamp> found = consumer.offsetsForTimes(times, Duration.ofMillis(timeout));
                for (TopicPartition tp : parts) {
                    OffsetAndTimestamp at = found == null ? null : found.get(tp);
                    if (at == null) {
                        consumer.seekToEnd(List.of(tp)); // nothing at or after that time in this partition
                    } else {
                        consumer.seek(tp, at.offset());
                    }
                }
            } else {
                Map<TopicPartition, Long> begins = consumer.beginningOffsets(parts, Duration.ofMillis(timeout));
                Map<TopicPartition, Long> ends = consumer.endOffsets(parts, Duration.ofMillis(timeout));
                int per = Math.max(1, (maxMessages + parts.size() - 1) / parts.size());
                for (TopicPartition tp : parts) {
                    long begin = begins.getOrDefault(tp, 0L);
                    long end = ends.getOrDefault(tp, 0L);
                    consumer.seek(tp, Math.max(begin, end - per));
                }
            }
            long deadline = System.currentTimeMillis() + Math.min(timeout, 8000);
            while (rows.size() < maxMessages) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    break;
                }
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(Math.min(500, left)));
                if (records.isEmpty()) {
                    break; // we seeked at existing offsets: no more records to read now
                }
                for (ConsumerRecord<String, String> r : records) {
                    if (rows.size() >= maxMessages) {
                        break;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("topic", r.topic());
                    row.put("partition", r.partition());
                    row.put("offset", r.offset());
                    row.put("timestamp", r.timestamp());
                    row.put("key", r.key());
                    row.put("value", clipText(r.value(), READ_VALUE_CHARS));
                    rows.add(row);
                }
            }
        } catch (org.apache.kafka.common.errors.TimeoutException e) {
            throw new Failure("读取消息超时");
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("topic", topic);
        out.set("messages", JSON.valueToTree(rows));
        return new Result(clip(json(out), maxBytes));
    }

    private static Result produce(CompanyMcpSystem system, JsonNode args, String user, String password, long timeoutMs) {
        String topic = args.path("topic").asText("").strip();
        if (topic.isEmpty()) {
            throw new Failure("缺少参数：topic");
        }
        if (!args.has("value") || args.get("value").isNull()) {
            throw new Failure("缺少参数：value");
        }
        String value = args.get("value").isTextual() ? args.get("value").asText() : args.get("value").toString();
        String key = args.has("key") && !args.get("key").isNull() ? args.get("key").asText() : null;
        long timeout = Math.max(1000, Math.min(timeoutMs, 15_000));
        Properties p = baseProps(system, user, password);
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, (int) timeout);
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, (int) Math.min(30_000, timeout * 2));
        p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) timeout);
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
            RecordMetadata md = producer.send(new ProducerRecord<>(topic, key, value))
                    .get(timeout, TimeUnit.MILLISECONDS);
            ObjectNode out = JSON.createObjectNode();
            out.put("topic", md.topic());
            out.put("partition", md.partition());
            out.put("offset", md.offset());
            return new Result(json(out));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure("请求被中断");
        } catch (ExecutionException | TimeoutException e) {
            throw new Failure("发送消息失败：" + firstLine(e));
        }
    }

    /** The connection properties shared by admin, consumer and producer. */
    private static Properties baseProps(CompanyMcpSystem system, String user, String password) {
        Properties p = new Properties();
        p.put("bootstrap.servers", bootstrap(system.baseUrl()));
        JsonNode cfg = parse(system.configJson());
        JsonNode kafka = cfg == null ? null : cfg.path("kafka");
        boolean tls = kafka != null && kafka.path("tls").asBoolean(false);
        String mechanism = kafka == null ? "" : kafka.path("saslMechanism").asText("").strip().toUpperCase(Locale.ROOT);
        if ("NONE".equals(mechanism)) {
            mechanism = "";
        }
        boolean sasl = !mechanism.isEmpty();
        p.put("security.protocol", sasl ? (tls ? "SASL_SSL" : "SASL_PLAINTEXT") : (tls ? "SSL" : "PLAINTEXT"));
        if (sasl) {
            if (user == null || password == null) {
                throw new Failure("Kafka SASL 需要用户名和密码");
            }
            p.put("sasl.mechanism", mechanism);
            String login = mechanism.startsWith("SCRAM")
                    ? "org.apache.kafka.common.security.scram.ScramLoginModule"
                    : "org.apache.kafka.common.security.plain.PlainLoginModule";
            p.put("sasl.jaas.config", login + " required username=\"" + escape(user) + "\" password=\""
                    + escape(password) + "\";");
        }
        p.put("client.id", "superagent");
        return p;
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String firstLine(Throwable e) {
        Throwable t = e;
        while ((t instanceof ExecutionException || t instanceof TimeoutException) && t.getCause() != null) {
            t = t.getCause();
        }
        String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        int nl = m.indexOf('\n');
        if (nl > 0) {
            m = m.substring(0, nl);
        }
        return m.length() <= 300 ? m : m.substring(0, 300) + "…";
    }

    private static String json(JsonNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            throw new Failure("无法生成结果");
        }
    }

    private static String clipText(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "…";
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

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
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
