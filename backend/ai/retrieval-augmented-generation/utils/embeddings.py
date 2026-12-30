from typing import List
from openai import OpenAI
from config.config import get_settings

settings = get_settings()

class EmbeddingsClient:
    def __init__(self):
        self.model = settings.embedding_model
        self.client = OpenAI(api_key=settings.openai_api_key)

    def embed(self, texts: List[str]) -> List[List[float]]:
        resp = self.client.embeddings.create(
            model=self.model,
            input=texts
        )
        return [item.embedding for item in resp.data]
