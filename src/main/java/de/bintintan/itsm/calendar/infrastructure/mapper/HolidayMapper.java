package de.bintintan.itsm.calendar.infrastructure.mapper;

import de.bintintan.itsm.calendar.domain.Holiday;
import de.bintintan.itsm.calendar.infrastructure.dto.HolidayDTO;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.MappingConstants;
import org.mapstruct.ReportingPolicy;

@Mapper(componentModel = MappingConstants.ComponentModel.JAKARTA_CDI, unmappedTargetPolicy = ReportingPolicy.ERROR)
public interface HolidayMapper {
    @Mapping(target = "date", dateFormat = "yyyy-MM-dd")
    Holiday fromDTO(HolidayDTO holidayDTO);
}
