package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Athlete;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AthleteRepository extends JpaRepository<Athlete, Long> {

    Optional<Athlete> findByEmailIgnoreCase(String email);
    List<Athlete> findAllByEmailIgnoreCaseOrderByIdAsc(String email);

    @Query("""
        select a from Athlete a
        where lower(a.name) like lower(concat('%', :q, '%'))
           or lower(a.surname) like lower(concat('%', :q, '%'))
           or lower(coalesce(a.boxClub, '')) like lower(concat('%', :q, '%'))
        order by a.surname asc, a.name asc
        """)
    List<Athlete> search(@Param("q") String query);

    List<Athlete> findAllByOrderBySurnameAscNameAsc();
}
