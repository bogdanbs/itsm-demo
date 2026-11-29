package de.bintintan.itsm.ticket.interfaces.web;

import de.bintintan.itsm.ticket.domain.TicketPriority;
import jakarta.validation.constraints.FutureOrPresent;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.io.Serializable;
import java.time.LocalDateTime;

public class NewTicketForm implements Serializable {

    @NotBlank(message = "{ticket.title.required}")
    @Size(max = 100, message = "{ticket.title.maxSize}")
    private String title;
    private String description;
    @NotNull(message = "{ticket.dueAt.required}")
    @FutureOrPresent(message = "{ticket.dueAt.future}")
    private LocalDateTime dueAtLocal;
    @NotNull(message = "{ticket.priority.required}")
    private TicketPriority priority;

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public LocalDateTime getDueAtLocal() {
        return dueAtLocal;
    }

    public void setDueAtLocal(LocalDateTime dueAtLocal) {
        this.dueAtLocal = dueAtLocal;
    }

    public TicketPriority getPriority() {
        return priority;
    }

    public void setPriority(TicketPriority priority) {
        this.priority = priority;
    }

    public TicketPriority[] getPriorities() {
        return TicketPriority.values();
    }
}
