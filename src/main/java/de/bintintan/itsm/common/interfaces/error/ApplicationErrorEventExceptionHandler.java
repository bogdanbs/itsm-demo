package de.bintintan.itsm.common.interfaces.error;

import de.bintintan.itsm.common.CommonUtils;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.faces.FacesException;
import jakarta.faces.application.ViewExpiredException;
import jakarta.faces.context.ExceptionHandler;
import jakarta.faces.context.ExceptionHandlerWrapper;
import jakarta.faces.context.FacesContext;
import jakarta.faces.event.ExceptionQueuedEvent;
import jakarta.faces.event.ExceptionQueuedEventContext;

import java.io.IOException;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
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

        Iterator<ExceptionQueuedEvent> iterator = getUnhandledExceptionQueuedEvents().iterator();
        while (iterator.hasNext()) {
            ExceptionQueuedEvent queued = iterator.next();
            Throwable error = ((ExceptionQueuedEventContext) queued.getSource()).getException();
            Throwable cause = CommonUtils.findCause(error, ViewExpiredException.class);
            if (cause instanceof ViewExpiredException vee) {
                iterator.remove();
                String url = context.getApplication().getViewHandler()
                        .getRedirectURL(context, vee.getViewId(), Map.of(), false);
                try {
                    context.getExternalContext().redirect(url);
                    LOG.fine("ViewExpiredException occurred, page redirected");
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                context.responseComplete();
                return;
            }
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