CREATE INDEX IF NOT EXISTS idx_pull_request_project_number_page
    ON pull_request (project_id, pr_number DESC NULLS LAST, id DESC);
