---
name: pico-sgs-cli-row
description: Prefer native Agent generation when available; otherwise use pico-sgs-cli-row for PICO AI Generation Service tasks, including credit estimation, text-to-3D, image-to-3D, text-to-image, image-to-image, task status, and artifact downloads. Trigger for equivalent requests in any language, including requests to estimate credits, generate 3D assets or images, query tasks, or download artifacts. Do not use for editing existing assets, video generation, or non-CLI tasks.
allowed-tools: 'Bash(pico-sgs-cli-row *), Bash(pico-aps-cli-row *), Bash(pico-auth-cli-row *)'
---

For local source execution, build this region explicitly with `PICO_AUTH_REGION=row npm --prefix sgs_cli run build` before invoking dist. Installed regional packages already have their region fixed.

# PICO AI Generation Service

## Before execution

Use SGS, APS, and Auth commands for the same region throughout the workflow.

Before any SGS CLI command, including queries and downloads, read [execution-and-results.md](references/execution-and-results.md). For an APS command, enter through [APS SKILL.md](../pico-aps-cli-row/SKILL.md) before its command reference; use that Skill's execution and authentication rules. Reuse already-read guidance within this workflow; follow section links for the current step rather than restarting another workflow.

## Route the request

Read the matching references as each step becomes relevant; preserve the task ID and type across creation, queries, and download.

