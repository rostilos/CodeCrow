"""
Diff Processing Utilities for Code Review.

Handles parsing, filtering, and size-bounding of PR diffs.
Compacts reviewable text diffs instead of dropping them when raw-diff limits
are hit.
"""

import base64
import os
import re
import logging
import hashlib
from typing import List, Optional, Tuple
from dataclasses import dataclass, field
from enum import Enum

logger = logging.getLogger(__name__)


_INLINE_PNG = re.compile(
    r'(?:"image/png"[ \t]*:[ \t]*"|data:image/png;base64,)'
    r'(?P<data>iVBORw0KGgo[A-Za-z0-9+/= ]+)(?=["\')]|&quot;)'
)


def _image_summary(match: re.Match) -> str:
    """Summarize only declared PNG bytes in a text prompt, never the source diff."""
    encoded = match["data"]
    try:
        png = base64.b64decode(encoded.replace(" ", ""), validate=True)
    except ValueError:
        return match[0]
    if not (png.startswith(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR")
            and png.endswith(b"\x00\x00\x00\x00IEND\xaeB`\x82")):
        return match[0]
    width, height = int.from_bytes(png[16:20], "big"), int.from_bytes(png[20:24], "big")
    marker = f"[PNG {width}x{height}, {len(png)} bytes, sha256={hashlib.sha256(png).hexdigest()}]"
    return match[0].replace(encoded, marker) if len(marker) < len(encoded) else match[0]


def compact_inline_png(text: str) -> str:
    """Preserve source, line boundaries and the identity of each binary attachment."""
    if not text or "iVBORw0KGgo" not in text:
        return text
    return _INLINE_PNG.sub(_image_summary, text)


# Constants from environment or defaults (matching MCP server LargeContentFilter)
# See: org.rostilos.codecrow.mcp.filter.LargeContentFilter
DEFAULT_FILE_SIZE_THRESHOLD_BYTES = 25 * 1024  # 25KB - same as LargeContentFilter.DEFAULT_SIZE_THRESHOLD_BYTES

MAX_FILE_SIZE_BYTES = int(os.environ.get("DIFF_MAX_FILE_SIZE", str(DEFAULT_FILE_SIZE_THRESHOLD_BYTES)))
MAX_FILES_IN_DIFF = int(os.environ.get("DIFF_MAX_FILES", "400"))  # Maximum files to process
MAX_DIFF_SIZE_BYTES = int(os.environ.get("DIFF_MAX_TOTAL_SIZE", "1000000"))  # 1MB total diff size
MAX_LINES_PER_FILE = int(os.environ.get("DIFF_MAX_LINES_PER_FILE", "3000"))  # Maximum lines per file

# Placeholder message matching LargeContentFilter.FILTERED_PLACEHOLDER
FILTERED_PLACEHOLDER = "[CodeCrow Filter: file too large (>25KB), omitted from analysis]"
FILTERED_DIFF_TEMPLATE = """diff --git a/{path} b/{path}
--- a/{path}
+++ b/{path}
[CodeCrow Filter: file diff too large (>{threshold_kb}KB), omitted from analysis. File type: {diff_type}]
"""

def summarize_oversized_diff(diff_content: str, path: str, max_changed_lines: int = 80) -> str:
    """
    Generate a compact summary for an oversized diff instead of omitting entirely.

    The summary is intentionally neutral: it preserves diff statistics, hunk
    headers, and representative raw changed lines. It does not try to recognize
    language-specific signatures or infer what code constructs matter.
    """
    lines = diff_content.splitlines()
    added = sum(line.startswith("+") and not line.startswith("+++") for line in lines)
    removed = sum(line.startswith("-") and not line.startswith("---") for line in lines)
    header_end = next((i for i, line in enumerate(lines) if line.startswith("@@")), len(lines))
    parts = lines[:header_end] + [
        "[CodeCrow Summary: bounded exact diff fragments; omitted source is not reviewed]",
        f"Change statistics: +{added} lines added, -{removed} lines removed",
    ]
    remaining = max_changed_lines
    pattern = re.compile(r"^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@(.*)$")
    index = header_end
    while index < len(lines) and remaining > 0:
        original_header = lines[index]
        match = pattern.match(original_header)
        index += 1
        if match is None:
            continue
        body = []
        old_count = new_count = changed = 0
        # Keep contiguous, exact source, including context. Recompute coordinates
        # for the retained fragment instead of attaching a full-hunk header to a
        # selection of unrelated representative lines.
        while index < len(lines) and not lines[index].startswith("@@"):
            line = lines[index]
            if remaining <= 0 or len(body) >= max_changed_lines * 4:
                break
            index += 1
            if not line.startswith(("+", "-", " ", "\\")):
                continue
            body.append(line)
            old_count += int(line.startswith(("-", " ")))
            new_count += int(line.startswith(("+", " ")))
            if line.startswith(("+", "-")):
                remaining -= 1
                changed += 1
        if changed:
            complete_hunk = index == len(lines) or lines[index].startswith("@@")
            parts.append(
                original_header if complete_hunk
                else f"@@ -{match[1]},{old_count} +{match[2]},{new_count} @@{match[3]}"
            )
            parts.extend(body)
        while index < len(lines) and not lines[index].startswith("@@"):
            index += 1
    return "\n".join(parts)


class DiffChangeType(Enum):
    """Type of change in diff."""
    ADDED = "added"
    MODIFIED = "modified"
    DELETED = "deleted"
    RENAMED = "renamed"
    BINARY = "binary"


class HunkDisposition(str, Enum):
    REVIEWABLE = "reviewable"
    BINARY = "binary"
    DELETED = "deleted"
    GITLINK = "gitlink"
    GENERATED = "generated"
    EXCLUDED = "excluded"
    MALFORMED = "malformed"


@dataclass(frozen=True)
class DiffHunk:
    id: str
    path: str
    header: str
    old_start: int
    old_count: int
    new_start: int
    new_count: int
    content: str
    disposition: HunkDisposition = HunkDisposition.REVIEWABLE
    evidence_kind: str = "changed_source"


@dataclass
class DiffFile:
    """Represents a single file in the diff."""
    path: str
    change_type: DiffChangeType
    old_path: Optional[str] = None  # For renamed files
    additions: int = 0
    deletions: int = 0
    content: str = ""  # Diff content (unified diff format)
    full_content: Optional[str] = None  # Full file content (populated separately if needed)
    hunks: List[DiffHunk] = field(default_factory=list)
    visible_hunks: Optional[List[DiffHunk]] = None
    is_binary: bool = False
    is_gitlink: bool = False
    is_skipped: bool = False
    skip_reason: Optional[str] = None
    plugin_disposition: Optional[str] = None

    @property
    def review_hunks(self) -> List[DiffHunk]:
        """Exact changed hunks and labelled source-backed path-impact units."""
        return self.hunks if self.visible_hunks is None else self.visible_hunks

    @property
    def omitted_hunk_ids(self) -> tuple[str, ...]:
        visible = {hunk.id for hunk in self.review_hunks}
        return tuple(hunk.id for hunk in self.hunks if hunk.id not in visible)

    @property
    def total_changes(self) -> int:
        return self.additions + self.deletions
    
    @property
    def size_bytes(self) -> int:
        return len(self.content.encode('utf-8'))


@dataclass
class ProcessedDiff:
    """Result of processing a raw diff."""
    files: List[DiffFile]
    total_additions: int = 0
    total_deletions: int = 0
    total_files: int = 0
    skipped_files: int = 0
    truncated: bool = False
    truncation_reason: Optional[str] = None
    original_size_bytes: int = 0
    processed_size_bytes: int = 0
    refactoring_signals: List[str] = field(default_factory=list)
    
    def get_included_files(self) -> List[DiffFile]:
        """Get files that were not skipped."""
        return [f for f in self.files if not f.is_skipped]
    
    def get_skipped_files(self) -> List[DiffFile]:
        """Get files that were skipped."""
        return [f for f in self.files if f.is_skipped]
    
    def to_unified_diff(self) -> str:
        """Reconstruct unified diff from included files."""
        parts = []
        for f in self.get_included_files():
            parts.append(f.content)
        return "\n".join(parts)

    def hunk_manifest(self) -> List[DiffHunk]:
        return list({
            hunk.id: hunk
            for file in self.files
            for hunk in [*file.hunks, *file.review_hunks]
        }.values())


class DiffProcessor:
    """
    Processes raw diff content with same rules as MCP server.
    
    Features:
    - Parses unified diff format
    - Applies file size limits
    - Applies file count limits
    - Skips binary files
    """
    
    def __init__(
        self,
        max_file_size: int = MAX_FILE_SIZE_BYTES,
        max_files: int = MAX_FILES_IN_DIFF,
        max_total_size: int = MAX_DIFF_SIZE_BYTES,
        max_lines_per_file: int = MAX_LINES_PER_FILE
    ):
        self.max_file_size = max_file_size
        self.max_files = max_files
        self.max_total_size = max_total_size
        self.max_lines_per_file = max_lines_per_file

    def process(self, raw_diff: str) -> ProcessedDiff:
        """
        Process raw diff and apply all filtering rules.

        Args:
            raw_diff: Raw unified diff content

        Returns:
            ProcessedDiff with filtered and prioritized files
        """
        if not raw_diff:
            return ProcessedDiff(files=[], original_size_bytes=0)

        from codecrow_plugins.file_scope import filter_diff
        raw_diff = filter_diff(raw_diff)
        original_size = len(raw_diff.encode('utf-8'))

        # Parse diff into files
        files = self._parse_diff(raw_diff)

        # Apply skip rules
        for f in files:
            if self._should_skip(f):
                f.is_skipped = True

        # Keep reviewable files before mechanically skipped files while preserving
        # the original diff order. The LLM planning/batching stages receive the
        # file metadata and make semantic judgments; diff ingestion should not.
        files = self._prioritize_files(files)

        # Apply limits
        processed_files, truncated, truncation_reason = self._apply_limits(files)

        for file in processed_files:
            if "[CodeCrow Summary:" in file.content:
                file.visible_hunks = self._extract_hunks(file)

        # Calculate stats
        total_additions = sum(f.additions for f in processed_files if not f.is_skipped)
        total_deletions = sum(f.deletions for f in processed_files if not f.is_skipped)
        total_files = len([f for f in processed_files if not f.is_skipped])
        skipped_files = len([f for f in processed_files if f.is_skipped])
        processed_size = sum(f.size_bytes for f in processed_files if not f.is_skipped)

        return ProcessedDiff(
            files=processed_files,
            total_additions=total_additions,
            total_deletions=total_deletions,
            total_files=total_files,
            skipped_files=skipped_files,
            truncated=truncated,
            truncation_reason=truncation_reason,
            original_size_bytes=original_size,
            processed_size_bytes=processed_size,
            refactoring_signals=self._detect_refactoring_signals(processed_files),
        )

    def _detect_refactoring_signals(self, files: List[DiffFile]) -> List[str]:
        """
        Detect common refactoring patterns to reduce false positives.

        Returns list of human-readable signals like:
            "File rename: old_path → new_path"
            "Balanced add/delete (~120 lines) suggests code move"
        """
        signals = []

        # 1. Explicit renames
        for f in files:
            if f.change_type == DiffChangeType.RENAMED and f.old_path:
                signals.append(f"File rename: {f.old_path} → {f.path}")

        # 2. Paired add + delete of files with same basename
        added = {f.path: f for f in files if f.change_type == DiffChangeType.ADDED}
        deleted = {f.path: f for f in files if f.change_type == DiffChangeType.DELETED}
        
        added_basenames = {}
        for path, f in added.items():
            bn = path.rsplit('/', 1)[-1] if '/' in path else path
            added_basenames.setdefault(bn, []).append(f)
        
        for del_path, del_f in deleted.items():
            bn = del_path.rsplit('/', 1)[-1] if '/' in del_path else del_path
            if bn in added_basenames:
                for add_f in added_basenames[bn]:
                    signals.append(f"Possible file move: {del_path} → {add_f.path}")
        
        # 3. Balanced additions/deletions across the whole PR (suggests refactoring)
        total_add = sum(f.additions for f in files if not f.is_skipped)
        total_del = sum(f.deletions for f in files if not f.is_skipped)
        if total_add > 20 and total_del > 20:
            ratio = min(total_add, total_del) / max(total_add, total_del) if max(total_add, total_del) > 0 else 0
            if ratio > 0.7:
                signals.append(
                    f"Balanced add/delete (+{total_add}/-{total_del}, ratio={ratio:.2f}) "
                    f"suggests refactoring or code move"
                )
        
        if signals:
            logger.info(f"Refactoring signals detected: {signals}")
        
        return signals

    def _parse_diff(self, raw_diff: str) -> List[DiffFile]:
        """Parse unified diff into list of DiffFile objects."""
        files = []
        current_file = None
        current_content = []
        
        # Treat the final line terminator as transport framing rather than part
        # of the last file section. Internal blank lines remain intact.
        lines = raw_diff.splitlines()
        i = 0
        
        while i < len(lines):
            line = lines[i]
            
            # New file diff section
            if line.startswith('diff --git'):
                # Save previous file
                if current_file:
                    current_file.content = '\n'.join(current_content)
                    current_file.hunks = self._extract_hunks(current_file)
                    files.append(current_file)
                
                # Parse file paths
                match = re.match(r'diff --git a/(.+) b/(.+)', line)
                if match:
                    old_path = match.group(1)
                    new_path = match.group(2)
                    
                    current_file = DiffFile(
                        path=new_path,
                        old_path=old_path if old_path != new_path else None,
                        change_type=DiffChangeType.MODIFIED
                    )
                    current_content = [line]
                else:
                    current_file = None
                    current_content = []
                
                i += 1
                continue
            
            if current_file:
                current_content.append(line)
                
                # Detect change type
                if line.startswith('new file mode'):
                    current_file.change_type = DiffChangeType.ADDED
                    current_file.is_gitlink = line.strip().endswith(" 160000")
                elif line.startswith('deleted file mode'):
                    current_file.change_type = DiffChangeType.DELETED
                elif line.startswith('rename from'):
                    current_file.change_type = DiffChangeType.RENAMED
                elif line.startswith(('Binary files', 'GIT binary patch')):
                    current_file.change_type = DiffChangeType.BINARY
                    current_file.is_binary = True
                elif line.startswith('new mode '):
                    current_file.is_gitlink = line.strip().endswith(" 160000")
                elif (
                    line.startswith('index ')
                    and re.search(r"\s160000$", line) is not None
                ):
                    # A normal submodule pointer update has no old/new mode
                    # lines; Git records the current gitlink mode on `index`.
                    current_file.is_gitlink = True
                
                # Count additions/deletions
                if line.startswith('+') and not line.startswith('+++'):
                    current_file.additions += 1
                elif line.startswith('-') and not line.startswith('---'):
                    current_file.deletions += 1
            
            i += 1
        
        # Save last file
        if current_file:
            current_file.content = '\n'.join(current_content)
            current_file.hunks = self._extract_hunks(current_file)
            files.append(current_file)
        
        return files

    def _extract_hunks(self, file: DiffFile) -> List[DiffHunk]:
        header_pattern = re.compile(
            r"^@@\s+-(?P<old_start>\d+)(?:,(?P<old_count>\d+))?\s+"
            r"\+(?P<new_start>\d+)(?:,(?P<new_count>\d+))?\s+@@"
        )
        hunks: List[DiffHunk] = []
        current_header: Optional[str] = None
        current_lines: List[str] = []

        def finish() -> None:
            if current_header is None:
                return
            match = header_pattern.match(current_header)
            content = "\n".join([current_header, *current_lines])
            disposition = HunkDisposition.REVIEWABLE
            if file.is_binary:
                disposition = HunkDisposition.BINARY
            elif file.is_gitlink:
                disposition = HunkDisposition.GITLINK
            elif match is None:
                disposition = HunkDisposition.MALFORMED
            old_start = int(match.group("old_start")) if match else 0
            old_count = int(match.group("old_count") or "1") if match else 0
            new_start = int(match.group("new_start")) if match else 0
            new_count = int(match.group("new_count") or "1") if match else 0
            digest_input = f"{file.path}\0{current_header}\0{content}".encode("utf-8")
            hunks.append(DiffHunk(
                id="sha256:" + hashlib.sha256(digest_input).hexdigest(),
                path=file.path,
                header=current_header,
                old_start=old_start,
                old_count=old_count,
                new_start=new_start,
                new_count=new_count,
                content=content,
                disposition=disposition,
            ))

        for line in file.content.splitlines():
            if line.startswith("@@"):
                finish()
                current_header = line
                current_lines = []
            elif current_header is not None:
                current_lines.append(line)
        finish()
        return hunks

    def _should_skip(self, file: DiffFile) -> bool:
        """Check if file should be skipped based on rules (matching LargeContentFilter)."""
        path = file.path
        threshold_kb = self.max_file_size // 1024

        # Skip binary files
        if file.is_binary:
            file.skip_reason = "Binary file"
            return True

        # Mode 160000 is a Git submodule pointer, not source content. The diff
        # contains only old/new commit identifiers, so including it as a file
        # creates retrieval noise and cannot support source-level findings.
        if file.is_gitlink:
            file.skip_reason = "Git submodule pointer"
            return True
        
        # Whole-file removals are source changes: callers and registrations can
        # break even though this path has no head-side bytes.

        # A file section without text hunks can still be a valid Git
        # metadata-only change (mode change or rename without edited source).
        # It has no source evidence for a review model and is accounted for
        # deterministically. Sections that contain changed text but no valid
        # hunk remain unskipped so the review-manifest precondition can reject
        # them instead of publishing a false clean result.
        if not file.hunks and not (file.additions or file.deletions):
            file.skip_reason = "Metadata-only change"
            return True
        
        # Summarize files that are too large instead of skipping them. These
        # are still reviewable text changes; Stage 0 can decide from the
        # summary whether Stage 1 should request full raw diff segmentation.
        if file.size_bytes > self.max_file_size:
            file.skip_reason = f"File too large: {file.size_bytes} bytes > {self.max_file_size}"
            file.content = summarize_oversized_diff(file.content, path)
            return False

        # Summarize files with too many lines for the same reason.
        line_count = file.content.count('\n')
        if line_count > self.max_lines_per_file:
            file.skip_reason = f"Too many lines: {line_count} > {self.max_lines_per_file}"
            file.content = summarize_oversized_diff(file.content, path)
            return False

        return False

    def _prioritize_files(self, files: List[DiffFile]) -> List[DiffFile]:
        """Keep non-skipped files first and preserve original diff order."""
        def sort_key(item: Tuple[int, DiffFile]) -> Tuple[int, int]:
            index, f = item
            return (1 if f.is_skipped else 0, index)

        return [f for _, f in sorted(enumerate(files), key=sort_key)]

    def _apply_limits(self, files: List[DiffFile]) -> Tuple[List[DiffFile], bool, Optional[str]]:
        """
        Apply file count and total size limits to raw diff evidence.

        These limits protect prompt size; they are not review-scope filters.
        Reviewable text files beyond the raw evidence budget stay included with
        compact summaries so Stage 0/1/2 can decide how to use them.

        Returns:
            (files, truncated, truncation_reason)
        """
        truncated = False
        truncation_reason = None

        included_count = 0
        total_size = 0

        for f in files:
            if f.is_skipped:
                continue

            # Check file count limit
            if included_count >= self.max_files:
                self._compact_for_global_limit(
                    f,
                    f"Exceeds max files limit: {self.max_files}",
                )
                truncated = True
                truncation_reason = (
                    f"Diff compacted: exceeded {self.max_files} files full-diff limit"
                )
                continue

            # Check total size limit
            if total_size + f.size_bytes > self.max_total_size:
                self._compact_for_global_limit(
                    f,
                    f"Would exceed total size limit: {self.max_total_size}",
                )
                truncated = True
                truncation_reason = (
                    f"Diff compacted: exceeded {self.max_total_size} bytes full-diff limit"
                )
                total_size += f.size_bytes
                continue

            included_count += 1
            total_size += f.size_bytes

        return files, truncated, truncation_reason

    def _compact_for_global_limit(self, file: DiffFile, reason: str) -> None:
        file.skip_reason = self._merge_limit_reason(file.skip_reason, reason)
        if "[CodeCrow Summary:" not in (file.content or ""):
            file.content = summarize_oversized_diff(file.content, file.path)

    def _merge_limit_reason(self, existing: Optional[str], reason: str) -> str:
        if not existing:
            return reason
        if reason in existing:
            return existing
        return f"{existing}; {reason}"


def process_complete_diff(raw_diff: Optional[str]) -> ProcessedDiff:
    """Retain acquired textual hunks; review prompt packing owns size limits."""
    raw = raw_diff or ""
    size = len(raw.encode("utf-8")) + 1
    return DiffProcessor(size, size, size, size).process(raw)


def process_raw_diff(raw_diff: Optional[str]) -> ProcessedDiff:
    """
    Convenience function to process raw diff with default settings.

    Args:
        raw_diff: Raw unified diff content or None

    Returns:
        ProcessedDiff object
    """
    if not raw_diff:
        return ProcessedDiff(files=[], original_size_bytes=0)
    
    processor = DiffProcessor()
    return processor.process(raw_diff)


def format_diff_for_prompt(
    processed_diff: ProcessedDiff,
    include_stats: bool = True,
    max_chars: Optional[int] = None
) -> str:
    """
    Format processed diff for inclusion in LLM prompt.
    
    Args:
        processed_diff: ProcessedDiff from processor
        include_stats: Whether to include statistics header
        max_chars: Optional character limit

    Returns:
        Formatted diff string
    """
    parts = []

    if include_stats:
        parts.append(f"=== DIFF STATISTICS ===")
        parts.append(f"Files changed: {processed_diff.total_files}")
        parts.append(f"Additions: +{processed_diff.total_additions}")
        parts.append(f"Deletions: -{processed_diff.total_deletions}")
        if processed_diff.skipped_files > 0:
            parts.append(f"Files skipped: {processed_diff.skipped_files}")
        if processed_diff.truncated:
            parts.append(f"⚠️ {processed_diff.truncation_reason}")
        parts.append("")
    
    # Add file list
    included_files = processed_diff.get_included_files()
    if included_files:
        parts.append("=== CHANGED FILES ===")
        for f in included_files:
            change_symbol = {
                DiffChangeType.ADDED: "A",
                DiffChangeType.MODIFIED: "M",
                DiffChangeType.DELETED: "D",
                DiffChangeType.RENAMED: "R",
                DiffChangeType.BINARY: "B",
            }.get(f.change_type, "?")
            parts.append(f"  [{change_symbol}] {f.path} (+{f.additions}/-{f.deletions})")
        parts.append("")
    
    # Add actual diff content
    parts.append("=== DIFF CONTENT ===")
    diff_content = processed_diff.to_unified_diff()
    
    # Apply character limit if needed
    if max_chars and len(diff_content) > max_chars:
        diff_content = diff_content[:max_chars] + "\n... (truncated)"

    parts.append(diff_content)
    
    return "\n".join(parts)
