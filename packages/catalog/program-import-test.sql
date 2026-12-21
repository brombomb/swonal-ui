INSERT INTO programs VALUES ('p','Test plan','','Beginner',1,1,'test',NULL);
INSERT INTO workouts (id,title) VALUES ('w','Press day'),('unused','Unrelated');
INSERT INTO program_workouts VALUES ('p',1,1,1,'slot','w','Press day',120);
INSERT INTO movements (id,name) VALUES ('m','Bench Press'),('other','Push-Up');
INSERT INTO movement_matches VALUES ('m','bench-press','Bench Press','name'),('other','push-up','Push-Up','name');
INSERT INTO workout_sets(workout_id,position,movement_id,reps,prescription_json) VALUES ('w',1,'m',8,'{}'),('unused',1,'other',10,'{}');
