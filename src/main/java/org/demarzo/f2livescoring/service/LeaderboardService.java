package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.*;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.DivisionRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.demarzo.f2livescoring.repository.ScoreRepository;
import org.demarzo.f2livescoring.repository.WorkoutRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;

@Service
@RequiredArgsConstructor
public class LeaderboardService {

    private static final Set<ParticipantStatus> LEADERBOARD_PARTICIPANT_STATUSES = EnumSet.of(
            ParticipantStatus.APPROVED,
            ParticipantStatus.WITHDRAWN,
            ParticipantStatus.DISQUALIFIED
    );

    private static final Set<ScoreStatus> PUBLIC_SCORE_STATUSES = EnumSet.of(
            ScoreStatus.VALIDATED,
            ScoreStatus.LOCKED,
            ScoreStatus.UNDER_APPEAL
    );

    private static final Set<ScoreStatus> STAFF_SCORE_STATUSES = EnumSet.of(
            ScoreStatus.SUBMITTED,
            ScoreStatus.ATHLETE_CONFIRMED,
            ScoreStatus.VALIDATED,
            ScoreStatus.LOCKED,
            ScoreStatus.UNDER_APPEAL
    );

    private final EventConfigService eventConfigService;
    private final DivisionRepository divisionRepository;
    private final ParticipantRepository participantRepository;
    private final WorkoutRepository workoutRepository;
    private final ScoreRepository scoreRepository;
    private final JsonHelper jsonHelper;

