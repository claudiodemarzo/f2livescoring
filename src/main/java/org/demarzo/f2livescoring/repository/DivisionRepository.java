package org.demarzo.f2livescoring.repository;

import jakarta.persistence.LockModeType;
import org.demarzo.f2livescoring.model.Division;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface DivisionRepository extends JpaRepository<Division, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from Division d where d.id = :id")
    Optional<Division> findByIdForUpdate(@Param("id") Long id);

    Optional<Division> findByNameIgnoreCase(String name);
    List<Division> findAllByOrderByDisplayOrderAscNameAsc();
    List<Division> findAllByActiveTrueOrderByDisplayOrderAscNameAsc();
}
