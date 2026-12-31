import logging
import uuid
import tempfile

from pathlib import Path
from typing import Literal
from uuid import UUID
from app.cache import ResponseCache
from contextlib import asynccontextmanager
from dotenv import load_dotenv
from services.retrieval_service import RetrievalService
from services.answer_generation_service import (
    AnswerGenerationError,
    AnswerGenerationService,
)

from fastapi import (
    Depends,
    FastAPI,
    File,
    Form,
    HTTPException,
    Request,
    UploadFile,
)

from app.auth import require_internal_service

from app.schemas import (
    DeleteIndexVersionRequest,
    DeleteIndexVersionResponse,
    IndexDocumentResponse,
    IndexImageRequest,
    IndexImageResponse,
    RetrievalRequest,
    RetrievalResponse,
    AnswerRequest,
    AnswerResponse,
    ReconcileAiUsageReservationRequest,
    ReconcileAiUsageReservationResponse,
)

from config.config import get_settings

from parsers.base import DocumentParseError
from parsers.registry import DocumentParserRegistry

from services.embedding_service import EmbeddingService
from services.ingestion_service import (
    DocumentChecksumMismatchError,
    IngestionService,
    IngestionServiceError,
)
from services.indexing_lifecycle import (
    IndexingAttemptStale,
    IndexingLifecycleCoordinator,
    IndexingLifecycleUnavailable,
    IndexingVersionTerminal,
)
from services.vector_store import VectorStore, VectorStoreError
from services.ai_usage_accounting import (
    AiUsageAccountingService,
    UsageAccountingUnavailable,
    UsageIdempotencyConflict,
    UsageReservationStateError,
)
from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)
from services.ai_usage_recovery_worker import AiUsageRecoveryWorker
from utils.chunking import DocumentChunker


load_dotenv()

logger = logging.getLogger(__name__)

# Enforce StoreApp's maximum RAG document indexing size: 25 MiB.
MAX_INDEXING_UPLOAD_BYTES = 25 * 1024 * 1024

# Uploads are copied and processed in bounded blocks.
INDEXING_UPLOAD_BUFFER_SIZE = 64 * 1024

SUPPORTED_INDEXING_EXTENSIONS = frozenset({
    ".pdf",
    ".txt",
    ".md",
})


# ================================================================
# APPLICATION LIFECYCLE
# ================================================================

@asynccontextmanager
async def lifespan(app: FastAPI):

    settings = get_settings()

    embedding_service = None
    vector_store = None
    response_cache = None
    ingestion_service = None
    indexing_lifecycle = None
    ai_usage_accounting = None
    ai_usage_recovery_worker = None

    app.state.ready = False



    try:

        if not settings.storeapp_rag_shared_token:
            raise RuntimeError(
                "STOREAPP_RAG_SHARED_TOKEN is not configured."
            )

        # Mandatory Redis coordination for indexing lifecycle.
        indexing_lifecycle = IndexingLifecycleCoordinator(
            redis_url=settings.redis_url,
        )

        indexing_lifecycle.ping()
        indexing_lifecycle.verify_durable_configuration()

        logger.info(
            "Indexing lifecycle coordination initialized."
        )

            # --------------------------------------------------------
        # REDIS RESPONSE CACHE
        # --------------------------------------------------------

        response_cache = ResponseCache(
            redis_url=settings.redis_url,
            ttl_seconds=settings.cache_ttl_seconds,
        )

        if not response_cache.ping():
            logger.warning(
                "Redis is unavailable. RAG will continue without caching."
            )

        # --------------------------------------------------------
        # AI USAGE ACCOUNTING
        # --------------------------------------------------------

        ai_usage_accounting = AiUsageAccountingService(
            redis_url=settings.redis_url,
        )

        ai_usage_accounting.ping()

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
            usage_accounting=ai_usage_accounting,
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


        retrieval_service = RetrievalService(
            embedding_service=embedding_service,
            vector_store=vector_store,
            response_cache=response_cache,
            image_score_threshold=settings.image_retrieval_min_score,
        )

        # Reuse the existing OpenAI client for answer generation.
        answer_generation_service = AnswerGenerationService(
            client=embedding_service.client,
            model=settings.model,
            usage_accounting=ai_usage_accounting,
        )

        # --------------------------------------------------------
        # DOCUMENT INGESTION PIPELINE
        # --------------------------------------------------------

        parser_registry = DocumentParserRegistry()
        document_chunker = DocumentChunker()

        ingestion_service = IngestionService(
            parser_registry=parser_registry,
            chunker=document_chunker,
            embedding_service=embedding_service,
            vector_store=vector_store,
        )

        # --------------------------------------------------------
        # AI USAGE RESERVATION RECOVERY
        # --------------------------------------------------------


        ai_usage_recovery_worker = AiUsageRecoveryWorker(
            accounting_service=ai_usage_accounting,
            interval_seconds=30.0,
            batch_size=100,
        )

        ai_usage_recovery_worker.start()

        # --------------------------------------------------------
        # APPLICATION STATE
        # --------------------------------------------------------

        app.state.settings = settings
        app.state.embedding_service = embedding_service
        app.state.vector_store = vector_store
        app.state.response_cache = response_cache
        app.state.retrieval_service = retrieval_service
        app.state.answer_generation_service = answer_generation_service
        app.state.ingestion_service = ingestion_service
        app.state.indexing_lifecycle = indexing_lifecycle
        app.state.ai_usage_accounting = ai_usage_accounting
        app.state.ai_usage_recovery_worker = ai_usage_recovery_worker

        app.state.ready = True

        logger.info(
            "StoreApp RAG service initialized successfully."
        )

        yield

    finally:

        app.state.ready = False

        if ai_usage_recovery_worker is not None:
            await ai_usage_recovery_worker.stop()

        if ai_usage_accounting is not None:
            ai_usage_accounting.close()

        if response_cache is not None:
            response_cache.close()

        if indexing_lifecycle is not None:
            indexing_lifecycle.close()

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

    try:

        request.app.state.indexing_lifecycle.ping()

    except IndexingLifecycleUnavailable as exception:

        raise HTTPException(
            status_code=503,
            detail="Indexing lifecycle coordination is unavailable.",
        ) from exception

    redis_available = request.app.state.response_cache.ping()

    return {
        "status": "READY",
        "service": "storeapp-rag",
        "dependencies": {
            "qdrant": "UP",
            "embedding_client": "INITIALIZED",
            "internal_authentication": "CONFIGURED",
            "redis_coordination": "UP",
        },
        "redis_cache": (
            "UP" if redis_available else "DEGRADED"
        ),
    }


