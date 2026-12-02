package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.JudgeNote;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface JudgeNoteRepository extends JpaRepository<JudgeNote, Long> {
    List<JudgeNote> findAllByOrderByPinnedDescCreatedAtDesc();
    List<JudgeNote> findAllByWorkoutIdOrderByPinnedDescCreatedAtDesc(Long workoutId);
    List<JudgeNote> findAllByHeatIdOrderByPinnedDescCreatedAtDesc(Long heatId);
}
