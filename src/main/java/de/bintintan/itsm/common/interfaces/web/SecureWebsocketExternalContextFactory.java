package de.bintintan.itsm.common.interfaces.web;

import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.ExternalContextFactory;
import jakarta.faces.context.ExternalContextWrapper;

/**
 * Mojarra builds f:websocket URLs with a hard-coded "ws" scheme. Behind HTTPS
 * the browser blocks them as mixed content: use "wss" for secure requests.
 */
public class SecureWebsocketExternalContextFactory extends ExternalContextFactory {

    public SecureWebsocketExternalContextFactory(ExternalContextFactory wrapped) {
        super(wrapped);
    }

    @Override
    public ExternalContext getExternalContext(Object context, Object request, Object response) {
        return new ExternalContextWrapper(getWrapped().getExternalContext(context, request, response)) {
            @Override
            public String encodeWebsocketURL(String url) {
                String encoded = super.encodeWebsocketURL(url);
                return "https".equals(getRequestScheme()) && encoded.startsWith("ws://")
                        ? "wss://" + encoded.substring("ws://".length())
                        : encoded;
            }
        };
    }
}