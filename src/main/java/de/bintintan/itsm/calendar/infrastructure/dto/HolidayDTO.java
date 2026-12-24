package de.bintintan.itsm.calendar.infrastructure.dto;

public record HolidayDTO(String date, String localName, String name, String countryCode, boolean fixed, boolean global) {
}
