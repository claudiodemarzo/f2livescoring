package org.demarzo.f2livescoring.repository;

import jakarta.persistence.LockModeType;
import org.demarzo.f2livescoring.model.Score;
import org.demarzo.f2livescoring.model.ScoreStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ScoreRepository extends JpaRepository<Score, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Score s where s.id = :id")
    Optional<Score> findByIdForUpdate(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Score s where s.participant.id = :participantId and s.workoutBlock.id = :workoutBlockId")
    Optional<Score> findByParticipantIdAndWorkoutBlockIdForUpdate(
            @Param("participantId") Long participantId,
            @Param("workoutBlockId") Long workoutBlockId
    );

    Optional<Score> findByParticipantIdAndWorkoutBlockId(Long participantId, Long workoutBlockId);
    List<Score> findAllByWorkoutId(Long workoutId);
    List<Score> findAllByWorkoutBlockId(Long workoutBlockId);
    List<Score> findAllByParticipantId(Long participantId);
    List<Score> findAllByWorkoutDivisionId(Long divisionId);
    List<Score> findAllByStatus(ScoreStatus status);
    boolean existsByWorkoutId(Long workoutId);
    boolean existsByWorkoutBlockId(Long workoutBlockId);
    boolean existsByParticipantId(Long participantId);
}
