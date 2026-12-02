package org.demarzo.f2livescoring.dto;

import org.demarzo.f2livescoring.model.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class LeaderboardDtos {

    private LeaderboardDtos() {
    }

    public record ScoredBlockColumn(
            Long workoutId,
            int eventNumber,
            String workoutName,
            Long workoutBlockId,
            String scoreLabel,
            ScoreType scoreType,
            BigDecimal pointsMultiplier,
            boolean isFinal
    ) {
    }

    public record BlockPlacement(
            Long workoutBlockId,
            String scoreLabel,
            Long scoreId,
            Integer rank,
            BigDecimal points,
            ScoreOutcome outcome,
            ScoreStatus status,
            String formattedScore,
            BigDecimal tiebreakSeconds
    ) {
    }

    public record LeaderboardRow(
            int overallRank,
            boolean tied,
            Long participantId,
            String displayName,
            Integer bibNumber,
            String boxClub,
            String country,
            ParticipantStatus status,
            boolean cut,
            Integer cutAfterEventNumber,
            BigDecimal totalPoints,
            List<BlockPlacement> placements
    ) {
    }

    public record DivisionLeaderboardResponse(
            Long divisionId,
            String divisionName,
            int teamSize,
            ScoringSystem scoringSystem,
            TiebreakStrategy tiebreakStrategy,
            boolean frozen,
            Integer frozenAfterEventNumber,
            Instant generatedAt,
            List<ScoredBlockColumn> columns,
            List<LeaderboardRow> standings
    ) {
    }

    public record DivisionLeaderSummary(
            Long divisionId,
            String divisionName,
            Long leaderParticipantId,
            String leaderDisplayName,
            Integer leaderBibNumber,
            String leaderBoxClub,
            String leaderCountry,
            BigDecimal leaderPoints,
            int totalParticipants
    ) {
    }
}
