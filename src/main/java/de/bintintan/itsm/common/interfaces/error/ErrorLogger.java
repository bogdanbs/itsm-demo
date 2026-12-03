package de.bintintan.itsm.common.interfaces.error;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.faces.application.ViewExpiredException;

import java.util.logging.Level;
import java.util.logging.Logger;

@ApplicationScoped
public class ErrorLogger {
    private static final Logger LOG = Logger.getLogger(ErrorLogger.class.getName());

    void onError(@Observes ApplicationErrorEvent event) {
        Throwable cause = findCause(event.error(), ViewExpiredException.class);
        Level logLevel = cause != null ? Level.INFO : Level.SEVERE;
        LOG.log(logLevel, "Error on view " + event.viewId(), event.error());
    }

    private Throwable findCause(Throwable exception, Class<? extends Throwable> exceptionType) {
        Throwable current = exception;
        while (current != null) {
            if (exceptionType.isInstance(current)) {
                return current;
            }
            Throwable next = current.getCause();
            if (next == current) {
                break;
            }
            current = next;
        }
        return null;
    }
}