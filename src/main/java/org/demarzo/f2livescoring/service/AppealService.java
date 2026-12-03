package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.AppealDtos.*;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ForbiddenException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Appeal;
import org.demarzo.f2livescoring.model.AppealStatus;
import org.demarzo.f2livescoring.model.Participant;
import org.demarzo.f2livescoring.model.Score;
import org.demarzo.f2livescoring.model.ScoreStatus;
import org.demarzo.f2livescoring.repository.AppealRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.AuthPrincipal;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class AppealService {

    private final AppealRepository appealRepository;
    private final ScoreService scoreService;

    @Transactional(readOnly = true)
    public List<AppealResponse> findAll(AppealStatus status, Long participantId) {
        List<Appeal> appeals;
        if (participantId != null) {
            appeals = appealRepository.findAllByParticipantIdOrderBySubmittedAtDesc(participantId);
        } else if (status != null) {
            appeals = appealRepository.findAllByStatusOrderBySubmittedAtDesc(status);
        } else {
            appeals = appealRepository.findAllByOrderBySubmittedAtDesc();
        }
        return appeals.stream()
                .filter(a -> status == null || a.getStatus() == status)
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public AppealResponse findById(Long id) {
        return toResponse(getEntity(id));
    }

    @Transactional
    public AppealResponse create(CreateAppealRequest req) {
        Score score = scoreService.getEntityForUpdate(req.scoreId());
        Participant participant = score.getParticipant();

        if (score.getStatus() == ScoreStatus.LOCKED) {
            throw new ConflictException("Cannot open an appeal on a locked score");
        }
        if (score.getStatus() == ScoreStatus.UNDER_APPEAL
                || appealRepository.existsByScoreIdAndStatusIn(score.getId(), List.of(AppealStatus.OPEN, AppealStatus.UNDER_REVIEW))) {
            throw new ConflictException("An active appeal already exists for score " + score.getId());
        }

        AuthPrincipal principal = AuthContext.current();
        boolean isStaff = principal.atLeast(Role.JUDGE);
        if (!isStaff) {
            String pin = req.participantPin();
            boolean validPin = pin != null && pin.trim().equals(participant.getConfirmationPin());
            if (!validPin) {
                throw new ForbiddenException("Valid participant confirmation PIN is required to submit an appeal");
            }
        }

        String submittedBy = (req.submittedBy() != null && !req.submittedBy().isBlank())
                ? req.submittedBy().trim()
                : (isStaff ? principal.actor() : participant.getDisplayName());

        Appeal appeal = new Appeal();
        appeal.setScore(score);
        appeal.setParticipant(participant);
        appeal.setReason(req.reason().trim());
        appeal.setRequestedAdjustment(req.requestedAdjustment());
        appeal.setStatus(AppealStatus.OPEN);
        appeal.setSubmittedBy(submittedBy);
        appeal.setSubmittedAt(Instant.now());

        Appeal saved = appealRepository.save(appeal);
        scoreService.markUnderAppeal(
                score,
                submittedBy,
                isStaff ? principal.role().name() : "ATHLETE",
                "Appeal #" + saved.getId() + ": " + saved.getReason()
        );

        return toResponse(saved);
    }

    @Transactional
    public AppealResponse review(Long appealId, ReviewAppealRequest req) {
        Appeal appeal = getEntityForUpdate(appealId);
        if (appeal.getStatus() == AppealStatus.APPROVED
                || appeal.getStatus() == AppealStatus.REJECTED
                || appeal.getStatus() == AppealStatus.WITHDRAWN) {
            throw new ConflictException("Appeal is already resolved with status " + appeal.getStatus());
        }
        if (req.decision() == AppealStatus.OPEN) {
            throw new BadRequestException("Decision cannot revert appeal to OPEN");
        }

        AuthPrincipal principal = AuthContext.current();
        appeal.setStatus(req.decision());
        appeal.setReviewedBy(principal.actor());
        appeal.setResolutionNotes(req.resolutionNotes());

        if (req.decision() == AppealStatus.APPROVED || req.decision() == AppealStatus.REJECTED
                || req.decision() == AppealStatus.WITHDRAWN) {
            Score score = scoreService.getEntityForUpdate(appeal.getScore().getId());
            appeal.setResolvedAt(Instant.now());
            boolean approved = req.decision() == AppealStatus.APPROVED;
            scoreService.applyAppealResolution(
                    score,
                    req.decision(),
                    approved ? req.scoreAdjustment() : null,
                    "Appeal #" + appeal.getId() + " " + req.decision()
                            + (req.resolutionNotes() != null ? ": " + req.resolutionNotes() : "")
            );
        }

        return toResponse(appealRepository.saveAndFlush(appeal));
    }

    private Appeal getEntity(Long id) {
        return appealRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Appeal not found: " + id));
    }

    private Appeal getEntityForUpdate(Long id) {
        return appealRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Appeal not found: " + id));
    }

    public AppealResponse toResponse(Appeal a) {
        Score s = a.getScore();
        return new AppealResponse(
                a.getId(),
                s.getId(),
                a.getParticipant().getId(),
                a.getParticipant().getDisplayName(),
                s.getWorkout().getId(),
                s.getWorkout().getName(),
                s.getWorkoutBlock().getScoreLabel(),
                a.getReason(),
                a.getRequestedAdjustment(),
                a.getStatus(),
                a.getSubmittedBy(),
                a.getSubmittedAt(),
                a.getReviewedBy(),
                a.getResolutionNotes(),
                a.getResolvedAt()
        );
    }
}
