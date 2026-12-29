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
    SELECT i.id, i.branch_id, b.project_id, i.anchor_side, i.is_resolved, i.updated_at, i.resolved_by,
           CASE WHEN i.is_resolved THEN coalesce(i.resolved_at,
                    CASE WHEN i.resolved_by = 'manual' THEN i.updated_at END) END AS decision_at,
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
    -- First collapse versions within a PR. With no PR only the same origin can join closed rows.
    SELECT s.id, min(s.id) OVER (
        PARTITION BY s.branch_id, s.anchor_side, s.path, s.pr, k.kind, k.identity
    ) AS peer
    FROM identities k JOIN source s USING (id)
    WHERE s.pr IS NOT NULL OR k.kind = 'origin'
), edges AS (
    SELECT id, peer FROM aliases WHERE id <> peer
    UNION SELECT peer, id FROM aliases WHERE id <> peer
), connected(id, peer) AS (
    SELECT id, peer FROM edges
    UNION
    SELECT c.id, e.peer FROM connected c JOIN edges e ON e.id = c.peer
), detections AS (
    -- The newest detection and the last recorded branch resolution can live on different rows.
    SELECT s.id, s.branch_id,
           first_value(s.id) OVER (PARTITION BY coalesce(g.component, s.id)
               ORDER BY s.pr_version DESC NULLS LAST, s.detected DESC, s.analysis_id DESC NULLS LAST,
                        s.origin_issue_id DESC NULLS LAST, s.id DESC) AS latest,
           first_value(s.id) OVER (PARTITION BY coalesce(g.component, s.id)
               ORDER BY s.decision_at DESC NULLS LAST, (s.resolved_by = 'manual') DESC NULLS LAST,
                        s.updated_at DESC, s.id DESC) AS resolution
    FROM source s LEFT JOIN (SELECT id, min(peer) AS component FROM connected GROUP BY id) g USING (id)
), versions AS (
    -- A remap updates updated_at too. It cannot supersede a recorded manual resolution.
    -- An older automatic closure cannot close a more recently updated open detection.
    SELECT v.id, v.branch_id, v.latest,
           CASE WHEN d.decision_at IS NOT NULL AND
                    (s.is_resolved OR d.resolved_by = 'manual' OR d.decision_at >= s.updated_at)
                THEN d.id ELSE s.id END AS decision
    FROM detections v JOIN source s ON s.id = v.latest JOIN source d ON d.id = v.resolution
), open_aliases AS (
    -- Only surviving open rows participate. An obsolete open copy cannot bridge a closure and a recurrence.
    SELECT s.id, min(s.id) OVER (
        PARTITION BY s.branch_id, s.anchor_side, s.path, k.kind, k.identity
    ) AS peer
    FROM versions v JOIN source s ON s.id = v.id
    JOIN source d ON d.id = v.decision JOIN identities k ON k.id = v.id
    WHERE v.id = v.latest AND NOT d.is_resolved
), open_edges AS (
    SELECT id, peer FROM open_aliases WHERE id <> peer
    UNION SELECT peer, id FROM open_aliases WHERE id <> peer
), open_connected(id, peer) AS (
    SELECT id, peer FROM open_edges
    UNION
    SELECT c.id, e.peer FROM open_connected c JOIN open_edges e ON e.id = c.peer
), keepers AS (
    SELECT s.id, first_value(s.id) OVER (PARTITION BY g.component ORDER BY
           s.detected DESC, s.analysis_id DESC NULLS LAST, s.origin_issue_id DESC NULLS LAST, s.id DESC) AS keeper
    FROM source s JOIN (SELECT id, min(peer) AS component FROM open_connected GROUP BY id) g USING (id)
), ranked AS (
    SELECT v.id, v.branch_id, coalesce(k.keeper, v.latest) AS keeper, v.decision
    FROM versions v LEFT JOIN keepers k ON k.id = v.latest
)
SELECT id, branch_id, keeper, decision FROM ranked WHERE id <> keeper;

SELECT branch_id, count(DISTINCT keeper) AS duplicate_groups, count(*) AS rows_to_remove
FROM duplicate_branch_issues GROUP BY branch_id ORDER BY branch_id;

\if :apply
    UPDATE branch_issue kept SET is_resolved = true, resolved_at = d.resolved_at,
           resolved_by = d.resolved_by, resolved_description = d.resolved_description,
           resolved_in_pr_number = d.resolved_in_pr_number, resolved_in_commit_hash = d.resolved_in_commit_hash,
           content_fingerprint = NULL, row_version = kept.row_version + 1, updated_at = now()
    FROM duplicate_branch_issues plan JOIN branch_issue d ON d.id = plan.decision AND d.branch_id = plan.branch_id
    WHERE kept.id = plan.keeper AND kept.branch_id = plan.branch_id AND d.is_resolved AND d.id = plan.id;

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
