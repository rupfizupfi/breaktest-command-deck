package ch.rupfizupfi.deck.api.services;

import ch.rupfizupfi.deck.data.Customer;
import ch.rupfizupfi.deck.data.FileMetadata;
import ch.rupfizupfi.deck.data.Project;
import ch.rupfizupfi.deck.data.Role;
import ch.rupfizupfi.deck.data.Sample;
import ch.rupfizupfi.deck.data.TestParameter;
import ch.rupfizupfi.deck.data.TestResult;
import ch.rupfizupfi.deck.data.TestType;
import ch.rupfizupfi.deck.data.User;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BL-033: a result the browser loads and saves back keeps its files. The browser's payload comes
 * from {@code hillaEndpointObjectMapper}, the mapper the endpoint itself uses, and in it every file
 * lacks the {@code @JsonIgnore}d {@code testResult} and {@code owner}. Load and serialise run in one
 * transaction (open-in-view), the save in none, so the merge sees a detached graph as it does in a
 * real request; the database is read back with plain SQL.
 *
 * <p>In-memory H2, never the dev file (see {@code ApplicationContextTest}).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:test-result-round-trip;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DEFAULT_NULL_ORDERING=HIGH",
        "vaadin.launch-browser=false"
})
@ActiveProfiles("dev")
class TestResultRoundTripTest {

    @Autowired
    @Qualifier("hillaEndpointObjectMapper")
    ObjectMapper endpointMapper;

    @Autowired
    TestResultService testResultService;

    @Autowired
    EntityManager entityManager;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void anAdminRoundTripKeepsTheFilesAttached() {
        Seeded seeded = seed("round-trip-admin");
        authenticate("round-trip-admin", "ROLE_ADMIN", "ROLE_USER");

        testResultService.save(roundTrip(seeded.resultId(), payload -> payload.put("description", "edited")));

        assertFilesUnchanged(seeded);
        assertThat(description(seeded.resultId())).isEqualTo("edited");
    }

    @Test
    void theOwnersRoundTripKeepsTheFilesAttached() {
        Seeded seeded = seed("round-trip-owner");
        authenticate("round-trip-owner", "ROLE_USER");

        testResultService.save(roundTrip(seeded.resultId(), payload -> payload.put("description", "edited")));

        assertFilesUnchanged(seeded);
        assertThat(description(seeded.resultId())).isEqualTo("edited");
    }

    @Test
    void aFileEditedInsideTheResultPayloadKeepsItsServerOwnedFields() {
        Seeded seeded = seed("round-trip-tamper");
        authenticate("round-trip-tamper", "ROLE_USER");

        testResultService.save(roundTrip(seeded.resultId(), payload -> {
            ObjectNode file = (ObjectNode) payload.get("files").get(0);
            file.put("filePath", "../elsewhere.png");
            file.put("fileName", "renamed.png");
        }));

        assertFilesUnchanged(seeded);
    }

    private interface PayloadEdit {
        void apply(ObjectNode payload);
    }

    /** As the browser does it: one request reads and serialises, a later one deserialises and saves. */
    private TestResult roundTrip(long resultId, PayloadEdit edit) {
        String json = transactionTemplate.execute(status ->
                endpointMapper.writeValueAsString(testResultService.get(resultId).orElseThrow()));
        ObjectNode payload = (ObjectNode) endpointMapper.readTree(json);
        assertThat(payload.get("files")).as("files in the serialised result").hasSize(2);
        edit.apply(payload);
        return endpointMapper.treeToValue(payload, TestResult.class);
    }

    private void assertFilesUnchanged(Seeded seeded) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "select id, test_result_id, owner_id, file_name, file_path from file_metadata where id in (?, ?) order by id",
                seeded.fileIds().get(0), seeded.fileIds().get(1));
        assertThat(rows).hasSize(2);
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            assertThat(row.get("test_result_id")).as("test_result_id of file %d", i).isEqualTo(seeded.resultId());
            assertThat(row.get("owner_id")).as("owner_id of file %d", i).isEqualTo(seeded.ownerId());
            assertThat(row.get("file_name")).as("file_name of file %d", i).isEqualTo("image-" + i + ".png");
            assertThat(row.get("file_path")).as("file_path of file %d", i).isEqualTo("stored-" + i + ".png");
        }
    }

    private String description(long resultId) {
        return jdbcTemplate.queryForObject("select description from test_result where id = ?", String.class, resultId);
    }

    private record Seeded(long ownerId, long resultId, List<Long> fileIds) {
    }

    private Seeded seed(String username) {
        return transactionTemplate.execute(status -> {
            User owner = new User();
            owner.setUsername(username);
            owner.setName(username);
            owner.setHashedPassword("x");
            owner.setRoles(Set.of(Role.USER));
            entityManager.persist(owner);

            Customer customer = new Customer();
            customer.organization = username;
            entityManager.persist(customer);

            Project project = new Project();
            project.owner = owner;
            project.name = username;
            project.customer = customer;
            entityManager.persist(project);

            Sample sample = new Sample();
            sample.owner = owner;
            sample.project = project;
            sample.name = username;
            sample.yearOfManufacture = 2024;
            entityManager.persist(sample);

            TestParameter parameter = new TestParameter();
            parameter.owner = owner;
            parameter.type = TestType.CYCLIC;
            parameter.speed = 10;
            entityManager.persist(parameter);

            TestResult result = new TestResult();
            result.owner = owner;
            result.sample = sample;
            result.testParameter = parameter;
            result.description = "original";
            entityManager.persist(result);

            List<Long> fileIds = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                FileMetadata file = new FileMetadata("image-" + i + ".png");
                file.setFilePath("stored-" + i + ".png");
                file.setTestResult(result);
                file.setOwner(owner);
                entityManager.persist(file);
                fileIds.add(file.getId());
            }
            return new Seeded(owner.getId(), result.getId(), fileIds);
        });
    }

    private static void authenticate(String username, String... roles) {
        List<SimpleGrantedAuthority> authorities = Arrays.stream(roles).map(SimpleGrantedAuthority::new).toList();
        var principal = new org.springframework.security.core.userdetails.User(username, "n/a", authorities);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "n/a", authorities));
    }
}