    @Transactional(readOnly = true)
    public DivisionLeaderboardResponse getDivisionLeaderboard(Long divisionId, boolean includeUnpublished) {
        Division division = divisionRepository.findById(divisionId)
                .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + divisionId));
        EventConfig config = eventConfigService.getOrCreateEntity();
        Instant now = Instant.now();

        ScoringSystem scoringSystem = division.getScoringSystemOverride() != null
                ? division.getScoringSystemOverride()
                : config.getScoringSystem();
        TiebreakStrategy tiebreakStrategy = config.getTiebreakStrategy();
        List<Integer> highPointTable = jsonHelper.toIntegerList(config.getHighPointTableJson());
        int highPointMax = config.getHighPointMax() != null ? config.getHighPointMax() : 100;
        int highPointStep = config.getHighPointStep() != null ? config.getHighPointStep() : 5;

        List<Participant> participants = participantRepository
                .findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(divisionId)
                .stream()
                .filter(p -> LEADERBOARD_PARTICIPANT_STATUSES.contains(p.getStatus()))
                .toList();

        List<Workout> workouts = workoutRepository.findAllByDivisionIdOrderByEventNumberAsc(divisionId)
                .stream()
                .filter(w -> isWorkoutVisible(w, config, includeUnpublished, now))
                .toList();

        List<ScoredBlockRef> scoredBlocks = new ArrayList<>();
        for (Workout w : workouts) {
            for (WorkoutBlock b : w.getBlocks()) {
                if (b.isScored()) {
                    String label = (b.getScoreLabel() != null && !b.getScoreLabel().isBlank())
                            ? b.getScoreLabel()
                            : "E" + w.getEventNumber();
                    scoredBlocks.add(new ScoredBlockRef(w, b, label));
                }
            }
        }

        Set<ScoreStatus> allowedScoreStatuses = includeUnpublished ? STAFF_SCORE_STATUSES : PUBLIC_SCORE_STATUSES;
        Map<Long, Map<Long, Score>> scoresByBlockAndParticipant = new HashMap<>();
        for (Score s : scoreRepository.findAllByWorkoutDivisionId(divisionId)) {
            if (!allowedScoreStatuses.contains(s.getStatus())) {
                continue;
            }
            scoresByBlockAndParticipant
                    .computeIfAbsent(s.getWorkoutBlock().getId(), k -> new HashMap<>())
                    .put(s.getParticipant().getId(), s);
        }

        // Per-participant accumulation
        Map<Long, ParticipantAccumulator> accByParticipant = new LinkedHashMap<>();
        for (Participant p : participants) {
            accByParticipant.put(p.getId(), new ParticipantAccumulator(p));
        }

        // Evaluate each scored block
        for (ScoredBlockRef ref : scoredBlocks) {
            Workout workout = ref.workout();
            WorkoutBlock block = ref.block();
            Map<Long, Score> blockScores = scoresByBlockAndParticipant.getOrDefault(block.getId(), Collections.emptyMap());

            List<Participant> eligible = participants.stream()
                    .filter(p -> p.getCutAfterEventNumber() == null || p.getCutAfterEventNumber() >= workout.getEventNumber())
                    .toList();

            // Check if any eligible participant has a score in this block
            List<Score> presentScores = new ArrayList<>();
            for (Participant p : eligible) {
                Score s = blockScores.get(p.getId());
                if (s != null) {
                    presentScores.add(s);
                }
            }

            if (presentScores.isEmpty()) {
                // Future / unscored block: record empty placeholder without affecting points
                for (Participant p : participants) {
                    accByParticipant.get(p.getId()).placements.add(new BlockPlacement(
                            block.getId(), ref.label(), null, null, null, null, null, "-", null
                    ));
                }
                continue;
            }

            presentScores.sort((a, b) -> compareScores(a, b, block));

            Map<Long, Integer> rankByParticipant = new HashMap<>();
            int validRankCount = 0;
            for (int i = 0; i < presentScores.size(); i++) {
                Score curr = presentScores.get(i);
                int rank;
                if (i > 0 && compareScores(presentScores.get(i - 1), curr, block) == 0) {
                    rank = rankByParticipant.get(presentScores.get(i - 1).getParticipant().getId());
                } else {
                    rank = i + 1;
                }
                rankByParticipant.put(curr.getParticipant().getId(), rank);
                if (!isBottomOutcome(curr.getOutcome())) {
                    validRankCount++;
                }
            }

            int missingRank = validRankCount + 1;
            BigDecimal multiplier = block.getPointsMultiplier() != null ? block.getPointsMultiplier() : BigDecimal.ONE;

            for (Participant p : participants) {
                ParticipantAccumulator acc = accByParticipant.get(p.getId());
                boolean cutBefore = p.getCutAfterEventNumber() != null && p.getCutAfterEventNumber() < workout.getEventNumber();
                if (cutBefore) {
                    acc.placements.add(new BlockPlacement(
                            block.getId(), ref.label(), null, null, null, null, null, "CUT", null
                    ));
                    continue;
                }

                Score s = blockScores.get(p.getId());
                if (s == null) {
                    BigDecimal pts = computePoints(missingRank, true, scoringSystem, highPointTable, highPointMax, highPointStep, multiplier);
                    acc.totalPoints = acc.totalPoints.add(pts);
                    acc.rankHistory.add(missingRank);
                    acc.placements.add(new BlockPlacement(
                            block.getId(), ref.label(), null, missingRank, pts, null, null, "-", null
                    ));
                } else {
                    boolean bottom = isBottomOutcome(s.getOutcome()) || p.getStatus() == ParticipantStatus.DISQUALIFIED;
                    int rank = bottom ? Math.max(rankByParticipant.get(p.getId()), missingRank) : rankByParticipant.get(p.getId());
                    BigDecimal pts = computePoints(rank, bottom, scoringSystem, highPointTable, highPointMax, highPointStep, multiplier);
                    acc.totalPoints = acc.totalPoints.add(pts);
                    acc.rankHistory.add(rank);
                    acc.placements.add(new BlockPlacement(
                            block.getId(),
                            ref.label(),
                            s.getId(),
                            rank,
                            pts,
                            s.getOutcome(),
                            s.getStatus(),
                            ScoreFormatter.format(s, block),
                            s.getTiebreakSeconds()
                    ));
                }
            }
        }

        // Overall ranking comparator
        int maxPossibleRank = Math.max(1, participants.size());
        Comparator<ParticipantAccumulator> rankingComparator = (a, b) ->
                compareOverall(a, b, scoringSystem, tiebreakStrategy, maxPossibleRank);

        List<ParticipantAccumulator> sorted = new ArrayList<>(accByParticipant.values());
        sorted.sort(rankingComparator.thenComparing(a -> a.participant.getDisplayName(), String.CASE_INSENSITIVE_ORDER));

        // Assign overall ranks with tie detection
        List<LeaderboardRow> rows = new ArrayList<>(sorted.size());
        int[] assignedRanks = new int[sorted.size()];
        boolean[] tiedFlags = new boolean[sorted.size()];

        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0 && rankingComparator.compare(sorted.get(i - 1), sorted.get(i)) == 0) {
                assignedRanks[i] = assignedRanks[i - 1];
                tiedFlags[i] = true;
                tiedFlags[i - 1] = true;
            } else {
                assignedRanks[i] = i + 1;
            }
        }

        for (int i = 0; i < sorted.size(); i++) {
            ParticipantAccumulator acc = sorted.get(i);
            Participant p = acc.participant;
            rows.add(new LeaderboardRow(
                    assignedRanks[i],
                    tiedFlags[i],
                    p.getId(),
                    p.getDisplayName(),
                    p.getBibNumber(),
                    p.getBoxClub(),
                    p.getCountry(),
                    p.getStatus(),
                    p.getCutAfterEventNumber() != null,
                    p.getCutAfterEventNumber(),
                    acc.totalPoints.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros(),
                    acc.placements
            ));
        }

        List<ScoredBlockColumn> columns = scoredBlocks.stream()
                .map(ref -> new ScoredBlockColumn(
                        ref.workout().getId(),
                        ref.workout().getEventNumber(),
                        ref.workout().getName(),
                        ref.block().getId(),
                        ref.label(),
                        ref.block().getScoreType(),
                        ref.block().getPointsMultiplier(),
                        ref.workout().isFinal()
                ))
                .toList();

        return new DivisionLeaderboardResponse(
                division.getId(),
                division.getName(),
                division.getTeamSize(),
                scoringSystem,
                tiebreakStrategy,
                config.isLeaderboardFrozen() && !includeUnpublished,
                config.isLeaderboardFrozen() && !includeUnpublished ? config.getFrozenAfterEventNumber() : null,
                now,
                columns,
                rows
        );
    }

    @Transactional(readOnly = true)
    public List<DivisionLeaderSummary> getDivisionLeaders(boolean includeUnpublished) {
        List<Division> divisions = divisionRepository.findAllByActiveTrueOrderByDisplayOrderAscNameAsc();
        List<DivisionLeaderSummary> summaries = new ArrayList<>();
        for (Division d : divisions) {
            DivisionLeaderboardResponse lb = getDivisionLeaderboard(d.getId(), includeUnpublished);
            LeaderboardRow leader = lb.standings().isEmpty() ? null : lb.standings().get(0);
            summaries.add(new DivisionLeaderSummary(
                    d.getId(),
                    d.getName(),
                    leader != null ? leader.participantId() : null,
                    leader != null ? leader.displayName() : null,
                    leader != null ? leader.bibNumber() : null,
                    leader != null ? leader.boxClub() : null,
                    leader != null ? leader.country() : null,
                    leader != null ? leader.totalPoints() : null,
                    lb.standings().size()
            ));
        }
        return summaries;
    }

    @Transactional(readOnly = true)
    public Integer findParticipantRank(Long divisionId, Long participantId, boolean includeUnpublished) {
        DivisionLeaderboardResponse lb = getDivisionLeaderboard(divisionId, includeUnpublished);
        return lb.standings().stream()
                .filter(row -> row.participantId().equals(participantId))
                .map(LeaderboardRow::overallRank)
                .findFirst()
                .orElse(null);
    }

    private boolean isWorkoutVisible(Workout w, EventConfig config, boolean includeUnpublished, Instant now) {
        if (includeUnpublished) {
            return w.getStatus() != WorkoutStatus.ARCHIVED;
        }
        if (w.getStatus() != WorkoutStatus.PUBLISHED) {
            return false;
        }
        if (!w.isScoresRevealed()) {
            return false;
        }
        if (w.getReleaseAt() != null && w.getReleaseAt().isAfter(now)) {
            return false;
        }
        if (config.isLeaderboardFrozen()) {
            Integer frozenAfter = config.getFrozenAfterEventNumber();
            if (frozenAfter == null) {
                return false;
            }
            return w.getEventNumber() <= frozenAfter;
        }
        return true;
    }

    /**
     * Compares two scores within a single scored block.
     * Negative means 'a' ranks better than 'b'; 0 means tied; positive means 'b' ranks better.
     */
    public int compareScores(Score a, Score b, WorkoutBlock block) {
        ScoreType scoreType = block.getScoreType() != null ? block.getScoreType() : ScoreType.REPS;

        int tierA = outcomeTier(a.getOutcome(), scoreType);
        int tierB = outcomeTier(b.getOutcome(), scoreType);
        if (tierA != tierB) {
            return Integer.compare(tierA, tierB);
        }
        if (tierA >= 3) {
            return 0; // DNS/WD/DQ tied at bottom
        }

        if (scoreType == ScoreType.TIME) {
            if (a.getOutcome() == ScoreOutcome.COMPLETED) {
                BigDecimal tA = a.getEffectiveTimeSeconds() != null ? a.getEffectiveTimeSeconds() : BigDecimal.valueOf(Long.MAX_VALUE);
                BigDecimal tB = b.getEffectiveTimeSeconds() != null ? b.getEffectiveTimeSeconds() : BigDecimal.valueOf(Long.MAX_VALUE);
                return tA.compareTo(tB); // lower time is better
            } else {
                // CAPPED or DNF: more effective reps is better, then lower tiebreak time
                int rA = a.getEffectiveReps() != null ? a.getEffectiveReps() : 0;
                int rB = b.getEffectiveReps() != null ? b.getEffectiveReps() : 0;
                int repCmp = Integer.compare(rB, rA);
                if (repCmp != 0) {
                    return repCmp;
                }
                return compareTiebreak(a.getTiebreakSeconds(), b.getTiebreakSeconds());
            }
        }

        // Higher-is-better types: REPS, WEIGHT, DISTANCE, CALORIES, WATTS, POINTS
        BigDecimal vA = extractHigherIsBetterValue(a, scoreType);
        BigDecimal vB = extractHigherIsBetterValue(b, scoreType);
        int valCmp = vB.compareTo(vA); // higher is better
        if (valCmp != 0) {
            return valCmp;
        }
        return compareTiebreak(a.getTiebreakSeconds(), b.getTiebreakSeconds());
    }

    private int outcomeTier(ScoreOutcome outcome, ScoreType scoreType) {
        if (outcome == null || outcome == ScoreOutcome.COMPLETED) {
            return 0;
        }
        return switch (outcome) {
            case CAPPED -> scoreType == ScoreType.TIME ? 1 : 0;
            case DNF -> 2;
            case DNS, WD, DQ -> 3;
            default -> 0;
        };
    }

    private BigDecimal extractHigherIsBetterValue(Score s, ScoreType scoreType) {
        if (scoreType == ScoreType.REPS) {
            Integer reps = s.getEffectiveReps();
            return reps != null ? BigDecimal.valueOf(reps) : BigDecimal.ZERO;
        }
        if (s.getNumericValue() != null) {
            return s.getNumericValue();
        }
        Integer reps = s.getEffectiveReps();
        return reps != null ? BigDecimal.valueOf(reps) : BigDecimal.ZERO;
    }

    private int compareTiebreak(BigDecimal tbA, BigDecimal tbB) {
        if (tbA == null && tbB == null) {
            return 0;
        }
        if (tbA == null) {
            return 1; // having a faster recorded tiebreak beats missing tiebreak
        }
        if (tbB == null) {
            return -1;
        }
        return tbA.compareTo(tbB); // lower tiebreak time is better
    }

    private boolean isBottomOutcome(ScoreOutcome outcome) {
        return outcome == ScoreOutcome.DNS || outcome == ScoreOutcome.WD || outcome == ScoreOutcome.DQ;
    }

    private BigDecimal computePoints(
            int rank,
            boolean bottomOutcome,
            ScoringSystem scoringSystem,
            List<Integer> highPointTable,
            int highPointMax,
            int highPointStep,
            BigDecimal multiplier
    ) {
        BigDecimal base;
        if (scoringSystem == ScoringSystem.LOW_POINT) {
            base = BigDecimal.valueOf(rank);
        } else {
            if (bottomOutcome) {
                base = BigDecimal.ZERO;
            } else if (!highPointTable.isEmpty()) {
                if (rank <= highPointTable.size()) {
                    base = BigDecimal.valueOf(highPointTable.get(rank - 1));
                } else {
                    int last = highPointTable.get(highPointTable.size() - 1);
                    int val = Math.max(0, last - (rank - highPointTable.size()) * highPointStep);
                    base = BigDecimal.valueOf(val);
                }
            } else {
                int val = Math.max(0, highPointMax - (rank - 1) * highPointStep);
                base = BigDecimal.valueOf(val);
            }
        }
        return base.multiply(multiplier);
    }

    private int compareOverall(
            ParticipantAccumulator a,
            ParticipantAccumulator b,
            ScoringSystem scoringSystem,
            TiebreakStrategy tiebreakStrategy,
            int maxPossibleRank
    ) {
        // 1. Active > Withdrawn > Disqualified
        int statusCmp = Integer.compare(statusPriority(a.participant.getStatus()), statusPriority(b.participant.getStatus()));
        if (statusCmp != 0) {
            return statusCmp;
        }

        // 2. Non-cut participants always rank above cut participants; later cut beats earlier cut
        Integer cutA = a.participant.getCutAfterEventNumber();
        Integer cutB = b.participant.getCutAfterEventNumber();
        if (cutA == null && cutB != null) {
            return -1;
        }
        if (cutA != null && cutB == null) {
            return 1;
        }
        if (cutA != null && !cutA.equals(cutB)) {
            return Integer.compare(cutB, cutA);
        }

        // 3. Total points
        int pointsCmp = scoringSystem == ScoringSystem.LOW_POINT
                ? a.totalPoints.compareTo(b.totalPoints)
                : b.totalPoints.compareTo(a.totalPoints);
        if (pointsCmp != 0) {
            return pointsCmp;
        }

        // 4. Overall tiebreak rules
        return switch (tiebreakStrategy) {
            case COUNTBACK_ONLY -> compareCountback(a, b, maxPossibleRank);
            case LAST_WORKOUT_ONLY -> {
                int lastCmp = compareLastWorkoutRank(a, b);
                yield lastCmp != 0 ? lastCmp : compareCountback(a, b, maxPossibleRank);
            }
            case COUNTBACK_THEN_LAST_WORKOUT -> {
                int cbCmp = compareCountback(a, b, maxPossibleRank);
                yield cbCmp != 0 ? cbCmp : compareLastWorkoutRank(a, b);
            }
        };
    }

    private int statusPriority(ParticipantStatus status) {
        return switch (status) {
            case APPROVED, PENDING -> 0;
            case WITHDRAWN -> 1;
            case DISQUALIFIED -> 2;
            default -> 3;
        };
    }

    private int compareCountback(ParticipantAccumulator a, ParticipantAccumulator b, int maxRank) {
        for (int rank = 1; rank <= maxRank; rank++) {
            final int target = rank;
            long countA = a.rankHistory.stream().filter(r -> r == target).count();
            long countB = b.rankHistory.stream().filter(r -> r == target).count();
            if (countA != countB) {
                return Long.compare(countB, countA); // more higher placements wins
            }
        }
        return 0;
    }

    private int compareLastWorkoutRank(ParticipantAccumulator a, ParticipantAccumulator b) {
        if (a.rankHistory.isEmpty() && b.rankHistory.isEmpty()) {
            return 0;
        }
        int lastA = a.rankHistory.isEmpty() ? Integer.MAX_VALUE : a.rankHistory.get(a.rankHistory.size() - 1);
        int lastB = b.rankHistory.isEmpty() ? Integer.MAX_VALUE : b.rankHistory.get(b.rankHistory.size() - 1);
        return Integer.compare(lastA, lastB); // lower rank is better
    }

    private record ScoredBlockRef(Workout workout, WorkoutBlock block, String label) {
    }

    private static class ParticipantAccumulator {
        final Participant participant;
        BigDecimal totalPoints = BigDecimal.ZERO;
        final List<Integer> rankHistory = new ArrayList<>();
        final List<BlockPlacement> placements = new ArrayList<>();

        ParticipantAccumulator(Participant participant) {
            this.participant = participant;
        }
    }
}
