package de.bintintan.itsm.ticket.interfaces.web;

import jakarta.faces.event.WebsocketEvent;
import jakarta.websocket.CloseReason.CloseCodes;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WebsocketConnectionTrackerTest {

    private static final String CHANNEL = "ticketEditChannel";

    private final WebsocketConnectionTracker tracker = new WebsocketConnectionTracker();

    @Test
    void openedSocketMarksUserAsConnected() {
        tracker.onOpen(opened("alice"));

        assertEquals(Set.of("alice"), tracker.connectedUsers());
    }

    @Test
    void userStaysConnectedUntilLastSocketIsClosed() {
        tracker.onOpen(opened("alice"));
        tracker.onOpen(opened("alice"));          // second tab

        tracker.onClose(closed("alice"));
        assertEquals(Set.of("alice"), tracker.connectedUsers());

        tracker.onClose(closed("alice"));
        assertEquals(Set.of(), tracker.connectedUsers());
    }

    @Test
    void tracksUsersIndependently() {
        tracker.onOpen(opened("alice"));
        tracker.onOpen(opened("bob"));

        tracker.onClose(closed("alice"));

        assertEquals(Set.of("bob"), tracker.connectedUsers());
    }

    @Test
    void closeWithoutOpenIsIgnored() {
        tracker.onClose(closed("alice"));

        assertEquals(Set.of(), tracker.connectedUsers());
    }

    @Test
    void eventsWithoutUserAreIgnored() {
        tracker.onOpen(opened(null));
        tracker.onClose(closed(null));

        assertEquals(Set.of(), tracker.connectedUsers());
    }

    @Test
    void connectedUsersReturnsSnapshot() {
        tracker.onOpen(opened("alice"));
        Set<?> snapshot = tracker.connectedUsers();

        tracker.onClose(closed("alice"));

        assertEquals(Set.of("alice"), snapshot);
    }

    private static WebsocketEvent opened(String user) {
        return new WebsocketEvent(CHANNEL, user, null);
    }

    private static WebsocketEvent closed(String user) {
        return new WebsocketEvent(CHANNEL, user, CloseCodes.NORMAL_CLOSURE);
    }
}