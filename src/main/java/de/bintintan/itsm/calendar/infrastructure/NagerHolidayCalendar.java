package de.bintintan.itsm.calendar.infrastructure;

import de.bintintan.itsm.calendar.domain.Holiday;
import de.bintintan.itsm.calendar.domain.HolidayCalendar;
import de.bintintan.itsm.calendar.domain.HolidayServiceException;
import de.bintintan.itsm.calendar.infrastructure.mapper.HolidayMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import org.eclipse.microprofile.rest.client.inject.RestClient;

import java.net.SocketTimeoutException;
import java.time.LocalDate;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

@ApplicationScoped
public class NagerHolidayCalendar implements HolidayCalendar {

    private static final Logger LOG = Logger.getLogger(NagerHolidayCalendar.class.getName());

    @Inject
    @RestClient
    private HolidayClient apiClient;
    @Inject
    private HolidayMapper holidayMapper;

    @Override
    public List<Holiday> getHolidays(LocalDate date) {
        try {
            return apiClient.getHolidays(Integer.toString(date.getYear()), System.getenv("HOLIDAY_COUNTRY")).stream()
                    .map(dto -> holidayMapper.fromDTO(dto)).toList();
        } catch (HolidayServiceException e) {
            LOG.log(Level.SEVERE, "Error retrieving holidays", e);
            throw e;
        } catch (ProcessingException e) {
            LOG.log(Level.SEVERE, "Processing exception during holiday retrieval.", e);
            if (e.getCause() instanceof SocketTimeoutException) {
                throw new HolidayServiceException("Request timed out");
            }
            throw new HolidayServiceException("Network error reaching service");
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Exception during holiday retrieval.", e);
            throw new HolidayServiceException("Error getting holidays");
        }
    }

}
