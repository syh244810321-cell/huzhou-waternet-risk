"""知识库导入：把 README/docs/代码常量切成可检索的知识切片。

用法：
    python -m waternet_ai.kb.importer            # 增量导入（按文档覆盖）
    python -m waternet_ai.kb.importer --force    # 清空后全量重建
    python -m waternet_ai.kb.importer --stats    # 只看当前知识库统计

切分策略：
    - Markdown 按标题层级切分，表格逐行拆成独立切片，正文按段落打包（≤700 字）；
    - source_ref 保留文件名与起始行号，回答引用可回溯；
    - 领域按所属文档与章节标题自动归类，供检索时做域过滤。
"""

from __future__ import annotations

import argparse
import hashlib
import logging
import re
import sys
from dataclasses import dataclass
from datetime import date, datetime
from pathlib import Path

from waternet_ai.config import PROJECT_ROOT, AppConfig

logger = logging.getLogger(__name__)

DOMAIN_ALGO = "DOMAIN-ALGO"
DOMAIN_EVIDENCE = "DOMAIN-EVIDENCE"
DOMAIN_METRIC = "DOMAIN-METRIC"
DOMAIN_OPS = "DOMAIN-OPS"

MAX_CHUNK_CHARS = 700

_HEADING_RE = re.compile(r"^(#{1,6})\s+(.*)$")
_SENTENCE_RE = re.compile(r"(?<=[。！？；.!?])")

_DOMAIN_RULES: list[tuple[str, str]] = [
    ("算法判据", DOMAIN_ALGO),
    ("判据", DOMAIN_ALGO),
    ("阈值", DOMAIN_ALGO),
    ("门限", DOMAIN_ALGO),
    ("漏损定位", DOMAIN_ALGO),
    ("定位", DOMAIN_ALGO),
    ("置信度", DOMAIN_ALGO),
    ("证据", DOMAIN_ALGO),
    ("噪声", DOMAIN_ALGO),
    ("baseline", DOMAIN_ALGO),
    ("基准", DOMAIN_METRIC),
    ("验收", DOMAIN_METRIC),
    ("指标", DOMAIN_METRIC),
    ("口径", DOMAIN_METRIC),
    ("检出", DOMAIN_METRIC),
    ("工单", DOMAIN_EVIDENCE),
    ("影像", DOMAIN_EVIDENCE),
    ("建单", DOMAIN_EVIDENCE),
    ("启动", DOMAIN_OPS),
    ("部署", DOMAIN_OPS),
    ("排障", DOMAIN_OPS),
    ("端口", DOMAIN_OPS),
    ("协议", DOMAIN_OPS),
    ("账号", DOMAIN_OPS),
    ("演示", DOMAIN_OPS),
    ("检查", DOMAIN_OPS),
    ("接口", DOMAIN_OPS),
]

_CODE_SOURCES = [
    "ai-python/waternet_ai/leak_analyzer.py",
]

# 设计文档含评测样例与内部拒答规则，导入后会被问答自引（答"阈值是多少"却返回评测示例），
# 因此不作为用户知识源；其实现说明已在 README 中覆盖。
_EXCLUDED_DOCS = {"docs/智能体与知识库设计.md"}


@dataclass(slots=True)
class ChunkDraft:
    doc_id: str
    domain: str
    title: str
    section_path: str
    source_type: str
    source_ref: str
    content: str
    keywords: str
    sensitivity: str = "internal"
    review_status: str = "reviewed"


def _classify(path: str, section: str, content: str) -> str:
    haystack = f"{path} {section}".lower()
    if "leak_analyzer" in path or "algorithm" in path:
        return DOMAIN_ALGO
    for keyword, domain in _DOMAIN_RULES:
        if keyword.lower() in haystack:
            return domain
    if "readme" in path.lower():
        # README 未命中标题关键词时，按内容兜底
        for keyword, domain in _DOMAIN_RULES:
            if keyword in content:
                return domain
    return DOMAIN_OPS


def _keywords(text: str, limit: int = 40) -> str:
    tokens: list[str] = []
    tokens.extend(re.findall(r"[A-Za-z][A-Za-z0-9_:.-]{1,30}", text))
    chinese = re.findall(r"[\u4e00-\u9fa5]{2,}", text)
    for word in chinese:
        if len(word) <= 6:
            tokens.append(word)
        else:
            tokens.extend(word[i : i + 2] for i in range(0, len(word) - 1, 2))
    seen: set[str] = set()
    result: list[str] = []
    for token in tokens:
        token = token.strip()
        if len(token) < 2 or token.lower() in seen:
            continue
        seen.add(token.lower())
        result.append(token)
        if len(result) >= limit:
            break
    return " ".join(result)


