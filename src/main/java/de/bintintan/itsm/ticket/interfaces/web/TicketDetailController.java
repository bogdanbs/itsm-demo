package de.bintintan.itsm.ticket.interfaces.web;

import de.bintintan.itsm.ticket.application.TicketService;
import de.bintintan.itsm.ticket.application.error.TicketNotFoundException;
import de.bintintan.itsm.ticket.domain.InvalidStatusTransitionException;
import de.bintintan.itsm.ticket.domain.Ticket;
import de.bintintan.itsm.ticket.domain.TicketProcessingException;
import de.bintintan.itsm.ticket.domain.TicketStatus;
import de.bintintan.itsm.ticket.interfaces.dto.TicketDTO;
import de.bintintan.itsm.ticket.interfaces.dto.TicketStatusDTO;
import de.bintintan.itsm.ticket.interfaces.mapper.TicketMapper;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.FacesContext;
import jakarta.faces.view.ViewScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.apache.commons.lang3.StringUtils;

import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ResourceBundle;
import java.util.UUID;

@Named
@ViewScoped
public class TicketDetailController implements Serializable {

    @Inject
    private TicketService ticketService;
    @Inject
    private TicketMapper ticketMapper;

    private TicketDTO ticketDto;

    private TicketStatusDTO ticketStatusDTO;

    private UUID assigneeId;

    private UUID id;

    public String load() {
        Ticket ticket = ticketService.findById(id).orElse(null);
        if (ticket == null) {
            return redirectToTicketsNotFound();
        }
        ticketDto = ticketMapper.toDTO(ticket);
        assigneeId = ticket.getAssigneeId();
        ticketStatusDTO = new TicketStatusDTO(ticket.getStatus(),
                ticket.getStatus() == TicketStatus.OPEN && ticket.getStatus().canTransitionTo(TicketStatus.IN_PROGRESS),
                ticket.canResolve(),
                ticket.canClose(),
                ticket.canHold(),
                ticket.canResume(),
                ticket.canReopen(),
                ticket.canRequestInput(),
                ticket.canReply());
        return null;
    }

    public boolean isCanStartDisabled() {
        return !ticketStatusDTO.canShowStartDialog();
    }

    public boolean isCanResolveDisabled() {
        return !ticketStatusDTO.canResolve();
    }

    public boolean isCanCloseDisabled() {
        return !ticketStatusDTO.canClose();
    }

    public boolean isCanHoldDisabled() {
        return !ticketStatusDTO.canHold();
    }

    public boolean isCanResumeDisabled() {
        return !ticketStatusDTO.canResume();
    }

    public boolean isCanRequestInputDisabled() {
        return !ticketStatusDTO.canRequestInput();
    }

    public boolean isCanReplyDisabled() {
        return !ticketStatusDTO.canReply();
    }

    public boolean isCanReopenDisabled() {
        return !ticketStatusDTO.canReopen();
    }

    public String start() {
        return executeTicketAction(() -> ticketService.startTicket(id, assigneeId));
    }

    public String resolve() {
        return executeTicketAction(() -> ticketService.resolve(id));
    }

    public String close() {
        return executeTicketAction(() -> ticketService.close(id));
    }

    public String setOnHold() {
        return executeTicketAction(() -> ticketService.putOnHold(id));
    }

    public String reopen() {
        return executeTicketAction(() -> ticketService.reopen(id));
    }

    public String resume() {
        return executeTicketAction(() -> ticketService.resumeFromHold(id));
    }

    public String requestInput() {
        return executeTicketAction(() -> ticketService.requestInput(id));
    }

    public String reply() {
        return executeTicketAction(() -> ticketService.reply(id));
    }

    private String executeTicketAction(Runnable action) {
        try {
            action.run();
            addMessage(FacesMessage.SEVERITY_INFO, "ticket.action.statusChanged.summary",
                    "ticket.action.statusChanged.detail", null);
        } catch (InvalidStatusTransitionException e) {
            addMessage(FacesMessage.SEVERITY_ERROR, "ticket.action.statusChanged.error.summary",
                    "ticket.action.statusChanged.error.detail", e.getLocalizedMessage());
        } catch (TicketProcessingException e) {
            addMessage(FacesMessage.SEVERITY_ERROR, "ticket.action.notAllowed.summary",
                    "ticket.action.notAllowed.detail", e.getLocalizedMessage());
        } catch (TicketNotFoundException e) {
            return redirectToTicketsNotFound();
        }
        return load();
    }

    private void addMessage(FacesMessage.Severity severity, String summaryKey, String detailKey,
                            String additionalInfo) {
        FacesContext context = FacesContext.getCurrentInstance();
        ResourceBundle messages = context.getApplication().getResourceBundle(context, "messages");
        String message = StringUtils.isNotBlank(additionalInfo) ? messages.getString(
                detailKey) + " " + additionalInfo : messages.getString(detailKey);
        context.addMessage(null, new FacesMessage(severity, messages.getString(summaryKey), message));
    }

    private String redirectToTicketsNotFound() {
        FacesContext context = FacesContext.getCurrentInstance();
        ResourceBundle messages = context.getApplication().getResourceBundle(context, "messages");
        context.addMessage(null, new FacesMessage(FacesMessage.SEVERITY_ERROR,
                messages.getString("ticket.action.ticketNotFound.summary"),
                messages.getString("ticket.action.ticketNotFound.detail")));
        context.getExternalContext().getFlash().setKeepMessages(true);
        return "/tickets.xhtml?faces-redirect=true";
    }

    public LocalDateTime getDueAtLocal() {
        Instant dueAt = ticketDto.dueAt();
        return dueAt == null ? null : dueAt.atZone(WebUtils.EU_CH_ZONE_ID).toLocalDateTime();
    }

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public UUID getAssigneeId() {
        return assigneeId;
    }

    public void setAssigneeId(UUID id) {
        this.assigneeId = id;
    }

    public TicketDTO getTicketDto() {
        return ticketDto;
    }

    public void setTicketDto(TicketDTO ticketDto) {
        this.ticketDto = ticketDto;
    }
}
