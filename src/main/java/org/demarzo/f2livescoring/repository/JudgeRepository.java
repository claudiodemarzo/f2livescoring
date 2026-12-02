package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Judge;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface JudgeRepository extends JpaRepository<Judge, Long> {
    Optional<Judge> findByCodeIgnoreCase(String code);
    List<Judge> findAllByOrderBySurnameAscNameAsc();
    List<Judge> findAllByActiveTrueOrderBySurnameAscNameAsc();
}
