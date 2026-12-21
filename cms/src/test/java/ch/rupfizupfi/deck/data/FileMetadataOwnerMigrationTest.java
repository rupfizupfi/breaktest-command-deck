package ch.rupfizupfi.deck.data;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code V6__file_metadata_owner} gives each existing file its test result's owner; a file on a
 * shared result and a file on no result stay null (ADMIN-only). Seeds at V5, migrates, and reads the
 * result — on PostgreSQL (the production database; skips without Docker) and on H2 in
 * MODE=PostgreSQL (dev).
 */
class FileMetadataOwnerMigrationTest {

    @Test
    void backfillsFileOwnersOnPostgres() throws SQLException {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")) {
            postgres.start();
            assertBackfill(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        }
    }

    @Test
    void backfillsFileOwnersOnH2() throws SQLException {
        assertBackfill("jdbc:h2:mem:file-owner-migration;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DEFAULT_NULL_ORDERING=HIGH", "sa", "");
    }

    private static void assertBackfill(String url, String user, String password) throws SQLException {
        flyway(url, user, password).target("5").load().migrate();

        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            long alice = insert(connection, "insert into application_user (version, username, name) values (0, 'alice', 'Alice')");
            long customer = insert(connection, "insert into customer (version, organization) values (0, 'files')");
            long project = insert(connection, "insert into project (version, name, customer_id) values (0, 'p', " + customer + ")");
            long sample = insert(connection, "insert into sample (version, year_of_manufacture, project_id) values (0, 2024, " + project + ")");
            long parameter = insert(connection, "insert into test_parameter (version, speed) values (0, 10)");
            long alicesResult = testResult(connection, sample, parameter, alice);
            long sharedResult = testResult(connection, sample, parameter, null);

            long onAlicesResult = file(connection, alicesResult);
            long onSharedResult = file(connection, sharedResult);
            long unattached = file(connection, null);

            flyway(url, user, password).load().migrate();

            assertThat(ownerOf(connection, onAlicesResult)).isEqualTo(alice);
            assertThat(ownerOf(connection, onSharedResult)).isNull();
            assertThat(ownerOf(connection, unattached)).isNull();
        }
    }

    private static FluentConfiguration flyway(String url, String user, String password) {
        return Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration");
    }

    private static long testResult(Connection connection, long sample, long parameter, Long owner) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "insert into test_result (version, sample_id, test_parameter_id, owner_id) values (0, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            statement.setLong(1, sample);
            statement.setLong(2, parameter);
            setNullable(statement, 3, owner);
            return executeForId(statement);
        }
    }

    private static long file(Connection connection, Long testResult) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "insert into file_metadata (version, file_name, test_result_id) values (0, 'f.png', ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            setNullable(statement, 1, testResult);
            return executeForId(statement);
        }
    }

    private static void setNullable(PreparedStatement statement, int index, Long value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value);
        }
    }

    private static long insert(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            return executeForId(statement);
        }
    }

    private static long executeForId(PreparedStatement statement) throws SQLException {
        statement.executeUpdate();
        try (ResultSet keys = statement.getGeneratedKeys()) {
            keys.next();
            // PostgreSQL returns every column, H2 the identity: read it by name.
            return keys.getLong("id");
        }
    }

    private static Long ownerOf(Connection connection, long fileId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("select owner_id from file_metadata where id = ?")) {
            statement.setLong(1, fileId);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                long owner = rs.getLong(1);
                return rs.wasNull() ? null : owner;
            }
        }
    }
}