# ================================================================
# VERSION-SPECIFIC QDRANT DELETION
# ================================================================

@app.post(
    "/api/v1/rag/documents/delete",
    response_model=DeleteIndexVersionResponse,
)
def delete_index_version(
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
    lifecycle = request.app.state.indexing_lifecycle

    try:

        with lifecycle.terminal_cleanup(body.index_version_id):

            deleted_points = vector_store.delete_index_version(
                owner_id=str(body.owner_id),
                object_id=str(body.object_id),
                index_version_id=str(body.index_version_id),
                source_type=body.source_type,
            )

    except IndexingLifecycleUnavailable as exception:

        logger.exception(
            "Unable to establish the terminal indexing fence."
        )

        raise HTTPException(
            status_code=503,
            detail="Indexing lifecycle coordination is unavailable.",
        ) from exception

    except VectorStoreError as exception:

        logger.exception(
            "Unable to delete Qdrant indexing version."
        )

        raise HTTPException(
            status_code=503,
            detail="Qdrant cleanup is temporarily unavailable.",
        ) from exception

    return DeleteIndexVersionResponse(
        index_version_id=body.index_version_id,
        deleted_points=deleted_points,
        status="COMPLETED",
    )
# ================================================================
# DOCUMENT INDEXING
# ================================================================

@app.post(
    "/api/v1/rag/documents/index",
    response_model=IndexDocumentResponse,
)
def index_document(
        request: Request,
        document: UploadFile = File(...),
        owner_id: UUID = Form(...),
        object_id: UUID = Form(...),
        ai_job_id: UUID = Form(...),
        index_version_id: UUID = Form(...),
        attempt_number: int = Form(..., ge=1),
        document_checksum: str = Form(..., min_length=64, max_length=64),
        source_type: Literal["document"] = Form("document"),
        _: None = Depends(require_internal_service),
):
    """
    Index one document belonging to a StoreApp object.

    The coordinator supplies trusted object metadata and the exact
    indexing attempt. The upload is copied to a temporary file in
    bounded blocks before IngestionService processes it.
    """

    temporary_path = None

    try:

        # --------------------------------------------------------
        # 1. VALIDATE ORIGINAL FILENAME
        # --------------------------------------------------------

        filename = document.filename or ""

        if (
                not filename
                or len(filename) > 255
                or filename in {".", ".."}
                or "/" in filename
                or "\\" in filename
                or "\x00" in filename
                or "\r" in filename
                or "\n" in filename
        ):
            raise HTTPException(
                status_code=422,
                detail="A valid original document filename is required.",
            )

        extension = Path(filename).suffix.lower()

        if extension not in SUPPORTED_INDEXING_EXTENSIONS:
            raise HTTPException(
                status_code=415,
                detail="Only PDF, TXT and Markdown documents are supported.",
            )

        # --------------------------------------------------------
        # 2. COPY UPLOAD TO TEMPORARY STORAGE
        # --------------------------------------------------------

        total_bytes = 0

        with tempfile.NamedTemporaryFile(
                prefix="storeapp-rag-",
                suffix=extension,
                delete=False,
        ) as temporary_file:

            temporary_path = Path(temporary_file.name)

            while True:

                block = document.file.read(
                    INDEXING_UPLOAD_BUFFER_SIZE
                )

                if not block:
                    break

                total_bytes += len(block)

                if total_bytes > MAX_INDEXING_UPLOAD_BYTES:
                    raise HTTPException(
                        status_code=413,
                        detail="Document exceeds the 25 MiB RAG indexing limit.",
                    )

                temporary_file.write(block)

        if total_bytes <= 0:
            raise HTTPException(
                status_code=422,
                detail="Document cannot be empty.",
            )

        # --------------------------------------------------------
        # 3. EXECUTE THE EXISTING INGESTION PIPELINE
        # --------------------------------------------------------

        try:

            with request.app.state.indexing_lifecycle.indexing(
                str(index_version_id),
                attempt_number,
            ):

                usage_context = UsageOperationContext(
                    owner_id=str(owner_id),
                    operation_id=str(ai_job_id),
                    operation_type="DOCUMENT_INDEXING",
                    ai_job_id=str(ai_job_id),
                    index_version_id=str(index_version_id),
                    job_attempt_number=attempt_number,
                )

                usage_sequence = UsageCallSequence()

                result = request.app.state.ingestion_service.ingest_document(
                    owner_id=str(owner_id),
                    object_id=str(object_id),
                    index_version_id=str(index_version_id),
                    filename=filename,
                    file_path=temporary_path,
                    expected_checksum=document_checksum,
                    source_type=source_type,
                    attempt_number=attempt_number,
                    usage_context=usage_context,
                    usage_sequence=usage_sequence,
                )

        except IndexingVersionTerminal as exception:

            raise HTTPException(
                status_code=409,
                detail="This indexing version is permanently terminal.",
            ) from exception

        except IndexingAttemptStale as exception:

            raise HTTPException(
                status_code=409,
                detail=str(exception),
            ) from exception

        except IndexingLifecycleUnavailable as exception:

            logger.exception(
                "Indexing lifecycle coordination is unavailable."
            )

            raise HTTPException(
                status_code=503,
                detail="Indexing lifecycle coordination is unavailable.",
            ) from exception

        return IndexDocumentResponse(
            owner_id=owner_id,
            object_id=object_id,
            ai_job_id=ai_job_id,
            index_version_id=index_version_id,
            attempt_number=result.attempt_number,
            filename=result.filename,
            document_checksum=result.document_checksum,
            chunks_indexed=result.chunks_indexed,
            bytes_indexed=result.bytes_indexed,
            source_type="document",
            status="COMPLETED",
        )

    except HTTPException:
        raise

    except DocumentChecksumMismatchError as exception:

        raise HTTPException(
            status_code=422,
            detail="Document checksum does not match StoreApp metadata.",
        ) from exception

    except (DocumentParseError, IngestionServiceError, ValueError) as exception:

        logger.warning(
            "Document indexing was rejected: %s",
            exception,
        )

        raise HTTPException(
            status_code=422,
            detail=str(exception),
        ) from exception

    except VectorStoreError as exception:

        logger.exception("Qdrant document indexing failed.")

        raise HTTPException(
            status_code=503,
            detail="Document indexing storage is temporarily unavailable.",
        ) from exception

    except Exception as exception:

        logger.exception("Unexpected document indexing failure.")

        raise HTTPException(
            status_code=503,
            detail="Document indexing is temporarily unavailable.",
        ) from exception

    finally:

        # Remove the temporary file on success and every failure path.
        if temporary_path is not None:

            try:
                temporary_path.unlink(missing_ok=True)

            except OSError:
                logger.exception(
                    "Unable to remove temporary indexing upload: %s",
                    temporary_path,
                )


# ================================================================
# ================================================================
# IMAGE DESCRIPTION INDEXING
# ================================================================

@app.post(
    "/api/v1/rag/images/index",
    response_model=IndexImageResponse,
)
def index_image_description(
        body: IndexImageRequest,
        request: Request,
        _: None = Depends(require_internal_service),
):
    """
    Index an internally generated VLM image description.

    Only the description and trusted StoreApp metadata are received.
    The original image is never uploaded or downloaded here.

    The description remains internal and is never included in
    the response.
    """

    try:

        with request.app.state.indexing_lifecycle.indexing(
            str(body.index_version_id),
            body.attempt_number,
        ):

            usage_context = UsageOperationContext(
                owner_id=str(body.owner_id),
                operation_id=str(body.ai_job_id),
                operation_type="IMAGE_INDEXING",
                ai_job_id=str(body.ai_job_id),
                index_version_id=str(body.index_version_id),
                job_attempt_number=body.attempt_number,
            )

            usage_sequence = UsageCallSequence()

            result = (
                request.app.state.ingestion_service
                .ingest_image_description(
                    owner_id=str(body.owner_id),
                    object_id=str(body.object_id),
                    index_version_id=str(body.index_version_id),
                    filename=body.filename,
                    description=body.description,
                    expected_checksum=body.document_checksum,
                    attempt_number=body.attempt_number,
                    usage_context=usage_context,
                    usage_sequence=usage_sequence,
                )
            )

    except IndexingVersionTerminal as exception:

        raise HTTPException(
            status_code=409,
            detail="This indexing version is permanently terminal.",
        ) from exception

    except IndexingAttemptStale as exception:

        raise HTTPException(
            status_code=409,
            detail=str(exception),
        ) from exception

    except IndexingLifecycleUnavailable as exception:

        logger.exception(
            "Image indexing lifecycle coordination is unavailable."
        )

        raise HTTPException(
            status_code=503,
            detail="Indexing lifecycle coordination is unavailable.",
        ) from exception

    except (IngestionServiceError, ValueError) as exception:

        logger.warning(
            "Image indexing request was rejected: %s",
            exception,
        )

        raise HTTPException(
            status_code=422,
            detail=str(exception),
        ) from exception

    except VectorStoreError as exception:

        logger.exception("Qdrant image indexing failed.")

        raise HTTPException(
            status_code=503,
            detail="Image indexing storage is temporarily unavailable.",
        ) from exception

    except Exception as exception:

        logger.exception("Unexpected image indexing failure.")

        raise HTTPException(
            status_code=503,
            detail="Image indexing is temporarily unavailable.",
        ) from exception

    return IndexImageResponse(
        owner_id=body.owner_id,
        object_id=body.object_id,
        ai_job_id=body.ai_job_id,
        index_version_id=body.index_version_id,
        attempt_number=result.attempt_number,
        filename=result.filename,
        document_checksum=result.document_checksum,
        chunks_indexed=result.chunks_indexed,
        bytes_indexed=result.bytes_indexed,
        source_type="image",
        status="COMPLETED",
    )


# DOCUMENT RETRIEVAL
# ================================================================

@app.post(
    "/api/v1/rag/retrieve",
    response_model=RetrievalResponse,
)
def retrieve_documents(
        body: RetrievalRequest,
        request: Request,
        _: None = Depends(require_internal_service),
):
    """
    Retrieve relevant chunks for the authenticated StoreApp coordinator.

    The coordinator is responsible for supplying the owner's
    currently published PostgreSQL indexing versions and attempts.
    """

    retrieval_service = request.app.state.retrieval_service

    try:

        usage_context = UsageOperationContext(
            owner_id=str(body.owner_id),
            operation_id=str(uuid.uuid4()),
            operation_type=(
                "IMAGE_SEARCH"
                if body.source_type == "image"
                else "DOCUMENT_RETRIEVAL"
            ),
        )

        usage_sequence = UsageCallSequence()

        results, cache_hit = retrieval_service.retrieve(
            query=body.query,
            owner_id=str(body.owner_id),
            published_versions=[
                {
                    "index_version_id": str(version.index_version_id),
                    "attempt_number": version.attempt_number,
                }
                for version in body.published_versions
            ],
            object_ids=(
                [
                    str(object_id)
                    for object_id in body.object_ids
                ]
                if body.object_ids is not None
                else None
            ),
            top_k=body.top_k,
            source_type=body.source_type,
            usage_context=usage_context,
            usage_sequence=usage_sequence,
        )

        return RetrievalResponse(
            results=results,
            cache_hit=cache_hit,
        )

    except ValueError as exception:

        raise HTTPException(
            status_code=422,
            detail=str(exception),
        ) from exception

    except VectorStoreError:

        logger.exception(
            "Qdrant retrieval failed."
        )

        raise HTTPException(
            status_code=503,
            detail="Document retrieval is temporarily unavailable.",
        )

    except Exception:

        logger.exception(
            "Unexpected RAG retrieval failure."
        )

        raise HTTPException(
            status_code=503,
            detail="RAG retrieval is temporarily unavailable.",
        )

# ================================================================
# DOCUMENT-GROUNDED QUESTION ANSWERING
# ================================================================

@app.post(
    "/api/v1/rag/answer",
    response_model=AnswerResponse,
)
def answer_question(
        body: AnswerRequest,
        request: Request,
        _: None = Depends(require_internal_service),
):
    """
    Generate an answer using only the owner's published documents.

    Retrieval authorization remains controlled by the Java coordinator.
    Citation metadata is constructed from actual Qdrant results.
    """

    retrieval_service = request.app.state.retrieval_service
    answer_service = request.app.state.answer_generation_service

    try:

        usage_context = UsageOperationContext(
            owner_id=str(body.owner_id),
            operation_id=str(uuid.uuid4()),
            operation_type="RAG_ANSWER",
        )

        usage_sequence = UsageCallSequence()

        retrieved_chunks, cache_hit = retrieval_service.retrieve(
            query=body.query,
            owner_id=str(body.owner_id),
            published_versions=[
                {
                    "index_version_id": str(version.index_version_id),
                    "attempt_number": version.attempt_number,
                }
                for version in body.published_versions
            ],
            object_ids=(
                [
                    str(object_id)
                    for object_id in body.object_ids
                ]
                if body.object_ids is not None
                else None
            ),
            top_k=body.top_k,
            source_type=body.source_type,
            usage_context=usage_context,
            usage_sequence=usage_sequence,
        )

        generated = answer_service.generate(
            query=body.query,
            retrieved_chunks=retrieved_chunks,
            usage_context=usage_context,
            usage_sequence=usage_sequence,
        )

        return AnswerResponse(
            answer=generated["answer"],
            has_sufficient_evidence=generated[
                "has_sufficient_evidence"
            ],
            sources=generated["sources"],
            retrieval_cache_hit=cache_hit,
        )

    except ValueError as exception:

        raise HTTPException(
            status_code=422,
            detail=str(exception),
        ) from exception

    except VectorStoreError:

        logger.exception("Qdrant retrieval failed during answer generation.")

        raise HTTPException(
            status_code=503,
            detail="Document retrieval is temporarily unavailable.",
        )

    except AnswerGenerationError:

        logger.exception("RAG answer generation failed.")

        raise HTTPException(
            status_code=503,
            detail="Answer generation is temporarily unavailable.",
        )

    except Exception:

        logger.exception("Unexpected RAG answer endpoint failure.")

        raise HTTPException(
            status_code=503,
            detail="RAG question answering is temporarily unavailable.",
        )


# ================================================================
# INTERNAL AI USAGE RESERVATION RECONCILIATION
# ================================================================

@app.post(
    "/api/v1/internal/ai-usage/reservations/{reservation_id}/settle",
    response_model=ReconcileAiUsageReservationResponse,
)
def reconcile_ai_usage_reservation(
        reservation_id: UUID,
        body: ReconcileAiUsageReservationRequest,
        request: Request,
        _: None = Depends(require_internal_service),
):
    """Reconcile one uncertain reservation through trusted StoreApp services."""

    accounting_service = request.app.state.ai_usage_accounting

    try:
        result = accounting_service.reconcile_uncertain_reservation(
            reservation_id=str(reservation_id),
            idempotency_key=str(body.idempotency_key),
            actual_input_tokens=body.actual_input_tokens,
            actual_output_tokens=body.actual_output_tokens,
            provider_request_id=body.provider_request_id,
        )

        return ReconcileAiUsageReservationResponse(
            reservation_id=reservation_id,
            status=result,
        )

    except (
        UsageIdempotencyConflict,
        UsageReservationStateError,
    ) as exception:
        raise HTTPException(
            status_code=409,
            detail=str(exception),
        ) from exception

    except UsageAccountingUnavailable as exception:
        logger.exception(
            "AI usage reservation reconciliation is unavailable."
        )
        raise HTTPException(
            status_code=503,
            detail="AI usage accounting is temporarily unavailable.",
        ) from exception

    except ValueError as exception:
        raise HTTPException(
            status_code=422,
            detail=str(exception),
        ) from exception
