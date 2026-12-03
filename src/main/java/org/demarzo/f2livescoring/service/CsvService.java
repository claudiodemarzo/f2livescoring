package org.demarzo.f2livescoring.service;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.AthleteDtos.AthleteRequest;
import org.demarzo.f2livescoring.dto.CsvDtos.CsvImportResult;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.BlockPlacement;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderboardResponse;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.LeaderboardRow;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.ScoredBlockColumn;
import org.demarzo.f2livescoring.dto.ParticipantDtos.MemberInput;
import org.demarzo.f2livescoring.dto.ParticipantDtos.RegisterParticipantRequest;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.AthleteRepository;
import org.demarzo.f2livescoring.repository.DivisionRepository;
import org.demarzo.f2livescoring.repository.HeatRepository;
import org.demarzo.f2livescoring.repository.ParticipantMemberRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.demarzo.f2livescoring.repository.ScoreRepository;
import org.demarzo.f2livescoring.repository.WorkoutRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

@Service
@RequiredArgsConstructor
public class CsvService {

    private final DivisionRepository divisionRepository;
    private final ParticipantRepository participantRepository;
    private final ParticipantMemberRepository participantMemberRepository;
    private final AthleteRepository athleteRepository;
    private final ParticipantService participantService;
    private final LeaderboardService leaderboardService;
    private final EventConfigService eventConfigService;
    private final ScoreRepository scoreRepository;
    private final WorkoutRepository workoutRepository;
    private final HeatRepository heatRepository;
    private final Validator validator;
    private final TransactionTemplate transactionTemplate;

    private record ParsedRow(int lineNum, String divisionName, String displayName, String athleteName,
                             String athleteSurname, String email, Gender gender, LocalDate dob,
                             String boxClub, String country, Integer bibNumber, boolean waiver) {}

    private record EmailProbe(@Email @Size(max = 200) String email) {}

