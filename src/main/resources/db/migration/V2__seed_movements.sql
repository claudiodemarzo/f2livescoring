-- =============================================================================
-- F2LiveScoring - Seed standard Functional Fitness / CrossFit movements
-- =============================================================================

INSERT INTO movement (name, category, standard_description, default_unit) VALUES
-- Weightlifting / Barbell
('Deadlift', 'WEIGHTLIFTING', 'Bar starts on floor, hips and knees reach full extension with shoulders behind bar at top.', 'KG'),
('Back Squat', 'WEIGHTLIFTING', 'Hip crease clearly below top of knees at bottom, full hip and knee extension at top.', 'KG'),
('Front Squat', 'WEIGHTLIFTING', 'Barbell in front rack position, hip crease below knees at bottom, full extension at top.', 'KG'),
('Overhead Squat', 'WEIGHTLIFTING', 'Barbell locked out overhead, hip crease below knees at bottom, full extension at top.', 'KG'),
('Thruster', 'WEIGHTLIFTING', 'Front squat directly into an unbroken push press to full lockout overhead.', 'KG'),
('Snatch', 'WEIGHTLIFTING', 'Barbell lifted from floor to overhead lockout in one continuous motion.', 'KG'),
('Power Snatch', 'WEIGHTLIFTING', 'Barbell lifted from floor to overhead lockout without passing below parallel.', 'KG'),
('Hang Power Snatch', 'WEIGHTLIFTING', 'Barbell lifted from above knee/hang position to overhead lockout.', 'KG'),
('Clean', 'WEIGHTLIFTING', 'Barbell lifted from floor to front rack position with full hip extension at top.', 'KG'),
('Power Clean', 'WEIGHTLIFTING', 'Barbell lifted from floor to front rack without passing below parallel.', 'KG'),
('Hang Power Clean', 'WEIGHTLIFTING', 'Barbell lifted from hang position to front rack with full extension at top.', 'KG'),
('Squat Clean', 'WEIGHTLIFTING', 'Barbell lifted from floor, caught in full squat below parallel, stood to full extension.', 'KG'),
('Clean & Jerk', 'WEIGHTLIFTING', 'Barbell lifted from floor to shoulders then driven to full overhead lockout.', 'KG'),
('Strict Press', 'WEIGHTLIFTING', 'Barbell pressed from shoulders to overhead lockout with zero leg drive.', 'KG'),
('Push Press', 'WEIGHTLIFTING', 'Dip and drive barbell from shoulders to full overhead lockout without re-bending knees.', 'KG'),
('Push Jerk', 'WEIGHTLIFTING', 'Dip, drive, and receive barbell overhead with knees bent, then stand to full extension.', 'KG'),
('Split Jerk', 'WEIGHTLIFTING', 'Drive barbell overhead receiving in split stance, then bring feet together under control.', 'KG'),
('Shoulder to Overhead', 'WEIGHTLIFTING', 'Any strict press, push press, push jerk, or split jerk from shoulders to full lockout.', 'KG'),
('Sumo Deadlift High Pull', 'WEIGHTLIFTING', 'Wide stance deadlift pulled until bar reaches below chin.', 'KG'),
('Overhead Walking Lunge', 'WEIGHTLIFTING', 'Trailing knee touches floor each step while load stays locked out overhead.', 'METERS'),

-- Dumbbell & Kettlebell
('Dumbbell Snatch', 'WEIGHTLIFTING', 'Alternating single-arm dumbbell lifted from floor (both heads touch) to overhead lockout.', 'KG'),
('Dumbbell Clean & Jerk', 'WEIGHTLIFTING', 'Dumbbell lifted from floor to shoulder then overhead lockout.', 'KG'),
('Dumbbell Thruster', 'WEIGHTLIFTING', 'Double dumbbell front squat directly into overhead lockout.', 'KG'),
('Dumbbell Box Step-Over', 'WEIGHTLIFTING', 'Holding dumbbells at sides, step onto and over box with both feet touching top.', 'KG'),
('Devil Press', 'WEIGHTLIFTING', 'Chest-to-floor burpee with hands on dumbbells followed by double dumbbell snatch to overhead.', 'KG'),
('Kettlebell Swing', 'WEIGHTLIFTING', 'Kettlebell swung to eye level (Russian) or overhead (American) with full hip extension.', 'KG'),
('Kettlebell Goblet Squat', 'WEIGHTLIFTING', 'Kettlebell held at chest, squat below parallel and stand to full extension.', 'KG'),

