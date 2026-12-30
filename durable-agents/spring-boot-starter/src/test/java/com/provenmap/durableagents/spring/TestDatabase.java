package com.provenmap.durableagents.spring;

import com.provenmap.durableagents.postgres.DevPostgres;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** One embedded Postgres for the test JVM, with a new database for each test. */
final class TestDatabase {

    private static DevPostgres server;

    private TestDatabase() {}

    private static synchronized DevPostgres server() {
        if (server == null) {
            server = DevPostgres.startTemporary();
            Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        }
        return server;
    }

    /** Creates an empty database and returns its JDBC address. The user and the password are both "postgres". */
    static String create(String name) {
        try (Connection c = DriverManager.getConnection(url("postgres"), "postgres", "postgres"); Statement s = c.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            s.execute("CREATE DATABASE " + name);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return url(name);
    }

    static String url(String database) {
        return "jdbc:postgresql://localhost:" + server().port() + "/" + database;
    }

    /** The properties that point an application at {@code url}. */
    static String[] properties(String url, String... more) {
        List<String> all = new ArrayList<>(List.of("spring.datasource.url=" + url, "spring.datasource.username=postgres",
                "spring.datasource.password=postgres", "durable-agents.wait-for-other-instance=5s"));
        // A later value for the same name replaces the earlier one.
        java.util.Map<String, String> byName = new java.util.LinkedHashMap<>();
        all.addAll(List.of(more));
        for (String p : all) byName.put(p.substring(0, p.indexOf('=')), p);
        return byName.values().toArray(String[]::new);
    }

    static List<String> tables(String url, String schema) {
        List<String> out = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url, "postgres", "postgres");
             ResultSet rs = c.createStatement().executeQuery(
                     "SELECT table_name FROM information_schema.tables WHERE table_schema = '" + schema + "' ORDER BY 1")) {
            while (rs.next()) out.add(rs.getString(1));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }
}
