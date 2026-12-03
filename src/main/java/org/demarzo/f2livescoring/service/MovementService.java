package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.MovementDtos.MovementRequest;
import org.demarzo.f2livescoring.dto.MovementDtos.MovementResponse;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Movement;
import org.demarzo.f2livescoring.model.MovementCategory;
import org.demarzo.f2livescoring.model.Unit;
import org.demarzo.f2livescoring.repository.MovementRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class MovementService {

    private final MovementRepository movementRepository;

    @Transactional(readOnly = true)
    public List<MovementResponse> findAll(MovementCategory category) {
        List<Movement> list = category != null
                ? movementRepository.findAllByCategoryOrderByNameAsc(category)
                : movementRepository.findAllByOrderByCategoryAscNameAsc();
        return list.stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public List<MovementResponse> search(String query) {
        if (query == null || query.isBlank()) {
            return findAll(null);
        }
        return movementRepository.findMovementLooseMatchName(query.trim()).stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public MovementResponse findById(Long id) {
        return toResponse(getEntity(id));
    }

    @Transactional
    public MovementResponse create(MovementRequest req) {
        String name = req.name().trim();
        if (movementRepository.findByNameIgnoreCase(name).isPresent()) {
            throw new ConflictException("Movement already exists: " + name);
        }
        Movement movement = new Movement();
        applyRequest(movement, req);
        return toResponse(movementRepository.saveAndFlush(movement));
    }

    @Transactional
    public MovementResponse update(Long id, MovementRequest req) {
        Movement movement = getEntity(id);
        String name = req.name().trim();
        movementRepository.findByNameIgnoreCase(name)
                .filter(existing -> !existing.getId().equals(id))
                .ifPresent(existing -> {
                    throw new ConflictException("Movement already exists: " + name);
                });
        applyRequest(movement, req);
        return toResponse(movementRepository.saveAndFlush(movement));
    }

    @Transactional
    public void delete(Long id) {
        Movement movement = getEntity(id);
        movementRepository.delete(movement);
    }

    public Movement getEntity(Long id) {
        return movementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Movement not found: " + id));
    }

    private void applyRequest(Movement movement, MovementRequest req) {
        movement.setName(req.name().trim());
        movement.setCategory(req.category() != null ? req.category() : MovementCategory.OTHER);
        movement.setStandardDescription(req.standardDescription());
        movement.setDefaultUnit(req.defaultUnit() != null ? req.defaultUnit() : Unit.REPS);
    }

    public MovementResponse toResponse(Movement movement) {
        return new MovementResponse(
                movement.getId(),
                movement.getName(),
                movement.getCategory(),
                movement.getStandardDescription(),
                movement.getDefaultUnit()
        );
    }
}
