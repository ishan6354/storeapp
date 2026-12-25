#upsert query delete
from typing import List, Dict, Optional
from config.config import Settings
from chromadb import Client
from .embeddings import EmbeddingsClient
import chromadb
from chromadb.utils import embedding_functions

settings = Settings()
embeddings_client = EmbeddingsClient()

class VectorStore:

    def __init__(self, collection_name: str = "rag_docs"):
        client = chromadb.PersistentClient(path="scripts/db")
        openai_ef = embedding_functions.OpenAIEmbeddingFunction(
            api_key=settings.openai_api_key,
            model_name="text-embedding-3-small",
        )

        self.collection = client.get_or_create_collection(
            name=collection_name,
            embedding_function=openai_ef,
        )

    def upsert(self, docs: List[Dict]) -> None:
        if not docs:
            return

        # Filter out docs that have neither text nor precomputed embedding
        filtered_docs = []
        for d in docs:
            has_text = bool(d.get("text"))
            has_embedding = d.get("embedding") is not None
            if has_text or has_embedding:
                filtered_docs.append(d)

        if not filtered_docs:
            return

        ids = [str(d["id"]) for d in filtered_docs]
        texts = [d.get("text", "") for d in filtered_docs]
        metas = [d.get("meta", {}) for d in filtered_docs]

        embeddings = None
        if all(d.get("embedding") is not None for d in filtered_docs):
            embeddings = [d["embedding"] for d in filtered_docs]

        upsert_kwargs = {"ids": ids, "documents": texts, "metadatas": metas}
        if embeddings is not None:
            upsert_kwargs["embeddings"] = embeddings

        self.collection.upsert(**upsert_kwargs)



    def query(
        self,
        embedding: Optional[List[float]] = None,
        query_text: Optional[str] = None,
        top_k: int = settings.retriever_top_k,
        filters: Optional[Dict] = None,
    ) -> List[Dict]:
        if query_text:
            results = self.collection.query(query_texts=[query_text], n_results=top_k, where=filters)
        elif embedding:
            results = self.collection.query(query_embeddings=[embedding], n_results=top_k, where=filters)
        else:
            return []

        out = []
        ids_list = results.get("ids", [])
        docs_list = results.get("documents", [])
        metas_list = results.get("metadatas", [])
        dists_list = results.get("distances", [])

        for q_idx in range(len(ids_list)):
            ids = ids_list[q_idx] or []
            docs = docs_list[q_idx] or []
            metas = metas_list[q_idx] or []
            dists = dists_list[q_idx] or [None] * len(ids)
            for i, doc_id in enumerate(ids):
                dist = dists[i]
                score = float(dist) if dist is not None else None
                out.append({
                    "id": doc_id,
                    "text": docs[i],
                    "score": score,
                    "meta": metas[i] or {},
                })
        return out

    def delete(self, ids: List[str]) -> int:
        if not ids:
            return 0
        self.collection.delete(ids=ids)
        return len(ids)
