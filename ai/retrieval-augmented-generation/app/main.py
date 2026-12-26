import logging

from contextlib import asynccontextmanager
from dotenv import load_dotenv

from fastapi import (
    Depends,
    FastAPI,
    HTTPException,
    Request,
)

from app.auth import require_internal_service

from app.schemas import (
    DeleteIndexVersionRequest,
    DeleteIndexVersionResponse,
)

from config.config import get_settings

from services.embedding_service import EmbeddingService
from services.vector_store import VectorStore, VectorStoreError


load_dotenv()

logger = logging.getLogger(__name__)


# ================================================================
# APPLICATION LIFECYCLE
# ================================================================

@asynccontextmanager
async def lifespan(app: FastAPI):

    settings = get_settings()

    embedding_service = None
    vector_store = None

    app.state.ready = False

    try:

        if not settings.storeapp_rag_shared_token:
            raise RuntimeError(
                "STOREAPP_RAG_SHARED_TOKEN is not configured."
            )

        # --------------------------------------------------------
        # EMBEDDING SERVICE
        # --------------------------------------------------------

        embedding_service = EmbeddingService(
            api_key=settings.openai_api_key,
            model=settings.embedding_model,
            dimensions=settings.embedding_dim,
            batch_size=settings.embedding_batch_size,
            max_batch_tokens=settings.embedding_batch_token_limit,
            max_input_tokens=settings.embedding_max_input_tokens,
            timeout_seconds=settings.embedding_timeout_seconds,
            max_retries=settings.embedding_max_retries,
        )

        # --------------------------------------------------------
        # QDRANT
        # --------------------------------------------------------

        vector_store = VectorStore(
            url=settings.qdrant_url,
            collection_name=settings.qdrant_collection_name,
            vector_size=settings.embedding_dim,
            timeout=settings.qdrant_timeout_seconds,
            upsert_batch_size=settings.qdrant_upsert_batch_size,
        )

        # --------------------------------------------------------
        # APPLICATION STATE
        # --------------------------------------------------------

        app.state.settings = settings
        app.state.embedding_service = embedding_service
        app.state.vector_store = vector_store

        app.state.ready = True

        logger.info(
            "StoreApp RAG service initialized successfully."
        )

        yield

    finally:

        app.state.ready = False

        if vector_store is not None:
            vector_store.close()

        if embedding_service is not None:

            embedding_client = getattr(
                embedding_service,
                "client",
                None,
            )

            close_client = getattr(
                embedding_client,
                "close",
                None,
            )

            if callable(close_client):
                close_client()

        logger.info("StoreApp RAG service shut down.")


# ================================================================
# FASTAPI APPLICATION
# ================================================================

app = FastAPI(
    title="StoreApp RAG Service",
    description="Internal document indexing and retrieval service.",
    version="1.0.0",
    lifespan=lifespan,
)


# ================================================================
# LIVENESS
# ================================================================

@app.get("/health")
async def health():

    return {
        "status": "UP",
        "service": "storeapp-rag",
    }


# ================================================================
# READINESS
# ================================================================

@app.get("/ready")
async def readiness(request: Request):

    if not getattr(request.app.state, "ready", False):

        raise HTTPException(
            status_code=503,
            detail="RAG service is not ready.",
        )

    vector_store = request.app.state.vector_store

    if not vector_store.health_check():

        raise HTTPException(
            status_code=503,
            detail="Qdrant is not available.",
        )

    return {
        "status": "READY",
        "service": "storeapp-rag",
        "dependencies": {
            "qdrant": "UP",
            "embedding_client": "INITIALIZED",
            "internal_authentication": "CONFIGURED",
        },
    }


# ================================================================
# VERSION-SPECIFIC QDRANT DELETION
# ================================================================

@app.post(
    "/api/v1/rag/documents/delete",
    response_model=DeleteIndexVersionResponse,
)
async def delete_index_version(
        body: DeleteIndexVersionRequest,
        request: Request,
        _: None = Depends(require_internal_service),
):
    """
    Delete exactly one indexing version.

    The Java coordinator calls this endpoint after PostgreSQL
    marks the corresponding version FAILED or SUPERSEDED.
    """

    vector_store = request.app.state.vector_store

    try:

        deleted_points = vector_store.delete_index_version(
            owner_id=str(body.owner_id),
            object_id=str(body.object_id),
            index_version_id=str(body.index_version_id),
            source_type=body.source_type,
        )

    except VectorStoreError:

        logger.exception(
            "Unable to delete Qdrant indexing version."
        )

        raise HTTPException(
            status_code=503,
            detail="Qdrant cleanup is temporarily unavailable.",
        )

    return DeleteIndexVersionResponse(
        index_version_id=body.index_version_id,
        deleted_points=deleted_points,
        status="COMPLETED",
    )