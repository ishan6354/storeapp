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
    <div className="space-y-2">

      <label
        htmlFor={id}
        className="block text-sm font-medium text-zinc-300"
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
        className="h-11 w-full rounded-lg border border-zinc-700/80 bg-[#0b0b10] px-3.5 text-sm text-white outline-none transition duration-200 placeholder:text-zinc-600 hover:border-zinc-600 focus:border-indigo-500 focus:ring-4 focus:ring-indigo-500/10"
      />

      {hint && (
        <p id={`${id}-hint`} className="text-xs text-zinc-500">
          {hint}
        </p>
      )}

    </div>
  )
}
