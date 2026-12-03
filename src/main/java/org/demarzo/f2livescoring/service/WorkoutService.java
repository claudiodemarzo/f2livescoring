package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderboardResponse;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.LeaderboardRow;
import org.demarzo.f2livescoring.dto.WorkoutDtos.*;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.DivisionRepository;
import org.demarzo.f2livescoring.repository.HeatRepository;
import org.demarzo.f2livescoring.repository.MovementRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.demarzo.f2livescoring.repository.ScoreRepository;
import org.demarzo.f2livescoring.repository.WorkoutRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class WorkoutService {

    private final WorkoutRepository workoutRepository;
    private final DivisionRepository divisionRepository;
    private final MovementRepository movementRepository;
    private final ParticipantRepository participantRepository;
    private final ScoreRepository scoreRepository;
    private final HeatRepository heatRepository;
    private final LeaderboardService leaderboardService;

    @Transactional(readOnly = true)
    public List<WorkoutResponse> findAll(Long divisionId, boolean includeDrafts) {
        boolean allowDrafts = includeDrafts && AuthContext.current().atLeast(Role.JUDGE);
        List<Workout> workouts = divisionId != null
                ? workoutRepository.findAllByDivisionIdOrderByEventNumberAsc(divisionId)
                : workoutRepository.findAllByOrderByDivisionIdAscEventNumberAsc();
        Instant now = Instant.now();
        return workouts.stream()
                .filter(w -> allowDrafts || (w.getStatus() == WorkoutStatus.PUBLISHED
                        && (w.getReleaseAt() == null || !w.getReleaseAt().isAfter(now))))
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public WorkoutResponse findById(Long id) {
        Workout workout = getEntity(id);
        boolean isStaff = AuthContext.current().atLeast(Role.JUDGE);
        if (!isStaff && (workout.getStatus() != WorkoutStatus.PUBLISHED
                || (workout.getReleaseAt() != null && workout.getReleaseAt().isAfter(Instant.now())))) {
            throw new ResourceNotFoundException("Workout not found: " + id);
        }
        return toResponse(workout);
    }

    @Transactional
    public WorkoutResponse create(WorkoutRequest req) {
        Division division = divisionRepository.findById(req.divisionId())
                .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + req.divisionId()));
        if (workoutRepository.existsByDivisionIdAndEventNumber(division.getId(), req.eventNumber())) {
            throw new ConflictException("Workout with eventNumber " + req.eventNumber()
                    + " already exists in division " + division.getId());
        }
        Workout workout = new Workout();
        workout.setDivision(division);
        applyWorkoutFields(workout, req);
        replaceBlocks(workout, req.blocks());
        return toResponse(workoutRepository.save(workout));
    }

    @Transactional
    public WorkoutResponse update(Long id, WorkoutRequest req) {
        Workout workout = getEntity(id);
        Division division = divisionRepository.findById(req.divisionId())
                .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + req.divisionId()));
        if (!workout.getDivision().getId().equals(division.getId())) {
            if (scoreRepository.existsByWorkoutId(workout.getId())) {
                throw new ConflictException("Cannot change division of a workout that already has recorded scores");
            }
            if (!heatRepository.findAllByWorkoutIdOrderByHeatNumberAsc(workout.getId()).isEmpty()) {
                throw new ConflictException("Cannot change division of a workout that already has scheduled heats");
            }
        }
        if (workoutRepository.existsByDivisionIdAndEventNumberAndIdNot(division.getId(), req.eventNumber(), workout.getId())) {
            throw new ConflictException("Workout with eventNumber " + req.eventNumber()
                    + " already exists in division " + division.getId());
        }
        if (!Objects.equals(workout.getEventNumber(), req.eventNumber())
                && participantRepository.existsByDivisionIdAndCutAfterEventNumberIsNotNull(workout.getDivision().getId())) {
            throw new ConflictException("Cannot change workout eventNumber after competition cuts have been applied in this division");
        }
        workout.setDivision(division);
        applyWorkoutFields(workout, req);
        if (req.blocks() != null) {
            replaceBlocks(workout, req.blocks());
        }
        return toResponse(workoutRepository.save(workout));
    }

    @Transactional
    public WorkoutResponse updateStatus(Long id, WorkoutStatusRequest req) {
        Workout workout = getEntity(id);
        if (req.status() != null) {
            workout.setStatus(req.status());
        }
        if (req.scoresRevealed() != null) {
            workout.setScoresRevealed(req.scoresRevealed());
        }
        if (req.releaseAt() != null) {
            workout.setReleaseAt(req.releaseAt());
        }
        return toResponse(workoutRepository.save(workout));
    }

    @Transactional
    public WorkoutResponse cloneToDivision(Long sourceWorkoutId, CloneWorkoutRequest req) {
        Workout source = getEntity(sourceWorkoutId);
        Division targetDivision = divisionRepository.findById(req.targetDivisionId())
                .orElseThrow(() -> new ResourceNotFoundException("Target division not found: " + req.targetDivisionId()));

        int targetEventNumber = req.newEventNumber() != null ? req.newEventNumber() : source.getEventNumber();
        if (workoutRepository.existsByDivisionIdAndEventNumber(targetDivision.getId(), targetEventNumber)) {
            throw new ConflictException("Workout with eventNumber " + targetEventNumber
                    + " already exists in division " + targetDivision.getId());
        }

        Workout copy = new Workout();
        copy.setDivision(targetDivision);
        copy.setName(req.newName() != null && !req.newName().isBlank() ? req.newName().trim() : source.getName());
        copy.setEventNumber(targetEventNumber);
        copy.setDescription(source.getDescription());
        copy.setMovementStandards(source.getMovementStandards());
        copy.setFlowNotes(source.getFlowNotes());
        copy.setStatus(WorkoutStatus.DRAFT);
        copy.setReleaseAt(source.getReleaseAt());
        copy.setScoresRevealed(source.isScoresRevealed());
        copy.setFinal(source.isFinal());
        copy.setCutTopN(source.getCutTopN());
        copy.setDefaultDurationMinutes(source.getDefaultDurationMinutes());

        for (WorkoutBlock srcBlock : source.getBlocks()) {
            WorkoutBlock blockCopy = new WorkoutBlock();
            blockCopy.setOrderIndex(srcBlock.getOrderIndex());
            blockCopy.setName(srcBlock.getName());
            blockCopy.setWorkoutBlockType(srcBlock.getWorkoutBlockType());
            blockCopy.setRounds(srcBlock.getRounds());
            blockCopy.setTimeCapSeconds(srcBlock.getTimeCapSeconds());
            blockCopy.setIntervalSeconds(srcBlock.getIntervalSeconds());
            blockCopy.setScored(srcBlock.isScored());
            blockCopy.setScoreLabel(srcBlock.getScoreLabel());
            blockCopy.setScoreType(srcBlock.getScoreType());
            blockCopy.setTargetTotalReps(srcBlock.getTargetTotalReps());
            blockCopy.setTiebreakEnabled(srcBlock.isTiebreakEnabled());
            blockCopy.setTiebreakLabel(srcBlock.getTiebreakLabel());
            blockCopy.setPointsMultiplier(srcBlock.getPointsMultiplier());

            for (WorkoutBlockMovement srcMov : srcBlock.getMovements()) {
                WorkoutBlockMovement movCopy = new WorkoutBlockMovement();
                movCopy.setMovement(srcMov.getMovement());
                movCopy.setOrderIndex(srcMov.getOrderIndex());
                movCopy.setReps(srcMov.getReps());
                movCopy.setVolume(srcMov.getVolume());
                movCopy.setUnit(srcMov.getUnit());
                movCopy.setNotes(srcMov.getNotes());
                blockCopy.addMovement(movCopy);
            }
            copy.addBlock(blockCopy);
        }

        return toResponse(workoutRepository.save(copy));
    }

    /**
     * Applies a competition cut after this workout's eventNumber:
     * Top N active participants advance; everyone ranked below Top N is marked cutAfterEventNumber = workout.eventNumber.
     */
    @Transactional
    public ApplyCutResponse applyCut(Long workoutId, ApplyCutRequest req) {
        Workout workout = getEntity(workoutId);
        if (workout.getStatus() == WorkoutStatus.ARCHIVED) {
            throw new ConflictException("Cannot apply a competition cut on an archived workout");
        }
        Long divisionId = workout.getDivision().getId();
        int eventNumber = workout.getEventNumber();
        int topN = req.topN();

        // Reset participants previously cut at this exact eventNumber so re-applying re-evaluates them cleanly
        List<Participant> divisionParticipants = participantRepository.findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(divisionId);
        boolean anyReset = false;
        for (Participant p : divisionParticipants) {
            if (Objects.equals(p.getCutAfterEventNumber(), eventNumber)) {
                p.setCutAfterEventNumber(null);
                anyReset = true;
            }
        }
        if (anyReset) {
            participantRepository.saveAllAndFlush(divisionParticipants);
        }

        DivisionLeaderboardResponse lb = leaderboardService.getDivisionLeaderboard(divisionId, true, eventNumber);
        List<LeaderboardRow> eligibleRows = lb.standings().stream()
                .filter(row -> row.status() == ParticipantStatus.APPROVED && !row.cut())
                .toList();

        List<Long> advancingIds = new ArrayList<>();
        List<Long> eliminatedIds = new ArrayList<>();

        // Preserve ties at the cut line: advance all eligible participants with overallRank <= topN
        for (LeaderboardRow row : eligibleRows) {
            if (row.overallRank() <= topN) {
                advancingIds.add(row.participantId());
            } else {
                eliminatedIds.add(row.participantId());
            }
        }

        Set<Long> eliminatedSet = eliminatedIds.stream().collect(Collectors.toSet());
        for (Participant p : divisionParticipants) {
            if (eliminatedSet.contains(p.getId())) {
                p.setCutAfterEventNumber(eventNumber);
            }
        }
        participantRepository.saveAll(divisionParticipants);

        return new ApplyCutResponse(
                divisionId,
                eventNumber,
                advancingIds.size(),
                eliminatedIds.size(),
                advancingIds,
                eliminatedIds
        );
    }

    @Transactional
    public void delete(Long id) {
        Workout workout = getEntity(id);
        workoutRepository.delete(workout);
    }

    public Workout getEntity(Long id) {
        return workoutRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Workout not found: " + id));
    }

    private void applyWorkoutFields(Workout workout, WorkoutRequest req) {
        workout.setName(req.name().trim());
        workout.setEventNumber(req.eventNumber());
        workout.setDescription(req.description());
        workout.setMovementStandards(req.movementStandards());
        workout.setFlowNotes(req.flowNotes());
        workout.setStatus(req.status() != null ? req.status() : WorkoutStatus.DRAFT);
        workout.setReleaseAt(req.releaseAt());
        workout.setScoresRevealed(req.scoresRevealed() == null || req.scoresRevealed());
        workout.setFinal(Boolean.TRUE.equals(req.isFinal()));
        workout.setCutTopN(req.cutTopN());
        workout.setDefaultDurationMinutes(req.defaultDurationMinutes());
    }

    private void replaceBlocks(Workout workout, List<WorkoutBlockRequest> blockRequests) {
        List<WorkoutBlock> existingBlocks = workout.getBlocks();
        List<WorkoutBlockRequest> incoming = blockRequests != null ? blockRequests : List.of();

        int m = existingBlocks.size();
        int n = incoming.size();

        boolean[] incomingScored = new boolean[n];
        ScoreType[] incomingScoreTypes = new ScoreType[n];
        String[] incomingLabels = new String[n];
        int scoredCounter = 0;
        for (int i = 0; i < n; i++) {
            WorkoutBlockRequest br = incoming.get(i);
            boolean isScored = br.scored() != null ? br.scored() : (br.blockType() != WorkoutBlockType.REST);
            incomingScored[i] = isScored;
            if (isScored) {
                scoredCounter++;
                ScoreType resolvedType = br.scoreType() != null ? br.scoreType() : inferDefaultScoreType(br.blockType());
                if (resolvedType == null) {
                    throw new BadRequestException("Scored workout block of type " + br.blockType() + " must specify a valid scoreType");
                }
                incomingScoreTypes[i] = resolvedType;
                String defaultLabel = n == 1
                        ? String.valueOf(workout.getEventNumber())
                        : workout.getEventNumber() + String.valueOf((char) ('A' + scoredCounter - 1));
                incomingLabels[i] = br.scoreLabel() != null && !br.scoreLabel().isBlank()
                        ? br.scoreLabel().trim()
                        : defaultLabel;
            } else {
                incomingScoreTypes[i] = null;
                incomingLabels[i] = br.scoreLabel() != null && !br.scoreLabel().isBlank() ? br.scoreLabel().trim() : null;
            }
        }

        // Snapshot existing blocks and which ones already have recorded scores
        List<WorkoutBlock> existingSnapshot = new ArrayList<>(existingBlocks);
        Set<Long> blocksWithScores = new HashSet<>();
        for (WorkoutBlock b : existingSnapshot) {
            if (b.getId() != null && scoreRepository.existsByWorkoutBlockId(b.getId())) {
                blocksWithScores.add(b.getId());
            }
        }

        boolean[] existingUsed = new boolean[m];
        WorkoutBlock[] matched = new WorkoutBlock[n];

        // Pass 1: exact scored identity (scoreLabel + scoreType)
        for (int i = 0; i < n; i++) {
            if (!incomingScored[i] || incomingLabels[i] == null) {
                continue;
            }
            for (int j = 0; j < m; j++) {
                if (existingUsed[j]) {
                    continue;
                }
                WorkoutBlock ex = existingSnapshot.get(j);
                if (ex.isScored()
                        && ex.getScoreLabel() != null
                        && incomingLabels[i].equalsIgnoreCase(ex.getScoreLabel())
                        && Objects.equals(incomingScoreTypes[i], ex.getScoreType())) {
                    matched[i] = ex;
                    existingUsed[j] = true;
                    break;
                }
            }
        }

        // Pass 2: same scoreLabel (catches scored=true->false or scoreType mutations on an existing labeled block)
        for (int i = 0; i < n; i++) {
            if (matched[i] != null || incomingLabels[i] == null) {
                continue;
            }
            for (int j = 0; j < m; j++) {
                if (existingUsed[j]) {
                    continue;
                }
                WorkoutBlock ex = existingSnapshot.get(j);
                if (ex.getScoreLabel() != null && incomingLabels[i].equalsIgnoreCase(ex.getScoreLabel())) {
                    matched[i] = ex;
                    existingUsed[j] = true;
                    break;
                }
            }
        }

        // Pass 3: same name + blockType + scored + scoreType (for unlabeled blocks like REST or unnamed blocks)
        for (int i = 0; i < n; i++) {
            if (matched[i] != null) {
                continue;
            }
            WorkoutBlockRequest br = incoming.get(i);
            for (int j = 0; j < m; j++) {
                if (existingUsed[j]) {
                    continue;
                }
                WorkoutBlock ex = existingSnapshot.get(j);
                if (ex.isScored() == incomingScored[i]
                        && ex.getWorkoutBlockType() == br.blockType()
                        && Objects.equals(ex.getScoreType(), incomingScoreTypes[i])
                        && Objects.equals(ex.getName(), br.name())) {
                    matched[i] = ex;
                    existingUsed[j] = true;
                    break;
                }
            }
        }

        // Pass 4a: remaining scored blocks matching same scoreType (e.g. label renamed)
        for (int i = 0; i < n; i++) {
            if (matched[i] != null || !incomingScored[i]) {
                continue;
            }
            for (int j = 0; j < m; j++) {
                if (existingUsed[j]) {
                    continue;
                }
                WorkoutBlock ex = existingSnapshot.get(j);
                if (ex.isScored() && Objects.equals(ex.getScoreType(), incomingScoreTypes[i])) {
                    matched[i] = ex;
                    existingUsed[j] = true;
                    break;
                }
            }
        }

        // Pass 4b: safe reuse ONLY for remaining existing blocks that have NO recorded scores
        for (int i = 0; i < n; i++) {
            if (matched[i] != null) {
                continue;
            }
            for (int j = 0; j < m; j++) {
                if (existingUsed[j]) {
                    continue;
                }
                WorkoutBlock ex = existingSnapshot.get(j);
                if (ex.getId() == null || !blocksWithScores.contains(ex.getId())) {
                    matched[i] = ex;
                    existingUsed[j] = true;
                    break;
                }
            }
        }

        // Validate BEFORE mutating any persistent state
        for (int j = 0; j < m; j++) {
            if (!existingUsed[j]) {
                WorkoutBlock toRemove = existingSnapshot.get(j);
                if (toRemove.getId() != null && blocksWithScores.contains(toRemove.getId())) {
                    throw new ConflictException("Cannot remove workout block " + toRemove.getId() + " because scores exist for it");
                }
            }
        }
        for (int i = 0; i < n; i++) {
            WorkoutBlock ex = matched[i];
            if (ex != null && ex.getId() != null && blocksWithScores.contains(ex.getId())) {
                if (!incomingScored[i]) {
                    throw new ConflictException("Cannot mark workout block " + ex.getId() + " as unscored because scores exist for it");
                }
                if (!Objects.equals(ex.getScoreType(), incomingScoreTypes[i])) {
                    throw new ConflictException("Cannot change scoreType of workout block " + ex.getId()
                            + " from " + ex.getScoreType() + " to " + incomingScoreTypes[i]
                            + " because scores already exist");
                }
            }
        }

        // Remove only genuinely removed, scoreless blocks from the managed collection
        Set<WorkoutBlock> kept = Collections.newSetFromMap(new IdentityHashMap<>());
        for (WorkoutBlock ex : matched) {
            if (ex != null) {
                kept.add(ex);
            }
        }
        existingBlocks.removeIf(b -> !kept.contains(b));

        // Update matched blocks in-place and append brand-new blocks
        for (int i = 0; i < n; i++) {
            WorkoutBlockRequest br = incoming.get(i);
            boolean reused = matched[i] != null;
            WorkoutBlock block = reused ? matched[i] : new WorkoutBlock();

            block.setOrderIndex(br.orderIndex() != null ? br.orderIndex() : i);
            block.setName(br.name());
            block.setWorkoutBlockType(br.blockType());
            block.setRounds(br.rounds());
            block.setTimeCapSeconds(br.timeCapSeconds());
            block.setIntervalSeconds(br.intervalSeconds());
            block.setScored(incomingScored[i]);
            block.setScoreLabel(incomingLabels[i]);
            block.setScoreType(incomingScoreTypes[i]);
            block.setTargetTotalReps(br.targetTotalReps());
            block.setTiebreakEnabled(Boolean.TRUE.equals(br.tiebreakEnabled()));
            block.setTiebreakLabel(br.tiebreakLabel());
            block.setPointsMultiplier(br.pointsMultiplier() != null ? br.pointsMultiplier() : BigDecimal.ONE);

            block.getMovements().clear();
            if (br.movements() != null) {
                for (int j = 0; j < br.movements().size(); j++) {
                    WorkoutMovementRequest mr = br.movements().get(j);
                    Movement movement = resolveMovement(mr);
                    WorkoutBlockMovement wbm = new WorkoutBlockMovement();
                    wbm.setMovement(movement);
                    wbm.setOrderIndex(mr.orderIndex() != null ? mr.orderIndex() : j);
                    wbm.setReps(mr.reps());
                    wbm.setVolume(mr.volume());
                    wbm.setUnit(mr.unit() != null ? mr.unit() : Unit.NONE);
                    wbm.setNotes(mr.notes());
                    block.addMovement(wbm);
                }
            }
            if (!reused) {
                workout.addBlock(block);
            }
        }

        existingBlocks.sort(Comparator.comparingInt(WorkoutBlock::getOrderIndex));
    }

    private Movement resolveMovement(WorkoutMovementRequest mr) {
        if (mr.movementId() != null) {
            return movementRepository.findById(mr.movementId())
                    .orElseThrow(() -> new ResourceNotFoundException("Movement not found: " + mr.movementId()));
        }
        if (mr.movementName() != null && !mr.movementName().isBlank()) {
            String name = mr.movementName().trim();
            return movementRepository.findByNameIgnoreCase(name)
                    .orElseGet(() -> movementRepository.save(new Movement(name)));
        }
        throw new BadRequestException("Workout movement must specify movementId or movementName");
    }

    private ScoreType inferDefaultScoreType(WorkoutBlockType blockType) {
        return switch (blockType) {
            case FOR_TIME -> ScoreType.TIME;
            case FOR_WEIGHT -> ScoreType.WEIGHT;
            case AMRAP, EMOM, LADDER, INTERVAL -> ScoreType.REPS;
            case REST -> null;
        };
    }

    public WorkoutResponse toResponse(Workout w) {
        List<WorkoutBlockResponse> blocks = w.getBlocks().stream()
                .sorted(Comparator.comparingInt(WorkoutBlock::getOrderIndex))
                .map(b -> new WorkoutBlockResponse(
                        b.getId(),
                        b.getOrderIndex(),
                        b.getName(),
                        b.getWorkoutBlockType(),
                        b.getRounds(),
                        b.getTimeCapSeconds(),
                        b.getIntervalSeconds(),
                        b.isScored(),
                        b.getScoreLabel(),
                        b.getScoreType(),
                        b.getTargetTotalReps(),
                        b.isTiebreakEnabled(),
                        b.getTiebreakLabel(),
                        b.getPointsMultiplier(),
                        b.getMovements().stream()
                                .map(m -> new WorkoutMovementResponse(
                                        m.getId(),
                                        m.getMovement().getId(),
                                        m.getMovement().getName(),
                                        m.getOrderIndex(),
                                        m.getReps(),
                                        m.getVolume(),
                                        m.getUnit(),
                                        m.getNotes()
                                ))
                                .toList()
                ))
                .toList();

        return new WorkoutResponse(
                w.getId(),
                w.getName(),
                w.getEventNumber(),
                w.getDivision().getId(),
                w.getDivision().getName(),
                w.getDescription(),
                w.getMovementStandards(),
                w.getFlowNotes(),
                w.getStatus(),
                w.getReleaseAt(),
                w.isScoresRevealed(),
                w.isFinal(),
                w.getCutTopN(),
                w.getDefaultDurationMinutes(),
                w.estimateDurationMinutes(),
                blocks
        );
    }
}