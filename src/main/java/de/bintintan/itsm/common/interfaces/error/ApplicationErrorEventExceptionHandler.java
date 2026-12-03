package de.bintintan.itsm.common.interfaces.error;

import jakarta.enterprise.inject.spi.CDI;
import jakarta.faces.FacesException;
import jakarta.faces.context.ExceptionHandler;
import jakarta.faces.context.ExceptionHandlerWrapper;
import jakarta.faces.context.FacesContext;
import jakarta.faces.event.ExceptionQueuedEvent;
import jakarta.faces.event.ExceptionQueuedEventContext;

import java.time.Instant;
import java.util.logging.Level;
import java.util.logging.Logger;

public class ApplicationErrorEventExceptionHandler extends ExceptionHandlerWrapper {

    private static final Logger LOG = Logger.getLogger(ApplicationErrorEventExceptionHandler.class.getName());

    public ApplicationErrorEventExceptionHandler(ExceptionHandler wrapped) {
        super(wrapped);
    }

    @Override
    public void handle() throws FacesException {
        FacesContext context = FacesContext.getCurrentInstance();
        String viewId = context.getViewRoot() != null ? context.getViewRoot().getViewId() : null;

        for (ExceptionQueuedEvent queued : getUnhandledExceptionQueuedEvents()) {
            Throwable error = ((ExceptionQueuedEventContext) queued.getSource()).getException();
            fire(new ApplicationErrorEvent(error, viewId, Instant.now()));
        }

        super.handle();
    }

    private void fire(ApplicationErrorEvent event) {
        try {
            CDI.current().getBeanManager().getEvent().select(ApplicationErrorEvent.class).fire(event);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Error observer failed", e);
        }
    }
}