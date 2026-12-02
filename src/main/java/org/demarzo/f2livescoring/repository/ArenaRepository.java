package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Arena;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ArenaRepository extends JpaRepository<Arena, Long> {
    Optional<Arena> findByNameIgnoreCase(String name);
    List<Arena> findAllByOrderByNameAsc();
    List<Arena> findAllByActiveTrueOrderByNameAsc();
}
