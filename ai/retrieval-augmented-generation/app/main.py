from contextlib import asynccontextmanager
import logging

from dotenv import load_dotenv
from fastapi import FastAPI, Request, HTTPException
from fastapi.responses import JSONResponse
from slowapi import Limiter
from slowapi.util import get_remote_address
from slowapi.errors import RateLimitExceeded

from config.config import get_settings
from app.models import ChatRequest, ChatResponse
from .cache import ResponseCache
from .agent import ProductionAgent


logger = logging.getLogger("uvicorn")

# These components are initialized once when the FastAPI application starts.
agent: ProductionAgent = None
cache: ResponseCache = None

load_dotenv()


@asynccontextmanager
async def lifespan(app: FastAPI):
    """
    Initialize the RAG application components during startup.

    The agent and response cache are reused across requests instead of
    constructing new instances for every question.
    """
    global cache, agent

    settings = get_settings()

    logger.info(
        "Starting the RAG API...",
        extra={
            "extra_data": {
                "environment": settings.app_env,
                "primary_model": settings.model,
            }
        },
    )

    cache = ResponseCache()
    agent = ProductionAgent()

    logger.info("RAG components initialized successfully.")

    yield

    logger.info("Shutting down the RAG API...")


# Apply request rate limiting using the client's IP address.
limiter = Limiter(key_func=get_remote_address)

app = FastAPI(lifespan=lifespan)

app.state.limiter = limiter


@app.exception_handler(RateLimitExceeded)
async def rate_limit_handler(request: Request, exc: RateLimitExceeded):
    """Return HTTP 429 when a client exceeds the configured rate limit."""

    return JSONResponse(
        status_code=429,
        content={
            "error": "Rate limit exceeded",
            "detail": "Too many requests. Please try again later.",
            "limit_policy": exc.detail,
        },
    )


@app.post("/chat", response_model=ChatResponse)
@limiter.limit(get_settings().rate_limit)
async def chat(request: Request, body: ChatRequest):
    """
    Process a RAG question.

    Document ownership and user authorization are responsibilities of
    the StoreApp coordinator, not this Python service.
    """

    message = body.message

    # Retrieve the documents relevant to the question.
    top_docs = agent.peek_retrieval(message)

    # Document IDs are included in the cache key so that changes in
    # retrieved context do not incorrectly reuse an old answer.
    top_doc_ids = [document["id"] for document in top_docs]

    # Return a cached response when the question and retrieved documents
    # match an existing cache entry.
    cached = cache.get_with_meta(
        message,
        top_doc_ids=top_doc_ids,
    )

    if cached:
        logger.info(
            "RAG cache hit",
            extra={
                "extra_data": {
                    "thread_id": body.thread_id,
                }
            },
        )

        return ChatResponse(
            response=cached.get("response"),
            thread_id=body.thread_id,
            cached=True,
            sources=cached.get("sources", []),
            metadata={
                "cache_key": "hit",
            },
        )

    # Generate an answer using the retrieved document context.
    try:
        result = await agent.async_invoke_with_context(
            message,
            top_docs,
        )

    except Exception as exception:
        logger.error(
            "RAG agent invocation failed.",
            extra={
                "extra_data": {
                    "thread_id": body.thread_id,
                    "error": str(exception),
                }
            },
        )

        raise HTTPException(
            status_code=500,
            detail="An error occurred while processing your request.",
        )

    response_text = result["response"]

    # Store the generated response for subsequent matching questions.
    cache.set(
        message,
        response_text,
        top_doc_ids=top_doc_ids,
        sources=result.get("sources"),
    )

    return ChatResponse(
        response=response_text,
        thread_id=body.thread_id,
        cached=False,
        sources=result.get("sources", []),
        metadata={
            "retrieval_count": len(top_doc_ids),
        },
    )