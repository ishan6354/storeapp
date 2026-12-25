# specify the path, it will turn them into embeddings and then save them in the db
from typing import List, Dict, Optional
import os
import uuid
from utils.embeddings import EmbeddingsClient
from langchain_text_splitters import TokenTextSplitter

def load_text_file(path: str) -> str:
    with open(path, "r", encoding="utf-8", errors="ignore") as f:
        return f.read()

def load_pdf_text(path: str) -> str:
    import PyPDF2
    text_pages = []
    with open(path, "rb") as f:
        reader = PyPDF2.PdfReader(f)
        for page in reader.pages:
            text_pages.append(page.extract_text() or "")
    return "\n".join(text_pages)

def chunk_text_with_langchain(
    text: str,
    chunk_size_tokens: int = 36,
    chunk_overlap_tokens: int = 12,
    encoding_name: Optional[str] = None
) -> List[Dict]:
    splitter = TokenTextSplitter(
        chunk_size=chunk_size_tokens,
        chunk_overlap=chunk_overlap_tokens,
        encoding_name=encoding_name
    )

    chunks = []
    texts = splitter.split_text(text)
    for idx, t in enumerate(texts):
        chunks.append({
            "id": str(uuid.uuid4()),
            "text": t,
            "chunk_index": idx
        })
    return chunks

def ingest_files(
    paths: List[str],
    vector_store,
    embeddings_client: EmbeddingsClient,
    chunk_size_tokens: int = 36,
    chunk_overlap_tokens: int = 12,
    batch_size: int = 6,
    encoding_name: Optional[str] = None
):
    docs_to_upsert = []

    for p in paths:
        ext = os.path.splitext(p)[1].lower()
        if ext in [".txt", ".md"]:
            text = load_text_file(p)
        elif ext == ".pdf":
            text = load_pdf_text(p)
        else:
            continue

        chunks = chunk_text_with_langchain(
            text,
            chunk_size_tokens=chunk_size_tokens,
            chunk_overlap_tokens=chunk_overlap_tokens,
            encoding_name=encoding_name
        )

        texts = [c["text"] for c in chunks]
        if not texts:
            continue

        embeddings = embeddings_client.embed(texts)

        for c, emb in zip(chunks, embeddings):
            docs_to_upsert.append({
                "id": c["id"],
                "text": c["text"],
                "embedding": emb,
                "meta": {"source": os.path.basename(p), "chunk_index": c.get("chunk_index")}
            })

    # upsert in batches
    batch = []
    for d in docs_to_upsert:
        batch.append(d)
        if len(batch) >= batch_size:
            vector_store.upsert(batch)
            batch = []
    if batch:
        vector_store.upsert(batch)