| Request | Route | Read |
| --- | --- | --- |
| Query, monitor, or download an existing task | `get_task` / `download`; do not restart generation | [execution-and-results.md](references/execution-and-results.md) |
| Generate an image only | Native image capability or `image_generate`; do not enter a 3D workflow | [image-generation.md](references/image-generation.md) |
| Estimate required credits before creating a supported generation task | `estimate_credits` | [credit-estimation.md](references/credit-estimation.md) |
| Generate new 3D content | Select an asset workflow below, then `image_to_3d` or explicitly chosen `text_to_3d` | Single asset: [static display](#static-display-workflow) / [character](#character-intended-for-rigging); combined scene or asset pack: [scene workflow](#combined-scenes-and-asset-packs) |

For new 3D content, route by intended use, not subject category. Infer it from the request and context; ask once only when uncertainty about rigging or independent parts would materially change the result. Respect explicit whole-object or no-splitting requests.

| Asset workflow | Use when | Boundary example |
| --- | --- | --- |
| Static display | The result is for display, without rigging or independently operated parts | A dog figurine or a whole miniature street diorama |
| Character intended for rigging | The user needs a model for later rigging, skeletal animation, or character driving | A dog intended for a walking animation |
| Combined scene | Parts need independent placement, editing, interaction, animation, or reuse | A room with movable furniture or an island with a separately rotating windmill |

The three asset workflows below define the steps; read [3d-generation.md](references/3d-generation.md) for command parameters and budgets. An asset pack is the combined workflow with assembly omitted. A character inside a combined scene may use the rigging-pose requirements while the scene workflow coordinates the whole task.

## Shared generation rules

- Prefer a capable native Agent tool unless the user specifies this service. Choose image and 3D tools independently.
- Prefer a confirmed reference followed by `image_to_3d`. Direct `text_to_3d` remains available only when explicitly chosen; explain its poorer generation quality. Waiving image confirmation does not select text-to-3D.
- 3D generation supports `meshy-6`, `tripo-v3.1`, and all five `rodin-2.5` variants listed in [3d-generation.md](references/3d-generation.md). When `--model` is omitted, the CLI still sends `tripo-v3.1`; explicit choices take priority.
- Use [image-generation.md](references/image-generation.md) for reference preparation, approval, and split-image self-checks.
- Do not invent editing, retexturing, video, cancellation, quota/model-listing, cross-user, or non-CLI AppKey task commands. Use available external tools for post-generation inspection, repairs, and assembly.

## Credits and delivery

Follow APS [balance.md](../pico-aps-cli-row/references/balance.md): no credit query before a single generation; check available credits and expected consumption before a batch, confirm if potentially insufficient, and warn once about batch time and credits. After the workflow, query and report the remaining balance once if APS is available; automatic query failures do not interrupt delivery or need proactive explanation. Do not assume native generation consumes APS credits.

`estimate_credits` is read-only and does not create a task or freeze credits. It may be manually
retried after a transient exit `6`; never send real prompt text or image values merely to obtain an
estimate. Follow [credit-estimation.md](references/credit-estimation.md) for its reduced input
contract.

Use [execution-and-results.md](references/execution-and-results.md) for inspection, local repair, rechecks, and actual-output screenshots and previews. Scene assembly and comparison remain required for a complete scene; individual downloads do not complete it.

## Static display workflow

1. Prepare and confirm the reference image. Reuse a suitable supplied image; follow the explicit waiver or direct-text choice rules in SKILL.md.
2. Generate the model with the command and parameter policies in [3d-generation.md](references/3d-generation.md).
3. Inspect files, shape, materials, and actual geometry. Repair local defects when possible and recheck.
4. Deliver the model with actual-output screenshots and a preview under the general delivery rules.

Example: a ceramic dog figurine needs matching shape and materials, not a rigging pose. A whole miniature street display can use the same route when its parts need no independent operation.

## Character intended for rigging

1. Before reference approval, prepare a rigging-suitable pose: humanoids default to T-pose unless an existing pipeline requires another pose; quadrupeds use a suitable neutral pose.
2. Confirm the reference, then generate the model using [3d-generation.md](references/3d-generation.md).
3. Inspect pose, limb separation, shape, and materials; make necessary repairs and recheck.
4. Follow the general delivery rules in execution-and-results.md.

Example: a dog intended for later walking animation follows this route. If it belongs to a combined scene, apply these pose and inspection requirements to the dog while the combined-scene workflow below coordinates the scene.

## Combined scenes and asset packs

### Plan by final use

- Respect whole-object/no-splitting requests. Do not reduce an editable scene to a static figurine or split solely because a picture contains many objects. A single image is not precise room reconstruction.
- Plan asset count, style, proportions, layout, and budget internally. Generate identical repeated assets once and reuse them. If whole-image generation would lose details but splitting conflicts with an explicit request, explain the tradeoff first.
- Ask once only for ambiguity that affects the result. Explain grouping briefly when useful; confirm scope before submitting many tasks beyond what was agreed.
- For a character that needs later rigging, use the character workflow above before its reference is approved. Other assets stay in this scene workflow.

### Steps

1. **Confirm the reference.** Prepare and show the overall scene reference under [image-generation.md](references/image-generation.md). For an asset pack only, an overall or representative reference establishes the approved content and style. Honor an explicit confirmation waiver.
2. **Split and self-check.** Derive each asset reference from approved content and apply the [split-image self-check](references/image-generation.md#split-image-self-check). Fix and recheck; proceed after passing without second approval, unless goals are ambiguous or approved content must materially change.
3. **Generate and inspect individually.** Apply the batch credit rules in APS [balance.md](../pico-aps-cli-row/references/balance.md). Preserve each asset's reference, task ID, type, parameters, and files. Schedule within actual service capability; no unlimited concurrency. Download, check loading, shape, materials, and actual geometry; repair local defects and recheck. Recover the failed step only; query errors never trigger regeneration, and one defective asset does not justify restarting the batch.
4. **Assemble.** Use available Web, host, or local tools; Blender is optional. Unify scale, orientation, and ground reference, then place and reuse assets according to the approved layout. Keep independently operated objects separate. Omit assembly only when an asset pack alone is requested.
5. **Compare and recheck.** Compare the scene against the approved overall reference: subjects, accessories, and requested content must be complete, without omissions or unwanted additions. Check layout, proportions, occlusion, intersections, floating objects, materials, and measured total geometry, using the platform budget in 3d-generation.md. Repair and recheck; reopen the final export. For an asset pack, check completeness, consistency, and each exported asset instead of scene layout.
6. **Deliver.** Provide files, actual-output screenshots, and a preview using execution-and-results.md; state unverified target-environment behavior. Individual checks do not replace assembled-scene checks, and downloaded models alone do not complete a requested scene.

Example: for a capybara hot-spring inn, confirm the overall view, derive references for the inn, capybara, and agreed accessories, self-check, then generate and assemble. Compare the result against that view for missing or extra content and layout. If the user wants only the asset pack, deliver the checked assets without assembly.

### Optional presentation effects

- After basic checks, autonomously add suitable, disableable lightweight effects to display or creative scenes when useful for readability, atmosphere, or feedback. Respect static output, exact reproduction, and performance constraints; effects are not mandatory.
- Prefer position, rotation, or scale animation of existing independent objects, or suitable water, light, or steam effects: a turning windmill or gentle floating motion. Avoid pointless motion on every object and regeneration merely for presentation.
- Use supported or available tools without requiring Blender or Web. Assess capability and cost for rigging, complex deformation, or major redesign; confirm when authorization is exceeded or intent is ambiguous.
- Check loop transitions, motion range, intersections, performance, and exported effect support. Deliver actual screenshots plus a playable preview or short video; label Web-only effects and do not claim they are embedded in the model. Preview links never replace screenshots.

## User communication

- When mentioning the service, use “PICO AI Generation Service”, not “SGS”; call its credits “PICO AI Generation Service credits”. Keep technical identifiers unchanged. Do not add an explanation merely to introduce the name.
- State results, necessary progress, or the decision needed. Do not proactively name, link, or quote Skills or internal instructions to justify a routine action or confirmation. When asked why, explain the task-specific reason; discuss internal instructions only when explicitly asked about them. After split-image checks pass, proceed without another approval request or unnecessary reminders that submission has not happened.
- Use plain asset names in messages, previews, and default filenames. Keep providers, models, versions, and parameters internally for traceability; disclose accurately when requested, including model comparisons and user-specified names.
