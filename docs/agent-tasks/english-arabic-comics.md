# Antigravity task: improve Panelglass for English-to-Arabic comic translation

You are working on a personal fork of the open-source Android project **Panelglass**:

- Repository: https://github.com/smnexstudio/Panelglass
- License: Apache-2.0
- Current upstream default branch: `main`

## Goal

Make Panelglass reliable for reading **English-language comics, especially Batman CBZ files, translated into clear Arabic inside the original speech bubbles**. The purpose is to understand the story events correctly, not merely to produce Arabic-looking text.

The current problem reported by the user is:

- OCR is often poor on English comic pages.
- Dialogue becomes confused or garbled.
- Trying Gemma and Gemini produced similarly confused results, although the exact wording differed.
- Manual English source / Arabic target, zooming and retranslating, and Studio review did not solve it.
- The user reads local **CBZ** files on an Infinix NOTE 50S 5G Android phone.
- The solution must remain free to use: no app tokens, subscription, ads, or paid service by default. An optional user-supplied Gemini API key and its free quota are acceptable if clearly disclosed and guarded.

Do not assume the cause is only the translation model. Investigate the complete pipeline.

## Working rules

1. Clone or fork the repository and work on a dedicated branch such as `feature/english-arabic-comics`. Keep `upstream` pointing to the original repository.
2. Preserve `LICENSE`, `NOTICE`, `LICENSES.md`, copyright notices, and third-party license information.
3. Read the README, CONTRIBUTING file, architecture, translation-flow, detection/OCR, translation-quality, memory, and testing documentation before editing.
4. Inspect dependencies, Gradle plugins, build scripts, model downloads, network endpoints, and Android permissions before running unfamiliar code. Do not use `curl | sh`, disable security protections, add broad permissions, or introduce an accessibility service unless you first prove it is necessary and explain the risk.
5. Do not publish, push to the upstream repository, upload the user's comics, send API keys anywhere, or use a paid service. Keep all test pages and keys local unless the user explicitly approves a specific cloud test.
6. Make small, reviewable commits. Do not rewrite the whole app or replace its architecture without evidence that a smaller fix cannot work.
7. Preserve existing Japanese, Korean, and Chinese functionality. Add regression tests for any shared pipeline you change.
8. Do not claim a fix works merely because the project compiles. Separate clearly:
   - verified by automated tests,
   - verified on a real Android device,
   - not yet verified.
9. If you cannot test on the user's phone, say so plainly and provide a short device-test checklist and a debug APK that can install beside the release app where possible.
10. Stop and ask before any destructive migration, paid API usage, publication, permission expansion, or change that would delete user data, glossaries, downloaded models, or Studio projects.

## Phase 0: audit and reproduce before fixing

First produce a short technical audit, then continue with the highest-priority fixes unless the audit reveals a costly, destructive, or permission-expanding decision.

The audit must trace one English comic page through every stage:

1. CBZ import and page rendering.
2. Bubble, caption, narration-box, thought-balloon, and sound-effect detection.
3. Region grouping, splitting, merging, and reading-order assignment.
4. OCR preprocessing and recognition for English comic lettering.
5. Text sent to Gemma, Qwen, ML Kit, Gemini, and Custom AI.
6. Prompt construction and whether bubbles are translated independently or with page/chapter context.
7. Structured-output parsing, missing/duplicate bubble handling, retries, and fallback behavior.
8. Cache keys and invalidation when engine, model, source language, target language, prompt, glossary, or page image changes.
9. Arabic shaping, bidi handling, punctuation, numbers, line breaking, font choice, and bubble fitting.
10. Erasing original lettering and rendering the Arabic replacement without damaging artwork.

Identify concrete defects with file and function references. Distinguish confirmed defects from hypotheses.

Build a repeatable test corpus without redistributing copyrighted pages:

- Use synthetic English comic pages and public-domain/openly licensed pages for committed tests.
- Support a local, git-ignored folder where the user can place representative Batman pages for private testing.
- Include dense dialogue, narration captions, thought balloons, dark/inverted bubbles, small text, bold/shouting text, hyphenated words, punctuation, names, numbers, sound effects, overlapping balloons, and multi-panel pages.
- Record expected bubble count, reading order, OCR text, and a human-approved Arabic meaning for the test pages.

Run the existing unit tests and a baseline debug build before changes. Record the exact commands and results. The upstream README states JDK 21 and Android SDK Platform 35; verify this against the checked-out code rather than assuming it.

## Required improvements

### 1. English comic OCR and region handling

- Treat explicitly selected English as authoritative; do not let Japanese/Korean/Chinese auto-detection override it.
- Ensure the OCR path intended for Latin/English comic lettering is actually selected for English pages.
- Evaluate preprocessing that can help English lettering: region enlargement, contrast normalization, padding, and handling inverted white-on-dark text. Measure before and after; do not add processing that only looks plausible.
- Preserve capitalization where meaningful, apostrophes, question/exclamation marks, ellipses, hyphens, and line joins.
- Prevent one speech balloon from being split into unrelated fragments and prevent separate balloons or panels from being merged into one dialogue block.
- Implement or fix left-to-right, panel-aware reading order for Western comics. Reading order must follow panels first and dialogue position within each panel, not simply global top-to-bottom sorting.
- Classify dialogue, narration/caption, thought, and sound effects separately where the existing architecture permits. Do not silently drop captions or translate decorative sound effects as dialogue.
- Expose OCR confidence or a low-confidence flag in Studio/debug output so doubtful bubbles can be reviewed.
- Add a force-retranslate action that bypasses stale cached OCR and translation for the selected page or chapter.

