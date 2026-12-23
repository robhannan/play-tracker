PRAGMA user_version = 19;
BEGIN TRANSACTION;
CREATE TABLE ach_dates (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, status TEXT NOT NULL,
              first_unlock TEXT, last_unlock TEXT, unlock_days INTEGER NOT NULL DEFAULT 0,
              fetched_at TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            );
CREATE TABLE ach_items (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, ach_id TEXT NOT NULL,
              name TEXT NOT NULL, description TEXT,
              earned INTEGER NOT NULL DEFAULT 0, earned_at TEXT, rarity REAL, hidden INTEGER NOT NULL DEFAULT 0,
              grp TEXT, fetched_at TEXT NOT NULL, icon TEXT, icon_locked TEXT,
              PRIMARY KEY (source, source_game_id, ach_id)
            ) WITHOUT ROWID;
INSERT INTO "ach_items" VALUES('steam','480','ACH_FIRST_STEPS','First Steps','Complete the tutorial.',1,'2023-11-14T22:15:00Z',NULL,0,NULL,'2026-12-18T20:00:10Z',NULL,NULL);
INSERT INTO "ach_items" VALUES('steam','480','ACH_HARD','Hard Hero','Finish the campaign on Hard.',0,NULL,NULL,0,NULL,'2026-12-18T20:00:10Z',NULL,NULL);
INSERT INTO "ach_items" VALUES('steam','480','ACH_SECRET','Secret Thing',NULL,0,NULL,NULL,1,NULL,'2026-12-18T20:00:10Z',NULL,NULL);
INSERT INTO "ach_items" VALUES('steam','480','ACH_STORY_END','The End','Complete the campaign.',1,'2023-11-20T17:06:40Z',NULL,0,NULL,'2026-12-18T20:00:10Z',NULL,NULL);
INSERT INTO "ach_items" VALUES('steam','900008','CROWNED','Crowned','Complete the story.',1,'2026-12-12T21:40:00Z',41.5,0,NULL,'2026-12-18T20:00:10Z',NULL,NULL);
INSERT INTO "ach_items" VALUES('steam','900008','EVERY_SECRET','Every Secret','Find every hidden letter.',0,NULL,3.1,0,NULL,'2026-12-18T20:00:10Z',NULL,NULL);
INSERT INTO "ach_items" VALUES('steam','900008','FIRST_STEPS','First Steps','Finish the prologue.',1,'2026-12-05T20:10:00Z',91.2,0,NULL,'2026-12-18T20:00:10Z',NULL,NULL);
INSERT INTO "ach_items" VALUES('steam','900008','LONG_ROAD','The Long Road','Reach the capital.',1,'2026-12-06T21:00:00Z',64.0,0,NULL,'2026-12-18T20:00:10Z',NULL,NULL);
CREATE TABLE achievements (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, total INTEGER, points_earned INTEGER, points_total INTEGER,
              completed INTEGER NOT NULL DEFAULT 0, last_unlock TEXT, detail_json TEXT,
              fetched_at TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ok',
              PRIMARY KEY (source, source_game_id)
            );
INSERT INTO "achievements" VALUES('steam','480',2,4,NULL,NULL,0,'2023-11-20T17:06:40Z',NULL,'2026-12-18T20:00:10Z','ok');
INSERT INTO "achievements" VALUES('steam','900008',3,4,NULL,NULL,0,'2026-12-12T21:40:00Z',NULL,'2026-12-18T20:00:10Z','ok');
CREATE TABLE android_icons (package TEXT PRIMARY KEY, png BLOB NOT NULL) WITHOUT ROWID;
CREATE TABLE "art" (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, role TEXT NOT NULL,
              origin TEXT NOT NULL DEFAULT 'platform',
              url TEXT NOT NULL DEFAULT '', shape TEXT NOT NULL DEFAULT 'square', w INTEGER, h INTEGER,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT, full_url TEXT,
              PRIMARY KEY (source, source_game_id, role, origin)
            );
