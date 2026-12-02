package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Score;
import org.demarzo.f2livescoring.model.ScoreStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ScoreRepository extends JpaRepository<Score, Long> {
    Optional<Score> findByParticipantIdAndWorkoutBlockId(Long participantId, Long workoutBlockId);
    List<Score> findAllByWorkoutId(Long workoutId);
    List<Score> findAllByWorkoutBlockId(Long workoutBlockId);
    List<Score> findAllByParticipantId(Long participantId);
    List<Score> findAllByWorkoutDivisionId(Long divisionId);
    List<Score> findAllByStatus(ScoreStatus status);
}
