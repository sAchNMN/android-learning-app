## UI Review and Changes

Applies when a task touches UI components, layouts, visible copy, or interaction flows.

Target form factor:

- Phone portrait only.
- Do not design for tablet, desktop, or landscape unless explicitly asked.

Default behavior:

- Do not perform a full UI audit unless asked.
- Make the smallest change that solves the task.
- Do not rewrite or restyle UI just to improve it.
- Reuse existing components, patterns, spacing, and tokens.
- Keep explanations short: problem, proposed change, then implement.

Quick portrait check before changing UI:

- Is the primary action or main information hard to find on a phone portrait viewport?
- Is the layout misleading about grouping, order, or hierarchy?
- Are controls placed against the expected reading/interaction order?
- Are touch targets too small or too close?
- Does content overflow horizontally, or does the keyboard cover a key action?
- Is there redundant label or helper text that the layout should explain?

Change or rebuild only if at least one is true:

- The main mobile flow is blocked or easy to misoperate.
- A primary action or key information is not discoverable in portrait.
- The layout gives a wrong mental model of structure or order.
- Touch targets or input handling make the UI clearly unusable.
- The same information is repeated as secondary labels/descriptions because the layout fails.

If none is true:

- Leave the UI as is.
- Do not add secondary labels, subtitles, or descriptions to compensate for weak layout.
- Prefer spacing, grouping, alignment, and hierarchy over explanatory copy.

If a change is needed:

- Prefer a minimal fix over a rebuild.
- Rebuild only when the minimal fix would keep the wrong structure or interaction model.
- State the reason in one sentence, then implement.
- Ask before changing information architecture, navigation, or primary actions.

Stop and ask when:

- The intended user flow or design intent is ambiguous.
- Multiple fixes are equally plausible and the choice changes behavior or structure.
- A rebuild would affect more than the current screen/component.
- You are unsure whether the UI is “bad enough” to change.

Do not guess. Do not optimize UI by taste. Do not spend tokens on broad review when a local check is enough.
