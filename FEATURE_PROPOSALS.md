# AndroidHarness Feature Proposal

## Purpose

This document proposes a focused set of useful features for AndroidHarness. The goal is to improve real-world developer productivity, reliability, and the quality of generated work without turning the app into a collection of excessive or experimental controls.

## Recommended priorities

### 1. Project Snapshot and Safe Apply

Create a restore point before the agent changes a workspace.

**User value:**

- Review every change in one place before they become final.
- Restore an entire task safely after a bad refactor or dependency update.
- Keep unrelated user edits protected.

**Expected behavior:**

- Capture the workspace state before the first write in a task.
- Track added, modified, deleted, and renamed files.
- Show an **Apply**, **Review changes**, and **Restore snapshot** flow.
- Do not capture ignored folders, build output, caches, local secrets, or large generated binaries without explicit confirmation.
- Use Room metadata plus a compressed file archive or git-style object database rather than duplicating the entire workspace into memory.

**Acceptance criteria:**

- A snapshot can be restored after the agent changes only some files.
- Restore does not overwrite a file changed by the user after the snapshot was created.
- Snapshots are removable and expire according to an configurable retention limit.

### 2. Smart Build/Test Failure Repair

Turn build failures into a guided repair workflow.

**User value:**

- Spend less time copying Gradle or test errors into chat.
- Understand the first reproducible error instead of a cascade of secondary failures.
- Apply a tested fix instead of an uncertain guess.

**Expected behavior:**

- Run the selected project check and capture structured output.
- Extract file, line, error category, failed command, and relevant surrounding output.
- Ask the agent to propose a patch with an explanation and suggested verification command.
- Require approval before edits and explain which files will change.
- Run the verification command again and report pass, fail, or unconfirmed.

**Acceptance criteria:**

- Relevant source files and full build context are included without flooding the model prompt.
- A fix is never considered successful unless the verification command passes.
- Failed repair attempts preserve the original snapshot and can be retried.

### 3. Project Health Dashboard

Provide a concise overview of the current project.

**Suggested health checks:**

- Git status, branch, and unpushed commits.
- Last build/test result and timestamp.
- TODO and FIXME markers.
- Missing, outdated, or incompatible project configuration.
- Large files and generated directories.
- Secret-like values found in normal source files, with no secret values written to logs.
- Dependency or Gradle wrapper information when detectable.

**User value:**

- Shows what needs attention before starting a new task.
- Turns scattered repository state into a short, actionable summary.
- Helps maintain projects that have not been opened for a while.

**Design:**

- Read-only by default.
- Every item opens its evidence and recommended next action.
- Separate deterministic checks from model-generated explanations.
- Cache repeatable results and refresh after file or git changes.

### 4. Task Outcome Card

Present every coding task in a consistent final summary.

**Example result:**

- Goal completed or not completed.
- Files changed.
- Commands run.
- Tests and builds passed or failed.
- Risks or follow-up work.
- Snapshot for rollback.
- One-tap **Send follow-up** and **Open verification results** actions.

**Why it is useful:**

- Reduces uncertainty after long agent runs.
- Gives non-interactive tasks a clear success/failure state.
- Makes chat history easier to review months later.

### 5. Prompt and Run Library

Save successful prompts as reusable recipes.

**Suggested recipe fields:**

- Name and category.
- Prompt.
- Recommended model/provider.
- Permission mode.
- Required workspace tools.
- Known variables.
- Typical verification command.
- Success/failure history.

**Recipe behavior:**

- Search and launch recipes from the composer.
- Variables such as project name or file path are filled in a confirmation sheet.
- Show a preview of the effective prompt before sending.
- Share recipes as portable JSON; never include API keys or secrets.

### 6. Per-Task Cost and Context Guard

Make cloud usage predictable before and during work.

**Features:**

- Estimated context and token cost before sending.
- Token, call, and USD limits for a task.
- Warning before the limit is reached.
- Pause at a tool or request boundary, not in the middle of an uncertain operation.
- Option to continue on a cheaper provider or model.
- Show cumulative cost beside the task outcome card.

**Privacy/safety:**

- Cost estimates are explicitly labeled as estimates.
- No provider credentials or prompt bodies are added to cost logs.

### 7. Visual File Conflict Resolution

When agent edits conflict with newer user edits or external changes, show a focused conflict sheet.

**Choices:**

- Keep mine.
- Keep agent version.
- Merge selected hunks.
- Open the full diff in the editor.

**Requirements:**

- Recheck disk state immediately before saving.
- Never silently overwrite concurrent edits.
- Preserve the conflict snapshot for later recovery.

### 8. Artifact Gallery

Collect meaningful outputs from runs in a project-level gallery.

**Artifacts can include:**

- HTML previews.
- SVG and Mermaid diagrams.
- Screenshots.
- Generated APK or report files.
- Markdown summaries.
- Logs and verification reports.

**Actions:**

- Preview.
- Open in editor or browser.
- Share.
- Copy code or link.
- Attach to another chat.
- Delete with confirmation.

## Recommended implementation phases

### Phase 1: reliability

1. Snapshot and safe apply.
2. Task outcome card.
3. Smart build/test failure repair.
4. Visual file conflict resolution.

### Phase 2: project awareness

1. Project health dashboard.
2. Per-task cost and context guard.
3. Artifact gallery.

### Phase 3: repeatability

1. Prompt and run library.
2. Import/export for recipes.
3. Community recipe validation and signing if distribution becomes relevant.

## Product principles

- Deterministic checks must not depend on an LLM.
- The app must be able to explain a failed operation with evidence.
- Agent actions remain reversible and approval-based.
- Features must work with local and cloud models unless explicitly network-dependent.
- Avoid a new settings panel when an existing task, project, or tool card is the natural home.
- Cache or page expensive repository operations rather than scanning everything continuously.
- Every new feature needs unit tests, device tests where Android behavior is involved, and a recovery path.

## Top three recommendations

For the fastest practical improvement, implement these three features first:

1. **Snapshot and safe apply**
2. **Smart build/test failure repair**
3. **Task outcome card**

These three directly improve trust, reduce repetitive debugging, and make long agent runs easier to evaluate.
