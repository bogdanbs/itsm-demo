package de.bintintan.itsm.calendar.infrastructure;

import de.bintintan.itsm.calendar.infrastructure.dto.HolidayDTO;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

import java.util.List;

@Path("/api/v3/PublicHolidays")
@RegisterRestClient(configKey = "holiday-api")
@RegisterProvider(HolidayApiExceptionMapper.class)
@Produces(MediaType.APPLICATION_JSON)
public interface HolidayClient {

    @GET
    @Path("/{year}/{country}")
    List<HolidayDTO> getHolidays(@PathParam("year") String year, @PathParam("country") String country);
}
