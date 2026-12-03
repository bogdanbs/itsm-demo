package de.bintintan.itsm.common.interfaces.error;

import jakarta.faces.context.ExceptionHandler;
import jakarta.faces.context.ExceptionHandlerFactory;

public class ApplicationErrorEventExceptionHandlerFactory extends ExceptionHandlerFactory {

    public ApplicationErrorEventExceptionHandlerFactory(ExceptionHandlerFactory wrapped) {
        super(wrapped);
    }

    @Override
    public ExceptionHandler getExceptionHandler() {
        return new ApplicationErrorEventExceptionHandler(getWrapped().getExceptionHandler());
    }
}