# prompt for the model
from typing import List, Dict
from langchain_core.messages import HumanMessage

def build_prompt(query: str, docs: List[Dict], instruction: str | None = None) -> List[HumanMessage]:
    instruction = instruction or (
        "You are a helpful assistant. Answer the question using only the provided context. "
        "If the answer is not contained in the context, say you don't know in a polite way."
    )
    context_parts = []
    for d in docs:
        context_parts.append(f"[{d['id']}] {d}")
    context = "\n\n".join(context_parts)
    user_prompt = f"{instruction}\n\nContext:\n{context}\n\n Question:\n {query}\n\nResponse:"
    return [HumanMessage(content=user_prompt)]
# [
#     HumanMessage(
#         content="You are a helpful assistant. Answer the question using only the provided context.
# If the answer is not contained in the context, say you don't know in a polite way.

# Context:
# [doc1] {'id': 'doc1', 'text': 'Some text here'}
# [doc2] {'id': 'doc2', 'text': 'Another text here'}

# Question: What is the meaning of life?

# Answer:"
#     )
# ]