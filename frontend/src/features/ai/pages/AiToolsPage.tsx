import { useState } from 'react'
import type { FormEvent } from 'react'
import { Link } from 'react-router'

import {
  ArrowLeft,
  ArrowRight,
  BrainCircuit,
  ImagePlus,
  MessageSquareText,
  Sparkles,
} from 'lucide-react'

import { useCreateAiJob } from '../hooks/useCreateAiJob'
import type { CreateAiJobRequest } from '../types/ai'

const MAX_PROMPT_LENGTH = 2000
const MAX_QUESTION_LENGTH = 8000

type SourceSelection = 'ALL' | 'DOCUMENT' | 'IMAGE'

export default function AiToolsPage() {
  const imageMutation = useCreateAiJob()
  const questionMutation = useCreateAiJob()

  const [prompt, setPrompt] = useState('')
  const [negativePrompt, setNegativePrompt] = useState('')
  const [steps, setSteps] = useState('50')
  const [guidanceScale, setGuidanceScale] = useState('7.5')
  const [seed, setSeed] = useState('')
  const [classifierFreeGuidance, setClassifierFreeGuidance] = useState(true)

  const [question, setQuestion] = useState('')
  const [topK, setTopK] = useState('5')
  const [sourceType, setSourceType] = useState<SourceSelection>('ALL')

  const [imageJobId, setImageJobId] = useState<string | null>(null)
  const [questionJobId, setQuestionJobId] = useState<string | null>(null)

  const [imageError, setImageError] = useState('')
  const [questionError, setQuestionError] = useState('')

  function handleImageGeneration(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()

    setImageError('')
    setImageJobId(null)

    const normalizedPrompt = prompt.trim()
    const normalizedNegativePrompt = negativePrompt.trim()
    const stepValue = Number(steps)
    const guidanceValue = Number(guidanceScale)
    const seedValue = seed.trim() === '' ? null : Number(seed)

    if (!normalizedPrompt || normalizedPrompt.length > MAX_PROMPT_LENGTH) {
      setImageError('Enter a prompt containing between 1 and 2000 characters.')
      return
    }

    if (normalizedNegativePrompt.length > MAX_PROMPT_LENGTH) {
      setImageError('The negative prompt cannot exceed 2000 characters.')
      return
    }

    if (!Number.isInteger(stepValue) || stepValue < 1 || stepValue > 100) {
      setImageError('Inference steps must be between 1 and 100.')
      return
    }

    if (!Number.isFinite(guidanceValue) || guidanceValue < 0 || guidanceValue > 20) {
      setImageError('Guidance scale must be between 0 and 20.')
      return
    }

    if (seedValue !== null && (!Number.isSafeInteger(seedValue) || seedValue < 0)) {
      setImageError('Seed must be a non-negative safe integer.')
      return
    }

    const request: CreateAiJobRequest = {
      jobType: 'IMAGE_GENERATION',
      parameters: {
        prompt: normalizedPrompt,
        negativePrompt: normalizedNegativePrompt,
        numInferenceSteps: stepValue,
        guidanceScale: guidanceValue,
        seed: seedValue,
        classifierFreeGuidance,
      },
    }

    imageMutation.mutate(request, {
      onSuccess: (job) => setImageJobId(job.id),
    })
  }

  function handleAskQuestion(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()

    setQuestionError('')
    setQuestionJobId(null)

    const normalizedQuestion = question.trim()
    const topKValue = Number(topK)

    if (!normalizedQuestion || normalizedQuestion.length > MAX_QUESTION_LENGTH) {
      setQuestionError('Enter a question containing between 1 and 8000 characters.')
      return
    }

    if (!Number.isInteger(topKValue) || topKValue < 1 || topKValue > 100) {
      setQuestionError('The number of sources must be between 1 and 100.')
      return
    }

    const request: CreateAiJobRequest = {
      jobType: 'RAG_QUESTION',
      parameters: {
        question: normalizedQuestion,
        topK: topKValue,
        sourceType: sourceType === 'ALL' ? null : sourceType,
      },
    }

    questionMutation.mutate(request, {
      onSuccess: (job) => setQuestionJobId(job.id),
    })
  }

  return (
    <main className="min-h-screen bg-[#09090b] px-5 py-8 text-zinc-100 sm:px-8">
      <div className="mx-auto max-w-6xl">
        <header className="flex flex-wrap items-center justify-between gap-4">
          <div>
            <Link
              to="/dashboard"
              className="inline-flex items-center gap-2 text-xs text-zinc-500 transition hover:text-indigo-400"
            >
              <ArrowLeft size={14} />
              Dashboard
            </Link>

            <h1 className="mt-5 text-3xl font-semibold tracking-tight">
              AI Workspace
            </h1>

            <p className="mt-2 text-sm text-zinc-500">
              Generate images and ask questions about your indexed content.
            </p>
          </div>

          <Link
            to="/ai/activity"
            className="inline-flex items-center gap-2 rounded-lg border border-zinc-800 px-4 py-2.5 text-sm text-zinc-300 transition hover:border-indigo-500/40 hover:text-indigo-400"
          >
            <BrainCircuit size={16} />
            AI Activity
          </Link>
        </header>

        <div className="mt-10 grid gap-6 lg:grid-cols-2">
          <section className="rounded-2xl border border-zinc-800 bg-[#111116] p-5 sm:p-7">
            <div className="flex items-center gap-3">
              <ImagePlus size={20} className="text-indigo-300" />

              <div>
                <h2 className="font-semibold">Image generation</h2>
                <p className="mt-1 text-xs text-zinc-500">
                  Generate a 512 × 512 PNG image.
                </p>
              </div>
            </div>

            <form onSubmit={handleImageGeneration} className="mt-7 space-y-5">
              <div>
                <label htmlFor="image-prompt" className="mb-2 block text-sm font-medium text-zinc-300">
                  Prompt
                </label>

                <textarea
                  id="image-prompt"
                  value={prompt}
                  onChange={(event) => setPrompt(event.target.value)}
                  maxLength={MAX_PROMPT_LENGTH}
                  required
                  rows={4}
                  placeholder="Describe the image you want to generate..."
                  className="w-full resize-y rounded-xl border border-zinc-800 bg-[#09090b] px-4 py-3 text-sm leading-6 text-zinc-200 outline-none placeholder:text-zinc-600 focus:border-indigo-500"
                />

                <p className="mt-1 text-right text-xs text-zinc-600">
                  {prompt.length}/{MAX_PROMPT_LENGTH}
                </p>
              </div>

              <div>
                <label htmlFor="negative-prompt" className="mb-2 block text-sm font-medium text-zinc-300">
                  Negative prompt <span className="text-zinc-600">Optional</span>
                </label>

                <textarea
                  id="negative-prompt"
                  value={negativePrompt}
                  onChange={(event) => setNegativePrompt(event.target.value)}
                  maxLength={MAX_PROMPT_LENGTH}
                  rows={2}
                  placeholder="Describe what should be avoided..."
                  className="w-full resize-y rounded-xl border border-zinc-800 bg-[#09090b] px-4 py-3 text-sm text-zinc-200 outline-none focus:border-indigo-500"
                />
              </div>

              <div className="grid grid-cols-2 gap-4">
                <div>
                  <label htmlFor="inference-steps" className="mb-2 block text-xs text-zinc-400">
                    Inference steps
                  </label>

                  <input
                    id="inference-steps"
                    type="number"
                    min="1"
                    max="100"
                    step="1"
                    value={steps}
                    onChange={(event) => setSteps(event.target.value)}
                    className="w-full rounded-lg border border-zinc-800 bg-[#09090b] px-3 py-2.5 text-sm text-zinc-200 outline-none focus:border-indigo-500"
                  />
                </div>

                <div>
                  <label htmlFor="guidance-scale" className="mb-2 block text-xs text-zinc-400">
                    Guidance scale
                  </label>

                  <input
                    id="guidance-scale"
                    type="number"
                    min="0"
                    max="20"
                    step="0.1"
                    value={guidanceScale}
                    onChange={(event) => setGuidanceScale(event.target.value)}
                    className="w-full rounded-lg border border-zinc-800 bg-[#09090b] px-3 py-2.5 text-sm text-zinc-200 outline-none focus:border-indigo-500"
                  />
                </div>
              </div>

              <div>
                <label htmlFor="generation-seed" className="mb-2 block text-xs text-zinc-400">
                  Seed <span className="text-zinc-600">Optional</span>
                </label>

                <input
                  id="generation-seed"
                  type="number"
                  min="0"
                  step="1"
                  value={seed}
                  onChange={(event) => setSeed(event.target.value)}
                  placeholder="Random seed"
                  className="w-full rounded-lg border border-zinc-800 bg-[#09090b] px-3 py-2.5 text-sm text-zinc-200 outline-none focus:border-indigo-500"
                />
              </div>

              <label className="flex items-center gap-3 text-sm text-zinc-400">
                <input
                  type="checkbox"
                  checked={classifierFreeGuidance}
                  onChange={(event) => setClassifierFreeGuidance(event.target.checked)}
                  className="h-4 w-4 accent-indigo-500"
                />
                Enable classifier-free guidance
              </label>

              {imageError && (
                <p role="alert" className="text-sm text-red-400">
                  {imageError}
                </p>
              )}

              {imageMutation.isError && (
                <p role="alert" className="text-sm text-red-400">
                  {imageMutation.error.message}
                </p>
              )}

              {imageJobId && (
                <div className="rounded-lg border border-emerald-800/50 bg-emerald-950/20 p-4">
                  <p className="text-sm font-medium text-emerald-400">
                    Generation job created.
                  </p>

                  <p className="mt-2 break-all text-xs text-zinc-500">
                    Job ID: {imageJobId}
                  </p>

                  <Link to="/ai/activity" className="mt-3 inline-flex items-center gap-2 text-sm text-indigo-400 hover:text-indigo-300">
                    Monitor generation <ArrowRight size={15} />
                  </Link>
                </div>
              )}

              <button
                type="submit"
                disabled={imageMutation.isPending}
                className="flex w-full items-center justify-center gap-2 rounded-xl bg-indigo-600 px-5 py-3 text-sm font-semibold text-white transition hover:bg-indigo-500 disabled:opacity-50"
              >
                <Sparkles size={17} />
                {imageMutation.isPending ? 'Submitting job...' : 'Generate image'}
              </button>
            </form>
          </section>

          <section className="rounded-2xl border border-zinc-800 bg-[#111116] p-5 sm:p-7">
            <div className="flex items-center gap-3">
              <MessageSquareText size={20} className="text-indigo-300" />

              <div>
                <h2 className="font-semibold">Ask your documents</h2>
                <p className="mt-1 text-xs text-zinc-500">
                  Get answers using indexed content.
                </p>
              </div>
            </div>

            <form onSubmit={handleAskQuestion} className="mt-7 space-y-5">
              <div>
                <label htmlFor="rag-question" className="mb-2 block text-sm font-medium text-zinc-300">
                  Your question
                </label>

                <textarea
                  id="rag-question"
                  value={question}
                  onChange={(event) => setQuestion(event.target.value)}
                  maxLength={MAX_QUESTION_LENGTH}
                  required
                  rows={6}
                  placeholder="Ask something about your uploaded and indexed documents..."
                  className="w-full resize-y rounded-xl border border-zinc-800 bg-[#09090b] px-4 py-3 text-sm leading-6 text-zinc-200 outline-none placeholder:text-zinc-600 focus:border-indigo-500"
                />

                <p className="mt-1 text-right text-xs text-zinc-600">
                  {question.length}/{MAX_QUESTION_LENGTH}
                </p>
              </div>

              <div>
                <label htmlFor="rag-source-type" className="mb-2 block text-xs text-zinc-400">
                  Search sources
                </label>

                <select
                  id="rag-source-type"
                  value={sourceType}
                  onChange={(event) => setSourceType(event.target.value as SourceSelection)}
                  className="w-full rounded-lg border border-zinc-800 bg-[#09090b] px-3 py-2.5 text-sm text-zinc-200 outline-none focus:border-indigo-500"
                >
                  <option value="ALL">All indexed content</option>
                  <option value="DOCUMENT">Documents only</option>
                  <option value="IMAGE">Images only</option>
                </select>
              </div>

              <div>
                <label htmlFor="rag-top-k" className="mb-2 block text-xs text-zinc-400">
                  Number of sources (1–100)
                </label>

                <input
                  id="rag-top-k"
                  type="number"
                  min="1"
                  max="100"
                  step="1"
                  value={topK}
                  onChange={(event) => setTopK(event.target.value)}
                  className="w-full rounded-lg border border-zinc-800 bg-[#09090b] px-3 py-2.5 text-sm text-zinc-200 outline-none focus:border-indigo-500"
                />
              </div>

              <p className="rounded-lg border border-zinc-800 bg-[#09090b] p-4 text-xs leading-5 text-zinc-500">
                Answers use previously indexed and published StoreApp content.
                Unindexed documents will not be included.
              </p>

              {questionError && (
                <p role="alert" className="text-sm text-red-400">
                  {questionError}
                </p>
              )}

              {questionMutation.isError && (
                <p role="alert" className="text-sm text-red-400">
                  {questionMutation.error.message}
                </p>
              )}

              {questionJobId && (
                <div className="rounded-lg border border-emerald-800/50 bg-emerald-950/20 p-4">
                  <p className="text-sm font-medium text-emerald-400">
                    Question job created.
                  </p>

                  <p className="mt-2 break-all text-xs text-zinc-500">
                    Job ID: {questionJobId}
                  </p>

                  <Link to="/ai/activity" className="mt-3 inline-flex items-center gap-2 text-sm text-indigo-400 hover:text-indigo-300">
                    View answer and progress <ArrowRight size={15} />
                  </Link>
                </div>
              )}

              <button
                type="submit"
                disabled={questionMutation.isPending}
                className="flex w-full items-center justify-center gap-2 rounded-xl bg-indigo-600 px-5 py-3 text-sm font-semibold text-white transition hover:bg-indigo-500 disabled:opacity-50"
              >
                <MessageSquareText size={17} />
                {questionMutation.isPending ? 'Submitting question...' : 'Ask your documents'}
              </button>
            </form>
          </section>
        </div>

        <div className="mt-7 flex flex-wrap justify-center gap-5 text-xs text-zinc-600">
          <Link to="/ai/search" className="transition hover:text-indigo-400">RAG Search</Link>
          <Link to="/ai/activity" className="transition hover:text-indigo-400">AI Activity</Link>
          <Link to="/files" className="transition hover:text-indigo-400">My Files</Link>
        </div>
      </div>
    </main>
  )
}