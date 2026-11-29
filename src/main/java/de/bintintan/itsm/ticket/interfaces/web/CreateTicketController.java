package de.bintintan.itsm.ticket.interfaces.web;

import de.bintintan.itsm.ticket.application.TicketService;
import de.bintintan.itsm.ticket.domain.TicketProcessingException;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.FacesContext;
import jakarta.faces.view.ViewScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.primefaces.PrimeFaces;

import java.io.Serializable;
import java.time.Instant;
import java.util.logging.Level;
import java.util.logging.Logger;

@Named
@ViewScoped
public class CreateTicketController implements Serializable {

    private static final Logger LOG = Logger.getLogger(CreateTicketController.class.getName());

    @Inject
    private TicketService ticketService;

    private NewTicketForm newTicketForm = new NewTicketForm();

    public void create() {
        Instant dueAt = newTicketForm.getDueAtLocal().atZone(WebUtils.EU_CH_ZONE_ID).toInstant();
        try {
            ticketService.create(newTicketForm.getTitle(), newTicketForm.getDescription(), newTicketForm.getPriority(), dueAt, null);
            FacesContext.getCurrentInstance().addMessage(null,
                    new FacesMessage(FacesMessage.SEVERITY_INFO, "Ticket created", "The ticket was saved."));
            PrimeFaces.current().ajax().update("ticketForm:messages");
        } catch (TicketProcessingException ex) {
            FacesContext.getCurrentInstance().addMessage(null, new FacesMessage(FacesMessage.SEVERITY_ERROR, "Error",
                    "Error occurred when saving the ticket. " + ex.getLocalizedMessage()));
            FacesContext.getCurrentInstance().validationFailed();
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Exception occurred when creating ticket", e);
            FacesContext.getCurrentInstance().addMessage(null,
                    new FacesMessage(FacesMessage.SEVERITY_ERROR, "Error", "The ticket cannot be created."));
            FacesContext.getCurrentInstance().validationFailed();
        }
    }

    public void prepare() {
        newTicketForm = new NewTicketForm();
    }

    public NewTicketForm getNewTicketForm() {
        return newTicketForm;
    }

    public void setNewTicketForm(NewTicketForm newTicketForm) {
        this.newTicketForm = newTicketForm;
    }
}
