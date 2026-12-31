interface AuthFieldProps {
  id: string
  label: string
  type: 'email' | 'password'
  value: string
  placeholder: string
  autoComplete: 'email' | 'new-password' | 'current-password'
  maxLength: number
  minLength?: number
  hint?: string
  onChange: (value: string) => void
}

export function AuthField({
  id,
  label,
  type,
  value,
  placeholder,
  autoComplete,
  maxLength,
  minLength,
  hint,
  onChange,
}: AuthFieldProps) {
  return (
    <div className="space-y-2.5">

      <label
        htmlFor={id}
        className="block text-[13px] font-medium tracking-wide text-zinc-300"
      >
        {label}
      </label>

      <input
        id={id}
        name={id}
        type={type}
        value={value}
        onChange={(event) => onChange(event.target.value)}
        placeholder={placeholder}
        autoComplete={autoComplete}
        required
        maxLength={maxLength}
        minLength={minLength}
        aria-describedby={hint ? `${id}-hint` : undefined}
        className="h-12 w-full rounded-xl border border-white/10 bg-white/[0.035] px-4 text-sm text-white outline-none transition-colors duration-200 placeholder:text-zinc-600 hover:border-white/20 hover:bg-white/[0.05] focus:border-indigo-400 focus:bg-indigo-500/[0.045] focus:ring-4 focus:ring-indigo-500/10"
      />

      {hint && (
        <p id={`${id}-hint`} className="text-xs text-zinc-500">
          {hint}
        </p>
      )}

    </div>
  )
}
