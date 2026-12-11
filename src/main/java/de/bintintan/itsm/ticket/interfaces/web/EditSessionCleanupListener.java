package de.bintintan.itsm.ticket.interfaces.web;

import jakarta.inject.Inject;
import jakarta.servlet.annotation.WebListener;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;

@WebListener
public class EditSessionCleanupListener implements HttpSessionListener {
    @Inject
    private TicketViewManager ticketViewManager;

    @Override
    public void sessionDestroyed(HttpSessionEvent se) {
        ticketViewManager.unregisterSession(se.getSession().getId());
    }
}