INSERT INTO "art" VALUES('steam','480','poster','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/480/library_600x900.jpg','portrait',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','480','backdrop','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/480/header.jpg','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','480','logo','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/480/logo.png','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900001','poster','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900001/library_600x900.jpg','portrait',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900001','backdrop','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900001/header.jpg','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900001','logo','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900001/logo.png','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900004','poster','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900004/library_600x900.jpg','portrait',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900004','backdrop','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900004/header.jpg','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900004','logo','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900004/logo.png','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900005','poster','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900005/library_600x900.jpg','portrait',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900005','backdrop','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900005/header.jpg','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900005','logo','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900005/logo.png','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900008','poster','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900008/library_600x900.jpg','portrait',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900008','backdrop','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900008/header.jpg','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
INSERT INTO "art" VALUES('steam','900008','logo','platform','https://cdn.cloudflare.steamstatic.com/steam/apps/900008/logo.png','landscape',NULL,NULL,'ok',0,NULL,NULL,NULL);
CREATE TABLE game_aliases (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, game_id INTEGER NOT NULL,
              how TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            );
INSERT INTO "game_aliases" VALUES('android','com.example.puzzlebox',12,'exact');
INSERT INTO "game_aliases" VALUES('import:play-activity','title:pebble-post',3,'exact');
INSERT INTO "game_aliases" VALUES('import:play-activity','title:tide-pool-tales',4,'exact');
INSERT INTO "game_aliases" VALUES('import:psn-gdpr','title:starfall-odyssey',2,'name');
INSERT INTO "game_aliases" VALUES('mac','com.example.lighthouse',10,'exact');
INSERT INTO "game_aliases" VALUES('nintendo','0100900000000004',11,'user');
INSERT INTO "game_aliases" VALUES('psn','CUSA90002_00',1,'user');
INSERT INTO "game_aliases" VALUES('psn','PPSA90001_00',2,'exact');
INSERT INTO "game_aliases" VALUES('psn','PPSA90005_00',6,'exact');
INSERT INTO "game_aliases" VALUES('steam','480',7,'exact');
INSERT INTO "game_aliases" VALUES('steam','900001',2,'name');
INSERT INTO "game_aliases" VALUES('steam','900004',5,'exact');
INSERT INTO "game_aliases" VALUES('steam','900005',6,'name');
INSERT INTO "game_aliases" VALUES('steam','900008',8,'exact');
INSERT INTO "game_aliases" VALUES('xbox','9000003',1,'user');
INSERT INTO "game_aliases" VALUES('xbox','9000006',9,'exact');
CREATE TABLE games (id INTEGER PRIMARY KEY, name TEXT NOT NULL);
INSERT INTO "games" VALUES(1,'Lantern Keep');
INSERT INTO "games" VALUES(2,'STARFALL ODYSSEY™');
INSERT INTO "games" VALUES(3,'Pebble Post');
INSERT INTO "games" VALUES(4,'Tide Pool Tales');
INSERT INTO "games" VALUES(5,'Ember Trail');
INSERT INTO "games" VALUES(6,'Moss Garden');
INSERT INTO "games" VALUES(7,'Example Quest');
INSERT INTO "games" VALUES(8,'Paper Crown');
INSERT INTO "games" VALUES(9,'Iron Harbor');
INSERT INTO "games" VALUES(10,'Lighthouse Shift');
INSERT INTO "games" VALUES(11,'Ember Trail');
INSERT INTO "games" VALUES(12,'Puzzle Box');
CREATE TABLE igdb_game (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              igdb_id INTEGER, name TEXT, how TEXT,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id)
            );
CREATE TABLE igdb_meta (
              id INTEGER PRIMARY KEY, json TEXT NOT NULL, fetched_at TEXT NOT NULL,
              genres TEXT, released TEXT
            , cover_id TEXT);
CREATE TABLE lifetime_totals (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, minutes INTEGER, first_played TEXT, as_of TEXT NOT NULL, at_least INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY (game_id, platform)
            );
