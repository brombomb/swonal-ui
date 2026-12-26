INSERT INTO movements VALUES ('curl','Neutral Curl',1,'Handles',0,0,1,'Keep wrists straight',NULL),('wall','Wall Reach',0,NULL,0,1,1,NULL,NULL);
INSERT INTO movement_matches VALUES ('curl','neutral-curl','Neutral Curl','custom:bicep-curl');
INSERT INTO workout_sets(workout_id,position,movement_id,reps,prescription_json) VALUES ('w',2,'curl',8,'{}'),('w',3,'wall',10,'{}');
