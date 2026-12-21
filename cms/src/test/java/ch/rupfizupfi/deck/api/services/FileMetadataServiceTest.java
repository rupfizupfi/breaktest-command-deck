package ch.rupfizupfi.deck.api.services;

import ch.rupfizupfi.deck.data.FileMetadata;
import ch.rupfizupfi.deck.data.CustomerRepository;
import ch.rupfizupfi.deck.data.FileMetadataRepository;
import ch.rupfizupfi.deck.data.Project;
import ch.rupfizupfi.deck.data.ProjectRepository;
import ch.rupfizupfi.deck.data.Role;
import ch.rupfizupfi.deck.data.Sample;
import ch.rupfizupfi.deck.data.SampleRepository;
import ch.rupfizupfi.deck.data.TestParameter;
import ch.rupfizupfi.deck.data.TestParameterRepository;
import ch.rupfizupfi.deck.data.TestResult;
import ch.rupfizupfi.deck.data.TestResultRepository;
import ch.rupfizupfi.deck.data.TestType;
import ch.rupfizupfi.deck.data.User;
import ch.rupfizupfi.deck.data.UserRepository;
import ch.rupfizupfi.deck.hilla.crud.OwnerDataHelper;
import ch.rupfizupfi.deck.service.FileService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * An attached file takes its test result's read scope, an unattached one is its uploader's, and an
 * admin reaches every one. The mocked half pins each entry point's checks; {@link AgainstTheDatabase}
 * runs the same rule through real queries, where {@code list} and {@code count} are decided.
 */
class FileMetadataServiceTest {

    private static final long OWN_RESULT_ID = 10L;
    private static final long FOREIGN_RESULT_ID = 20L;
    private static final long OWN_ROW_ID = 1L;
    private static final long FOREIGN_ROW_ID = 2L;

    private FileMetadataRepository repository;
    private TestResultService testResultService;
    private FileService fileService;
    private ScopedFileMetadataService service;

    private FileMetadata ownRow;
    private FileMetadata foreignRow;
    private TestResult foreignResult;

    private static class ScopedFileMetadataService extends FileMetadataService {
        private final FileMetadataRepository repository;

        ScopedFileMetadataService(FileMetadataRepository repository) {
            this.repository = repository;
        }

        @Override
        protected FileMetadataRepository getRepository() {
            return repository;
        }
    }

