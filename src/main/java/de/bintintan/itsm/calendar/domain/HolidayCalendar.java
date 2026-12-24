package de.bintintan.itsm.calendar.domain;

import java.time.LocalDate;
import java.util.List;

public interface HolidayCalendar {
    List<Holiday> getHolidays(LocalDate date);
}
