package de.bintintan.itsm.ticket.interfaces.web;

import jakarta.faces.push.PushContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TicketViewManagerTest {

    @Mock
    private PushContext pushContext;

    @InjectMocks
    private TicketViewManager ticketViewManager;

    @Test
    void tracksAndRemovesViewsIndependentlyForTheSameUser() {
        UUID ticketId = UUID.randomUUID();
        String sessionId = UUID.randomUUID().toString();
        UUID firstViewId = UUID.randomUUID();
        UUID secondViewId = UUID.randomUUID();

        ticketViewManager.registerEditor(ticketId, firstViewId, sessionId, "Alice");
        ticketViewManager.registerEditor(ticketId, secondViewId, sessionId, "Alice");

        assertEquals(Set.of("Alice"), ticketViewManager.getOtherEditors(ticketId, firstViewId));

        ticketViewManager.unregisterEditor(ticketId, firstViewId, sessionId);

        assertEquals(Set.of("Alice"), ticketViewManager.getOtherEditors(ticketId, firstViewId));
        assertEquals(Set.of(), ticketViewManager.getOtherEditors(ticketId, secondViewId));
    }

    @Test
    void reloadingTheSameViewRefreshesItsRegistrationInsteadOfAddingAnotherEditor() {
        UUID ticketId = UUID.randomUUID();
        String sessionId = UUID.randomUUID().toString();
        UUID viewId = UUID.randomUUID();

        ticketViewManager.registerEditor(ticketId, viewId, sessionId, "Bob");
        ticketViewManager.registerEditor(ticketId, viewId, sessionId, "Bob");

        assertEquals(Set.of(), ticketViewManager.getOtherEditors(ticketId, viewId));
    }

    @Test
    void editSessionIdentityCanChangeWithoutLeavingAStaleUsername() {
        UUID ticketId = UUID.randomUUID();
        String sessionId = UUID.randomUUID().toString();
        UUID viewId = UUID.randomUUID();
        UUID observerViewId = UUID.randomUUID();

        ticketViewManager.registerEditor(ticketId, viewId, sessionId, "Alice");
        ticketViewManager.heartbeat(ticketId, viewId, sessionId, "Bob");

        assertEquals(Set.of("Bob"), ticketViewManager.getOtherEditors(ticketId, observerViewId));
    }

    @Test
    void anotherSessionCannotRemoveAViewRegistration() {
        UUID ticketId = UUID.randomUUID();
        String sessionId = UUID.randomUUID().toString();
        UUID viewId = UUID.randomUUID();
        UUID observerViewId = UUID.randomUUID();

        ticketViewManager.registerEditor(ticketId, viewId, sessionId, "Alice");
        ticketViewManager.unregisterEditor(ticketId, viewId, UUID.randomUUID().toString());

        assertEquals(Set.of("Alice"), ticketViewManager.getOtherEditors(ticketId, observerViewId));
    }

    @Test
    void unregisterSessionRemovesOnlyThatSessionsViewsAcrossTickets() {
        UUID ticketA = UUID.randomUUID();
        UUID ticketB = UUID.randomUUID();
        String aliceSession = UUID.randomUUID().toString();
        String bobSession = UUID.randomUUID().toString();
        UUID observerViewId = UUID.randomUUID();

        ticketViewManager.registerEditor(ticketA, UUID.randomUUID(), aliceSession, "Alice");
        ticketViewManager.registerEditor(ticketB, UUID.randomUUID(), aliceSession, "Alice");
        ticketViewManager.registerEditor(ticketA, UUID.randomUUID(), bobSession, "Bob");
        clearInvocations(pushContext);

        ticketViewManager.unregisterSession(aliceSession);

        assertEquals(Set.of("Bob"), ticketViewManager.getOtherEditors(ticketA, observerViewId));
        assertEquals(Set.of(), ticketViewManager.getOtherEditors(ticketB, observerViewId));
        verify(pushContext, times(1)).send(
                argThat((ConflictEvent e) -> ConflictEvent.TYPE_EDIT_CHANGED.equals(e.getType())), eq(Set.of("Bob")));
    }

    @Test
    void unregisterUnknownSessionDoesNotPush() {
        ticketViewManager.registerEditor(UUID.randomUUID(), UUID.randomUUID(), "s1", "Alice");
        clearInvocations(pushContext);

        ticketViewManager.unregisterSession("unknown");

        verifyNoInteractions(pushContext);
    }
}
