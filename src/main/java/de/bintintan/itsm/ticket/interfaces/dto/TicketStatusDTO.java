package de.bintintan.itsm.ticket.interfaces.dto;

import de.bintintan.itsm.ticket.domain.TicketStatus;

public record TicketStatusDTO(TicketStatus currentStatus, boolean canShowStartDialog, boolean canResolve, boolean canClose,
                              boolean canHold, boolean canResume, boolean canReopen, boolean canRequestInput, boolean canReply) {
}
