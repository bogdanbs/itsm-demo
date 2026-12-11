package de.bintintan.itsm.ticket.interfaces.rest;

import de.bintintan.itsm.common.interfaces.security.CurrentRequestIdentity;
import de.bintintan.itsm.ticket.interfaces.web.TicketViewManager;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;

import java.util.UUID;

@Path("/conflict")
@RolesAllowed("ITSM_READ")
@RequestScoped
public class ConflictBeaconResource {
    @Inject
    private TicketViewManager ticketViewManager;

    @Inject
    private CurrentRequestIdentity currentRequestIdentity;

    @POST
    @Path("/leave/{ticketId}/{editId}")
    public Response leaveTicket(@PathParam("ticketId") UUID ticketId,
                                @PathParam("editId") UUID editId) {
        ticketViewManager.unregisterEditor(ticketId, editId, currentRequestIdentity.getSessionId().orElse(null));
        return Response.noContent().build();
    }
}
