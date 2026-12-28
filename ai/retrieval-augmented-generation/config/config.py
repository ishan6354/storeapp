from functools import lru_cache

from pydantic_settings import BaseSettings, SettingsConfigDict

from pydantic import Field

class Settings(BaseSettings):
    """
    Central configuration for the StoreApp RAG service.

    Values are supplied through environment variables.

    Docker Compose will provide the configuration when
    the RAG container is started.
    """

    # ============================================================
    # OPENAI
    # ============================================================

    openai_api_key: str | None = None

    # Model used for generating answers.
    model: str = "gpt-6-luna"

    # Model used for document and query embeddings.
    embedding_model: str = "text-embedding-3-small"

    # All document and query vectors must use the same dimensions.
    embedding_dim: int = 1536

    # ============================================================
    # QDRANT
    # ============================================================

    # Docker service DNS name.
    qdrant_url: str = "http://qdrant:6333"

    # Optional API key for deployments where Qdrant authentication
    # is enabled.
    qdrant_api_key: str | None = None

    qdrant_collection_name: str = "storeapp_knowledge"

    qdrant_timeout_seconds: float = 10.0

    qdrant_upsert_batch_size: int = 64

    # ============================================================
    # EMBEDDINGS
    # ============================================================

    embedding_batch_size: int = 64

    embedding_batch_token_limit: int = 50000

    embedding_max_input_tokens: int = 8192

    embedding_timeout_seconds: float = 60.0

    embedding_max_retries: int = 2

    # ============================================================
    # RETRIEVAL
    # ============================================================

    retriever_top_k: int = 5

    # Minimum cosine similarity for image-description search.
    # Higher scores represent more similar results.
    # This is an initial value that we will calibrate with real data.
    image_retrieval_min_score: float = Field(
        default=0.45,
        ge=0.0,
        le=1.0,
    )

    # ============================================================
    # REDIS
    # ============================================================

    redis_url: str = "redis://redis:6379/0"

    cache_ttl_seconds: int = 300

    # ============================================================
    # APPLICATION
    # ============================================================

    app_env: str = "development"

    log_level: str = "INFO"

    rate_limit: str = "20/minute"

    model_config = SettingsConfigDict(
        extra="ignore",
        case_sensitive=False,
    )

    # ============================================================
    # INTERNAL STOREAPP AUTHENTICATION
    # ============================================================

    # Shared secret used by the Java coordinator to authenticate
    # requests to the internal Python RAG API.
    storeapp_rag_shared_token: str | None = None

    @property
    def is_production(self) -> bool:
        return self.app_env.lower() == "production"


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    """
    Return one reusable settings instance.

    Caching prevents configuration objects from being
    reconstructed throughout the application.
    """

    return Settings()