---
name: paila-skill-builder
description: Create, edit, list, and activate/deactivate PAILA skills and variant packs on-device.
---
# PAILA Skill Builder
- Use `paila_skills_manage` with `action: "list"` to show all available skills and their enabled/disabled state.
- Use `paila_skills_manage` with `action: "toggle"`, `skillId`, `enabled` (or `action: "variant"`, `variant: "everyday"|"care"|"home"|"field"|"meta"`, `enabled`) to activate or deactivate skills live.
- To create a brand-new custom skill, write `~/.gemini/skills/<slug>/SKILL.md` with clear YAML frontmatter (`name`, `description`) and concise step-by-step instructions.
