-- Run once after deploying the reconciliation changes, with review writers drained.
-- Preview: psql -X -f deduplicate-branch-issues.sql
-- Apply:   psql -X -v apply=1 -f deduplicate-branch-issues.sql
-- Keep PR reports intact. Only the independent branch inventory is compacted.
\set ON_ERROR_STOP on
\if :{?apply}
\else
    \set apply false
\endif

BEGIN;
\if :apply
    LOCK TABLE branch, branch_issue IN SHARE ROW EXCLUSIVE MODE;
\endif

CREATE TEMP TABLE duplicate_branch_issues ON COMMIT DROP AS
WITH RECURSIVE source AS (
    SELECT i.id, i.branch_id, b.project_id, i.anchor_side, i.is_resolved,
           i.origin_issue_id, coalesce(a.pr_number, i.origin_pr_number) AS pr,
           a.pr_version, a.id AS analysis_id, coalesce(a.created_at, i.created_at) AS detected,
           regexp_replace(replace(trim(i.file_path), chr(92), '/'), '^([.]/|/)+', '') AS path,
           coalesce(nullif(i.current_line_number, 0), i.line_number) AS line,
           i.line_hash, i.code_snippet, i.line_number,
           lower(trim(regexp_replace(coalesce(i.title, ''), '[[:space:]]+', ' ', 'g'))) AS title,
           i.reason, nullif(original.reason, i.reason) AS original_reason
    FROM branch_issue i
    JOIN branch b ON b.id = i.branch_id
    LEFT JOIN code_analysis a ON a.id = i.origin_analysis_id AND a.project_id = b.project_id
    LEFT JOIN code_analysis_issue original ON original.id = i.origin_issue_id AND original.analysis_id = a.id
        AND original.anchor_side = i.anchor_side AND original.file_path = i.file_path
), descriptions AS (
    -- Branch verification can replace the explanation while the original review stays intact.
    SELECT s.id, s.title, s.line, s.line_number, lower(trim(regexp_replace(regexp_replace(d.body,
           '^[[:blank:]]*also affects:[^\n]*', '', 'gin'), '[[:space:]]+', ' ', 'g'))) AS reason
    FROM source s CROSS JOIN LATERAL (VALUES (s.reason), (s.original_reason)) d(body)
    WHERE s.path <> '' AND d.body IS NOT NULL
), ancestry(id, project_id, pr, anchor_side, issue_id) AS (
    SELECT id, project_id, pr, anchor_side, origin_issue_id FROM source WHERE origin_issue_id IS NOT NULL
    UNION
    SELECT t.id, t.project_id, t.pr, t.anchor_side, parent.id
    FROM ancestry t
    JOIN code_analysis_issue child ON child.id = t.issue_id
    JOIN code_analysis ca ON ca.id = child.analysis_id AND ca.project_id = t.project_id AND ca.pr_number = t.pr
    JOIN code_analysis_issue parent ON parent.id = child.tracked_from_issue_id AND parent.anchor_side = t.anchor_side
    JOIN code_analysis pa ON pa.id = parent.analysis_id AND pa.project_id = t.project_id AND pa.pr_number = t.pr
), identities AS (
    SELECT id, 'origin' AS kind, issue_id::text AS identity FROM ancestry
    UNION ALL
    SELECT id, 'description', jsonb_build_array(title, reason, CASE WHEN length(reason) < 40 THEN line END)::text
    FROM descriptions WHERE reason NOT IN ('', 'no reason provided')
      AND (length(reason) >= 40 OR (line > 1 AND title <> ''))
    UNION ALL
    -- A later review can rename a finding without changing its explanation or location.
    SELECT id, 'located', jsonb_build_array(reason, location)::text
    FROM descriptions CROSS JOIN LATERAL (VALUES (line), (nullif(line_number, line))) l(location)
    WHERE length(reason) >= 40 AND location > 1
    UNION ALL
    SELECT id, 'anchor', jsonb_build_array(title, line_hash)::text
    FROM source WHERE path <> '' AND title <> '' AND nullif(line_hash, '') IS NOT NULL
    UNION ALL
    SELECT id, 'snippet', jsonb_build_array(title, line_number, code_snippet)::text
    FROM source WHERE path <> '' AND title <> '' AND nullif(line_hash, '') IS NULL AND trim(code_snippet) <> ''
), aliases AS (
    -- Close only duplicate versions within a PR. A later PR can introduce a genuine recurrence.
    SELECT s.id, min(s.id) OVER (
        PARTITION BY s.branch_id, s.anchor_side, s.path, k.kind, k.identity, lifecycle
    ) AS peer
    FROM identities k JOIN source s USING (id)
    CROSS JOIN LATERAL (VALUES ('pr-' || s.pr), (CASE WHEN NOT s.is_resolved THEN 'open' END),
                              (CASE WHEN k.kind = 'origin' THEN 'same-origin' END)) scope(lifecycle)
    WHERE lifecycle IS NOT NULL
), edges AS (
    SELECT id, peer FROM aliases WHERE id <> peer
    UNION SELECT peer, id FROM aliases WHERE id <> peer
), connected(id, peer) AS (
    SELECT id, peer FROM edges
    UNION
    SELECT c.id, e.peer FROM connected c JOIN edges e ON e.id = c.peer
), grouped AS (
    SELECT s.*, component,
           max(detected) OVER (PARTITION BY component, pr) AS last_review
    FROM source s JOIN (SELECT id, min(peer) AS component FROM connected GROUP BY id) g USING (id)
), ranked AS (
    -- Branch insertion order can be the reverse of review order during a merge.
    SELECT id, branch_id, first_value(id) OVER (
        PARTITION BY component ORDER BY last_review DESC, pr_version DESC NULLS LAST,
        detected DESC, analysis_id DESC NULLS LAST, origin_issue_id DESC NULLS LAST, id DESC
    ) AS keeper
    FROM grouped
)
SELECT id, branch_id, keeper FROM ranked WHERE id <> keeper;

