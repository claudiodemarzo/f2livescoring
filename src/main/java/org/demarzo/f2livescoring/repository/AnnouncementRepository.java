package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Announcement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface AnnouncementRepository extends JpaRepository<Announcement, Long> {
    List<Announcement> findAllByOrderByPinnedDescCreatedAtDesc();

    @Query("""
        select a from Announcement a
        where a.targetDivision is null or a.targetDivision.id = :divisionId
        order by a.pinned desc, a.createdAt desc
        """)
    List<Announcement> findAllVisibleForDivision(@Param("divisionId") Long divisionId);
}
