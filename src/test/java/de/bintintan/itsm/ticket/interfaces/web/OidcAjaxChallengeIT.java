package de.bintintan.itsm.ticket.interfaces.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "itsm.baseUrl", matches = ".+")
class OidcAjaxChallengeIT {
    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final String base = System.getProperty("itsm.baseUrl");

    @Test
    void unauthenticatedAjaxGets401WithoutRedirect() throws Exception {
        HttpResponse<Void> r = client.send(
                HttpRequest.newBuilder(URI.create(base + "/tickets.xhtml")).header("Faces-Request", "partial/ajax")
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("jakarta.faces.partial.ajax=true")).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(401, r.statusCode());
        assertTrue(r.headers().firstValue("Location").isEmpty());
    }

    @Test
    void unauthenticatedPageGetStillRedirectsToKeycloak() throws Exception {
        HttpResponse<Void> r = client.send(
                HttpRequest.newBuilder(URI.create(base + "/tickets.xhtml")).header("Accept", "text/html").GET().build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(302, r.statusCode());
    }
}