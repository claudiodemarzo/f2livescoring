package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.NotBlank;
import org.demarzo.f2livescoring.model.MovementCategory;
import org.demarzo.f2livescoring.model.Unit;

public final class MovementDtos {

    private MovementDtos() {
    }

    public record MovementRequest(
            @NotBlank String name,
            MovementCategory category,
            String standardDescription,
            Unit defaultUnit
    ) {
    }

    public record MovementResponse(
            Long id,
            String name,
            MovementCategory category,
            String standardDescription,
            Unit defaultUnit
    ) {
    }
}
