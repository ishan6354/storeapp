import hmac

from fastapi import Depends, HTTPException
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from config.config import Settings, get_settings


bearer_scheme = HTTPBearer(auto_error=False)


def require_internal_service(
        credentials: HTTPAuthorizationCredentials | None = Depends(
            bearer_scheme
        ),
        settings: Settings = Depends(get_settings),
) -> None:
    """
    Authenticate requests from the trusted StoreApp coordinator.

    Ordinary browser clients must never receive this shared token.
    """

    expected_token = settings.storeapp_rag_shared_token

    if not expected_token:
        raise HTTPException(
            status_code=503,
            detail="Internal service authentication is not configured.",
        )

    if credentials is None or credentials.scheme.lower() != "bearer":
        raise HTTPException(
            status_code=401,
            detail="Internal service authentication required.",
            headers={"WWW-Authenticate": "Bearer"},
        )

    if not hmac.compare_digest(
            credentials.credentials.encode("utf-8"),
            expected_token.encode("utf-8"),
    ):
        raise HTTPException(
            status_code=401,
            detail="Invalid internal service credentials.",
            headers={"WWW-Authenticate": "Bearer"},
        )