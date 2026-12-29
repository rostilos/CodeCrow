-- psql -X -f deployment/maintenance/tests/deduplicate-branch-issues.sql
\set ON_ERROR_STOP on
SET search_path TO pg_temp, pg_catalog;
CREATE TEMP TABLE branch (
    id bigint PRIMARY KEY, project_id bigint, row_version bigint DEFAULT 0, updated_at timestamptz,
    total_issues int, resolved_count int, high_severity_count int, medium_severity_count int,
    low_severity_count int, info_severity_count int
);
CREATE TEMP TABLE branch_issue (
    id bigint PRIMARY KEY, branch_id bigint, origin_issue_id bigint, origin_analysis_id bigint,
    origin_pr_number bigint, file_path text, anchor_side text, is_resolved boolean, title text,
    reason text, line_number int, current_line_number int, line_hash text, code_snippet text,
    resolved_at timestamptz, resolved_by text, resolved_description text,
    resolved_in_pr_number bigint, resolved_in_commit_hash text, content_fingerprint text, updated_at timestamptz DEFAULT now(),
    created_at timestamptz DEFAULT now(), row_version bigint DEFAULT 0, severity text DEFAULT 'HIGH',
    consolidated_into_issue_id bigint REFERENCES branch_issue ON DELETE CASCADE
);
CREATE TEMP TABLE code_analysis (id bigint, project_id bigint, pr_number bigint, pr_version int, created_at timestamptz);
CREATE TEMP TABLE code_analysis_issue (id bigint, analysis_id bigint, tracked_from_issue_id bigint, anchor_side text,
    file_path text, reason text);
INSERT INTO branch (id, project_id) VALUES (1, 10), (2, 10), (3, 20);
INSERT INTO code_analysis VALUES
    (1, 10, 42, 1, '2026-02-01'), (2, 10, 42, 2, '2026-02-02'), (3, 10, 42, 3, '2026-02-03'),
    (4, 10, 43, 1, '2026-03-01'), (5, 20, 42, 1, '2026-02-01');
INSERT INTO code_analysis_issue (id,analysis_id,tracked_from_issue_id,anchor_side)
VALUES (110, 1, NULL, 'HEAD'), (120, 2, 110, 'HEAD'), (130, 3, 120, 'HEAD');
INSERT INTO code_analysis_issue VALUES
    (140, 1, NULL, 'HEAD', 'e', 'Unvalidated input can change the destination URL.'),
    (141, 3, NULL, 'HEAD', 'e', 'Unvalidated input can change the destination URL.'),
    (142, 3, NULL, 'HEAD', 'e', 'The query string contains private account data.');
INSERT INTO branch_issue
    (id,branch_id,origin_issue_id,origin_analysis_id,file_path,anchor_side,is_resolved,title,reason,line_number)
VALUES
    (10,1,30,3,'a','HEAD',false,'Focus','Binding runs on an element that cannot receive focus.',11),
    (11,1,20,2,'a','HEAD',false,'Focus','Binding runs on an element that cannot receive focus.',11),
    (12,1,10,1,'./a','HEAD',false,'Focus','Binding runs on an element that cannot receive focus.',8),
    (13,1,31,3,'a','BASE',false,'Focus','Binding runs on an element that cannot receive focus.',11),
    (14,1,32,3,'a','HEAD',false,'Focus','An independent root cause at the same location.',11),
    (15,1,33,3,'b','HEAD',false,'Focus','Binding runs on an element that cannot receive focus.',11),
    (16,2,30,3,'a','HEAD',false,'Focus','Binding runs on an element that cannot receive focus.',11),
    (17,3,50,5,'a','HEAD',false,'Focus','Binding runs on an element that cannot receive focus.',11),
    (18,1,110,1,'c','HEAD',false,'Old diagnosis','Old wording',12),
    (19,1,130,3,'c','HEAD',true,'New diagnosis','Fixed in caller',13),
    (20,1,40,4,'c','HEAD',false,'New diagnosis','Fixed in caller',13),
    (21,1,41,4,'d','HEAD',false,'Reappeared','Same warning',5),
    (22,1,34,3,'d','HEAD',false,'Reappeared','Same warning',5),
    (23,1,141,3,'e','HEAD',false,'Unsafe URL','Updated verification note',4),
    (24,1,140,1,'e','HEAD',false,'Unsafe URL','Earlier verification note',4),
    (25,1,142,3,'e','HEAD',false,'Unsafe URL','A separate defect',4),
    (26,1,143,1,'e','HEAD',false,'Redirect risk','Unvalidated input can change the destination URL.',4),
    (27,1,144,4,'e','HEAD',false,'Other field','Unvalidated input can change the destination URL.',9),
    (28,1,120,2,'c','HEAD',false,'New diagnosis','Fixed in caller',13),
    (29,1,150,1,'f','HEAD',true,'Auth','Missing owner check',17),
    (30,1,152,3,'f','HEAD',false,'Auth','Missing owner check',17),
    (31,1,153,4,'f','HEAD',false,'Auth','Missing owner check',17),
    (32,1,151,2,'f','HEAD',true,'Auth','Missing owner check',17);
