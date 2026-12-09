"""知识库检索：字符 n-gram BM25 + 元数据过滤。

不引入额外中间件，也不强依赖 pgvector：
    - 中文按 2-gram 切分，英文/编号按单词切分，避免中文分词器缺失导致检索失效；
    - 仅加载 active 切片，按角色/分区范围二次过滤；
    - 结果带 sourceRef 与 snippet，直接用于回答引用与数字溯源。
"""

from __future__ import annotations

import logging
import math
import re
import threading
import time
from dataclasses import dataclass, field

from waternet_ai.config import AppConfig

logger = logging.getLogger(__name__)

_CACHE_TTL_SEC = 60.0
_TOKEN_RE = re.compile(r"[a-z][a-z0-9_:.-]*|\d+(?:\.\d+)?|[\u4e00-\u9fa5]+")
_STOP_CHARS = set("的了是在和与及或对把被这那个什么怎么如何为什么吗呢啊请帮我一下")

_DOMAIN_ALIASES = {
    "ALGO": "DOMAIN-ALGO",
    "EVIDENCE": "DOMAIN-EVIDENCE",
    "METRIC": "DOMAIN-METRIC",
    "OPS": "DOMAIN-OPS",
}


@dataclass(slots=True)
class RetrievedChunk:
    chunk_id: str
    doc_id: str
    domain: str
    title: str
    section_path: str
    source_ref: str
    content: str
    score: float = 0.0
    snippet: str = ""

    def citation(self) -> dict:
        return {
            "chunkId": self.chunk_id,
            "title": self.title,
            "section": self.section_path,
            "sourceRef": self.source_ref,
            "domain": self.domain,
            "snippet": self.snippet or self.content[:220],
        }


@dataclass(slots=True)
class _Index:
    chunks: list[dict] = field(default_factory=list)
    tokenized: list[list[str]] = field(default_factory=list)
    df: dict[str, int] = field(default_factory=dict)
    avg_len: float = 1.0
    loaded_at: float = 0.0


def tokenize(text: str) -> list[str]:
    if not text:
        return []
    tokens: list[str] = []
    for match in _TOKEN_RE.finditer(text.lower()):
        piece = match.group(0)
        if "\u4e00" <= piece[0] <= "\u9fff":
            chars = [ch for ch in piece if ch not in _STOP_CHARS]
            if len(chars) == 1:
                tokens.append(chars[0])
            else:
                tokens.extend(chars[i] + chars[i + 1] for i in range(len(chars) - 1))
                if len(chars) <= 6:
                    tokens.append("".join(chars))
        else:
            tokens.append(piece)
    return tokens


