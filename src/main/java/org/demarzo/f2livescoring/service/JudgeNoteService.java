package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteRequest;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteResponse;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Heat;
import org.demarzo.f2livescoring.model.Judge;
import org.demarzo.f2livescoring.model.JudgeNote;
import org.demarzo.f2livescoring.model.Workout;
import org.demarzo.f2livescoring.repository.HeatRepository;
import org.demarzo.f2livescoring.repository.JudgeNoteRepository;
import org.demarzo.f2livescoring.repository.JudgeRepository;
import org.demarzo.f2livescoring.repository.WorkoutRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class JudgeNoteService {

    private final JudgeNoteRepository judgeNoteRepository;
    private final JudgeRepository judgeRepository;
    private final WorkoutRepository workoutRepository;
    private final HeatRepository heatRepository;
    private final SimpMessagingTemplate messagingTemplate;

    @Transactional(readOnly = true)
    public List<JudgeNoteResponse> findAll(Long workoutId, Long heatId) {
        List<JudgeNote> notes;
        if (heatId != null) {
            notes = judgeNoteRepository.findAllByHeatIdOrderByPinnedDescCreatedAtDesc(heatId);
            if (workoutId != null) {
                notes = notes.stream()
                        .filter(n -> (n.getWorkout() != null && n.getWorkout().getId().equals(workoutId))
                                || (n.getHeat() != null && n.getHeat().getWorkout().getId().equals(workoutId)))
                        .toList();
            }
        } else if (workoutId != null) {
            notes = judgeNoteRepository.findAllByWorkoutOrHeatWorkoutOrderByPinnedDescCreatedAtDesc(workoutId);
        } else {
            notes = judgeNoteRepository.findAllByOrderByPinnedDescCreatedAtDesc();
        }
        return notes.stream().map(this::toResponse).toList();
    }

    @Transactional
    public JudgeNoteResponse create(JudgeNoteRequest req) {
        if (req == null || req.message() == null || req.message().isBlank()) {
            throw new BadRequestException("Judge note message must not be blank");
        }

        JudgeNote note = new JudgeNote();

        String code = (req.judgeCode() != null && !req.judgeCode().isBlank())
                ? req.judgeCode().trim()
                : AuthContext.current().judgeCode();
        Judge judge = (code != null && !code.isBlank())
                ? judgeRepository.findByCodeIgnoreCase(code).filter(Judge::isActive).orElse(null)
                : null;
        note.setJudge(judge);

        String author;
        if (judge != null) {
            author = judge.getFullName();
        } else if (req.authorName() != null && !req.authorName().isBlank()) {
            author = req.authorName().trim();
        } else {
            author = AuthContext.current().actor();
        }
        note.setAuthorName(author);

        Workout workout = null;
        if (req.workoutId() != null) {
            workout = workoutRepository.findById(req.workoutId())
                    .orElseThrow(() -> new ResourceNotFoundException("Workout not found: " + req.workoutId()));
        }
        Heat heat = null;
        if (req.heatId() != null) {
            heat = heatRepository.findById(req.heatId())
                    .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + req.heatId()));
            Workout heatWorkout = heat.getWorkout();
            if (workout != null && !workout.getId().equals(heatWorkout.getId())) {
                throw new BadRequestException("Heat " + heat.getId() + " does not belong to workout " + workout.getId());
            }
            if (workout == null) {
                workout = heatWorkout;
            }
        }
        note.setWorkout(workout);
        note.setHeat(heat);

        note.setMessage(req.message().trim());
        note.setPinned(Boolean.TRUE.equals(req.pinned()));
        note.setCreatedAt(Instant.now());

        JudgeNoteResponse response = toResponse(judgeNoteRepository.saveAndFlush(note));
        sendAfterCommit("/topic/judge-notes", response);
        return response;
    }

    private void sendAfterCommit(String destination, Object payload) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    messagingTemplate.convertAndSend(destination, payload);
                }
            });
        } else {
            messagingTemplate.convertAndSend(destination, payload);
        }
    }

    @Transactional
    public void delete(Long id) {
        if (!judgeNoteRepository.existsById(id)) {
            throw new ResourceNotFoundException("Judge note not found: " + id);
        }
        judgeNoteRepository.deleteById(id);
    }

    private JudgeNoteResponse toResponse(JudgeNote n) {
        return new JudgeNoteResponse(
                n.getId(),
                n.getJudge() != null ? n.getJudge().getId() : null,
                n.getAuthorName(),
                n.getWorkout() != null ? n.getWorkout().getId() : null,
                n.getWorkout() != null ? n.getWorkout().getName() : null,
                n.getHeat() != null ? n.getHeat().getId() : null,
                n.getHeat() != null ? n.getHeat().getHeatNumber() : null,
                n.getMessage(),
                n.isPinned(),
                n.getCreatedAt()
        );
    }
}