-- Gymnastics
('Pull-Up', 'GYMNASTICS', 'Start at full arm extension, chin clearly breaks horizontal plane of pull-up bar.', 'REPS'),
('Chest-to-Bar Pull-Up', 'GYMNASTICS', 'Start at full arm extension, chest physically contacts bar below collarbone.', 'REPS'),
('Bar Muscle-Up', 'GYMNASTICS', 'From full hang on pull-up bar, pass through dip to full elbow lockout above bar.', 'REPS'),
('Ring Muscle-Up', 'GYMNASTICS', 'From full hang on rings, pass through dip to full elbow lockout above rings.', 'REPS'),
('Toes-to-Bar', 'GYMNASTICS', 'Both feet touch pull-up bar simultaneously between hands, heels pass behind vertical plane at bottom.', 'REPS'),
('Hanging Knee Raise', 'GYMNASTICS', 'From full hang, raise knees clearly above hip crease.', 'REPS'),
('Handstand Push-Up', 'GYMNASTICS', 'Start and finish locked out in handstand against wall, head touches floor at bottom.', 'REPS'),
('Strict Handstand Push-Up', 'GYMNASTICS', 'Handstand push-up performed without kipping.', 'REPS'),
('Handstand Walk', 'GYMNASTICS', 'Walk on hands crossing designated distance segments without feet touching ground.', 'METERS'),
('Wall Walk', 'GYMNASTICS', 'Start chest on floor, walk hands back to tape line near wall and return with control.', 'REPS'),
('Rope Climb', 'GYMNASTICS', 'Ascend rope and touch designated height target with hand, controlled descent.', 'REPS'),
('Legless Rope Climb', 'GYMNASTICS', 'Ascend rope using arms only without wrapping legs around rope.', 'REPS'),
('Ring Dip', 'GYMNASTICS', 'Shoulder below elbow at bottom, full arm lockout at top on gymnastic rings.', 'REPS'),
('Push-Up', 'GYMNASTICS', 'Chest and thighs touch floor simultaneously, press to full elbow lockout with rigid body.', 'REPS'),
('Air Squat', 'GYMNASTICS', 'Hip crease below knee at bottom, full hip and knee extension at top.', 'REPS'),
('Pistol Squat', 'GYMNASTICS', 'Single-leg squat below parallel while non-working leg stays off floor in front.', 'REPS'),
('GHD Sit-Up', 'GYMNASTICS', 'Touch floor/pad behind head and return to touch foot pads at top.', 'REPS'),
('Burpee', 'GYMNASTICS', 'Chest and thighs touch floor, jump and clap overhead with hips open.', 'REPS'),
('Bar-Facing Burpee', 'GYMNASTICS', 'Burpee perpendicular to barbell followed by two-foot jump over the bar.', 'REPS'),
('Burpee Box Jump Over', 'GYMNASTICS', 'Chest-to-floor burpee followed by jumping onto/over the box to the opposite side.', 'REPS'),
('Box Jump', 'GYMNASTICS', 'Two-foot takeoff onto box, finish with full hip and knee extension on top.', 'REPS'),
('Box Jump Over', 'GYMNASTICS', 'Jump onto or over box finishing on opposite side; full hip extension on top not required.', 'REPS'),

-- Monostructural / Ergs
('Row', 'MONOSTRUCTURAL', 'Concept2 Rowing Ergometer measured in calories or meters.', 'CALORIES'),
('SkiErg', 'MONOSTRUCTURAL', 'Concept2 SkiErg measured in calories or meters.', 'CALORIES'),
('Assault Bike', 'MONOSTRUCTURAL', 'Air bike measured in calories or distance.', 'CALORIES'),
('BikeErg', 'MONOSTRUCTURAL', 'Concept2 BikeErg measured in meters, calories, or watts.', 'METERS'),
('Run', 'MONOSTRUCTURAL', 'Running distance on track, road, or AirRunner.', 'METERS'),
('Shuttle Run', 'MONOSTRUCTURAL', 'Out-and-back shuttle segments touching line at each turnaround.', 'METERS'),
('Double Under', 'MONOSTRUCTURAL', 'Jump rope passes completely under feet twice per single jump.', 'REPS'),
('Single Under', 'MONOSTRUCTURAL', 'Jump rope passes completely under feet once per jump.', 'REPS'),

-- Odd Objects / Team Implements
('Wall Ball', 'ODD_OBJECT', 'Squat below parallel holding medicine ball, throw to hit or exceed target height.', 'KG'),
('Sandbag Clean', 'ODD_OBJECT', 'Lift sandbag from floor over shoulder or into front carry with full hip extension.', 'KG'),
('Sandbag Carry', 'ODD_OBJECT', 'Carry sandbag across designated distance without dropping outside zones.', 'METERS'),
('Sled Push', 'ODD_OBJECT', 'Push weighted sled until entire sled crosses finish line.', 'METERS'),
('Sled Pull', 'ODD_OBJECT', 'Pull weighted sled across finish line via harness or rope.', 'METERS'),
('Farmers Carry', 'ODD_OBJECT', 'Carry heavy implements in each hand across designated distance.', 'METERS'),
('Worm Clean & Jerk', 'ODD_OBJECT', 'Synchronized team clean and jerk using competition worm.', 'REPS'),
('Worm Thruster', 'ODD_OBJECT', 'Synchronized team thruster using competition worm.', 'REPS');
