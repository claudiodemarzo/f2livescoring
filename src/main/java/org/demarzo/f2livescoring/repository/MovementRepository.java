package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Movement;
import org.demarzo.f2livescoring.model.MovementCategory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface MovementRepository extends JpaRepository<Movement, Long> {

    @Query("select m from Movement m where lower(m.name) like lower(concat('%', :name, '%')) order by m.name asc")
    List<Movement> findMovementLooseMatchName(@Param("name") String name);

    Optional<Movement> findByNameIgnoreCase(String name);

    List<Movement> findAllByCategoryOrderByNameAsc(MovementCategory category);

    List<Movement> findAllByOrderByCategoryAscNameAsc();
}
