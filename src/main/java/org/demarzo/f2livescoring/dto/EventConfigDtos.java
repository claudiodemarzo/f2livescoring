package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.CustomFieldType;
import org.demarzo.f2livescoring.model.ScoringSystem;
import org.demarzo.f2livescoring.model.TiebreakStrategy;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

public final class EventConfigDtos {

    private EventConfigDtos() {
    }

    public record UpdateEventConfigRequest(
            @NotBlank @Size(max = 200) String name,
            String description,
            @Size(max = 255) String location,
            LocalDateTime startDate,
            LocalDateTime endDate,
            Boolean registrationOpen,
            LocalDateTime registrationStartDate,
            LocalDateTime registrationEndDate,
            String waiverText,
            @Size(max = 500) String rulebookUrl,
            String rulebookText,
            ScoringSystem scoringSystem,
            List<@NotNull @Min(0) Integer> highPointTable,
            @Min(1) Integer highPointMax,
            @Min(1) Integer highPointStep,
            TiebreakStrategy tiebreakStrategy,
            Boolean autoValidateScores,
            Boolean requireAthleteConfirmation,
            @Size(max = 32) String brandPrimaryColor,
            @Size(max = 32) String brandSecondaryColor,
            @Size(max = 500) String logoUrl
    ) {
    }

    public record LeaderboardFreezeRequest(
            @NotNull Boolean frozen,
            Integer frozenAfterEventNumber
    ) {
    }

    public record EventConfigResponse(
            Long id,
            String name,
            String description,
            String location,
            LocalDateTime startDate,
            LocalDateTime endDate,
            boolean registrationOpen,
            LocalDateTime registrationStartDate,
            LocalDateTime registrationEndDate,
            String waiverText,
            String rulebookUrl,
            String rulebookText,
            ScoringSystem scoringSystem,
            List<Integer> highPointTable,
            Integer highPointMax,
            Integer highPointStep,
            TiebreakStrategy tiebreakStrategy,
            boolean autoValidateScores,
            boolean requireAthleteConfirmation,
            boolean leaderboardFrozen,
            Integer frozenAfterEventNumber,
            String brandPrimaryColor,
            String brandSecondaryColor,
            String logoUrl,
            Instant updatedAt
    ) {
    }

    public record CustomFieldRequest(
            @NotBlank @Size(max = 100) String fieldKey,
            @NotBlank @Size(max = 200) String label,
            @NotNull CustomFieldType fieldType,
            Boolean required,
            List<String> options,
            Integer displayOrder,
            Boolean active
    ) {
    }

    public record CustomFieldResponse(
            Long id,
            String fieldKey,
            String label,
            CustomFieldType fieldType,
            boolean required,
            List<String> options,
            int displayOrder,
            boolean active
    ) {
    }
}
