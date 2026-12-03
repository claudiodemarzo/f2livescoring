package org.demarzo.f2livescoring.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.HeatStatus;
import org.demarzo.f2livescoring.model.ParticipantStatus;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public final class ParticipantDtos {

    private ParticipantDtos() {
    }

    public record MemberInput(
            Long athleteId,
            @Valid AthleteDtos.AthleteRequest newAthlete,
            Boolean captain
    ) {
    }

    public record RegisterParticipantRequest(
            @NotNull Long divisionId,
            @Size(max = 200) String displayName,
            @Min(1) Integer bibNumber,
            @Size(max = 150) String boxClub,
            @Size(max = 80) String country,
            Boolean waiverAccepted,
            Map<String, Object> customFields,
            List<@Valid MemberInput> members
    ) {
    }

    public record UpdateParticipantRequest(
            Long divisionId,
            @Size(max = 200) String displayName,
            @Min(1) Integer bibNumber,
            @Size(max = 150) String boxClub,
            @Size(max = 80) String country,
            ParticipantStatus status,
            Boolean waiverAccepted,
            Map<String, Object> customFields,
            Integer cutAfterEventNumber
    ) {
    }

    public record CheckInRequest(
            @Size(max = 64) String checkInCode,
            Long participantId
    ) {
    }

    public record ParticipantMemberResponse(
            Long athleteId,
            String fullName,
            String boxClub,
            String country,
            boolean captain,
            int memberOrder
    ) {
    }

    public record ParticipantResponse(
            Long id,
            Long divisionId,
            String divisionName,
            String displayName,
            Integer bibNumber,
            String boxClub,
            String country,
            ParticipantStatus status,
            boolean waiverAccepted,
            Instant waiverAcceptedAt,
            Map<String, Object> customFields,
            String checkInCode,
            boolean checkedIn,
            Instant checkedInAt,
            String confirmationPin,
            Integer cutAfterEventNumber,
            Instant registeredAt,
            List<ParticipantMemberResponse> members
    ) {
    }

    public record ScheduledHeatItem(
            Long heatId,
            int heatNumber,
            String heatName,
            Long workoutId,
            int eventNumber,
            String workoutName,
            Long arenaId,
            String arenaName,
            int laneNumber,
            String judgeName,
            LocalDateTime scheduledStartTime,
            int durationMinutes,
            HeatStatus heatStatus
    ) {
    }

    public record ParticipantScheduleResponse(
            Long participantId,
            String displayName,
            Long divisionId,
            String divisionName,
            Integer bibNumber,
            boolean checkedIn,
            String checkInCode,
            Integer currentRank,
            List<ScheduledHeatItem> heats
    ) {
    }
}
