export type Role = 'PUBLIC' | 'JUDGE' | 'HEAD_JUDGE' | 'ADMIN';

export interface AuthMeResponse {
  role: Role;
  actor: string;
  judgeCode: string | null;
  securityEnabled: boolean;
  canJudge: boolean;
  canHeadJudge: boolean;
  canAdmin: boolean;
}

export interface EventConfigResponse {
  id: number;
  name: string;
  description: string | null;
  location: string | null;
  startDate: string | null;
  endDate: string | null;
  registrationOpen: boolean;
  autoValidateScores: boolean;
  requireAthleteConfirmation: boolean;
  leaderboardFrozen: boolean;
  frozenAfterEventNumber: number | null;
  brandPrimaryColor: string | null;
  brandSecondaryColor: string | null;
  logoUrl: string | null;
  updatedAt: string | null;
}

export interface ArenaResponse {
  id: number;
  name: string;
  laneCount: number;
  description: string | null;
  active: boolean;
}

export interface JudgeResponse {
  id: number;
  name: string;
  surname: string;
  fullName: string;
  code: string;
  headJudge: boolean;
  active: boolean;
}

export type WorkoutBlockType =
  | 'AMRAP'
  | 'EMOM'
  | 'FOR_TIME'
  | 'FOR_WEIGHT'
  | 'LADDER'
  | 'INTERVAL'
  | 'REST';

export type ScoreType =
  | 'TIME'
  | 'REPS'
  | 'WEIGHT'
  | 'DISTANCE'
  | 'CALORIES'
  | 'WATTS'
  | 'POINTS';

export type Unit =
  | 'KG'
  | 'LB'
  | 'METERS'
  | 'FEET'
  | 'SECONDS'
  | 'CALORIES'
  | 'WATTS'
  | 'REPS'
  | 'NONE';

export type WorkoutStatus = 'DRAFT' | 'PUBLISHED' | 'ARCHIVED';

export interface WorkoutMovementResponse {
  id: number;
  movementId: number | null;
  movementName: string;
  orderIndex: number;
  reps: number | null;
  volume: number | null;
  unit: Unit | null;
  notes: string | null;
}

export interface WorkoutBlockResponse {
  id: number;
  orderIndex: number;
  name: string | null;
  blockType: WorkoutBlockType;
  rounds: number | null;
  timeCapSeconds: number | null;
  intervalSeconds: number | null;
  scored: boolean;
  scoreLabel: string | null;
  scoreType: ScoreType | null;
  targetTotalReps: number | null;
  tiebreakEnabled: boolean;
  tiebreakLabel: string | null;
  pointsMultiplier: number | null;
  movements: WorkoutMovementResponse[];
}

export interface WorkoutResponse {
  id: number;
  name: string;
  eventNumber: number;
  divisionId: number;
  divisionName: string;
  description: string | null;
  movementStandards: string | null;
  flowNotes: string | null;
  status: WorkoutStatus;
  releaseAt: string | null;
  scoresRevealed: boolean;
  isFinal: boolean;
  cutTopN: number | null;
  defaultDurationMinutes: number | null;
  estimatedDurationMinutes: number;
  blocks: WorkoutBlockResponse[];
}

export type HeatStatus =
  | 'SCHEDULED'
  | 'WARMUP'
  | 'COUNTDOWN'
  | 'RUNNING'
  | 'PAUSED'
  | 'FINISHED'
  | 'COMPLETED';

export type LaneLiveStatus =
  | 'WAITING'
  | 'ACTIVE'
  | 'FINISHED'
  | 'CAPPED'
  | 'DNS'
  | 'DNF';

export interface HeatTimerState {
  status: HeatStatus;
  countdownSeconds: number;
  timerStartedAt: string | null;
  timerPausedAt: string | null;
  accumulatedPausedMillis: number;
  timerStoppedAt: string | null;
  elapsedMillis: number;
  serverTime: string;
}