UPDATE branch_issue SET resolved_by='manual', resolved_at='2026-03-02', resolved_description='Approved',
    resolved_in_pr_number=50, resolved_in_commit_hash='abcd' WHERE id=29;
UPDATE branch_issue SET resolved_by='manual', resolved_at='2026-02-28', resolved_description='Earlier' WHERE id=32;
UPDATE branch_issue SET content_fingerprint='reserved' WHERE id=30;
UPDATE branch_issue SET is_resolved=true, resolved_by='automatic', resolved_at='2026-02-01' WHERE id=26;
UPDATE branch_issue SET updated_at='2026-02-02' WHERE id=23;
UPDATE branch_issue SET updated_at='2026-03-01' WHERE id=30;
UPDATE branch_issue SET line_hash='old-hash' WHERE id=24;
UPDATE branch_issue SET code_snippet='build_url()' WHERE id IN (23,24);
UPDATE branch_issue SET line_hash='stale', code_snippet='old()' WHERE id=11;
UPDATE branch_issue SET consolidated_into_issue_id=11 WHERE id=14;

\set apply false
\ir ../deduplicate-branch-issues.sql
DO $$ BEGIN
    IF (SELECT count(*) FROM branch_issue) <> 23 OR (SELECT is_resolved FROM branch_issue WHERE id=30)
        THEN RAISE EXCEPTION 'Preview modified rows'; END IF;
END $$;
\set apply true
\ir ../deduplicate-branch-issues.sql
DO $$ BEGIN
    IF (SELECT array_agg(id ORDER BY id) FROM branch_issue) <> ARRAY[10,13,14,15,16,17,19,20,21,23,25,27,30,31]::bigint[]
        THEN RAISE EXCEPTION 'Wrong survivors'; END IF;
    IF NOT EXISTS (SELECT FROM branch_issue WHERE id=30 AND origin_issue_id=152 AND is_resolved
        AND resolved_by='manual' AND resolved_at='2026-03-02' AND resolved_description='Approved'
        AND resolved_in_pr_number=50 AND resolved_in_commit_hash='abcd' AND content_fingerprint IS NULL)
        OR (SELECT is_resolved FROM branch_issue WHERE id=31) THEN RAISE EXCEPTION 'Lost branch decision or recurrence'; END IF;
    IF (SELECT consolidated_into_issue_id FROM branch_issue WHERE id=14) IS DISTINCT FROM 10
        THEN RAISE EXCEPTION 'Missing cascade reference'; END IF;
    IF NOT EXISTS (SELECT FROM branch WHERE id=1 AND total_issues=10 AND high_severity_count=10
        AND medium_severity_count=0 AND low_severity_count=0 AND info_severity_count=0 AND resolved_count=2)
        THEN RAISE EXCEPTION 'Incorrect counters'; END IF;
END $$;
ALTER TABLE branch_issue DROP COLUMN consolidated_into_issue_id;
\ir ../deduplicate-branch-issues.sql
DO $$ BEGIN
    IF (SELECT count(*) FROM branch_issue) <> 14 OR (SELECT sum(row_version) FROM branch) <> 1
        THEN RAISE EXCEPTION 'Repeat modified data'; END IF;
END $$;
