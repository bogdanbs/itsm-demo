package de.bintintan.itsm.ticket.interfaces.web;

import de.bintintan.itsm.common.interfaces.security.CurrentRequestIdentity;
import de.bintintan.itsm.ticket.application.TicketService;
import de.bintintan.itsm.ticket.application.UpdateTicketCommand;
import de.bintintan.itsm.ticket.application.error.TicketNotFoundException;
import de.bintintan.itsm.ticket.domain.*;
import de.bintintan.itsm.ticket.interfaces.dto.TicketDTO;
import de.bintintan.itsm.ticket.interfaces.dto.TicketStatusDTO;
import de.bintintan.itsm.ticket.interfaces.mapper.TicketMapper;
import jakarta.annotation.PreDestroy;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.FacesContext;
import jakarta.faces.view.ViewScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.persistence.OptimisticLockException;
import org.apache.commons.lang3.StringUtils;
import org.primefaces.PrimeFaces;

import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.UUID;

@Named
@ViewScoped
public class TicketDetailController implements Serializable {

    @Inject
    private TicketService ticketService;
    @Inject
    private TicketMapper ticketMapper;
    @Inject
    private TicketViewManager ticketViewManager;
    @Inject
    private CurrentRequestIdentity currentRequestIdentity;

    private TicketDTO ticketDto;

    private TicketStatusDTO ticketStatusDTO;

    private UUID assigneeId;

    private UUID id;

    private int version;

    private EditTicketForm editTicketForm;

    private UUID editId;

    private UUID registeredTicketId;

    private String editSessionId;

    public String load() {
        if (registeredTicketId != null && !registeredTicketId.equals(id)) {
            unregisterEdit();
        }
        Ticket ticket = ticketService.findById(id).orElse(null);
        if (ticket == null) {
            unregisterEdit();
            return redirectToTicketsNotFound();
        }
        readTicketData(ticket);
        if (editId == null) {
            editId = UUID.randomUUID();
        }
        registerEdit(ticket.getId());
        return null;
    }

    public String getConflictWarning() {
        if (registeredTicketId == null) {
            return null;
        }
        Set<String> others = ticketViewManager.getOtherEditors(registeredTicketId, editId);
        if (others.isEmpty()) {
            return null;
        }
        return "Warning: " + String.join(", ", others) + " is also viewing/editing this ticket.";
    }

    public String getCurrentUsername() {
        return currentRequestIdentity.getUsername();
    }

    public UUID getEditId() {
        return editId;
    }

    public void setEditId(UUID editId) {
        if (this.editId != null && !this.editId.equals(editId)
                && registeredTicketId != null) {
            unregisterEdit();
        }
        this.editId = editId;
    }

    public void registerCurrentView() {
        if (ticketDto == null || editId == null) {
            throw new IllegalStateException("Ticket edit session has not been initialized.");
        }
        registerEdit(ticketDto.id());
    }

    public void heartbeatEdit() {
        if (registeredTicketId != null) {
            ticketViewManager.heartbeat(registeredTicketId, editId, editSessionId, getCurrentUsername());
        }
    }

    public void refreshEditIdentity() {
        heartbeatEdit();
    }

    @PreDestroy
    public void cleanup() {
        unregisterEdit();
    }

    public void onRemoteSaveNotification() {
        String actor = FacesContext.getCurrentInstance().getExternalContext().getRequestParameterMap().get("savedBy");

        FacesContext.getCurrentInstance().addMessage(null,
                new FacesMessage(FacesMessage.SEVERITY_WARN, "Ticket Updated",
                        (actor != null ? actor : "Another agent") + " just saved changes to this ticket."));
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
        return executeTicketAction(() -> ticketService.startTicket(id, assigneeId, version));
    }

    public String resolve() {
        return executeTicketAction(() -> ticketService.resolve(id, version));
    }

    public String close() {
        return executeTicketAction(() -> ticketService.close(id, version));
    }

    public String setOnHold() {
        return executeTicketAction(() -> ticketService.putOnHold(id, version));
    }

    public String reopen() {
        return executeTicketAction(() -> ticketService.reopen(id, version));
    }

    public String resume() {
        return executeTicketAction(() -> ticketService.resumeFromHold(id, version));
    }

