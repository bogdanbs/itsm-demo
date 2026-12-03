package de.bintintan.itsm.ticket.domain;

import jakarta.annotation.Nullable;
import jakarta.persistence.*;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.apache.commons.lang3.StringUtils;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Entity
@Table(name = "tickets", schema = "itsm")
public class Ticket {

    @Id
    @Column(name = "id")
    private UUID id;
    @NotBlank
    @Column(name = "title", nullable = false)
    @Size(max = 100)
    private String title;
    @Column(name = "description")
    private String description;
    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    private TicketStatus status = TicketStatus.OPEN;
    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "priority", nullable = false, length = 30)
    private TicketPriority priority;
    @Column(name = "assignee_id")
    private UUID assigneeId;
    @Column(name = "pending_user_since")
    private Instant pendingUserSince;
    @NotNull
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at")
    private Instant updatedAt;
    @NotNull
    @Column(name = "due_at", nullable = false)
    private Instant dueAt;
    @Column(name = "resolved_at")
    private Instant resolvedAt;
    @Column(name = "closed_at")
    private Instant closedAt;
    @Version
    private int version;

    protected Ticket() {
    }

    public Ticket(String title, String description, TicketPriority priority, Instant dueAt) {
        this.id = UUID.randomUUID();
        this.title = title;
        this.description = description;
        this.priority = priority;
        this.dueAt = dueAt;
    }

    @PrePersist
    protected void onCreate() {
        this.createdAt = Instant.now();
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = Instant.now();
    }

    public void startProgress(Instant now) {
        if (!canStart()) {
            throw new TicketProcessingException("Cannot start ticket. Status " + status + ", assigneeId=" + assigneeId);
        }
        transitionTo(TicketStatus.IN_PROGRESS, now);
    }

    public void assignTo(UUID assigneeId) {
        if (status == TicketStatus.RESOLVED || status == TicketStatus.CLOSED) {
            throw new TicketProcessingException("Ticket can no longer be assigned to. Status " + this.status);
        }
        if (assigneeId == null) {
            throw new TicketProcessingException("AssigneeId must not be null");
        }
        this.assigneeId = assigneeId;
    }

    public void requestUserInput(Instant now) {
        if (!canRequestInput()) {
            throw new InvalidStatusTransitionException(status, TicketStatus.PENDING_USER);
        }
        transitionTo(TicketStatus.PENDING_USER, now);
        pendingUserSince = now;
    }

    public void onUserReply(Instant now) {
        TicketStatus target = replyTarget().filter(this::isTransitionAllowed).orElseThrow(
                () -> new InvalidStatusTransitionException("Reply not allowed. Status " + status));
        transitionTo(target, now);
    }

    public void putOnHold(Instant now) {
        if (!canHold()) {
            throw new InvalidStatusTransitionException("Transition to status ON_HOLD not allowed. Status " + status);
        }
        transitionTo(TicketStatus.ON_HOLD, now);
    }

    public void resumeFromHold(Instant now) {
        TicketStatus target = resumeTarget().filter(this::isTransitionAllowed).orElseThrow(
                () -> new TicketProcessingException("Resuming from status ON_HOLD not allowed. Status " + status));
        transitionTo(target, now);
    }

    public void resolve(Instant now) {
        if (!canResolve()) {
            throw new InvalidStatusTransitionException("Transition to status RESOLVED not allowed. Status " + status);
        }
        transitionTo(TicketStatus.RESOLVED, now);
        resolvedAt = now;
    }

    public void close(Instant now) {
        if (!canClose()) {
            throw new InvalidStatusTransitionException("Transition to status CLOSED not allowed. Status " + status);
        }
        transitionTo(TicketStatus.CLOSED, now);
        closedAt = now;
    }

    public void reopen(Instant now) {
        TicketStatus target = reopenTarget().filter(this::isTransitionAllowed).orElseThrow(() -> new TicketProcessingException(
                "Only RESOLVED or CLOSED tickets can be reopened. Status " + status));
        transitionTo(target, now);
    }

    public boolean canStart() {
        return status == TicketStatus.OPEN && assigneeId != null && isTransitionAllowed(TicketStatus.IN_PROGRESS);
    }

    public boolean canReopen() {
        return reopenTarget().filter(this::isTransitionAllowed).isPresent();
    }

    public boolean canHold() {
        return isTransitionAllowed(TicketStatus.ON_HOLD);
    }

    public boolean canRequestInput() {
        return isTransitionAllowed(TicketStatus.PENDING_USER);
    }

    public boolean canReply() {
        return replyTarget().filter(this::isTransitionAllowed).isPresent();
    }

    public boolean canResume() {
        return resumeTarget().filter(this::isTransitionAllowed).isPresent();
    }

    public boolean canResolve() {
        return isTransitionAllowed(TicketStatus.RESOLVED);
    }

    public boolean canClose() {
        return isTransitionAllowed(TicketStatus.CLOSED);
    }

    private Optional<TicketStatus> reopenTarget() {
        return switch (status) {
            case RESOLVED -> Optional.of(assigneeId != null ? TicketStatus.IN_PROGRESS : TicketStatus.OPEN);
            case CLOSED -> Optional.of(TicketStatus.OPEN);
            default -> Optional.empty();
        };
    }

    private Optional<TicketStatus> resumeTarget() {
        if (status != TicketStatus.ON_HOLD) {
            return Optional.empty();
        }
        return assigneeId != null ? Optional.of(TicketStatus.IN_PROGRESS) : Optional.of(TicketStatus.OPEN);
    }

    private Optional<TicketStatus> replyTarget() {
        if (status != TicketStatus.PENDING_USER) {
            return Optional.empty();
        }
        return assigneeId != null ? Optional.of(TicketStatus.IN_PROGRESS) : Optional.of(TicketStatus.OPEN);
    }

    private boolean isTransitionAllowed(TicketStatus target) {
        return status.canTransitionTo(target) && (target != TicketStatus.IN_PROGRESS || assigneeId != null);
    }

    private void transitionTo(TicketStatus target, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        if (target == TicketStatus.IN_PROGRESS && assigneeId == null) {
            throw new TicketProcessingException("Ticket must be assigned before work can start.");
        }

        status = target;

        if (target != TicketStatus.PENDING_USER) {
            pendingUserSince = null;
        }
        if (target != TicketStatus.RESOLVED && target != TicketStatus.CLOSED) {
            resolvedAt = null;
        }
        if (target != TicketStatus.CLOSED) {
            closedAt = null;
        }
    }

    public void verifyVersion(int expectedVersion) throws TicketVersionConflictException {
        if (version != expectedVersion) {
            throw new TicketVersionConflictException(id, expectedVersion, version);
        }
    }

    public UUID getId() {
        return id;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public TicketStatus getStatus() {
        return status;
    }

    public TicketPriority getPriority() {
        return priority;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getDueAt() {
        return dueAt;
    }

    public Instant getClosedAt() {
        return closedAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public UUID getAssigneeId() {
        return assigneeId;
    }

    public Instant getPendingUserSince() {
        return pendingUserSince;
    }

    public int getVersion() {
        return version;
    }

    public void updateData(@Nullable String title, @Nullable String description, @Nullable TicketPriority priority,
                           @Nullable Instant dueAt) {
        if (this.status == TicketStatus.CLOSED) {
            throw new TicketProcessingException("Ticket is closed and can no longer be updated.");
        }
        if (!StringUtils.isBlank(title)) {
            this.title = title;
        }
        this.description = description;
        if (priority != null) {
            this.priority = priority;
        }
        if (dueAt != null) {
            this.dueAt = dueAt;
        }
    }
}
