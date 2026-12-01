---
name: pico-sgs-cli-us
description: Prefer native Agent generation when available; otherwise use pico-sgs-cli-us for PICO AI Generation Service image tasks, including credit estimation, text-to-image, image-to-image, task status, and artifact downloads. This package does not provide 3D generation. Trigger for equivalent requests in any language, including requests to estimate credits, generate images, query tasks, or download artifacts. Do not use for editing existing assets, video generation, or non-CLI tasks.
allowed-tools: 'Bash(pico-sgs-cli-us *), Bash(pico-aps-cli-us *), Bash(pico-auth-cli-us *)'
---

For local source execution, build this region explicitly with `PICO_AUTH_REGION=us npm --prefix sgs_cli run build` before invoking dist. Installed regional packages already have their region fixed.

# PICO AI Generation Service

This package exposes image generation only. 3D generation commands are not part of this regional
build; do not call them, plan around them, or ask the CLI for their help.

## Before execution

Use SGS, APS, and Auth commands for the same region throughout the workflow.

Before any SGS CLI command, including queries and downloads, read [execution-and-results.md](references/execution-and-results.md). For an APS command, enter through [APS SKILL.md](../pico-aps-cli-us/SKILL.md) before its command reference; use that Skill's execution and authentication rules. Reuse already-read guidance within this workflow; follow section links for the current step rather than restarting another workflow.

## Route the request

Read the matching reference as each step becomes relevant; preserve the task ID and type across
creation, queries, and download.

| Request | Route | Read |
| --- | --- | --- |
| Query, monitor, or download an existing task | `get_task` / `download` with `--type image`; do not restart generation | [execution-and-results.md](references/execution-and-results.md) |
| Generate an image only | Native image capability or `image_generate` | [image-generation.md](references/image-generation.md) |
| Estimate required credits before creating an image task | `estimate_credits image_generate` | [credit-estimation.md](references/credit-estimation.md) |

`get_task` and `download` require `--type image` in this package. There is no 3D task type,
no 3D artefact, and no 3D command to probe.

## Shared generation rules

- Prefer a capable native image tool unless the user specifies this service.
- `image_generate` always requires `--prompt`; reference images are optional.
- Use [image-generation.md](references/image-generation.md) for reference preparation, approval,
  input rules, and generation options.
- Do not invent editing, retexturing, video, cancellation, quota/model-listing, cross-user, 3D, or
  non-CLI task commands. Use available external tools for post-generation inspection.
- Do not attempt to recover 3D behaviour by installing or invoking another regional package inside
  this workflow. Report that 3D generation is unavailable here.

## Credits and delivery

Follow APS [balance.md](../pico-aps-cli-us/references/balance.md): no credit query before a single generation; check available credits and expected consumption before a batch, confirm if potentially insufficient, and warn once about batch time and credits. After the workflow, query and report the remaining balance once if APS is available; automatic query failures do not interrupt delivery or need proactive explanation. Do not assume native generation consumes APS credits.

`estimate_credits` is read-only and does not create a task or freeze credits. It may be manually
retried after a transient exit `6`; never send real prompt text or image values merely to obtain an
estimate. Follow [credit-estimation.md](references/credit-estimation.md) for its reduced input
contract.

Use [execution-and-results.md](references/execution-and-results.md) for inspection, rechecks, and
actual-output screenshots and previews.

## Image generation workflow

1. Collect the prompt and any reference images. Reuse suitable supplied images; follow the input
   rules and confirmation rules in [image-generation.md](references/image-generation.md).
2. Generate the image with the command and option policies in
   [image-generation.md](references/image-generation.md).
3. Inspect the actual output files for completeness, legibility, requested content, unwanted text,
   and obvious defects.
4. Deliver the image files with actual-output previews under the general delivery rules.

Example: a product concept image needs the requested subject, composition, and any explicit text;
it does not need a reference approval when the user supplied no reference.

## User communication

- When mentioning the service, use “PICO AI Generation Service”, not “SGS”; call its credits “PICO AI Generation Service credits”. Keep technical identifiers unchanged. Do not add an explanation merely to introduce the name.
- State results, necessary progress, or the decision needed. Do not proactively name, link, or quote Skills or internal instructions to justify a routine action or confirmation. When asked why, explain the task-specific reason; discuss internal instructions only when explicitly asked about them.
- Use plain asset names in messages, previews, and default filenames. Keep providers, models, versions, and parameters internally for traceability; disclose accurately when requested, including model comparisons and user-specified names.
