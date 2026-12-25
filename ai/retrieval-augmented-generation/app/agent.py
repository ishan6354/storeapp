from typing import List,Dict
from langchain_openai import ChatOpenAI
from langchain_core.messages import HumanMessage, BaseMessage
from config.config import get_settings
from utils.prompting import build_prompt
from utils.retriever import Retriever
from utils.vector_store import VectorStore
from utils.embeddings import EmbeddingsClient

class ProductionAgent:
    def __init__(self):
        settings = get_settings()
        self.llm = ChatOpenAI(
            model=settings.model,
            temperature=0,
        )

    # def invoke(self, message: str) -> dict:
    #     try:
    #         ai_msg = self.llm.invoke([HumanMessage(content=message)])
    #         return {"response": ai_msg.content, "error": None}
    #     except Exception as e:
    #         return {"response": None, "error": str(e)}


    def peek_retrieval(self, query: str) -> List[Dict]:
        settings = get_settings()
        self.retriever = Retriever(vector_store=VectorStore(), embeddings=EmbeddingsClient(), top_k=settings.retriever_top_k)
        top_k =  settings.retriever_top_k
        return self.retriever.retrieve(query, top_k=top_k)

    def _build_prompt_from_docs(self, query: str, docs: List[Dict]) -> List[BaseMessage]:
        return build_prompt(query, docs)

    def invoke_with_context(self, query: str, docs: List[Dict]) -> Dict:
        messages = self._build_prompt_from_docs(query, docs)
        try:
            llm_resp = self.llm.invoke(messages)
        except Exception as e:
                error_msg = str(e)
                return {
                    "response": "I'm sorry, I'm having trouble processing your request right now. Please try again later.",
                    "sources": [d["id"] for d in docs],
                    "error": error_msg,
                }
        content = llm_resp.content
        return {
            "response": content,
            "sources": [d["id"] for d in docs],
            "error": None,
        }

    async def async_invoke_with_context(self, query: str, docs: List[Dict]) -> Dict:
        import asyncio
        loop = asyncio.get_event_loop()
        return await loop.run_in_executor(None, self.invoke_with_context, query, docs)