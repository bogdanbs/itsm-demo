package de.bintintan.itsm.common.interfaces.security;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import java.security.Principal;
import java.util.Optional;

@RequestScoped
public class CurrentRequestIdentity {
    @Inject
    private Principal principal;
    @Inject
    private HttpServletRequest request;

    public Optional<String> getSessionId() {
        return Optional.ofNullable(request.getSession(false)).map(HttpSession::getId);
    }

    public String getUsername() {
        return principal != null ? principal.getName() : "anonymous";
    }
}