export interface HeatLaneResponse {
  id: number;
  laneNumber: number;
  participantId: number | null;
  participantName: string | null;
  bibNumber: number | null;
  boxClub: string | null;
  country: string | null;
  judgeId: number | null;
  judgeName: string | null;
  judgeCode: string | null;
  liveStatus: LaneLiveStatus;
  currentBlockIndex: number;
  currentRound: number;
  currentMovementIndex: number;
  currentReps: number;
  noRepCount: number;
  currentWeight: number | null;
  lastTiebreakSeconds: number | null;
  finishTimeSeconds: number | null;
  liveRank: number | null;
  lastUpdatedAt: string | null;
}

export interface HeatResponse {
  id: number;
  workoutId: number;
  eventNumber: number;
  workoutName: string;
  divisionId: number;
  divisionName: string;
  arenaId: number;
  arenaName: string;
  heatNumber: number;
  name: string;
  scheduledStartTime: string | null;
  durationMinutes: number;
  timer: HeatTimerState;
  lanes: HeatLaneResponse[];
}

export interface LiveLaneUpdateRequest {
  liveStatus?: LaneLiveStatus;
  currentBlockIndex?: number;
  currentRound?: number;
  currentMovementIndex?: number;
  currentReps?: number;
  repDelta?: number;
  noRepDelta?: number;
  noRepCount?: number;
  currentWeight?: number | null;
  tiebreakSeconds?: number | null;
  finishTimeSeconds?: number | null;
  judgeCode?: string | null;
}

export type ScoreOutcome = 'COMPLETED' | 'CAPPED' | 'DNS' | 'DNF' | 'WD' | 'DQ';

export type ScoreStatus =
  | 'IN_PROGRESS'
  | 'SUBMITTED'
  | 'ATHLETE_CONFIRMED'
  | 'VALIDATED'
  | 'UNDER_APPEAL'
  | 'LOCKED';

export interface SubmitScoreRequest {
  participantId: number;
  workoutBlockId: number;
  heatLaneId?: number | null;
  judgeId?: number | null;
  judgeCode?: string | null;
  outcome?: ScoreOutcome;
  timeSeconds?: number | null;
  reps?: number | null;
  numericValue?: number | null;
  tiebreakSeconds?: number | null;
  penaltyReps?: number;
  penaltySeconds?: number;
  noRepCount?: number;
  athleteConfirmed?: boolean;
  athletePin?: string | null;
  notes?: string | null;
  reason?: string | null;
}

export interface ScoreResponse {
  id: number;
  participantId: number;
  participantName: string;
  bibNumber: number | null;
  divisionId: number;
  workoutId: number;
  eventNumber: number;
  workoutName: string;
  workoutBlockId: number;
  scoreLabel: string | null;
  scoreType: ScoreType;
  heatLaneId: number | null;
  judgeId: number | null;
  judgeName: string | null;
  outcome: ScoreOutcome;
  status: ScoreStatus;
  timeSeconds: number | null;
  effectiveTimeSeconds: number | null;
  reps: number | null;
  effectiveReps: number | null;
  numericValue: number | null;
  tiebreakSeconds: number | null;
  penaltyReps: number;
  penaltySeconds: number | null;
  noRepCount: number;
  formattedDisplay: string;
  athleteConfirmed: boolean;
  athleteConfirmedAt: string | null;
  validatedBy: string | null;
  validatedAt: string | null;
  notes: string | null;
  submittedAt: string | null;
  updatedAt: string | null;
}

export interface JudgeNoteRequest {
  workoutId?: number | null;
  heatId?: number | null;
  message: string;
  pinned?: boolean;
  authorName?: string | null;
  judgeCode?: string | null;
}

export interface JudgeNoteResponse {
  id: number;
  judgeId: number | null;
  authorName: string;
  workoutId: number | null;
  workoutName: string | null;
  heatId: number | null;
  heatNumber: number | null;
  message: string;
  pinned: boolean;
  createdAt: string;
}

export interface SwapLanesRequest {
  sourceHeatId: number;
  sourceLaneNumber: number;
  targetHeatId: number;
  targetLaneNumber: number;
}

export interface ApiErrorDto {
  timestamp: string;
  status: number;
  error: string;
  message: string;
  path: string;
  fieldErrors?: Record<string, string> | null;
}
