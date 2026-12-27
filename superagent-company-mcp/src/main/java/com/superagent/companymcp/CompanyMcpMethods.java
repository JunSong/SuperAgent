package com.superagent.companymcp;

/** Operation methods: HTTP verbs, gRPC RPC, SQL templates, and the default tools of database and Kafka resources. */
final class CompanyMcpMethods {

    /** A parameterized read-only SQL template in {@code path} (admin-defined tool). */
    static final String SQL = "SQL";
    /** Default tool: one read-only SQL statement given by the agent ({@code sql}, optional {@code limit}). */
    static final String SQL_QUERY = "SQL_QUERY";
    /** Default tool: list the tables and views of the database. */
    static final String SQL_TABLES = "SQL_TABLES";
    /** Default tool: describe the columns of one table ({@code table}). */
    static final String SQL_DESCRIBE = "SQL_DESCRIBE";
    /** Default tool: list the topics of a Kafka cluster. */
    static final String KAFKA_TOPICS = "KAFKA_TOPICS";
    /** Default tool: read recent messages (or messages since a time) of one topic. */
    static final String KAFKA_READ = "KAFKA_READ";
    /** Default tool: produce one message (write risk). */
    static final String KAFKA_PRODUCE = "KAFKA_PRODUCE";

    private CompanyMcpMethods() {
    }
}
