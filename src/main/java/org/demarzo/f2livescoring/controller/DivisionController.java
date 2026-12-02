package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.DivisionDtos.DivisionRequest;
import org.demarzo.f2livescoring.dto.DivisionDtos.DivisionResponse;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.DivisionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/divisions")
@RequiredArgsConstructor
@Tag(name = "Divisions", description = "Competition divisions (Individual & Team) with eligibility rules and capacities")
public class DivisionController {

    private final DivisionService divisionService;

    @GetMapping
    @Operation(summary = "List all divisions")
    public ResponseEntity<List<DivisionResponse>> findAll(
            @RequestParam(defaultValue = "false") boolean activeOnly
    ) {
        return ResponseEntity.ok(divisionService.findAll(activeOnly));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get division by ID")
    public ResponseEntity<DivisionResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(divisionService.findById(id));
    }

    @PostMapping
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Create a new division")
    public ResponseEntity<DivisionResponse> create(@Valid @RequestBody DivisionRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(divisionService.create(request));
    }

    @PutMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update a division")
    public ResponseEntity<DivisionResponse> update(@PathVariable Long id, @Valid @RequestBody DivisionRequest request) {
        return ResponseEntity.ok(divisionService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete a division")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        divisionService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
