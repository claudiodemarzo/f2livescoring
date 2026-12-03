package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.AppealDtos.ScoreAdjustment;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderboardResponse;
import org.demarzo.f2livescoring.dto.ScoreDtos.*;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ForbiddenException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.*;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.AuthPrincipal;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ScoreService {

    private final ScoreRepository scoreRepository;
    private final ScoreAuditLogRepository auditLogRepository;
    private final ParticipantRepository participantRepository;
    private final WorkoutBlockRepository workoutBlockRepository;
    private final HeatLaneRepository heatLaneRepository;
    private final JudgeRepository judgeRepository;
    private final EventConfigService eventConfigService;
    private final LeaderboardService leaderboardService;
    private final JsonHelper jsonHelper;
    private final SimpMessagingTemplate messagingTemplate;

    @Transactional(readOnly = true)
    public List<ScoreResponse> findAll(Long workoutId, Long workoutBlockId, Long participantId, Long divisionId, ScoreStatus status) {
        List<Score> list;
        if (workoutBlockId != null) {
            list = scoreRepository.findAllByWorkoutBlockId(workoutBlockId);
        } else if (workoutId != null) {
            list = scoreRepository.findAllByWorkoutId(workoutId);
        } else if (participantId != null) {
            list = scoreRepository.findAllByParticipantId(participantId);
        } else if (divisionId != null) {
            list = scoreRepository.findAllByWorkoutDivisionId(divisionId);
        } else if (status != null) {
            list = scoreRepository.findAllByStatus(status);
        } else {
            list = scoreRepository.findAll();
        }
        boolean isStaff = AuthContext.current().atLeast(Role.JUDGE);
        EventConfig config = isStaff ? null : eventConfigService.getOrCreateEntity();
        Instant now = isStaff ? null : Instant.now();

        return list.stream()
                .filter(s -> workoutId == null || s.getWorkout().getId().equals(workoutId))
                .filter(s -> workoutBlockId == null || s.getWorkoutBlock().getId().equals(workoutBlockId))
                .filter(s -> participantId == null || s.getParticipant().getId().equals(participantId))
                .filter(s -> divisionId == null || s.getWorkout().getDivision().getId().equals(divisionId))
                .filter(s -> status == null || s.getStatus() == status)
                .filter(s -> isStaff || (leaderboardService.isWorkoutPubliclyVisible(s.getWorkout(), config, now)
                        && leaderboardService.isScorePubliclyVisible(s)))
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public ScoreResponse findById(Long id) {
        Score score = getEntity(id);
        if (!AuthContext.current().atLeast(Role.JUDGE)) {
            EventConfig config = eventConfigService.getOrCreateEntity();
            if (!leaderboardService.isWorkoutPubliclyVisible(score.getWorkout(), config, Instant.now())
                    || !leaderboardService.isScorePubliclyVisible(score)) {
                throw new ResourceNotFoundException("Score not found: " + id);
            }
        }
        return toResponse(score);
    }

    @Transactional
    public ScoreResponse submitOrUpdate(SubmitScoreRequest req) {
        Participant participant = participantRepository.findByIdForUpdate(req.participantId())
                .orElseThrow(() -> new ResourceNotFoundException("Participant not found: " + req.participantId()));
        WorkoutBlock block = workoutBlockRepository.findById(req.workoutBlockId())
                .orElseThrow(() -> new ResourceNotFoundException("WorkoutBlock not found: " + req.workoutBlockId()));

        if (!block.isScored()) {
            throw new BadRequestException("WorkoutBlock " + block.getId() + " is not marked as scored");
        }
        Workout workout = block.getWorkout();
        if (workout.getStatus() == WorkoutStatus.ARCHIVED) {
            throw new ConflictException("Cannot submit scores for archived workout " + workout.getId());
        }
        if (participant.getStatus() == ParticipantStatus.WAITLISTED
                || participant.getStatus() == ParticipantStatus.PENDING) {
            throw new ConflictException("Participant " + participant.getId()
                    + " has status " + participant.getStatus() + " and cannot submit scores");
        }
        if (!participant.getDivision().getId().equals(workout.getDivision().getId())) {
            throw new BadRequestException("Participant division does not match workout division");
        }
        if (participant.getCutAfterEventNumber() != null
                && participant.getCutAfterEventNumber() < workout.getEventNumber()) {
            throw new ConflictException("Participant was cut after event "
                    + participant.getCutAfterEventNumber()
                    + " and cannot submit scores for event " + workout.getEventNumber());
        }

        AuthPrincipal principal = AuthContext.current();
        EventConfig config = eventConfigService.getOrCreateEntity();

        Score score = scoreRepository.findByParticipantIdAndWorkoutBlockIdForUpdate(participant.getId(), block.getId())
                .orElse(null);

        boolean isNew = (score == null);
        String previousSnapshot = isNew ? null : snapshotJson(score);

        if (!isNew && score.getStatus() == ScoreStatus.LOCKED && !principal.atLeast(Role.ADMIN)) {
            throw new ConflictException("Score is locked and can only be modified by an ADMIN");
        }
        if (!isNew && score.getStatus() == ScoreStatus.UNDER_APPEAL) {
            throw new ConflictException("Score is currently under appeal and cannot be overwritten until the appeal is resolved");
        }

        if (isNew) {
            score = new Score();
            score.setParticipant(participant);
            score.setWorkout(workout);
            score.setWorkoutBlock(block);
            score.setSubmittedAt(Instant.now());
        }

        if (req.heatLaneId() != null) {
            HeatLane lane = heatLaneRepository.findById(req.heatLaneId())
                    .orElseThrow(() -> new ResourceNotFoundException("HeatLane not found: " + req.heatLaneId()));
            if (!lane.getHeat().getWorkout().getId().equals(workout.getId())) {
                throw new BadRequestException("HeatLane " + lane.getId() + " does not belong to workout " + workout.getId());
            }
            if (lane.getParticipant() == null || !lane.getParticipant().getId().equals(participant.getId())) {
                throw new BadRequestException("HeatLane " + lane.getId() + " is not assigned to participant " + participant.getId());
            }
            score.setHeatLane(lane);
        }

        Judge resolvedJudge = resolveJudge(req.judgeId(), req.judgeCode(), principal.judgeCode());
        if (resolvedJudge != null) {
            score.setJudge(resolvedJudge);
        }

        ScoreOutcome outcome = req.outcome() != null ? req.outcome() : ScoreOutcome.COMPLETED;
        if (block.getScoreType() == ScoreType.TIME
                && outcome == ScoreOutcome.COMPLETED
                && req.timeSeconds() == null) {
            throw new BadRequestException("timeSeconds is required for COMPLETED scores on TIME blocks");
        }
        score.setOutcome(outcome);
        score.setTimeSeconds(req.timeSeconds());
        score.setReps(req.reps());
        score.setNumericValue(req.numericValue());
        score.setTiebreakSeconds(req.tiebreakSeconds());
        score.setPenaltyReps(req.penaltyReps() != null ? req.penaltyReps() : 0);
        score.setPenaltySeconds(req.penaltySeconds() != null ? req.penaltySeconds() : BigDecimal.ZERO);
        score.setNoRepCount(req.noRepCount() != null ? req.noRepCount() : score.getNoRepCount());
        score.setNotes(req.notes());
        score.setUpdatedAt(Instant.now());

        // Handle athlete confirmation during submission (re-evaluated on every edit so prior confirmation cannot go stale)
        boolean hasPin = req.athletePin() != null && !req.athletePin().isBlank();
        if (hasPin) {
            if (!req.athletePin().trim().equals(participant.getConfirmationPin())) {
                throw new ForbiddenException("Invalid athlete confirmation PIN");
            }
            score.setAthleteConfirmed(true);
            score.setAthleteConfirmedAt(Instant.now());
        } else if (Boolean.TRUE.equals(req.athleteConfirmed())) {
            if (!principal.atLeast(Role.HEAD_JUDGE)) {
                throw new ForbiddenException("Athlete confirmation requires valid athlete PIN or HEAD_JUDGE override");
            }
            score.setAthleteConfirmed(true);
            score.setAthleteConfirmedAt(Instant.now());
        } else {
            score.setAthleteConfirmed(false);
            score.setAthleteConfirmedAt(null);
        }

        // Determine score lifecycle status
        if (score.getStatus() != ScoreStatus.LOCKED) {
            if (principal.atLeast(Role.HEAD_JUDGE)) {
                score.setStatus(ScoreStatus.VALIDATED);
                score.setValidatedBy(principal.actor());
                score.setValidatedAt(Instant.now());
            } else if (config.isAutoValidateScores() && (!config.isRequireAthleteConfirmation() || score.isAthleteConfirmed())) {
                score.setStatus(ScoreStatus.VALIDATED);
                score.setValidatedBy("auto-validated");
                score.setValidatedAt(Instant.now());
            } else if (score.isAthleteConfirmed()) {
                score.setStatus(ScoreStatus.ATHLETE_CONFIRMED);
                score.setValidatedBy(null);
                score.setValidatedAt(null);
            } else {
                score.setStatus(ScoreStatus.SUBMITTED);
                score.setValidatedBy(null);
                score.setValidatedAt(null);
            }
        }

        Score saved = scoreRepository.saveAndFlush(score);
        recordAudit(
                saved,
                isNew ? "CREATED" : "UPDATED",
                principal.actor(),
                principal.role().name(),
                previousSnapshot,
                snapshotJson(saved),
                req.reason()
        );

        broadcastLeaderboard(workout.getDivision().getId());
        return toResponse(saved);
    }

    @Transactional
    public ScoreResponse confirmByAthlete(Long scoreId, ConfirmScoreRequest req) {
        Score score = getEntityForUpdate(scoreId);
        if (score.getStatus() == ScoreStatus.LOCKED) {
            throw new ConflictException("Score is already locked");
        }
        if (score.getStatus() == ScoreStatus.UNDER_APPEAL) {
            throw new ConflictException("Score is currently under appeal");
        }
        AuthPrincipal principal = AuthContext.current();
        boolean staffOverride = Boolean.TRUE.equals(req.staffOverride()) && principal.atLeast(Role.HEAD_JUDGE);

        if (!staffOverride) {
            String pin = req.confirmationPin();
            if (pin == null || !pin.trim().equals(score.getParticipant().getConfirmationPin())) {
                throw new ForbiddenException("Invalid athlete confirmation PIN");
            }
        }
        if (score.isAthleteConfirmed()) {
            throw new ConflictException("Score is already confirmed by athlete");
        }

        String previousSnapshot = snapshotJson(score);
        score.setAthleteConfirmed(true);
        score.setAthleteConfirmedAt(Instant.now());
        score.setUpdatedAt(Instant.now());

        EventConfig config = eventConfigService.getOrCreateEntity();
        if (score.getStatus() == ScoreStatus.SUBMITTED) {
            if (config.isAutoValidateScores()) {
                score.setStatus(ScoreStatus.VALIDATED);
                score.setValidatedBy("auto-validated-on-confirm");
                score.setValidatedAt(Instant.now());
            } else {
                score.setStatus(ScoreStatus.ATHLETE_CONFIRMED);
            }
        }

        Score saved = scoreRepository.save(score);
        recordAudit(
                saved,
                "ATHLETE_CONFIRMED",
                staffOverride ? principal.actor() : score.getParticipant().getDisplayName(),
                staffOverride ? principal.role().name() : "ATHLETE",
                previousSnapshot,
                snapshotJson(saved),
                staffOverride ? "Confirmed via staff override" : "Confirmed by athlete PIN"
        );

        broadcastLeaderboard(score.getWorkout().getDivision().getId());
        return toResponse(saved);
    }

    @Transactional
    public ScoreResponse validateScore(Long scoreId, ScoreStatusActionRequest req) {
        Score score = getEntityForUpdate(scoreId);
        if (score.getStatus() == ScoreStatus.LOCKED) {
            throw new ConflictException("Score is locked");
        }
        if (score.getStatus() == ScoreStatus.UNDER_APPEAL) {
            throw new ConflictException("Cannot validate a score while an appeal is open");
        }
        AuthPrincipal principal = AuthContext.current();
        String previousSnapshot = snapshotJson(score);

        score.setStatus(ScoreStatus.VALIDATED);
        score.setValidatedBy(principal.actor());
        score.setValidatedAt(Instant.now());
        score.setUpdatedAt(Instant.now());

        Score saved = scoreRepository.save(score);
        recordAudit(saved, "VALIDATED", principal.actor(), principal.role().name(),
                previousSnapshot, snapshotJson(saved), req != null ? req.reason() : null);

        broadcastLeaderboard(score.getWorkout().getDivision().getId());
        return toResponse(saved);
    }

    @Transactional
    public ScoreResponse lockScore(Long scoreId, ScoreStatusActionRequest req) {
        Score score = getEntityForUpdate(scoreId);
        if (score.getStatus() == ScoreStatus.UNDER_APPEAL) {
            throw new ConflictException("Cannot lock a score while an appeal is open");
        }
        AuthPrincipal principal = AuthContext.current();
        String previousSnapshot = snapshotJson(score);

        score.setStatus(ScoreStatus.LOCKED);
        if (score.getValidatedAt() == null) {
            score.setValidatedBy(principal.actor());
            score.setValidatedAt(Instant.now());
        }
        score.setUpdatedAt(Instant.now());

        Score saved = scoreRepository.save(score);
        recordAudit(saved, "LOCKED", principal.actor(), principal.role().name(),
                previousSnapshot, snapshotJson(saved), req != null ? req.reason() : null);

        broadcastLeaderboard(score.getWorkout().getDivision().getId());
        return toResponse(saved);
    }

    @Transactional
    public void markUnderAppeal(Score score, String actor, String actorRole, String reason) {
        String previousSnapshot = snapshotJson(score);
        if (score.getStatus() != ScoreStatus.UNDER_APPEAL) {
            score.setPreAppealStatus(score.getStatus());
        }
        score.setStatus(ScoreStatus.UNDER_APPEAL);
        score.setUpdatedAt(Instant.now());
        Score saved = scoreRepository.saveAndFlush(score);
        recordAudit(saved, "APPEAL_OPENED", actor, actorRole, previousSnapshot, snapshotJson(saved), reason);
    }

    @Transactional
    public Score applyAppealResolution(Score score, AppealStatus decision, ScoreAdjustment adjustment, String resolutionNotes) {
        if (score.getStatus() == ScoreStatus.LOCKED) {
            throw new ConflictException("Cannot resolve appeal on a locked score");
        }
        AuthPrincipal principal = AuthContext.current();
        String previousSnapshot = snapshotJson(score);

        boolean approved = decision == AppealStatus.APPROVED;
        if (approved && adjustment != null) {
            if (adjustment.outcome() != null) {
                score.setOutcome(adjustment.outcome());
            }
            if (adjustment.timeSeconds() != null) {
                score.setTimeSeconds(adjustment.timeSeconds());
            }
            if (adjustment.reps() != null) {
                score.setReps(adjustment.reps());
            }
            if (adjustment.numericValue() != null) {
                score.setNumericValue(adjustment.numericValue());
            }
            if (adjustment.tiebreakSeconds() != null) {
                score.setTiebreakSeconds(adjustment.tiebreakSeconds());
            }
            if (adjustment.penaltyReps() != null) {
                score.setPenaltyReps(adjustment.penaltyReps());
            }
            if (adjustment.penaltySeconds() != null) {
                score.setPenaltySeconds(adjustment.penaltySeconds());
            }
            if (adjustment.notes() != null) {
                score.setNotes(adjustment.notes());
            }
        }

        String auditAction;
        if (decision == AppealStatus.APPROVED) {
            score.setStatus(ScoreStatus.VALIDATED);
            score.setValidatedBy(principal.actor());
            score.setValidatedAt(Instant.now());
            auditAction = "APPEAL_APPROVED";
        } else if (decision == AppealStatus.REJECTED) {
            ScoreStatus restored = score.getPreAppealStatus() != null
                    ? score.getPreAppealStatus()
                    : (score.getValidatedAt() != null ? ScoreStatus.VALIDATED : ScoreStatus.SUBMITTED);
            score.setStatus(restored);
            auditAction = "APPEAL_REJECTED";
        } else if (decision == AppealStatus.WITHDRAWN) {
            ScoreStatus restored = score.getPreAppealStatus() != null
                    ? score.getPreAppealStatus()
                    : (score.getValidatedAt() != null ? ScoreStatus.VALIDATED : ScoreStatus.SUBMITTED);
            score.setStatus(restored);
            auditAction = "APPEAL_WITHDRAWN";
        } else {
            throw new BadRequestException("Unsupported terminal appeal decision: " + decision);
        }
        score.setPreAppealStatus(null);
        score.setUpdatedAt(Instant.now());

        Score saved = scoreRepository.saveAndFlush(score);
        recordAudit(
                saved,
                auditAction,
                principal.actor(),
                principal.role().name(),
                previousSnapshot,
                snapshotJson(saved),
                resolutionNotes
        );

        broadcastLeaderboard(score.getWorkout().getDivision().getId());
        return saved;
    }

    @Transactional(readOnly = true)
    public List<ScoreAuditLogResponse> getAuditLog(Long scoreId) {
        if (!scoreRepository.existsById(scoreId)) {
            throw new ResourceNotFoundException("Score not found: " + scoreId);
        }
        return auditLogRepository.findAllByScoreIdOrderByCreatedAtDescIdDesc(scoreId).stream()
                .map(log -> new ScoreAuditLogResponse(
                        log.getId(),
                        log.getScore().getId(),
                        log.getAction(),
                        log.getActor(),
                        log.getActorRole(),
                        log.getPreviousSnapshotJson(),
                        log.getNewSnapshotJson(),
                        log.getReason(),
                        log.getCreatedAt()
                ))
                .toList();
    }

    public Score getEntity(Long id) {
        return scoreRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Score not found: " + id));
    }

    public Score getEntityForUpdate(Long id) {
        return scoreRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Score not found: " + id));
    }

    private Judge resolveJudge(Long judgeId, String reqCode, String headerCode) {
        if (judgeId != null) {
            return judgeRepository.findById(judgeId)
                    .orElseThrow(() -> new ResourceNotFoundException("Judge not found: " + judgeId));
        }
        String code = (reqCode != null && !reqCode.isBlank()) ? reqCode.trim() : headerCode;
        if (code != null && !code.isBlank()) {
            return judgeRepository.findByCodeIgnoreCase(code).orElse(null);
        }
        return null;
    }

    private void recordAudit(Score score, String action, String actor, String actorRole,
                             String previousJson, String newJson, String reason) {
        ScoreAuditLog entry = new ScoreAuditLog();
        entry.setScore(score);
        entry.setAction(action);
        entry.setActor(actor != null ? actor : "system");
        entry.setActorRole(actorRole != null ? actorRole : "SYSTEM");
        entry.setPreviousSnapshotJson(previousJson);
        entry.setNewSnapshotJson(newJson);
        entry.setReason(reason);
        entry.setCreatedAt(Instant.now());
        auditLogRepository.save(entry);
    }

    private String snapshotJson(Score s) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("outcome", s.getOutcome() != null ? s.getOutcome().name() : null);
        snap.put("status", s.getStatus() != null ? s.getStatus().name() : null);
        snap.put("timeSeconds", s.getTimeSeconds());
        snap.put("reps", s.getReps());
        snap.put("numericValue", s.getNumericValue());
        snap.put("tiebreakSeconds", s.getTiebreakSeconds());
        snap.put("penaltyReps", s.getPenaltyReps());
        snap.put("penaltySeconds", s.getPenaltySeconds());
        snap.put("noRepCount", s.getNoRepCount());
        snap.put("athleteConfirmed", s.isAthleteConfirmed());
        snap.put("notes", s.getNotes());
        return jsonHelper.toJson(snap);
    }

    private void broadcastLeaderboard(Long divisionId) {
        DivisionLeaderboardResponse publicLeaderboard = leaderboardService.getDivisionLeaderboard(divisionId, false);
        messagingTemplate.convertAndSend("/topic/leaderboard/" + divisionId, publicLeaderboard);
    }

    public ScoreResponse toResponse(Score s) {
        WorkoutBlock block = s.getWorkoutBlock();
        Workout workout = s.getWorkout();
        Participant p = s.getParticipant();
        return new ScoreResponse(
                s.getId(),
                p.getId(),
                p.getDisplayName(),
                p.getBibNumber(),
                workout.getDivision().getId(),
                workout.getId(),
                workout.getEventNumber(),
                workout.getName(),
                block.getId(),
                block.getScoreLabel(),
                block.getScoreType(),
                s.getHeatLane() != null ? s.getHeatLane().getId() : null,
                s.getJudge() != null ? s.getJudge().getId() : null,
                s.getJudge() != null ? s.getJudge().getFullName() : null,
                s.getOutcome(),
                s.getStatus(),
                s.getTimeSeconds(),
                s.getEffectiveTimeSeconds(),
                s.getReps(),
                s.getEffectiveReps(),
                s.getNumericValue(),
                s.getTiebreakSeconds(),
                s.getPenaltyReps(),
                s.getPenaltySeconds(),
                s.getNoRepCount(),
                ScoreFormatter.format(s, block),
                s.isAthleteConfirmed(),
                s.getAthleteConfirmedAt(),
                s.getValidatedBy(),
                s.getValidatedAt(),
                s.getNotes(),
                s.getSubmittedAt(),
                s.getUpdatedAt()
        );
    }
}
