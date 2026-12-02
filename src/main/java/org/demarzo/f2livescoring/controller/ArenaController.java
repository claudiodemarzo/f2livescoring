package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.ArenaDtos.ArenaRequest;
import org.demarzo.f2livescoring.dto.ArenaDtos.ArenaResponse;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.ArenaService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/arenas")
@RequiredArgsConstructor
@Tag(name = "Arenas", description = "Multi-floor competition arenas and lane configurations")
public class ArenaController {

    private final ArenaService arenaService;

    @GetMapping
    @Operation(summary = "List arenas/competition floors")
    public ResponseEntity<List<ArenaResponse>> findAll(@RequestParam(defaultValue = "false") boolean activeOnly) {
        return ResponseEntity.ok(arenaService.findAll(activeOnly));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get arena by ID")
    public ResponseEntity<ArenaResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(arenaService.findById(id));
    }

    @PostMapping
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Create a new arena/floor")
    public ResponseEntity<ArenaResponse> create(@Valid @RequestBody ArenaRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(arenaService.create(request));
    }

    @PutMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update an arena")
    public ResponseEntity<ArenaResponse> update(@PathVariable Long id, @Valid @RequestBody ArenaRequest request) {
        return ResponseEntity.ok(arenaService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete an arena")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        arenaService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
