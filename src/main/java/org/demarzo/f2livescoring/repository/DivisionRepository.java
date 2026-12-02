package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Division;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface DivisionRepository extends JpaRepository<Division, Long> {
    Optional<Division> findByNameIgnoreCase(String name);
    List<Division> findAllByOrderByDisplayOrderAscNameAsc();
    List<Division> findAllByActiveTrueOrderByDisplayOrderAscNameAsc();
}