### 2. Context-aware, faithful translation

- Translate a page as an ordered dialogue sequence, not as isolated fragments, whenever the selected engine can support it.
- Provide the model with bubble IDs, speaker/region type when known, reading order, relevant previous and next lines, glossary entries, character names, and translation notes.
- For Gemini vision mode, compare the current isolated-crop approach with a page-context approach: full page or larger panel context plus numbered regions, while keeping privacy and API-cost warnings explicit. Implement the approach only if testing shows it improves accuracy without unacceptable cost or latency.
- Require structured output keyed by bubble ID. Validate that every input ID appears exactly once, no unknown IDs appear, and empty translations are intentional. Retry only missing or invalid bubbles; never shift translations into the wrong balloons after a parse failure.
- Instruct the model to translate faithfully, preserve names and plot facts, avoid inventing dialogue, and keep each translation attached to its own bubble.
- Support a per-series glossary for names and recurring terms, with consistent Arabic transliteration. Include Batman-related examples only as editable sample data, not hard-coded story assumptions.
- Add a clear Arabic style option if feasible: natural Modern Standard Arabic by default, with an optional Egyptian-dialect dialogue style. Do not mix styles unpredictably within a chapter.
- Keep sound effects configurable: keep original, transliterate, or translate.
- Add a second-pass consistency check only if it is measurable and does not silently consume excessive free quota. It must not rewrite correct dialogue into a different meaning.

### 3. Arabic lettering and rendering

- Verify correct Arabic letter joining, right-to-left order, punctuation placement, numbers, Latin names inside Arabic sentences, and mixed-direction text.
- Use an Arabic-capable comic font already bundled or add one only with a compatible license and proper notice. Test the actual rendered result, not only the stored string.
- Break lines at natural Arabic phrase boundaries and fit text inside the real balloon shape without clipping, excessive shrinking, or covering artwork.
- Preserve emphasis such as shouting through size/weight where possible.
- Ensure dark bubbles and narration boxes remain readable.
- In Studio, show original page, detected regions in reading order, OCR text, Arabic translation, cleaned page, and final page for comparison.

### 4. CBZ and Studio workflow

- Make local CBZ import, chapter translation, pause/resume/cancel, review, and translated CBZ export reliable for a full chapter.
- Preserve page order and original files; never modify the imported CBZ in place.
- Show progress, current engine/model, estimated remaining work, failures, and low-confidence bubbles.
- Allow retranslation of one bubble, one page, or the whole chapter with an explicit choice to reuse or bypass cache.
- Export a quality report listing missing bubbles, low-confidence OCR, untranslated regions, and bubbles whose Arabic text did not fit.
- Handle large pages and long chapters without running out of memory on a mid-range Android phone. Measure memory and time on representative pages.

### 5. Free use, privacy, and quota safety

- No tokens, subscription, ads, account requirement, or paid default.
- On-device engines must remain available without an API key.
- Gemini/Custom AI must use only the user's own key, stored with the existing secure mechanism and never logged or included in reports.
- Before a cloud chapter run, show what will be sent: text only or image crops/page images, selected model, page count, and a warning that provider quota or billing rules apply.
- Add request pacing, retry limits, and a stop condition for quota/rate-limit errors. Never keep retrying in a way that burns quota.
- Do not send full pages to a cloud provider if crops or extracted text are sufficient, unless the user explicitly chooses a page-context mode after seeing the privacy/cost tradeoff.

## Acceptance criteria

The work is not complete until the following are demonstrated or explicitly marked unverified:

1. Existing relevant unit tests pass, and new tests cover English reading order, cache invalidation, structured translation parsing, missing/duplicate IDs, Arabic bidi/punctuation, and CBZ page order.
2. A debug APK builds successfully with documented commands.
3. On the representative test corpus:
   - no dialogue balloon is silently missing,
   - translations remain attached to the correct balloons,
   - panel and dialogue order are correct,
   - names remain consistent through the glossary,
   - Arabic is correctly shaped, readable, and fits the balloons,
   - captions and sound effects follow the selected settings,
   - force-retranslate does not return stale results after engine/model/language changes.
4. Report OCR and translation quality before and after using the same pages. Include failures, not only successes.
5. Report performance and memory use, model download size, and any additional storage required.
6. Confirm that Japanese/Korean/Chinese paths still pass their existing tests; if device testing is unavailable, mark real-device behavior unverified.
7. Provide installation instructions that distinguish the modified build from the official Panelglass release and explain signing/package identity, data migration, and how to return to the official version without losing the original CBZ files.
8. Provide a changelog of user-visible changes and a list of known limitations.

## Deliverables

Return:

1. Audit summary with confirmed root causes and evidence.
2. Branch name and commit list.
3. Files changed and why.
4. Test commands and results.
5. Before/after quality report on the same test pages.
6. Debug APK location and SHA-256 checksum, if built.
7. Device-test checklist for the Infinix NOTE 50S 5G.
8. Known limitations and the next smallest improvement worth doing.
9. Explicit statement of anything not verified.

Start with the audit and baseline build/tests. Then implement the smallest set of changes that addresses the confirmed English-to-Arabic defects, in priority order, and verify each change before moving to the next.


## Implementation checkpoint

Muse implemented the English-to-Arabic fixes and CBR/RAR import on this branch after Antigravity quota stopped. See draft PR #1 for the verified/unverified report. CI must pass before any merge or APK installation.
