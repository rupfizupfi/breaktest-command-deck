package ch.rupfizupfi.deck.api.services;

import ch.rupfizupfi.deck.Application;
import ch.rupfizupfi.deck.data.Customer;
import ch.rupfizupfi.deck.data.FileMetadata;
import ch.rupfizupfi.deck.data.Project;
import ch.rupfizupfi.deck.data.Role;
import ch.rupfizupfi.deck.data.Sample;
import ch.rupfizupfi.deck.data.TestParameter;
import ch.rupfizupfi.deck.data.TestResult;
import ch.rupfizupfi.deck.data.TestType;
import ch.rupfizupfi.deck.data.User;
import ch.rupfizupfi.deck.security.AuthenticatedUser;
import ch.rupfizupfi.deck.testrunner.TestRunnerFactory;
import ch.rupfizupfi.deck.testrunner.TestRunnerThread;
import ch.rupfizupfi.deck.testrunner.TestState;
import ch.rupfizupfi.deck.testrunner.TestStateMessage;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * BL-036: {@code status()} answers in a later request than the {@code start()} that loaded the
 * result, so whatever it returns must serialise after that session closed. The result here belongs
 * to another user than the admin who starts it, so its {@code owner} is an uninitialised proxy and
 * its {@code files} an uninitialised collection. {@code start()} runs in a transaction, as under
 * open-in-view; {@code status()} is serialised with {@code hillaEndpointObjectMapper} outside any,
 * and again inside a fresh one (the status request's own open-in-view session).
 *
 * <p>The run thread is a mock: what is under test is the payload, not a run. In-memory H2, never
 * the dev file (see {@code ApplicationContextTest}).
 */
@SpringBootTest(classes = Application.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:test-runner-service-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DEFAULT_NULL_ORDERING=HIGH",
        "vaadin.launch-browser=false"
})
@ActiveProfiles("dev")
class TestRunnerServiceTest {

    @Autowired
    @Qualifier("hillaEndpointObjectMapper")
    ObjectMapper endpointMapper;

    @Autowired
    TestResultService testResultService;

    @Autowired
    AuthenticatedUser authenticatedUser;

    @Autowired
    EntityManager entityManager;

    @Autowired
    TransactionTemplate transactionTemplate;

    private static final AtomicInteger SEED = new AtomicInteger();

    private TestRunnerService service;
    private long resultId;

    @BeforeEach
    void startARunOfAnotherUsersResultAsAdmin() {
        String admin = "status-admin-" + SEED.incrementAndGet();
        resultId = seedResultWithFiles("status-owner-" + SEED.get(), admin);

        AtomicReference<TestResult> running = new AtomicReference<>();
        TestRunnerThread thread = mock(TestRunnerThread.class);
        doAnswer(invocation -> {
            running.set(invocation.getArgument(0));
            return null;
        }).when(thread).startThread(any());
        when(thread.getTestResult()).thenAnswer(invocation -> running.get());
        when(thread.isRunning()).thenAnswer(invocation -> running.get() != null);
        when(thread.snapshot()).thenAnswer(invocation -> new TestStateMessage(
                TestState.RUNNING, null, false, 0, 0, null, null, resultId, 1));
        TestRunnerFactory factory = mock(TestRunnerFactory.class);
        when(factory.createTestRunnerThread()).thenReturn(thread);
        service = new TestRunnerService(testResultService, factory, authenticatedUser);

        authenticate(admin, "ROLE_ADMIN", "ROLE_USER");
        transactionTemplate.executeWithoutResult(status -> service.start(resultId));
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void statusSerialisesOutsideAnyTransaction() {
        assertStatusNamesTheRun(endpointMapper.writeValueAsString(service.status()));
    }

    @Test
    void statusSerialisesInTheStatusRequestsOwnSession() {
        assertStatusNamesTheRun(transactionTemplate.execute(status ->
                endpointMapper.writeValueAsString(service.status())));
    }

    private void assertStatusNamesTheRun(String json) {
        JsonNode status = endpointMapper.readTree(json);
        assertThat(status.get("isRunning").asBoolean()).isTrue();
        assertThat(status.get("testResult").get("id").asLong()).isEqualTo(resultId);
        assertThat(status.get("testResult").get("files")).as("files").isEmpty();
        assertThat(status.get("testResult").path("owner").isNull() || status.get("testResult").path("owner").isMissingNode())
                .as("owner absent").isTrue();
    }

    private long seedResultWithFiles(String username, String admin) {
        return transactionTemplate.execute(status -> {
            User owner = user(username, Role.USER);
            user(admin, Role.ADMIN);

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
            entityManager.persist(result);

            for (int i = 0; i < 2; i++) {
                FileMetadata file = new FileMetadata("image-" + i + ".png");
                file.setFilePath("stored-" + i + ".png");
                file.setTestResult(result);
                file.setOwner(owner);
                entityManager.persist(file);
            }
            return result.getId();
        });
    }

    private User user(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setName(username);
        user.setHashedPassword("x");
        user.setRoles(Set.of(role));
        entityManager.persist(user);
        return user;
    }

    private static void authenticate(String username, String... roles) {
        List<SimpleGrantedAuthority> authorities = Arrays.stream(roles).map(SimpleGrantedAuthority::new).toList();
        var principal = new org.springframework.security.core.userdetails.User(username, "n/a", authorities);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "n/a", authorities));
    }
}
