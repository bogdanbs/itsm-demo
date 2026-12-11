package de.bintintan.itsm.ticket.interfaces.web;

import java.io.Serializable;
import java.util.UUID;

public class ConflictEvent implements Serializable {
    public static final String TYPE_EDIT_CHANGED = "EDIT_CHANGED";
    public static final String TYPE_TICKET_SAVED = "TICKET_SAVED";

    private String type;
    private UUID ticketId;
    private String userName;

    public ConflictEvent() {
    }

    public ConflictEvent(String type, UUID ticketId, String userName) {
        this.type = type;
        this.ticketId = ticketId;
        this.userName = userName;
    }

    public String getType() {
        return type;
    }

    public UUID getTicketId() {
        return ticketId;
    }

    public String getUserName() {
        return userName;
    }
}