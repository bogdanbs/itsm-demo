package de.bintintan.itsm.ticket.interfaces.web;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.faces.event.WebsocketEvent;

import java.io.Serializable;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class WebsocketConnectionTracker {

    private final Map<Serializable, Integer> openSockets = new ConcurrentHashMap<>();

    void onOpen(@Observes @WebsocketEvent.Opened WebsocketEvent event) {
        if (event.getUser() != null) {
            openSockets.merge(event.getUser(), 1, Integer::sum);
        }
    }

    void onClose(@Observes @WebsocketEvent.Closed WebsocketEvent event) {
        if (event.getUser() != null) {
            openSockets.computeIfPresent(event.getUser(), (u, n) -> n > 1 ? n - 1 : null);
        }
    }

    public Set<Serializable> connectedUsers() {
        return Set.copyOf(openSockets.keySet());
    }
}
