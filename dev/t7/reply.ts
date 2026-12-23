export type Parsed = { choice?: number; why?: string; notes?: string; error?: string }

// Accepts the JSON object alone, in a fence, or after a stray sentence. `choice` comes back zero-based.
export function parseReply(text: string, options: number): Parsed {
  let value: any
  for (const candidate of [text.trim(), text.slice(text.indexOf('{'), text.lastIndexOf('}') + 1)])
    try { value = JSON.parse(candidate); break } catch { /* try the next reading */ }
  if (!value || typeof value !== 'object') return { error: 'It was not a JSON object.' }
  const { choice, why, notes } = value
  if (!Number.isInteger(choice)) return { error: '"choice" must be a whole number.' }
  if (choice < 1 || choice > options) return { error: `"choice" must be from 1 to ${options}, not ${choice}.` }
  return { choice: choice - 1, why: typeof why === 'string' ? why : '', ...(typeof notes === 'string' && { notes }) }
}