def _hard_split(text: str, limit: int = MAX_CHUNK_CHARS) -> list[str]:
    if len(text) <= limit:
        return [text]
    parts = [part for part in _SENTENCE_RE.split(text) if part]
    result: list[str] = []
    buffer = ""
    for part in parts:
        if len(buffer) + len(part) <= limit:
            buffer += part
            continue
        if buffer:
            result.append(buffer)
        while len(part) > limit:
            result.append(part[:limit])
            part = part[limit:]
        buffer = part
    if buffer:
        result.append(buffer)
    return result


def _markdown_blocks(text: str) -> list[tuple[int, str, str]]:
    """返回 (起始行号, 章节路径, 文本块)。标题只更新章节路径，不单独成块。"""
    lines = text.splitlines()
    stack: list[tuple[int, str]] = []
    blocks: list[tuple[int, str, str]] = []
    buffer: list[str] = []
    buffer_start = 1
    fence = False

    def section_path() -> str:
        return " / ".join(title for _, title in stack)

    def flush() -> None:
        nonlocal buffer, buffer_start
        body = "\n".join(buffer).strip()
        if body:
            blocks.append((buffer_start, section_path(), body))
        buffer = []

    index = 0
    while index < len(lines):
        line = lines[index]
        raw = line.rstrip()
        if raw.startswith("```"):
            fence = not fence
            buffer.append(raw)
            index += 1
            continue
        if not fence:
            heading = _HEADING_RE.match(raw)
            if heading:
                flush()
                level = len(heading.group(1))
                while stack and stack[-1][0] >= level:
                    stack.pop()
                stack.append((level, heading.group(2).strip()))
                buffer_start = index + 2
                index += 1
                continue
            if raw.startswith("|"):
                flush()
                table_lines: list[str] = []
                start = index + 1
                while index < len(lines) and lines[index].lstrip().startswith("|"):
                    table_lines.append(lines[index].rstrip())
                    index += 1
                if len(table_lines) >= 2:
                    header = "\n".join(table_lines[:2])
                    for row in table_lines[2:]:
                        blocks.append((start, section_path(), f"{header}\n{row}"))
                else:
                    blocks.append((start, section_path(), "\n".join(table_lines)))
                continue
            if not raw.strip():
                flush()
                buffer_start = index + 2
                index += 1
                continue
        if not buffer:
            buffer_start = index + 1
        buffer.append(raw)
        index += 1
    flush()
    return blocks


def _pack(doc_id: str, path_label: str, blocks: list[tuple[int, str, str]],
          source_type: str) -> list[ChunkDraft]:
    drafts: list[ChunkDraft] = []
    for line_no, section, body in blocks:
        pieces = _hard_split(body)
        for piece in pieces:
            piece = piece.strip()
            if len(piece) < 20:
                continue
            title = section.split(" / ")[-1] if section else Path(path_label).stem
            content = f"【{section}】\n{piece}" if section else piece
            drafts.append(
                ChunkDraft(
                    doc_id=doc_id,
                    domain=_classify(path_label, section, piece),
                    title=title[:250],
                    section_path=section[:500],
                    source_type=source_type,
                    source_ref=f"{path_label}#L{line_no}",
                    content=content,
                    keywords=_keywords(f"{section} {piece}"),
                )
            )
    return drafts


def _doc_drafts(relative_path: str) -> list[ChunkDraft]:
    path = Path(PROJECT_ROOT).parent / relative_path
    if not path.exists():
        return []
    text = path.read_text(encoding="utf-8", errors="replace")
    blocks = _markdown_blocks(text)
    return _pack(relative_path, relative_path, blocks, "DOC")


def _code_drafts(relative_path: str) -> list[ChunkDraft]:
    """把代码模块头部的常量与注释整理为一条算法口径切片。"""
    path = Path(PROJECT_ROOT).parent / relative_path
    if not path.exists():
        return []
    lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    keep: list[str] = []
    for line in lines[:160]:
        if re.match(r"^[A-Z][A-Z0-9_]{2,}\s*=", line) or line.startswith("#"):
            keep.append(line.strip())
    if not keep:
        return []
    content = "【代码常量】\n" + "\n".join(keep)
    return [
        ChunkDraft(
            doc_id=relative_path,
            domain=DOMAIN_ALGO,
            title="漏损研判阈值与常量",
            section_path="代码常量",
            source_type="CODE",
            source_ref=f"{relative_path}#L1",
            content=content[:1800],
            keywords=_keywords(content),
        )
    ]


