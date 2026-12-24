package de.bintintan.itsm.calendar.infrastructure;

import de.bintintan.itsm.calendar.domain.HolidayServiceException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.rest.client.ext.ResponseExceptionMapper;

public class HolidayApiExceptionMapper implements ResponseExceptionMapper<HolidayServiceException> {

    @Override
    public HolidayServiceException toThrowable(Response response) {
        int status = response.getStatus();
        String body = response.hasEntity() ? response.readEntity(String.class) : "No details";

        return switch (status) {
            case 404 -> new HolidayServiceException("Item not found (404)");
            case 503, 504 -> new HolidayServiceException("Service unavailable (" + status + ")");
            default -> new HolidayServiceException("Remote API error (" + status + "): " + body);
        };
    }
}
