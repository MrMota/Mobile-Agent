---
name: skill-creator
description: Use when the user asks to create, write, improve or package a skill (SKILL.md), or when you want to save a reusable procedure you just worked out.
---

# Writing a good SKILL.md

A skill is a folder `skills/<name>/` with a `SKILL.md` file and optional helper files (scripts, templates).

## Format
```
---
name: short-kebab-case-name
description: One sentence saying WHEN to use this skill (the trigger), not just what it is.
---

# Title

Step-by-step instructions...
```

## Rules for the body
- Write instructions for an AI agent with these tools: files, run_command, start_process, download, web, and the android_* and game_* build tools.
- Number the steps. Put exact commands in code blocks. Use real paths and file names.
- Include a "Fix errors" section with the most common failures and their fixes.
- Include the definition of done (how to verify it worked).
- Keep it focused: one task family per skill. Under ~300 lines.
- Helper scripts go next to SKILL.md (write_file `skills/<name>/script.sh`) and are referenced by path.

## How to create
1. Ask yourself (or the user) what task this covers and what a good result looks like.
2. Call `create_skill` with name, description and instructions (Markdown).
3. Add any helper files with write_file in the skill's folder.
4. Tell the user the skill name and that it now appears in the Skills screen.

## Importing
- A downloaded `.md` or `.zip` of skills: call `import_skill` with its path.
- The user can also import from Mobile Agent > Skills > Import.
