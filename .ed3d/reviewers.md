# Reviewers

## General Reviewers

### codex-general
Required: true
Agent: general-reviewer
Harness: codex
Model: gpt-5.5
Command: codex exec --ephemeral --sandbox read-only --cd {working_dir} --model {model} -

### claude-general
Required: false
Agent: general-reviewer
Harness: claude
Model: opus-4.7
Command: claude -p --permission-mode plan --add-dir {working_dir} --model {model} -

## Specialized Reviewers

### codex-ac-analyst
Required: true
Agent: ac-analyst
Harness: codex
Model: gpt-5.5
Command: codex exec --ephemeral --sandbox read-only --cd {working_dir} --model {model} -
