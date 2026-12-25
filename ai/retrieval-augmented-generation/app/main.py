from contextlib import asynccontextmanager
from fastapi import FastAPI, Request, HTTPException
from fastapi.responses import JSONResponse
from slowapi import Limiter
from slowapi.util import get_remote_address
from slowapi.errors import RateLimitExceeded
from dotenv import load_dotenv
from config.config import get_settings
from app.models import (
    ChatRequest, ChatResponse,

)
import logging
from .security import SecurityPipeline
from .cache import ResponseCache
from .agent import ProductionAgent

logger = logging.getLogger("uvicorn")
agent: ProductionAgent = None
cache: ResponseCache = None
security: SecurityPipeline = None
load_dotenv()
@asynccontextmanager
async def lifespan(app: FastAPI):
    global security, cache,agent
    settings = get_settings()
    logger.info("Starting the API...", extra={"extra_data": {
        "environment": settings.app_env,
        "primary_model": settings.model,
    }})
    security = SecurityPipeline()
    cache = ResponseCache()
    agent = ProductionAgent()
    logger.info("All components initialised")
    yield
    logger.info("Shutting down...")

limiter = Limiter(key_func=get_remote_address)
app = FastAPI(
    lifespan=lifespan,
)
app.state.limiter = limiter

@app.exception_handler(RateLimitExceeded)
async def rate_limit_handler(request: Request, exc: RateLimitExceeded):
    client_ip = request.client.host if getattr(request, "client", None) else "unknown"
    content = {
        "error": "Rate limit exceeded",
        "detail": f"Too many requests from {client_ip}",
        "limit_policy": exc.detail,
    }
    return JSONResponse(
        status_code=429,
        content=content,
    )

@app.post("/chat", response_model=ChatResponse)
@limiter.limit(get_settings().rate_limit)
async def chat(request: Request, body: ChatRequest):
    security_notes = []
    is_allowed, cleaned_message, notes = security.check_input(body.message)
    security_notes.extend(notes)

    if not is_allowed:
            raise HTTPException(
                status_code=400,
                detail="Message blocked by security filter"
            )

    top_docs = agent.peek_retrieval(cleaned_message)
    top_doc_ids = [d["id"] for d in top_docs]

    doc_pii_map = security.scan_docs_for_pii(top_docs)
    if doc_pii_map:
            security_notes.append(f"Redacted PII in docs: {list(doc_pii_map.keys())}")
            for d in top_docs:
                if d["id"] in doc_pii_map:
                    d["text"] = security.pii_detector.mask(d["text"])

    cached = cache.get_with_meta(cleaned_message, top_doc_ids=top_doc_ids)
    if cached:
            logger.info("Cache hit", extra={"extra_data": {
                "thread_id": body.thread_id,
            }})
            return ChatResponse(
                response = cached.get("response"),
                thread_id=body.thread_id,
                model_used="cache",
                cached=True,
                sources=cached.get("sources", []),
                security_notes=security_notes,
                metadata={"cache_key": "hit"},
            )

    try:
            result = await agent.async_invoke_with_context(cleaned_message, top_docs)
    except Exception as e:
            logger.error(f"Agent invocation failed: {e}", extra={"extra_data": {
                "thread_id": body.thread_id,
                "error": str(e),
            }})
            raise HTTPException(
                status_code=500,
                detail="An error occurred while processing your request"
            )

    response_txt = result["response"]
    validated_response, output_warnings = security.check_output(response_txt)
    security_notes.extend(output_warnings)

    cache.set(
            cleaned_message,
            validated_response,
            top_doc_ids=top_doc_ids,
            sources=result.get("sources"),
        )

    return ChatResponse(
        response=validated_response,
        thread_id=body.thread_id,
        cached=False,
        sources=result.get("sources", []),
        security_notes=security_notes,
        metadata={"retrieval_count": len(top_doc_ids)},
    )
