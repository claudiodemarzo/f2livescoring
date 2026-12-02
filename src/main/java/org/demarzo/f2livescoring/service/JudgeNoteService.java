package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteRequest;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteResponse;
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
        } else if (workoutId != null) {
            notes = judgeNoteRepository.findAllByWorkoutIdOrderByPinnedDescCreatedAtDesc(workoutId);
        } else {
            notes = judgeNoteRepository.findAllByOrderByPinnedDescCreatedAtDesc();
        }
        return notes.stream().map(this::toResponse).toList();
    }

    @Transactional
    public JudgeNoteResponse create(JudgeNoteRequest req) {
        JudgeNote note = new JudgeNote();

        String code = (req.judgeCode() != null && !req.judgeCode().isBlank())
                ? req.judgeCode().trim()
                : AuthContext.current().judgeCode();
        Judge judge = (code != null && !code.isBlank())
                ? judgeRepository.findByCodeIgnoreCase(code).orElse(null)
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

        if (req.workoutId() != null) {
            Workout workout = workoutRepository.findById(req.workoutId())
                    .orElseThrow(() -> new ResourceNotFoundException("Workout not found: " + req.workoutId()));
            note.setWorkout(workout);
        }
        if (req.heatId() != null) {
            Heat heat = heatRepository.findById(req.heatId())
                    .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + req.heatId()));
            note.setHeat(heat);
        }

        note.setMessage(req.message().trim());
        note.setPinned(Boolean.TRUE.equals(req.pinned()));
        note.setCreatedAt(Instant.now());

        JudgeNoteResponse response = toResponse(judgeNoteRepository.save(note));
        messagingTemplate.convertAndSend("/topic/judge-notes", response);
        return response;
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
