package de.bintintan.itsm.common.interfaces.error;

import java.time.Instant;

public record ApplicationErrorEvent(Throwable error, String viewId, Instant occurredAt) {
}
