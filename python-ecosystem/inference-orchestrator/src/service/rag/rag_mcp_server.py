"""Request-scoped MCP adapter for the structural repository graph."""

from __future__ import annotations

import json
import logging
import os
from typing import Annotated, Any, Literal

from mcp.server.fastmcp import FastMCP
from pydantic import BeforeValidator, Field, ValidationInfo

from service.rag.rag_client import RagClient
from service.rag.bindings import normalize_detail_level
from service.review.snapshot_identity import target_graph_revision

GraphDetailLevel = Annotated[
    Literal["minimal", "standard"], BeforeValidator(normalize_detail_level)
]


def _bounded_graph_budget(value: Any, info: ValidationInfo) -> Any:
    bounds = {'maxSourceWindows': (1, 20), 'maxSourceCharacters': (1000, 60_000),
              'tokenBudget': (512, 16_000)}
    minimum, maximum = bounds[info.field_name]
    normalized = value
    if info.field_name != 'tokenBudget' and info.data.get('includeSource') is False and value == 0:
        normalized = minimum
    elif isinstance(value, (int, float)) and value > maximum:
        normalized = maximum
    if normalized != value:
        logging.getLogger(__name__).info('Normalizing graph %s=%s to %s', info.field_name, value, normalized)
    return normalized


SourceWindows = Annotated[int, Field(ge=1, le=20), BeforeValidator(_bounded_graph_budget)]
SourceCharacters = Annotated[int, Field(ge=1000, le=60_000), BeforeValidator(_bounded_graph_budget)]
GraphTokenBudget = Annotated[int, Field(ge=512, le=16_000), BeforeValidator(_bounded_graph_budget)]


server = FastMCP(
    "CodeCrow structural repository graph",
    instructions=(
        "Begin an eligible Stage 1 review with the required compact proposed-tree "
        "context operation. Choose the smallest focused continuation that answers "
        "the concrete question: impact radius, a named "
        "query, bounded traversal, or an exact structural unit. Exact unit or "
        "source-window content is preferred over graph summaries; use the "
        "review file tool for unrepresented code or needed whole-file bytes. "
        "Empty or bounded graph results are not proof that code is absent. "
        "Repository paths, revision identity, and tenant identity are supplied "
        "by the host and cannot be changed by tool arguments."
    ),
    log_level="WARNING",
)


def _context(name: str) -> str | None:
    value = os.environ.get(f"CODECROW_RAG_MCP_{name}")
    return value.strip() if value and value.strip() else None


def _binding() -> dict[str, Any]:
    return {
        "workspace": _context("WORKSPACE") or "",
        "project": _context("PROJECT") or "",
        "branch": _context("BRANCH") or "",
        "repository_revision": _context("REVISION"),
        "repository_generation_manifest_sha256": _context("MANIFEST"),
        "collection_target": _context("COLLECTION_TARGET"),
    }


def _json_string_list(name: str) -> list[str] | None:
    encoded = _context(name)
    if not encoded:
        return None
    try:
        values = json.loads(encoded)
    except (TypeError, ValueError):
        return None
    if not isinstance(values, list):
        return None
    normalized = [
        str(value).strip()
        for value in values
        if isinstance(value, str) and value.strip()
    ]
    return normalized


def _review_binding() -> dict[str, Any]:
    binding: dict[str, Any] = {
        "workspace": _context("WORKSPACE") or "",
        "project": _context("PROJECT") or "",
        "target_branch": _context("BRANCH") or "",
        "base_revision": _context("REVISION") or "",
        "source_revision": _context("SOURCE_REVISION") or "",
        "target_repo_path": _context("TARGET_REPO_PATH") or "",
        "review_overlay_path": _context("REVIEW_OVERLAY_PATH") or "",
        "base_collection_target": _context("COLLECTION_TARGET"),
        "base_generation_revision": _context("BASE_GENERATION_REVISION"),
        "base_generation_manifest_sha256": _context("MANIFEST"),
        "review_collection_target": _context("REVIEW_COLLECTION_TARGET"),
        "review_generation_manifest_sha256": _context(
            "REVIEW_GENERATION_MANIFEST_SHA256"
        ),
    }
    for key, context_name in (
        ("include_patterns", "INCLUDE_PATTERNS_JSON"),
        ("exclude_patterns", "EXCLUDE_PATTERNS_JSON"),
    ):
        values = _json_string_list(context_name)
        if values is not None:
            binding[key] = values
    for key, context_name in (
        ("project_type", "PROJECT_TYPE"),
        ("source_root", "SOURCE_ROOT"),
    ):
        value = _context(context_name)
        if value:
            binding[key] = value
    return binding


def _json_safe(result: Any) -> dict[str, Any]:
    """Keep provider-specific scalar types off the stdio transport."""
    return json.loads(json.dumps(result, ensure_ascii=False, default=str))


