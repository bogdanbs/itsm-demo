package de.bintintan.itsm.calendar.domain;

import java.time.LocalDate;

public record Holiday(LocalDate date, String localName, String name, String countryCode, boolean fixed, boolean global) {
}
