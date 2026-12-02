package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.BroadcastSlide;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface BroadcastSlideRepository extends JpaRepository<BroadcastSlide, Long> {
    List<BroadcastSlide> findAllByOrderByDisplayOrderAscIdAsc();
    List<BroadcastSlide> findAllByActiveTrueOrderByDisplayOrderAscIdAsc();
}
