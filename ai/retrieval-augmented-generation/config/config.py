from functools import lru_cache
from typing import Optional
from pydantic_settings import BaseSettings

class Settings(BaseSettings):
    openai_api_key: Optional[str] = None
    model: str = "gpt-4o-mini"
    embedding_model: str = "text-embedding-3-small"
    embedding_dim: Optional[int] = 1536

    app_env: str = "development"
    log_level: str = "INFO"
    rate_limit: str = "20/minute"
    cache_ttl_seconds: int = 300

    # Fixed spelling and consistent names
    tenant_id: Optional[str] = None
    chroma_database: Optional[str] = None
    chroma_api_key: Optional[str] = None
    retriever_top_k: int = 5

    model_config = {
        "env_file": ".env",
        "extra": "ignore"
    }

    @property
    def is_production(self) -> bool:
        return self.app_env.lower() == "production"


@lru_cache
def get_settings() -> Settings:
    s = Settings()
    return s
