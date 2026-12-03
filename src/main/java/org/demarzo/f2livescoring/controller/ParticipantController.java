package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.CsvDtos.CsvImportResult;
import org.demarzo.f2livescoring.dto.ParticipantDtos.*;
import org.demarzo.f2livescoring.model.Participant;
import org.demarzo.f2livescoring.model.ParticipantStatus;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.CsvService;
import org.demarzo.f2livescoring.service.ParticipantService;
import org.demarzo.f2livescoring.service.QrCodeService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api/v1/participants")
@RequiredArgsConstructor
@Tag(name = "Participants & Check-In", description = "Individual & Team registrations, QR check-in, personalized athlete schedules, and CSV import/export")
public class ParticipantController {

    private final ParticipantService participantService;
    private final QrCodeService qrCodeService;
    private final CsvService csvService;

    @GetMapping
    @Operation(summary = "List registered participants (filterable by division, status, check-in)")
    public ResponseEntity<List<ParticipantResponse>> findAll(
            @RequestParam(required = false) Long divisionId,
            @RequestParam(required = false) ParticipantStatus status,
            @RequestParam(required = false) Boolean checkedIn
    ) {
        return ResponseEntity.ok(participantService.findAll(divisionId, status, checkedIn));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get participant details by ID")
    public ResponseEntity<ParticipantResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(participantService.findById(id));
    }

    @GetMapping("/by-code/{checkInCode}")
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Lookup participant by check-in QR code")
    public ResponseEntity<ParticipantResponse> findByCheckInCode(@PathVariable String checkInCode) {
        return ResponseEntity.ok(participantService.findByCheckInCode(checkInCode));
    }

    @PostMapping
    @Operation(summary = "Register a new individual or team participant (public when registrationOpen=true, always allowed for ADMIN)")
    public ResponseEntity<ParticipantResponse> register(@Valid @RequestBody RegisterParticipantRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(participantService.register(request));
    }

    @PatchMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update participant registration, status, bib, or cut status")
    public ResponseEntity<ParticipantResponse> update(
            @PathVariable Long id,
            @Valid @RequestBody UpdateParticipantRequest request
    ) {
        return ResponseEntity.ok(participantService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete a participant registration")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        participantService.delete(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping(value = "/{id}/qr", produces = MediaType.IMAGE_PNG_VALUE)
    @Operation(summary = "Generate PNG QR code image encoding the participant's check-in code")
    public ResponseEntity<byte[]> getCheckInQrPng(
            @PathVariable Long id,
            @RequestParam(defaultValue = "300") int size
    ) {
        Participant participant = participantService.getEntity(id);
        byte[] png = qrCodeService.generatePng(participant.getCheckInCode(), size);
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"checkin-" + participant.getCheckInCode() + ".png\"")
                .body(png);
    }

    @PostMapping("/check-in")
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Check in a participant using QR checkInCode or participantId")
    public ResponseEntity<ParticipantResponse> checkIn(@Valid @RequestBody CheckInRequest request) {
        return ResponseEntity.ok(participantService.checkIn(request));
    }

    @PostMapping("/{id}/undo-check-in")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Revert participant check-in status")
    public ResponseEntity<ParticipantResponse> undoCheckIn(@PathVariable Long id) {
        return ResponseEntity.ok(participantService.undoCheckIn(id));
    }

    @GetMapping("/{id}/schedule")
    @Operation(summary = "Get personalized schedule (upcoming heats, lanes, arenas, judge, current rank) for a participant")
    public ResponseEntity<ParticipantScheduleResponse> getPersonalSchedule(@PathVariable Long id) {
        return ResponseEntity.ok(participantService.getPersonalSchedule(id));
    }

    @PostMapping(value = "/import-csv", consumes = {MediaType.TEXT_PLAIN_VALUE, "text/csv"})
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Bulk import participants from CSV payload")
    public ResponseEntity<CsvImportResult> importCsv(@RequestBody(required = false) String csvContent) {
        return ResponseEntity.ok(csvService.importParticipantsCsv(csvContent));
    }

    @GetMapping(value = "/export-csv", produces = "text/csv")
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Export participants list to CSV")
    public ResponseEntity<byte[]> exportCsv(@RequestParam(required = false) Long divisionId) {
        String csv = csvService.exportParticipantsCsv(divisionId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"participants.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }
}
