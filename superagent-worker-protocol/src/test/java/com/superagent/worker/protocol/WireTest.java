package com.superagent.worker.protocol;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The records, the schema and the samples say the same thing; what a Worker in another language implements. */
class WireTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static InputStream resource(String name) {
        return WireTest.class.getResourceAsStream(name);
    }

    @Test
    void everySampleMeetsTheSchemaAndSurvivesTheRecordsUnchanged() throws IOException {
        Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema(resource("worker-protocol.schema.json"));
        List<String> problems = new ArrayList<>();
        Set<String> seen = new TreeSet<>();
        for (JsonNode sample : JSON.readTree(resource("samples.json"))) {
            seen.add(sample.get("type").asText());
            schema.validate(sample).forEach(e -> problems.add(sample.get("type") + ": " + e.getMessage()));
            JsonNode again = JSON.readTree(Wire.encode(Wire.decode(sample.toString())));
            schema.validate(again).forEach(e -> problems.add(sample.get("type") + " re-encoded: " + e.getMessage()));
            if (!again.equals(sample)) {
                problems.add(sample.get("type") + " changed: " + again);
            }
        }
        assertThat(problems).isEmpty();
        Set<String> kinds = new TreeSet<>(Arrays.stream(Message.class.getAnnotation(JsonSubTypes.class).value())
                .map(JsonSubTypes.Type::name).toList());
        assertThat(seen).as("a sample of every message").isEqualTo(kinds);
    }

    @Test
    void theSchemaRefusesWhatTheProtocolDoesNotAllow() throws IOException {
        Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema(resource("worker-protocol.schema.json"));
        for (String bad : List.of(
                "{\"type\":\"proc.output\",\"run\":\"r\",\"stream\":\"stdout\",\"data\":\"\"}", // no seq
                "{\"type\":\"proc.output\",\"run\":\"r\",\"stream\":\"stdout\",\"seq\":0,\"data\":\"\"}", // seq from 1
                "{\"type\":\"proc.start\",\"run\":\"r\",\"spec\":{\"argv\":[],\"stdout\":\"merge\"}}",
                "{\"type\":\"ws.call\",\"id\":\"c\",\"op\":\"chmod\",\"ws\":{\"worker\":\"w\",\"root\":\"/r\"}}",
                "{\"type\":\"ws.result\",\"id\":\"c\",\"error\":null}")) {
            assertThat(schema.validate(JSON.readTree(bad))).as(bad).isNotEmpty();
        }
    }

    @Test
    void whatANewerVersionAddsIsIgnored() {
        assertThat(Wire.decode("{\"type\":\"proc.kill\",\"run\":\"r1\",\"why\":\"added in 1.3\"}"))
                .isEqualTo(new Message.ProcKill("r1"));
        assertThat(Wire.decode("{\"type\":\"proc.pause\",\"run\":\"r1\"}")).as("a kind it doesn't know").isNull();
        assertThat(Wire.bytes(Wire.bytes("héllo".getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                .asString(java.nio.charset.StandardCharsets.UTF_8).isEqualTo("héllo");
    }

    @Test
    void aLoopbackDeliversInOrderEachWayAndTellsBothSidesWhenItCloses() throws InterruptedException {
        List<Message> atB = new CopyOnWriteArrayList<>(), atA = new CopyOnWriteArrayList<>();
        CountDownLatch closed = new CountDownLatch(2), arrived = new CountDownLatch(101);
        Channel.Receiver a = receiver(atA, arrived, closed), b = receiver(atB, arrived, closed);
        Loopback.Pair pair = Loopback.join(a, b);
        for (int i = 1; i <= 100; i++) {
            pair.a().send(new Message.ProcAck("r", i));
        }
        pair.b().send(new Message.ProcKill("r"));
        assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(atB).extracting(m -> ((Message.ProcAck) m).seq()).isSorted().hasSize(100);
        assertThat(atA).containsExactly(new Message.ProcKill("r"));
        pair.b().close();
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private static Channel.Receiver receiver(List<Message> into, CountDownLatch arrived, CountDownLatch closed) {
        return new Channel.Receiver() {
            @Override
            public void receive(Message m) {
                into.add(m);
                arrived.countDown();
            }

            @Override
            public void closed() {
                closed.countDown();
            }
        };
    }
}