    @BeforeEach
    void createService() {
        User owner = new User();
        owner.setId(1L);
        User stranger = new User();
        stranger.setId(2L);

        TestResult ownResult = new TestResult();
        ownResult.setId(OWN_RESULT_ID);
        ownResult.owner = owner;

        foreignResult = new TestResult();
        foreignResult.setId(FOREIGN_RESULT_ID);
        foreignResult.owner = stranger;

        ownRow = new FileMetadata("own.png");
        ownRow.setId(OWN_ROW_ID);
        ownRow.setTestResult(ownResult);

        foreignRow = new FileMetadata("foreign.png");
        foreignRow.setId(FOREIGN_ROW_ID);
        foreignRow.setTestResult(foreignResult);

        repository = mock(FileMetadataRepository.class);
        when(repository.findById(OWN_ROW_ID)).thenReturn(Optional.of(ownRow));
        when(repository.findById(FOREIGN_ROW_ID)).thenReturn(Optional.of(foreignRow));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        OwnerDataHelper ownerDataHelper = mock(OwnerDataHelper.class);
        when(ownerDataHelper.getAuthenticatedUser()).thenReturn(owner);

        testResultService = mock(TestResultService.class);
        when(testResultService.get(OWN_RESULT_ID)).thenReturn(Optional.of(ownResult));
        when(testResultService.get(FOREIGN_RESULT_ID)).thenReturn(Optional.empty());

        fileService = mock(FileService.class);

        service = new ScopedFileMetadataService(repository);
        ReflectionTestUtils.setField(service, "ownerDataHelper", ownerDataHelper);
        ReflectionTestUtils.setField(service, "testResultService", testResultService);
        ReflectionTestUtils.setField(service, "fileService", fileService);

        authenticateAs("ROLE_USER");
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void readingARowOfAnotherOwnerIsRefused() {
        assertThatExceptionOfType(SecurityException.class)
                .isThrownBy(() -> service.get(FOREIGN_ROW_ID));
    }

    @Test
    void readingAnOwnRowReturnsIt() {
        assertThat(service.get(OWN_ROW_ID)).contains(ownRow);
    }

    @Test
    void attachingToAResultOfAnotherOwnerIsRefused() {
        FileMetadata payload = new FileMetadata("upload.png");
        payload.setTestResult(foreignResult);

        assertThatExceptionOfType(SecurityException.class).isThrownBy(() -> service.save(payload));
        verify(repository, never()).save(any());
    }

    @Test
    void overwritingARowOfAnotherOwnerIsRefused() {
        FileMetadata payload = new FileMetadata("upload.png");
        payload.setId(FOREIGN_ROW_ID);

        assertThatExceptionOfType(SecurityException.class).isThrownBy(() -> service.save(payload));
        verify(repository, never()).save(any());
    }

    @Test
    void aBatchSaveStopsAtARowOfAnotherOwner() {
        FileMetadata foreignPayload = new FileMetadata("upload.png");
        foreignPayload.setId(FOREIGN_ROW_ID);

        assertThatExceptionOfType(SecurityException.class)
                .isThrownBy(() -> service.saveAll(List.of(new FileMetadata("upload.png"), foreignPayload)));
        verify(repository, never()).save(foreignPayload);
    }

    @Test
    void aBatchDeleteHoldingARowOfAnotherOwnerRemovesNothing() {
        assertThatExceptionOfType(SecurityException.class)
                .isThrownBy(() -> service.deleteAll(List.of(OWN_ROW_ID, FOREIGN_ROW_ID)));
        verify(repository, never()).deleteById(any());
        verifyNoInteractions(fileService);
    }

    @Test
    void aBatchDeleteOfOwnRowsRemovesEachRowAndItsBytes() {
        ownRow.setFilePath("1-own.png");
        FileMetadata secondOwnRow = new FileMetadata("second.png");
        secondOwnRow.setId(3L);
        secondOwnRow.setTestResult(ownRow.getTestResult());
        secondOwnRow.setFilePath("3-second.png");
        when(repository.findById(3L)).thenReturn(Optional.of(secondOwnRow));

        service.deleteAll(List.of(OWN_ROW_ID, 3L));

        verify(repository).deleteById(OWN_ROW_ID);
        verify(repository).deleteById(3L);
        verify(fileService).deleteFile("1-own.png");
        verify(fileService).deleteFile("3-second.png");
    }

    @Test
    void deletingARowWithoutStoredBytesTouchesNoFile() {
        service.delete(OWN_ROW_ID);

        verify(repository).deleteById(OWN_ROW_ID);
        verifyNoInteractions(fileService);
    }

    @Test
    void anAdminReadsAndAttachesAcrossOwners() {
        authenticateAs("ROLE_ADMIN");
        // TestResultService#get resolves every row for an admin.
        when(testResultService.get(FOREIGN_RESULT_ID)).thenReturn(Optional.of(foreignResult));

        assertThat(service.get(FOREIGN_ROW_ID)).contains(foreignRow);

        FileMetadata payload = new FileMetadata("upload.png");
        payload.setTestResult(foreignResult);
        assertThat(service.save(payload)).isSameAs(payload);
        verify(repository).save(payload);
    }

    @Test
    void anUpdateKeepsTheStoredPathNameAndResult() {
        ownRow.setFilePath("1.png");
        FileMetadata payload = new FileMetadata("renamed.png");
        payload.setId(OWN_ROW_ID);
        payload.setFilePath("../../drivers/usbmodbus.jar");

        FileMetadata saved = service.save(payload);

        assertThat(saved.getFilePath()).isEqualTo("1.png");
        assertThat(saved.getFileName()).isEqualTo("own.png");
        assertThat(saved.getTestResult()).isSameAs(ownRow.getTestResult());
    }

    @Test
    void aNewRowGetsNoClientChosenPath() {
        FileMetadata payload = new FileMetadata("upload.png");
        payload.setFilePath("../../drivers/usbmodbus.jar");

        assertThat(service.save(payload).getFilePath()).isNull();
    }

    @Test
    void existsIsFalseForARowOfAnotherOwner() {
        assertThat(service.exists(FOREIGN_ROW_ID)).isFalse();
        assertThat(service.exists(OWN_ROW_ID)).isTrue();
    }

    @Test
    void findReadableResolvesAnOwnRowByItsStoredName() {
        when(repository.findByFilePath("1.png")).thenReturn(Optional.of(ownRow));

        assertThat(service.findReadable("1.png")).contains(ownRow);
    }

    @Test
    void findReadableHidesARowOfAnotherOwner() {
        when(repository.findByFilePath("2.png")).thenReturn(Optional.of(foreignRow));

        assertThat(service.findReadable("2.png")).isEmpty();
    }

    @Test
    void findReadableIsEmptyForANameNoRowStores() {
        when(repository.findByFilePath(any())).thenReturn(Optional.empty());

        assertThat(service.findReadable("999.png")).isEmpty();
    }

    @Test
    void findReadableResolvesAnUnattachedUploadForItsUploaderOnly() {
        FileMetadata own = new FileMetadata("loose.png");
        own.setId(4L);
        own.setOwner(ownRow.getTestResult().getOwner());
        when(repository.findByFilePath("4.png")).thenReturn(Optional.of(own));
        FileMetadata foreign = new FileMetadata("loose.png");
        foreign.setId(5L);
        foreign.setOwner(foreignResult.getOwner());
        when(repository.findByFilePath("5.png")).thenReturn(Optional.of(foreign));

        assertThat(service.findReadable("4.png")).contains(own);
        assertThat(service.findReadable("5.png")).isEmpty();
    }

    @Test
    void anUnattachedRowWithoutAnUploaderIsAnAdminsOnly() {
        FileMetadata legacy = new FileMetadata("legacy.png");
        legacy.setId(6L);
        when(repository.findById(6L)).thenReturn(Optional.of(legacy));

        assertThatExceptionOfType(SecurityException.class).isThrownBy(() -> service.get(6L));

        authenticateAs("ROLE_ADMIN");
        assertThat(service.get(6L)).contains(legacy);
    }

    @Test
    void findReadableResolvesAnotherOwnersRowForAnAdmin() {
        authenticateAs("ROLE_ADMIN");
        when(repository.findByFilePath("2.png")).thenReturn(Optional.of(foreignRow));

        assertThat(service.findReadable("2.png")).contains(foreignRow);
    }

    @Test
    @SuppressWarnings("unchecked")
    void countGoesThroughTheReadRule() {
        when(repository.count(any(Specification.class))).thenReturn(1L);

        assertThat(service.count(null)).isEqualTo(1L);
        verify(repository, never()).count();
    }

    private void authenticateAs(String role) {
        SecurityContextHolder.getContext()
                .setAuthentication(new TestingAuthenticationToken("tester", "n/a", role));
    }

    /**
     * Every CRUD entry point against the real schema, for an upload's uploader, another user and an
     * admin. Same context configuration as {@code ApplicationContextTest}, so the cached context is
     * shared; each test rolls back.
     */
    @Nested
    @SpringBootTest(properties = {
            "spring.datasource.url=jdbc:h2:mem:cms-context-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DEFAULT_NULL_ORDERING=HIGH",
            "vaadin.launch-browser=false"
    })
    @ActiveProfiles("dev")
    @Transactional
    class AgainstTheDatabase {

        @Autowired
        FileMetadataService files;

        @Autowired
        FileMetadataRepository fileRepository;

        @Autowired
        UserRepository userRepository;

        @Autowired
        CustomerRepository customerRepository;

        @Autowired
        ProjectRepository projectRepository;

        @Autowired
        SampleRepository sampleRepository;

        @Autowired
        TestParameterRepository testParameterRepository;

        @Autowired
        TestResultRepository testResultRepository;

        private User uploader;
        private FileMetadata upload;

        @BeforeEach
        void storeAnUnattachedUpload() {
            uploader = userRepository.findByUsername("user");
            User stranger = new User();
            stranger.setUsername("stranger");
            stranger.setName("Stranger");
            stranger.setHashedPassword("n/a");
            stranger.setRoles(Set.of(Role.USER));
            userRepository.save(stranger);

            upload = row("loose.png", uploader, null);
            signInAs("user");
        }

        @Test
        void theUploaderReachesEveryEntryPoint() {
            FileMetadata second = row("second.png", uploader, null);

            assertThat(files.get(upload.getId())).contains(upload);
            assertThat(files.exists(upload.getId())).isTrue();
            assertThat(listedIds()).contains(upload.getId(), second.getId());
            assertThat(files.count(null)).isEqualTo(listedIds().size());

            assertThat(files.save(rename(upload, "renamed.png")).getOwner()).isEqualTo(uploader);
            assertThat(files.saveAll(List.of(rename(second, "renamed.png")))).hasSize(1);

            files.delete(upload.getId());
            files.deleteAll(List.of(second.getId()));
            assertThat(fileRepository.findById(upload.getId())).isEmpty();
            assertThat(fileRepository.findById(second.getId())).isEmpty();
        }

        @Test
        void anotherUserIsRefusedAtEveryEntryPoint() {
            signInAs("stranger");

            assertThatExceptionOfType(SecurityException.class).isThrownBy(() -> files.get(upload.getId()));
            assertThat(files.exists(upload.getId())).isFalse();
            assertThat(listedIds()).doesNotContain(upload.getId());
            assertThat(files.count(null)).isEqualTo(listedIds().size());

            assertThatExceptionOfType(SecurityException.class)
                    .isThrownBy(() -> files.save(rename(upload, "taken.png")));
            assertThatExceptionOfType(SecurityException.class)
                    .isThrownBy(() -> files.saveAll(List.of(rename(upload, "taken.png"))));
            assertThatExceptionOfType(SecurityException.class).isThrownBy(() -> files.delete(upload.getId()));
            assertThatExceptionOfType(SecurityException.class)
                    .isThrownBy(() -> files.deleteAll(List.of(upload.getId())));
            assertThat(fileRepository.findById(upload.getId())).isPresent();
        }

        @Test
        void anAdminReachesEveryEntryPoint() {
            FileMetadata second = row("second.png", uploader, null);
            signInAs("admin", "ROLE_USER", "ROLE_ADMIN");

            assertThat(files.get(upload.getId())).contains(upload);
            assertThat(listedIds()).contains(upload.getId(), second.getId());
            assertThat(files.count(null)).isEqualTo(fileRepository.count());

            // An admin's edit leaves the uploader in place.
            assertThat(files.save(rename(upload, "renamed.png")).getOwner()).isEqualTo(uploader);
            assertThat(files.saveAll(List.of(rename(second, "renamed.png")))).hasSize(1);

            files.delete(upload.getId());
            files.deleteAll(List.of(second.getId()));
            assertThat(fileRepository.findById(upload.getId())).isEmpty();
            assertThat(fileRepository.findById(second.getId())).isEmpty();
        }

        @Test
        void aRowWithoutAnUploaderIsAnAdminsOnly() {
            FileMetadata legacy = row("legacy.png", null, null);

            assertThat(listedIds()).doesNotContain(legacy.getId());
            assertThatExceptionOfType(SecurityException.class).isThrownBy(() -> files.get(legacy.getId()));

            signInAs("admin", "ROLE_USER", "ROLE_ADMIN");
            assertThat(listedIds()).contains(legacy.getId());
        }

        @Test
        void aNewRowIsOwnedByTheCallerWhateverThePayloadSays() {
            FileMetadata payload = new FileMetadata("upload.png");
            payload.setOwner(userRepository.findByUsername("stranger"));

            assertThat(files.save(payload).getOwner()).isEqualTo(uploader);
        }

        @Test
        void anAttachedFileFollowsItsResultNotItsUploader() {
            User admin = userRepository.findByUsername("admin");
            FileMetadata onOwnResult = row("own-result.png", userRepository.findByUsername("stranger"), testResult(uploader));
            FileMetadata onAdminsResult = row("admin-result.png", uploader, testResult(admin));

            assertThat(listedIds()).contains(onOwnResult.getId()).doesNotContain(onAdminsResult.getId());
            assertThat(files.get(onOwnResult.getId())).isPresent();
            assertThatExceptionOfType(SecurityException.class).isThrownBy(() -> files.get(onAdminsResult.getId()));
        }

        private List<Long> listedIds() {
            return files.list(PageRequest.of(0, 100), null).stream().map(FileMetadata::getId).toList();
        }

        /** A browser-shaped update: no owner, no result and no path, all three being server-owned. */
        private static FileMetadata rename(FileMetadata stored, String fileName) {
            FileMetadata payload = new FileMetadata(fileName);
            payload.setId(stored.getId());
            return payload;
        }

        private FileMetadata row(String fileName, User owner, TestResult testResult) {
            FileMetadata row = new FileMetadata(fileName);
            row.setOwner(owner);
            row.setTestResult(testResult);
            row = fileRepository.save(row);
            // No bytes behind it, so a delete must not reach FileService.
            return row;
        }

        private TestResult testResult(User owner) {
            Project project = new Project();
            project.name = "files of " + owner.getUsername();
            project.owner = owner;
            project.customer = customerRepository.findAll().getFirst();
            project = projectRepository.save(project);

            Sample sample = new Sample();
            sample.project = project;
            sample.owner = owner;
            sample.name = "gear";
            // Bean validation runs on persist; the int default 0 violates @Min(1900).
            sample.yearOfManufacture = 2024;
            sample.gearTypes = new ArrayList<>();
            sample.gearStandards = new ArrayList<>();
            sample.materials = new ArrayList<>();
            sample = sampleRepository.save(sample);

            TestParameter parameter = new TestParameter();
            parameter.type = TestType.DESTRUCTIVE;
            parameter.speed = 10;
            parameter = testParameterRepository.save(parameter);

            TestResult result = new TestResult();
            result.owner = owner;
            result.sample = sample;
            result.testParameter = parameter;
            return testResultRepository.save(result);
        }

        private void signInAs(String username, String... authorities) {
            String[] granted = authorities.length == 0 ? new String[]{"ROLE_USER"} : authorities;
            var principal = new org.springframework.security.core.userdetails.User(username, "n/a", AuthorityUtils.createAuthorityList(granted));
            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities()));
        }
    }
}
