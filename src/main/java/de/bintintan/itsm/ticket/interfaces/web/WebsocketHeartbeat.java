package de.bintintan.itsm.ticket.interfaces.web;

import jakarta.ejb.Schedule;
import jakarta.ejb.Singleton;
import jakarta.faces.push.Push;
import jakarta.faces.push.PushContext;
import jakarta.inject.Inject;

import java.io.Serializable;
import java.util.Map;
import java.util.Set;

@Singleton
public class WebsocketHeartbeat {

    @Inject
    WebsocketConnectionTracker tracker;
    @Inject
    @Push(channel = "ticketEditChannel")
    PushContext pushContext;

    @Schedule(second = "*/30", minute = "*", hour = "*", persistent = false)
    void ping() {
        Set<Serializable> users = tracker.connectedUsers();
        if (!users.isEmpty()) {
            pushContext.send(Map.of("type", "PING"), users);
        }
    }
}