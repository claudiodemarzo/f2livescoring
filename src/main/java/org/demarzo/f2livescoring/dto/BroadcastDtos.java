package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.BroadcastScene;
import org.demarzo.f2livescoring.model.SlideType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class BroadcastDtos {

    private BroadcastDtos() {
    }

    public record SlideRequest(
            @NotBlank @Size(max = 200) String title,
            @NotNull SlideType slideType,
            @Size(max = 255) String subtitle,
            String bodyText,
            @Size(max = 500) String imageUrl,
            @Size(max = 32) String backgroundColor,
            @Size(max = 32) String textColor,
            @Min(1) Integer durationSeconds,
            Integer displayOrder,
            Boolean active
    ) {
    }

    public record SlideResponse(
            Long id,
            String title,
            SlideType slideType,
            String subtitle,
            String bodyText,
            String imageUrl,
            String backgroundColor,
            String textColor,
            int durationSeconds,
            int displayOrder,
            boolean active
    ) {
    }

    public record UpdateBroadcastStateRequest(
            @NotNull BroadcastScene activeScene,
            Long activeHeatId,
            Long activeDivisionId,
            Long activeSlideId,
            @Size(max = 500) String tickerText
    ) {
    }

    public record BroadcastStateResponse(
            BroadcastScene activeScene,
            Long activeHeatId,
            Long activeDivisionId,
            Long activeSlideId,
            String tickerText,
            Instant updatedAt
    ) {
    }

    public record BrandingInfo(
            String eventName,
            String location,
            String brandPrimaryColor,
            String brandSecondaryColor,
            String logoUrl
    ) {
    }

    public record BroadcastOverlayPayload(
            BroadcastStateResponse state,
            BrandingInfo branding,
            HeatDtos.HeatResponse activeHeat,
            List<HeatDtos.HeatResponse> upcomingHeats,
            List<HeatDtos.HeatResponse> finishedHeats,
            LeaderboardDtos.DivisionLeaderboardResponse top10Leaderboard,
            List<LeaderboardDtos.DivisionLeaderSummary> divisionLeaders,
            SlideResponse activeSlide,
            List<SlideResponse> activeSlides
    ) {
    }

    public record SpeakerAthleteDetail(
            Long athleteId,
            String fullName,
            String boxClub,
            String country,
            String bio,
            Map<String, String> highlights,
            String instagramHandle,
            boolean captain
    ) {
    }

    public record SpeakerLaneCard(
            int laneNumber,
            Long participantId,
            String displayName,
            Integer bibNumber,
            String boxClub,
            String country,
            Integer currentOverallRank,
            BigDecimal currentTotalPoints,
            boolean divisionLeader,
            String judgeName,
            List<LeaderboardDtos.BlockPlacement> priorPlacements,
            List<SpeakerAthleteDetail> athletes
    ) {
    }

    public record SpeakerHeatBriefing(
            Long heatId,
            int heatNumber,
            String heatName,
            String arenaName,
            Long workoutId,
            int eventNumber,
            String workoutName,
            String workoutDescription,
            Long divisionId,
            String divisionName,
            HeatDtos.HeatTimerState timer,
            List<SpeakerLaneCard> lanes
    ) {
    }
}
