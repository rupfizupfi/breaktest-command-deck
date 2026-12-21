package ch.rupfizupfi.deck.data;

import ch.rupfizupfi.deck.data.serializer.OwnerSerializer;
import ch.rupfizupfi.deck.data.serializer.SimpleSampleSerializer;
import ch.rupfizupfi.deck.data.serializer.SimpleTestParameterSerializer;
import ch.rupfizupfi.deck.security.DataWithOwner;
import tools.jackson.databind.annotation.JsonSerialize;
import jakarta.annotation.Nullable;
import jakarta.persistence.*;

import java.util.List;

@Entity
@Table(name = "test_result")
public class TestResult extends AbstractEntity implements DataWithOwner {
    @ManyToOne(fetch = FetchType.LAZY, optional = true)
    @JsonSerialize(using = OwnerSerializer.class)
    public User owner;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JsonSerialize(using = SimpleSampleSerializer.class)
    public Sample sample;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JsonSerialize(using = SimpleTestParameterSerializer.class)
    public TestParameter testParameter;

    @Column(columnDefinition = "TEXT")
    public String description;

    @Column(columnDefinition = "TEXT")
    @Nullable
    public String resultText;

    /**
     * Lifecycle status of the run; {@code null} for rows written before the column existed, whose
     * status is unknown. Stored by name so reordering {@link RunStatus} cannot reinterpret old rows.
     */
    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    @Nullable
    public RunStatus runStatus;

    /** JSON document of state transitions and applied recovery gates — see {@code TestResultStatusPersister}. Nullable for the same reason as {@link #runStatus}. */
    @Column(columnDefinition = "TEXT")
    @Nullable
    public String interruptionLog;

    @Nullable
    public User getOwner() {
        return owner;
    }

    @Transient
    public boolean getRun() {
        return false;
    }

    /**
     * No {@code MERGE} cascade: a browser payload's files lack the {@code @JsonIgnore}d
     * {@code testResult} and {@code owner}, so merging them would detach every file on save and let
     * the form rewrite any file's server-owned fields by id. A file changes only through
     * {@code FileMetadataService}; see {@code TestResultRoundTripTest}.
     */
    @OneToMany(mappedBy = "testResult", cascade = {CascadeType.PERSIST, CascadeType.REMOVE}, orphanRemoval = true)
    public List<FileMetadata> files;
}
