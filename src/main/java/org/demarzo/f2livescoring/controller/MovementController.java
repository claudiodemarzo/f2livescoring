package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.MovementDtos.MovementRequest;
import org.demarzo.f2livescoring.dto.MovementDtos.MovementResponse;
import org.demarzo.f2livescoring.model.MovementCategory;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.MovementService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/movements")
@RequiredArgsConstructor
@Tag(name = "Movements", description = "Functional Fitness movement catalog and standards")
public class MovementController {

    private final MovementService movementService;

    @GetMapping
    @Operation(summary = "List movements (optionally filtered by category)")
    public ResponseEntity<List<MovementResponse>> findAll(@RequestParam(required = false) MovementCategory category) {
        return ResponseEntity.ok(movementService.findAll(category));
    }

    @GetMapping("/search")
    @Operation(summary = "Search movements by partial name")
    public ResponseEntity<List<MovementResponse>> search(@RequestParam String q) {
        return ResponseEntity.ok(movementService.search(q));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get movement by ID")
    public ResponseEntity<MovementResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(movementService.findById(id));
    }

    @PostMapping
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Create a movement")
    public ResponseEntity<MovementResponse> create(@Valid @RequestBody MovementRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(movementService.create(request));
    }

    @PutMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update a movement")
    public ResponseEntity<MovementResponse> update(@PathVariable Long id, @Valid @RequestBody MovementRequest request) {
        return ResponseEntity.ok(movementService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete a movement")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        movementService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
