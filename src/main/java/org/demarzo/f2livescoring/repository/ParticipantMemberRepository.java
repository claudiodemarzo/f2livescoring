package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.ParticipantMember;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ParticipantMemberRepository extends JpaRepository<ParticipantMember, Long> {
    List<ParticipantMember> findAllByAthleteId(Long athleteId);
    boolean existsByAthleteIdAndParticipantDivisionId(Long athleteId, Long divisionId);
}
