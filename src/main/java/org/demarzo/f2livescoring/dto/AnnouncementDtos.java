package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.AnnouncementPriority;

import java.time.Instant;

public final class AnnouncementDtos {

    private AnnouncementDtos() {
    }

    public record AnnouncementRequest(
            @NotBlank @Size(max = 200) String title,
            @NotBlank String message,
            AnnouncementPriority priority,
            Long targetDivisionId,
            Boolean pinned
    ) {
    }

    public record AnnouncementResponse(
            Long id,
            String title,
            String message,
            AnnouncementPriority priority,
            Long targetDivisionId,
            String targetDivisionName,
            boolean pinned,
            String createdBy,
            Instant createdAt
    ) {
    }
}
