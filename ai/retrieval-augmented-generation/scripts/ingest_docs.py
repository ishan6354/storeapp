import os
import glob
from config.config import get_settings
from utils.embeddings import EmbeddingsClient
from utils.vector_store import VectorStore
from .ingest import ingest_files
settings = get_settings()
def main():
    settings = get_settings()
    emb = EmbeddingsClient()
    vs = VectorStore()

    data_dir ="data/docs"
    paths = []
    for ext in ("*.txt", "*.md", "*.pdf"):
        paths.extend(glob.glob(os.path.join(data_dir, ext)))
    if not paths:
        print("No documents found in", data_dir)
        return

    ingest_files(paths, vs, emb,36, 12, 6, encoding_name="cl100k_base")
    print("Ingest complete. Documents upserted:")

if __name__ == "__main__":
    main()