class KnowledgeBase:
    """进程内 BM25 检索器，DB 不可用时自动降级为空知识库。"""

    _lock = threading.Lock()
    _index = _Index()

    def __init__(self, config: AppConfig) -> None:
        self._config = config

    # ── 加载 ───────────────────────────────────────────────
    def _load(self) -> _Index:
        now = time.time()
        if self._index.chunks and now - self._index.loaded_at < _CACHE_TTL_SEC:
            return self._index
        with self._lock:
            now = time.time()
            if self._index.chunks and now - self._index.loaded_at < _CACHE_TTL_SEC:
                return self._index
            try:
                rows = self._fetch_rows()
            except Exception as exc:  # noqa: BLE001 - 检索失败不应阻塞问答
                logger.warning("知识库加载失败，本轮无引用: %s", exc)
                return self._index
            tokens = [tokenize(f"{row['title']} {row['keywords']} {row['content']}") for row in rows]
            df: dict[str, int] = {}
            for token_list in tokens:
                for token in set(token_list):
                    df[token] = df.get(token, 0) + 1
            avg_len = sum(len(t) for t in tokens) / max(len(tokens), 1)
            self._index = _Index(
                chunks=rows,
                tokenized=tokens,
                df=df,
                avg_len=max(avg_len, 1.0),
                loaded_at=now,
            )
            logger.info("知识库已加载: %d 条切片", len(rows))
            return self._index

    def _fetch_rows(self) -> list[dict]:
        import psycopg2
        from psycopg2.extras import RealDictCursor

        conn = psycopg2.connect(
            host=self._config.pg_host,
            port=self._config.pg_port,
            dbname=self._config.pg_db,
            user=self._config.pg_user,
            password=self._config.pg_password,
            connect_timeout=3,
        )
        try:
            with conn.cursor(cursor_factory=RealDictCursor) as cur:
                cur.execute(
                    """
                    SELECT chunk_id, doc_id, domain, title, section_path,
                           source_ref, content, keywords, role_scope, zone_scope,
                           sensitivity
                    FROM kb_chunk
                    WHERE status = 'active'
                    """
                )
                return [dict(row) for row in cur.fetchall()]
        finally:
            conn.close()

    @classmethod
    def invalidate(cls) -> None:
        cls._index = _Index()

    # ── 检索 ───────────────────────────────────────────────
    def retrieve(
        self,
        query: str,
        *,
        role_codes: list[str] | None = None,
        zone_id: int | None = None,
        domains: list[str] | None = None,
        top_k: int | None = None,
    ) -> list[RetrievedChunk]:
        index = self._load()
        if not index.chunks or not query.strip():
            return []

        allowed_domains = {
            _DOMAIN_ALIASES.get(domain.upper(), domain.upper()) for domain in (domains or [])
        }
        roles = set(role_codes or ["NORMAL_USER", "SUPER_ADMIN"])
        query_tokens = tokenize(query)
        if not query_tokens:
            return []
        query_terms = set(query_tokens)
        top_k = top_k or self._config.agent_top_k

        scored: list[RetrievedChunk] = []
        total = len(index.chunks)
        k1, b = 1.2, 0.75
        for position, row in enumerate(index.chunks):
            if allowed_domains and row["domain"] not in allowed_domains:
                continue
            if not self._visible(row, roles, zone_id):
                continue
            tokens = index.tokenized[position]
            if not tokens:
                continue
            length = len(tokens)
            counts: dict[str, int] = {}
            for token in tokens:
                counts[token] = counts.get(token, 0) + 1
            score = 0.0
            for term in query_terms:
                freq = counts.get(term, 0)
                if not freq:
                    continue
                df = index.df.get(term, 0)
                idf = math.log(1 + (total - df + 0.5) / (df + 0.5))
                score += idf * (freq * (k1 + 1)) / (
                    freq + k1 * (1 - b + b * length / index.avg_len)
                )
            if not score:
                continue
            title = row["title"] or ""
            if any(term in title for term in query_terms):
                score *= 1.35
            if any(term in (row["keywords"] or "") for term in query_terms):
                score *= 1.15
            scored.append(
                RetrievedChunk(
                    chunk_id=row["chunk_id"],
                    doc_id=row["doc_id"],
                    domain=row["domain"],
                    title=title,
                    section_path=row["section_path"],
                    source_ref=row["source_ref"],
                    content=row["content"],
                    score=score,
                    snippet=_snippet(row["content"], query_terms),
                )
            )
        scored.sort(key=lambda item: item.score, reverse=True)
        return scored[: max(top_k, 1)]

    @staticmethod
    def _visible(row: dict, roles: set[str], zone_id: int | None) -> bool:
        scopes = row.get("role_scope") or ["NORMAL_USER", "SUPER_ADMIN"]
        if isinstance(scopes, str):
            scopes = [scopes]
        if roles and not (set(scopes) & roles):
            return False
        zones = row.get("zone_scope") or ["*"]
        if isinstance(zones, str):
            zones = [zones]
        if "*" not in zones and zone_id is not None:
            return str(zone_id) in {str(zone) for zone in zones}
        return True


def _snippet(content: str, terms: set[str], width: int = 240) -> str:
    plain = re.sub(r"\s+", " ", content)
    position = -1
    for term in terms:
        found = plain.find(term)
        if found >= 0 and (position < 0 or found < position):
            position = found
    if position < 0:
        return plain[:width]
    start = max(0, position - width // 3)
    return plain[start : start + width]