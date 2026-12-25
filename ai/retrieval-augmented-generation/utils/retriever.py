#retrives the top k results for the query after turning the query into emb
from typing import List, Dict, Optional
from .vector_store import VectorStore
from .embeddings import EmbeddingsClient

class Retriever:
    def __init__(self, vector_store: VectorStore, embeddings: EmbeddingsClient, top_k: int = 5):
        self.vs = vector_store
        self.emb = embeddings
        self.top_k = top_k

    def retrieve(self, query: str, top_k: Optional[int] = None, filters: Optional[dict] = None) -> List[Dict]:
        top_k = top_k or self.top_k
        q_emb = self.emb.embed([query])[0]
        candidates = self.vs.query(q_emb, top_k=top_k, filters=filters)
        return candidates
