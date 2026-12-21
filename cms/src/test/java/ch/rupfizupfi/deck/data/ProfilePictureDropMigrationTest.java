package ch.rupfizupfi.deck.data;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code V5__drop_profile_picture} drops {@code application_user.profile_picture}, which only databases
 * {@code ddl-auto} built before Flyway still carry, and is a no-op on a schema V1 built. Both paths run
 * on PostgreSQL (the production database; skips without Docker) and on H2 in MODE=PostgreSQL (dev).
 */
class ProfilePictureDropMigrationTest {

    @Test
    void dropsTheColumnOnPostgres() throws SQLException {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")) {
            postgres.start();
            assertDropped(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        }
    }

    @Test
    void dropsTheColumnOnH2() throws SQLException {
        assertDropped(h2("profile-picture-drop"), "sa", "");
    }

    @Test
    void isANoOpWithoutTheColumnOnH2() throws SQLException {
        String url = h2("profile-picture-absent");
        flyway(url, "sa", "").load().migrate();
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertThat(hasProfilePicture(connection)).isFalse();
        }
    }

    private static void assertDropped(String url, String user, String password) throws SQLException {
        flyway(url, user, password).target("4").load().migrate();
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            try (Statement statement = connection.createStatement()) {
                // The column as ddl-auto created it on a pre-Flyway database.
                statement.execute("alter table application_user add column profile_picture bytea");
            }
            assertThat(hasProfilePicture(connection)).isTrue();

            flyway(url, user, password).load().migrate();

            assertThat(hasProfilePicture(connection)).isFalse();
        }
    }

    private static boolean hasProfilePicture(Connection connection) throws SQLException {
        // H2 keeps identifiers upper-case (DATABASE_TO_LOWER is off), PostgreSQL lower-case.
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("""
                     select count(*) from information_schema.columns
                     where lower(table_name) = 'application_user' and lower(column_name) = 'profile_picture'""")) {
            rs.next();
            return rs.getLong(1) > 0;
        }
    }

    private static String h2(String name) {
        return "jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DEFAULT_NULL_ORDERING=HIGH";
    }

    private static FluentConfiguration flyway(String url, String user, String password) {
        return Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration");
    }
}
