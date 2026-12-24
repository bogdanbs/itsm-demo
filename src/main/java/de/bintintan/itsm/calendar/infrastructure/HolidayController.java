package de.bintintan.itsm.calendar.infrastructure;

import de.bintintan.itsm.calendar.domain.Holiday;
import de.bintintan.itsm.calendar.domain.HolidayCalendar;
import jakarta.annotation.Resource;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.FacesContext;
import jakarta.faces.push.Push;
import jakarta.faces.push.PushContext;
import jakarta.faces.view.ViewScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

@Named
@ViewScoped
public class HolidayController implements Serializable {

    private static final Logger LOG = Logger.getLogger(HolidayController.class.getName());

    @Inject
    @Push(channel = "holidayLookupChannel")
    private PushContext holidayLookupChannel;
    @Inject
    private HolidayCalendar holidayCalendar;
    @Resource
    private transient ManagedExecutorService executorService;
    private final AtomicLong requestSequence = new AtomicLong(0);
    // Volatile toast state shared between background worker and JSF thread
    private volatile boolean loading;
    private volatile FacesMessage.Severity toastSeverity;
    private volatile String toastSummary;
    private volatile String toastDetail;

    public void checkHolidayDate(LocalDateTime date) {
        final long currentRequestId = requestSequence.incrementAndGet();
        final String user = FacesContext.getCurrentInstance().getExternalContext().getRemoteUser();
        this.loading = true;
        clearPendingToast();

        CompletableFuture.runAsync(() -> {
            try {
                List<Holiday> holidays = holidayCalendar.getHolidays(date.toLocalDate());
                List<Holiday> filteredHolidays =
                        holidays.stream().filter(hol -> hol.global() && hol.date().equals(date.toLocalDate())).toList();
                if (filteredHolidays.size() == 1) {
                    this.toastSeverity = FacesMessage.SEVERITY_WARN;
                    this.toastSummary = "Holiday check";
                    this.toastDetail = "The selected date is a holiday.";
                }
            } catch (Exception e) {
                LOG.log(Level.SEVERE, "Error processing holidays", e);
                if (requestSequence.get() == currentRequestId) {
                    this.toastSeverity = FacesMessage.SEVERITY_ERROR;
                    this.toastSummary = "Lookup failed";
                    this.toastDetail = e.getMessage();
                }
            } finally {
                if (requestSequence.get() == currentRequestId) {
                    this.loading = false;
                    holidayLookupChannel.send("done", user);
                }
            }
        }, executorService).whenComplete((ignored, ex) -> {
            if (ex != null) LOG.log(Level.SEVERE, "Holiday lookup task failed", ex);
        });
    }

    public void showLookupGrowl() {
        if (toastSummary != null) {
            FacesContext.getCurrentInstance()
                    .addMessage("lookupGrowlKey", new FacesMessage(toastSeverity, toastSummary, toastDetail));
            clearPendingToast();
        }
    }

    private void clearPendingToast() {
        this.toastSeverity = null;
        this.toastSummary = null;
        this.toastDetail = null;
    }

    public boolean isLoading() {
        return loading;
    }
}
