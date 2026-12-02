package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

public final class ArenaDtos {

    private ArenaDtos() {
    }

    public record ArenaRequest(
            @NotBlank String name,
            @Min(1) Integer laneCount,
            String description,
            Boolean active
    ) {
    }

    public record ArenaResponse(
            Long id,
            String name,
            int laneCount,
            String description,
            boolean active
    ) {
    }
}
