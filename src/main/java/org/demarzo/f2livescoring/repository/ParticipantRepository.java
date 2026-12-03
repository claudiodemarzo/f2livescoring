package org.demarzo.f2livescoring.repository;

import jakarta.persistence.LockModeType;
import org.demarzo.f2livescoring.model.Participant;
import org.demarzo.f2livescoring.model.ParticipantStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ParticipantRepository extends JpaRepository<Participant, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Participant p where p.id = :id")
    Optional<Participant> findByIdForUpdate(@Param("id") Long id);
    List<Participant> findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(Long divisionId);
    List<Participant> findAllByDivisionIdAndStatusOrderByBibNumberAscDisplayNameAsc(Long divisionId, ParticipantStatus status);
    Optional<Participant> findByCheckInCodeIgnoreCase(String checkInCode);
    long countByDivisionIdAndStatusIn(Long divisionId, List<ParticipantStatus> statuses);
    boolean existsByDivisionIdAndBibNumber(Long divisionId, Integer bibNumber);
    boolean existsByDivisionIdAndBibNumberAndIdNot(Long divisionId, Integer bibNumber, Long id);
    boolean existsByDivisionIdAndCutAfterEventNumberIsNotNull(Long divisionId);

    @Query("select coalesce(max(p.bibNumber), 0) from Participant p where p.division.id = :divisionId")
    Integer findMaxBibNumberByDivisionId(@Param("divisionId") Long divisionId);

    @Query("select p.division.id from Participant p where p.id = :id")
    Optional<Long> findDivisionIdById(@Param("id") Long id);

    @Query("select distinct p from Participant p left join fetch p.members m left join fetch m.athlete where p.id = :id")
    Optional<Participant> findByIdWithMembers(@Param("id") Long id);

    @Query("select distinct p from Participant p left join fetch p.members m left join fetch m.athlete where p.division.id = :divisionId order by p.bibNumber asc, p.displayName asc")
    List<Participant> findAllByDivisionIdWithMembers(@Param("divisionId") Long divisionId);

    @Query("""
            select distinct p from Participant p
            join fetch p.division
            left join fetch p.members m
            left join fetch m.athlete
            where exists (
                select 1 from ParticipantMember pm
                where pm.participant = p and pm.athlete.id = :athleteId
            )
            """)
    List<Participant> findAllByMemberAthleteIdWithDivisionAndMembers(@Param("athleteId") Long athleteId);
}
