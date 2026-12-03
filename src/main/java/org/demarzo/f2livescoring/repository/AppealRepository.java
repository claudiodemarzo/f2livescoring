package org.demarzo.f2livescoring.repository;

import jakarta.persistence.LockModeType;
import org.demarzo.f2livescoring.model.Appeal;
import org.demarzo.f2livescoring.model.AppealStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AppealRepository extends JpaRepository<Appeal, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Appeal a where a.id = :id")
    Optional<Appeal> findByIdForUpdate(@Param("id") Long id);

    boolean existsByScoreIdAndStatusIn(Long scoreId, List<AppealStatus> statuses);
    List<Appeal> findAllByOrderBySubmittedAtDesc();
    List<Appeal> findAllByStatusOrderBySubmittedAtDesc(AppealStatus status);
    List<Appeal> findAllByParticipantIdOrderBySubmittedAtDesc(Long participantId);
    List<Appeal> findAllByScoreIdOrderBySubmittedAtDesc(Long scoreId);
}
