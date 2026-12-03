package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.GenderRule;
import org.demarzo.f2livescoring.model.ScoringSystem;

public final class DivisionDtos {

    private DivisionDtos() {
    }

    public record DivisionRequest(
            @NotBlank @Size(max = 150) String name,
            String description,
            @Min(1) Integer teamSize,
            GenderRule genderRule,
            @Min(0) Integer minAge,
            @Min(0) Integer maxAge,
            @Min(1) Integer maxParticipants,
            ScoringSystem scoringSystemOverride,
            Integer displayOrder,
            Boolean active
    ) {
    }

    public record DivisionResponse(
            Long id,
            String name,
            String description,
            int teamSize,
            GenderRule genderRule,
            Integer minAge,
            Integer maxAge,
            Integer maxParticipants,
            long registeredCount,
            ScoringSystem scoringSystemOverride,
            int displayOrder,
            boolean active
    ) {
    }
}