@server.tool(
    name="exploreReviewContext",
    description=(
        "Explore one exact sealed proposed-tree review neighborhood. The host binds "
        "the tenant, target snapshot, PR overlay, revisions, and current batch "
        "paths. Supply the concrete review question and optional symbol names. "
        "The result combines normalized graph nodes and edges through two hops, "
        "a frontier for focused continuation, tests, framework/plugin relations, "
        "and exact related-source windows. Use graph evidence to navigate and "
        "exact source to verify; bounded absence is not proof of absence."
    ),
    structured_output=True,
)
async def explore_review_context(
    question: str,
    focusPaths: list[str],
    focusSymbols: list[str] | None = None,
    maxRelations: Annotated[int, Field(ge=1, le=200)] = 32,
    maxSourceWindows: SourceWindows = 6,
    maxSourceCharacters: SourceCharacters = 12_000,
    tokenBudget: GraphTokenBudget = 8000,
) -> dict[str, Any]:
    """Delegate to the proposed-tree service with host-bound identity.

    ``focusPaths`` is present in the transport schema so the shared agent
    runtime can inject it. Stage 1 removes it from the model-visible schema and
    binds the exact batch paths on every call.
    """
    client = RagClient()
    try:
        return _json_safe(await client.explore_review_context(
            focus_paths=focusPaths,
            question=question,
            focus_symbols=focusSymbols or [],
            max_relations=maxRelations,
            max_source_windows=maxSourceWindows,
            max_source_characters=maxSourceCharacters,
            token_budget=tokenBudget,
            **_review_binding(),
        ))
    finally:
        await client.close()


@server.tool(
    name="getMinimalReviewContext",
    description=(
        "Return a compact proposed-tree summary for one concrete review "
        "question, plus bounded nodes/edges and suggested next operations. "
        "Use it for orientation when graph context is useful but the exact "
        "relationship target is not yet known. The host binds the batch paths "
        "and complete proposed-tree identity."
    ),
    structured_output=True,
)
async def get_minimal_review_context(
    question: str,
    focusPaths: list[str],
    focusSymbols: list[str] | None = None,
    maxRelations: Annotated[int, Field(ge=1, le=200)] = 25,
    detailLevel: GraphDetailLevel = "minimal",
    includeSource: bool = True,
    maxSourceWindows: SourceWindows = 4,
    maxSourceCharacters: SourceCharacters = 8_000,
    tokenBudget: GraphTokenBudget = 4000,
) -> dict[str, Any]:
    client = RagClient()
    try:
        return _json_safe(await client.minimal_review_context(
            focus_paths=focusPaths,
            question=question,
            focus_symbols=focusSymbols or [],
            max_relations=maxRelations,
            detail_level=normalize_detail_level(detailLevel),
            include_source=includeSource,
            max_source_windows=maxSourceWindows,
            max_source_characters=maxSourceCharacters,
            token_budget=tokenBudget,
            **_review_binding(),
        ))
    finally:
        await client.close()


@server.tool(
    name="getImpactRadius",
    description=(
        "Trace bounded weighted dependents and tests affected by the host-bound "
        "changed paths, or by precise optional targets, in the exact proposed "
        "tree. Use this when the review question is about blast radius."
    ),
    structured_output=True,
)
async def get_impact_radius(
    focusPaths: list[str],
    targets: list[str] | None = None,
    maxDepth: Annotated[int, Field(ge=0, le=6)] = 2,
    maxResults: Annotated[int, Field(ge=1, le=500)] = 100,
    detailLevel: GraphDetailLevel = "standard",
    includeSource: bool = True,
    maxSourceWindows: SourceWindows = 6,
    maxSourceCharacters: SourceCharacters = 12_000,
    tokenBudget: GraphTokenBudget = 4000,
) -> dict[str, Any]:
    client = RagClient()
    try:
        return _json_safe(await client.review_impact_radius(
            focus_paths=focusPaths,
            targets=targets or [],
            max_depth=maxDepth,
            max_results=maxResults,
            detail_level=normalize_detail_level(detailLevel),
            include_source=includeSource,
            max_source_windows=maxSourceWindows,
            max_source_characters=maxSourceCharacters,
            token_budget=tokenBudget,
            **_review_binding(),
        ))
    finally:
        await client.close()


@server.tool(
    name="traverseCodeGraph",
    description=(
        "Run a bounded BFS or DFS from one precise symbol, unit ID, or path in "
        "the exact proposed tree. Prefer queryCodeGraph for a known named "
        "relationship; use traversal when a multi-hop neighborhood is required."
    ),
    structured_output=True,
)
async def traverse_code_graph(
    start: str,
    focusPaths: list[str],
    direction: str = "both",
    strategy: str = "bfs",
    relationKinds: list[Annotated[str, Field(max_length=128)]] | None = None,
    maxDepth: Annotated[int, Field(ge=0, le=6)] = 3,
    maxResults: Annotated[int, Field(ge=1, le=500)] = 100,
    tokenBudget: GraphTokenBudget = 2_000,
    detailLevel: GraphDetailLevel = "standard",
    includeSource: bool = True,
    maxSourceWindows: SourceWindows = 6,
    maxSourceCharacters: SourceCharacters = 12_000,
) -> dict[str, Any]:
    client = RagClient()
    try:
        return _json_safe(await client.traverse_review_graph(
            focus_paths=focusPaths,
            start=start,
            direction=direction,
            strategy=strategy,
            relation_kinds=relationKinds or [],
            max_depth=maxDepth,
            max_results=maxResults,
            token_budget=tokenBudget,
            detail_level=normalize_detail_level(detailLevel),
            include_source=includeSource,
            max_source_windows=maxSourceWindows,
            max_source_characters=maxSourceCharacters,
            **_review_binding(),
        ))
    finally:
        await client.close()