SELECT branch_id, count(DISTINCT keeper) AS duplicate_groups, count(*) AS rows_to_remove
FROM duplicate_branch_issues GROUP BY branch_id ORDER BY branch_id;

\if :apply
    -- Some older installations have a self-reference with ON DELETE CASCADE.
    SELECT EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'branch_issue'::regclass
        AND attname = 'consolidated_into_issue_id' AND NOT attisdropped) AS has_consolidation \gset
    \if :has_consolidation
        UPDATE branch_issue i SET consolidated_into_issue_id = nullif(d.keeper, i.id),
               row_version = i.row_version + 1
        FROM duplicate_branch_issues d
        WHERE i.consolidated_into_issue_id = d.id AND i.branch_id = d.branch_id;
        DO $$
        BEGIN
            IF EXISTS (SELECT FROM branch_issue i JOIN duplicate_branch_issues d ON i.consolidated_into_issue_id = d.id)
            THEN RAISE EXCEPTION 'Cross-branch consolidation link would cascade outside the cleanup plan';
            END IF;
        END $$;
    \endif

    DELETE FROM branch_issue i USING duplicate_branch_issues d
    WHERE i.branch_id = d.branch_id AND i.id = d.id;

    UPDATE branch b SET total_issues = counts.active, resolved_count = counts.closed,
        high_severity_count = counts.high, medium_severity_count = counts.medium,
        low_severity_count = counts.low, info_severity_count = counts.info,
        row_version = b.row_version + 1, updated_at = now()
    FROM (
        SELECT branch_id, count(*) FILTER (WHERE NOT is_resolved) AS active,
               count(*) FILTER (WHERE is_resolved) AS closed,
               count(*) FILTER (WHERE NOT is_resolved AND severity = 'HIGH') AS high,
               count(*) FILTER (WHERE NOT is_resolved AND severity = 'MEDIUM') AS medium,
               count(*) FILTER (WHERE NOT is_resolved AND severity = 'LOW') AS low,
               count(*) FILTER (WHERE NOT is_resolved AND severity = 'INFO') AS info
        FROM branch_issue WHERE branch_id IN (SELECT branch_id FROM duplicate_branch_issues)
        GROUP BY branch_id
    ) counts WHERE b.id = counts.branch_id;
    COMMIT;
\else
    ROLLBACK;
    \echo Preview only. Pass -v apply=1 to commit.
\endif
