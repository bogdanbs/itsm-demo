package de.bintintan.itsm.ticket.interfaces.web;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.push.Push;
import jakarta.faces.push.PushContext;
import jakarta.inject.Inject;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static de.bintintan.itsm.ticket.interfaces.web.ConflictEvent.TYPE_EDIT_CHANGED;
import static de.bintintan.itsm.ticket.interfaces.web.ConflictEvent.TYPE_TICKET_SAVED;
import static java.util.stream.Collectors.toSet;

@ApplicationScoped
public class TicketViewManager {

    private static final Duration EDIT_TIMEOUT = Duration.ofSeconds(90);

    private final Map<UUID, Map<UUID, EditorSession>> activeEditors = new ConcurrentHashMap<>();

    @Inject
    @Push(channel = "ticketEditChannel")
    private PushContext pushContext;

    public void registerEditor(UUID ticketId, UUID editSessionId, String sessionId, String username) {
        updateEditSession(ticketId, editSessionId, sessionId, username);
    }

    public void heartbeat(UUID ticketId, UUID editSessionId, String sessionId, String username) {
        updateEditSession(ticketId, editSessionId, sessionId, username);
    }

    public void unregisterEditor(UUID ticketId, UUID editSessionId, String sessionId) {
        if (ticketId == null || editSessionId == null || sessionId == null) {
            return;
        }

        purgeExpired();
        boolean[] removed = {false};
        activeEditors.computeIfPresent(ticketId, (id, editors) -> {
            EditorSession editSession = editors.get(editSessionId);
            if (editSession != null && editSession.sessionId().equals(sessionId)) {
                removed[0] = editors.remove(editSessionId, editSession);
            }
            return editors.isEmpty() ? null : editors;
        });
        if (removed[0]) {
            sendEditSessionChanged(ticketId);
        }
    }

    public void unregisterSession(String sessionId) {
        activeEditors.forEach((ticketId, ignored) -> {
            boolean[] removed = {false};
            activeEditors.computeIfPresent(ticketId, (id, editors) -> {
                editors.forEach((editSessionId, editSession) -> {
                    if (editSession.sessionId().equals(sessionId)
                            && editors.remove(editSessionId, editSession)) {
                        removed[0] = true;
                    }
                });
                return editors.isEmpty() ? null : editors;
            });
            if (removed[0]) {
                sendEditSessionChanged(ticketId);
            }
        });
    }

    public void notifyTicketSaved(UUID ticketId, String savedBy) {
        if (ticketId == null) return;
        pushContext.send(new ConflictEvent(TYPE_TICKET_SAVED, ticketId, savedBy), editorsOf(ticketId));
    }

    public Set<String> getOtherEditors(UUID ticketId, UUID currentEditSessionId) {
        purgeExpired();
        Set<String> otherEditors = new HashSet<>();
        activeEditors.computeIfPresent(ticketId, (id, editors) -> {
            editors.forEach((editSessionId, editSession) -> {
                if (!editSessionId.equals(currentEditSessionId)) {
                    otherEditors.add(editSession.username());
                }
            });
            return editors.isEmpty() ? null : editors;
        });
        return otherEditors;
    }

    private void updateEditSession(UUID ticketId, UUID editSessionId, String sessionId, String username) {
        if (ticketId == null || editSessionId == null || sessionId == null || username == null) {
            return;
        }

        purgeExpired();
        EditorSession newEditSession = new EditorSession(sessionId, username, Instant.now());
        boolean[] changed = {false};
        activeEditors.compute(ticketId, (id, editors) -> {
            Map<UUID, EditorSession> ticketEditors =
                    editors == null ? new ConcurrentHashMap<>() : editors;
            EditorSession previous = ticketEditors.put(editSessionId, newEditSession);
            changed[0] = previous == null
                    || !previous.sessionId().equals(sessionId)
                    || !previous.username().equals(username);
            return ticketEditors;
        });
        if (changed[0]) {
            sendEditSessionChanged(ticketId);
        }
    }

    private void purgeExpired() {
        Instant expiry = Instant.now().minus(EDIT_TIMEOUT);
        activeEditors.forEach((ticketId, ignored) -> {
            boolean[] removed = {false};
            activeEditors.computeIfPresent(ticketId, (id, editors) -> {
                editors.forEach((editSessionId, editSession) -> {
                    if (editSession.lastSeen().isBefore(expiry)
                            && editors.remove(editSessionId, editSession)) {
                        removed[0] = true;
                    }
                });
                return editors.isEmpty() ? null : editors;
            });
            if (removed[0]) {
                sendEditSessionChanged(ticketId);
            }
        });
    }

    private void sendEditSessionChanged(UUID ticketId) {
        pushContext.send(new ConflictEvent(TYPE_EDIT_CHANGED, ticketId, null), editorsOf(ticketId));
    }

    private Set<String> editorsOf(UUID ticketId) {
        Map<UUID, EditorSession> editors = activeEditors.getOrDefault(ticketId, Map.of());
        return editors.values().stream().map(EditorSession::username).collect(toSet());
    }

    private record EditorSession(String sessionId, String username, Instant lastSeen) {
    }
}