    public String requestInput() {
        return executeTicketAction(() -> ticketService.requestInput(id, version));
    }

    public String reply() {
        return executeTicketAction(() -> ticketService.reply(id, version));
    }

    public String saveChanges() {
        return executeTicketAction(() -> {
            UpdateTicketCommand ticketCommand =
                    new UpdateTicketCommand(editTicketForm.getTitle(), editTicketForm.getDescription(),
                            editTicketForm.getPriority(), null,
                            editTicketForm.getDueAtLocal().atZone(WebUtils.EU_CH_ZONE_ID).toInstant());
            Ticket newTicket = ticketService.update(ticketDto.id(), version, ticketCommand);
            readTicketData(newTicket);
            ticketViewManager.notifyTicketSaved(newTicket.getId(), getCurrentUsername());
        });
    }

    public LocalDateTime getDueAtLocal() {
        if (ticketDto == null) {
            throw new IllegalStateException("Ticket edit session has not been initialized.");
        }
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

    public EditTicketForm getEditTicketForm() {
        return editTicketForm;
    }

    public void setEditTicketForm(EditTicketForm editTicketForm) {
        this.editTicketForm = editTicketForm;
    }

    private String executeTicketAction(Runnable action) {
        boolean succeeded = false;
        try {
            action.run();
            succeeded = true;
            addMessage(FacesMessage.SEVERITY_INFO, "ticket.action.statusChanged.summary",
                    "ticket.action.statusChanged.detail", null);
        } catch (OptimisticLockException e) {
            FacesContext.getCurrentInstance().addMessage(null, new FacesMessage(FacesMessage.SEVERITY_ERROR, "Conflict",
                    "Another agent saved changes before you. Please reload the ticket."));
            return null;
        } catch (InvalidStatusTransitionException e) {
            addMessage(FacesMessage.SEVERITY_ERROR, "ticket.action.statusChanged.error.summary",
                    "ticket.action.statusChanged.error.detail", e.getLocalizedMessage());
        } catch (TicketProcessingException e) {
            addMessage(FacesMessage.SEVERITY_ERROR, "ticket.action.notAllowed.summary",
                    "ticket.action.notAllowed.detail", e.getLocalizedMessage());
        } catch (TicketVersionConflictException ve) {
            addMessage(FacesMessage.SEVERITY_ERROR, "ticket.update.versionConflict.summary",
                    "ticket.update.versionConflict.detail", ve.getLocalizedMessage());
            return null;
        } catch (TicketNotFoundException e) {
            return redirectToTicketsNotFound();
        }
        PrimeFaces.current().ajax().addCallbackParam("actionSucceeded", succeeded);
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

    private void readTicketData(Ticket ticket) {
        ticketDto = ticketMapper.toDTO(ticket);
        assigneeId = ticket.getAssigneeId();
        version = ticket.getVersion();
        ticketStatusDTO = new TicketStatusDTO(ticket.getStatus(),
                ticket.getStatus() == TicketStatus.OPEN && ticket.getStatus().canTransitionTo(TicketStatus.IN_PROGRESS),
                ticket.canResolve(), ticket.canClose(), ticket.canHold(), ticket.canResume(), ticket.canReopen(),
                ticket.canRequestInput(), ticket.canReply());
        editTicketForm = new EditTicketForm();
        editTicketForm.setTitle(ticket.getTitle());
        editTicketForm.setDescription(ticket.getDescription());
        editTicketForm.setDueAtLocal(ticket.getDueAt().atZone(WebUtils.EU_CH_ZONE_ID).toLocalDateTime());
        editTicketForm.setPriority(ticket.getPriority());
    }

    private void registerEdit(UUID ticketId) {
        registeredTicketId = ticketId;
        editSessionId = currentRequestIdentity.getSessionId().orElse(null);
        ticketViewManager.registerEditor(ticketId, editId, editSessionId, getCurrentUsername());
    }

    private void unregisterEdit() {
        if (registeredTicketId != null) {
            ticketViewManager.unregisterEditor(registeredTicketId, editId, editSessionId);
            registeredTicketId = null;
            editSessionId = null;
        }
    }
}
