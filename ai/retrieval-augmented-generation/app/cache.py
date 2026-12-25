import hashlib
import time
from typing import Optional, Dict, Any
import fakeredis
class ResponseCache:
    def __init__(self, ttl_seconds: int = 300, max_entries: int = 1000):
        self.ttl = ttl_seconds
        self.max_entries = max_entries
        self._redis = fakeredis.FakeRedis()
        self._hits = 0
        self._misses = 0

    def _normalize(self, text: str) -> str:
        return " ".join(text.lower().strip().split())

    def _make_key(self, query: str, top_doc_ids: Optional[list[str]] = None) -> str:
        normalized = self._normalize(query)
        docs_part = ",".join(top_doc_ids) if top_doc_ids else ""
        raw = f"{normalized}|{docs_part}"
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()

    def get_with_meta(self, query: str, top_doc_ids: Optional[list[str]] = None) -> Optional[Dict[str, Any]]:
        key = self._make_key(query, top_doc_ids)
        entry = self._redis.hgetall(key)
        if not entry:
            self._misses += 1
            return None
        self._hits += 1
        decoded = {k.decode("utf-8"): v.decode("utf-8") for k, v in entry.items()}
        if "sources" in decoded:
            decoded["sources"] = decoded["sources"].split(",") if decoded["sources"] else []
        if "top_doc_ids" in decoded:
            decoded["top_doc_ids"] = decoded["top_doc_ids"].split(",") if decoded["top_doc_ids"] else []
        return decoded

    def set(self, query: str, response: str, top_doc_ids: Optional[list[str]] = None,
             sources: Optional[list[str]] = None) -> None:
        key = self._make_key(query, top_doc_ids)
        entry = {
            "response": response,
            "timestamp": str(time.time()),
            "query": query,
            "top_doc_ids": ",".join(top_doc_ids or []),
            "sources": ",".join(sources or []),
        }
        self._redis.hmset(key, entry)
        self._redis.expire(key, self.ttl)

        keys = self._redis.keys("*")
        if len(keys) > self.max_entries:
            timestamps = [(k, float(self._redis.hget(k, "timestamp") or 0)) for k in keys]
            timestamps.sort(key=lambda x: x[1])
            for k, _ in timestamps[:len(keys) - self.max_entries]:
                self._redis.delete(k)
