package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.MovementCategory;
import org.demarzo.f2livescoring.model.Unit;

public final class MovementDtos {

    private MovementDtos() {
    }

    public record MovementRequest(
            @NotBlank @Size(max = 150) String name,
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
