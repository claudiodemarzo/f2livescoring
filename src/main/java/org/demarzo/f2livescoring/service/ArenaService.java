package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.ArenaDtos.ArenaRequest;
import org.demarzo.f2livescoring.dto.ArenaDtos.ArenaResponse;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Arena;
import org.demarzo.f2livescoring.repository.ArenaRepository;
import org.demarzo.f2livescoring.repository.HeatLaneRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class ArenaService {

    private final ArenaRepository arenaRepository;
    private final HeatLaneRepository heatLaneRepository;

    @Transactional(readOnly = true)
    public List<ArenaResponse> findAll(boolean activeOnly) {
        List<Arena> arenas = activeOnly
                ? arenaRepository.findAllByActiveTrueOrderByNameAsc()
                : arenaRepository.findAllByOrderByNameAsc();
        return arenas.stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public ArenaResponse findById(Long id) {
        return toResponse(getEntity(id));
    }

    @Transactional
    public ArenaResponse create(ArenaRequest req) {
        String name = req.name().trim();
        if (arenaRepository.findByNameIgnoreCase(name).isPresent()) {
            throw new ConflictException("Arena already exists: " + name);
        }
        Arena arena = new Arena();
        applyRequest(arena, req);
        return toResponse(arenaRepository.saveAndFlush(arena));
    }

    @Transactional
    public ArenaResponse update(Long id, ArenaRequest req) {
        Arena arena = getEntity(id);
        String name = req.name().trim();
        arenaRepository.findByNameIgnoreCase(name)
                .filter(existing -> !existing.getId().equals(id))
                .ifPresent(existing -> {
                    throw new ConflictException("Arena already exists: " + name);
                });
        int newLaneCount = req.laneCount() != null ? req.laneCount() : 10;
        if (newLaneCount < arena.getLaneCount()
                && heatLaneRepository.existsOccupiedLaneAbove(id, newLaneCount)) {
            throw new ConflictException("Cannot reduce arena lane count to " + newLaneCount
                    + " because existing heats have occupied lanes beyond lane " + newLaneCount);
        }
        applyRequest(arena, req);
        return toResponse(arenaRepository.saveAndFlush(arena));
    }

    @Transactional
    public void delete(Long id) {
        Arena arena = getEntity(id);
        arenaRepository.delete(arena);
    }

    public Arena getEntity(Long id) {
        return arenaRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Arena not found: " + id));
    }

    private void applyRequest(Arena arena, ArenaRequest req) {
        arena.setName(req.name().trim());
        arena.setLaneCount(req.laneCount() != null ? req.laneCount() : 10);
        arena.setDescription(req.description());
        arena.setActive(req.active() == null || req.active());
    }

    public ArenaResponse toResponse(Arena arena) {
        return new ArenaResponse(
                arena.getId(),
                arena.getName(),
                arena.getLaneCount(),
                arena.getDescription(),
                arena.isActive()
        );
    }
}