INSERT INTO "lifetime_totals" VALUES(1,'ps4',1500,NULL,'2026-11-25T19:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(1,'xbox',45,NULL,'2026-12-12T20:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(2,'deck',120,NULL,'2026-12-01T12:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(2,'ps5',600,NULL,'2026-11-30T20:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(3,'switch',NULL,NULL,'2026-12-01T12:00:00Z',1);
INSERT INTO "lifetime_totals" VALUES(4,'switch',720,NULL,'2026-12-01T12:00:00Z',1);
INSERT INTO "lifetime_totals" VALUES(5,'steam',300,NULL,'2026-12-02T12:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(6,'ps5',200,NULL,'2026-12-03T19:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(6,'steam',60,NULL,'2026-12-04T12:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(7,'steam',240,NULL,'2026-12-05T12:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(8,'steam',400,NULL,'2026-12-06T12:00:00Z',0);
INSERT INTO "lifetime_totals" VALUES(9,'xbox',NULL,NULL,'2026-12-10T21:00:00Z',0);
CREATE TABLE observations (
              id          INTEGER PRIMARY KEY,
              source      TEXT NOT NULL,
              kind        TEXT NOT NULL,
              observed_at TEXT NOT NULL,
              source_game_id TEXT,
              title       TEXT,
              platform    TEXT,
              payload     TEXT NOT NULL,
              dedupe_key  TEXT UNIQUE
            );
INSERT INTO "observations" VALUES(1,'psn','total','2026-11-30T20:00:00Z','PPSA90001_00','Starfall Odyssey','ps5','{"concept_id":90001,"minutes":600,"last_played":"2026-11-30T19:30:00Z","first_played":null,"category":"ps5_native_game","play_count":12}','golden:1');
INSERT INTO "observations" VALUES(2,'psn','total','2026-12-14T22:00:00Z','PPSA90001_00','Starfall Odyssey','ps5','{"concept_id":90001,"minutes":690,"last_played":"2026-12-14T21:40:00Z","first_played":null,"category":"ps5_native_game","play_count":14}','golden:2');
INSERT INTO "observations" VALUES(3,'psn','total','2026-12-16T21:00:00Z','PPSA90001_00','Starfall Odyssey','ps5','{"concept_id":90001,"minutes":735,"last_played":"2026-12-16T20:50:00Z","first_played":null,"category":"ps5_native_game","play_count":15}','golden:3');
INSERT INTO "observations" VALUES(4,'import:psn-gdpr','daily','2026-12-01T12:00:00Z','title:starfall-odyssey','STARFALL ODYSSEY','ps','{"date":"2026-11-20","minutes":95}','golden:4');
INSERT INTO "observations" VALUES(5,'import:psn-gdpr','daily','2026-12-01T12:00:00Z','title:starfall-odyssey','STARFALL ODYSSEY','ps','{"date":"2026-11-22","minutes":130}','golden:5');
INSERT INTO "observations" VALUES(6,'steam','total','2026-12-01T12:00:00Z','900001','STARFALL ODYSSEY™','deck','{"minutes":120,"last_played":"2026-11-28T18:00:00Z","first_played":null}','golden:6');
INSERT INTO "observations" VALUES(7,'steam','total','2026-12-15T23:00:00Z','900001','STARFALL ODYSSEY™','deck','{"minutes":180,"last_played":"2026-12-15T22:30:00Z","first_played":null}','golden:7');
INSERT INTO "observations" VALUES(8,'psn','total','2026-11-25T19:00:00Z','CUSA90002_00','Lantern Keep','ps4','{"concept_id":90002,"minutes":1500,"last_played":"2026-11-24T21:00:00Z","first_played":null,"category":"ps4_game","play_count":40}','golden:8');
INSERT INTO "observations" VALUES(9,'psn','total','2026-12-09T22:00:00Z','CUSA90002_00','Lantern Keep','ps4','{"concept_id":90002,"minutes":1560,"last_played":"2026-12-09T21:30:00Z","first_played":null,"category":"ps4_game","play_count":41}','golden:9');
INSERT INTO "observations" VALUES(10,'xbox','total','2026-12-12T20:00:00Z','9000003','Lantern Keep Remastered','xbox','{"minutes":45,"last_played":"2026-12-12T19:45:00Z","first_played":null}','golden:10');
INSERT INTO "observations" VALUES(11,'steam','total','2026-12-02T12:00:00Z','900004','Ember Trail','steam','{"minutes":300,"last_played":"2026-12-01T20:00:00Z","first_played":null}','golden:11');
INSERT INTO "observations" VALUES(12,'steam','total','2026-12-17T23:00:00Z','900004','Ember Trail','steam','{"minutes":370,"last_played":"2026-12-17T22:10:00Z","first_played":null}','golden:12');
INSERT INTO "observations" VALUES(13,'nintendo','daily','2026-12-15T23:00:00Z','0100900000000004','Ember Trail','switch2','{"date":"2026-12-15","minutes":50}','golden:13');
INSERT INTO "observations" VALUES(14,'nintendo','daily','2026-12-18T20:00:00Z','0100900000000004','Ember Trail','switch2','{"date":"2026-12-18","minutes":35}','golden:14');
INSERT INTO "observations" VALUES(15,'psn','total','2026-12-03T19:00:00Z','PPSA90005_00','Moss Garden','ps5','{"concept_id":90005,"minutes":200,"last_played":"2026-12-03T18:30:00Z","first_played":null,"category":"ps5_native_game","play_count":5}','golden:15');
INSERT INTO "observations" VALUES(16,'steam','total','2026-12-04T12:00:00Z','900005','Moss Garden','steam','{"minutes":60,"last_played":"2026-12-04T11:00:00Z","first_played":null}','golden:16');
INSERT INTO "observations" VALUES(17,'steam','total','2026-12-11T22:00:00Z','900005','Moss Garden','steam','{"minutes":95,"last_played":"2026-12-11T21:20:00Z","first_played":null}','golden:17');
INSERT INTO "observations" VALUES(18,'xbox','total','2026-12-10T21:00:00Z','9000006','Iron Harbor','xbox','{"minutes":null,"last_played":"2026-12-10T20:00:00Z","first_played":null}','golden:18');
INSERT INTO "observations" VALUES(19,'xbox','total','2026-12-17T21:00:00Z','9000006','Iron Harbor','xbox','{"minutes":null,"last_played":"2026-12-17T20:30:00Z","first_played":null}','golden:19');
INSERT INTO "observations" VALUES(20,'import:play-activity','total','2026-12-01T12:00:00Z','title:tide-pool-tales','Tide Pool Tales','switch','{"minutes":720,"last_played":null,"first_played":null,"at_least":true}','golden:20');
INSERT INTO "observations" VALUES(21,'import:play-activity','total','2026-12-01T12:00:00Z','title:pebble-post','Pebble Post','switch','{"minutes":null,"last_played":null,"first_played":null,"at_least":true}','golden:21');
INSERT INTO "observations" VALUES(22,'mac','session','2026-12-15T20:30:00Z','com.example.lighthouse','Lighthouse Shift','mac','{"start":"2026-12-15T19:00:00Z","end":"2026-12-15T20:30:00Z"}','golden:22');
INSERT INTO "observations" VALUES(23,'mac','session','2026-12-17T18:45:00Z','com.example.lighthouse','Lighthouse Shift','mac','{"start":"2026-12-17T18:00:00Z","end":"2026-12-17T18:45:00Z"}','golden:23');
INSERT INTO "observations" VALUES(24,'mac','session','2026-12-18T20:30:00Z','com.example.lighthouse','Lighthouse Shift','mac','{"start":"2026-12-18T20:30:00Z","end":null}','golden:24');
INSERT INTO "observations" VALUES(25,'android','session','2026-12-16T08:20:00Z','com.example.puzzlebox','Puzzle Box','android','{"start":"2026-12-16T08:00:00Z","end":"2026-12-16T08:20:00Z"}','golden:25');
INSERT INTO "observations" VALUES(26,'android','session','2026-12-18T00:25:00Z','com.example.puzzlebox','Puzzle Box','android','{"start":"2026-12-17T23:50:00Z","end":"2026-12-18T00:25:00Z"}','golden:26');
INSERT INTO "observations" VALUES(27,'steam','total','2026-12-05T12:00:00Z','480','Example Quest','steam','{"minutes":240,"last_played":"2026-12-04T20:00:00Z","first_played":null}','golden:27');
INSERT INTO "observations" VALUES(28,'steam','total','2026-12-13T22:00:00Z','480','Example Quest','steam','{"minutes":330,"last_played":"2026-12-13T21:30:00Z","first_played":null}','golden:28');
INSERT INTO "observations" VALUES(29,'steam','total','2026-12-06T12:00:00Z','900008','Paper Crown','steam','{"minutes":400,"last_played":"2026-12-05T21:00:00Z","first_played":null}','golden:29');
INSERT INTO "observations" VALUES(30,'steam','total','2026-12-12T23:00:00Z','900008','Paper Crown','steam','{"minutes":520,"last_played":"2026-12-12T22:00:00Z","first_played":null}','golden:30');
INSERT INTO "observations" VALUES(31,'psn','total','2026-12-07T19:00:00Z','CUSA90010_00','Demo Disc','ps4','{"concept_id":90010,"minutes":15,"last_played":"2026-12-07T18:45:00Z","first_played":null,"category":"ps4_game","play_count":1}','golden:31');
INSERT INTO "observations" VALUES(32,'manual','alias','2026-12-10T08:00:00Z',NULL,NULL,NULL,'{"a":{"source_game_id":"CUSA90002_00","source":"psn"},"b":{"source_game_id":"9000003","source":"xbox"},"action":"merge"}','golden:32');
INSERT INTO "observations" VALUES(33,'manual','alias','2026-12-10T08:00:01Z',NULL,NULL,NULL,'{"a":{"source_game_id":"0100900000000004","source":"nintendo"},"action":"split"}','golden:33');
INSERT INTO "observations" VALUES(34,'manual','alias','2026-12-10T08:00:02Z',NULL,NULL,NULL,'{"a":{"source_game_id":"900005","source":"steam"},"action":"split"}','golden:34');
INSERT INTO "observations" VALUES(35,'manual','alias','2026-12-10T08:00:03Z',NULL,NULL,NULL,'{"a":{"source_game_id":"900005","source":"steam"},"action":"reset"}','golden:35');
INSERT INTO "observations" VALUES(36,'manual','alias','2026-12-10T08:00:04Z',NULL,NULL,NULL,'{"a":{"source_game_id":"900001","source":"steam"},"action":"primary"}','golden:36');
INSERT INTO "observations" VALUES(37,'manual','visibility','2026-12-10T08:00:05Z',NULL,'Demo Disc',NULL,'{"hidden":true,"keys":[{"source_game_id":"CUSA90010_00","source":"psn"}]}','golden:37');
INSERT INTO "observations" VALUES(38,'manual','story','2026-12-10T08:00:06Z',NULL,NULL,NULL,'{"date":"2026-12-09","game":{"source_game_id":"CUSA90002_00","source":"psn"},"action":"finished"}','golden:38');
INSERT INTO "observations" VALUES(39,'manual','want','2026-12-18T21:00:00Z',NULL,NULL,NULL,'{"add":true,"igdbId":42,"title":"Harbour Lights"}','want:fixture-want');
INSERT INTO "observations" VALUES(40,'manual','played','2026-12-18T21:00:00Z',NULL,NULL,NULL,'{"igdbId":43,"title":"Lunar Field","played":true,"platforms":[8]}','played:fixture-played');
CREATE TABLE play_days (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, date TEXT NOT NULL,
              minutes INTEGER NOT NULL,
              minutes_known INTEGER NOT NULL,
              basis TEXT NOT NULL,
              PRIMARY KEY (game_id, platform, date)
            );
INSERT INTO "play_days" VALUES(1,'ps4','2026-11-25',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-11-26',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-11-27',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-11-28',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-11-29',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-11-30',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-01',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-02',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-03',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-04',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-05',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-06',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-07',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-08',4,1,'delta');
INSERT INTO "play_days" VALUES(1,'ps4','2026-12-09',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-01',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-02',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-03',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-04',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-05',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-06',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-07',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-08',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-09',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-10',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-11',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-12',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-13',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-14',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'deck','2026-12-15',4,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-11-20',95,1,'import');
INSERT INTO "play_days" VALUES(2,'ps5','2026-11-22',130,1,'import');
INSERT INTO "play_days" VALUES(2,'ps5','2026-11-30',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-01',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-02',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-03',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-04',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-05',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-06',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-07',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-08',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-09',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-10',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-11',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-12',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-13',6,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-14',21,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-15',15,1,'delta');
INSERT INTO "play_days" VALUES(2,'ps5','2026-12-16',15,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-02',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-03',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-04',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-05',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-06',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-07',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-08',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-09',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-10',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-11',4,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-12',5,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-13',5,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-14',5,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-15',5,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-16',5,1,'delta');
INSERT INTO "play_days" VALUES(5,'steam','2026-12-17',5,1,'delta');
INSERT INTO "play_days" VALUES(6,'steam','2026-12-04',4,1,'delta');
INSERT INTO "play_days" VALUES(6,'steam','2026-12-05',4,1,'delta');
INSERT INTO "play_days" VALUES(6,'steam','2026-12-06',4,1,'delta');
INSERT INTO "play_days" VALUES(6,'steam','2026-12-07',4,1,'delta');
INSERT INTO "play_days" VALUES(6,'steam','2026-12-08',4,1,'delta');
INSERT INTO "play_days" VALUES(6,'steam','2026-12-09',5,1,'delta');
INSERT INTO "play_days" VALUES(6,'steam','2026-12-10',5,1,'delta');
INSERT INTO "play_days" VALUES(6,'steam','2026-12-11',5,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-05',10,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-06',10,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-07',10,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-08',10,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-09',10,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-10',10,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-11',10,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-12',10,1,'delta');
INSERT INTO "play_days" VALUES(7,'steam','2026-12-13',10,1,'delta');
INSERT INTO "play_days" VALUES(8,'steam','2026-12-06',17,1,'delta');
INSERT INTO "play_days" VALUES(8,'steam','2026-12-07',17,1,'delta');
INSERT INTO "play_days" VALUES(8,'steam','2026-12-08',17,1,'delta');
INSERT INTO "play_days" VALUES(8,'steam','2026-12-09',17,1,'delta');
INSERT INTO "play_days" VALUES(8,'steam','2026-12-10',17,1,'delta');
INSERT INTO "play_days" VALUES(8,'steam','2026-12-11',17,1,'delta');
INSERT INTO "play_days" VALUES(8,'steam','2026-12-12',18,1,'delta');
INSERT INTO "play_days" VALUES(9,'xbox','2026-12-17',0,0,'delta');
INSERT INTO "play_days" VALUES(10,'mac','2026-12-15',90,1,'sessions');
INSERT INTO "play_days" VALUES(10,'mac','2026-12-17',45,1,'sessions');
INSERT INTO "play_days" VALUES(11,'switch2','2026-12-15',50,1,'daily');
INSERT INTO "play_days" VALUES(11,'switch2','2026-12-18',35,1,'daily');
INSERT INTO "play_days" VALUES(12,'android','2026-12-16',20,1,'sessions');
INSERT INTO "play_days" VALUES(12,'android','2026-12-17',35,1,'sessions');
CREATE TABLE runs (source TEXT NOT NULL, started_at TEXT NOT NULL, finished_at TEXT, ok INTEGER NOT NULL,
                               error TEXT, count INTEGER, cpu_ms INTEGER, rx_bytes INTEGER, tx_bytes INTEGER);
INSERT INTO "runs" VALUES('steam','2026-12-18T20:00:02Z','2026-12-18T20:00:04Z',1,NULL,3,120,NULL,NULL);
INSERT INTO "runs" VALUES('psn','2026-12-18T20:00:04Z','2026-12-18T20:00:07Z',1,NULL,0,210,NULL,NULL);
INSERT INTO "runs" VALUES('xbox','2026-12-18T20:00:07Z','2026-12-18T20:00:15Z',1,NULL,1,340,NULL,NULL);
INSERT INTO "runs" VALUES('nintendo','2026-12-18T20:00:15Z','2026-12-18T20:00:16Z',0,'nintendo sign-in expired: sign in again in Settings',NULL,40,NULL,NULL);
INSERT INTO "runs" VALUES('derive','2026-12-18T20:00:16Z','2026-12-18T20:00:17Z',1,NULL,20,90,NULL,NULL);
CREATE TABLE sessions (
              id INTEGER PRIMARY KEY, game_id INTEGER, platform TEXT NOT NULL, start TEXT NOT NULL, end TEXT,
              basis TEXT NOT NULL
            );
INSERT INTO "sessions" VALUES(1,10,'mac','2026-12-15T19:00:00Z','2026-12-15T20:30:00Z','exact');
INSERT INTO "sessions" VALUES(2,10,'mac','2026-12-17T18:00:00Z','2026-12-17T18:45:00Z','exact');
INSERT INTO "sessions" VALUES(3,12,'android','2026-12-16T08:00:00Z','2026-12-16T08:20:00Z','exact');
INSERT INTO "sessions" VALUES(4,12,'android','2026-12-17T23:50:00Z','2026-12-18T00:25:00Z','exact');
CREATE TABLE sgdb_game (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              sgdb_id INTEGER, name TEXT, how TEXT,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id)
            );
CREATE TABLE source_state (source TEXT PRIMARY KEY, state TEXT NOT NULL);
INSERT INTO "source_state" VALUES('derive','{"sig":"v2:37:37"}');
INSERT INTO "source_state" VALUES('discover','{"feeds":{"gems":{"day":"2026-12-18","items":[{"g":["Adventure"],"urc":50,"n":"Lantern Keep","shot":"sc1001","platforms":[6,48],"cover":"co1001","r":1588550400,"s":"Climb the keep.","t":["Fantasy"],"dev":["Harbor Works"],"u":"https://www.igdb.com/games/lantern-keep","v":3,"sim":[[1007,"Moss Garden: Spring",0,"co1007"],[1004,"Quiet Gem",1547510400]],"id":1001,"ur":85},{"g":["Puzzle"],"urc":12,"n":"Night <Owl> & \"Friends\"","shot":"sc1002","platforms":[6],"cover":"co1002","ar":81,"r":1796860800,"s":"<b>Not bold<\/b> & \"quoted\"","dev":["Owl & Co <Games>"],"u":"https://www.igdb.com/games/night-owl","v":3,"id":1002,"ur":79},{"cover":"co1003","r":1801440000,"rd":[[167,1801440000],[48,1803859200]],"s":"Soon.","dev":["Harbor Works"],"v":3,"g":["Shooter"],"id":1003,"n":"Starfall Echo 星 🚀","platforms":[167,48]},{"cover":"co1004","r":1547510400,"s":"A small gem.","v":3,"sim":[[1007,"Moss Garden: Spring"]],"g":["Adventure","Indie"],"urc":40,"id":1004,"ur":88,"n":"Quiet Gem","shot":"sc1004","platforms":[130,6]},{"cover":"co1005","r":1693526400,"v":3,"urc":300,"id":1005,"fr":["Lights"],"ur":70,"n":"Harbour Lights","platforms":[6,130]},{"cover":"co1006","r":1614729600,"v":3,"id":1006,"fr":["Lunar"],"n":"Lunar Field","platforms":[48]},{"cover":"co1007","r":1649030400,"v":3,"id":1007,"n":"Moss Garden: Spring","platforms":[6]},{"r":1528243200,"v":3,"id":1008,"n":"Paper Crown","platforms":[6,14]},{"cover":"co1009","r":1714780800,"v":3,"id":1009,"n":"Lantern Keep","platforms":[130]}]},"popular":{"day":"2026-12-18","items":[{"g":["Adventure"],"urc":50,"n":"Lantern Keep","shot":"sc1001","platforms":[6,48],"cover":"co1001","r":1588550400,"s":"Climb the keep.","t":["Fantasy"],"dev":["Harbor Works"],"u":"https://www.igdb.com/games/lantern-keep","v":3,"sim":[[1007,"Moss Garden: Spring",0,"co1007"],[1004,"Quiet Gem",1547510400]],"id":1001,"ur":85},{"g":["Puzzle"],"urc":12,"n":"Night <Owl> & \"Friends\"","shot":"sc1002","platforms":[6],"cover":"co1002","ar":81,"r":1796860800,"s":"<b>Not bold<\/b> & \"quoted\"","dev":["Owl & Co <Games>"],"u":"https://www.igdb.com/games/night-owl","v":3,"id":1002,"ur":79},{"cover":"co1003","r":1801440000,"rd":[[167,1801440000],[48,1803859200]],"s":"Soon.","dev":["Harbor Works"],"v":3,"g":["Shooter"],"id":1003,"n":"Starfall Echo 星 🚀","platforms":[167,48]},{"cover":"co1004","r":1547510400,"s":"A small gem.","v":3,"sim":[[1007,"Moss Garden: Spring"]],"g":["Adventure","Indie"],"urc":40,"id":1004,"ur":88,"n":"Quiet Gem","shot":"sc1004","platforms":[130,6]},{"cover":"co1005","r":1693526400,"v":3,"urc":300,"id":1005,"fr":["Lights"],"ur":70,"n":"Harbour Lights","platforms":[6,130]},{"cover":"co1006","r":1614729600,"v":3,"id":1006,"fr":["Lunar"],"n":"Lunar Field","platforms":[48]},{"cover":"co1007","r":1649030400,"v":3,"id":1007,"n":"Moss Garden: Spring","platforms":[6]},{"r":1528243200,"v":3,"id":1008,"n":"Paper Crown","platforms":[6,14]},{"cover":"co1009","r":1714780800,"v":3,"id":1009,"n":"Lantern Keep","platforms":[130]}]},"recent":{"day":"2026-12-18","items":[{"g":["Adventure"],"urc":50,"n":"Lantern Keep","shot":"sc1001","platforms":[6,48],"cover":"co1001","r":1588550400,"s":"Climb the keep.","t":["Fantasy"],"dev":["Harbor Works"],"u":"https://www.igdb.com/games/lantern-keep","v":3,"sim":[[1007,"Moss Garden: Spring",0,"co1007"],[1004,"Quiet Gem",1547510400]],"id":1001,"ur":85},{"g":["Puzzle"],"urc":12,"n":"Night <Owl> & \"Friends\"","shot":"sc1002","platforms":[6],"cover":"co1002","ar":81,"r":1796860800,"s":"<b>Not bold<\/b> & \"quoted\"","dev":["Owl & Co <Games>"],"u":"https://www.igdb.com/games/night-owl","v":3,"id":1002,"ur":79},{"cover":"co1003","r":1801440000,"rd":[[167,1801440000],[48,1803859200]],"s":"Soon.","dev":["Harbor Works"],"v":3,"g":["Shooter"],"id":1003,"n":"Starfall Echo 星 🚀","platforms":[167,48]},{"cover":"co1004","r":1547510400,"s":"A small gem.","v":3,"sim":[[1007,"Moss Garden: Spring"]],"g":["Adventure","Indie"],"urc":40,"id":1004,"ur":88,"n":"Quiet Gem","shot":"sc1004","platforms":[130,6]},{"cover":"co1005","r":1693526400,"v":3,"urc":300,"id":1005,"fr":["Lights"],"ur":70,"n":"Harbour Lights","platforms":[6,130]},{"cover":"co1006","r":1614729600,"v":3,"id":1006,"fr":["Lunar"],"n":"Lunar Field","platforms":[48]},{"cover":"co1007","r":1649030400,"v":3,"id":1007,"n":"Moss Garden: Spring","platforms":[6]},{"r":1528243200,"v":3,"id":1008,"n":"Paper Crown","platforms":[6,14]},{"cover":"co1009","r":1714780800,"v":3,"id":1009,"n":"Lantern Keep","platforms":[130]}]},"soon":{"day":"2026-12-18","items":[{"g":["Adventure"],"urc":50,"n":"Lantern Keep","shot":"sc1001","platforms":[6,48],"cover":"co1001","r":1588550400,"s":"Climb the keep.","t":["Fantasy"],"dev":["Harbor Works"],"u":"https://www.igdb.com/games/lantern-keep","v":3,"sim":[[1007,"Moss Garden: Spring",0,"co1007"],[1004,"Quiet Gem",1547510400]],"id":1001,"ur":85},{"g":["Puzzle"],"urc":12,"n":"Night <Owl> & \"Friends\"","shot":"sc1002","platforms":[6],"cover":"co1002","ar":81,"r":1796860800,"s":"<b>Not bold<\/b> & \"quoted\"","dev":["Owl & Co <Games>"],"u":"https://www.igdb.com/games/night-owl","v":3,"id":1002,"ur":79},{"cover":"co1003","r":1801440000,"rd":[[167,1801440000],[48,1803859200]],"s":"Soon.","dev":["Harbor Works"],"v":3,"g":["Shooter"],"id":1003,"n":"Starfall Echo 星 🚀","platforms":[167,48]},{"cover":"co1004","r":1547510400,"s":"A small gem.","v":3,"sim":[[1007,"Moss Garden: Spring"]],"g":["Adventure","Indie"],"urc":40,"id":1004,"ur":88,"n":"Quiet Gem","shot":"sc1004","platforms":[130,6]},{"cover":"co1005","r":1693526400,"v":3,"urc":300,"id":1005,"fr":["Lights"],"ur":70,"n":"Harbour Lights","platforms":[6,130]},{"cover":"co1006","r":1614729600,"v":3,"id":1006,"fr":["Lunar"],"n":"Lunar Field","platforms":[48]},{"cover":"co1007","r":1649030400,"v":3,"id":1007,"n":"Moss Garden: Spring","platforms":[6]},{"r":1528243200,"v":3,"id":1008,"n":"Paper Crown","platforms":[6,14]},{"cover":"co1009","r":1714780800,"v":3,"id":1009,"n":"Lantern Keep","platforms":[130]}]}},"history":{"2026-12-18":[1002,1004,1001]},"day":"2026-12-18"}');
INSERT INTO "source_state" VALUES('discover_date','{"day":"2026-12-18"}');
CREATE TABLE story_result (
              game_id INTEGER PRIMARY KEY,
              state TEXT NOT NULL, confidence TEXT, manual INTEGER NOT NULL DEFAULT 0,
              ach_name TEXT, finished_at TEXT, members TEXT, why TEXT NOT NULL DEFAULT '', sig TEXT NOT NULL
            );
INSERT INTO "story_result" VALUES(1,'finished','high',1,NULL,'2026-12-09',NULL,'marked finished by hand','751373cc678530196ae9');
INSERT INTO "story_result" VALUES(2,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','075191c487bcf91e14ef');
INSERT INTO "story_result" VALUES(3,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','c49d4d8c8ecbb229ac56');
INSERT INTO "story_result" VALUES(4,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','f97938ec9f5f6de2a394');
INSERT INTO "story_result" VALUES(5,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','91d3848269daecff38c2');
INSERT INTO "story_result" VALUES(6,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','b616c042ae66fb747700');
INSERT INTO "story_result" VALUES(7,'finished','high',0,'The End','2023-11-20T17:06:40Z','{"all":false,"m":[{"s":"steam","d":"2023-11-20T17:06:40Z","e":1,"n":"The End"},{"s":"steam","e":0,"n":"Hard Hero"}]}','names the story or campaign','fc853c992e40aa99f809');
INSERT INTO "story_result" VALUES(8,'finished','high',0,'Crowned','2026-12-12T21:40:00Z',NULL,'names the story or campaign','43837102bc374a74e494');
INSERT INTO "story_result" VALUES(9,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','4c9a09805792943ceabb');
INSERT INTO "story_result" VALUES(10,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','ac4eae357aaf7147c45f');
INSERT INTO "story_result" VALUES(11,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','d553561b0db9f5595660');
INSERT INTO "story_result" VALUES(12,'unknown',NULL,0,NULL,NULL,NULL,'no achievement data fetched yet','4e870ce3290842c94859');
CREATE TRIGGER fail_row BEFORE INSERT ON observations WHEN NEW.dedupe_key = 'fixture-failure' BEGIN SELECT RAISE(ABORT, 'fixture'); END;
CREATE TRIGGER fail_item BEFORE INSERT ON ach_items WHEN NEW.ach_id = 'fixture-failure' BEGIN SELECT RAISE(ABORT, 'fixture'); END;
CREATE TRIGGER fail_story BEFORE INSERT ON observations WHEN NEW.kind = 'story' AND NEW.payload LIKE '%"1009"%' BEGIN SELECT RAISE(ABORT, 'fixture'); END;
COMMIT;