    /**
     * Imports participants from CSV with columns:
     * division,display_name,athlete_name,athlete_surname,email,gender,date_of_birth,box_club,country,bib_number,waiver_accepted
     *
     * Intentionally non-transactional at the batch level so each participant/team registration
     * commits or rolls back independently without aborting valid rows.
     */
    public CsvImportResult importParticipantsCsv(String csvContent) {
        if (csvContent == null) {
            return new CsvImportResult(0, 0, 0, List.of("CSV content is empty"));
        }
        String normalized = csvContent.startsWith("\uFEFF") ? csvContent.substring(1) : csvContent;
        if (normalized.isBlank()) {
            return new CsvImportResult(0, 0, 0, List.of("CSV content is empty"));
        }

        List<String> errors = new ArrayList<>();
        int totalRows = 0;
        int imported = 0;
        int skipped = 0;

        try {
            List<CsvRecord> records = parseCsvRecords(normalized);
            if (records.isEmpty()) {
                return new CsvImportResult(0, 0, 0, List.of("Missing CSV header row"));
            }
            CsvRecord headerRecord = records.get(0);
            if (headerRecord.parseError() != null) {
                return new CsvImportResult(0, 0, 0, List.of("Header row: " + headerRecord.parseError()));
            }
            List<String> headers = headerRecord.fields().stream()
                    .map(h -> h.trim().toLowerCase(Locale.ROOT).replace(" ", "_"))
                    .toList();
            Map<String, Integer> col = new HashMap<>();
            for (int i = 0; i < headers.size(); i++) {
                col.put(headers.get(i), i);
            }

            // Group rows for multi-member teams by (division + display_name) when teamSize > 1
            List<ParsedRow> parsedRows = new ArrayList<>();
            for (int idx = 1; idx < records.size(); idx++) {
                CsvRecord rec = records.get(idx);
                totalRows++;
                if (rec.parseError() != null) {
                    skipped++;
                    errors.add("Row " + rec.startLine() + ": " + rec.parseError());
                    continue;
                }
                List<String> values = rec.fields();
                try {
                    String divisionName = getCol(values, col, "division");
                    String athleteName = getCol(values, col, "athlete_name");
                    if (athleteName == null || athleteName.isBlank()) {
                        athleteName = getCol(values, col, "name");
                    }
                    String athleteSurname = getCol(values, col, "athlete_surname");
                    if (athleteSurname == null || athleteSurname.isBlank()) {
                        athleteSurname = getCol(values, col, "surname");
                    }
                    String displayName = getCol(values, col, "display_name");
                    if ((displayName == null || displayName.isBlank()) && athleteName != null && athleteSurname != null) {
                        displayName = (athleteName + " " + athleteSurname).trim();
                    }
                    if (divisionName == null || divisionName.isBlank()) {
                        throw new IllegalArgumentException("Missing division");
                    }
                    String trimmedDivisionName = divisionName.trim();
                    if (trimmedDivisionName.length() > 150) {
                        throw new IllegalArgumentException("Division name exceeds maximum length of 150 characters");
                    }
                    if (displayName == null || displayName.isBlank()) {
                        throw new IllegalArgumentException("Missing display_name or athlete name/surname");
                    }
                    String trimmedDisplayName = displayName.trim();
                    if (trimmedDisplayName.length() > 200) {
                        throw new IllegalArgumentException("display_name exceeds maximum length of 200 characters");
                    }

                    String rawEmail = getCol(values, col, "email");
                    String email = (rawEmail != null && !rawEmail.isBlank()) ? rawEmail.trim() : null;
                    if (email != null) {
                        Set<ConstraintViolation<EmailProbe>> emailViolations = validator.validate(new EmailProbe(email));
                        if (!emailViolations.isEmpty()) {
                            throw new IllegalArgumentException("Invalid email '" + email + "'");
                        }
                    }

                    String genderStr = getCol(values, col, "gender");
                    Gender gender = (genderStr != null && !genderStr.isBlank())
                            ? Gender.valueOf(genderStr.trim().toUpperCase(Locale.ROOT))
                            : null;
                    String dobStr = getCol(values, col, "date_of_birth");
                    LocalDate dob = (dobStr != null && !dobStr.isBlank()) ? LocalDate.parse(dobStr.trim()) : null;
                    if (dob != null && dob.isAfter(LocalDate.now())) {
                        throw new IllegalArgumentException("date_of_birth cannot be in the future");
                    }
                    String boxClub = getCol(values, col, "box_club");
                    String country = getCol(values, col, "country");
                    String bibStr = getCol(values, col, "bib_number");
                    Integer bib = (bibStr != null && !bibStr.isBlank()) ? Integer.parseInt(bibStr.trim()) : null;
                    if (bib != null && bib < 1) {
                        throw new IllegalArgumentException("bib_number must be at least 1");
                    }
                    String waiverStr = getCol(values, col, "waiver_accepted");
                    boolean waiver = waiverStr == null || waiverStr.isBlank() || Boolean.parseBoolean(waiverStr.trim());

                    parsedRows.add(new ParsedRow(rec.startLine(), trimmedDivisionName, trimmedDisplayName,
                            athleteName, athleteSurname, email, gender, dob, boxClub, country, bib, waiver));
                } catch (Exception ex) {
                    skipped++;
                    errors.add("Row " + rec.startLine() + ": " + ex.getMessage());
                }
            }

            // Group rows without eagerly auto-creating divisions (so failed imports never leave orphan divisions)
            Map<String, List<ParsedRow>> grouped = new LinkedHashMap<>();
            for (ParsedRow r : parsedRows) {
                Optional<Division> existingDiv = divisionRepository.findByNameIgnoreCase(r.divisionName());
                String groupKey = (existingDiv.isPresent() && existingDiv.get().getTeamSize() > 1)
                        ? "div:" + existingDiv.get().getId() + "::" + r.displayName().toLowerCase(Locale.ROOT)
                        : "row:" + r.lineNum() + "::" + r.divisionName().toLowerCase(Locale.ROOT);
                grouped.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(r);
            }

            for (List<ParsedRow> group : grouped.values()) {
                ParsedRow first = group.get(0);
                try {
                    registerGroupAtomically(group);
                    imported++;
                } catch (Exception ex) {
                    skipped += group.size();
                    errors.add("Entry '" + first.displayName() + "' (row " + first.lineNum() + "): " + ex.getMessage());
                }
            }
        } catch (Exception e) {
            errors.add("Failed reading CSV: " + e.getMessage());
        }

        return new CsvImportResult(totalRows, imported, skipped, errors);
    }