def collect_drafts() -> list[ChunkDraft]:
    docs = ["README.md"]
    docs_dir = Path(PROJECT_ROOT).parent / "docs"
    if docs_dir.exists():
        docs.extend(f"docs/{p.name}" for p in sorted(docs_dir.glob("*.md")))
    docs = [item for item in docs if item not in _EXCLUDED_DOCS]
    drafts: list[ChunkDraft] = []
    for relative in docs:
        drafts.extend(_doc_drafts(relative))
    for relative in _CODE_SOURCES:
        drafts.extend(_code_drafts(relative))
    return drafts


def _chunk_id(draft: ChunkDraft) -> str:
    raw = f"{draft.doc_id}|{draft.section_path}|{draft.content}"
    return hashlib.sha1(raw.encode("utf-8")).hexdigest()[:24]


def _connect(config: AppConfig):
    import psycopg2

    return psycopg2.connect(
        host=config.pg_host,
        port=config.pg_port,
        dbname=config.pg_db,
        user=config.pg_user,
        password=config.pg_password,
        connect_timeout=3,
    )


def _ensure_table(cur) -> None:
    cur.execute(
        """
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = 'public' AND table_name = 'kb_chunk'
        """
    )
    if cur.fetchone() is None:
        raise RuntimeError(
            "kb_chunk 表不存在，请先执行 db/agent_qa_migration.sql"
        )


def import_all(config: AppConfig | None = None, force: bool = False) -> dict:
    config = config or AppConfig.load()
    drafts = collect_drafts()
    if not drafts:
        return {"documents": 0, "chunks": 0}

    conn = _connect(config)
    try:
        with conn.cursor() as cur:
            _ensure_table(cur)
            if force:
                cur.execute("TRUNCATE TABLE kb_chunk")
            doc_ids = sorted({draft.doc_id for draft in drafts})
            if doc_ids:
                cur.execute("DELETE FROM kb_chunk WHERE doc_id = ANY(%s)", (doc_ids,))
            version = date.today()
            for draft in drafts:
                cur.execute(
                    """
                    INSERT INTO kb_chunk (
                        chunk_id, doc_id, domain, title, section_path, source_type,
                        source_ref, version, effective_from, status, zone_scope,
                        role_scope, sensitivity, content, keywords, owner,
                        review_status, updated_at
                    ) VALUES (
                        %s, %s, %s, %s, %s, %s,
                        %s, %s, %s, 'active', '["*"]'::jsonb,
                        '["SUPER_ADMIN","NORMAL_USER"]'::jsonb, %s, %s, %s,
                        '算法负责人', %s, NOW()
                    )
                    ON CONFLICT (chunk_id) DO UPDATE SET
                        content = EXCLUDED.content,
                        keywords = EXCLUDED.keywords,
                        domain = EXCLUDED.domain,
                        title = EXCLUDED.title,
                        section_path = EXCLUDED.section_path,
                        source_ref = EXCLUDED.source_ref,
                        version = EXCLUDED.version,
                        updated_at = NOW()
                    """,
                    (
                        _chunk_id(draft),
                        draft.doc_id,
                        draft.domain,
                        draft.title,
                        draft.section_path,
                        draft.source_type,
                        draft.source_ref,
                        version,
                        version,
                        draft.sensitivity,
                        draft.content,
                        draft.keywords,
                        draft.review_status,
                    ),
                )
        conn.commit()
    finally:
        conn.close()
    stats = {"documents": len({draft.doc_id for draft in drafts}), "chunks": len(drafts)}
    logger.info("知识库导入完成: %s", stats)
    return stats


def stats(config: AppConfig | None = None) -> dict:
    config = config or AppConfig.load()
    conn = _connect(config)
    try:
        with conn.cursor() as cur:
            _ensure_table(cur)
            cur.execute("SELECT COUNT(*), COUNT(DISTINCT doc_id) FROM kb_chunk WHERE status = 'active'")
            chunks, docs = cur.fetchone()
            cur.execute("SELECT domain, COUNT(*) FROM kb_chunk GROUP BY domain ORDER BY domain")
            domains = {row[0]: row[1] for row in cur.fetchall()}
    finally:
        conn.close()
    return {"chunks": int(chunks), "documents": int(docs), "domains": domains}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="导入智能问答知识库")
    parser.add_argument("--force", action="store_true", help="清空后全量重建")
    parser.add_argument("--stats", action="store_true", help="仅输出统计")
    args = parser.parse_args(argv)

    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    try:
        if args.stats:
            print(stats())
        else:
            print(import_all(force=args.force))
            print(stats())
    except Exception as exc:  # noqa: BLE001 - CLI 需要把错误直接反馈给用户
        logger.error("知识库导入失败: %s", exc)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())