@server.tool(
    name="getStructuralRelations",
    description=(
        "Return a compact relation neighborhood for exact repository paths. "
        "The result contains AST/plugin unit names, kinds, paths, line ranges, "
        "relation kinds, and unit IDs without bulk source chunks. Use it to "
        "identify a concrete related unit, then inspect that unit or its file."
    ),
    structured_output=True,
)
async def get_structural_relations(
    paths: list[str],
    maxRelations: Annotated[int, Field(ge=1, le=500)] = 80,
) -> dict[str, Any]:
    if not target_graph_revision(_context("REVISION"), _context("BASE_GENERATION_REVISION")):
        return {"status": "unavailable", "message": "No matching target-head graph generation"}
    client = RagClient()
    try:
        return _json_safe(await client.get_structural_relations(
            paths=paths,
            max_relations=maxRelations,
            **_binding(),
        ))
    finally:
        await client.close()


@server.tool(
    name="queryCodeGraph",
    description=(
        "Traverse one named structural relation around an exact unit ID, "
        "qualified symbol, or repository path. pattern must be one of "
        "callers_of, callees_of, references_to, imports_of, importers_of, "
        "children_of, tests_for, inheritors_of, triggers_of, triggered_by, "
        "publishers_of, listeners_of, handlers_of, endpoints_for, "
        "consumers_of, relations_of, "
        "framework_relations, symbol_search, file_search, or file_summary. "
        "file_search finds indexed paths with an exact case-sensitive suffix; "
        "follow nextCursor to check all candidates before choosing a path. Use a precise "
        "target; bounded absence is not proof that code is absent. If the "
        "response is ambiguous, inspect candidateCount, follow nextCursor only "
        "when another candidate page is needed, then retry with an exact "
        "candidate unit ID. Successful named responses expose resolvedUnits. "
        "For an oversized exact fact, pass evidenceId, field (source, target, or "
        "attributes), offset, and maxCharacters to page its unchanged value. "
        "In that mode pattern and target are ignored; follow contentWindow.nextOffset."
    ),
    structured_output=True,
)
async def query_code_graph(
    pattern: str = "relations_of",
    target: str = "",
    focusPaths: list[str] | None = None,
    maxResults: Annotated[int, Field(ge=1, le=100)] = 25,
    cursor: Annotated[int, Field(ge=0)] = 0,
    detailLevel: GraphDetailLevel = "standard",
    includeSource: bool = True,
    maxSourceWindows: SourceWindows = 6,
    maxSourceCharacters: SourceCharacters = 12_000,
    tokenBudget: GraphTokenBudget = 4000,
    evidenceId: str | None = None,
    field: Literal["source", "target", "attributes"] = "target",
    offset: Annotated[int, Field(ge=0)] = 0,
    maxCharacters: Annotated[int, Field(ge=1, le=60_000)] = 12_000,
) -> dict[str, Any]:
    client = RagClient()
    try:
        return _json_safe(await client.query_review_graph(
            pattern=pattern,
            target=target,
            evidence_id=evidenceId,
            field=field,
            offset=offset,
            max_characters=maxCharacters,
            focus_paths=focusPaths or [],
            max_results=maxResults,
            cursor=cursor,
            detail_level=normalize_detail_level(detailLevel),
            include_source=includeSource,
            max_source_windows=maxSourceWindows,
            max_source_characters=maxSourceCharacters,
            token_budget=tokenBudget,
            **_review_binding(),
        ))
    finally:
        await client.close()


@server.tool(
    name="getStructuralUnit",
    description=(
        "Open one structural unit by a unit ID returned by a proposed-tree graph "
        "operation. Copy the returned ID, or unit: plus its first 32 hexadecimal "
        "characters; do not reconstruct the hash tail. A prefix must identify "
        "exactly one unit in the bound generation. The unit includes exact proposed-tree source when represented "
        "and reports sourceEvidence accordingly. Use getReviewFileContent only "
        "for unrepresented code, needed whole-file bytes, or a missing range."
    ),
    structured_output=True,
)
async def get_structural_unit(
    unitId: str,
    focusPaths: list[str],
    offset: Annotated[int, Field(ge=0)] = 0,
    maxCharacters: Annotated[int, Field(ge=1, le=60_000)] = 12_000,
    tokenBudget: GraphTokenBudget = 4000,
) -> dict[str, Any]:
    client = RagClient()
    try:
        return _json_safe(await client.get_review_structural_unit(
            unit_id=unitId,
            focus_paths=focusPaths,
            offset=offset,
            max_characters=maxCharacters,
            token_budget=tokenBudget,
            **_review_binding(),
        ))
    finally:
        await client.close()


if __name__ == "__main__":
    server.run("stdio")