    private void registerGroupAtomically(List<ParsedRow> group) {
        ParsedRow first = group.get(0);
        int maxAttempts = 8;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            boolean existedBefore = divisionRepository.findByNameIgnoreCase(first.divisionName()).isPresent();
            try {
                transactionTemplate.executeWithoutResult(status -> {
                    Division division = divisionRepository.findByNameIgnoreCase(first.divisionName())
                            .orElseGet(() -> divisionRepository.saveAndFlush(new Division(first.divisionName())));
                    registerGroupInDivision(division, group);
                });
                return;
            } catch (DataIntegrityViolationException | CannotAcquireLockException ex) {
                if (!existedBefore && attempt < maxAttempts) {
                    if (divisionRepository.findByNameIgnoreCase(first.divisionName()).isEmpty()) {
                        try {
                            Thread.sleep(15L * attempt);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw ex;
                        }
                    }
                    continue;
                }
                throw ex;
            }
        }
    }

    private void registerGroupInDivision(Division division, List<ParsedRow> group) {
        ParsedRow first = group.get(0);
        List<MemberInput> members = new ArrayList<>();
        Set<String> seenEmailsInGroup = new HashSet<>();
        for (int i = 0; i < group.size(); i++) {
            ParsedRow r = group.get(i);
            if (r.athleteName() != null && !r.athleteName().isBlank()
                    && r.athleteSurname() != null && !r.athleteSurname().isBlank()) {
                Optional<Athlete> matched = Optional.empty();
                if (r.email() != null && !r.email().isBlank()) {
                    String normalizedEmail = r.email().trim().toLowerCase(Locale.ROOT);
                    if (!seenEmailsInGroup.add(normalizedEmail)) {
                        throw new BadRequestException("Duplicate athlete email '" + r.email() + "' within team entry '" + first.displayName() + "'");
                    }
                    List<Athlete> emailMatches = athleteRepository.findAllByEmailIgnoreCaseOrderByIdAsc(r.email());
                    if (!emailMatches.isEmpty()) {
                        matched = emailMatches.stream()
                                .filter(a -> participantMemberRepository.existsByAthleteIdAndParticipantDivisionId(a.getId(), division.getId()))
                                .findFirst()
                                .or(() -> Optional.of(emailMatches.get(0)));
                    }
                }
                if (matched.isPresent()) {
                    members.add(new MemberInput(matched.get().getId(), null, i == 0));
                } else {
                    members.add(new MemberInput(
                            null,
                            new AthleteRequest(
                                    r.athleteName(), r.athleteSurname(), r.email(), r.gender(),
                                    r.dob(), r.boxClub(), r.country(), null, null, null
                            ),
                            i == 0
                    ));
                }
            }
        }

        boolean requiresMembers = division.getTeamSize() > 1
                || division.getGenderRule() != GenderRule.ANY
                || division.getMinAge() != null
                || division.getMaxAge() != null;
        if (members.isEmpty() && requiresMembers) {
            throw new BadRequestException("Division '" + division.getName()
                    + "' requires " + division.getTeamSize() + " athlete member(s) with athlete_name and athlete_surname");
        }

        RegisterParticipantRequest registerReq = new RegisterParticipantRequest(
                division.getId(),
                first.displayName(),
                first.bibNumber(),
                first.boxClub(),
                first.country(),
                first.waiver(),
                null,
                members.isEmpty() ? null : members
        );
        Set<ConstraintViolation<RegisterParticipantRequest>> violations = validator.validate(registerReq);
        if (!violations.isEmpty()) {
            ConstraintViolation<RegisterParticipantRequest> v = violations.iterator().next();
            throw new BadRequestException(v.getPropertyPath() + ": " + v.getMessage());
        }

        participantService.register(registerReq);
    }

    @Transactional(readOnly = true)
    public String exportParticipantsCsv(Long divisionId) {
        List<Participant> participants = divisionId != null
                ? participantRepository.findAllByDivisionIdWithMembers(divisionId)
                : participantRepository.findAll();

        StringBuilder sb = new StringBuilder();
        sb.append("id,division,bib_number,display_name,box_club,country,status,checked_in,check_in_code,waiver_accepted,members\n");
        for (Participant p : participants) {
            String members = p.getMembers().stream()
                    .map(m -> m.getAthlete().getFullName().trim())
                    .reduce((a, b) -> a + " | " + b)
                    .orElse("");
            sb.append(csv(p.getId()))
                    .append(',').append(csv(p.getDivision().getName()))
                    .append(',').append(csv(p.getBibNumber()))
                    .append(',').append(csv(p.getDisplayName()))
                    .append(',').append(csv(p.getBoxClub()))
                    .append(',').append(csv(p.getCountry()))
                    .append(',').append(csv(p.getStatus()))
                    .append(',').append(csv(p.isCheckedIn()))
                    .append(',').append(csv(p.getCheckInCode()))
                    .append(',').append(csv(p.isWaiverAccepted()))
                    .append(',').append(csv(members))
                    .append('\n');
        }
        return sb.toString();
    }

    @Transactional(readOnly = true)
    public String exportLeaderboardCsv(Long divisionId, boolean includeUnpublished) {
        DivisionLeaderboardResponse lb = leaderboardService.getDivisionLeaderboard(divisionId, includeUnpublished);
        StringBuilder sb = new StringBuilder();
        sb.append("rank,tied,bib_number,participant,box_club,country,status,cut,total_points");
        for (ScoredBlockColumn col : lb.columns()) {
            sb.append(',').append(csv(col.scoreLabel() + " (" + col.workoutName() + ")"));
        }
        sb.append('\n');

        for (LeaderboardRow row : lb.standings()) {
            sb.append(row.overallRank())
                    .append(',').append(row.tied())
                    .append(',').append(csv(row.bibNumber()))
                    .append(',').append(csv(row.displayName()))
                    .append(',').append(csv(row.boxClub()))
                    .append(',').append(csv(row.country()))
                    .append(',').append(csv(row.status()))
                    .append(',').append(row.cut())
                    .append(',').append(row.totalPoints() != null ? row.totalPoints().toPlainString() : "0");
            for (BlockPlacement bp : row.placements()) {
                String cell = bp.rank() != null
                        ? "#" + bp.rank() + " (" + bp.formattedScore() + ")"
                        : bp.formattedScore();
                sb.append(',').append(csv(cell));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    @Transactional(readOnly = true)
    public String exportWorkoutScoresCsv(Long workoutId) {
        if (!workoutRepository.existsById(workoutId)) {
            throw new ResourceNotFoundException("Workout not found: " + workoutId);
        }
        boolean isStaff = AuthContext.current().atLeast(Role.JUDGE);
        EventConfig config = isStaff ? null : eventConfigService.getOrCreateEntity();
        Instant now = isStaff ? null : Instant.now();

        List<Score> scores = scoreRepository.findAllByWorkoutId(workoutId).stream()
                .filter(s -> isStaff || (leaderboardService.isWorkoutPubliclyVisible(s.getWorkout(), config, now)
                        && leaderboardService.isScorePubliclyVisible(s)))
                .toList();
        StringBuilder sb = new StringBuilder();
        sb.append("score_id,event_number,workout,score_label,bib_number,participant,outcome,status,formatted_score,time_seconds,reps,numeric_value,tiebreak_seconds,judge,athlete_confirmed\n");
        for (Score s : scores) {
            sb.append(csv(s.getId()))
                    .append(',').append(csv(s.getWorkout().getEventNumber()))
                    .append(',').append(csv(s.getWorkout().getName()))
                    .append(',').append(csv(s.getWorkoutBlock().getScoreLabel()))
                    .append(',').append(csv(s.getParticipant().getBibNumber()))
                    .append(',').append(csv(s.getParticipant().getDisplayName()))
                    .append(',').append(csv(s.getOutcome()))
                    .append(',').append(csv(s.getStatus()))
                    .append(',').append(csv(ScoreFormatter.format(s, s.getWorkoutBlock())))
                    .append(',').append(csv(s.getEffectiveTimeSeconds()))
                    .append(',').append(csv(s.getEffectiveReps()))
                    .append(',').append(csv(s.getNumericValue()))
                    .append(',').append(csv(s.getTiebreakSeconds()))
                    .append(',').append(csv(s.getJudge() != null ? s.getJudge().getFullName() : ""))
                    .append(',').append(csv(s.isAthleteConfirmed()))
                    .append('\n');
        }
        return sb.toString();
    }

    @Transactional(readOnly = true)
    public String exportHeatSheetCsv(Long workoutId, Long arenaId) {
        List<Heat> heats;
        if (workoutId != null) {
            heats = heatRepository.findAllByWorkoutIdOrderByHeatNumberAsc(workoutId);
            if (arenaId != null) {
                heats = heats.stream()
                        .filter(h -> h.getArena().getId().equals(arenaId))
                        .toList();
            }
        } else if (arenaId != null) {
            heats = heatRepository.findAllByArenaIdOrderByScheduledStartTimeAscHeatNumberAsc(arenaId);
        } else {
            heats = heatRepository.findAllByOrderByScheduledStartTimeAscHeatNumberAsc();
        }

        boolean isStaff = AuthContext.current().atLeast(Role.JUDGE);
        if (!isStaff) {
            Instant now = Instant.now();
            heats = heats.stream()
                    .filter(h -> {
                        Workout w = h.getWorkout();
                        return w.getStatus() == WorkoutStatus.PUBLISHED
                                && (w.getReleaseAt() == null || !w.getReleaseAt().isAfter(now));
                    })
                    .toList();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("heat_id,scheduled_start,arena,division,event_number,workout,heat_number,lane_number,bib_number,participant,box_club,judge\n");
        for (Heat h : heats) {
            for (HeatLane lane : h.getLanes().stream().sorted(Comparator.comparingInt(HeatLane::getLaneNumber)).toList()) {
                sb.append(csv(h.getId()))
                        .append(',').append(csv(h.getScheduledStartTime()))
                        .append(',').append(csv(h.getArena().getName()))
                        .append(',').append(csv(h.getWorkout().getDivision().getName()))
                        .append(',').append(csv(h.getWorkout().getEventNumber()))
                        .append(',').append(csv(h.getWorkout().getName()))
                        .append(',').append(csv(h.getHeatNumber()))
                        .append(',').append(csv(lane.getLaneNumber()))
                        .append(',').append(csv(lane.getParticipant() != null ? lane.getParticipant().getBibNumber() : ""))
                        .append(',').append(csv(lane.getParticipant() != null ? lane.getParticipant().getDisplayName() : ""))
                        .append(',').append(csv(lane.getParticipant() != null ? lane.getParticipant().getBoxClub() : ""))
                        .append(',').append(csv(lane.getJudge() != null ? lane.getJudge().getFullName() : ""))
                        .append('\n');
            }
        }
        return sb.toString();
    }

    private String getCol(List<String> values, Map<String, Integer> col, String key) {
        Integer idx = col.get(key);
        if (idx == null || idx >= values.size()) {
            return null;
        }
        return values.get(idx);
    }

    private record CsvRecord(int startLine, List<String> fields, String parseError) {
    }

    private List<CsvRecord> parseCsvRecords(String content) {
        List<CsvRecord> records = new ArrayList<>();
        int pos = 0;
        int len = content.length();
        int lineNum = 1;

        while (pos < len) {
            int recordStartLine = lineNum;
            List<String> fields = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean inQuotes = false;
            boolean atFieldStart = true;
            boolean quoteJustClosed = false;
            String parseError = null;
            boolean endedByNewline = false;

            while (pos < len) {
                char c = content.charAt(pos++);
                if (inQuotes) {
                    if (c == '"') {
                        if (pos < len && content.charAt(pos) == '"') {
                            field.append('"');
                            pos++;
                        } else {
                            inQuotes = false;
                            quoteJustClosed = true;
                        }
                    } else if (c == '\r') {
                        if (pos < len && content.charAt(pos) == '\n') {
                            pos++;
                        }
                        lineNum++;
                        field.append('\n');
                    } else if (c == '\n') {
                        lineNum++;
                        field.append('\n');
                    } else {
                        field.append(c);
                    }
                } else {
                    if (quoteJustClosed) {
                        if (c == ',') {
                            fields.add(field.toString());
                            field.setLength(0);
                            atFieldStart = true;
                            quoteJustClosed = false;
                        } else if (c == '\r') {
                            if (pos < len && content.charAt(pos) == '\n') {
                                pos++;
                            }
                            lineNum++;
                            fields.add(field.toString());
                            endedByNewline = true;
                            break;
                        } else if (c == '\n') {
                            lineNum++;
                            fields.add(field.toString());
                            endedByNewline = true;
                            break;
                        } else if (c != ' ' && c != '\t') {
                            parseError = "Unexpected character '" + c + "' after closing quote";
                        }
                    } else if (atFieldStart && c == '"') {
                        inQuotes = true;
                        atFieldStart = false;
                    } else if (c == ',') {
                        fields.add(field.toString());
                        field.setLength(0);
                        atFieldStart = true;
                    } else if (c == '\r') {
                        if (pos < len && content.charAt(pos) == '\n') {
                            pos++;
                        }
                        lineNum++;
                        fields.add(field.toString());
                        endedByNewline = true;
                        break;
                    } else if (c == '\n') {
                        lineNum++;
                        fields.add(field.toString());
                        endedByNewline = true;
                        break;
                    } else if (c == '"') {
                        parseError = "Unescaped quote in unquoted field";
                        field.append(c);
                        atFieldStart = false;
                    } else {
                        field.append(c);
                        atFieldStart = false;
                    }
                }
            }

            if (!endedByNewline) {
                if (inQuotes) {
                    parseError = "Unclosed quoted field";
                    fields.add(field.toString());
                } else if (field.length() > 0 || !fields.isEmpty()) {
                    fields.add(field.toString());
                }
            }

            if (fields.isEmpty()) {
                continue;
            }
            if (parseError == null && fields.size() == 1 && fields.get(0).isBlank()) {
                continue;
            }
            records.add(new CsvRecord(recordStartLine, fields, parseError));
        }

        return records;
    }

    private String csv(Object value) {
        if (value == null) {
            return "";
        }
        String s = value.toString();
        if (!(value instanceof Number) && isFormulaTrigger(s)) {
            s = "'" + s;
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private boolean isFormulaTrigger(String s) {
        if (s.isEmpty() || s.equals("-")) {
            return false;
        }
        char first = s.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return true;
        }
        String trimmed = s.stripLeading();
        if (!trimmed.isEmpty()) {
            char c = trimmed.charAt(0);
            return c == '=' || c == '+' || c == '-' || c == '@';
        }
        return false;
    }
}
